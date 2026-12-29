package com.fastlan.qingzhou.backend

import com.fastlan.qingzhou.backend.http.RateLimiter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RateLimiterTest {
    @Test
    fun allowsHumanBurstsAndRefillsButThrottlesRequestLoops() {
        var now = 0L
        val limiter = RateLimiter(capacity = 120.0, refillPerMinute = 60.0, clock = { now })
        // A page load plus repeated refreshes / quick reconnects (same IP) stays far below budget.
        repeat(119) { assertTrue("request ${it + 1}", limiter.allow("192.168.1.20")) }
        assertTrue(limiter.allow("192.168.1.20"))
        assertFalse(limiter.allow("192.168.1.20"))

        // A script reconnecting from another socket/port keeps the same per-IP bucket.
        now += 1_000
        assertTrue(limiter.allow("192.168.1.20"))
        assertFalse("one token per second", limiter.allow("192.168.1.20"))

        // Other devices keep their own independent bucket.
        assertTrue(limiter.allow("192.168.1.21"))

        // A full idle minute refills only the sustained rate (60 requests), never beyond capacity.
        now += 60_000
        repeat(60) { assertTrue(limiter.allow("192.168.1.20")) }
        assertFalse(limiter.allow("192.168.1.20"))

        // Very long idle time still caps the bucket at capacity.
        now += 10 * 60_000
        repeat(120) { assertTrue(limiter.allow("192.168.1.20")) }
        assertFalse(limiter.allow("192.168.1.20"))
    }

    @Test
    fun sustainedRateIsOneRequestPerSecond() {
        var now = 0L
        val limiter = RateLimiter(capacity = 60.0, refillPerMinute = 60.0, clock = { now })
        repeat(60) { assertTrue(limiter.allow("10.0.0.5")) }
        assertFalse(limiter.allow("10.0.0.5"))
        now += 1_000
        assertTrue(limiter.allow("10.0.0.5"))
        assertFalse(limiter.allow("10.0.0.5"))
        now += 60_000
        // Refill is capped at capacity, so at most 60 more requests fit after an idle minute.
        repeat(60) { assertTrue(limiter.allow("10.0.0.5")) }
        assertFalse(limiter.allow("10.0.0.5"))
    }
}
