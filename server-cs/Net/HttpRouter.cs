using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json.Nodes;
using System.Threading.Tasks;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Http;
using MonitorX.Audio;
using MonitorX.Collect;
using MonitorX.Core;
using MonitorX.Diag;
using MonitorX.Game;
using MonitorX.Lyrics;
using MonitorX.Media;

namespace MonitorX.Net;

/// <summary>
/// 路由表（规格 §5.2）。端口 8123 = HTTP，8124 = WS，都在同一台 Kestrel 上。
/// 鉴权：/api/* 除 /api/pair 外都要 token；127.0.0.1 永远放行（adb reverse 与 curl 用）。
/// </summary>
public static class HttpRouter
{
    public static void Map(
        WebApplication app, int httpPort, int wsPort, string lanIp, WsHub hub,
        HardwareSensors sensors, string version, double bootAt)
    {
        // ── 端口职责分离 + 鉴权 + WS 握手 ──
        // 注意：旧网页端连的是 ws://host:8124/（根路径），不是 /ws ——
        // 所以 8124 上任何路径的升级请求都要接，只按端口区分职责。
        app.Use(async (ctx, next) =>
        {
            var ua = ctx.Request.Headers.UserAgent.ToString();
            if (ua.Length > 0) Src.Ua = ua.Length > 200 ? ua[..200] : ua;

            // ── 限流（回环豁免，与鉴权口径一致）──
            if (!IsLoopback(ctx))
            {
                var rpath = ctx.Request.Path.Value ?? "/";
                var rip = ctx.Connection.RemoteIpAddress?.ToString() ?? "-";
                bool limited =
                    ctx.WebSockets.IsWebSocketRequest ? !RateLimits.WsPerIp.TryTake(rip) :
                    rpath == "/api/pair" ? !RateLimits.PairPerIp.TryTake(rip) :
                    rpath is "/api/power" or "/api/proc/kill" ? !RateLimits.SensitivePerIp.TryTake(rip) :
                    rpath.StartsWith("/api/", StringComparison.Ordinal) ? !RateLimits.ApiPerIp.TryTake(rip) :
                    false;
                if (limited)
                {
                    Log.Warn($"限流拒绝: {rpath} 来自 {rip}");
                    ctx.Response.StatusCode = 429;
                    ctx.Response.ContentType = "application/json; charset=utf-8";
                    await ctx.Response.WriteAsync("{\"ok\":false,\"err\":\"rate limited\"}");
                    return;
                }
            }

            if (ctx.WebSockets.IsWebSocketRequest)
            {
                if (!OriginOk(ctx, lanIp))
                {
                    Log.Warn("WS 拒绝：Origin 不在白名单 " + ctx.Request.Headers.Origin);
                    ctx.Response.StatusCode = 403;
                    return;
                }
                if (!IsLoopback(ctx) && !IsAuthed(ctx))
                {
                    Log.Warn($"WS 401 鉴权失败 path={ctx.Request.Path} ip={ctx.Connection.RemoteIpAddress} tok={TokenOf(ctx)?.Length ?? 0}字");
                    ctx.Response.StatusCode = 401;
                    return;
                }
                using var socket = await ctx.WebSockets.AcceptWebSocketAsync();
                try
                {
                    await hub.HandleAsync(socket, ua);
                }
                catch (Exception e)
                {
                    Log.Warn($"WS 会话异常 path={ctx.Request.Path}: {e.Message}");
                }
                return;
            }

            if (ctx.Connection.LocalPort == wsPort)
            {
                ctx.Response.StatusCode = 404;
                await ctx.Response.WriteAsync("not found");
                return;
            }

            // ── 鉴权 ──
            var path = ctx.Request.Path.Value ?? "/";
            if (path.StartsWith("/api/", StringComparison.Ordinal) && path != "/api/pair" &&
                !IsLoopback(ctx) && !IsAuthed(ctx))
            {
                ctx.Response.StatusCode = 401;
                ctx.Response.ContentType = "application/json; charset=utf-8";
                await ctx.Response.WriteAsync("{\"ok\":false,\"err\":\"pairing required\"}");
                return;
            }

            await next();
        });

        // ── 页面 ──
        Get(app, "/", (HttpContext ctx) => ServeEntry(ctx));
        Get(app, "/index.html", (HttpContext ctx) => ServeEntry(ctx));
        Get(app, "/standby.html", (HttpContext ctx) => ServeFile(
            ctx, Path.Combine(Paths.WebDir, "assets", "standby.html"),
            "text/html; charset=utf-8", "no-cache"));
        Get(app, "/gsap.min.js", (HttpContext ctx) => ServeFile(
            ctx, Path.Combine(Paths.WebDir, "gsap.min.js"),
            "application/javascript", "public, max-age=86400"));

        // ── 只读 API ──
        Get(app, "/api/stats", async (HttpContext ctx) =>
        {
            await WriteJson(ctx, State.ToJson(wsPort));
        });

        // 任务管理器快照（手机首页下拉抽屉，开着时才轮询）
        Get(app, "/api/procs", async (HttpContext ctx) =>
        {
            await WriteJson(ctx, MonitorX.Collect.ProcLoop.Snapshot());
        });

        // 窗口镜像：列窗口 + 抓窗口画面转 JPEG（手机 Mirror 页轮询拉图）
        Get(app, "/api/windows", async (HttpContext ctx) =>
        {
            await WriteJson(ctx, WinShot.ListJson());
        });

        Get(app, "/api/winshot", async (HttpContext ctx) =>
        {
            long h = 0;
            try { h = long.Parse(ctx.Request.Query["h"].ToString()); } catch { }
            int w = 960;
            try { w = Math.Clamp(int.Parse(ctx.Request.Query["w"].ToString()), 240, 1600); } catch { }
            var jpg = WinShot.Shot(h, w);
            if (jpg is null)
            {
                ctx.Response.StatusCode = 404;
                await ctx.Response.WriteAsync("no shot");
                return;
            }
            ctx.Response.ContentType = "image/jpeg";
            ctx.Response.Headers.CacheControl = "no-store";
            await ctx.Response.Body.WriteAsync(jpg);
        });

        // 窗口画面实时串流：MJPEG（multipart/x-mixed-replace）一条长连接持续推帧，
        // 手机 Mirror 页收一帧上一屏。窗口没了直接收流，手机端 failN 自动退回列表。
        Get(app, "/api/winstream", async (HttpContext ctx) =>
        {
            long h = 0;
            try { h = long.Parse(ctx.Request.Query["h"].ToString()); } catch { }
            int w = 960;
            try { w = Math.Clamp(int.Parse(ctx.Request.Query["w"].ToString()), 240, 1600); } catch { }

            // 首帧重试：最小化窗口刚做屏外租赁 / 窗口刚拖动尺寸时，前一两帧可能还没画出来，
            // 别一上来就 404 让手机反复重连。窗口句柄没了则立即放弃。
            byte[]? jpg = WinShot.Shot(h, w, useCache: false);
            for (int i = 0; jpg is null && i < 12 && WinShot.Exists(h); i++)
            {
                await Task.Delay(120, ctx.RequestAborted);
                jpg = WinShot.Shot(h, w, useCache: false);
            }
            if (jpg is null)
            {
                ctx.Response.StatusCode = 404;
                await ctx.Response.WriteAsync("no shot");
                return;
            }
            ctx.Response.ContentType = "multipart/x-mixed-replace; boundary=frame";
            ctx.Response.Headers.CacheControl = "no-store";
            try
            {
                int nullStreak = 0;
                while (!ctx.RequestAborted.IsCancellationRequested)
                {
                    if (jpg is not null)
                    {
                        await ctx.Response.WriteAsync(
                            "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + jpg.Length + "\r\n\r\n");
                        await ctx.Response.Body.WriteAsync(jpg);
                        await ctx.Response.WriteAsync("\r\n");
                        await ctx.Response.Body.FlushAsync();
                        nullStreak = 0;
                    }
                    else
                    {
                        // 偶发抓图失败（窗口最小化切换/拖动/纯色未合成）不直接掐断整条流；
                        // 连续 ~3s 抓不到或窗口已关闭才结束响应，让手机走断线重连。
                        if (!WinShot.Exists(h) || ++nullStreak >= 30) break;
                    }

                    // 目标 ~15fps：先抓下一帧（耗时计入预算），剩余时间才睡；抓图慢就自然降帧
                    var t1 = Environment.TickCount64;
                    jpg = WinShot.Shot(h, w, useCache: false);
                    int wait = (nullStreak > 0 ? 100 : 66) - (int)(Environment.TickCount64 - t1);
                    if (wait > 0) await Task.Delay(wait, ctx.RequestAborted);
                }
            }
            catch (OperationCanceledException) { }
            catch (Exception e) { Core.Log.Info("winstream 结束: " + e.Message); }
        });

        Get(app, "/api/lyrics", async (HttpContext ctx) =>
        {
            // 客户端可以带自己屏幕上那首歌的 title/artist：以请求的 key 判定，
            // 服务端已切歌时不把新歌的歌词盖到旧歌的请求上（参数不再被忽略）。
            string? wantKey = null;
            var qTitle = ctx.Request.Query["title"].ToString();
            if (qTitle.Length > 0)
            {
                var qArtist = ctx.Request.Query["artist"].ToString();
                wantKey = (qTitle + "|" + qArtist).ToLowerInvariant();
            }

            string? musicKey;
            lock (State.Gate)
                musicKey = State.Music is null ? null
                    : (State.Music.Title + "|" + State.Music.Artist).ToLowerInvariant();

            var key = wantKey ?? musicKey;
            // 刚切歌、歌词还没抓到：404，前端保留上一屏而不是清空
            if (!LyricsEngine.Matches(key))
            {
                ctx.Response.StatusCode = 404;
                await ctx.Response.WriteAsync("no lyrics");
                return;
            }
            await WriteJson(ctx, LyricsEngine.DocJson());
        });

        Get(app, "/api/music/art", async (HttpContext ctx) =>
        {
            var want = ctx.Request.Query["k"].ToString();
            byte[]? blk;
            string ctype;
            string? mkey;
            lock (MusicLoop.ArtGate)
            {
                blk = MusicLoop.ArtBytes;
                ctype = MusicLoop.ArtCtype;
                mkey = MusicLoop.ArtKey;
            }

            // 歌名对不上就不发，别把上一首的封面糊到新歌上
            if (blk is not null && want.Length > 0 && mkey is not null &&
                LyricsEngine.Norm(want.Split('|')[0]) != LyricsEngine.Norm(mkey.Split('|')[0]))
                blk = null;

            if (blk is null)
            {
                ctx.Response.StatusCode = 404;
                await ctx.Response.WriteAsync("no art");
                return;
            }
            ctx.Response.ContentType = ctype;
            ctx.Response.Headers.CacheControl = "no-store";
            await ctx.Response.Body.WriteAsync(blk);
        });

        Get(app, "/api/game/wall", async (HttpContext ctx) =>
        {
            // ?k= 只是「现在哪款游戏的海报」这个标识（客户端传 game_exe，见 Game.java:113），
            // 出图本身走内存里的 Wall.Bytes，不参与路径拼接 —— 但它是完全外部可控的字符串。
            // 哪天这里接上「按 key 去 game_walls 找文件」，未校验的 k 就是现成的目录穿越入口，
            // 所以在校验层就把它钉成安全文件名，不合法直接 400（客户端拿 null 会退回纯色底）。
            var want = ctx.Request.Query["k"].ToString();
            if (want.Length > 0 && !Wall.KeyOk(want))
            {
                ctx.Response.StatusCode = 400;
                await ctx.Response.WriteAsync("bad key");
                return;
            }

            byte[]? blk;
            lock (Wall.Gate) blk = Wall.Bytes;
            if (blk is null)
            {
                ctx.Response.StatusCode = 404;
                await ctx.Response.WriteAsync("no wall");
                return;
            }
            ctx.Response.ContentType = "image/jpeg";
            // 基线这里是 public, max-age=300（monitor_server.py:2340），但海报是跟着
            // 当前游戏/对局走的：缓存 5 分钟 = 换了游戏手机还贴着上一款的图。
            ctx.Response.Headers.CacheControl = "no-store";
            await ctx.Response.Body.WriteAsync(blk);
        });

        Get(app, "/api/game/sessions", async (HttpContext ctx) =>
        {
            await WriteJson(ctx, GameSessions.Json());
        });

        Get(app, "/api/settings", async (HttpContext ctx) =>
        {
            await WriteJson(ctx, System.Text.Json.JsonSerializer.Serialize(AppSettings.Public()));
        });

        Get(app, "/api/selftest", async (HttpContext ctx) =>
        {
            await WriteJson(ctx, Selftest.Json(bootAt, lanIp, httpPort, wsPort, hub, sensors, version));
        });

        Get(app, "/api/wsclients", async (HttpContext ctx) =>
        {
            await WriteJson(ctx, "{\"clients\":" + hub.Count + "}");
        });

        // ── 写 API ──
        app.MapPost("/api/pair", async (HttpContext ctx) =>
        {
            var body = await ReadJson(ctx);
            var code = body?["code"]?.GetValue<string>() ?? "";
            var name = body?["name"]?.GetValue<string>() ?? "";
            var token = Pairing.Pair(code, name, ctx.Request.Headers.UserAgent.ToString(), ctx.Connection.RemoteIpAddress?.ToString() ?? "");
            if (token is null)
            {
                ctx.Response.StatusCode = 403;
                await WriteJson(ctx, "{\"ok\":false,\"err\":\"bad code\"}");
                return;
            }
            ctx.Response.Cookies.Append("mx_tok", token, new CookieOptions
            {
                HttpOnly = true,
                SameSite = SameSiteMode.Lax,
                Path = "/",
                MaxAge = TimeSpan.FromDays(3650),
            });
            await WriteJson(ctx, "{\"ok\":true,\"token\":\"" + token + "\"}");
        });

        // 结束进程（手机任务管理器）：系统关键进程和自己禁杀
        app.MapPost("/api/proc/kill", async (HttpContext ctx) =>
        {
            var body = await ReadJson(ctx);
            // 高危操作：服务端强制要求二次确认标记，客户端没走确认 UI 的请求一律拒绝
            if (body?["confirm"] is not JsonValue cf || !cf.TryGetValue<bool>(out var cfv) || !cfv)
            {
                ctx.Response.StatusCode = 400;
                await WriteJson(ctx, "{\"ok\":false,\"err\":\"confirmation required\"}");
                return;
            }
            int pid = 0;
            try { pid = body?["pid"]?.GetValue<int>() ?? 0; } catch { }
            if (pid <= 4)
            {
                ctx.Response.StatusCode = 400;
                await WriteJson(ctx, "{\"ok\":false,\"err\":\"bad pid\"}");
                return;
            }
            string[] no =
            {
                "idle", "system", "csrss", "smss", "wininit", "winlogon", "services",
                "lsass", "svchost", "dwm", "memory compression", "registry", "secure system",
                "monitorx",
            };
            try
            {
                using var p = System.Diagnostics.Process.GetProcessById(pid);
                if (Array.IndexOf(no, p.ProcessName.ToLowerInvariant()) >= 0)
                {
                    await WriteJson(ctx, "{\"ok\":false,\"err\":\"protected\"}");
                    return;
                }
                p.Kill();
                await WriteJson(ctx, "{\"ok\":true}");
            }
            catch (Exception e)
            {
                ctx.Response.StatusCode = 400;
                await WriteJson(ctx, "{\"ok\":false,\"err\":\"kill failed\"}");
                Log.Info("杀进程失败 pid=" + pid + "：" + e.Message);
            }
        });

        app.MapPost("/api/music/control", async (HttpContext ctx) =>
        {
            var body = await ReadJson(ctx);
            var action = body?["action"]?.GetValue<string>() ?? "";
            string[] ok = { "toggle", "play", "pause", "next", "prev", "mute", "vol_up", "vol_down" };
            if (Array.IndexOf(ok, action) < 0)
            {
                ctx.Response.StatusCode = 400;
                await ctx.Response.WriteAsync("bad action");
                return;
            }
            MusicLoop.Enqueue(action);
            await WriteJson(ctx, "{\"ok\":true}");
        });

        // 给副屏宠物发消息/事件（托盘小窗、脚本 curl 均可调）：进限流队列由宠物剧场自动演出
        app.MapPost("/api/notify", async (HttpContext ctx) =>
        {
            var body = await ReadJson(ctx);
            string title = body?["title"]?.GetValue<string>() ?? "";
            string text = body?["body"]?.GetValue<string>() ?? body?["text"]?.GetValue<string>() ?? "";
            string appName = body?["app"]?.GetValue<string>() ?? "主人留言";
            string kind = body?["kind"]?.GetValue<string>() ?? "user";
            string act = body?["action"]?.GetValue<string>() ?? "";
            string petArg = body?["pet"]?.GetValue<string>() ?? "";
            if (act.Length > 0) NotifyLoop.PetCommand(act, petArg);
            NotifyLoop.Enqueue(appName, title, text, kind);
            await WriteJson(ctx, "{\"ok\":true}");
        });

        // 电脑端遥控副屏宠物：{"action":"feed|play|pat|cool|switch|select","pet":"0|1|2"}
        app.MapPost("/api/pet", async (HttpContext ctx) =>
        {
            var body = await ReadJson(ctx);
            string act = body?["action"]?.GetValue<string>() ?? "";
            string petArg = body?["pet"]?.GetValue<string>() ?? "";
            NotifyLoop.PetCommand(act, petArg);
            await WriteJson(ctx, "{\"ok\":true}");
        });

        app.MapPost("/api/mic", async (HttpContext ctx) =>
        {
            var body = await ReadJson(ctx);
            var action = body?["action"]?.GetValue<string>() ?? "toggle";
            double? gain = null;
            try
            {
                if (body?["gain"] is JsonValue gv && gv.TryGetValue<double>(out var g)) gain = g;
            }
            catch { }

            bool? on = action switch
            {
                "on" => true,
                "off" => false,
                "toggle" => !MicThrough.IsOn,
                _ => null,
            };
            if (on is null)
            {
                ctx.Response.StatusCode = 400;
                await ctx.Response.WriteAsync("bad action");
                return;
            }
            MicThrough.Apply(on, gain);
            await WriteJson(ctx, MicThrough.PublicJson());
        });

        app.MapPost("/api/settings", async (HttpContext ctx) =>
        {
            var body = await ReadJson(ctx);
            if (body is null)
            {
                ctx.Response.StatusCode = 400;
                await ctx.Response.WriteAsync("bad request");
                return;
            }
            try
            {
                if (body["standby_hold"] is JsonValue hv && hv.TryGetValue<double>(out var h))
                    AppSettings.SetHold(h);

                if (body["weather_city"] is JsonValue wcv && wcv.TryGetValue<string>(out var wc))
                    AppSettings.SetWeatherCity(wc);

                // 只有本机（PC 上直接编辑/调用）能改口令，手机改不了
                if (body["power_token"] is JsonValue tv && tv.TryGetValue<string>(out var t) && IsLoopback(ctx))
                    AppSettings.SetPowerToken(t);

                AppSettings.Save();
            }
            catch
            {
                ctx.Response.StatusCode = 400;
                await ctx.Response.WriteAsync("bad request");
                return;
            }
            await WriteJson(ctx, System.Text.Json.JsonSerializer.Serialize(AppSettings.Public()));
        });

        app.MapPost("/api/power", async (HttpContext ctx) =>
        {
            var want = AppSettings.PowerToken;
            if (string.IsNullOrEmpty(want))
            {
                ctx.Response.StatusCode = 403;
                await WriteJson(ctx, "{\"ok\":false,\"err\":\"power disabled\"}");
                return;
            }

            var body = await ReadJson(ctx);
            var action = body?["action"]?.GetValue<string>() ?? "";
            var token = body?["token"]?.GetValue<string>() ?? "";
            var rip2 = ctx.Connection.RemoteIpAddress?.ToString() ?? "";
            var nowSec = DateTimeOffset.UtcNow.ToUnixTimeSeconds();
            if (RateLimits.PowerGuard.IsLocked(rip2, nowSec))
            {
                ctx.Response.StatusCode = 429;
                await WriteJson(ctx, "{\"ok\":false,\"err\":\"rate limited\"}");
                return;
            }
            // 电源口令是这台机器上唯一能干「关机」的凭据，明文 != 会把它变成可时序化的旁路。
            if (!Pairing.SecretEquals(token, want))
            {
                RateLimits.PowerGuard.RecordFailure(rip2, nowSec);
                Log.Warn($"电源控制口令错误，来自 {ctx.Connection.RemoteIpAddress}");
                ctx.Response.StatusCode = 403;
                await WriteJson(ctx, "{\"ok\":false,\"err\":\"bad token\"}");
                return;
            }
            RateLimits.PowerGuard.RecordSuccess(rip2);
            // 高危操作二次确认：口令对也要带确认标记（客户端 4 秒「确认?」闸通过后才发）
            if (body?["confirm"] is not JsonValue pf || !pf.TryGetValue<bool>(out var pfv) || !pfv)
            {
                ctx.Response.StatusCode = 400;
                await WriteJson(ctx, "{\"ok\":false,\"err\":\"confirmation required\"}");
                return;
            }

            (string File, string Args, string Msg)? cmd = action switch
            {
                "shutdown" => ("shutdown", "/s /t 5", "5 秒后关机"),
                "restart" => ("shutdown", "/r /t 5", "5 秒后重启"),
                "sleep" => ("rundll32.exe", "powrprof.dll,SetSuspendState 0,1,0", "进入睡眠"),
                "lock" => ("rundll32.exe", "user32.dll,LockWorkStation", "锁定屏幕"),
                _ => null,
            };
            if (cmd is null)
            {
                ctx.Response.StatusCode = 400;
                await ctx.Response.WriteAsync("bad action");
                return;
            }

            Log.Info($"电源控制: {action} -> {cmd.Value.Msg} (来自 {ctx.Connection.RemoteIpAddress})");
            try
            {
                var psi = new ProcessStartInfo(cmd.Value.File, cmd.Value.Args)
                {
                    UseShellExecute = false,
                    CreateNoWindow = true,
                };
                Process.Start(psi);
                await WriteJson(ctx, "{\"ok\":true,\"msg\":\"" + cmd.Value.Msg + "\"}");
            }
            catch (Exception e)
            {
                ctx.Response.StatusCode = 500;
                await WriteJson(ctx, "{\"ok\":false,\"err\":" +
                    System.Text.Json.JsonSerializer.Serialize(e.Message[..Math.Min(120, e.Message.Length)]) + "}");
            }
        });

        // ── WebSocket 在中间件里统一处理（见上方 app.Use），这里不再单独注册路由 ──
    }


    /// <summary>
    /// GET + HEAD 同源注册。旧版 do_HEAD 对任意路径都回 200，探测类请求拿到的结果全是假的；
    /// 这里让 HEAD 走同一个处理函数，状态码与 GET 完全一致（规格 §3.3）。
    /// </summary>
    static void Get(WebApplication app, string pattern, RequestDelegate handler)
        => app.MapMethods(pattern, new[] { "GET", "HEAD" }, handler);

    // ── 入口页：未配对且不是本机 → 配对页 ──
    static async Task ServeEntry(HttpContext ctx)
    {
        if (!IsLoopback(ctx) && !IsAuthed(ctx))
        {
            ctx.Response.ContentType = "text/html; charset=utf-8";
            ctx.Response.Headers.CacheControl = "no-cache";
            await ctx.Response.WriteAsync(PairPage);
            return;
        }
        await ServeFile(ctx, Paths.DashboardFile, "text/html; charset=utf-8", "no-cache");
    }

    static async Task ServeFile(HttpContext ctx, string path, string ctype, string cache)
    {
        FileInfo fi;
        try { fi = new FileInfo(path); }
        catch { fi = null!; }
        if (fi is null || !fi.Exists)
        {
            ctx.Response.StatusCode = 404;
            await ctx.Response.WriteAsync("not found");
            return;
        }

        var etag = $"W/\"{fi.LastWriteTimeUtc.Ticks:x}-{fi.Length:x}\"";
        ctx.Response.Headers.ETag = etag;
        ctx.Response.Headers.CacheControl = cache;
        if (ctx.Request.Headers.IfNoneMatch.ToString() == etag)
        {
            ctx.Response.StatusCode = 304;
            return;
        }
        ctx.Response.ContentType = ctype;
        ctx.Response.ContentLength = fi.Length;
        await ctx.Response.SendFileAsync(path);
    }

    static async Task WriteJson(HttpContext ctx, string json)
    {
        ctx.Response.ContentType = "application/json; charset=utf-8";
        ctx.Response.Headers.CacheControl = "no-store";
        await ctx.Response.WriteAsync(json);
    }

    static async Task<JsonObject?> ReadJson(HttpContext ctx)
    {
        try
        {
            using var sr = new StreamReader(ctx.Request.Body, Encoding.UTF8);
            var txt = await sr.ReadToEndAsync();
            if (string.IsNullOrWhiteSpace(txt)) return null;
            return JsonNode.Parse(txt) as JsonObject;
        }
        catch { return null; }
    }

    public static bool IsLoopback(HttpContext ctx)
    {
        var ip = ctx.Connection.RemoteIpAddress;
        return ip is not null && IPAddress.IsLoopback(ip);
    }

    public static string? TokenOf(HttpContext ctx)
    {
        var h = ctx.Request.Headers["X-Pair-Token"].ToString();
        if (!string.IsNullOrEmpty(h)) return h;
        var q = ctx.Request.Query["tok"].ToString();
        if (!string.IsNullOrEmpty(q)) return q;
        if (ctx.Request.Cookies.TryGetValue("mx_tok", out var c) && !string.IsNullOrEmpty(c)) return c;
        var auth = ctx.Request.Headers.Authorization.ToString();
        if (auth.StartsWith("Bearer ", StringComparison.OrdinalIgnoreCase)) return auth[7..];
        return null;
    }

    public static bool IsAuthed(HttpContext ctx) => Pairing.IsValid(TokenOf(ctx));

    static bool OriginOk(HttpContext ctx, string lanIp)
    {
        var o = ctx.Request.Headers.Origin.ToString();
        if (string.IsNullOrEmpty(o)) return true;   // 原生客户端不带 Origin
        try
        {
            var u = new Uri(o);
            return u.Host is "localhost" or "127.0.0.1" or "::1"
                   || (!string.IsNullOrEmpty(lanIp) && u.Host == lanIp);
        }
        catch { return false; }
    }

    const string PairPage = """
<!doctype html><html lang="zh-CN"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>配对 · MonitorX</title>
<style>
:root{color-scheme:dark}
body{margin:0;height:100vh;display:flex;align-items:center;justify-content:center;
     background:#101214;color:#e8eaed;font:16px/1.6 "Segoe UI",Roboto,sans-serif}
.card{width:min(92vw,380px);padding:28px 24px;border-radius:18px;background:#171a1d;
      border:1px solid #262b30;box-shadow:0 18px 50px rgba(0,0,0,.5);text-align:center}
h1{margin:0 0 6px;font-size:19px;letter-spacing:.04em;color:#ffd166}
p{margin:0 0 20px;font-size:13px;color:#9aa0a6}
input{width:100%;box-sizing:border-box;padding:14px;border-radius:12px;border:1px solid #2f353b;
      background:#0e1113;color:#fff;font-size:26px;letter-spacing:.34em;text-align:center;
      font-variant-numeric:tabular-nums;outline:none}
input:focus{border-color:#ffd166}
button{margin-top:14px;width:100%;padding:13px;border:0;border-radius:12px;cursor:pointer;
       background:#ffd166;color:#15181a;font-size:15px;font-weight:600}
button:active{transform:scale(.98)}
.err{margin-top:12px;min-height:18px;font-size:12px;color:#ec4141}
</style>
<div class="card">
  <h1>配对新设备</h1>
  <p>配对码显示在 PC 托盘菜单里（6 位数字）</p>
  <form id="f">
    <input id="c" inputmode="numeric" maxlength="6" autocomplete="one-time-code" placeholder="······">
    <button type="submit">配对</button>
  </form>
  <div class="err" id="e"></div>
</div>
<script>
var f=document.getElementById('f'),c=document.getElementById('c'),e=document.getElementById('e');
f.onsubmit=function(ev){
  ev.preventDefault();
  e.textContent='';
  fetch('/api/pair',{method:'POST',headers:{'Content-Type':'application/json'},
    body:JSON.stringify({code:c.value.trim(),name:navigator.userAgent.slice(0,40)})})
   .then(function(r){ if(r.ok){location.replace('/');} else {e.textContent='配对码不对，再看看托盘菜单';} })
   .catch(function(){e.textContent='连不上服务';});
};
c.focus();
</script>
</html>
""";
}
