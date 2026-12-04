using System;
using System.Collections.Generic;
using System.IO;
using MonitorX.Core;

namespace MonitorX.Collect;

/// <summary>
/// 盘符容量：30 秒缓存。disk_usage 走系统调用，机械盘/U 盘还可能是秒级，
/// 没必要每秒查。全部失败时保留上一次结果，别让面板突然空了。
/// </summary>
public static class DiskStats
{
    static readonly object Gate = new();
    static double _at;
    static List<object> _cache = new();

    public static List<object> Get()
    {
        lock (Gate)
        {
            var now = State.Now();
            if (now - _at < 30.0) return _cache;

            var list = new List<object>();
            try
            {
                foreach (var d in DriveInfo.GetDrives())
                {
                    try
                    {
                        if (!d.IsReady) continue;
                        var t = d.DriveType;
                        if (t != DriveType.Fixed && t != DriveType.Removable && t != DriveType.Network)
                            continue;
                        long total = d.TotalSize;
                        long free = d.TotalFreeSpace;
                        if (total <= 0) continue;
                        long used = total - free;
                        list.Add(new Dictionary<string, object?>
                        {
                            ["mount"] = d.Name.TrimEnd('\\'),
                            ["used_gb"] = Math.Round(used / 1073741824.0, 1),
                            ["total_gb"] = Math.Round(total / 1073741824.0, 1),
                            ["percent"] = Math.Round(used * 100.0 / total, 1),
                        });
                    }
                    catch { }
                }
            }
            catch (Exception e) { Log.Warn("磁盘枚举失败: " + e.Message); }

            if (list.Count > 0)
            {
                _at = now;
                _cache = list;
            }
            return _cache;
        }
    }
}
