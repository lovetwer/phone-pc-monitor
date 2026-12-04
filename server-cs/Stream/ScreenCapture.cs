using System;

namespace MonitorX.Stream;

/// <summary>一帧主显示器画面：紧凑 BGRA（stride = Width*4，无行填充）。</summary>
public sealed class BgraFrame
{
    public byte[] Data = Array.Empty<byte>();
    public int Width;
    public int Height;
}

/// <summary>
/// 屏幕采集抽象。实现只有两个：DxgiCapture（首选）与 GdiCapture（兜底）。
/// TryGrab 语义：timeoutMs 内没有新帧（画面没变 / DXGI 超时）返回 false；
/// 硬错误（设备丢失等）抛异常，由 StreamEngine 决定降级。
/// </summary>
public interface IScreenCapture : IDisposable
{
    int Width { get; }
    int Height { get; }
    bool TryGrab(int timeoutMs, out BgraFrame frame);
}
