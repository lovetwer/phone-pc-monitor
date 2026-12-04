using System;
using System.IO;

namespace MonitorX.Core;

/// <summary>
/// 全部落盘路径。契约文件（games.json / settings.json / game_sessions.json）挪到
/// %APPDATA%\MonitorX，字段名不变；首次运行从 web\ 里播种默认值。
/// </summary>
public static class Paths
{
    public static string BaseDir { get; } = AppContext.BaseDirectory;

    public static string WebDir => Path.Combine(BaseDir, "web");
    public static string ToolsDir => Path.Combine(BaseDir, "tools");

    public static string DataDir { get; } = EnsureDir(
        Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "MonitorX"));

    public static string GamesFile => Path.Combine(DataDir, "games.json");
    public static string SettingsFile => Path.Combine(DataDir, "settings.json");
    public static string SessionsFile => Path.Combine(DataDir, "game_sessions.json");
    public static string PairingFile => Path.Combine(DataDir, "pairing.json");
    public static string WallDir => EnsureDir(Path.Combine(DataDir, "game_walls"));
    public static string LogDir => EnsureDir(Path.Combine(DataDir, "logs"));

    public static string DashboardFile => Path.Combine(WebDir, "dashboard.html");
    public static string PresentMonExe => Path.Combine(ToolsDir, "PresentMon.exe");

    public static string LxDataDir => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "lx-music-desktop", "LxDatas");

    public static string LxDbFile => Path.Combine(LxDataDir, "lx.data.db");
    public static string LxConfigFile => Path.Combine(LxDataDir, "config_v2.json");

    static string EnsureDir(string p)
    {
        try { Directory.CreateDirectory(p); } catch { /* 只读环境也别炸 */ }
        return p;
    }

    /// <summary>目标文件不存在时，用随包附带的默认值播种一次。</summary>
    public static void Seed(string target, string bundledName)
    {
        try
        {
            if (File.Exists(target)) return;
            var src = Path.Combine(WebDir, bundledName);
            if (!File.Exists(src)) return;
            File.Copy(src, target, overwrite: false);
        }
        catch { }
    }
}
