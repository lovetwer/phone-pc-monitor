using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using System.Threading;
using Windows.Graphics;
using Windows.Graphics.Capture;
using Windows.Graphics.DirectX;
using Windows.Graphics.DirectX.Direct3D11;
using WinRT;

namespace MonitorX.Collect;

/// <summary>
/// Windows Graphics Capture (WGC) 抓窗口：直接读取窗口在 DWM 的合成表面。
/// 对比旧方案：
///  - PrintWindow(PW_RENDERFULLCONTENT) 每帧强拉窗口离屏重绘，在 AMD/FreeSync 机器上会让物理屏闪；
///  - CopyFromScreen 屏幕拷贝在窗口被遮挡或挪到屏幕外时拍不到真实内容；
///  - WGC 不触发窗口重绘、不受遮挡影响，屏幕外窗口也能拿到干净的画面，且画面静止时不占 CPU。
/// </summary>
public static class WgcCapture
{
    const uint D3D11_SDK_VERSION = 7;
    const uint D3D_DRIVER_TYPE_HARDWARE = 1;
    const int DXGI_FORMAT_B8G8R8A8_UNORM = 87;
    const int D3D11_USAGE_STAGING = 3;
    const uint D3D11_CPU_ACCESS_READ = 0x20000;
    const uint D3D11_MAP_READ = 1;

    static Guid IID_IDXGIDevice = new("54ec77fa-1377-44e6-8c32-88fd5f44c84c");
    static Guid IID_ID3D11Texture2D = new("6f15aaf2-d208-4e89-9ab4-489535d34f9c");
    static Guid IID_DxgiInterfaceAccess = new("A9B3D012-3DF2-4EE3-B8D1-8695F457D3C1");
    static Guid IID_IGraphicsCaptureItemInterop = new("3628E81B-3CAC-4C60-B7F4-23CE0E0C3356");
    static Guid IID_IGraphicsCaptureItem = new("79c3f95b-31f7-4ec2-a464-632ef5d30760");

    [DllImport("d3d11.dll")]
    static extern int D3D11CreateDevice(IntPtr adapter, uint driverType, IntPtr software, uint flags,
        uint[]? featureLevels, uint numFeatureLevels, uint sdkVersion,
        out IntPtr device, out uint featureLevel, out IntPtr context);

    [DllImport("d3d11.dll")]
    static extern int CreateDirect3D11DeviceFromDXGIDevice(IntPtr dxgiDevice, out IntPtr graphicsDevice);

    [DllImport("combase.dll")]
    static extern int WindowsCreateString([MarshalAs(UnmanagedType.LPWStr)] string s, uint len, out IntPtr hstr);

    [DllImport("combase.dll")]
    static extern int WindowsDeleteString(IntPtr hstr);

    [DllImport("combase.dll")]
    static extern int RoGetActivationFactory(IntPtr hstr, ref Guid iid, out IntPtr factory);

    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate int QIDel(IntPtr self, ref Guid iid, out IntPtr obj);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate uint RelDel(IntPtr self);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate int CreateForWindowDel(IntPtr self, IntPtr hwnd, ref Guid iid, out IntPtr res);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate int CreateTex2DDel(IntPtr self, ref D3D11_TEXTURE2D_DESC desc, IntPtr initData, out IntPtr tex);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate void CopyResourceDel(IntPtr self, IntPtr dst, IntPtr src);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate int MapDel(IntPtr self, IntPtr res, uint sub, uint mapType, uint flags, out MappedSub m);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate void UnmapDel(IntPtr self, IntPtr res, uint sub);
    [UnmanagedFunctionPointer(CallingConvention.StdCall)]
    delegate int GetInterfaceDel(IntPtr self, ref Guid iid, out IntPtr p);

    static T V<T>(IntPtr obj, int slot) where T : class
    {
        IntPtr vt = Marshal.ReadIntPtr(obj);
        IntPtr fn = Marshal.ReadIntPtr(vt, slot * IntPtr.Size);
        return Marshal.GetDelegateForFunctionPointer<T>(fn);
    }

    [StructLayout(LayoutKind.Sequential)]
    struct D3D11_TEXTURE2D_DESC
    {
        public uint Width, Height, MipLevels, ArraySize;
        public int Format;
        public uint SampleCount, SampleQuality;
        public int Usage;
        public uint BindFlags, CPUAccessFlags, MiscFlags;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct MappedSub { public IntPtr Data; public uint RowPitch, DepthPitch; }

    // D3D11 immediate context 非线程安全，所有 CreateTexture2D/CopyResource/Map 统一串行
    static readonly object D3dLock = new();
    static IntPtr d3d, ctx;
    static IDirect3DDevice? sharedWinRtDevice;
    static readonly object InitLock = new();
    static bool initTried;

    static readonly Dictionary<long, Entry> sessions = new();
    static readonly Dictionary<long, long> failUntil = new();
    static readonly object SessionsLock = new();
    static readonly System.Threading.Timer cleanTimer = new(CleanupIdle, null, 5000, 5000);

    sealed class Entry
    {
        public long Hwnd;
        public readonly object Sync = new();
        public GraphicsCaptureItem? Item;
        public Direct3D11CaptureFramePool? Pool;
        public GraphicsCaptureSession? Session;
        public IntPtr Staging;
        public uint Sw, Sh;
        public int PoolW, PoolH;
        public Bitmap? Bmp;
        public long LastUsed;
        public volatile bool Disposed;

        public void Dispose()
        {
            Disposed = true;
            try { Session?.Dispose(); } catch { }
            try { Pool?.Dispose(); } catch { }
            if (Staging != IntPtr.Zero)
            {
                try { V<RelDel>(Staging, 2)(Staging); } catch { }
                Staging = IntPtr.Zero;
            }
            lock (Sync)
            {
                try { Bmp?.Dispose(); } catch { }
                Bmp = null;
            }
        }
    }

    static bool EnsureDevice()
    {
        lock (InitLock)
        {
            if (sharedWinRtDevice != null) return true;
            if (initTried) return false;
            initTried = true;
            try
            {
                if (!GraphicsCaptureSession.IsSupported()) return false;
                int hr = D3D11CreateDevice(IntPtr.Zero, D3D_DRIVER_TYPE_HARDWARE, IntPtr.Zero, 0,
                    null, 0, D3D11_SDK_VERSION, out d3d, out _, out ctx);
                if (hr < 0 || d3d == IntPtr.Zero || ctx == IntPtr.Zero) return false;
                Guid dxgiIid = IID_IDXGIDevice;
                hr = V<QIDel>(d3d, 0)(d3d, ref dxgiIid, out IntPtr dxgi);
                if (hr < 0 || dxgi == IntPtr.Zero) return false;
                hr = CreateDirect3D11DeviceFromDXGIDevice(dxgi, out IntPtr d3dWinRtPtr);
                V<RelDel>(dxgi, 2)(dxgi);
                if (hr < 0 || d3dWinRtPtr == IntPtr.Zero) return false;
                sharedWinRtDevice = MarshalInterface<IDirect3DDevice>.FromAbi(d3dWinRtPtr);
                V<RelDel>(d3dWinRtPtr, 2)(d3dWinRtPtr);
                return true;
            }
            catch (Exception e)
            {
                Core.Log.Info("WGC 初始化 D3D11 失败: " + e.Message);
                return false;
            }
        }
    }

    /// <summary>抓窗口最新一帧，等比缩放到宽 tw（不放大），返回 Bitmap（调用方负责 Dispose）。
    /// 尚未收到首帧或会话创建失败时返回 null。</summary>
    public static Bitmap? Grab(long hwnd, int targetW)
    {
        if (!EnsureDevice()) return null;
        long now = Environment.TickCount64;
        lock (SessionsLock)
            if (failUntil.TryGetValue(hwnd, out var until) && now < until) return null;

        Entry? e = GetOrCreateEntry(hwnd, now);
        if (e is null) return null;

        lock (e.Sync)
        {
            e.LastUsed = now;
            if (e.Disposed || e.Bmp is null || e.Bmp.Width < 16 || e.Bmp.Height < 16)
                return null;
            int tw = Math.Min(targetW, e.Bmp.Width);
            int th = Math.Max(1, (int)((long)e.Bmp.Height * tw / e.Bmp.Width));
            var dst = new Bitmap(tw, th, PixelFormat.Format24bppRgb);
            using (var g = Graphics.FromImage(dst))
            {
                g.DrawImage(e.Bmp, 0, 0, tw, th);
            }
            return dst;
        }
    }

    static Entry? GetOrCreateEntry(long hwnd, long now)
    {
        lock (SessionsLock)
        {
            if (sessions.TryGetValue(hwnd, out var existing) && !existing.Disposed)
                return existing;
            try
            {
                string cls = "Windows.Graphics.Capture.GraphicsCaptureItem";
                WindowsCreateString(cls, (uint)cls.Length, out IntPtr hstr);
                int hr = RoGetActivationFactory(hstr, ref IID_IGraphicsCaptureItemInterop, out IntPtr interop);
                WindowsDeleteString(hstr);
                if (hr < 0 || interop == IntPtr.Zero) return null;

                Guid itemIid = IID_IGraphicsCaptureItem;
                hr = V<CreateForWindowDel>(interop, 3)(interop, (IntPtr)hwnd, ref itemIid, out IntPtr itemPtr);
                V<RelDel>(interop, 2)(interop);
                if (hr < 0 || itemPtr == IntPtr.Zero)
                {
                    Core.Log.Info($"WGC CreateForWindow h={hwnd} 失败 0x{hr:X8}");
                    failUntil[hwnd] = now + 15000;
                    return null;
                }

                var item = MarshalInterface<GraphicsCaptureItem>.FromAbi(itemPtr);
                V<RelDel>(itemPtr, 2)(itemPtr);

                var e = new Entry
                {
                    Hwnd = hwnd,
                    Item = item,
                    LastUsed = now,
                    PoolW = Math.Max(64, item.Size.Width),
                    PoolH = Math.Max(64, item.Size.Height)
                };
                e.Pool = Direct3D11CaptureFramePool.CreateFreeThreaded(sharedWinRtDevice!,
                    DirectXPixelFormat.B8G8R8A8UIntNormalized, 2,
                    new SizeInt32 { Width = e.PoolW, Height = e.PoolH });
                e.Pool.FrameArrived += OnFrameArrived;
                e.Session = e.Pool.CreateCaptureSession(item);
                try { e.Session.IsCursorCaptureEnabled = false; } catch { }
                e.Session.StartCapture();
                sessions[hwnd] = e;
                return e;
            }
            catch (Exception ex)
            {
                Core.Log.Info($"WGC 创建会话 h={hwnd} 异常: {ex.GetType().Name} {ex.Message}");
                failUntil[hwnd] = now + 15000;
                return null;
            }
        }
    }

    static void OnFrameArrived(Direct3D11CaptureFramePool sender, object args)
    {
        Entry? self = null;
        lock (SessionsLock)
        {
            foreach (var kv in sessions)
                if (ReferenceEquals(kv.Value.Pool, sender)) { self = kv.Value; break; }
        }
        if (self is null || self.Disposed) return;

        Direct3D11CaptureFrame? best = null;
        try
        {
            // 排空队列只处理最新一帧，积压的旧帧直接丢掉，降低延迟和 CPU
            while (true)
            {
                var f = sender.TryGetNextFrame();
                if (f is null) break;
                best?.Dispose();
                best = f;
            }
            if (best is null || self.Disposed) return;

            var sz = best.ContentSize;
            // 窗口拖动/最小化过程中会出现 1x1 之类的过渡小表面，忽略掉保留上一帧好图
            if (sz.Width < 32 || sz.Height < 32) return;

            lock (self.Sync)
            {
                if (self.Disposed) return;
                if ((Math.Abs(sz.Width - self.PoolW) > 4 || Math.Abs(sz.Height - self.PoolH) > 4))
                {
                    self.Pool!.Recreate(sharedWinRtDevice!,
                        DirectXPixelFormat.B8G8R8A8UIntNormalized, 2,
                        new SizeInt32 { Width = sz.Width, Height = sz.Height });
                    self.PoolW = sz.Width;
                    self.PoolH = sz.Height;
                }
                CopySurfaceToBitmapLocked(self, best, sz.Width, sz.Height);
            }
        }
        catch (Exception e)
        {
            Core.Log.Info("WGC 收帧异常: " + e.Message);
        }
        finally
        {
            best?.Dispose();
        }
    }

    static void CopySurfaceToBitmapLocked(Entry self, Direct3D11CaptureFrame frame, int w, int h)
    {
        lock (D3dLock)
        {
            IntPtr surfObj = ((IWinRTObject)frame.Surface).NativeObject.ThisPtr;
            Guid accIid = IID_DxgiInterfaceAccess;
            int hr = V<QIDel>(surfObj, 0)(surfObj, ref accIid, out IntPtr acc);
            if (hr < 0 || acc == IntPtr.Zero) return;
            hr = V<GetInterfaceDel>(acc, 3)(acc, ref IID_ID3D11Texture2D, out IntPtr tex);
            V<RelDel>(acc, 2)(acc);
            if (hr < 0 || tex == IntPtr.Zero) return;

            try
            {
                uint uw = (uint)w, uh = (uint)h;
                if (self.Staging == IntPtr.Zero || self.Sw != uw || self.Sh != uh)
                {
                    if (self.Staging != IntPtr.Zero) { V<RelDel>(self.Staging, 2)(self.Staging); self.Staging = IntPtr.Zero; }
                    var desc = new D3D11_TEXTURE2D_DESC
                    {
                        Width = uw, Height = uh, MipLevels = 1, ArraySize = 1,
                        Format = DXGI_FORMAT_B8G8R8A8_UNORM,
                        SampleCount = 1, SampleQuality = 0,
                        Usage = D3D11_USAGE_STAGING, BindFlags = 0,
                        CPUAccessFlags = D3D11_CPU_ACCESS_READ, MiscFlags = 0
                    };
                    hr = V<CreateTex2DDel>(d3d, 5)(d3d, ref desc, IntPtr.Zero, out self.Staging);
                    if (hr < 0 || self.Staging == IntPtr.Zero) return;
                    self.Sw = uw; self.Sh = uh;
                }

                V<CopyResourceDel>(ctx, 47)(ctx, self.Staging, tex);
                if (V<MapDel>(ctx, 14)(ctx, self.Staging, 0, D3D11_MAP_READ, 0, out var m) != 0)
                    return;

                try
                {
                    var bmp = new Bitmap(w, h, PixelFormat.Format32bppRgb);
                    var bd = bmp.LockBits(new Rectangle(0, 0, w, h), ImageLockMode.WriteOnly, PixelFormat.Format32bppRgb);
                    int rowBytes = w * 4;
                    byte[] row = new byte[rowBytes];
                    try
                    {
                        for (int y = 0; y < h; y++)
                        {
                            Marshal.Copy(m.Data + y * (int)m.RowPitch, row, 0, rowBytes);
                            Marshal.Copy(row, 0, bd.Scan0 + y * bd.Stride, rowBytes);
                        }
                    }
                    finally { bmp.UnlockBits(bd); }

                    self.Bmp?.Dispose();
                    self.Bmp = bmp;
                }
                finally
                {
                    V<UnmapDel>(ctx, 15)(ctx, self.Staging, 0);
                }
            }
            finally
            {
                V<RelDel>(tex, 2)(tex);
            }
        }
    }

    static void CleanupIdle(object? _)
    {
        long now = Environment.TickCount64;
        var toRemove = new List<long>();
        var toDispose = new List<Entry>();
        lock (SessionsLock)
        {
            foreach (var kv in sessions)
            {
                // 超过 8 秒没人看（手机已切走/退出）就关掉 WGC 会话，释放显存
                if (now - kv.Value.LastUsed > 8000)
                {
                    toRemove.Add(kv.Key);
                    toDispose.Add(kv.Value);
                }
            }
            foreach (var k in toRemove) sessions.Remove(k);
            // 防止失败窗口的退避表无限增长
            if (failUntil.Count > 256)
            {
                var oldKeys = new List<long>();
                foreach (var kv in failUntil) if (now > kv.Value) oldKeys.Add(kv.Key);
                foreach (var k in oldKeys) failUntil.Remove(k);
            }
        }
        foreach (var e in toDispose) e.Dispose();
    }

    /// <summary>进程退出前释放所有会话（正常退出路径）。</summary>
    public static void ShutdownAll()
    {
        List<Entry> all = new();
        lock (SessionsLock)
        {
            foreach (var kv in sessions) all.Add(kv.Value);
            sessions.Clear();
        }
        foreach (var e in all) e.Dispose();
    }
}
