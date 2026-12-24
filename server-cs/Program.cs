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

internal static partial class Program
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
        Collect.WinShot.RecoverStranded();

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
        Workers.Start("notify", MonitorX.Collect.NotifyLoop.Run);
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
}
