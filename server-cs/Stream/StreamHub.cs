using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json.Nodes;
using System.Threading;
using System.Threading.Tasks;
using MonitorX.Core;

namespace MonitorX.Stream;

/// <summary>
/// /stream 会话管理（与 WsHub 同风格）。鉴权在 HttpRouter 的 WS 中间件统一做，
/// 这里只处理已通过鉴权的连接。
///
/// 发送侧：每客户端一条队列（上限 20 帧且总字节 ≤1.2MB）。弱机/弱网跟不上时
/// 宁可丢帧也不能积压延迟：非关键帧遇满直接丢并把该客户端标记 desync，
/// desync 期间非关键帧全丢，直到关键帧到达时清队列重新同步；
/// 全部客户端都 desync 时向引擎请求关键帧。
/// 接收侧：文本 JSON 控制帧（触摸/按键/文本/画质/关键帧请求），每客户端限速。
/// </summary>
public sealed class StreamHub
{
    const int MaxQueuedFrames = 20;
    const long MaxQueuedBytes = 1_200_000;

    sealed class StreamClient
    {
        public long Id;
        public WebSocket Socket = null!;
        public string Ua = "";
        public int Cap = 2;                       // 协议默认 cap=2
        public readonly Queue<byte[]> Queue = new();
        public readonly SemaphoreSlim Signal = new(0);
        public long QueuedBytes;
        public bool Desync;
        public long Dropped;                      // 累计丢帧（Hub 聚合上报引擎）
        public readonly RateLimiter InputLimit = new(240, 240);
        public volatile bool Gone;
    }

    readonly ConcurrentDictionary<long, StreamClient> _clients = new();
    readonly StreamEngine _engine = new();
    long _seq;
    long _lastDroppedTotal;

    public int Count => _clients.Count;
    public StreamEngine Engine => _engine;

    public StreamHub()
    {
        _engine.FrameCallback = BroadcastFrame;
        // 每 2 秒把聚合丢帧回报引擎做自适应档位
        _ = Task.Run(async () =>
        {
            while (true)
            {
                await Task.Delay(2000);
                try
                {
                    long total = 0;
                    foreach (var kv in _clients) total += Interlocked.Read(ref kv.Value.Dropped);
                    long delta = total - _lastDroppedTotal;
                    _lastDroppedTotal = total;
                    if (_engine.Running) _engine.Evaluate((int)Math.Min(delta, int.MaxValue));
                }
                catch (Exception e) { Log.Warn("串流档位评估失败: " + e.Message); }
            }
        });
    }

    // ── 引擎 → 客户端 ──

    void BroadcastFrame(byte[] msg, bool keyFrame)
    {
        foreach (var kv in _clients)
        {
            var c = kv.Value;
            if (c.Gone) continue;
            bool needKey = false;
            lock (c.Queue)
            {
                if (keyFrame)
                {
                    if (c.Queue.Count >= MaxQueuedFrames || c.QueuedBytes + msg.Length > MaxQueuedBytes)
                    {
                        // 关键帧挤不进去就清队列：旧帧对解码器已无意义
                        c.Queue.Clear();
                        c.QueuedBytes = 0;
                    }
                    c.Desync = false;
                    c.Queue.Enqueue(msg);
                    c.QueuedBytes += msg.Length;
                    c.Signal.Release();
                }
                else if (c.Desync)
                {
                    Interlocked.Increment(ref c.Dropped);
                }
                else if (c.Queue.Count >= MaxQueuedFrames || c.QueuedBytes + msg.Length > MaxQueuedBytes)
                {
                    Interlocked.Increment(ref c.Dropped);
                    c.Desync = true;
                    needKey = AllDesync();
                }
                else
                {
                    c.Queue.Enqueue(msg);
                    c.QueuedBytes += msg.Length;
                    c.Signal.Release();
                }
            }
            if (needKey) _engine.RequestKeyFrame();
        }
    }

    bool AllDesync()
    {
        if (_clients.IsEmpty) return false;
        foreach (var kv in _clients)
        {
            var c = kv.Value;
            if (c.Gone) continue;
            lock (c.Queue) { if (!c.Desync) return false; }
        }
        return true;
    }

    // ── 会话 ──

    public async Task HandleAsync(WebSocket socket, string ua)
    {
        var id = Interlocked.Increment(ref _seq);
        var c = new StreamClient { Id = id, Socket = socket, Ua = ua };
        _clients[id] = c;
        Log.Info($"串流客户端接入 #{id} (共 {_clients.Count}) UA={Trim(ua)}");
        if (_clients.Count == 1) _engine.Start();
        UpdateCaps();

        var sendTask = Task.Run(() => SendLoop(c));
        try
        {
            await ReceiveLoop(c);
        }
        catch { }
        finally
        {
            c.Gone = true;
            try { c.Signal.Release(); } catch { }
            try { await sendTask; } catch { }
            _clients.TryRemove(id, out _);
            try { socket.Dispose(); } catch { }
            if (_clients.IsEmpty) _engine.Stop();
            else UpdateCaps();
            Log.Info($"串流客户端断开 #{id} (剩 {_clients.Count})");
        }
    }

    async Task SendLoop(StreamClient c)
    {
        try
        {
            while (!c.Gone)
            {
                await c.Signal.WaitAsync();
                byte[]? msg = null;
                lock (c.Queue)
                {
                    if (c.Queue.Count > 0)
                    {
                        msg = c.Queue.Dequeue();
                        c.QueuedBytes -= msg.Length;
                    }
                }
                if (msg is null) continue;
                if (c.Socket.State != WebSocketState.Open) break;
                await c.Socket.SendAsync(new ArraySegment<byte>(msg), WebSocketMessageType.Binary, true, CancellationToken.None);
            }
        }
        catch { /* 断开由接收循环统一收尾 */ }
    }

    async Task ReceiveLoop(StreamClient c)
    {
        var buf = new byte[4096];
        var sb = new StringBuilder();
        while (c.Socket.State == WebSocketState.Open)
        {
            var r = await c.Socket.ReceiveAsync(new ArraySegment<byte>(buf), CancellationToken.None);
            if (r.MessageType == WebSocketMessageType.Close)
            {
                try { await c.Socket.CloseAsync(WebSocketCloseStatus.NormalClosure, "", CancellationToken.None); }
                catch { }
                break;
            }
            if (r.MessageType != WebSocketMessageType.Text) continue;
            sb.Append(Encoding.UTF8.GetString(buf, 0, r.Count));
            if (!r.EndOfMessage) continue;
            var text = sb.ToString();
            sb.Clear();
            // 输入限速：每客户端 240 条/秒，超了直接丢弃多余的
            if (!c.InputLimit.TryTake("in")) continue;
            HandleMessage(c, text);
        }
    }

    void HandleMessage(StreamClient c, string text)
    {
        JsonObject? msg;
        try { msg = JsonNode.Parse(text) as JsonObject; }
        catch { return; }
        if (msg is null) return;

        var t = msg["t"]?.GetValue<string>();
        switch (t)
        {
            case "kf":
                _engine.RequestKeyFrame();
                break;
            case "down":
                if (TryXY(msg, out var dx, out var dy)) InputInjector.Down(dx, dy);
                break;
            case "move":
                if (TryXY(msg, out var mx, out var my)) InputInjector.Move(mx, my);
                break;
            case "up":
                if (TryXY(msg, out var ux, out var uy)) InputInjector.Up(ux, uy);
                break;
            case "rclick":
                if (TryXY(msg, out var rx, out var ry)) InputInjector.RightClick(rx, ry);
                break;
            case "text":
                var s = msg["s"]?.GetValue<string>();
                if (!string.IsNullOrEmpty(s)) InputInjector.Text(s);
                break;
            case "key":
                var k = msg["k"]?.GetValue<string>();
                if (!string.IsNullOrEmpty(k)) InputInjector.KeyPress(k);
                break;
            case "q":
                try
                {
                    if (msg["tier"] is JsonValue tv && tv.TryGetValue<int>(out var tier))
                    {
                        c.Cap = Math.Clamp(tier, 0, StreamEngine.Tiers.Length - 1);
                        UpdateCaps();
                    }
                }
                catch { }
                break;
        }
    }

    static bool TryXY(JsonObject msg, out double x, out double y)
    {
        x = 0; y = 0;
        try
        {
            if (msg["x"] is not JsonValue xv || !xv.TryGetValue<double>(out x)) return false;
            if (msg["y"] is not JsonValue yv || !yv.TryGetValue<double>(out y)) return false;
        }
        catch { return false; }
        x = Math.Clamp(x, 0, 1);
        y = Math.Clamp(y, 0, 1);
        return true;
    }

    void UpdateCaps()
    {
        int min = StreamEngine.Tiers.Length - 1;
        bool any = false;
        foreach (var kv in _clients)
        {
            if (kv.Value.Gone) continue;
            any = true;
            if (kv.Value.Cap < min) min = kv.Value.Cap;
        }
        if (any) _engine.SetCap(min);
    }

    static string Trim(string s) => string.IsNullOrEmpty(s) ? "-" : (s.Length > 120 ? s[..120] : s);
}
