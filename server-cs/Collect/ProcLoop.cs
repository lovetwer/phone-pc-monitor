using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Text;
using System.Threading;
using MonitorX.Core;

namespace MonitorX.Collect;

/// <summary>
/// 任务管理器快照（手机端「首页下拉」抽屉）：每秒采一次进程 CPU%/内存，
/// 按 CPU 降序（同分按内存）取前 16。/api/procs 直接吐缓存字符串，不走反射。
/// </summary>
public static class ProcLoop
{
    static string snap = "{\"procs\":[]}";

    public static string Snapshot() => snap;

    // ── 进程显示名中文化：先查映射表，再读 exe 的文件描述（中文软件自带中文），都没有才用原名 ──
    static readonly Dictionary<string, string> Zh = new(StringComparer.OrdinalIgnoreCase)
    {
        ["dwm"] = "桌面窗口管理器",
        ["explorer"] = "Windows 资源管理器",
        ["svchost"] = "服务主机",
        ["csrss"] = "客户端服务器运行时",
        ["smss"] = "会话管理器",
        ["wininit"] = "Windows 启动程序",
        ["winlogon"] = "Windows 登录进程",
        ["services"] = "服务控制器",
        ["lsass"] = "本地安全授权",
        ["spoolsv"] = "打印后台处理",
        ["taskhostw"] = "任务宿主程序",
        ["sihost"] = "Shell 基础结构",
        ["ctfmon"] = "文本输入服务",
        ["audiodg"] = "Windows 音频设备",
        ["runtimebroker"] = "运行时代理",
        ["shellexperiencehost"] = "Windows 外壳体验",
        ["startmenuexperiencehost"] = "开始菜单",
        ["searchapp"] = "Windows 搜索",
        ["searchhost"] = "Windows 搜索",
        ["applicationframehost"] = "应用框架宿主",
        ["system"] = "System 系统进程",
        ["registry"] = "注册表",
        ["memory compression"] = "内存压缩",
        ["msmpeng"] = "Microsoft Defender 防病毒",
        ["nissrv"] = "Defender 网络服务",
        ["securityhealthservice"] = "Windows 安全中心",
        ["chrome"] = "谷歌浏览器",
        ["msedge"] = "Edge 浏览器",
        ["firefox"] = "火狐浏览器",
        ["wechat"] = "微信",
        ["wechatappex"] = "微信小程序",
        ["qq"] = "QQ",
        ["dingtalk"] = "钉钉",
        ["wemeet"] = "腾讯会议",
        ["feishu"] = "飞书",
        ["notepad"] = "记事本",
        ["calc"] = "计算器",
        ["mspaint"] = "画图",
        ["cmd"] = "命令提示符",
        ["taskmgr"] = "任务管理器",
        ["devenv"] = "Visual Studio",
        ["trae"] = "Trae",
        ["trae cn"] = "Trae CN",
        ["qqmusic"] = "QQ音乐",
        ["cloudmusic"] = "网易云音乐",
        ["lx-music-desktop"] = "洛雪音乐",
        ["sunloginclient"] = "向日葵远程",
        ["localsend_app"] = "LocalSend",
        ["baidunetdisk"] = "百度网盘",
        ["yundetectservice"] = "百度网盘组件",
        ["aliyunpan"] = "阿里云盘",
        ["steam"] = "Steam",
        ["wegame"] = "WeGame",
        ["nba2kol2"] = "NBA2KOL2",
        ["vmware-tray"] = "VMware 托盘",
        ["mspcmanager"] = "微软电脑管家",
        ["mspcmanagerservice"] = "微软电脑管家服务",
        ["mspcmanagercore"] = "微软电脑管家核心",
        ["mspcmanagerprotection"] = "微软电脑管家防护",
        ["wmiprvse"] = "WMI 提供程序宿主",
        ["trafficmonitor"] = "流量监控",
        ["searchindexer"] = "Windows 搜索索引器",
        ["wallpaper32"] = "壁纸引擎",
        ["dotnet"] = ".NET 宿主",
    };

    // 按 exe 文件描述兜底翻译（进程名进不了映射表、但描述是固定英文的）
    static readonly Dictionary<string, string> DescZh = new(StringComparer.OrdinalIgnoreCase)
    {
        ["Visual Studio Background Download"] = "Visual Studio 后台下载",
    };

    static readonly Dictionary<string, string> DispCache = new(StringComparer.OrdinalIgnoreCase);

    static string DispName(Process p)
    {
        var key = p.ProcessName;
        lock (DispCache) if (DispCache.TryGetValue(key, out var v)) return v;
        string r;
        if (Zh.TryGetValue(key, out var z)) r = z;
        else
        {
            r = null!;
            try { r = p.MainModule?.FileVersionInfo?.FileDescription ?? ""; } catch { r = ""; }
            if (string.IsNullOrWhiteSpace(r)) r = key;
            else if (DescZh.TryGetValue(r, out var d)) r = d;
        }
        lock (DispCache) DispCache[key] = r;
        return r;
    }

    public static void Run()
    {
        Log.Info("ProcLoop 启动");
        var prev = new Dictionary<int, (TimeSpan T, DateTime At)>();
        while (true)
        {
            try
            {
                var now = DateTime.UtcNow;
                var rows = new List<(string N, int Pid, double Cpu, double Mem)>();
                var next = new Dictionary<int, (TimeSpan, DateTime)>();
                foreach (var p in Process.GetProcesses())
                {
                    using (p)
                    {
                        try
                        {
                            var t = p.TotalProcessorTime;
                            double cpu = 0;
                            if (prev.TryGetValue(p.Id, out var old))
                            {
                                double dt = (now - old.At).TotalSeconds;
                                if (dt > 0.2)
                                    cpu = (t - old.T).TotalMilliseconds / (dt * 1000 * Environment.ProcessorCount) * 100;
                            }
                            next[p.Id] = (t, now);
                            double mem = p.WorkingSet64 / 1048576.0;
                            if (cpu < 0.05 && mem < 24) continue;   // 系统杂音不进榜
                            rows.Add((DispName(p), p.Id, Math.Round(Math.Max(0, cpu), 1), Math.Round(mem)));
                        }
                        catch { }
                    }
                }
                prev = next;

                rows.Sort((a, b) => b.Cpu != a.Cpu ? b.Cpu.CompareTo(a.Cpu) : b.Mem.CompareTo(a.Mem));

                double cpuT = 0, memU = 0, memT = 0;
                try { cpuT = Convert.ToDouble(Core.State.Get("cpu_percent") ?? 0); } catch { }
                try { memU = Convert.ToDouble(Core.State.Get("ram_used_gb") ?? 0); } catch { }
                try { memT = Convert.ToDouble(Core.State.Get("ram_total_gb") ?? 0); } catch { }
                var inv = System.Globalization.CultureInfo.InvariantCulture;

                var sb = new StringBuilder(2048);
                sb.Append("{\"procs\":[");
                for (int i = 0; i < rows.Count && i < 60; i++)
                {
                    if (i > 0) sb.Append(',');
                    sb.Append("{\"n\":");
                    Core.State.AppendString(sb, rows[i].N);
                    sb.Append(",\"pid\":").Append(rows[i].Pid);
                    sb.Append(",\"cpu\":").Append(rows[i].Cpu.ToString("0.#", inv));
                    sb.Append(",\"mem\":").Append(rows[i].Mem.ToString("0", inv));
                    sb.Append('}');
                }
                sb.Append("],\"cpu\":").Append(cpuT.ToString("0.#", inv))
                  .Append(",\"memU\":").Append(memU.ToString("0.#", inv))
                  .Append(",\"memT\":").Append(memT.ToString("0.#", inv))
                  .Append('}');
                snap = sb.ToString();
            }
            catch { }
            Thread.Sleep(1000);
        }
    }
}
