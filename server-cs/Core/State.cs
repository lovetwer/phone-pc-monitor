using System;
using System.Collections.Generic;
using System.IO;
using System.Text;
using System.Text.Json;

namespace MonitorX.Core;

/// <summary>
/// 1 Hz 整包的全局状态。字段名是冻结契约（规格 §5.1），一个都不能改名。
/// 采样线程只写这里，推送节奏由 WsHub 统一控制。
/// </summary>
public static class State
{
    public static readonly object Gate = new();

    static readonly Dictionary<string, object?> V = new()
    {
        ["cpu_percent"] = 0.0,
        ["cpu_per_core"] = Array.Empty<double>(),
        ["cpu_temp"] = null,
        ["cpu_power_w"] = null,
        ["cpu_clock_mhz"] = null,
        ["cpu_volt_v"] = null,
        ["ram_used_gb"] = 0.0,
        ["ram_total_gb"] = 0.0,
        ["ram_percent"] = 0.0,
        ["swap_percent"] = 0.0,
        ["gpu_temp"] = null,
        ["gpu_load"] = null,
        ["gpu_mem_used_gb"] = null,
        ["gpu_mem_total_gb"] = null,
        ["fans"] = new Dictionary<string, int>(),
        ["net_down_mbps"] = 0.0,
        ["net_up_mbps"] = 0.0,
        ["disks"] = Array.Empty<object>(),
        ["uptime_s"] = 0,
        ["hostname"] = SafeHostName(),
        ["weather"] = null,
        ["ts"] = 0.0,
        ["music"] = null,
        // 游戏模式（PresentMon 实时帧率）
        ["mode"] = "normal",
        ["game_name"] = null,
        ["game_exe"] = null,
        ["game_pid"] = null,
        ["fps"] = null,
        ["fps_1low"] = null,
        ["frame_ms"] = null,
        ["game_start"] = null,
    };

    /// <summary>音乐快照（含内部 ts，序列化时换成 age）。</summary>
    public sealed class MusicInfo
    {
        public string Title = "";
        public string Artist = "";
        public bool Playing;
        public double Pos;
        public double Dur;
        public int Idx = -1;
        public int Nl;
        public int Lrev = -1;
        public bool Hold;
        public double Ts;      // 快照时刻（epoch 秒），只在本进程内用
    }

    public static MusicInfo? Music;

    /// <summary>频谱（28 段 0–100），由 Audio.Spectrum 写、WsHub 读。</summary>
    public static readonly object SpecGate = new();
    public static int[]? Spec;

    /// <summary>game_fps_ts：帧数据新鲜度，不对外下发。</summary>
    public static double GameFpsTs;

    public static string HostName = SafeHostName();

    static string SafeHostName()
    {
        try { return Environment.MachineName; } catch { return "PC"; }
    }

    public static void Set(string key, object? value)
    {
        lock (Gate) V[key] = value;
    }

    public static void SetAll(params (string Key, object? Value)[] pairs)
    {
        lock (Gate)
            foreach (var (k, v) in pairs) V[k] = v;
    }

    public static object? Get(string key)
    {
        lock (Gate) return V.TryGetValue(key, out var v) ? v : null;
    }

    /// <summary>把 LHM 的 9 个字段清空。断了就清，别留一个看起来很正常的假温度。</summary>
    public static readonly string[] SensorFields =
    {
        "cpu_temp", "cpu_power_w", "cpu_clock_mhz", "cpu_volt_v",
        "gpu_temp", "gpu_load", "gpu_mem_used_gb", "gpu_mem_total_gb", "fans",
    };

    public static void ClearSensors()
    {
        lock (Gate)
            foreach (var k in SensorFields)
                V[k] = k == "fans" ? new Dictionary<string, int>() : null;
    }

    /// <summary>前端资源版本号：dashboard.html 的 mtime。</summary>
    public static long FrontendVersion()
    {
        try { return new DateTimeOffset(File.GetLastWriteTimeUtc(Paths.DashboardFile)).ToUnixTimeSeconds(); }
        catch { return 0; }
    }

    public static long _ver = FrontendVersion();

    /// <summary>
    /// 序列化 1 Hz 整包。/api/stats 与 WS 同构（规格 §5.1 里 spec / ws_port 也在包内）。
    /// </summary>
    public static string ToJson(int wsPort)
    {
        var sb = new StringBuilder(2048);
        lock (Gate)
        {
            sb.Append('{');
            bool first = true;
            foreach (var kv in V)
            {
                if (kv.Key == "music") continue;
                if (!first) sb.Append(',');
                first = false;
                AppendKey(sb, kv.Key);
                AppendValue(sb, kv.Value);
            }

            sb.Append(",\"music\":");
            var m = Music;
            if (m is null) sb.Append("null");
            else
            {
                sb.Append('{');
                AppendKey(sb, "title"); AppendString(sb, m.Title);
                sb.Append(',');
                AppendKey(sb, "artist"); AppendString(sb, m.Artist);
                sb.Append(',');
                AppendKey(sb, "playing"); sb.Append(m.Playing ? "true" : "false");
                sb.Append(',');
                AppendKey(sb, "pos"); sb.Append(Num(m.Pos));
                sb.Append(',');
                AppendKey(sb, "dur"); sb.Append(Num(m.Dur));
                sb.Append(',');
                AppendKey(sb, "idx"); sb.Append(m.Idx);
                sb.Append(',');
                AppendKey(sb, "nl"); sb.Append(m.Nl);
                sb.Append(',');
                AppendKey(sb, "lrev"); sb.Append(m.Lrev);
                sb.Append(',');
                // 用 age 而不是绝对时间戳：手机与 PC 的时钟不需要同步
                AppendKey(sb, "age");
                sb.Append(Num(Math.Round(Math.Max(0.0, Now() - (m.Ts <= 0 ? Now() : m.Ts)), 2)));
                sb.Append(',');
                AppendKey(sb, "hold"); sb.Append(m.Hold ? "true" : "false");
                sb.Append('}');
            }

            sb.Append(",\"mic\":");
            sb.Append(Audio.MicThrough.PublicJson());

            sb.Append(",\"spec\":");
            lock (SpecGate) AppendValue(sb, Spec);

            sb.Append(',');
            AppendKey(sb, "ver"); sb.Append(_ver);
            sb.Append(',');
            AppendKey(sb, "ws_port"); sb.Append(wsPort);
            sb.Append('}');
        }
        return sb.ToString();
    }

    public static double Now() => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() / 1000.0;

    // ── 手写 JSON 片段（每帧都要跑，别走反射）──
    static void AppendKey(StringBuilder sb, string k)
    {
        sb.Append('"').Append(k).Append("\":");
    }

    public static void AppendString(StringBuilder sb, string? s)
    {
        if (s is null) { sb.Append("null"); return; }
        sb.Append('"');
        foreach (var c in s)
        {
            switch (c)
            {
                case '"': sb.Append("\\\""); break;
                case '\\': sb.Append("\\\\"); break;
                case '\n': sb.Append("\\n"); break;
                case '\r': sb.Append("\\r"); break;
                case '\t': sb.Append("\\t"); break;
                default:
                    if (c < 0x20) sb.Append("\\u").Append(((int)c).ToString("x4"));
                    else sb.Append(c);
                    break;
            }
        }
        sb.Append('"');
    }

    static string Num(double d)
    {
        if (double.IsNaN(d) || double.IsInfinity(d)) return "0";
        return d.ToString("0.###", System.Globalization.CultureInfo.InvariantCulture);
    }

    static void AppendValue(StringBuilder sb, object? v)
    {
        switch (v)
        {
            case null: sb.Append("null"); break;
            case string s: AppendString(sb, s); break;
            case bool b: sb.Append(b ? "true" : "false"); break;
            case int i: sb.Append(i); break;
            case long l: sb.Append(l); break;
            case float f: sb.Append(Num(f)); break;
            case double d: sb.Append(Num(d)); break;
            case int[] arr:
                sb.Append('[');
                for (int i = 0; i < arr.Length; i++) { if (i > 0) sb.Append(','); sb.Append(arr[i]); }
                sb.Append(']');
                break;
            case double[] arr:
                sb.Append('[');
                for (int i = 0; i < arr.Length; i++) { if (i > 0) sb.Append(','); sb.Append(Num(arr[i])); }
                sb.Append(']');
                break;
            case Dictionary<string, int> fans:
                sb.Append('{');
                bool f0 = true;
                foreach (var kv in fans)
                {
                    if (!f0) sb.Append(',');
                    f0 = false;
                    AppendString(sb, kv.Key);
                    sb.Append(':').Append(kv.Value);
                }
                sb.Append('}');
                break;
            default:
                sb.Append(JsonSerializer.Serialize(v));
                break;
        }
    }
}
