using System;
using System.Collections.Generic;
using System.IO;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using MonitorX.Core;

namespace MonitorX.Game;

/// <summary>
/// 每局报表（规格 §7 #23）。进游戏起一局，退出时把平均帧/1% low/时长压进历史（保留最近 30 局）。
/// 同游戏换进程（大厅 → 对局本体）算 switch，不算新一局。
/// </summary>
public static class GameSessions
{
    sealed class Cur
    {
        public int Pid;
        public string Name = "";
        public string? Exe;
        public double T0;
        public int N;
        public double Sum;
        public double? Low;
        public double? Peak;
    }

    static readonly object Gate = new();
    static Cur? _cur;
    static readonly List<Dictionary<string, object?>> List = new();

    public static void Load()
    {
        try
        {
            if (!File.Exists(Paths.SessionsFile)) return;
            var arr = JsonNode.Parse(File.ReadAllText(Paths.SessionsFile)) as JsonArray;
            if (arr is null) return;
            lock (Gate)
            {
                List.Clear();
                foreach (var it in arr)
                {
                    if (it is not JsonObject o) continue;
                    List.Add(new Dictionary<string, object?>
                    {
                        ["name"] = o["name"]?.GetValue<string>(),
                        ["exe"] = o["exe"]?.GetValue<string>(),
                        ["start"] = o["start"]?.GetValue<long>() ?? 0,
                        ["end"] = o["end"]?.GetValue<long>() ?? 0,
                        ["dur_s"] = o["dur_s"]?.GetValue<int>() ?? 0,
                        ["avg"] = o["avg"]?.GetValue<double>() ?? 0,
                        ["low1"] = o["low1"]?.GetValue<double?>(),
                        ["peak"] = o["peak"]?.GetValue<double?>(),
                    });
                    if (List.Count >= 30) break;
                }
                PruneLocked();
            }
        }
        catch (Exception e) { Log.Warn("game_sessions.json 读取失败: " + e.Message); }
    }

    /// <summary>开一局（调用方持 State.Gate）</summary>
    public static void Start(int pid, string name, string? exe)
    {
        lock (Gate)
        {
            _cur = new Cur { Pid = pid, Name = name, Exe = exe, T0 = State.Now() };
        }
    }

    /// <summary>同一款游戏换了进程：接着累计，不算新的一局。</summary>
    public static bool Switch(int pid, string name)
    {
        lock (Gate)
        {
            if (_cur is not null && _cur.Name == name)
            {
                _cur.Pid = pid;
                return true;
            }
            return false;
        }
    }

    public static void Sample(double fps, double? low1)
    {
        if (fps <= 0) return;
        lock (Gate)
        {
            var s = _cur;
            if (s is null) return;
            s.N++;
            s.Sum += fps;
            if (low1 is not null) s.Low = s.Low is null ? low1 : Math.Min(s.Low.Value, low1.Value);
            s.Peak = s.Peak is null ? fps : Math.Max(s.Peak.Value, fps);
        }
    }

    public static void End()
    {
        Cur? s;
        lock (Gate)
        {
            s = _cur;
            _cur = null;
        }
        if (s is null || s.N < 3) return;   // 切进程闪进闪出的两三帧不配占一格

        var end = State.Now();
        var dur = (int)(end - s.T0);
        var avg = Math.Round(s.Sum / s.N, 1);
        double? low = s.Low is null ? null : Math.Round(s.Low.Value, 1);
        double? peak = s.Peak is null ? null : Math.Round(s.Peak.Value, 1);

        var ent = new Dictionary<string, object?>
        {
            ["name"] = s.Name,
            ["exe"] = s.Exe,
            ["start"] = (long)s.T0,
            ["end"] = (long)end,
            ["dur_s"] = dur,
            ["avg"] = avg,
            ["low1"] = low,
            ["peak"] = peak,
        };

        lock (Gate)
        {
            List.Insert(0, ent);
            if (List.Count > 30) List.RemoveRange(30, List.Count - 30);
            PruneLocked();
        }

        try
        {
            var arr = new JsonArray();
            lock (Gate)
                foreach (var e in List)
                    arr.Add(JsonSerializer.SerializeToNode(e));
            File.WriteAllText(Paths.SessionsFile, arr.ToJsonString());
        }
        catch (Exception e) { Log.Warn("game_sessions.json 写入失败: " + e.Message); }

        Log.Info($"本局结束: {s.Name} {dur}s 均 {avg} 1%low {low}");
    }

    /// <summary>
    /// 历史保留策略：start 早于 (现在 - settings.json 的 history_retention_days 天) 的条目删掉。
    /// 默认 90 天；条数上限 30 局是原有口径，两者同时生效。调用方须持 Gate。
    /// </summary>
    static void PruneLocked()
    {
        var cutoff = (long)State.Now() - (long)AppSettings.HistoryRetentionDays * 86400L;
        List.RemoveAll(e => e.TryGetValue("start", out var st) && st is long s0 && s0 > 0 && s0 < cutoff);
    }

    public static string Json()
    {
        var sb = new StringBuilder(1024);
        sb.Append("{\"list\":[");
        long day0 = DayStart();
        int todayS = 0, rounds = 0;
        bool first = true;

        lock (Gate)
        {
            foreach (var e in List)
            {
                if (!first) sb.Append(',');
                first = false;
                sb.Append(JsonSerializer.Serialize(e));
                if (e.TryGetValue("start", out var st) && st is long s0 && s0 >= day0)
                {
                    todayS += e.TryGetValue("dur_s", out var d) && d is int dv ? dv : 0;
                    rounds++;
                }
            }
        }

        sb.Append("],\"today_s\":").Append(todayS).Append(",\"rounds\":").Append(rounds).Append('}');
        return sb.ToString();
    }

    /// <summary>本地零点。服务端算好，手机和 PC 的时区差就不影响统计口径。</summary>
    static long DayStart()
    {
        var now = DateTime.Now;
        var zero = new DateTime(now.Year, now.Month, now.Day, 0, 0, 0, DateTimeKind.Local);
        return new DateTimeOffset(zero).ToUnixTimeSeconds();
    }
}
