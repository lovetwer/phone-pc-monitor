using System;
using System.Collections.Generic;
using System.IO;
using System.Text.Json.Nodes;
using MonitorX.Core;

namespace MonitorX.Game;

public sealed class GameEntry
{
    public string? Name;
    public bool Main;
}

/// <summary>
/// games.json 白名单，按 mtime 热加载。条目兼容 '进程名' 与 {exe,name,main} 两种写法。
/// main 标记游戏本体——只有 main 进程在渲染才算「在玩」（规格 §7 #17/#22）。
/// </summary>
public static class GameConfig
{
    static readonly object Gate = new();
    static Dictionary<string, GameEntry> _games = new();
    static DateTime _mtime = DateTime.MinValue;

    public static double PollInterval { get; private set; } = 2.0;
    public static double FpsExitDelay { get; private set; } = 8.0;
    public static double WallInterval { get; private set; } = 5.0;
    public static double IdleExit { get; private set; } = 90.0;

    public static Dictionary<string, GameEntry> Games
    {
        get { lock (Gate) return _games; }
    }

    public static void Reload()
    {
        DateTime mt;
        try { mt = File.GetLastWriteTimeUtc(Paths.GamesFile); }
        catch { return; }
        lock (Gate)
        {
            if (mt == _mtime) return;
            _mtime = mt;
        }

        try
        {
            var node = JsonNode.Parse(File.ReadAllText(Paths.GamesFile)) as JsonObject;
            if (node is null) return;
            var wl = new Dictionary<string, GameEntry>(StringComparer.OrdinalIgnoreCase);

            if (node["games"] is JsonArray arr)
            {
                foreach (var item in arr)
                {
                    if (item is JsonObject o)
                    {
                        var exe = (o["exe"]?.GetValue<string>() ?? "").Trim().ToLowerInvariant();
                        if (exe.Length == 0) continue;
                        var nm = (o["name"]?.GetValue<string>() ?? "").Trim();
                        wl[exe] = new GameEntry
                        {
                            Name = nm.Length > 0 ? nm : null,
                            Main = o["main"]?.GetValue<bool>() ?? false,
                        };
                    }
                    else if (item is JsonValue v && v.TryGetValue<string>(out var s))
                    {
                        var exe = (s ?? "").Trim().ToLowerInvariant();
                        if (exe.Length > 0) wl[exe] = new GameEntry();
                    }
                }
            }

            double GetD(string k, double def)
            {
                try { return node[k] is JsonValue jv && jv.TryGetValue<double>(out var d) ? d : def; }
                catch { return def; }
            }

            lock (Gate)
            {
                _games = wl;
                PollInterval = Math.Max(1.0, GetD("poll_interval_s", 2));
                FpsExitDelay = Math.Max(0.0, GetD("fps_exit_delay_s", 8));
                WallInterval = Math.Max(2.0, GetD("wall_interval_s", 5));
                IdleExit = Math.Max(30.0, GetD("idle_exit_s", 90));
            }
            if (wl.Count > 0) Log.Info($"games.json loaded: {wl.Count} 条白名单");
        }
        catch (Exception e)
        {
            Log.Warn("games.json 解析失败: " + e.Message);
        }
    }
}
