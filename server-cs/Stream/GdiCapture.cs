using System;
using System.Drawing;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;

namespace MonitorX.Stream;

/// <summary>
/// GDI 抓屏兜底实现：CopyFromScreen 抓主显示器整屏（风格同 Collect/WinShot）。
/// DXGI Desktop Duplication 不可用（远程会话/驱动问题/初始化失败）时引擎切到这里。
///
/// 变化检测：DXGI 天然只在画面变化时给帧，GDI 没有这个能力，所以这里对
/// 采样网格做廉价 FNV-1a 哈希，与上一帧相同就返回 false（无新帧），
/// 避免静止桌面白白编码 30fps。轮询节奏由调用方（引擎）按 33ms 给。
/// </summary>
public sealed class GdiCapture : IScreenCapture
{
    readonly Rectangle _bounds;
    readonly Bitmap _bmp;
    readonly Graphics _gfx;
    ulong _lastHash;
    bool _haveHash;
    bool _disposed;

    public int Width => _bounds.Width;
    public int Height => _bounds.Height;

    public GdiCapture()
    {
        var screen = Screen.PrimaryScreen
            ?? throw new InvalidOperationException("没有主显示器");
        _bounds = screen.Bounds;
        if (_bounds.Width <= 0 || _bounds.Height <= 0)
            throw new InvalidOperationException("主显示器尺寸异常");
        _bmp = new Bitmap(_bounds.Width, _bounds.Height, PixelFormat.Format32bppArgb);
        _gfx = Graphics.FromImage(_bmp);
    }

    public bool TryGrab(int timeoutMs, out BgraFrame frame)
    {
        frame = null!;
        if (_disposed) throw new ObjectDisposedException(nameof(GdiCapture));

        // GDI 没有「等新帧」的概念：timeoutMs 只用来节流轮询，避免忙等烧 CPU。
        // 引擎按 33ms 节奏调用，这里最多再睡掉剩余时间的一小段即可。
        if (timeoutMs > 0) Thread.Sleep(Math.Min(timeoutMs, 5));

        _gfx.CopyFromScreen(_bounds.X, _bounds.Y, 0, 0, _bounds.Size, CopyPixelOperation.SourceCopy);

        var rect = new Rectangle(0, 0, _bounds.Width, _bounds.Height);
        var data = _bmp.LockBits(rect, ImageLockMode.ReadOnly, PixelFormat.Format32bppArgb);
        try
        {
            int w = _bounds.Width, h = _bounds.Height;
            var buf = new byte[w * 4 * h];
            if (data.Stride == w * 4)
            {
                Marshal.Copy(data.Scan0, buf, 0, buf.Length);
            }
            else
            {
                for (int y = 0; y < h; y++)
                    Marshal.Copy(data.Scan0 + y * data.Stride, buf, y * w * 4, w * 4);
            }

            var hash = SampleHash(buf, w, h);
            if (_haveHash && hash == _lastHash) return false;   // 画面没变，不编码
            _lastHash = hash;
            _haveHash = true;

            frame = new BgraFrame { Data = buf, Width = w, Height = h };
            return true;
        }
        finally
        {
            _bmp.UnlockBits(data);
        }
    }

    /// <summary>采样网格哈希：步长约 64px，抽到的 BGRA 四字节整词进 FNV-1a。</summary>
    static ulong SampleHash(byte[] buf, int w, int h)
    {
        ulong hash = 1469598103934665603UL;
        int stepX = Math.Max(1, w / 32);
        int stepY = Math.Max(1, h / 32);
        for (int y = stepY / 2; y < h; y += stepY)
        {
            int row = y * w * 4;
            for (int x = stepX / 2; x < w; x += stepX)
            {
                int i = row + x * 4;
                uint px = (uint)(buf[i] | (buf[i + 1] << 8) | (buf[i + 2] << 16) | (buf[i + 3] << 24));
                hash ^= px;
                hash *= 1099511628211UL;
            }
        }
        return hash;
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        try { _gfx.Dispose(); } catch { }
        try { _bmp.Dispose(); } catch { }
    }
}
