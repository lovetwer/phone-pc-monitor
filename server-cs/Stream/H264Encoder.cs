using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using MonitorX.Core;

namespace MonitorX.Stream;

/// <summary>编码器输出的一个 access unit（payload 已做 Annex-B 归一化与配置拼接）。</summary>
public sealed class EncodedAu
{
    public byte[] Payload = Array.Empty<byte>();
    public bool KeyFrame;
    /// <summary>payload 开头带 SPS/PPS 配置（原生自带或由 SeqHeader 拼上）→ 帧头 flags 0x02。</summary>
    public bool HasConfig;
}

/// <summary>
/// Media Foundation H.264 编码（mfplat.dll / msmpeg2enc，CMSH264EncoderMFT，无第三方库）。
///
/// 强制关键帧的手段 = 整机重建（Recreate）：重建后首帧必为 SPS/PPS+IDR，
/// 不碰 ICodecAPI。改尺寸/码率同样走 Recreate。
///
/// COM vtable 声明原则同 DxgiCapture：只声明到最后一个要调用的方法，前面的占位补齐。
///   IMFTransform 共 23 个方法（顺序见声明处注释），ProcessOutput 在最后。
///   IMFAttributes 共 30 个方法：GetAllocatedBlob 第 14 个声明、SetUINT32 第 19、
///   SetUINT64 第 20、SetGUID 第 22（从 IUnknown 后数分别为 16/21/22/24）。
///   IMFSample = IMFAttributes 30 个 + 自有 14 个（AddBuffer 在 ConvertToContiguousBuffer 之后）。
/// </summary>
public sealed class H264Encoder : IDisposable
{
    const int S_OK = 0;
    const int MF_E_NOTACCEPTING = unchecked((int)0xC00D36B5);
    const int MF_E_TRANSFORM_NEED_MORE_INPUT = unchecked((int)0xC00D6D72);
    const int MF_E_TRANSFORM_STREAM_CHANGE = unchecked((int)0xC00D6D61);
    const uint MFT_MESSAGE_NOTIFY_BEGIN_STREAMING = 0x10000000;
    const uint MFT_MESSAGE_NOTIFY_START_OF_STREAM = 0x10000003;
    const uint MFT_OUTPUT_STREAM_INFO_PROVIDES_SAMPLES = 0x100;
    const long FrameDurationHns = 333333;   // 30fps

    static readonly Guid CLSID_CMSH264EncoderMFT = new("6ca47c15-800a-4d2d-9dde-efea380b813d");
    const uint CLSCTX_INPROC_SERVER = 1;
    const uint MF_VERSION = 0x20070;
    const uint MFSTARTUP_FULL = 0;

    // 属性键与格式 GUID（mfapi.h / mfobjects.h）
    static readonly Guid MF_MT_MAJOR_TYPE = new("48eba18e-f98f-4af9-bd7a-50325fbac478");
    static readonly Guid MF_MT_SUBTYPE = new("f7e34c9a-42e8-4714-b74b-cb29d72c35e5");
    static readonly Guid MF_MT_AVG_BITRATE = new("20332624-fb0d-4d9e-bd45-67b65eb7f6de");
    static readonly Guid MF_MT_FRAME_SIZE = new("1652c33d-d6b2-4012-b834-72030849a37d");
    static readonly Guid MF_MT_FRAME_RATE = new("c459a2e8-3d2c-4e44-b132-fee5156c7bb0");
    static readonly Guid MF_MT_INTERLACE_MODE = new("e2724bb8-e676-4806-b4b2-a7d6c7e0bcd3");
    static readonly Guid MF_MT_DEFAULT_STRIDE = new("644b4e48-1e02-4516-b0eb-c19c8c14c0aa");
    static readonly Guid MF_MT_SAMPLE_SIZE = new("dad3ab78-1990-408b-bce2-eb023d5ede16");
    static readonly Guid MF_MT_MPEG_SEQUENCE_HEADER = new("3f98a76a-39ef-4a79-987d-802f058fe35f");
    static readonly Guid MFMediaType_Video = new("73646976-0000-0010-8000-00aa00389b71");
    static readonly Guid MFVideoFormat_H264 = new("34363248-0000-0010-8000-00aa00389b71");
    static readonly Guid MFVideoFormat_NV12 = new("3231564e-0000-0010-8000-00aa00389b71");

    IMFTransform? _mft;
    bool _mfStarted;
    bool _disposed;
    uint _outFlags;
    uint _outCbSize;
    uint _outCbAlign;

    public int Width { get; private set; }
    public int Height { get; private set; }
    public int Bitrate { get; private set; }
    /// <summary>当前输出类型的 MPEG_SEQUENCE_HEADER（Annex-B 的 SPS+PPS），关键帧缺 SPS 时拼到 payload 前。</summary>
    public byte[] SeqHeader { get; private set; } = Array.Empty<byte>();

    public H264Encoder(int width, int height, int bitrate)
    {
        int hr = MFStartup(MF_VERSION, MFSTARTUP_FULL);
        if (hr != S_OK) throw new InvalidOperationException($"MFStartup 失败 HRESULT=0x{hr:X8}");
        _mfStarted = true;
        try { BuildTransform(width, height, bitrate); }
        catch { MFShutdown(); _mfStarted = false; throw; }
    }

    /// <summary>整机重建（改尺寸/码率，或强制关键帧时同参数重建）。MF 会话不重启。</summary>
    public void Recreate(int width, int height, int bitrate)
    {
        if (_disposed) throw new ObjectDisposedException(nameof(H264Encoder));
        ReleaseTransform();
        BuildTransform(width, height, bitrate);
    }

    void BuildTransform(int width, int height, int bitrate)
    {
        Width = width; Height = height; Bitrate = bitrate;

        int hr = CoCreateInstance(ref CLSID_CMSH264EncoderMFT, IntPtr.Zero, CLSCTX_INPROC_SERVER,
            typeof(IMFTransform).GUID, out object obj);
        if (hr != S_OK) throw new InvalidOperationException($"CoCreateInstance(H264EncoderMFT) 失败 HRESULT=0x{hr:X8}");
        var mft = (IMFTransform)obj;
        _mft = mft;

        // ── 输出类型先设 ──
        IMFMediaType outType = CreateMediaType();
        try
        {
            Check(outType.SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video), "out SetGUID major");
            Check(outType.SetGUID(MF_MT_SUBTYPE, MFVideoFormat_H264), "out SetGUID subtype");
            Check(outType.SetUINT32(MF_MT_AVG_BITRATE, (uint)bitrate), "out SetUINT32 bitrate");
            Check(outType.SetUINT64(MF_MT_FRAME_SIZE, ((ulong)(uint)height << 32) | (uint)width), "out SetUINT64 framesize");
            Check(outType.SetUINT64(MF_MT_FRAME_RATE, (30UL << 32) | 1UL), "out SetUINT64 framerate");
            Check(outType.SetUINT32(MF_MT_INTERLACE_MODE, 2), "out SetUINT32 interlace");   // 2 = progressive
            Check(mft.SetOutputType(0, outType, 0), "SetOutputType");
        }
        finally { ReleaseCom(outType); }

        RefreshOutputInfo();

        // ── 再设输入类型 ──
        IMFMediaType inType = CreateMediaType();
        try
        {
            Check(inType.SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Video), "in SetGUID major");
            Check(inType.SetGUID(MF_MT_SUBTYPE, MFVideoFormat_NV12), "in SetGUID subtype");
            Check(inType.SetUINT64(MF_MT_FRAME_SIZE, ((ulong)(uint)height << 32) | (uint)width), "in SetUINT64 framesize");
            Check(inType.SetUINT64(MF_MT_FRAME_RATE, (30UL << 32) | 1UL), "in SetUINT64 framerate");
            Check(inType.SetUINT32(MF_MT_INTERLACE_MODE, 2), "in SetUINT32 interlace");
            Check(inType.SetUINT32(MF_MT_DEFAULT_STRIDE, (uint)width), "in SetUINT32 stride");
            Check(inType.SetUINT32(MF_MT_SAMPLE_SIZE, (uint)(width * height * 3 / 2)), "in SetUINT32 samplesize");
            Check(mft.SetInputType(0, inType, 0), "SetInputType");
        }
        finally { ReleaseCom(inType); }

        Check(mft.ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, IntPtr.Zero), "ProcessMessage BEGIN_STREAMING");
        Check(mft.ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, IntPtr.Zero), "ProcessMessage START_OF_STREAM");
    }

    /// <summary>重读输出流信息与当前输出类型的 SeqHeader（STREAM_CHANGE 后也要调）。</summary>
    void RefreshOutputInfo()
    {
        var mft = _mft!;
        Check(mft.GetOutputStreamInfo(0, out var info), "GetOutputStreamInfo");
        _outFlags = info.Flags;
        _outCbSize = info.cbSize;
        _outCbAlign = info.cbAlignment;

        IMFMediaType cur = null!;
        Check(mft.GetOutputCurrentType(0, out cur), "GetOutputCurrentType");
        try
        {
            SeqHeader = GetBlob(cur, MF_MT_MPEG_SEQUENCE_HEADER) ?? Array.Empty<byte>();
        }
        finally { ReleaseCom(cur); }
    }

    static byte[]? GetBlob(IMFAttributes attrs, Guid key)
    {
        int hr = attrs.GetAllocatedBlob(ref key, out IntPtr buf, out uint size);
        if (hr != S_OK || buf == IntPtr.Zero) return null;
        try
        {
            var b = new byte[size];
            Marshal.Copy(buf, b, 0, (int)size);
            return b;
        }
        finally { Marshal.FreeCoTaskMem(buf); }
    }

    static IMFMediaType CreateMediaType()
    {
        int hr = MFCreateMediaType(out IMFMediaType mt);
        if (hr != S_OK) throw new InvalidOperationException($"MFCreateMediaType 失败 HRESULT=0x{hr:X8}");
        return mt;
    }

    /// <summary>喂一帧 NV12，返回本次（含排空）产出的所有 AU。</summary>
    public List<EncodedAu> Encode(byte[] nv12, long ptsHns)
    {
        if (_disposed) throw new ObjectDisposedException(nameof(H264Encoder));
        var mft = _mft!;
        var results = new List<EncodedAu>();

        var sample = CreateSampleWithData(nv12, ptsHns);
        try
        {
            int hr = mft.ProcessInput(0, sample, 0);
            if (hr == MF_E_NOTACCEPTING)
            {
                Drain(results);
                hr = mft.ProcessInput(0, sample, 0);
            }
            Check(hr, "ProcessInput");
        }
        finally { ReleaseCom(sample); }

        Drain(results);
        return results;
    }

    void Drain(List<EncodedAu> results)
    {
        var mft = _mft!;
        while (true)
        {
            // 输出 sample：transform 自带（PROVIDES_SAMPLES）则留空让它填，
            // 否则自备 sample+buffer（大小/对齐按 GetOutputStreamInfo）。
            IMFSample? ownSample = null;
            IntPtr ownPtr = IntPtr.Zero;
            if ((_outFlags & MFT_OUTPUT_STREAM_INFO_PROVIDES_SAMPLES) == 0)
            {
                ownSample = CreateEmptySample(_outCbSize, _outCbAlign);
                ownPtr = Marshal.GetIUnknownForObject(ownSample);
            }

            var data = new MFT_OUTPUT_DATA_BUFFER
            {
                StreamID = 0,
                Sample = ownPtr,
                Status = 0,
                Events = IntPtr.Zero,
            };

            int hr;
            try
            {
                hr = mft.ProcessOutput(0, 1, ref data, out _);
            }
            finally
            {
                if (ownPtr != IntPtr.Zero) Marshal.Release(ownPtr);
            }

            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT)
            {
                ReleaseCom(ownSample);
                break;
            }
            if (hr == MF_E_TRANSFORM_STREAM_CHANGE)
            {
                ReleaseCom(ownSample);
                RefreshOutputInfo();
                continue;
            }
            if (hr != S_OK)
            {
                ReleaseCom(ownSample);
                Check(hr, "ProcessOutput");
            }

            // 取出实际输出 sample（自备时就是 ownSample，transform 自带时是新指针）
            IMFSample? outSample = ownSample;
            bool borrowed = false;
            if (data.Sample != IntPtr.Zero && data.Sample != ownPtr)
            {
                // transform 自带 sample：ProcessOutput 把这一份引用转交给调用方，
                // 用 GetObjectForIUnknown 包成 RCW 后由 ReleaseCom 统一释放。
                outSample = (IMFSample)Marshal.GetObjectForIUnknown(data.Sample);
                borrowed = true;
            }

            try
            {
                if (outSample is not null)
                {
                    var raw = SampleToBytes(outSample);
                    if (raw.Length > 0) results.Add(Normalize(raw));
                }
            }
            finally
            {
                if (borrowed) ReleaseCom(outSample);
                else ReleaseCom(ownSample);
            }
        }
    }

    static IMFSample CreateSampleWithData(byte[] data, long ptsHns)
    {
        Check(MFCreateSample(out IMFSample sample), "MFCreateSample");
        IMFMediaBuffer? buf = null;
        try
        {
            Check(MFCreateMemoryBuffer((uint)data.Length, out buf), "MFCreateMemoryBuffer");
            Check(buf.Lock(out IntPtr ptr, out _, out _), "Buffer.Lock");
            try { Marshal.Copy(data, 0, ptr, data.Length); }
            finally { buf.Unlock(); }
            Check(buf.SetCurrentLength((uint)data.Length), "Buffer.SetCurrentLength");
            Check(sample.AddBuffer(buf), "Sample.AddBuffer");
            Check(sample.SetSampleTime(ptsHns), "Sample.SetSampleTime");
            Check(sample.SetSampleDuration(FrameDurationHns), "Sample.SetSampleDuration");
            return sample;
        }
        finally { ReleaseCom(buf); }
    }

    static IMFSample CreateEmptySample(uint cbSize, uint cbAlign)
    {
        Check(MFCreateSample(out IMFSample sample), "MFCreateSample(out)");
        IMFMediaBuffer? buf = null;
        try
        {
            uint len = Math.Max(cbSize, 4096);
            int hr = cbAlign > 1
                ? MFCreateAlignedMemoryBuffer(len, cbAlign - 1, out buf)
                : MFCreateMemoryBuffer(len, out buf);
            Check(hr, "MFCreateMemoryBuffer(out)");
            Check(sample.AddBuffer(buf!), "Sample.AddBuffer(out)");
            return sample;
        }
        finally { ReleaseCom(buf); }
    }

    static byte[] SampleToBytes(IMFSample sample)
    {
        IMFMediaBuffer? buf = null;
        try
        {
            Check(sample.ConvertToContiguousBuffer(out buf), "ConvertToContiguousBuffer");
            Check(buf.Lock(out IntPtr ptr, out _, out uint curLen), "OutBuffer.Lock");
            try
            {
                var b = new byte[curLen];
                Marshal.Copy(ptr, b, 0, (int)curLen);
                return b;
            }
            finally { buf.Unlock(); }
        }
        finally { ReleaseCom(buf); }
    }

    // ── Annex-B 归一化 / 关键帧判定 / 配置拼接 ──

    EncodedAu Normalize(byte[] raw)
    {
        var au = ToAnnexB(raw);
        int firstType = FirstNalType(au);
        bool key = firstType == 5;
        bool startsSps = firstType == 7;
        bool hasConfig = startsSps;
        if (key && !startsSps && SeqHeader.Length > 0)
        {
            var merged = new byte[SeqHeader.Length + au.Length];
            Buffer.BlockCopy(SeqHeader, 0, merged, 0, SeqHeader.Length);
            Buffer.BlockCopy(au, 0, merged, SeqHeader.Length, au.Length);
            au = merged;
            hasConfig = true;
        }
        return new EncodedAu { Payload = au, KeyFrame = key, HasConfig = hasConfig };
    }

    static bool IsAnnexB(byte[] b) =>
        b.Length >= 4 && b[0] == 0 && b[1] == 0 && ((b[2] == 0 && b[3] == 1) || (b[2] == 1 && b.Length >= 3));

    static byte[] ToAnnexB(byte[] raw)
    {
        if (IsAnnexB(raw)) return raw;
        // AVCC：4 字节大端长度前缀逐 NAL 转 Annex-B
        var outBuf = new List<byte>(raw.Length + 64);
        int i = 0;
        while (i + 4 <= raw.Length)
        {
            int len = (raw[i] << 24) | (raw[i + 1] << 16) | (raw[i + 2] << 8) | raw[i + 3];
            i += 4;
            if (len <= 0 || i + len > raw.Length) break;
            outBuf.Add(0); outBuf.Add(0); outBuf.Add(0); outBuf.Add(1);
            for (int j = 0; j < len; j++) outBuf.Add(raw[i + j]);
            i += len;
        }
        return outBuf.Count > 0 ? outBuf.ToArray() : raw;
    }

    /// <summary>归一化后首个 NAL 的类型（跳过起始码）；找不到返回 -1。</summary>
    static int FirstNalType(byte[] annexB)
    {
        int i = 0;
        if (annexB.Length >= 4 && annexB[0] == 0 && annexB[1] == 0 && annexB[2] == 0 && annexB[3] == 1) i = 4;
        else if (annexB.Length >= 3 && annexB[0] == 0 && annexB[1] == 0 && annexB[2] == 1) i = 3;
        else return -1;
        if (i >= annexB.Length) return -1;
        return annexB[i] & 0x1F;
    }

    static void Check(int hr, string what)
    {
        if (hr != S_OK) throw new InvalidOperationException($"{what} 失败 HRESULT=0x{hr:X8}");
    }

    static void ReleaseCom(object? o)
    {
        if (o is null) return;
        try { Marshal.FinalReleaseComObject(o); } catch { }
    }

    void ReleaseTransform()
    {
        ReleaseCom(_mft);
        _mft = null;
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        ReleaseTransform();
        if (_mfStarted)
        {
            try { MFShutdown(); } catch { }
            _mfStarted = false;
        }
    }

    // ── P/Invoke ──

    [DllImport("mfplat.dll")]
    static extern int MFStartup(uint version, uint flags);

    [DllImport("mfplat.dll")]
    static extern int MFShutdown();

    [DllImport("mfplat.dll")]
    static extern int MFCreateMediaType(out IMFMediaType ppMFType);

    [DllImport("mfplat.dll")]
    static extern int MFCreateSample(out IMFSample ppIMFSample);

    [DllImport("mfplat.dll")]
    static extern int MFCreateMemoryBuffer(uint cbMaxLength, out IMFMediaBuffer ppBuffer);

    [DllImport("mfplat.dll")]
    static extern int MFCreateAlignedMemoryBuffer(uint cbMaxLength, uint cbAligment, out IMFMediaBuffer ppBuffer);

    [DllImport("ole32.dll")]
    static extern int CoCreateInstance(ref Guid rclsid, IntPtr pUnkOuter, uint dwClsContext, ref Guid riid, out object ppv);

    static int CoCreateInstance(ref Guid clsid, IntPtr outer, uint ctx, Guid iid, out object ppv)
        => CoCreateInstance(ref clsid, outer, ctx, ref iid, out ppv);

    // ── 结构体 ──

    [StructLayout(LayoutKind.Sequential)]
    struct MFT_OUTPUT_STREAM_INFO
    {
        public uint Flags;
        public uint cbSize;
        public uint cbAlignment;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct MFT_OUTPUT_DATA_BUFFER
    {
        public uint StreamID;
        public IntPtr Sample;      // IMFSample*
        public uint Status;
        public IntPtr Events;      // IMFCollection*
    }

    // ── COM 接口 ──

    [ComImport, Guid("a61a99f8-5b62-4313-a1ad-6eaa64252b1f"),
     InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMFAttributes
    {
        [PreserveSig] int GetItem(IntPtr a, IntPtr b);                                  // 1
        [PreserveSig] int GetItemType(IntPtr a, IntPtr b);                               // 2
        [PreserveSig] int CompareItem(IntPtr a, IntPtr b, IntPtr c);                     // 3
        [PreserveSig] int Compare(IntPtr a, IntPtr b, IntPtr c, IntPtr d);               // 4
        [PreserveSig] int GetUINT32(IntPtr a, IntPtr b);                                 // 5
        [PreserveSig] int GetUINT64(IntPtr a, IntPtr b);                                 // 6
        [PreserveSig] int GetDouble(IntPtr a, IntPtr b);                                 // 7
        [PreserveSig] int GetGUID(IntPtr a, IntPtr b);                                   // 8
        [PreserveSig] int GetStringLength(IntPtr a, IntPtr b);                           // 9
        [PreserveSig] int GetString(IntPtr a, IntPtr b, IntPtr c, IntPtr d);             // 10
        [PreserveSig] int GetAllocatedString(IntPtr a, IntPtr b, IntPtr c);              // 11
        [PreserveSig] int GetBlobSize(IntPtr a, IntPtr b);                               // 12
        [PreserveSig] int GetBlob(IntPtr a, IntPtr b, IntPtr c, IntPtr d);               // 13
        [PreserveSig] int GetAllocatedBlob(ref Guid guidKey, out IntPtr ppBuf, out uint pcchSize); // 14
        [PreserveSig] int GetUnknown(IntPtr a, IntPtr b, IntPtr c);                      // 15
        [PreserveSig] int SetItem(IntPtr a, IntPtr b);                                   // 16
        [PreserveSig] int DeleteItem(IntPtr a);                                          // 17
        [PreserveSig] int DeleteAllItems();                                              // 18
        [PreserveSig] int SetUINT32(ref Guid guidKey, uint unValue);                     // 19
        [PreserveSig] int SetUINT64(ref Guid guidKey, ulong unValue);                    // 20
        [PreserveSig] int SetDouble(IntPtr a, IntPtr b);                                 // 21
        [PreserveSig] int SetGUID(ref Guid guidKey, ref Guid guidValue);                 // 22
        [PreserveSig] int SetString(IntPtr a, IntPtr b);                                 // 23
        [PreserveSig] int SetBlob(IntPtr a, IntPtr b, IntPtr c);                         // 24
        [PreserveSig] int SetUnknown(IntPtr a, IntPtr b);                                // 25
        [PreserveSig] int LockStore();                                                   // 26
        [PreserveSig] int UnlockStore();                                                 // 27
        [PreserveSig] int GetCount(IntPtr a);                                            // 28
        [PreserveSig] int GetItemByIndex(IntPtr a, IntPtr b, IntPtr c);                  // 29
        [PreserveSig] int CopyAllItems(IntPtr a);                                        // 30
    }

    [ComImport, Guid("44ae0fa8-ea31-4109-8d2d-4cae4998c555"),
     InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMFMediaType : IMFAttributes
    {
        [PreserveSig] int GetMajorType(IntPtr a);
        [PreserveSig] int IsEqual(IntPtr a, IntPtr b);
        [PreserveSig] int GetRepresentation(IntPtr a, IntPtr b);
        [PreserveSig] int FreeRepresentation(IntPtr a, IntPtr b);
    }

    [ComImport, Guid("c40a00f2-a459-47aa-b5d5-6f023bc7f5db"),
     InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMFSample : IMFAttributes
    {
        [PreserveSig] int GetSampleFlags(IntPtr a);                                      // 1
        [PreserveSig] int SetSampleFlags(IntPtr a);                                      // 2
        [PreserveSig] int GetSampleTime(IntPtr a);                                       // 3
        [PreserveSig] int SetSampleTime(long hnsSampleTime);                             // 4
        [PreserveSig] int GetSampleDuration(IntPtr a);                                   // 5
        [PreserveSig] int SetSampleDuration(long hnsSampleDuration);                     // 6
        [PreserveSig] int GetBufferCount(IntPtr a);                                      // 7
        [PreserveSig] int GetBufferByIndex(IntPtr a, IntPtr b);                          // 8
        [PreserveSig] int ConvertToContiguousBuffer(out IMFMediaBuffer ppBuffer);        // 9
        [PreserveSig] int AddBuffer(IMFMediaBuffer pBuffer);                             // 10
        [PreserveSig] int RemoveBufferByIndex(IntPtr a);                                 // 11
        [PreserveSig] int RemoveAllBuffers();                                            // 12
        [PreserveSig] int GetTotalLength(IntPtr a);                                      // 13
        [PreserveSig] int CopyToBuffer(IntPtr a);                                        // 14
    }

    [ComImport, Guid("045fa593-8799-42b8-bc8d-8968dc482582"),
     InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMFMediaBuffer
    {
        [PreserveSig] int Lock(out IntPtr ppbBuffer, out uint pcbMaxLength, out uint pcbCurrentLength);
        [PreserveSig] int Unlock();
        [PreserveSig] int GetCurrentLength(out uint pcbCurrentLength);
        [PreserveSig] int SetCurrentLength(uint cbCurrentLength);
        [PreserveSig] int GetMaxLength(out uint pcbMaxLength);
    }

    [ComImport, Guid("bf94c121-5b05-4e6f-8000-ba598961414d"),
     InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IMFTransform
    {
        [PreserveSig] int GetStreamLimits(IntPtr a, IntPtr b, IntPtr c, IntPtr d);       // 1
        [PreserveSig] int GetStreamCount(IntPtr a, IntPtr b);                            // 2
        [PreserveSig] int GetStreamIDs(IntPtr a, IntPtr b, IntPtr c);                    // 3
        [PreserveSig] int GetInputStreamInfo(IntPtr a, IntPtr b);                        // 4
        [PreserveSig] int GetOutputStreamInfo(uint dwOutputStreamID, out MFT_OUTPUT_STREAM_INFO pStreamInfo); // 5
        [PreserveSig] int GetAttributes(IntPtr a);                                       // 6
        [PreserveSig] int GetInputStreamAttributes(IntPtr a, IntPtr b);                  // 7
        [PreserveSig] int GetOutputStreamAttributes(IntPtr a, IntPtr b);                 // 8
        [PreserveSig] int AddInputStreams(IntPtr a, IntPtr b);                           // 9
        [PreserveSig] int DeleteInputStream(IntPtr a);                                   // 10
        [PreserveSig] int ProcessEvent(IntPtr a, IntPtr b);                              // 11
        [PreserveSig] int ProcessMessage(uint uMessage, IntPtr ulParam);                 // 12
        [PreserveSig] int ProcessInput(uint dwInputStreamID, IMFSample pSample, uint dwFlags); // 13
        [PreserveSig] int GetInputAvailableType(IntPtr a, IntPtr b, IntPtr c);           // 14
        [PreserveSig] int GetInputCurrentType(IntPtr a, IntPtr b);                       // 15
        [PreserveSig] int SetInputType(uint dwInputStreamID, IMFMediaType pType, uint dwFlags); // 16
        [PreserveSig] int GetOutputAvailableType(IntPtr a, IntPtr b, IntPtr c);          // 17
        [PreserveSig] int GetOutputCurrentType(uint dwOutputStreamID, out IMFMediaType ppType); // 18
        [PreserveSig] int SetOutputType(uint dwOutputStreamID, IMFMediaType pType, uint dwFlags); // 19
        [PreserveSig] int GetInputStatus(IntPtr a, IntPtr b);                            // 20
        [PreserveSig] int GetOutputStatus(IntPtr a);                                     // 21
        [PreserveSig] int SetOutputBounds(IntPtr a, IntPtr b, IntPtr c);                 // 22
        [PreserveSig] int ProcessOutput(uint dwFlags, uint cOutputBufferCount, ref MFT_OUTPUT_DATA_BUFFER pOutputSamples, out uint pdwStatus); // 23
    }
}
