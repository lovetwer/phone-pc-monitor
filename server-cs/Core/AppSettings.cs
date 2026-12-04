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
                if (tv.TryGetValue<string>(out var s)) PowerToken = (s ?? "").Trim();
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
                ["power_token"] = PowerToken,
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
    };

    public static void SetHold(double v) => StandbyHold = Math.Clamp(v, HoldMin, HoldMax);
    public static void SetPowerToken(string v) => PowerToken = (v ?? "").Trim();
}
