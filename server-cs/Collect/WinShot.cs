using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;
using MonitorX.Core;

namespace MonitorX.Collect;

/// <summary>
/// 窗口镜像：列可见顶层窗口 + 抓窗口画面转 JPEG（手机 Mirror 页轮询拉图）。
///
/// 抓图策略：默认走 WGC（Windows Graphics Capture，直接读 DWM 合成的窗口表面），
/// 不调 PrintWindow（高频 PrintWindow 会让物理屏闪），也不怕窗口被遮挡或在屏幕外。
/// 最小化窗口通过屏外租赁临时恢复并挪到屏幕外后，同样用 WGC 抓图；WGC 失败时才回退屏幕拷贝（仅可见窗口）。
/// </summary>
public static class WinShot
{
    const int GWL_EXSTYLE = -20;
    const long WS_EX_TOOLWINDOW = 0x80;
    const uint PW_RENDERFULLCONTENT = 2;
    const int DWMWA_CLOAKED = 14;
    const int DWMWA_EXTENDED_FRAME_BOUNDS = 9;

    const int SW_MINIMIZE = 6;
    const int SW_SHOWNOACTIVATE = 4;
    const int SW_SHOWMAXIMIZED = 3;
    const uint SWP_NOZORDER = 0x4;
    const uint SWP_NOACTIVATE = 0x10;
    const uint SWP_SHOWWINDOW = 0x40;
    const uint SWP_NOREDRAW = 0x8;

    delegate bool EnumProc(IntPtr hWnd, IntPtr lParam);

    [DllImport("user32.dll")] static extern bool EnumWindows(EnumProc cb, IntPtr lParam);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr hWnd);
    [DllImport("user32.dll")] static extern bool IsIconic(IntPtr hWnd);
    [DllImport("user32.dll")] static extern bool IsWindow(IntPtr hWnd);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetWindowText(IntPtr hWnd, StringBuilder s, int max);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int GetWindowTextLength(IntPtr hWnd);
    [DllImport("user32.dll")] static extern bool GetWindowRect(IntPtr hWnd, out RECT r);
    [DllImport("user32.dll")] static extern bool PrintWindow(IntPtr hWnd, IntPtr hdc, uint flags);
    [DllImport("user32.dll")] static extern IntPtr GetWindowThreadProcessId(IntPtr hWnd, out uint pid);
    [DllImport("user32.dll")] static extern int GetWindowLong(IntPtr hWnd, int idx);
    [DllImport("user32.dll")] static extern bool ShowWindow(IntPtr hWnd, int cmd);
    [DllImport("user32.dll")] static extern bool SetWindowPos(IntPtr hWnd, IntPtr after, int x, int y, int cx, int cy, uint flags);
    [DllImport("user32.dll")] static extern bool GetWindowPlacement(IntPtr hWnd, ref WINDOWPLACEMENT wp);
    [DllImport("user32.dll")] static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] static extern IntPtr GetAncestor(IntPtr hWnd, uint flags);
    [DllImport("user32.dll")] static extern int GetSystemMetrics(int idx);
    [DllImport("dwmapi.dll")] static extern int DwmGetWindowAttribute(IntPtr hWnd, int attr, out int val, int size);
    [DllImport("dwmapi.dll")] static extern int DwmGetWindowAttribute(IntPtr hWnd, int attr, out RECT val, int size);

    [StructLayout(LayoutKind.Sequential)]
    struct RECT { public int L, T, R, B; }

    [StructLayout(LayoutKind.Sequential)]
    struct POINT { public int X, Y; }

    [StructLayout(LayoutKind.Sequential)]
    struct WINDOWPLACEMENT
    {
        public int length, flags, showCmd;
        public POINT ptMin, ptMax;
        public RECT rcNormal;
    }

    // ── 最小化窗口的临时租赁：恢复成屏外窗口才能拿到画面 ──
    // PrintWindow 对最小化窗口只返回黑图；把窗口恢复但不激活并挪到屏幕外，
    // 它就会正常渲染，抓完在手机端停止请求 2.5 秒后放回原位并重新最小化。
    sealed class Lease
    {
        public long At;
        public RECT Normal;
        public bool Max;
    }

    static readonly Dictionary<long, Lease> leases = new();
    static readonly object LeaseGate = new();
    static readonly System.Threading.Timer leaseTimer = new(CleanLeases, null, 1000, 250);

    static WinShot()
    {
        // 正常退出时把租赁中的窗口还回去；进程被强杀时靠下次启动的 RecoverStranded 兜底
        AppDomain.CurrentDomain.ProcessExit += (_, _) =>
        {
            List<KeyValuePair<long, Lease>> all;
            lock (LeaseGate) { all = new(leases); leases.Clear(); }
            foreach (var kv in all) ToMinimized((IntPtr)kv.Key, kv.Value);
        };
    }

    /// <summary>启动时清理上次运行留在屏幕外的窗口。
    /// 进程被强杀会丢掉租赁记录，窗口就永远卡在屏幕外（点任务栏也看不到），必须救回来。</summary>
    public static void RecoverStranded()
    {
        int sw = GetSystemMetrics(0), sh = GetSystemMetrics(1);
        if (sw <= 0 || sh <= 0) return;
        EnumWindows((h, _) =>
        {
            if (!IsWindowVisible(h) || IsIconic(h)) return true;
            if (!GetWindowRect(h, out var r)) return true;
            if (r.L > -5000 && r.T > -5000) return true;
            int w = r.R - r.L, hh = r.B - r.T;
            if (w <= 0 || hh <= 0) return true;
            int x = Math.Max(0, (sw - w) / 2), y = Math.Max(0, (sh - hh) / 2);
            SetWindowPos(h, IntPtr.Zero, x, y, w, hh, SWP_NOZORDER | SWP_NOACTIVATE);
            Log.Info($"归还屏幕外窗口 {w}x{hh}");
            return true;
        }, IntPtr.Zero);
    }

    static bool IsForeground(IntPtr h)
    {
        var fg = GetForegroundWindow();
        if (fg == IntPtr.Zero) return false;
        return fg == h || GetAncestor(fg, 2) == h;   // GA_ROOT：模态对话框也算
    }

    static bool IsOffscreen(IntPtr h)
    {
        if (!GetWindowRect(h, out var r)) return false;
        return r.L < -5000;
    }

    static void CleanLeases(object? _)
    {
        var done = new List<Lease>();
        var hs = new List<IntPtr>();
        long now = Environment.TickCount64;
        lock (LeaseGate)
        {
            foreach (var kv in leases)
            {
                var h = (IntPtr)kv.Key;
                // 用户自己把窗口调出来（前台）、窗口关了、手机端停了：都归还
                if (!IsWindow(h) || IsForeground(h) || now - kv.Value.At > 2500)
                {
                    done.Add(kv.Value);
                    hs.Add(h);
                }
            }
            for (int i = 0; i < hs.Count; i++) leases.Remove((long)hs[i]);
        }
        for (int i = 0; i < hs.Count; i++)
        {
            var h = hs[i];
            if (!IsWindow(h)) continue;
            if (IsForeground(h)) { ToVisible(h, done[i], true); continue; }
            if (!IsIconic(h) && !IsOffscreen(h)) continue;   // 用户已经把它放回屏幕里用了，别动
            ToMinimized(h, done[i]);
        }
    }

    /// <summary>把窗口放回原来的位置；maximize 时恢复原来的最大化状态。</summary>
    static void ToVisible(IntPtr h, Lease l, bool maximize)
    {
        var r = l.Normal;
        SetWindowPos(h, IntPtr.Zero, r.L, r.T, r.R - r.L, r.B - r.T, SWP_NOZORDER | SWP_NOACTIVATE);
        if (maximize && l.Max) ShowWindow(h, SW_SHOWMAXIMIZED);
    }

    static void ToMinimized(IntPtr h, Lease l)
    {
        if (!IsWindow(h)) return;
        var r = l.Normal;
        // 先把还原位置放回原处，再最小化；否则用户下次从任务栏恢复时窗口会跑到屏幕外
        SetWindowPos(h, IntPtr.Zero, r.L, r.T, r.R - r.L, r.B - r.T,
            SWP_NOZORDER | SWP_NOACTIVATE | SWP_NOREDRAW);
        if (!IsIconic(h)) ShowWindow(h, SW_MINIMIZE);
    }

    static bool EnsureOffscreen(IntPtr h)
    {
        var wp = new WINDOWPLACEMENT { length = Marshal.SizeOf<WINDOWPLACEMENT>() };
        if (!GetWindowPlacement(h, ref wp)) return false;
        var r = wp.rcNormal;
        int w = r.R - r.L, hh = r.B - r.T;
        if (w <= 0 || hh <= 0) return false;

        bool show;
        lock (LeaseGate)
        {
            if (leases.TryGetValue((long)h, out var l))
            {
                l.At = Environment.TickCount64;
                // 租赁中又被用户最小化了：重新挪出去
                show = IsIconic(h) || !IsOffscreen(h);
            }
            else
            {
                leases[(long)h] = new Lease
                {
                    At = Environment.TickCount64, Normal = r, Max = wp.showCmd == SW_SHOWMAXIMIZED
                };
                show = true;
            }
        }
        if (show)
        {
            ShowWindow(h, SW_SHOWNOACTIVATE);
            SetWindowPos(h, IntPtr.Zero, -24000, -24000, w, hh, SWP_NOZORDER | SWP_NOACTIVATE | SWP_SHOWWINDOW);
            System.Threading.Thread.Sleep(120);   // 让窗口先画出来，否则第一帧是黑的
        }
        return true;
    }

    // ── 窗口列表 ──

    /// <summary>可见顶层窗口快照：Z 序在前的排前（EnumWindows 本身就是 Z 序）。
    /// 最小化窗口也列出来 —— 选中后走屏外租赁抓图，手机上照样能看。</summary>
    public static string ListJson()
    {
        var sb = new StringBuilder(2048);
        sb.Append("{\"wins\":[");
        bool first = true;
        uint me = (uint)Environment.ProcessId;
        EnumWindows((h, _) =>
        {
            if (!IsWindowVisible(h)) return true;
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

    public static bool Exists(long hwnd) => IsWindow((IntPtr)hwnd);

    /// <summary>抓窗口画面，等比缩到宽 ≤ targetW 的 JPEG。窗口没了返回 null。
    /// useCache=false 给串流用：每帧都要新图，不能吃 120ms 内的缓存。</summary>
    public static byte[]? Shot(long hwnd, int targetW, bool useCache = true)
    {
        if (useCache)
        {
            lock (Gate)
            {
                if (cache is not null && cacheH == hwnd && Environment.TickCount64 - cacheAt < 120)
                    return cache;
            }
        }

        var h = (IntPtr)hwnd;
        if (!IsWindow(h)) return null;
        // 用户自己把窗口调回前台：立刻归还位置，不能让它卡在屏幕外或反复闪
        bool leased;
        lock (LeaseGate) leased = leases.ContainsKey(hwnd);
        if (leased && IsForeground(h))
        {
            Lease? l = null;
            lock (LeaseGate)
                if (leases.TryGetValue(hwnd, out var x)) { leases.Remove(hwnd); l = x; }
            if (l is not null) ToVisible(h, l, true);
            leased = false;
        }
        // 最小化或正在租赁中：确保租赁有效并续期（旧版只在 IsIconic 为 true 时续租，
        // 窗口恢复后 IsIconic 变 false → 2.5s 后又被最小化 → 下一帧又恢复，死循环震荡闪屏）
        bool isLeased = leased;
        if (!isLeased && IsIconic(h))
        {
            if (!EnsureOffscreen(h)) return null;
            lock (LeaseGate) isLeased = leases.ContainsKey(hwnd);
        }
        else if (isLeased)
        {
            if (!EnsureOffscreen(h)) return null;
        }

        byte[]? jpg = null;
        try
        {
            using var scaled = WgcCapture.Grab(hwnd, targetW);
            if (scaled is not null)
            {
                jpg = Jpeg(scaled, 62);
            }
            else if (!isLeased)
            {
                // 非租赁窗口且 WGC 暂未出图时，若窗口在屏幕可见区域，可回退纯屏幕 BitBlt（不闪屏）
                RECT r = default;
                bool have = false;
                if (DwmGetWindowAttribute(h, DWMWA_EXTENDED_FRAME_BOUNDS, out RECT fr, Marshal.SizeOf<RECT>()) == 0)
                {
                    r = fr;
                    have = r.R > r.L && r.B > r.T;
                }
                if (!have && !GetWindowRect(h, out r)) return null;
                int w = r.R - r.L, hh = r.B - r.T;
                if (w <= 0 || hh <= 0 || w > 8192 || hh > 8192) return null;

                var vs = System.Windows.Forms.SystemInformation.VirtualScreen;
                var clip = Rectangle.Intersect(new Rectangle(r.L, r.T, w, hh), vs);
                if (clip.Width <= 0 || clip.Height <= 0) return null;
                int tw = Math.Min(targetW, w);
                int th = Math.Max(1, (int)((long)hh * tw / w));

                using var full = new Bitmap(w, hh, PixelFormat.Format24bppRgb);
                using (var g = Graphics.FromImage(full))
                {
                    g.Clear(Color.FromArgb(245, 245, 243));
                    g.CopyFromScreen(clip.X, clip.Y, clip.X - r.L, clip.Y - r.T, clip.Size);
                }
                using var small = new Bitmap(full, tw, th);
                jpg = Jpeg(small, 62);
            }
            else
            {
                // 租赁窗口 WGC 还没出首帧，返回 null 让上层短暂重试，绝不调 PrintWindow
                return null;
            }
        }
        catch (Exception e)
        {
            Core.Log.Info("winshot 失败 h=" + hwnd + "：" + e.GetType().Name + " " + e.Message);
            return null;
        }

        if (useCache)
        {
            lock (Gate)
            {
                cache = jpg;
                cacheH = hwnd;
                cacheAt = Environment.TickCount64;
            }
        }
        return jpg;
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
