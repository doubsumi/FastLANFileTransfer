namespace Qingzhou.Windows.Infrastructure.Networking;

/// <summary>
/// Per-source-IP token bucket mirroring the Android limiter: a generous burst for page loads and
/// quick reconnects, plus a sustained rate far above normal 2.5–3 second polling but far below a
/// scripted request loop. Keyed by address, so reconnecting never resets the quota.
/// </summary>
internal sealed class PeerRateLimiter
{
    private sealed class Bucket
    {
        public double Tokens;
        public long LastRefillMillis;
    }

    private readonly double capacity;
    private readonly double refillPerMillisecond;
    private readonly object gate = new();
    private readonly Dictionary<string, Bucket> buckets = new(StringComparer.Ordinal);
    private readonly Func<long> clockMillis;

    public PeerRateLimiter(double capacity = 120.0, double refillPerMinute = 60.0, Func<long>? clockMillis = null)
    {
        if (capacity < 1.0) throw new ArgumentOutOfRangeException(nameof(capacity));
        if (refillPerMinute <= 0) throw new ArgumentOutOfRangeException(nameof(refillPerMinute));
        this.capacity = capacity;
        refillPerMillisecond = refillPerMinute / 60_000.0;
        this.clockMillis = clockMillis ?? (() => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
    }

    public bool Allow(string key)
    {
        lock (gate)
        {
            var now = clockMillis();
            if (buckets.Count > 512) PruneLocked(now);
            if (!buckets.TryGetValue(key, out var bucket))
            {
                bucket = new Bucket { Tokens = capacity, LastRefillMillis = now };
                buckets[key] = bucket;
            }
            var elapsed = Math.Max(0, now - bucket.LastRefillMillis);
            if (elapsed > 0)
            {
                bucket.Tokens = Math.Min(capacity, bucket.Tokens + elapsed * refillPerMillisecond);
                bucket.LastRefillMillis = now;
            }
            if (bucket.Tokens < 1.0) return false;
            bucket.Tokens -= 1.0;
            return true;
        }
    }

    private void PruneLocked(long now)
    {
        List<string>? expired = null;
        foreach (var pair in buckets)
        {
            if (now - pair.Value.LastRefillMillis > 10 * 60_000L)
            {
                (expired ??= []).Add(pair.Key);
            }
        }
        if (expired is not null)
        {
            foreach (var key in expired) buckets.Remove(key);
        }
        if (buckets.Count <= 512) return;
        List<string>? full = null;
        foreach (var pair in buckets)
        {
            if (pair.Value.Tokens >= capacity - 0.001)
            {
                (full ??= []).Add(pair.Key);
            }
        }
        if (full is null) return;
        foreach (var key in full)
        {
            if (buckets.Count <= 256) break;
            buckets.Remove(key);
        }
    }
}
