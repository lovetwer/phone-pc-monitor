using System;
using System.Runtime.InteropServices;

namespace MonitorX.Stream;

/// <summary>
/// DXGI Desktop Duplication 抓屏（d3d11.dll / dxgi.dll COM 互操作，无第三方库）。
///
/// 设计约定：初始化或运行期任何一步失败都抛异常，StreamEngine 捕获后本会话
/// 永久降级 GdiCapture —— 宁可抛也不要吞错误装没事。
///
/// COM vtable 声明原则：每个接口只声明到最后一个要调用的方法为止，前面的方法
/// 按顺序用占位声明补齐（参数 IntPtr 凑数、永不调用），保证目标方法落在正确槽位。
/// 槽位计数（从 IUnknown 之后数，即声明序号）：
///   IDXGIFactory1.EnumAdapters1        = 第 10 个声明（IDXGIObject 4 + IDXGIFactory 5 之后）
///   IDXGIAdapter1.EnumOutputs          = 第 5 个声明（IDXGIObject 4 之后）
///   IDXGIOutput1.DuplicateOutput       = 第 19 个声明（IDXGIObject 4 + IDXGIOutput 11 + Output1 前 3）
///   IDXGIOutputDuplication.GetDesc     = 第 5 个声明（IDXGIObject 4 之后）
///   IDXGIOutputDuplication.AcquireNextFrame = 第 6 个
///   IDXGIOutputDuplication.MapDesktopSurface = 第 9 个
///   IDXGIOutputDuplication.ReleaseFrame = 第 11 个
///   ID3D11Device.CreateTexture2D       = 第 2 个声明（CreateBuffer 之后）
///   ID3D11DeviceContext.Map / Unmap    = 上下文自有方法第 8 / 9 个
///   ID3D11DeviceContext.CopyResource   = 上下文自有方法第 41 个（前面 40 个自有方法，
///                                        最后一个是 CopySubresourceRegion）
/// </summary>
public sealed class DxgiCapture : IScreenCapture
{
    const int S_OK = 0;
    const int DXGI_ERROR_WAIT_TIMEOUT = unchecked((int)0x887A0027);
    const int DXGI_ERROR_ACCESS_LOST = unchecked((int)0x887A0026);
    const uint D3D11_CREATE_DEVICE_BGRA_SUPPORT = 0x20;
    const uint D3D11_SDK_VERSION = 7;
    const int DXGI_FORMAT_B8G8R8A8_UNORM = 87;
    const int D3D11_USAGE_STAGING = 3;
    const uint D3D11_CPU_ACCESS_READ = 0x20000;
    const int D3D11_MAP_READ = 1;

    static readonly Guid IID_IDXGIFactory1 = new("770aae78-f26f-4dba-a829-253c83d1b387");
    static readonly Guid IID_IDXGIOutput1 = new("00cddea8-939b-4a4a-a6a6-2fb58f0b340f");

    IDXGIFactory1? _factory;
    ID3D11Device? _device;
    ID3D11DeviceContext? _context;
    IDXGIOutputDuplication? _dup;
    object? _stagingTex;      // ID3D11Texture2D（staging 路径懒创建，RCW 以 object 持有）
    int _width;
    int _height;
    int _format;
    bool _disposed;

    public int Width => _width;
    public int Height => _height;

    public DxgiCapture()
    {
        int hr = CreateDXGIFactory1(ref IID_IDXGIFactory1, out IntPtr factoryPtr);
        if (hr != S_OK || factoryPtr == IntPtr.Zero) ThrowHr("CreateDXGIFactory1", hr);
        try
        {
            _factory = (IDXGIFactory1)Marshal.GetObjectForIUnknown(factoryPtr);
        }
        finally { Marshal.Release(factoryPtr); }

        hr = _factory.EnumAdapters1(0, out object adapterObj);
        if (hr != S_OK) ThrowHr("EnumAdapters1", hr);
        var adapter = (IDXGIAdapter1)adapterObj;

        hr = adapter.EnumOutputs(0, out object outputObj);
        if (hr != S_OK) ThrowHr("EnumOutputs", hr);

        // QI 到 IDXGIOutput1（RCW 之间的 cast 即 QueryInterface）
        IDXGIOutput1 output1;
        try { output1 = (IDXGIOutput1)outputObj; }
        catch (InvalidCastException e) { throw new InvalidOperationException("IDXGIOutput1 不可用", e); }

        hr = D3D11CreateDevice(adapter, 0, IntPtr.Zero, D3D11_CREATE_DEVICE_BGRA_SUPPORT,
            IntPtr.Zero, 0, D3D11_SDK_VERSION, out IntPtr devicePtr, out _, out IntPtr contextPtr);
        if (hr != S_OK) ThrowHr("D3D11CreateDevice", hr);
        try
        {
            // 先用裸 device 指针建 duplication，再把设备/上下文转成 RCW 持有
            hr = output1.DuplicateOutput(devicePtr, out object dupObj);
            if (hr != S_OK) ThrowHr("DuplicateOutput", hr);
            _dup = (IDXGIOutputDuplication)dupObj;
            _device = (ID3D11Device)Marshal.GetObjectForIUnknown(devicePtr);
            _context = (ID3D11DeviceContext)Marshal.GetObjectForIUnknown(contextPtr);
        }
        finally
        {
            Marshal.Release(devicePtr);
            Marshal.Release(contextPtr);
        }

        _dup.GetDesc(out var desc);
        _width = (int)desc.ModeDesc.Width;
        _height = (int)desc.ModeDesc.Height;
        _format = desc.ModeDesc.Format;
        if (_width <= 0 || _height <= 0)
            throw new InvalidOperationException($"Desktop Duplication 尺寸异常 {_width}x{_height}");
        // 说明：不处理 Rotation（横竖屏旋转）—— 桌面显示器正常为 Identity；
        // 若输出被旋转，画面会带旋转回来，这条已知限制记在案。

        ReleaseCom(adapterObj);
        ReleaseCom(outputObj);
    }

    public bool TryGrab(int timeoutMs, out BgraFrame frame)
    {
        frame = null!;
        if (_disposed) throw new ObjectDisposedException(nameof(DxgiCapture));
        var dup = _dup ?? throw new ObjectDisposedException(nameof(DxgiCapture));

        int hr = dup.AcquireNextFrame((uint)Math.Max(0, timeoutMs), out _, out object? resource);
        if (hr == DXGI_ERROR_WAIT_TIMEOUT) return false;
        if (hr != S_OK)
            // ACCESS_LOST（分辨率变化/全屏切换/会话切换）与其余失败一律抛，
            // 引擎据此永久降级 GDI。
            ThrowHr("AcquireNextFrame", hr);

        try
        {
            // 优先 MapDesktopSurface 直读（要求 DesktopImageInSystemMemory，
            // 集显上通常成立）；失败再走 staging 纹理。
            if (TryMapDesktopSurface(out frame)) return true;
            frame = GrabViaStaging(resource);
            return true;
        }
        finally
        {
            dup.ReleaseFrame();
            ReleaseCom(resource);
        }
    }

    bool TryMapDesktopSurface(out BgraFrame frame)
    {
        frame = null!;
        var dup = _dup!;
        int hr = dup.MapDesktopSurface(out var mapped);
        if (hr != S_OK || mapped.pBits == IntPtr.Zero) return false;
        try
        {
            var buf = new byte[_width * 4 * _height];
            if (mapped.Pitch == _width * 4)
            {
                Marshal.Copy(mapped.pBits, buf, 0, buf.Length);
            }
            else
            {
                for (int y = 0; y < _height; y++)
                    Marshal.Copy(mapped.pBits + y * mapped.Pitch, buf, y * _width * 4, _width * 4);
            }
            frame = new BgraFrame { Data = buf, Width = _width, Height = _height };
            return true;
        }
        finally
        {
            dup.UnMapDesktopSurface();
        }
    }

    BgraFrame GrabViaStaging(object? resource)
    {
        if (resource is null) throw new InvalidOperationException("AcquireNextFrame 未返回帧资源");
        var device = _device!;
        var context = _context!;

        if (_stagingTex is null)
        {
            var desc = new D3D11_TEXTURE2D_DESC
            {
                Width = (uint)_width,
                Height = (uint)_height,
                MipLevels = 1,
                ArraySize = 1,
                Format = _format != 0 ? _format : DXGI_FORMAT_B8G8R8A8_UNORM,
                SampleCount = 1,
                SampleQuality = 0,
                Usage = D3D11_USAGE_STAGING,
                BindFlags = 0,
                CPUAccessFlags = D3D11_CPU_ACCESS_READ,
                MiscFlags = 0,
            };
            int hr = device.CreateTexture2D(ref desc, IntPtr.Zero, out object tex);
            if (hr != S_OK) ThrowHr("CreateTexture2D(staging)", hr);
            _stagingTex = tex;
        }

        // dstPtr/srcPtr 各 Get 一次、最后统一 Release 一次，Map/Unmap 期间保持有效
        IntPtr dstPtr = Marshal.GetIUnknownForObject(_stagingTex);
        IntPtr srcPtr = Marshal.GetIUnknownForObject(resource);
        try
        {
            context.CopyResource(dstPtr, srcPtr);

            int mhr = context.Map(dstPtr, 0, D3D11_MAP_READ, 0, out var mappedRes);
            if (mhr != S_OK) ThrowHr("Map(staging)", mhr);
            try
            {
                var buf = new byte[_width * 4 * _height];
                if (mappedRes.RowPitch == (uint)(_width * 4))
                {
                    Marshal.Copy(mappedRes.pData, buf, 0, buf.Length);
                }
                else
                {
                    for (int y = 0; y < _height; y++)
                        Marshal.Copy(mappedRes.pData + y * (int)mappedRes.RowPitch, buf, y * _width * 4, _width * 4);
                }
                return new BgraFrame { Data = buf, Width = _width, Height = _height };
            }
            finally
            {
                context.Unmap(dstPtr, 0);
            }
        }
        finally
        {
            Marshal.Release(dstPtr);
            Marshal.Release(srcPtr);
        }
    }

    static void ThrowHr(string what, int hr) =>
        throw new InvalidOperationException($"{what} 失败 HRESULT=0x{hr:X8}");

    static void ReleaseCom(object? o)
    {
        if (o is null) return;
        try { Marshal.FinalReleaseComObject(o); } catch { }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        ReleaseCom(_stagingTex); _stagingTex = null;
        ReleaseCom(_dup); _dup = null;
        ReleaseCom(_context); _context = null;
        ReleaseCom(_device); _device = null;
        ReleaseCom(_factory); _factory = null;
    }

    // ── P/Invoke ──

    [DllImport("dxgi.dll")]
    static extern int CreateDXGIFactory1(ref Guid riid, out IntPtr ppFactory);

    [DllImport("d3d11.dll")]
    static extern int D3D11CreateDevice(
        IDXGIAdapter1 pAdapter, uint driverType, IntPtr software, uint flags,
        IntPtr pFeatureLevels, uint featureLevels, uint sdkVersion,
        out IntPtr ppDevice, out uint pFeatureLevel, out IntPtr ppImmediateContext);

    // ── 结构体 ──

    [StructLayout(LayoutKind.Sequential)]
    struct DXGI_RATIONAL { public uint Numerator; public uint Denominator; }

    [StructLayout(LayoutKind.Sequential)]
    struct DXGI_MODE_DESC
    {
        public uint Width;
        public uint Height;
        public DXGI_RATIONAL RefreshRate;
        public int Format;
        public int ScanlineOrdering;
        public int Scaling;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct DXGI_OUTDUPL_DESC
    {
        public DXGI_MODE_DESC ModeDesc;
        public uint Rotation;
        public int DesktopImageInSystemMemory;   // BOOL
    }

    [StructLayout(LayoutKind.Sequential)]
    struct DXGI_OUTDUPL_POINTER_POSITION
    {
        public int X;
        public int Y;
        public int Visible;   // BOOL
    }

    [StructLayout(LayoutKind.Sequential)]
    struct DXGI_OUTDUPL_FRAME_INFO
    {
        public long LastPresentTime;
        public long LastMouseUpdateTime;
        public uint AccumulatedFrames;
        public int RectsCoalesced;
        public int ProtectedContentMaskedOut;
        public DXGI_OUTDUPL_POINTER_POSITION PointerPosition;
        public uint TotalMetadataBufferSize;
        public uint PointerShapeBufferSize;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct DXGI_MAPPED_RECT
    {
        public int Pitch;
        public IntPtr pBits;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct RECT { public int Left; public int Top; public int Right; public int Bottom; }

    [StructLayout(LayoutKind.Sequential)]
    struct D3D11_TEXTURE2D_DESC
    {
        public uint Width;
        public uint Height;
        public uint MipLevels;
        public uint ArraySize;
        public int Format;
        public uint SampleCount;
        public uint SampleQuality;
        public int Usage;
        public uint BindFlags;
        public uint CPUAccessFlags;
        public uint MiscFlags;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct D3D11_MAPPED_SUBRESOURCE
    {
        public IntPtr pData;
        public uint RowPitch;
        public uint DepthPitch;
    }

    // ── COM 接口（只声明到最后一个要调用的方法）──

    [ComImport, Guid("770aae78-f26f-4dba-a829-253c83d1b387"),
     InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IDXGIFactory1
    {
        // IDXGIObject
        [PreserveSig] int SetPrivateData(IntPtr a, IntPtr b, IntPtr c);
        [PreserveSig] int SetPrivateDataInterface(IntPtr a, IntPtr b);
        [PreserveSig] int GetPrivateData(IntPtr a, IntPtr b, IntPtr c);
        [PreserveSig] int GetParent(IntPtr a, IntPtr b);
        // IDXGIFactory
        [PreserveSig] int CreateSoftwareAdapter(IntPtr a, IntPtr b);
        [PreserveSig] int EnumAdapters(IntPtr a, IntPtr b);
        [PreserveSig] int MakeWindowAssociation(IntPtr a, IntPtr b);
        [PreserveSig] int GetWindowAssociation(IntPtr a);
        [PreserveSig] int CreateSwapChain(IntPtr a, IntPtr b, IntPtr c);
        // IDXGIFactory1
        [PreserveSig] int EnumAdapters1(uint adapter, out object ppAdapter);
    }

    [ComImport, Guid("29038f61-3839-4626-91fd-086879011a05"),
     InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IDXGIAdapter1
    {
        // IDXGIObject
        [PreserveSig] int SetPrivateData(IntPtr a, IntPtr b, IntPtr c);
        [PreserveSig] int SetPrivateDataInterface(IntPtr a, IntPtr b);
        [PreserveSig] int GetPrivateData(IntPtr a, IntPtr b, IntPtr c);
        [PreserveSig] int GetParent(IntPtr a, IntPtr b);
        // IDXGIAdapter
        [PreserveSig] int EnumOutputs(uint output, out object ppOutput);
    }

    [ComImport, Guid("00cddea8-939b-4a4a-a6a6-2fb58f0b340f"),
     InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IDXGIOutput1
    {
        // IDXGIObject (4)
        [PreserveSig] int SetPrivateData(IntPtr a, IntPtr b, IntPtr c);
        [PreserveSig] int SetPrivateDataInterface(IntPtr a, IntPtr b);
        [PreserveSig] int GetPrivateData(IntPtr a, IntPtr b, IntPtr c);
        [PreserveSig] int GetParent(IntPtr a, IntPtr b);
        // IDXGIOutput (11)
        [PreserveSig] int GetDesc(IntPtr a);
        [PreserveSig] int GetDisplayModeList(IntPtr a, IntPtr b, IntPtr c, IntPtr d);
        [PreserveSig] int FindClosestMatchingMode(IntPtr a, IntPtr b, IntPtr c);
        [PreserveSig] int WaitForVBlank();
        [PreserveSig] int TakeOwnership(IntPtr a, IntPtr b);
        [PreserveSig] void ReleaseOwnership();
        [PreserveSig] int GetGammaControlCapabilities(IntPtr a);
        [PreserveSig] int SetGammaControl(IntPtr a);
        [PreserveSig] int GetGammaControl(IntPtr a);
        [PreserveSig] int SetDisplaySurface(IntPtr a);
        [PreserveSig] int GetDisplaySurfaceData(IntPtr a, IntPtr b);
        [PreserveSig] int GetFrameStatistics(IntPtr a);
        // IDXGIOutput1 前 3 个
        [PreserveSig] int GetDisplayModeList1(IntPtr a, IntPtr b, IntPtr c, IntPtr d);
        [PreserveSig] int FindClosestMatchingMode1(IntPtr a, IntPtr b, IntPtr c);
        [PreserveSig] int GetDisplaySurfaceData1(IntPtr a, IntPtr b);
        // 目标方法
        [PreserveSig] int DuplicateOutput(IntPtr pDevice, out object ppOutputDuplication);
    }

    [ComImport, Guid("191cfac3-a341-470d-b26e-a26f206e2ffb"),
     InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IDXGIOutputDuplication
    {
        // IDXGIObject (4)
        [PreserveSig] int SetPrivateData(IntPtr a, IntPtr b, IntPtr c);
        [PreserveSig] int SetPrivateDataInterface(IntPtr a, IntPtr b);
        [PreserveSig] int GetPrivateData(IntPtr a, IntPtr b, IntPtr c);
        [PreserveSig] int GetParent(IntPtr a, IntPtr b);
        // IDXGIOutputDuplication
        [PreserveSig] void GetDesc(out DXGI_OUTDUPL_DESC pDesc);
        [PreserveSig] int AcquireNextFrame(uint timeoutInMilliseconds, out DXGI_OUTDUPL_FRAME_INFO pFrameInfo, out object ppDesktopResource);
        [PreserveSig] int GetFrameDirtyRects(IntPtr a, IntPtr b, IntPtr c);
        [PreserveSig] int GetFrameMoveRects(IntPtr a, IntPtr b, IntPtr c);
        [PreserveSig] int GetFramePointerShape(IntPtr a, IntPtr b, IntPtr c, IntPtr d);
        [PreserveSig] int MapDesktopSurface(out DXGI_MAPPED_RECT pLockedRect);
        [PreserveSig] int UnMapDesktopSurface();
        [PreserveSig] int ReleaseFrame();
    }

    [ComImport, Guid("db6f6ddb-ac77-4e88-8253-819df9bbf140"),
     InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface ID3D11Device
    {
        [PreserveSig] int CreateBuffer(IntPtr a, IntPtr b, IntPtr c);
        [PreserveSig] int CreateTexture2D(ref D3D11_TEXTURE2D_DESC pDesc, IntPtr pInitialData, out object ppTexture2D);
    }

    [ComImport, Guid("c0bfa96c-e089-44fb-8eaf-26f8796190da"),
     InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface ID3D11DeviceContext
    {
        // ID3D11DeviceChild (4)
        [PreserveSig] void GetDevice(IntPtr a);
        [PreserveSig] int GetPrivateData(IntPtr a, IntPtr b, IntPtr c);
        [PreserveSig] int SetPrivateData(IntPtr a, IntPtr b);
        [PreserveSig] int SetPrivateDataInterface(IntPtr a, IntPtr b);
        // ID3D11DeviceContext 自有方法（序号为自有序号）
        [PreserveSig] void VSSetConstantBuffers(IntPtr a, IntPtr b, IntPtr c);          // 1
        [PreserveSig] void PSSetShaderResources(IntPtr a, IntPtr b, IntPtr c);         // 2
        [PreserveSig] void PSSetShader(IntPtr a, IntPtr b, IntPtr c);                  // 3
        [PreserveSig] void PSSetSamplers(IntPtr a, IntPtr b, IntPtr c);                // 4
        [PreserveSig] void VSSetShader(IntPtr a, IntPtr b, IntPtr c);                  // 5
        [PreserveSig] void DrawIndexed(IntPtr a, IntPtr b, IntPtr c);                  // 6
        [PreserveSig] void Draw(IntPtr a, IntPtr b);                                   // 7
        [PreserveSig] int Map(IntPtr pResource, uint subresource, int mapType, uint mapFlags, out D3D11_MAPPED_SUBRESOURCE pMappedResource); // 8
        [PreserveSig] void Unmap(IntPtr pResource, uint subresource);                  // 9
        [PreserveSig] void PSSetConstantBuffers(IntPtr a, IntPtr b, IntPtr c);         // 10
        [PreserveSig] void IASetInputLayout(IntPtr a);                                 // 11
        [PreserveSig] void VSSetShaderResources(IntPtr a, IntPtr b, IntPtr c);         // 12
        [PreserveSig] void VSSetSamplers(IntPtr a, IntPtr b, IntPtr c);                // 13
        [PreserveSig] void Begin(IntPtr a);                                            // 14
        [PreserveSig] void End(IntPtr a);                                              // 15
        [PreserveSig] int GetData(IntPtr a, IntPtr b, IntPtr c, IntPtr d);             // 16
        [PreserveSig] void SetPredication(IntPtr a, IntPtr b);                         // 17
        [PreserveSig] void GSSetShaderResources(IntPtr a, IntPtr b, IntPtr c);         // 18
        [PreserveSig] void GSSetShader(IntPtr a, IntPtr b, IntPtr c);                  // 19
        [PreserveSig] void DrawIndexedInstanced(IntPtr a, IntPtr b, IntPtr c, IntPtr d, IntPtr e); // 20
        [PreserveSig] void DrawInstanced(IntPtr a, IntPtr b, IntPtr c, IntPtr d);      // 21
        [PreserveSig] void GSSetConstantBuffers(IntPtr a, IntPtr b, IntPtr c);         // 22
        [PreserveSig] void GSSetSamplers(IntPtr a, IntPtr b, IntPtr c);                // 23（占位）
        [PreserveSig] void IASetPrimitiveTopology(IntPtr a);                           // 24（占位）
        [PreserveSig] void IASetIndexBuffer(IntPtr a, IntPtr b, IntPtr c);             // 25（占位）
        [PreserveSig] void IASetVertexBuffers(IntPtr a, IntPtr b, IntPtr c, IntPtr d);  // 26（占位）
        [PreserveSig] void OMSetRenderTargets(IntPtr a, IntPtr b, IntPtr c);           // 27（占位）
        [PreserveSig] void OMSetRenderTargetsAndUnorderedAccessViews(IntPtr a, IntPtr b, IntPtr c, IntPtr d, IntPtr e, IntPtr f, IntPtr g); // 28（占位）
        [PreserveSig] void OMSetBlendState(IntPtr a, IntPtr b, IntPtr c);              // 29（占位）
        [PreserveSig] void OMSetDepthStencilState(IntPtr a, IntPtr b);                 // 30（占位）
        [PreserveSig] void SOSetTargets(IntPtr a, IntPtr b, IntPtr c);                 // 31（占位）
        [PreserveSig] void DrawAuto();                                                 // 32（占位）
        [PreserveSig] void DrawIndexedInstancedIndirect(IntPtr a, IntPtr b);           // 33（占位）
        [PreserveSig] void DrawInstancedIndirect(IntPtr a, IntPtr b);                  // 34（占位）
        [PreserveSig] void Dispatch(IntPtr a, IntPtr b, IntPtr c);                     // 35（占位）
        [PreserveSig] void DispatchIndirect(IntPtr a, IntPtr b);                       // 36（占位）
        [PreserveSig] void RSSetState(IntPtr a);                                       // 37（占位）
        [PreserveSig] void RSSetViewports(IntPtr a, IntPtr b);                         // 38（占位）
        [PreserveSig] void RSSetScissorRects(IntPtr a, IntPtr b);                      // 39（占位）
        [PreserveSig] void CopySubresourceRegion(IntPtr a, IntPtr b, IntPtr c, IntPtr d, IntPtr e, IntPtr f, IntPtr g, IntPtr h); // 40（占位）
        [PreserveSig] void CopyResource(IntPtr pDstResource, IntPtr pSrcResource);     // 41
    }
}
