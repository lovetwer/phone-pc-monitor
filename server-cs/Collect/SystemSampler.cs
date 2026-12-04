using System;
using System.Net.NetworkInformation;
using System.Runtime.InteropServices;
using MonitorX.Core;

namespace MonitorX.Collect;

/// <summary>
/// 1 Hz 系统指标：CPU（总 + 每核）、网络速率（按 dt 归一）、内存/交换、uptime、磁盘。
/// 对应规格 §4.2 的 Collect.SystemSample / Collect.DiskSample（参照 monitor_server.py:1258）。
/// </summary>
public sealed class SystemSampler
{
    readonly int _structSize = Marshal.SizeOf<Native.SYSTEM_PROCESSOR_PERFORMANCE_INFORMATION>();
    long[] _prevIdle = Array.Empty<long>();
    long[] _prevBusy = Array.Empty<long>();

    long _prevBytesRecv = -1;
    long _prevBytesSent;
    double _prevAt;

    public void Run()
    {
        Log.Info("SystemSampler 启动");
        while (true)
        {
            try { Tick(); }
            catch (Exception e) { Log.Error("系统采样失败", e); }
            System.Threading.Thread.Sleep(1000);
        }
    }

    void Tick()
    {
        var now = State.Now();
        var (total, per) = SampleCpu();

        long recv = 0, sent = 0;
        foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
        {
            if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
            if (ni.OperationalStatus != OperationalStatus.Up) continue;
            try
            {
                var st = ni.GetIPStatistics();
                recv += st.BytesReceived;
                sent += st.BytesSent;
            }
            catch { }
        }

        double down = 0, up = 0;
        if (_prevBytesRecv >= 0)
        {
            double dt = Math.Max(now - _prevAt, 0.001);
            down = (recv - _prevBytesRecv) * 8.0 / dt / 1e6;
            up = (sent - _prevBytesSent) * 8.0 / dt / 1e6;
            if (down < 0) down = 0;
            if (up < 0) up = 0;
        }
        _prevBytesRecv = recv;
        _prevBytesSent = sent;
        _prevAt = now;

        var (ramUsed, ramTotal, ramPct, swapPct) = Memory();

        State.SetAll(
            ("cpu_percent", Math.Round(total, 1)),
            ("cpu_per_core", Round1(per)),
            ("net_down_mbps", Math.Round(down, 2)),
            ("net_up_mbps", Math.Round(up, 2)),
            ("ram_used_gb", Math.Round(ramUsed, 2)),
            ("ram_total_gb", Math.Round(ramTotal, 1)),
            ("ram_percent", Math.Round(ramPct, 1)),
            ("swap_percent", Math.Round(swapPct, 1)),
            ("disks", DiskStats.Get()),
            ("uptime_s", (int)(Environment.TickCount64 / 1000)),
            ("hostname", State.HostName),
            ("ts", now));
    }

    static double[] Round1(double[] a)
    {
        var r = new double[a.Length];
        for (int i = 0; i < a.Length; i++) r[i] = Math.Round(a[i], 1);
        return r;
    }

    (double total, double[] per) SampleCpu()
    {
        int cap = Math.Max(Environment.ProcessorCount, 4) + 8;
        int size = cap * _structSize;
        IntPtr buf = Marshal.AllocHGlobal(size);
        try
        {
            int ret;
            int st = Native.NtQuerySystemInformation(
                Native.SystemProcessorPerformanceInformation, buf, size, out ret);
            if (st != 0 || ret <= 0)
            {
                // 状态不对时退回单核整机时间，至少别让面板停住
                return (0, Array.Empty<double>());
            }

            int n = ret / _structSize;
            if (n <= 0) return (0, Array.Empty<double>());

            if (_prevIdle.Length != n)
            {
                _prevIdle = new long[n];
                _prevBusy = new long[n];
            }

            var per = new double[n];
            long sumIdle = 0, sumBusy = 0;
            for (int i = 0; i < n; i++)
            {
                var p = Marshal.PtrToStructure<Native.SYSTEM_PROCESSOR_PERFORMANCE_INFORMATION>(
                    buf + i * _structSize);
                long idle = p.IdleTime;
                long busy = p.KernelTime + p.UserTime - p.IdleTime;

                long dIdle = idle - _prevIdle[i];
                long dBusy = busy - _prevBusy[i];
                _prevIdle[i] = idle;
                _prevBusy[i] = busy;

                long dTotal = dIdle + dBusy;
                per[i] = dTotal > 0 ? Math.Clamp(dBusy * 100.0 / dTotal, 0, 100) : 0;

                sumIdle += dIdle;
                sumBusy += dBusy;
            }

            long all = sumIdle + sumBusy;
            double total = all > 0 ? Math.Clamp(sumBusy * 100.0 / all, 0, 100) : 0;
            return (total, per);
        }
        finally
        {
            Marshal.FreeHGlobal(buf);
        }
    }

    [System.Runtime.InteropServices.StructLayout(System.Runtime.InteropServices.LayoutKind.Sequential)]
    struct MEMORYSTATUSEX
    {
        public uint dwLength;
        public uint dwMemoryLoad;
        public ulong ullTotalPhys;
        public ulong ullAvailPhys;
        public ulong ullTotalPageFile;
        public ulong ullAvailPageFile;
        public ulong ullTotalVirtual;
        public ulong ullAvailVirtual;
        public ulong ullAvailExtendedVirtual;
    }

    [System.Runtime.InteropServices.DllImport("kernel32.dll", SetLastError = true)]
    [return: System.Runtime.InteropServices.MarshalAs(System.Runtime.InteropServices.UnmanagedType.Bool)]
    static extern bool GlobalMemoryStatusEx(ref MEMORYSTATUSEX lpBuffer);

    [System.Runtime.InteropServices.StructLayout(System.Runtime.InteropServices.LayoutKind.Sequential)]
    struct SYSTEM_PAGEFILE_INFORMATION
    {
        public uint NextEntryOffset;
        public uint TotalSize;      // 单位：页
        public uint TotalInUse;     // 单位：页
        public uint PeakUsage;
        public ushort Length;
        public ushort MaximumLength;
        public IntPtr Buffer;
    }

    const int SystemPageFileInformation = 18;

    /// <summary>
    /// 与 psutil 完全同口径：
    /// 物理内存 = GlobalMemoryStatusEx 的 ullTotalPhys/ullAvailPhys；
    /// 交换 = SystemPageFileInformation 里各页面文件的 TotalSize/TotalInUse
    /// （psutil 在 Windows 上统计的是「页面文件本身」的占用，不是提交量，
    ///  用 CommitTotal/CommitLimit 会得到 76% 这种完全对不上的数）。
    /// </summary>
    (double usedGb, double totalGb, double pct, double swapPct) Memory()
    {
        var ms = new MEMORYSTATUSEX { dwLength = (uint)Marshal.SizeOf<MEMORYSTATUSEX>() };
        if (!GlobalMemoryStatusEx(ref ms))
            return (0, 0, 0, 0);

        double total = ms.ullTotalPhys;
        double avail = ms.ullAvailPhys;
        double used = Math.Max(0, total - avail);
        double pct = total > 0 ? used * 100.0 / total : 0;

        // 页面文件占用
        double swapPct = 0;
        try
        {
            int size = 64 * 1024;
            IntPtr buf = Marshal.AllocHGlobal(size);
            try
            {
                int ret;
                int st = Native.NtQuerySystemInformation(SystemPageFileInformation, buf, size, out ret);
                if (st == 0 && ret > 0)
                {
                    long totalPages = 0, usedPages = 0;
                    int off = 0;
                    while (true)
                    {
                        var pf = Marshal.PtrToStructure<SYSTEM_PAGEFILE_INFORMATION>(buf + off);
                        totalPages += pf.TotalSize;
                        usedPages += pf.TotalInUse;
                        if (pf.NextEntryOffset == 0) break;
                        off += (int)pf.NextEntryOffset;
                        if (off >= size) break;
                    }
                    if (totalPages > 0)
                        swapPct = Math.Clamp(usedPages * 100.0 / totalPages, 0, 100);
                }
            }
            finally { Marshal.FreeHGlobal(buf); }
        }
        catch { }

        return (used / 1073741824.0, total / 1073741824.0, pct, swapPct);
    }
}
