using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading;
using MonitorX.Core;

namespace MonitorX.Game;

/// <summary>
/// PresentMon 子进程 + 滚动窗口帧率（规格 §4.2 Game.PresentMon / Game.OrphanGuard）。
/// 生命周期用 Job Object（JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE）管住：
/// 服务被强杀时内核会关掉 job 句柄，子进程跟着死，不留孤儿占 ETW 会话。
/// </summary>
public static class PresentMon
{
    const string SessionName = "pcmon_fps";

    static Process? _proc;
    static IntPtr _job;
    static CancellationTokenSource? _cts;
    static Thread? _thread;
    public static double LastRowAt { get; private set; }

    public static bool Running => _proc is not null;

    // ── Job Object ──
    const int JobObjectExtendedLimitInformation = 9;
    const uint JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE = 0x2000;

    [StructLayout(LayoutKind.Sequential)]
    struct IO_COUNTERS
    {
        public ulong ReadOperationCount, WriteOperationCount, OtherOperationCount;
        public ulong ReadTransferCount, WriteTransferCount, OtherTransferCount;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct JOBOBJECT_BASIC_LIMIT_INFORMATION
    {
        public long PerProcessUserTimeLimit;
        public long PerJobUserTimeLimit;
        public uint LimitFlags;
        public UIntPtr MinimumWorkingSetSize;
        public UIntPtr MaximumWorkingSetSize;
        public uint ActiveProcessLimit;
        public UIntPtr Affinity;
        public uint PriorityClass;
        public uint SchedulingClass;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct JOBOBJECT_EXTENDED_LIMIT_INFORMATION
    {
        public JOBOBJECT_BASIC_LIMIT_INFORMATION BasicLimitInformation;
        public IO_COUNTERS IoInfo;
        public UIntPtr ProcessMemoryLimit;
        public UIntPtr JobMemoryLimit;
        public UIntPtr PeakProcessMemoryUsed;
        public UIntPtr PeakJobMemoryUsed;
    }

    [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
    static extern IntPtr CreateJobObject(IntPtr sec, string? name);

    [DllImport("kernel32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    static extern bool SetInformationJobObject(IntPtr job, int infoClass, IntPtr info, int len);

    [DllImport("kernel32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    static extern bool AssignProcessToJobObject(IntPtr job, IntPtr proc);

    [DllImport("kernel32.dll")]
    [return: MarshalAs(UnmanagedType.Bool)]
    static extern bool CloseHandle(IntPtr h);

    static IntPtr EnsureJob()
    {
        if (_job != IntPtr.Zero) return _job;
        var job = CreateJobObject(IntPtr.Zero, null);
        if (job == IntPtr.Zero) return IntPtr.Zero;
        var ext = new JOBOBJECT_EXTENDED_LIMIT_INFORMATION();
        ext.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
        int len = Marshal.SizeOf<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>();
        IntPtr p = Marshal.AllocHGlobal(len);
        try
        {
            Marshal.StructureToPtr(ext, p, false);
            SetInformationJobObject(job, JobObjectExtendedLimitInformation, p, len);
        }
        finally { Marshal.FreeHGlobal(p); }
        _job = job;
        return job;
    }

    public static void Start(int pid)
    {
        Stop();
        _cts = new CancellationTokenSource();
        var ct = _cts.Token;
        _thread = new Thread(() => ReadLoop(ct)) { IsBackground = true, Name = "presentmon" };
        _thread.Start();
    }

    /// <summary>只杀当前子进程，读取线程会自动把它重新拉起来（对应 Python 的「30s 无输出强杀」）。</summary>
    public static void KillChild()
    {
        try
        {
            var p = _proc;
            if (p is not null && !p.HasExited) p.Kill(entireProcessTree: true);
        }
        catch { }
    }

    public static void Stop()    {
        try { _cts?.Cancel(); } catch { }
        var proc = _proc;
        _proc = null;
        if (proc is not null)
        {
            try
            {
                if (!proc.HasExited) { proc.Kill(entireProcessTree: true); proc.WaitForExit(3000); }
            }
            catch { }
            try { proc.Dispose(); } catch { }
        }
        try { _thread?.Join(3000); } catch { }
        _thread = null;
        _cts?.Dispose();
        _cts = null;
    }

    static void ReadLoop(CancellationToken ct)
    {
        var frames = new Dictionary<int, List<(double T, double Ms)>>();
        int pidCol = -1, msCol = -1;
        double lastCalc = 0;
        int lastBestPid = -1, lastBestCount = 0;

        while (!ct.IsCancellationRequested)
        {
            Process? proc = null;
            try
            {
                var psi = new ProcessStartInfo(Paths.PresentMonExe)
                {
                    UseShellExecute = false,
                    RedirectStandardOutput = true,
                    RedirectStandardError = true,
                    RedirectStandardInput = true,
                    CreateNoWindow = true,
                };
                foreach (var a in new[] { "--output_stdout", "--no_console_stats", "--stop_existing_session", "--session_name", SessionName })
                    psi.ArgumentList.Add(a);

                proc = Process.Start(psi);
                if (proc is null) { Thread.Sleep(5000); continue; }
                _proc = proc;

                var job = EnsureJob();
                if (job != IntPtr.Zero) AssignProcessToJobObject(job, proc.Handle);

                LastRowAt = State.Now();
                Src.Pm = LastRowAt;
                pidCol = -1;
                msCol = -1;

                string? line;
                while (!ct.IsCancellationRequested && (line = proc.StandardOutput.ReadLine()) is not null)
                {
                    var s = line.Trim();
                    if (s.Length == 0) continue;
                    LastRowAt = State.Now();
                    Src.Pm = LastRowAt;

                    var row = s.Split(',');
                    if (pidCol < 0)
                    {
                        if (row.Length > 2)
                        {
                            int p = Array.IndexOf(row, "ProcessID");
                            int m = Array.IndexOf(row, "MsBetweenPresents");
                            if (p >= 0 && m >= 0) { pidCol = p; msCol = m; }
                        }
                        continue;
                    }
                    if (row.Length <= Math.Max(pidCol, msCol)) continue;
                    if (!int.TryParse(row[pidCol], out var rowPid)) continue;
                    if (!double.TryParse(row[msCol], System.Globalization.NumberStyles.Float,
                            System.Globalization.CultureInfo.InvariantCulture, out var ms)) continue;
                    if (ms <= 0 || ms > 10000) continue;      // 切后台/加载页的离谱间隔

                    var now = State.Now();
                    if (!frames.TryGetValue(rowPid, out var lst)) { lst = new List<(double, double)>(); frames[rowPid] = lst; }
                    lst.Add((now, ms));
                    int drop = 0;
                    while (drop < lst.Count && lst[drop].T < now - 10.5) drop++;
                    if (drop > 0) lst.RemoveRange(0, drop);

                    if (now - lastCalc < 0.5) continue;
                    lastCalc = now;

                    // 谁在真正渲染？取最近 1s 帧数最多的进程
                    int bestPid = -1, bestN = 0;
                    foreach (var kv in frames)
                    {
                        int n = 0;
                        foreach (var (t, _) in kv.Value) if (t >= now - 1.0) n++;
                        if (n > bestN) { bestPid = kv.Key; bestN = n; }
                    }

                    var dead = new List<int>();
                    foreach (var kv in frames)
                        if (kv.Value.Count == 0 || kv.Value[^1].T < now - 10.5) dead.Add(kv.Key);
                    foreach (var d in dead) frames.Remove(d);

                    if (bestPid < 0) continue;

                    // PID 连续 5 个周期（2.5s）当选才切换 state，避免抖动
                    if (bestPid == lastBestPid) lastBestCount++;
                    else { lastBestPid = bestPid; lastBestCount = 1; }
                    bool stable = lastBestCount >= 5;

                    var recent = new List<double>();
                    foreach (var (t, m) in frames[bestPid]) if (t >= now - 1.0) recent.Add(m);
                    if (recent.Count == 0) continue;

                    double avgMs = 0;
                    foreach (var m in recent) avgMs += m;
                    avgMs /= recent.Count;
                    double fps = 1000.0 / avgMs;

                    var lows = new List<double>();
                    foreach (var (t, m) in frames[bestPid]) if (t >= now - 10.0) lows.Add(1000.0 / m);
                    lows.Sort();
                    int k = Math.Max(1, lows.Count / 100);
                    double low1 = 0;
                    for (int i = 0; i < k && i < lows.Count; i++) low1 += lows[i];
                    low1 /= Math.Min(k, Math.Max(1, lows.Count));

                    double fpsR = Math.Round(Math.Min(fps, 9999), 1);
                    double lowR = Math.Round(Math.Min(low1, fps), 1);

                    lock (State.Gate)
                    {
                        State.SetAll(
                            ("fps", fpsR),
                            ("fps_1low", lowR),
                            ("frame_ms", Math.Round(avgMs, 2)));
                        State.GameFpsTs = now;
                        if (stable && State.Get("game_pid") is int gp && gp != bestPid)
                            State.Set("game_pid", bestPid);   // 页面 PID 跟随渲染进程
                    }
                    GameSessions.Sample(fpsR, lowR);
                }
            }
            catch (Exception e)
            {
                if (!ct.IsCancellationRequested) Log.Warn("PresentMon 读取异常: " + e.Message);
            }
            finally
            {
                if (proc is not null)
                {
                    try { if (!proc.HasExited) proc.Kill(entireProcessTree: true); } catch { }
                    try { proc.Dispose(); } catch { }
                }
                _proc = null;
            }

            if (ct.IsCancellationRequested) break;
            Thread.Sleep(1000);
        }
        _proc = null;
    }
}
