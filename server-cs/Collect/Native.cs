using System;
using System.Runtime.InteropServices;

namespace MonitorX.Collect;

/// <summary>
/// 系统指标的原生入口。刻意不用 PerformanceCounter：
/// 它第一次读会卡 1s 以上，而且中文计数器名在不同语言包下会失效。
/// </summary>
internal static class Native
{
    // ── 每核心 CPU 时间 ──
    [StructLayout(LayoutKind.Sequential)]
    public struct SYSTEM_PROCESSOR_PERFORMANCE_INFORMATION
    {
        public long IdleTime;
        public long KernelTime;
        public long UserTime;
        public long DpcTime;
        public long InterruptTime;
        public uint InterruptCount;
    }

    public const int SystemProcessorPerformanceInformation = 8;

    [DllImport("ntdll.dll")]
    public static extern int NtQuerySystemInformation(
        int infoClass, IntPtr info, int size, out int returnLength);
}
