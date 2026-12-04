using System;
using System.IO;
using Serilog;
using Serilog.Events;

namespace MonitorX.Core;

/// <summary>
/// 日志：滚动文件（logs/app-.log，保留 7 天）+ 控制台。
/// 静默降级是这套系统最难查的病，所以每条降级路径都必须留下痕迹。
/// </summary>
public static class Log
{
    static bool _ready;

    public static void Init(bool withConsole)
    {
        if (_ready) return;
        var cfg = new LoggerConfiguration()
            .MinimumLevel.Information()
            .WriteTo.File(
                Path.Combine(Paths.LogDir, "app-.log"),
                rollingInterval: RollingInterval.Day,
                retainedFileCountLimit: 7,
                shared: true,
                outputTemplate: "{Timestamp:yyyy-MM-dd HH:mm:ss.fff} [{Level:u3}] {Message:lj}{NewLine}{Exception}");

        if (withConsole)
        {
            try { cfg = cfg.WriteTo.Console(); } catch { }
        }

        Serilog.Log.Logger = cfg.CreateLogger();
        _ready = true;
    }

    public static void Info(string m) => Serilog.Log.Information(m);
    public static void Warn(string m) => Serilog.Log.Warning(m);
    public static void Error(string m, Exception? e = null) => Serilog.Log.Error(e, m);
}
