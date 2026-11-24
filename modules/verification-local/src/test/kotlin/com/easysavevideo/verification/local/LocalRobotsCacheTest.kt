package com.easysavevideo.verification.local

import org.junit.Assert.*
import org.junit.Test

class LocalRobotsCacheTest {
    @Test fun enforces64OriginLruBoundAnd10MinuteTtl() {
        val cache = LocalRobotsCache()
        for (i in 0 until 64) {
            cache.putAllowAll("https://origin-$i.example:443", nowMillis = 1_000L + i)
        }
        // Touch origin-0 so origin-1 becomes least recently used.
        assertTrue(cache.get("https://origin-0.example:443", 2_000L) is LocalRobotsCache.Entry.AllowAll)
        cache.putPolicy("https://origin-64.example:443", "User-agent: *\nAllow: /watch\n".toByteArray(), 2_000L)

        assertNull(cache.get("https://origin-1.example:443", 2_000L))
        assertNotNull(cache.get("https://origin-0.example:443", 2_000L))
        val policy = cache.get("https://origin-64.example:443", 2_000L) as LocalRobotsCache.Entry.Policy
        assertEquals(LocalRobotsPolicy.Decision.ALLOW, LocalRobotsPolicy.evaluate(policy.bytes, "/watch"))

        // Expires strictly at 10 minutes (600_000 ms).
        assertNotNull(cache.get("https://origin-64.example:443", 601_999L))
        assertNull(cache.get("https://origin-64.example:443", 602_000L))
    }
}
