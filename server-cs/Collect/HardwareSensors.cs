using System;
using System.Collections.Generic;
using System.Linq;
using System.Security.Principal;
using System.Threading;
using LibreHardwareMonitor.Hardware;
using MonitorX.Core;

namespace MonitorX.Collect;

/// <summary>
/// 内嵌 LibreHardwareMonitorLib（不再需要 52 MB 的 LHM GUI 进程 + WMI 轮询）。
/// 规格 §4.2 / §3.1：
/// - 连接失败必须重连，不能退出线程（Python 版一次失败就永久 return，温度整块空白）
/// - 连续 3 次拿不到任何温度 = 驱动没加载，清空读数并重建
/// - 未提权时只缺温度类字段，其余数据照常出
/// </summary>
public sealed class HardwareSensors
{
    readonly object _gate = new();
    Computer? _computer;
    int _misses;
    Sample? _lastGood;   // 降级用：短暂读不到时先顶上次的好值，并置 sensors_stale=true
    public double LastOkAt { get; private set; }

    /// <summary>"ok" | "blocked" | "needs_elevation"（规格 §3.1 的 selftest 字段）</summary>
    public string DriverStatus { get; private set; } = "needs_elevation";

    public static bool IsElevated
    {
        get
        {
            try
            {
                using var id = WindowsIdentity.GetCurrent();
                return new WindowsPrincipal(id).IsInRole(WindowsBuiltInRole.Administrator);
            }
            catch { return false; }
        }
    }

    sealed class UpdateVisitor : IVisitor
    {
        public void VisitComputer(IComputer computer) => computer.Traverse(this);
        public void VisitHardware(IHardware hardware)
        {
            try { hardware.Update(); } catch { }
            foreach (var sub in hardware.SubHardware) sub.Accept(this);
        }
        public void VisitSensor(ISensor sensor) { }
        public void VisitParameter(IParameter parameter) { }
    }

    public void Run()
    {
        Log.Info($"HardwareSensors 启动（提权={IsElevated}）");
        var visitor = new UpdateVisitor();
        while (true)
        {
            if (_computer is null)
            {
                if (!TryOpen())
                {
                    State.ClearSensors();
                    Thread.Sleep(5000);
                    continue;
                }
            }

            try
            {
                var c = _computer!;
                c.Accept(visitor);
                var sample = Read(c);

                if (sample.CpuTemp is not null || sample.GpuTemp is not null) _lastGood = sample;
                State.SetAll(
                    ("sensors_stale", sample.CpuTemp is null && sample.GpuTemp is null),
                    ("cpu_temp", sample.CpuTemp),
                    ("cpu_power_w", sample.CpuPower),
                    ("cpu_clock_mhz", sample.CpuClock),
                    ("cpu_volt_v", sample.CpuVolt),
                    ("gpu_temp", sample.GpuTemp),
                    ("gpu_load", sample.GpuLoad),
                    ("gpu_mem_used_gb", sample.GpuMemUsedGb),
                    ("gpu_mem_total_gb", sample.GpuMemTotalGb),
                    ("fans", sample.Fans));

                if (sample.CpuTemp is null && sample.GpuTemp is null)
                {
                    _misses++;
                    if (_misses >= 3)
                    {
                        Log.Warn("连续 3 次无温度数据：驱动未加载或传感器被拦，重建连接并清空读数");
                        State.ClearSensors();
                        State.Set("sensors_stale", true);
                        Reopen();
                        _misses = 0;
                    }
                    else if (_lastGood is not null)
                    {
                        // 降级：1~2 次读空先回填上次的好值（已由上面 SetAll 置 sensors_stale=true），
                        // 监控链路不断流；前端看到 stale 就知道这组数是旧的。
                        var g = _lastGood;
                        State.SetAll(
                            ("cpu_temp", g.CpuTemp),
                            ("cpu_power_w", g.CpuPower),
                            ("cpu_clock_mhz", g.CpuClock),
                            ("cpu_volt_v", g.CpuVolt),
                            ("gpu_temp", g.GpuTemp),
                            ("gpu_load", g.GpuLoad),
                            ("gpu_mem_used_gb", g.GpuMemUsedGb),
                            ("gpu_mem_total_gb", g.GpuMemTotalGb),
                            ("fans", g.Fans));
                    }
                }
                else
                {
                    _misses = 0;
                    LastOkAt = State.Now();
                    DriverStatus = sample.CpuTemp is not null
                        ? "ok"
                        : (IsElevated ? "blocked" : "needs_elevation");
                }
            }
            catch (Exception e)
            {
                // 降级：采样抛错不清空整链——有上次好值就顶着并标 stale，没有才清
                Log.Error("传感器采样失败，重建连接", e);
                if (_lastGood is null) State.ClearSensors();
                State.Set("sensors_stale", true);
                Reopen();
            }

            Thread.Sleep(1000);
        }
    }

    bool TryOpen()
    {
        try
        {
            var c = new Computer
            {
                IsCpuEnabled = true,
                IsGpuEnabled = true,
                IsMotherboardEnabled = true,
                IsControllerEnabled = true,
                IsStorageEnabled = false,
                IsMemoryEnabled = false,
                IsNetworkEnabled = false,
            };
            c.Open();
            lock (_gate) _computer = c;
            Log.Info("LibreHardwareMonitorLib 已连接（进程内，无独立 GUI）");
            DriverStatus = IsElevated ? "ok" : "needs_elevation";
            return true;
        }
        catch (Exception e)
        {
            Log.Warn("LibreHardwareMonitorLib 打开失败（5s 后重试）: " + e.Message);
            DriverStatus = IsElevated ? "blocked" : "needs_elevation";
            lock (_gate) _computer = null;
            return false;
        }
    }

    void Reopen()
    {
        lock (_gate)
        {
            try { _computer?.Close(); } catch { }
            _computer = null;
        }
    }

    sealed class Sample
    {
        public double? CpuTemp, CpuPower, CpuClock, CpuVolt;
        public double? GpuTemp, GpuLoad, GpuMemUsedGb, GpuMemTotalGb;
        public Dictionary<string, int> Fans = new();
    }

    static Sample Read(Computer c)
    {
        var s = new Sample();
        double? cpuVoltFallback = null;
        double? vcore = null;
        double gpuEngine = 0;
        double? gpuMemUsedMb = null, gpuMemTotalMb = null, gpuMemFreeMb = null;
        var cpuCands = new Dictionary<string, double>();

        var hws = new List<IHardware>();
        void Walk(IHardware h)
        {
            hws.Add(h);
            foreach (var sub in h.SubHardware) Walk(sub);
        }
        foreach (var h in c.Hardware) Walk(h);

        foreach (var hw in hws)
        {
            var type = hw.HardwareType;
            bool isCpu = type == HardwareType.Cpu;
            bool isGpu = type is HardwareType.GpuNvidia or HardwareType.GpuAmd or HardwareType.GpuIntel;
            bool isBoard = type == HardwareType.Motherboard || type == HardwareType.SuperIO;

            foreach (var sen in hw.Sensors)
            {
                var v = sen.Value;
                if (v is null) continue;
                double val = v.Value;
                var name = sen.Name ?? "";

                if (sen.SensorType == SensorType.Fan)
                {
                    try { s.Fans[name] = val > 0 ? (int)Math.Round(val) : 0; } catch { }
                    continue;
                }

                if (isBoard && sen.SensorType == SensorType.Voltage && name == "Vcore")
                {
                    vcore = Math.Round(val, 3);
                    continue;
                }

                if (isCpu)
                {
                    switch (sen.SensorType)
                    {
                        case SensorType.Temperature:
                            if (name is "CPU Package" or "Core (Tctl/Tdie)" or "Core Max" or "Core Average")
                                cpuCands[name] = val;
                            break;
                        case SensorType.Power:
                            if (name.Contains("Package", StringComparison.OrdinalIgnoreCase))
                                s.CpuPower = Math.Round(val, 1);
                            break;
                        case SensorType.Clock:
                            if (s.CpuClock is null && name.Contains("Core #1"))
                                s.CpuClock = Math.Round(val);
                            break;
                        case SensorType.Voltage:
                            if (name == "Core (SVI2 TFN)") s.CpuVolt = Math.Round(val, 3);
                            else if (name == "CPU Core" && cpuVoltFallback is null) cpuVoltFallback = Math.Round(val, 3);
                            else if (name.StartsWith("Core #") && name.EndsWith(" VID") && cpuVoltFallback is null)
                                cpuVoltFallback = Math.Round(val, 3);
                            break;
                    }
                    continue;
                }

                if (isGpu)
                {
                    switch (sen.SensorType)
                    {
                        case SensorType.Temperature:
                            if (name == "GPU Core") s.GpuTemp = val;
                            break;
                        case SensorType.Load:
                            if (name == "GPU Core") s.GpuLoad = Math.Round(val, 1);
                            else if (name.StartsWith("D3D ")) gpuEngine = Math.Max(gpuEngine, val);
                            break;
                        case SensorType.Data:
                            if (name == "GPU Memory Used") gpuMemUsedMb = val;
                            break;
                        case SensorType.SmallData:
                            if (name == "GPU Memory Total") gpuMemTotalMb = val;
                            else if (name == "GPU Memory Free") gpuMemFreeMb = val;
                            else if (name == "GPU Memory Used") gpuMemUsedMb = val;
                            break;
                    }
                }
            }
        }

        foreach (var nm in new[] { "CPU Package", "Core (Tctl/Tdie)", "Core Max", "Core Average" })
            if (cpuCands.TryGetValue(nm, out var t)) { s.CpuTemp = t; break; }

        // 主板 Vcore 比 AMD SVI2 更接近真实核心电压，取得到就优先用
        s.CpuVolt = vcore ?? s.CpuVolt ?? cpuVoltFallback;

        // D3D 各引擎实际负载比 "GPU Core" 稳（AMD 的 Core 传感器会瞬时乱跳）
        if (gpuEngine > 0) s.GpuLoad = Math.Round(gpuEngine, 1);

        if (gpuMemTotalMb is not null && gpuMemFreeMb is not null)
            s.GpuMemUsedGb = Math.Round((gpuMemTotalMb.Value - gpuMemFreeMb.Value) / 1024.0, 2);
        else if (gpuMemUsedMb is not null)
            s.GpuMemUsedGb = Math.Round(gpuMemUsedMb.Value / 1024.0, 2);
        if (gpuMemTotalMb is not null) s.GpuMemTotalGb = Math.Round(gpuMemTotalMb.Value / 1024.0, 2);

        // 内核驱动被拦时 LHM 给的是 0 或 NaN 而不是缺省。NaN 更阴：State.Num() 把它
        // 序列化成 "0"，面板于是画出 0°C / 0W / 0MHz 当成真实读数，自检也会因为
        // 「CpuTemp 不为 null」误报 ok。
        s.CpuTemp = Live(s.CpuTemp);
        s.CpuPower = Live(s.CpuPower);
        s.CpuClock = Live(s.CpuClock);
        s.CpuVolt = Live(s.CpuVolt);
        s.GpuTemp = Live(s.GpuTemp);

        return s;
    }

    /// <summary>把「没有读数」统一收敛成 null，别让 0 或 NaN 冒充有效数据。</summary>
    static double? Live(double? v) =>
        v is null || double.IsNaN(v.Value) || double.IsInfinity(v.Value) || v <= 0 ? null : v;
}
