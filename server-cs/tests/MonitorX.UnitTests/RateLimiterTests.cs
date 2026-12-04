using MonitorX.Core;
using Xunit;

namespace MonitorX.UnitTests;

public class RateLimiterTests
{
    [Fact]
    public void Bucket_AllowsBurstThenBlocks()
    {
        var rl = new RateLimiter(capacity: 3, refillPerSecond: 0);
        Assert.True(rl.TryTake("1.1.1.1", 0));
        Assert.True(rl.TryTake("1.1.1.1", 0));
        Assert.True(rl.TryTake("1.1.1.1", 0));
        Assert.False(rl.TryTake("1.1.1.1", 0));
    }

    [Fact]
    public void Bucket_RefillsOverTime()
    {
        var rl = new RateLimiter(capacity: 1, refillPerSecond: 1);
        Assert.True(rl.TryTake("k", 0));
        Assert.False(rl.TryTake("k", 500));
        Assert.True(rl.TryTake("k", 1000));
    }

    [Fact]
    public void Bucket_KeysAreIndependent()
    {
        var rl = new RateLimiter(capacity: 1, refillPerSecond: 0);
        Assert.True(rl.TryTake("a", 0));
        Assert.True(rl.TryTake("b", 0));
        Assert.False(rl.TryTake("a", 0));
    }
}

public class FailedAttemptGuardTests
{
    [Fact]
    public void LocksAfterMaxFailures_AndUnlocksAfterLockPeriod()
    {
        var g = new FailedAttemptGuard(maxFailures: 3, windowSeconds: 600, lockSeconds: 300);
        g.RecordFailure("ip", 1000);
        g.RecordFailure("ip", 1001);
        Assert.False(g.IsLocked("ip", 1002));
        g.RecordFailure("ip", 1002);
        Assert.True(g.IsLocked("ip", 1003));
        Assert.True(g.IsLocked("ip", 1301));
        Assert.False(g.IsLocked("ip", 1302));
    }

    [Fact]
    public void SuccessClearsFailures()
    {
        var g = new FailedAttemptGuard(maxFailures: 2, windowSeconds: 600, lockSeconds: 300);
        g.RecordFailure("ip", 0);
        g.RecordSuccess("ip");
        g.RecordFailure("ip", 1);
        Assert.False(g.IsLocked("ip", 2));
    }

    [Fact]
    public void FailuresOutsideWindowDoNotAccumulate()
    {
        var g = new FailedAttemptGuard(maxFailures: 2, windowSeconds: 60, lockSeconds: 300);
        g.RecordFailure("ip", 0);
        g.RecordFailure("ip", 120);
        Assert.False(g.IsLocked("ip", 121));
    }
}
