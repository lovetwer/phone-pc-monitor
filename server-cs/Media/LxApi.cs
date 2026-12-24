using System;
using System.Collections.Generic;
using System.Linq;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Threading;
using System.Threading.Tasks;
using MonitorX.Core;

namespace MonitorX.Media;

/// <summary>
/// 洛雪音乐「开放 API」（规格 §4.2 Media.LxApi）。
/// SMTC 里洛雪上报的 position 恒为 0.04，进度只能靠服务端累加推算，会跑偏；
/// 洛雪自己能给精确进度（秒，浮点），能开就优先用它。
/// </summary>
public static class LxApi
{
    static readonly HttpClient Http = new() { Timeout = TimeSpan.FromSeconds(4) };
    static readonly object Gate = new();

    static int _port = 23330;
    static double _portReadAt;
    static int _fails;
    static double _offUntil;
    public static bool Ok { get; private set; }
    public static double LastOkAt { get; private set; }

    public static int Port
    {
        get
        {
            var now = State.Now();
            if (now - _portReadAt > 60)
            {
                _portReadAt = now;
                try
                {
                    if (System.IO.File.Exists(Paths.LxConfigFile))
                    {
                        var node = JsonNode.Parse(System.IO.File.ReadAllText(Paths.LxConfigFile)) as JsonObject;
                        if (node?["setting"] is JsonObject st &&
                            st.TryGetPropertyValue("openAPI.port", out var p) && p is JsonValue pv)
                        {
                            int port = 0;
                            if (!pv.TryGetValue<int>(out port) && pv.TryGetValue<string>(out var ps))
                                int.TryParse(ps, out port);
                            if (port > 0 && port < 65536) _port = port;
                        }
                    }
                }
                catch { }
            }
            return _port;
        }
    }

    public sealed class StatusDto
    {
        public string? status { get; set; }
        public string? name { get; set; }
        public string? singer { get; set; }
        public double? duration { get; set; }
        public double? progress { get; set; }
    }

    /// <summary>清掉「连续失败静默 60s」退避：主动唤醒/拉起洛雪后立即可重试状态与播放。</summary>
    public static void ResetBackoff()
    {
        lock (Gate) { _offUntil = 0; _fails = 0; }
    }

    /// <summary>不可用时返回 null；连续失败 3 次后静默 60s，偶发一次（切歌瞬间）不退避。</summary>
    public static StatusDto? Status()
    {
        lock (Gate)
        {
            if (State.Now() < _offUntil) return null;
        }
        try
        {
            using var cts = new CancellationTokenSource(500);
            var txt = Http.GetStringAsync($"http://127.0.0.1:{Port}/status", cts.Token)
                          .GetAwaiter().GetResult();
            var dto = JsonSerializer.Deserialize<StatusDto>(txt);
            if (dto is null) return null;
            lock (Gate)
            {
                if (!Ok) Log.Info($"洛雪开放 API 已接管进度（端口 {Port}）");
                Ok = true;
                _fails = 0;
            }
            LastOkAt = State.Now();
            return dto;
        }
        catch
        {
            lock (Gate)
            {
                _fails++;
                if (_fails >= 3)
                {
                    if (Ok) Log.Warn("洛雪开放 API 断开，退回 SMTC 推算");
                    Ok = false;
                    _offUntil = State.Now() + 60.0;
                    _fails = 0;
                }
            }
            return null;
        }
    }

    static string GetText(string url)
    {
        using var cts = new CancellationTokenSource(700);
        return Http.GetStringAsync(url, cts.Token).GetAwaiter().GetResult();
    }

    /// <summary>
    /// 控制播放器。true = 已处理；false = API 不在线，交给 SMTC 兜底。
    /// 路由来自洛雪 src/main/modules/openApi。
    /// </summary>
    public static bool Control(string action)
    {
        var b = $"http://127.0.0.1:{Port}/";
        try
        {
            if (action == "toggle")
            {
                using var cts = new CancellationTokenSource(700);
                var s = Http.GetStringAsync(b + "status?filter=status", cts.Token).GetAwaiter().GetResult();
                var node = JsonNode.Parse(s) as JsonObject;
                action = node?["status"]?.GetValue<string>() == "playing" ? "pause" : "play";
            }

            if (action == "mute")
            {
                using var cts = new CancellationTokenSource(700);
                var s = Http.GetStringAsync(b + "status?filter=mute", cts.Token).GetAwaiter().GetResult();
                var node = JsonNode.Parse(s) as JsonObject;
                bool muted = node?["mute"]?.GetValue<bool>() ?? false;
                return (GetText(b + "mute?mute=" + (muted ? "false" : "true")) ?? "").Trim() == "OK";
            }

            var path = action switch
            {
                "play" => "play",
                "pause" => "pause",
                "next" => "skip-next",
                "prev" => "skip-prev",
                _ => null,
            };
            if (path is null) return false;
            bool ok = (GetText(b + path) ?? "").Trim() == "OK";
            if (ok)
            {
                lock (Gate) { Ok = true; _fails = 0; _offUntil = 0; }
                LastOkAt = State.Now();
            }
            return ok;
        }
        catch (Exception e)
        {
            Log.Warn("洛雪控制失败: " + e.Message);
            return false;
        }
    }
}
