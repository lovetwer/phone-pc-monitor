using System;
using System.Threading;
using MonitorX.Core;

namespace MonitorX.Stream;

/// <summary>
/// 串流管线：采集 → NV12 转换 → H.264 编码 → 组 18 字节帧头 → 回调广播。
/// 由 StreamHub 在首个/末个客户端时 Start/Stop。
///
/// 档位（协议冻结）：0=854x480@700k，1=960x540@1200k，2=1280x720@2500k，3=1920x1080@4500k，
/// 目标 30fps。引擎在 ≤ min(所有客户端 cap) 内自适应：Hub 每 2 秒回报丢帧数，
/// 有丢帧降一档；连续 5 个窗口无丢帧且档位 &lt; cap 升一档。
/// </summary>
public sealed class StreamEngine
{
    public static readonly (int W, int H, int Bitrate)[] Tiers =
    {
        (854, 480, 700_000),
        (960, 540, 1_200_000),
        (1280, 720, 2_500_000),
        (1920, 1080, 4_500_000),
    };

    const int HeaderSize = 18;
    const int PollMs = 33;

    /// <summary>完整 WS 消息字节（含帧头）+ 是否关键帧。由 Hub 赋值。</summary>
    public Action<byte[], bool>? FrameCallback;

    readonly object _gate = new();
    Thread? _thread;
    volatile bool _running;
    volatile bool _keyFrameRequested;
    volatile int _cap = 2;
    int _tier = 2;
    int _cleanWindows;
    long _seq;                 // 会话内单调递增，编码器重建也不重置
    bool _usingDxgi;

    public bool Running => _running;
    public int Tier { get { lock (_gate) return _tier; } }

    public void Start()
    {
        lock (_gate)
        {
            if (_running) return;
            _running = true;
            _seq = 0;
            _tier = Math.Min(2, _cap);
            _cleanWindows = 0;
            _keyFrameRequested = false;
            _thread = new Thread(Loop) { IsBackground = true, Name = "stream-engine" };
            _thread.Start();
        }
        Log.Info("串流引擎启动");
    }

    public void Stop()
    {
        Thread? t;
        lock (_gate)
        {
            _running = false;
            t = _thread;
            _thread = null;
        }
        try { t?.Join(2000); } catch { }
        Log.Info("串流引擎停止");
    }

    /// <summary>下一帧前重建编码器（重建后首帧必为 SPS/PPS+IDR）。</summary>
    public void RequestKeyFrame() => _keyFrameRequested = true;

    /// <summary>所有客户端 cap 的最小值（Hub 聚合后调用）。</summary>
    public void SetCap(int tier)
    {
        _cap = Math.Clamp(tier, 0, Tiers.Length - 1);
    }

    /// <summary>Hub 每 2 秒回报：该窗口内的聚合丢帧数。</summary>
    public void Evaluate(int droppedRecently)
    {
        lock (_gate)
        {
            if (droppedRecently > 0)
            {
                _cleanWindows = 0;
                if (_tier > 0)
                {
                    _tier--;
                    Log.Info($"串流降档 → {_tier}（窗口丢帧 {droppedRecently}）");
                }
            }
            else
            {
                _cleanWindows++;
                if (_cleanWindows >= 5 && _tier < _cap)
                {
                    _tier++;
                    _cleanWindows = 0;
                    Log.Info($"串流升档 → {_tier}");
                }
            }
            if (_tier > _cap) _tier = _cap;
        }
    }

    void Loop()
    {
        IScreenCapture? capture = null;
        H264Encoder? encoder = null;
        int activeTier = -1;
        var startedAt = DateTimeOffset.UtcNow;
        try
        {
            // 采集：先 DXGI，初始化失败永久降级 GDI（本会话）
            try
            {
                capture = new DxgiCapture();
                _usingDxgi = true;
                Log.Info($"串流采集: DXGI {capture.Width}x{capture.Height}");
            }
            catch (Exception e)
            {
                Log.Warn("DXGI 采集初始化失败，降级 GDI: " + e.Message);
                capture = new GdiCapture();
                _usingDxgi = false;
                Log.Info($"串流采集: GDI {capture.Width}x{capture.Height}");
            }

            while (_running)
            {
                // 档位变化 / 强制关键帧 → 重建编码器
                int wantTier;
                bool wantKf;
                lock (_gate) { wantTier = _tier; wantKf = _keyFrameRequested; _keyFrameRequested = false; }
                if (encoder is null || wantTier != activeTier || wantKf)
                {
                    var (w, h, br) = Tiers[wantTier];
                    try
                    {
                        if (encoder is null) encoder = new H264Encoder(w, h, br);
                        else encoder.Recreate(w, h, br);
                        activeTier = wantTier;
                    }
                    catch (Exception e)
                    {
                        Log.Error("H.264 编码器（重）建失败", e);
                        Thread.Sleep(500);
                        continue;
                    }
                }

                BgraFrame frame;
                bool got;
                try
                {
                    got = capture.TryGrab(PollMs, out frame);
                }
                catch (Exception e)
                {
                    if (_usingDxgi)
                    {
                        // DXGI 运行期失败（ACCESS_LOST 等）：永久切 GDI，只切一次
                        Log.Warn("DXGI 采集运行失败，永久降级 GDI: " + e.Message);
                        try { capture.Dispose(); } catch { }
                        capture = new GdiCapture();
                        _usingDxgi = false;
                        continue;
                    }
                    Log.Error("GDI 采集失败", e);
                    Thread.Sleep(200);
                    continue;
                }
                if (!got) continue;

                long capturedMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
                var (tw, th, _) = Tiers[activeTier];
                byte[] nv12 = Nv12Convert.Convert(frame.Data, frame.Width, frame.Height, tw, th);
                long ptsHns = (long)((DateTimeOffset.UtcNow - startedAt).TotalMilliseconds * 10000.0);

                var aus = encoder.Encode(nv12, ptsHns);
                foreach (var au in aus)
                {
                    if (!_running) break;
                    var msg = BuildMessage(au, tw, th, capturedMs);
                    FrameCallback?.Invoke(msg, au.KeyFrame);
                }
            }
        }
        catch (Exception e)
        {
            Log.Error("串流引擎异常退出", e);
        }
        finally
        {
            try { encoder?.Dispose(); } catch { }
            try { capture?.Dispose(); } catch { }
        }
    }

    byte[] BuildMessage(EncodedAu au, int w, int h, long capturedMs)
    {
        var msg = new byte[HeaderSize + au.Payload.Length];
        msg[0] = 0x01;
        byte flags = 0;
        if (au.KeyFrame) flags |= 0x01;
        if (au.HasConfig) flags |= 0x02;
        msg[1] = flags;
        msg[2] = (byte)(w & 0xFF);
        msg[3] = (byte)((w >> 8) & 0xFF);
        msg[4] = (byte)(h & 0xFF);
        msg[5] = (byte)((h >> 8) & 0xFF);
        uint seq = (uint)Interlocked.Increment(ref _seq) - 1;
        msg[6] = (byte)(seq & 0xFF);
        msg[7] = (byte)((seq >> 8) & 0xFF);
        msg[8] = (byte)((seq >> 16) & 0xFF);
        msg[9] = (byte)((seq >> 24) & 0xFF);
        for (int i = 0; i < 8; i++)
            msg[10 + i] = (byte)((capturedMs >> (8 * i)) & 0xFF);
        Buffer.BlockCopy(au.Payload, 0, msg, HeaderSize, au.Payload.Length);
        return msg;
    }
}
