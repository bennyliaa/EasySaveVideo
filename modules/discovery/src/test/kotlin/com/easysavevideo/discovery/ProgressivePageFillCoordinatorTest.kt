package com.easysavevideo.discovery

import org.junit.Assert.*
import org.junit.Test

class ProgressivePageFillCoordinatorTest {
    private fun hostResult(id: Int, host: String, provider: String = "p1"): VideoSearchResult =
        ResultNormalizer.normalize(
            RawVideoResult(
                pageUrl = "https://$host/watch?id=$id",
                videoConfirmed = true,
                title = "叮当视频 $id",
                sourceName = host,
                sourceNamespace = "bing-videos",
                sourceVideoId = "$host-$id",
                durationMs = 30_000L,
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = 85,
            ),
            provider,
        )!!

    @Test fun progressiveSearchDisplaysEachFilteredBatchAutoPaginatesOverflowAndStopsAtOnePage() {
        val blocked = linkedSetOf("blocked.example")
        val clock = FakeClock()
        val timer = FakeTimer(clock)
        val runtime = FakeRuntime()
        val provider = StubProvider(ProviderDescriptor("p1", "1", progressScope = ProviderProgressScope.SESSION))
        val limits = DiscoveryLimits(pageSize = 4, poolCapacity = 50)
        val coordinator = VideoDiscoveryCoordinator(
            registry = ProviderRegistry(listOf(provider)),
            runtime = runtime,
            durableStore = InMemoryDiscoveryStore(),
            timer = timer,
            clock = clock,
            limits = limits,
            blacklistedDomains = { blocked.toSet() },
            progressivePageFill = true,
        )

        coordinator.setVisibility(true, true)
        coordinator.start("session", SearchProfile("prof", "叮当"))
        assertEquals(1, runtime.calls.size)

        // Batch 1: 2 allowed + 2 blacklisted -> 2 items immediately shown on Page 0 (< 4 -> continues searching!)
        runtime.calls[0].let { call ->
            call.delivered = true
            call.callback(
                ProviderOutcome.Success(
                    ValidatedProviderPage(
                        results = listOf(
                            hostResult(1, "blocked.example"),
                            hostResult(2, "site-a.example"),
                            hostResult(3, "blocked.example"),
                            hostResult(4, "site-b.example"),
                        ),
                        nextCursor = "c1",
                        cursorExpiresAtEpochMillis = null,
                        exhausted = false,
                    ),
                ),
            )
        }
        val afterBatch1 = coordinator.currentCheckpoint()!!.pool.pages
        assertEquals(1, afterBatch1.size)
        assertEquals(2, afterBatch1[0].orderedResultIds.size)
        assertEquals(2, runtime.calls.size) // Automatically launched Batch 2 because 2 < 4!

        // Batch 2: 4 allowed items -> total 2 + 4 = 6 (> 4)!
        // Page 0 tops up to 4 items, Page 1 auto-paginates the 2 overflow items, and searching STOPS!
        runtime.calls[1].let { call ->
            call.delivered = true
            call.callback(
                ProviderOutcome.Success(
                    ValidatedProviderPage(
                        results = listOf(
                            hostResult(5, "site-c.example"),
                            hostResult(6, "site-a.example"),
                            hostResult(7, "site-b.example"),
                            hostResult(8, "site-c.example"),
                        ),
                        nextCursor = "c2",
                        cursorExpiresAtEpochMillis = null,
                        exhausted = false,
                    ),
                ),
            )
        }
        val afterBatch2 = coordinator.currentCheckpoint()!!.pool.pages
        assertEquals(2, afterBatch2.size)
        assertEquals(4, afterBatch2[0].orderedResultIds.size)
        assertEquals(2, afterBatch2[1].orderedResultIds.size)
        // Stopped immediately once >= 1 page was satisfied!
        assertEquals(2, runtime.calls.size)
        assertFalse(coordinator.status().roundActive)
        assertEquals(DiscoveryState.BUFFERED, coordinator.status().state)

        // Now user blacklists site-a.example (removes 2 items -> 4 remaining == 1 full page -> repacks to 1 page, no search needed)
        blocked += "site-a.example"
        coordinator.applyBlacklist(blocked)
        coordinator.demandPageFill(0)
        val afterBlacklist1 = coordinator.currentCheckpoint()!!.pool.pages
        assertEquals(1, afterBlacklist1.size)
        assertEquals(4, afterBlacklist1[0].orderedResultIds.size)
        assertEquals(2, runtime.calls.size)

        // Now user ALSO blacklists site-b.example (removes 2 more -> 2 remaining < 4 -> automatically searches & tops back up to 4!)
        blocked += "site-b.example"
        coordinator.applyBlacklist(blocked)
        assertEquals(2, coordinator.currentCheckpoint()!!.pool.pages[0].orderedResultIds.size)
        coordinator.demandPageFill(0)
        assertEquals(3, runtime.calls.size)

        runtime.calls[2].let { call ->
            call.delivered = true
            call.callback(
                ProviderOutcome.Success(
                    ValidatedProviderPage(
                        results = listOf(
                            hostResult(9, "site-d.example"),
                            hostResult(10, "site-e.example"),
                            hostResult(11, "site-d.example"),
                        ),
                        nextCursor = "c3",
                        cursorExpiresAtEpochMillis = null,
                        exhausted = false,
                    ),
                ),
            )
        }
        val afterTopUp = coordinator.currentCheckpoint()!!.pool.pages
        assertEquals(2, afterTopUp.size)
        assertEquals(4, afterTopUp[0].orderedResultIds.size)
        assertEquals(1, afterTopUp[1].orderedResultIds.size)
        assertEquals(3, runtime.calls.size)
        assertFalse(coordinator.status().roundActive)
    }

    @Test fun continuesAcrossMoreThanSixFilteredBatchesUntilFullPageWithoutFalseCooldown() {
        val blocked = setOf("blocked.example")
        val clock = FakeClock()
        val timer = FakeTimer(clock)
        val runtime = FakeRuntime()
        val provider = StubProvider(ProviderDescriptor("p1", "1", progressScope = ProviderProgressScope.SESSION))
        val coordinator = VideoDiscoveryCoordinator(
            registry = ProviderRegistry(listOf(provider)),
            runtime = runtime,
            durableStore = InMemoryDiscoveryStore(),
            timer = timer,
            clock = clock,
            limits = DiscoveryLimits(pageSize = 3, poolCapacity = 50),
            blacklistedDomains = { blocked },
            progressivePageFill = true,
        )

        coordinator.setVisibility(true, true)
        coordinator.start("session", SearchProfile("prof", "叮当"))

        // First 5 batches are 100% blacklisted -> 0 admitted, cursor keeps advancing without BACKOFF!
        for (step in 0 until 5) {
            assertEquals(step + 1, runtime.calls.size)
            val call = runtime.calls[step]
            call.delivered = true
            call.callback(
                ProviderOutcome.Success(
                    ValidatedProviderPage(
                        results = listOf(hostResult(100 + step, "blocked.example")),
                        nextCursor = "step-${step + 1}",
                        cursorExpiresAtEpochMillis = null,
                        exhausted = false,
                    ),
                ),
            )
        }
        // Steps 5, 6, 7 each yield 1 non-blacklisted item (crossing old 6-request cap) -> stops at 3 items!
        for (step in 5 until 8) {
            assertEquals(step + 1, runtime.calls.size)
            val call = runtime.calls[step]
            call.delivered = true
            call.callback(
                ProviderOutcome.Success(
                    ValidatedProviderPage(
                        results = listOf(hostResult(200 + step, "clean.example")),
                        nextCursor = "step-${step + 1}",
                        cursorExpiresAtEpochMillis = null,
                        exhausted = false,
                    ),
                ),
            )
            assertEquals(minOf(step - 4, 3), coordinator.currentCheckpoint()!!.pool.pages[0].orderedResultIds.size)
        }
        assertEquals(8, runtime.calls.size)
        assertFalse(coordinator.status().roundActive)
        assertEquals(DiscoveryState.BUFFERED, coordinator.status().state)
    }
}
