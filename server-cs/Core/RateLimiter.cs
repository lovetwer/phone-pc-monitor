using System;
using System.Collections.Generic;

namespace MonitorX.Core;

/// <summary>
/// 基础限流（令牌桶，按 key 计量，调用方一般传来源 IP）。
/// 纯逻辑、无平台依赖，可独立单元测试（tests/MonitorX.UnitTests）。
/// </summary>
public sealed class RateLimiter
{
    sealed class Bucket
    {
        public double Tokens;
        public long LastMs;
    }

    readonly int _capacity;
    readonly double _refillPerSecond;
    readonly Dictionary<string, Bucket> _map = new();
    readonly object _gate = new();

    public RateLimiter(int capacity, double refillPerSecond)
    {
        if (capacity <= 0) throw new ArgumentOutOfRangeException(nameof(capacity));
        if (refillPerSecond < 0) throw new ArgumentOutOfRangeException(nameof(refillPerSecond));
        _capacity = capacity;
        _refillPerSecond = refillPerSecond;
    }

    /// <summary>尝试取 1 个令牌；桶空返回 false（应拒绝）。nowMs 可注入便于测试。</summary>
    public bool TryTake(string key, long? nowMs = null)
    {
        if (string.IsNullOrEmpty(key)) key = "-";
        var now = nowMs ?? Environment.TickCount64;
        lock (_gate)
        {
            if (!_map.TryGetValue(key, out var b))
            {
                b = new Bucket { Tokens = _capacity, LastMs = now };
                _map[key] = b;
            }
            var elapsed = Math.Max(0, now - b.LastMs) / 1000.0;
            b.Tokens = Math.Min(_capacity, b.Tokens + elapsed * _refillPerSecond);
            b.LastMs = now;
            if (b.Tokens < 1.0) return false;
            b.Tokens -= 1.0;
            return true;
        }
    }

    /// <summary>桶太多时清掉已回满的（满桶与不存在等价），防内存被 IP 撑爆。</summary>
    public void Prune(long? nowMs = null)
    {
        var now = nowMs ?? Environment.TickCount64;
        lock (_gate)
        {
            var dead = new List<string>();
            foreach (var kv in _map)
            {
                var elapsed = Math.Max(0, now - kv.Value.LastMs) / 1000.0;
                if (kv.Value.Tokens + elapsed * _refillPerSecond >= _capacity) dead.Add(kv.Key);
            }
            foreach (var k in dead) _map.Remove(k);
        }
    }
}

/// <summary>
/// 失败次数锁定（配对码/电源口令这类可猜凭据专用）：
/// window 内失败达到 maxFailures 次，锁定 lockSeconds 秒；成功即清零。
/// 纯逻辑，时间以 Unix 秒传入，可独立单元测试。
/// </summary>
public sealed class FailedAttemptGuard
{
    sealed class Rec
    {
        public int Failures;
        public long WindowStart;
        public long LockedUntil;
    }

    readonly int _maxFailures;
    readonly long _windowSeconds;
    readonly long _lockSeconds;
    readonly Dictionary<string, Rec> _map = new();
    readonly object _gate = new();

    public FailedAttemptGuard(int maxFailures = 5, long windowSeconds = 600, long lockSeconds = 300)
    {
        _maxFailures = maxFailures;
        _windowSeconds = windowSeconds;
        _lockSeconds = lockSeconds;
    }

    public bool IsLocked(string key, long nowSec)
    {
        if (string.IsNullOrEmpty(key)) return false;
        lock (_gate)
            return _map.TryGetValue(key, out var r) && nowSec < r.LockedUntil;
    }

    public void RecordFailure(string key, long nowSec)
    {
        if (string.IsNullOrEmpty(key)) return;
        lock (_gate)
        {
            if (!_map.TryGetValue(key, out var r) || nowSec - r.WindowStart > _windowSeconds)
            {
                r = new Rec { Failures = 0, WindowStart = nowSec, LockedUntil = 0 };
                _map[key] = r;
            }
            r.Failures++;
            if (r.Failures >= _maxFailures) r.LockedUntil = nowSec + _lockSeconds;
        }
    }

    public void RecordSuccess(string key)
    {
        if (string.IsNullOrEmpty(key)) return;
        lock (_gate) _map.Remove(key);
    }
}

/// <summary>全局限流器实例（参数即默认值，写死在代码里而不是设置文件，避免被远程改掉）。</summary>
public static class RateLimits
{
    /// <summary>一般 /api/* ：突发 300，稳态 300/分钟/IP。</summary>
    public static readonly RateLimiter ApiPerIp = new(300, 300.0 / 60);

    /// <summary>/api/pair：突发 10，稳态 10/分钟/IP（配对码只有 6 位，必须慢）。</summary>
    public static readonly RateLimiter PairPerIp = new(10, 10.0 / 60);

    /// <summary>高危写操作（/api/power、/api/proc/kill）：突发 10，稳态 10/分钟/IP。</summary>
    public static readonly RateLimiter SensitivePerIp = new(10, 10.0 / 60);

    /// <summary>WS 握手：突发 20，稳态 20/分钟/IP，挡连接洪泛。</summary>
    public static readonly RateLimiter WsPerIp = new(20, 20.0 / 60);

    /// <summary>配对码猜测：同 IP 10 分钟内错 5 次锁 5 分钟。</summary>
    public static readonly FailedAttemptGuard PairGuard = new(5, 600, 300);

    /// <summary>电源口令猜测：同 IP 10 分钟内错 5 次锁 5 分钟。</summary>
    public static readonly FailedAttemptGuard PowerGuard = new(5, 600, 300);
}
