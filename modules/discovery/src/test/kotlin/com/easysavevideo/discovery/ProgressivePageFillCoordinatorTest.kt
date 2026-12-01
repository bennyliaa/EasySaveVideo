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

    @Test fun userPageSizeDrivesFetchUntilFullPageUnder23DomainBlacklistAndDynamicPageSizeChanges() {
        val blocked = (1..23).mapTo(linkedSetOf()) { "blocked-$it.example" }
        val excluded = linkedSetOf("https://clean-1.example/watch?id=1001")
        val clock = FakeClock()
        val timer = FakeTimer(clock)
        val runtime = FakeRuntime()
        val provider = StubProvider(ProviderDescriptor("general", "1", progressScope = ProviderProgressScope.SESSION))
        val coordinator = VideoDiscoveryCoordinator(
            registry = ProviderRegistry(listOf(provider)),
            runtime = runtime,
            durableStore = InMemoryDiscoveryStore(),
            timer = timer,
            clock = clock,
            limits = DiscoveryLimits(pageSize = 20, poolCapacity = 200),
            blacklistedDomains = { blocked },
            progressivePageFill = true,
            requireTitleMatchQuery = true,
            excludedPageUrls = { excluded },
        )

        coordinator.setVisibility(true, true)
        coordinator.start("session", SearchProfile("prof", "叮当"))

        // Each upstream page returns 20 blacklisted + 3 valid items (first batch also has 1 excluded downloaded URL -> 2 net items).
        // Coordinator MUST keep pumping until Page 0 reaches exact 20 visible items!
        var nextId = 1000
        var step = 0
        while (runtime.calls.size > step) {
            val call = runtime.calls[step]
            // Verify desiredResultCount reflects remaining deficit for the user's 20-item page!
            val currentOnPage = coordinator.currentCheckpoint()?.pool?.pages?.firstOrNull()?.orderedResultIds?.size ?: 0
            assertEquals(20 - currentOnPage, call.request.desiredResultCount)
            val batch = ArrayList<VideoSearchResult>(23)
            for (b in 1..20) {
                batch += hostResult(++nextId, "blocked-${(b % 23) + 1}.example", "general")
            }
            for (g in 1..3) {
                batch += hostResult(if (step == 0 && g == 1) 1001 else ++nextId + 5000, "clean-$g.example", "general")
            }
            call.delivered = true
            call.callback(
                ProviderOutcome.Success(
                    ValidatedProviderPage(
                        results = batch,
                        nextCursor = "gs:${step + 2}",
                        cursorExpiresAtEpochMillis = null,
                        exhausted = false,
                    ),
                ),
            )
            step++
        }

        // 2 + 3*6 = 20 items after 7 rounds -> Page 0 has exact 20 items!
        assertEquals(7, step)
        val pages20 = coordinator.currentCheckpoint()!!.pool.pages
        assertEquals(1, pages20.size)
        assertEquals(20, pages20[0].orderedResultIds.size)
        assertEquals(20, coordinator.results(pages20[0]).size)
        assertEquals(DiscoveryState.BUFFERED, coordinator.status().state)

        // User changes pagination setting from 20/页 -> 10/页: immediately repacks into two 10-item pages with zero extra network!
        assertTrue(coordinator.reviseView(com.easysavevideo.core.model.RepeatPolicy.PREFER_NEW, pageSize = 10, currentPageIndex = 0))
        val pages10 = coordinator.currentCheckpoint()!!.pool.pages
        assertEquals(2, pages10.size)
        assertEquals(10, pages10[0].orderedResultIds.size)
        assertEquals(10, pages10[1].orderedResultIds.size)
        assertEquals(7, runtime.calls.size)

        // User changes pagination setting from 10/页 -> 30/页: Page 0 has 20 items (< 30), so coordinator immediately fetches 10 more!
        assertTrue(coordinator.reviseView(com.easysavevideo.core.model.RepeatPolicy.PREFER_NEW, pageSize = 30, currentPageIndex = 0))
        assertEquals(8, runtime.calls.size)
        assertEquals(10, runtime.calls.last().request.desiredResultCount)
    }

    @Test fun retryableBusyAtRoundBoundaryAndMsnAliasDeduplicationKeepFillingFullPage() {
        val msnNews = ResultNormalizer.normalize(
            RawVideoResult(
                pageUrl = "https://www.msn.com/zh-tw/news/other/slug-a/vi-AA2icXMc",
                videoConfirmed = true,
                title = "罗智专访片段",
                sourceName = "msn.com",
                sourceNamespace = "bing-videos",
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = 85,
            ),
            "bing-videos",
        )!!
        val msnVideo = ResultNormalizer.normalize(
            RawVideoResult(
                pageUrl = "https://www.msn.com/zh-tw/video/other/slug-a/vi-AA2icXMc",
                videoConfirmed = true,
                title = "罗智专访片段",
                sourceName = "msn.com",
                sourceNamespace = "searxng-1",
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = 80,
            ),
            "searxng-1",
        )!!
        // Same MSN video ID merges into identical fingerprint instead of duplicating on the page!
        assertEquals(msnNews.fingerprint, msnVideo.fingerprint)

        val clock = FakeClock()
        val timer = FakeTimer(clock)
        val runtime = FakeRuntime()
        val provider = StubProvider(ProviderDescriptor("general", "1", progressScope = ProviderProgressScope.SESSION))
        val limits = DiscoveryLimits(pageSize = 20, poolCapacity = 100)
        val coordinator = VideoDiscoveryCoordinator(
            registry = ProviderRegistry(listOf(provider)),
            runtime = runtime,
            durableStore = InMemoryDiscoveryStore(),
            timer = timer,
            clock = clock,
            limits = limits,
            progressivePageFill = true,
        )
        coordinator.setVisibility(true, true)
        coordinator.start("session-busy", SearchProfile("prof-busy", "叮当"))

        var nextId = 1
        // Steps 1..5 each yield 2 items (10 total)
        repeat(5) { idx ->
            val call = runtime.calls.last { !it.delivered }
            call.delivered = true
            call.callback(
                ProviderOutcome.Success(
                    ValidatedProviderPage(
                        results = listOf(hostResult(nextId++, "s1.example", "general"), hostResult(nextId++, "s2.example", "general")),
                        nextCursor = "gs:${idx + 2}",
                        cursorExpiresAtEpochMillis = null,
                        exhausted = false,
                    ),
                ),
            )
        }
        // Step 6 (requestsThisRound == 6 == maxRequestsPerRound) hits a retryable BUSY error!
        val sixth = runtime.calls.last { !it.delivered }
        sixth.delivered = true
        sixth.callback(ProviderOutcome.Failure(DiscoveryError.BUSY, retryable = true))
        // Must keep the round active with zero 30s cooldown and resume FILLING after the short retry timer!
        assertTrue(coordinator.status().roundActive)
        assertEquals(0L, coordinator.status().health["general"]?.cooldownUntilEpochMillis ?: 0L)
        timer.advance(1_500L)
        assertEquals(DiscoveryState.FILLING, coordinator.status().state)

        // Complete remaining calls until 20/20 is filled!
        while (true) {
            val pending = runtime.calls.lastOrNull { !it.delivered && !it.cancelled } ?: break
            pending.delivered = true
            pending.callback(
                ProviderOutcome.Success(
                    ValidatedProviderPage(
                        results = (1..5).map { hostResult(nextId++, "s$it.example", "general") },
                        nextCursor = "gs:$nextId",
                        cursorExpiresAtEpochMillis = null,
                        exhausted = false,
                    ),
                ),
            )
        }
        val pages = coordinator.currentCheckpoint()!!.pool.pages
        assertEquals(20, pages[0].orderedResultIds.size)
        assertEquals(DiscoveryState.BUFFERED, coordinator.status().state)
    }

    @Test fun progressivePageFillAutomaticallyWakesAfterTransientProviderCooldownUntilPageFull() {
        val clock = FakeClock()
        val timer = FakeTimer(clock)
        val runtime = FakeRuntime()
        val searx = StubProvider(ProviderDescriptor("searxng-1", "1", progressScope = ProviderProgressScope.SESSION))
        val bing = StubProvider(ProviderDescriptor("bing-videos", "1", progressScope = ProviderProgressScope.SESSION))
        val limits = DiscoveryLimits(pageSize = 6, poolCapacity = 50, cooldownMillis = 30_000L)
        val coordinator = VideoDiscoveryCoordinator(
            registry = ProviderRegistry(listOf(searx, bing)),
            runtime = runtime,
            durableStore = InMemoryDiscoveryStore(),
            timer = timer,
            clock = clock,
            limits = limits,
            progressivePageFill = true,
        )
        coordinator.setVisibility(true, true)
        coordinator.start("session-wakeup", SearchProfile("prof-wakeup", "tiger"))
        assertEquals(2, runtime.calls.size)

        // searxng-1 returns 2 items and exhausts; bing-videos hits a transient DEADLINE_EXCEEDED
        val searxCall = runtime.calls.first { it.provider.descriptor.id == "searxng-1" }
        searxCall.delivered = true
        searxCall.callback(
            ProviderOutcome.Success(
                ValidatedProviderPage(
                    results = listOf(
                        hostResult(1, "pony.tube", "searxng-1"),
                        hostResult(2, "makertube.net", "searxng-1"),
                    ),
                    nextCursor = null,
                    cursorExpiresAtEpochMillis = null,
                    exhausted = true,
                ),
            ),
        )
        val bingCall1 = runtime.calls.first { it.provider.descriptor.id == "bing-videos" }
        bingCall1.delivered = true
        bingCall1.callback(ProviderOutcome.Failure(DiscoveryError.DEADLINE_EXCEEDED, retryable = false))

        assertEquals(DiscoveryState.BACKOFF, coordinator.status().state)
        // Advancing past the 2.5s progressive first-failure cooldown automatically wakes and re-launches bing-videos!
        timer.advance(2_600L)
        assertEquals(DiscoveryState.FILLING, coordinator.status().state)
        val bingCall2 = runtime.calls.last { it.provider.descriptor.id == "bing-videos" && !it.delivered }
        bingCall2.delivered = true
        bingCall2.callback(
            ProviderOutcome.Success(
                ValidatedProviderPage(
                    results = (3..6).map { hostResult(it, "site-$it.example", "bing-videos") },
                    nextCursor = "gs:2",
                    cursorExpiresAtEpochMillis = null,
                    exhausted = false,
                ),
            ),
        )

        val pages = coordinator.currentCheckpoint()!!.pool.pages
        assertEquals(6, pages[0].orderedResultIds.size)
        assertEquals(DiscoveryState.BUFFERED, coordinator.status().state)
    }
}
