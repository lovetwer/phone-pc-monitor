using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Text;
using System.Text.Json.Nodes;
using System.Threading;
using MonitorX.Core;
using MonitorX.Game;
using MonitorX.Lyrics;
using MonitorX.Media;

namespace MonitorX;

/// <summary>Program 的分部文件：由 Program.cs 机械拆出，只搬代码不改行为。</summary>
internal static partial class Program
{
    /// <summary>
    /// 5 分钟一次存活巡检：哪一路静默断了就在日志里点名。
    /// 各采样线程自己重连，这里只负责「让断了这件事看得见」（规格目标 4）。
    /// </summary>
    static void Watchdog(string lanIp)
    {
        while (true)
        {
            Thread.Sleep(TimeSpan.FromMinutes(5));
            try
            {
                var now = State.Now();
                void Check(string name, double ts, double limit)
                {
                    if (ts <= 0) return;
                    var age = now - ts;
                    if (age > limit) Log.Warn($"[巡检] {name} 已 {age:0}s 没有新数据");
                }

                Check("SMTC", Src.Smtc, 180);
                Check("洛雪 API", LxApi.LastOkAt, 300);
                Check("PresentMon", Src.Pm, 120);
                Check("频谱", Src.Spec, 120);
                Log.Info($"[巡检] 面板 {lanIp}:{HttpPort} 运行中");
            }
            catch (Exception e) { Log.Warn("巡检异常: " + e.Message); }
        }
    }
}
