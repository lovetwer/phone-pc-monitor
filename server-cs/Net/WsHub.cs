using System;
using System.Collections.Concurrent;
using System.Net.WebSockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using MonitorX.Core;

namespace MonitorX.Net;

/// <summary>
/// WS 推送（规格 §4.2 Net.Ws）：1 Hz 整包 + 12 fps 轻帧，keepalive 20s 且必须处理 pong。
/// 唯一出口，采样线程只写 state。
/// </summary>
public sealed class WsHub
{
    sealed class Client
    {
        public WebSocket Socket = null!;
        public SemaphoreSlim SendGate = new(1, 1);
        public string Ua = "";
    }

    readonly ConcurrentDictionary<long, Client> _clients = new();
    long _seq;

    public int Count => _clients.Count;

    public async Task HandleAsync(WebSocket socket, string ua)
    {
        var id = Interlocked.Increment(ref _seq);
        var c = new Client { Socket = socket, Ua = ua };
        _clients[id] = c;
        Log.Info($"WS 客户端接入 #{id} (共 {_clients.Count}) UA={Trim(ua)}");

        var buf = new byte[1024];
        try
        {
            // 客户端只接收不发送；读循环的唯一作用是及时感知断开
            //（ping/pong 由框架内部处理，Pong 不会从这里返回）
            while (socket.State == WebSocketState.Open)
            {
                var r = await socket.ReceiveAsync(new ArraySegment<byte>(buf), CancellationToken.None);
                if (r.MessageType == WebSocketMessageType.Close)
                {
                    try { await socket.CloseAsync(WebSocketCloseStatus.NormalClosure, "", CancellationToken.None); }
                    catch { }
                    break;
                }
            }
        }
        catch { }
        finally
        {
            _clients.TryRemove(id, out _);
            try { socket.Dispose(); } catch { }
            Log.Info($"WS 客户端断开 #{id} (剩 {_clients.Count})");
        }
    }

    static string Trim(string s) => string.IsNullOrEmpty(s) ? "-" : (s.Length > 120 ? s[..120] : s);

    async Task BroadcastAsync(string payload, CancellationToken ct)
    {
        if (_clients.IsEmpty) return;
        var bytes = Encoding.UTF8.GetBytes(payload);
        var seg = new ArraySegment<byte>(bytes);

        foreach (var kv in _clients)
        {
            var c = kv.Value;
            if (c.Socket.State != WebSocketState.Open)
            {
                Drop(kv.Key, c, "推送前状态非 Open: " + c.Socket.State);
                continue;
            }
            // 单次发送最多 5s：慢客户端/半开连接不能永久占住 SendGate 把两条推送循环都拖死。
            // 失败必须 Abort 底层连接：否则只从 _clients 移除会让 HandleAsync 一直挂在 ReceiveAsync 上
            // （Pong 不会唤醒它），而 Kestrel 20s keepalive 又会让手机 SoTimeout 永不触发，形成僵尸连接。
            using var timeoutCts = CancellationTokenSource.CreateLinkedTokenSource(ct);
            timeoutCts.CancelAfter(TimeSpan.FromSeconds(5));
            try
            {
                await c.SendGate.WaitAsync(timeoutCts.Token);
                try
                {
                    if (c.Socket.State == WebSocketState.Open)
                        await c.Socket.SendAsync(seg, WebSocketMessageType.Text, true, timeoutCts.Token);
                }
                finally { c.SendGate.Release(); }
            }
            catch (Exception e)
            {
                Drop(kv.Key, c, e.GetType().Name + ": " + e.Message);
            }
        }
    }

    void Drop(long id, Client c, string reason)
    {
        bool removed = _clients.TryRemove(id, out _);
        try { c.Socket.Abort(); } catch { }
        try { c.Socket.Dispose(); } catch { }
        if (removed)
            Log.Warn($"WS 客户端 #{id} 推送通道关闭并断开连接（{reason}），共剩 {_clients.Count}");
    }

    public void StartPush(int wsPort)
    {
        // 1 Hz 整包
        _ = Task.Run(async () =>
        {
            while (true)
            {
                try
                {
                    if (Count > 0) await BroadcastAsync(State.ToJson(wsPort), CancellationToken.None);
                }
                catch (Exception e) { Log.Warn("WS 整包推送失败: " + e.Message); }
                await Task.Delay(1000);
            }
        });

        // 12 fps 轻帧：只有 {"spec":[...]}
        _ = Task.Run(async () =>
        {
            var sb = new StringBuilder(256);
            while (true)
            {
                try
                {
                    if (Count > 0)
                    {
                        int[]? sp;
                        lock (State.SpecGate) sp = State.Spec;
                        if (sp is not null)
                        {
                            sb.Clear();
                            sb.Append("{\"spec\":[");
                            for (int i = 0; i < sp.Length; i++)
                            {
                                if (i > 0) sb.Append(',');
                                sb.Append(sp[i]);
                            }
                            sb.Append("],\"mic_lvl\":");
                            sb.Append((int)Math.Round(Audio.MicThrough.Level));
                            sb.Append('}');
                            Src.Spec = State.Now();
                            await BroadcastAsync(sb.ToString(), CancellationToken.None);
                        }
                    }
                }
                catch (Exception e) { Log.Warn("WS 轻帧推送失败: " + e.Message); }
                await Task.Delay(83);
            }
        });
    }
}
