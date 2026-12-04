using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json.Nodes;
using System.Threading;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.ResponseCompression;
using Microsoft.AspNetCore.Server.Kestrel.Core;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Hosting;
using Microsoft.Extensions.Logging;
using MonitorX.Audio;
using MonitorX.Collect;
using MonitorX.Core;
using MonitorX.Game;
using MonitorX.Lyrics;
using MonitorX.Media;
using MonitorX.Net;

namespace MonitorX;

internal static class Program
{
    // R2：端口保持 8123 / 8124。--port/--ws-port 只为本地开第二实例做双跑对照（规格 §8）
    static int HttpPort = 8123;
    static int WsPort = 8124;
    static int DiscoveryPort = 8125;

    [DllImport("kernel32.dll")]
    static extern bool AttachConsole(int processId);

    [DllImport("kernel32.dll")]
    static extern bool AllocConsole();

    [STAThread]
    static int Main(string[] args)
    {
        bool console = args.Contains("--console") || args.Any(a => a.StartsWith("--lyrics-probe", StringComparison.Ordinal));
        bool noTray = args.Contains("--no-tray");
        foreach (var a in args)
        {
            if (a.StartsWith("--port=") && int.TryParse(a[7..], out var p1)) HttpPort = p1;
            else if (a.StartsWith("--ws-port=") && int.TryParse(a[10..], out var p2)) WsPort = p2;
            else if (a.StartsWith("--discovery-port=") && int.TryParse(a[17..], out var p3)) DiscoveryPort = p3;
        }

        if (console)
        {
            if (!AttachConsole(-1)) AllocConsole();
            try
            {
                var stdout = new StreamWriter(Console.OpenStandardOutput()) { AutoFlush = true };
                Console.SetOut(stdout);
                var stderr = new StreamWriter(Console.OpenStandardError()) { AutoFlush = true };
                Console.SetError(stderr);
            }
            catch { }
        }

        Log.Init(console);
        Log.Info("==== MonitorX 启动 ====");

        // 诊断模式：不启服务，只跑一遍歌词链路，用来回答「为什么不同步」
        var probe = args.FirstOrDefault(a => a.StartsWith("--lyrics-probe=", StringComparison.Ordinal));
        if (probe is not null)
        {
            ProbeLyrics(probe[15..]);
            return 0;
        }

        var lanIp = LanIp.Detect();
        Log.Info($"局域网地址: {(string.IsNullOrEmpty(lanIp) ? "未识别（只绑 127.0.0.1）" : lanIp)}");

        // 单实例：端口写进名字，方便本地开第二实例做双跑对照
        using var mutex = new Mutex(true, $"Local\\MonitorX_{HttpPort}", out var isFirst);
        if (!isFirst)
        {
            Log.Warn($"已有实例占用 {HttpPort}，退出");
            return 0;
        }

        Paths.Seed(Paths.GamesFile, "games.json");
        AppSettings.Load();
        GameSessions.Load();
        GameConfig.Reload();
        Pairing.Load();

        var sensors = new HardwareSensors();
        var hub = new WsHub();
        var bootAt = State.Now();
        var version = typeof(Program).Assembly.GetName().Version?.ToString(3) ?? "1.0.0";

        var builder = WebApplication.CreateBuilder(new WebApplicationOptions
        {
            Args = Array.Empty<string>(),
            ContentRootPath = Paths.BaseDir,
        });

        builder.Logging.ClearProviders();   // 日志统一走 Serilog，别让 ASP.NET 刷屏

        builder.Services.AddResponseCompression(o =>
        {
            o.EnableForHttps = true;
            o.Providers.Add<GzipCompressionProvider>();
            o.MimeTypes = new[]
            {
                "text/plain", "text/html", "text/css", "application/javascript",
                "application/json", "image/svg+xml",
            };
        });
        builder.Services.Configure<GzipCompressionProviderOptions>(o => o.Level = System.IO.Compression.CompressionLevel.Fastest);

        builder.WebHost.ConfigureKestrel(o =>
        {
            o.AddServerHeader = false;
            o.Limits.MaxRequestBodySize = 1 << 20;
            o.Limits.KeepAliveTimeout = TimeSpan.FromMinutes(5);

            // 默认只绑局域网网卡 IP + 127.0.0.1，不用 0.0.0.0（规格 §3.3）
            o.Listen(IPAddress.Loopback, HttpPort);
            o.Listen(IPAddress.Loopback, WsPort);
            if (!string.IsNullOrEmpty(lanIp) && IPAddress.TryParse(lanIp, out var ip))
            {
                o.Listen(ip, HttpPort);
                o.Listen(ip, WsPort);
            }
        });

        var app = builder.Build();

        app.UseWebSockets(new WebSocketOptions
        {
            KeepAliveInterval = TimeSpan.FromSeconds(20),   // 规格 §4.2 Net.Ws
        });
        app.UseResponseCompression();

        HttpRouter.Map(app, HttpPort, WsPort, lanIp, hub, sensors, version, bootAt);

        try
        {
            app.Start();
        }
        catch (Exception e)
        {
            Log.Error($"Kestrel 启动失败（端口 {HttpPort}/{WsPort} 被占用？）", e);
            return 1;
        }

        Log.Info($"HTTP 监听: {HttpPort}  WS 监听: {WsPort}");
        hub.StartPush(WsPort);

        Workers.Start("sampler", new SystemSampler().Run);
        Workers.Start("sensors", sensors.Run);
        Workers.Start("music", MusicLoop.Run);
        Workers.Start("spectrum", Spectrum.Run);
        Workers.Start("mic", MicThrough.Run);
        Workers.Start("game", GameLoop.Run);
        Workers.Start("procs", ProcLoop.Run);
        Workers.Start("weather", WeatherLoop.Run);
        // --test-wall=<图片>：双跑对照时手工塞一张海报，好把 /api/game/wall 的 200 分支验到
        var tw = args.FirstOrDefault(a => a.StartsWith("--test-wall=", StringComparison.Ordinal));
        if (tw is not null)
            Log.Info(Wall.SeedFrom(tw[12..]) ? $"--test-wall 已载入: {tw[12..]}" : $"--test-wall 读不到图: {tw[12..]}");
        Workers.Start("wall", Wall.Run);
        Workers.Start("watchdog", () => Watchdog(lanIp));
        Workers.Start("discovery", () => Discovery(lanIp));
        Workers.Start("http", () =>
        {
            // 阻塞到进程退出（app.Start 已经起来了，这里只是给线程一个落点）
            Thread.Sleep(Timeout.Infinite);
        });

        if (noTray)
        {
            Log.Info("无托盘模式（--no-tray）");
            try { Thread.Sleep(Timeout.Infinite); } catch { }
        }
        else
        {
            try
            {
                System.Windows.Forms.Application.EnableVisualStyles();
                System.Windows.Forms.Application.SetCompatibleTextRenderingDefault(false);
                System.Windows.Forms.Application.Run(new Tray.TrayContext(lanIp, HttpPort));
            }
            catch (Exception e)
            {
                Log.Error("托盘启动失败，退回无界面常驻", e);
                try { Thread.Sleep(Timeout.Infinite); } catch { }
            }
        }

        Log.Info("==== MonitorX 退出 ====");
        PresentMon.Stop();
        try { app.StopAsync(TimeSpan.FromSeconds(3)).GetAwaiter().GetResult(); } catch { }
        return 0;
    }

    /// <summary>
    /// 歌词链路自检：--lyrics-probe="歌名|歌手"
    /// 打印命中来源、行数、逐字命中行数，以及前 3 行的时间轴。
    /// </summary>
    static void ProbeLyrics(string arg)
    {
        var parts = arg.Split('|');
        var title = parts[0].Trim();
        var artist = parts.Length > 1 ? parts[1].Trim() : "";

        Console.WriteLine($"歌名: {title}");
        Console.WriteLine($"歌手: {artist}");
        Console.WriteLine($"lx.data.db: {(File.Exists(Paths.LxDbFile) ? Paths.LxDbFile : "不存在")}");

        var enhanced = LyricsEngine.LxEnhanced(title, artist);
        Console.WriteLine($"lx 缓存逐字: {(enhanced is null ? "未命中" : enhanced.Length + " 字节 yrc")}");

        var doc = LyricsEngine.Fetch(title, artist);
        Console.WriteLine($"来源: {doc.Src}");
        Console.WriteLine($"行数: {doc.Lines.Count}");
        if (doc.Words is not null)
            Console.WriteLine($"逐字行数: {doc.Words.Count(w => w is { Length: > 0 })}");
        LyricsEngine.SetDoc(title + "|" + artist, doc);
        var json = LyricsEngine.DocJson();
        Console.WriteLine($"文档 JSON: {json.Length} 字节，前 220 字符：");
        Console.WriteLine("  " + json[..Math.Min(220, json.Length)]);

        for (int i = 0; i < Math.Min(3, doc.Lines.Count); i++)
        {
            var (t, txt) = doc.Lines[i];
            var w = doc.Words is not null && i < doc.Words.Count ? string.Join(",", doc.Words[i]) : "-";
            Console.WriteLine($"  [{t,7:0.000}] {txt}   w={w}");
        }
    }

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

    /// <summary>
    /// 局域网自动发现（规格 §3.5）：没有 adb 传不进 --es server，所以服务端主动广播，
    /// APP 监听后弹一次配对引导（PairActivity.java:159-161 已经在听 8125）。
    ///
    /// 包格式按手机解析方 Discovery.java:77-83 冻结（R3，字段名一个都不能改）：
    ///   {"app":"monitorx","ip":...,"port":...,"ws_port":...,"pairHint":...}
    /// hostname 是这次补的：配对页要显示机器名，字段基线里也已有（monitor_server.py:126）。
    /// 基线 monitor_server.py 并没有这个线程（全文 grep 8125/udp 只有 lan_ip() 里
    /// 那句探网卡用的 SOCK_DGRAM），所以这里是按规格 §3.5 + 手机侧现有监听端补齐。
    ///
    /// 两件事：① 每 3 秒定向子网广播 + 255.255.255.255，覆盖多网卡；
    ///        ② 谁往这个端口发查询就单播回一帧 —— AP 屏蔽定向广播时手机还能自己问出来。
    /// </summary>
    static void Discovery(string lanIp)
    {
        UdpClient udp;
        try
        {
            udp = new UdpClient(DiscoveryPort);   // 绑上才能同时收查询
            udp.EnableBroadcast = true;
            udp.Client.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.Broadcast, true);
        }
        catch (Exception e)
        {
            // 端口被别的实例占了也照样能活：广播用临时端口再试一次，只是不再应答查询
            Log.Warn($"UDP {DiscoveryPort} 绑定失败，退回纯广播: {e.Message}");
            try { udp = new UdpClient { EnableBroadcast = true }; }
            catch (Exception e2) { Log.Warn("UDP 发现广播不可用: " + e2.Message); return; }
        }

        using (udp)
        {
            udp.Client.ReceiveTimeout = 900;
            long lastBeat = 0;
            Log.Info($"发现信标: UDP {DiscoveryPort}（ip={(string.IsNullOrEmpty(lanIp) ? "待识别" : lanIp)} port={HttpPort} ws_port={WsPort}）");

            while (true)
            {
                try
                {
                    var now = Environment.TickCount64;
                    if (now - lastBeat >= 3000)
                    {
                        lastBeat = now;
                        if (string.IsNullOrEmpty(lanIp)) lanIp = LanIp.Detect();   // 启动时没网卡不代表一直没有
                        var payload = Encoding.UTF8.GetBytes(Beacon(lanIp));
                        foreach (var dst in BroadcastTargets(lanIp))
                        {
                            try { udp.Send(payload, payload.Length, dst); } catch { }
                        }
                    }

                    // 应答查询。自己的广播会回环进来，所以「已经是信标」的包一律不回，
                    // 否则信标→应答→信标 会自激。
                    try
                    {
                        var ep = new IPEndPoint(IPAddress.Any, 0);
                        var got = udp.Receive(ref ep);
                        // 自激靠 IsQuery 挡（信标一定带 "ip"，不会被当成查询）；
                        // 本机 adb reverse / 诊断脚本发查询是要允许的。
                        if (got.Length is > 0 and <= 512 && IsQuery(got))
                        {
                            var reply = Encoding.UTF8.GetBytes(Beacon(lanIp));
                            udp.Send(reply, reply.Length, ep);
                        }
                    }
                    catch (SocketException se)
                        when (se.SocketErrorCode is SocketError.TimedOut or SocketError.Interrupted)
                    { }
                }
                catch (ThreadInterruptedException) { break; }
                catch (Exception e)
                {
                    Log.Warn("发现线程异常: " + e.Message);
                    Thread.Sleep(2000);
                }
            }
        }
    }

    /// <summary>信标 JSON。走序列化，别手拼 —— 机器名里带引号就会把包弄坏。</summary>
    static string Beacon(string ip) => new JsonObject
    {
        ["app"] = "monitorx",
        ["ip"] = ip,
        ["port"] = HttpPort,
        ["ws_port"] = WsPort,
        ["pairHint"] = "见托盘菜单",
        ["hostname"] = State.HostName,
    }.ToJsonString();

    /// <summary>查询 = 认得 monitorx 且不是信标本身（信标一定带 "ip"）。</summary>
    static bool IsQuery(byte[] raw)
    {
        var txt = Encoding.UTF8.GetString(raw);
        return txt.Contains("monitorx", StringComparison.OrdinalIgnoreCase)
               && !txt.Contains("\"ip\"", StringComparison.Ordinal);
    }

    /// <summary>本机能广播到的目的地址：每块在用的网卡各算一遍，再加全局广播，去重。</summary>
    static List<IPEndPoint> BroadcastTargets(string lanIp)
    {
        var list = new List<IPEndPoint>();
        void Add(string ip)
        {
            if (string.IsNullOrEmpty(ip) || !IPAddress.TryParse(ip, out var a)) return;
            if (list.Any(x => x.Address.Equals(a))) return;
            list.Add(new IPEndPoint(a, DiscoveryPort));
        }

        try
        {
            foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up) continue;
                if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork) continue;
                    var b = ua.Address.GetAddressBytes();
                    if (b[0] == 127 || b[0] == 169 && b[1] == 254) continue;
                    if (ua.IPv4Mask is { } m && m.AddressFamily == AddressFamily.InterNetwork)
                    {
                        var ab = ua.Address.GetAddressBytes(); var mb = m.GetAddressBytes();
                        var br = new byte[4];
                        for (int i = 0; i < 4; i++) br[i] = (byte)(ab[i] | ~mb[i]);
                        Add(new IPAddress(br).ToString());
                    }
                }
            }
        }
        catch { }

        if (!string.IsNullOrEmpty(lanIp)) Add(LanIp.BroadcastOf(lanIp));
        Add("255.255.255.255");
        return list;
    }
}
