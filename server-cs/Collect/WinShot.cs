using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;

namespace MonitorX.Collect;

/// <summary>
/// 窗口镜像：列可见顶层窗口 + 抓窗口画面转 JPEG（手机 Mirror 页轮询拉图）。
///
/// 抓图走 PrintWindow(PW_RENDERFULLCONTENT)：对 GPU 加速窗口（浏览器/播放器/游戏）
/// 也能出图，而且不带遮挡物；少数窗口不认 PrintWindow（返回 false 或纯黑），
/// 回退 CopyFromScreen 按窗口矩形抓屏（窗口被别的窗口挡住时会带遮挡物，但至少有图）。
/// </summary>
public static class WinShot
{
    const int GWL_EXSTYLE = -20;
    const long WS_EX_TOOLWINDOW = 0x80;
    const uint PW_RENDERFULLCONTENT = 2;
    const int DWMWA_CLOAKED = 14;
    const int DWMWA_EXTENDED_FRAME_BOUNDS = 9;

    delegate bool EnumProc(IntPtr hWnd, IntPtr lParam);

    [DllImport("user32.dll")] static extern bool EnumWindows(EnumProc cb, IntPtr lParam);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr hWnd);
    [DllImport("user32.dll")] static extern bool IsIconic(IntPtr hWnd);
    [DllImport("user32.dll")] static extern bool IsWindow(IntPtr hWnd);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetWindowText(IntPtr hWnd, StringBuilder s, int max);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetWindowTextLength(IntPtr hWnd);
    [DllImport("user32.dll")] static extern int GetSystemMetrics(int idx);
    [DllImport("user32.dll")] static extern bool GetWindowRect(IntPtr hWnd, out RECT r);
    [DllImport("user32.dll")] static extern bool PrintWindow(IntPtr hWnd, IntPtr hdc, uint flags);
    [DllImport("user32.dll")] static extern IntPtr GetWindowThreadProcessId(IntPtr hWnd, out uint pid);
    [DllImport("user32.dll")] static extern int GetWindowLong(IntPtr hWnd, int idx);
    [DllImport("dwmapi.dll")] static extern int DwmGetWindowAttribute(IntPtr hWnd, int attr, out int val, int size);
    [DllImport("dwmapi.dll")] static extern int DwmGetWindowAttribute(IntPtr hWnd, int attr, out RECT val, int size);

    [StructLayout(LayoutKind.Sequential)]
    struct RECT { public int L, T, R, B; }

    // ── 窗口列表 ──

    /// <summary>可见顶层窗口快照：Z 序在前的排前（EnumWindows 本身就是 Z 序）。</summary>
    public static string ListJson()
    {
        var sb = new StringBuilder(2048);
        sb.Append("{\"wins\":[");
        bool first = true;
        uint me = (uint)Environment.ProcessId;
        EnumWindows((h, _) =>
        {
            if (!IsWindowVisible(h) || IsIconic(h)) return true;
            if ((GetWindowLong(h, GWL_EXSTYLE) & WS_EX_TOOLWINDOW) != 0) return true;
            GetWindowThreadProcessId(h, out uint pid);
            if (pid == me) return true;
            // DWM cloak：UWP 后台/桌面切换的隐形窗，可见位是开的但没内容
            if (DwmGetWindowAttribute(h, DWMWA_CLOAKED, out int cloaked, 4) == 0 && cloaked != 0) return true;
            int len = GetWindowTextLength(h);
            if (len <= 0) return true;
            var title = new StringBuilder(len + 1);
            GetWindowText(h, title, title.Capacity);
            if (title.Length == 0) return true;

            if (!first) sb.Append(',');
            first = false;
            sb.Append("{\"h\":").Append((long)h).Append(",\"t\":")
              .Append(JsonSerializer.Serialize(title.ToString())).Append('}');
            return true;
        }, IntPtr.Zero);
        sb.Append("]}");
        return sb.ToString();
    }

    // ── 抓图 ──

    // 120ms 内同窗口的重复请求直接回缓存：手机 ~6fps 轮询，别让抓图/编码比人手快
    static readonly object Gate = new();
    static byte[]? cache;
    static long cacheH, cacheAt;

    /// <summary>抓窗口画面，等比缩到宽 ≤ targetW 的 JPEG。窗口没了返回 null。</summary>
    public static byte[]? Shot(long hwnd, int targetW)
    {
        lock (Gate)
        {
            if (cache is not null && cacheH == hwnd && Environment.TickCount64 - cacheAt < 120)
                return cache;
        }

        var h = (IntPtr)hwnd;
        // hwnd == 0 ＝ 整屏（真·副屏串流）：抓主屏全屏画面
        RECT r = default;
        if (hwnd == 0)
        {
            r = new RECT { L = 0, T = 0, R = GetSystemMetrics(0), B = GetSystemMetrics(1) };
        }
        else
        {
            if (!IsWindow(h) || IsIconic(h)) return null;
            // 取矩形优先 DWM 的真实可见边界：GetWindowRect 在最大化窗口上返回的是伸出
            // 屏幕的矩形（四周各多出一圈边框），回退 CopyFromScreen 时左上角就缺一块。
            bool have = false;
            if (DwmGetWindowAttribute(h, DWMWA_EXTENDED_FRAME_BOUNDS, out RECT fr, Marshal.SizeOf<RECT>()) == 0)
            {
                r = fr;
                have = r.R > r.L && r.B > r.T;
            }
            if (!have && !GetWindowRect(h, out r)) return null;
        }
        int w = r.R - r.L, hh = r.B - r.T;
        if (w <= 0 || hh <= 0 || w > 8192 || hh > 8192) return null;

        byte[]? jpg = null;
        try
        {
            using var full = new Bitmap(w, hh, PixelFormat.Format24bppRgb);
            bool ok;
            using (var g = Graphics.FromImage(full))
            {
                IntPtr hdc = g.GetHdc();
                ok = PrintWindow(h, hdc, PW_RENDERFULLCONTENT);
                g.ReleaseHdc(hdc);
            }
            if (!ok || AllBlack(full))
            {
                // 回退：按窗口矩形抓屏。窗口伸出屏幕的部分抓不到，把源区裁进虚拟屏，
                // 宁可边上缺一圈也不要把屏幕外的垃圾像素画进来
                using var g = Graphics.FromImage(full);
                var vs = System.Windows.Forms.SystemInformation.VirtualScreen;
                var clip = Rectangle.Intersect(new Rectangle(r.L, r.T, w, hh), vs);
                if (clip.Width <= 0 || clip.Height <= 0) return null;
                g.CopyFromScreen(clip.X, clip.Y, clip.X - r.L, clip.Y - r.T, clip.Size);
            }

            int tw = Math.Min(targetW, w);
            int th = Math.Max(1, (int)((long)hh * tw / w));
            using var small = new Bitmap(full, tw, th);
            jpg = Jpeg(small, 62);
        }
        catch (Exception e)
        {
            Core.Log.Info("winshot 失败 h=" + hwnd + "：" + e.GetType().Name + " " + e.Message);
            return null;
        }

        lock (Gate)
        {
            cache = jpg;
            cacheH = hwnd;
            cacheAt = Environment.TickCount64;
        }
        return jpg;
    }

    /** PrintWindow 对不认它的窗口会画出纯黑，这种情况必须走回退。 */
    static bool AllBlack(Bitmap b)
    {
        // 只抽查几个点：整幅 LockBits 扫一遍太贵，纯黑窗口连抽样都是黑的
        int n = 0;
        for (int i = 0; i < 6; i++)
        {
            var p = b.GetPixel(b.Width * (i + 1) / 7, b.Height * (i + 1) / 7);
            if (p.R > 8 || p.G > 8 || p.B > 8) n++;
        }
        return n == 0;
    }

    static readonly ImageCodecInfo JpegEnc =
        Array.Find(ImageCodecInfo.GetImageEncoders(), c => c!.FormatID == ImageFormat.Jpeg.Guid)!;

    static byte[] Jpeg(Bitmap b, long quality)
    {
        using var ms = new System.IO.MemoryStream(65536);
        using var ep = new EncoderParameters(1);
        ep.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, quality);
        b.Save(ms, JpegEnc, ep);
        return ms.ToArray();
    }
}
