using System;
using System.Collections.Generic;
using System.IO;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace MonitorX.Core;

/// <summary>
/// settings.json：字段名冻结（standby_hold / power_token）。
/// 手机端设置页能改 standby_hold；power_token 只有本机能改，且绝不下发。
/// </summary>
public static class AppSettings
{
    public const double HoldMin = 3.0;
    public const double HoldMax = 60.0;

    public static double StandbyHold { get; private set; } = 15.0;
    public static string PowerToken { get; private set; } = "";

    /// <summary>天气手动城市（open-meteo 地理编码）；空 = 按 IP 自动定位。</summary>
    public static string WeatherCity { get; private set; } = "";

    /// <summary>游戏历史保留天数（game_sessions.json 超期条目自动清理）。</summary>
    public static int HistoryRetentionDays { get; private set; } = 90;

    /// <summary>服务端下载/接收单个文件的大小上限 MB（海报下载等文件路径共用）。</summary>
    public static double MaxFileMb { get; private set; } = 10.0;

    public static DateTime LoadedAt { get; private set; } = DateTime.MinValue;
    static DateTime _mtime = DateTime.MinValue;

    public static void Load()
    {
        try
        {
            if (!File.Exists(Paths.SettingsFile)) return;
            var txt = File.ReadAllText(Paths.SettingsFile);
            var node = JsonNode.Parse(txt) as JsonObject;
            if (node is null) return;
            if (node.TryGetPropertyValue("standby_hold", out var h) && h is JsonValue hv)
            {
                if (hv.TryGetValue<double>(out var d) && !double.IsNaN(d))
                    StandbyHold = Math.Clamp(d, HoldMin, HoldMax);
            }
            if (node.TryGetPropertyValue("power_token", out var t) && t is JsonValue tv)
            {
                // 落盘可能是 DPAPI 密文（新）或明文（老）：Unprotect 两种都吃，
                // 老明文在下一次 Save() 时自动迁移成密文。
                if (tv.TryGetValue<string>(out var s)) PowerToken = SecretStore.Unprotect((s ?? "").Trim()).Trim();
            }
            if (node.TryGetPropertyValue("weather_city", out var wc) && wc is JsonValue wcv)
            {
                if (wcv.TryGetValue<string>(out var ws)) WeatherCity = (ws ?? "").Trim();
            }
            if (node.TryGetPropertyValue("history_retention_days", out var rd) && rd is JsonValue rv)
            {
                if (rv.TryGetValue<int>(out var d)) HistoryRetentionDays = Math.Clamp(d, 1, 3650);
            }
            if (node.TryGetPropertyValue("max_file_mb", out var mf) && mf is JsonValue mv)
            {
                if (mv.TryGetValue<double>(out var mb) && !double.IsNaN(mb)) MaxFileMb = Math.Clamp(mb, 0.1, 1024);
            }
        }
        catch (Exception e) { Log.Warn("settings.json 读取失败: " + e.Message); }
        _mtime = Mtime();
        LoadedAt = DateTime.Now;
    }

    public static void Save()
    {
        try
        {
            var o = new JsonObject
            {
                ["standby_hold"] = StandbyHold,
                ["power_token"] = SecretStore.Protect(PowerToken),
                ["weather_city"] = WeatherCity,
                ["history_retention_days"] = HistoryRetentionDays,
                ["max_file_mb"] = MaxFileMb,
            };
            var tmp = Paths.SettingsFile + ".tmp";
            File.WriteAllText(tmp, o.ToJsonString(new JsonSerializerOptions { WriteIndented = true }));
            File.Move(tmp, Paths.SettingsFile, overwrite: true);
            _mtime = Mtime();
        }
        catch (Exception e) { Log.Warn("settings.json 写入失败: " + e.Message); }
    }

    /// <summary>设置页改完不用重启：mtime 变了就重读。</summary>
    public static void ReloadIfChanged()
    {
        var m = Mtime();
        if (m == _mtime) return;
        Load();
    }

    static DateTime Mtime()
    {
        try { return File.GetLastWriteTimeUtc(Paths.SettingsFile); } catch { return DateTime.MinValue; }
    }

    public static Dictionary<string, object?> Public() => new()
    {
        ["standby_hold"] = StandbyHold,
        ["power_on"] = !string.IsNullOrEmpty(PowerToken),
        ["weather_city"] = WeatherCity,
    };

    public static void SetHold(double v) => StandbyHold = Math.Clamp(v, HoldMin, HoldMax);
    public static void SetWeatherCity(string v) => WeatherCity = (v ?? "").Trim();
    public static void SetHistoryRetentionDays(int v) => HistoryRetentionDays = Math.Clamp(v, 1, 3650);
    public static void SetMaxFileMb(double v) => MaxFileMb = Math.Clamp(v, 0.1, 1024);
    public static void SetPowerToken(string v) => PowerToken = (v ?? "").Trim();
}
