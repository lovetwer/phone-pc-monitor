using System;
using System.Collections.Generic;
using System.Threading;

namespace MonitorX.Core;

/// <summary>
/// 后台线程登记。/api/selftest 用它看哪一路静默死了。
/// 各采样循环内部自己重连（不靠重启线程），所以这里只做存活观测。
/// </summary>
public static class Workers
{
    static readonly object Gate = new();
    static readonly Dictionary<string, Thread> Map = new();

    public static void Start(string name, ThreadStart fn)
    {
        var t = new Thread(() =>
        {
            try { fn(); }
            catch (Exception e) { Log.Error($"[{name}] 线程崩溃", e); }
        })
        { IsBackground = true, Name = name };
        lock (Gate) Map[name] = t;
        t.Start();
    }

    public static Dictionary<string, bool> Status()
    {
        var d = new Dictionary<string, bool>();
        lock (Gate)
            foreach (var kv in Map)
                d[kv.Key] = kv.Value.IsAlive;
        return d;
    }
}
