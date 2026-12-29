package com.fastlan.qingzhou.backend.http

/**
 * Per-source-device token bucket used to stop scripted abuse without getting in the way of
 * human interaction or quick reconnects. Buckets are keyed by source IPv4 address, so dropping
 * and reopening a TCP connection never resets the quota.
 *
 * Defaults: at most [capacity] requests immediately (a browser page load or a short burst of
 * clicks stays far below this), refilling [refillPerMinute] requests over a minute (faster than
 * the apps' 2.5–3 second public-channel polling, far slower than a request loop).
 */
internal class RateLimiter(
    private val capacity: Double = 120.0,
    refillPerMinute: Double = 60.0,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private class Bucket(var tokens: Double, var lastRefillMillis: Long)

    private val refillPerMilli = refillPerMinute / 60_000.0
    private val lock = Any()
    private val buckets = HashMap<String, Bucket>()

    init {
        require(capacity >= 1.0) { "capacity must be >= 1" }
        require(refillPerMinute > 0.0) { "refillPerMinute must be positive" }
    }

    fun allow(key: String): Boolean = synchronized(lock) {
        val now = clock()
        if (buckets.size > 512) pruneLocked(now)
        val bucket = buckets.getOrPut(key) { Bucket(capacity, now) }
        val elapsed = (now - bucket.lastRefillMillis).coerceAtLeast(0L)
        if (elapsed > 0L) {
            bucket.tokens = (bucket.tokens + elapsed * refillPerMilli).coerceAtMost(capacity)
            bucket.lastRefillMillis = now
        }
        if (bucket.tokens < 1.0) {
            false
        } else {
            bucket.tokens -= 1.0
            true
        }
    }

    private fun pruneLocked(now: Long) {
        val iterator = buckets.entries.iterator()
        while (iterator.hasNext()) {
            val bucket = iterator.next().value
            if (now - bucket.lastRefillMillis > 10 * 60_000L) iterator.remove()
        }
        if (buckets.size > 512) {
            val iterator2 = buckets.entries.iterator()
            while (iterator2.hasNext() && buckets.size > 256) {
                val bucket = iterator2.next().value
                if (bucket.tokens >= capacity - 0.001) iterator2.remove()
            }
        }
    }
}
