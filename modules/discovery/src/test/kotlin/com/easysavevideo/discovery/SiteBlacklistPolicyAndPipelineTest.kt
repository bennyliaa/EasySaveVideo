package com.easysavevideo.discovery

import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.core.model.RepeatPolicy
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SiteBlacklistPolicyAndPipelineTest {
    @Test fun normalizeHostPreservesMultiLevelDomainsAndStripsOnlySingleLeadingWww() {
        assertEquals("vids.stary.pc.pl", SiteBlacklistPolicy.normalizeHost("https://vids.stary.pc.pl/watch?v=1"))
        assertEquals("vids.stary.pc.pl", SiteBlacklistPolicy.normalizeHost("http://WWW.vids.stary.pc.pl:8080/a#b"))
        assertEquals("a.com", SiteBlacklistPolicy.normalizeHost("www.a.com"))
        assertEquals("www.a.com", SiteBlacklistPolicy.normalizeHost("www.www.a.com"))
        assertEquals("www.com", SiteBlacklistPolicy.normalizeHost("https://www.com/"))
        assertEquals("example.org", SiteBlacklistPolicy.normalizeHost("EXAMPLE.ORG."))
        assertEquals("127.0.0.1", SiteBlacklistPolicy.normalizeHost("http://127.0.0.1:18081/watch"))
        assertEquals("[::1]", SiteBlacklistPolicy.normalizeHost("http://[::1]:8080/watch"))
        assertEquals("localhost", SiteBlacklistPolicy.normalizeHost("http://localhost:8080/"))

        assertNull(SiteBlacklistPolicy.normalizeHost(""))
        assertNull(SiteBlacklistPolicy.normalizeHost("   "))
        assertNull(SiteBlacklistPolicy.normalizeHost("com"))
        assertNull(SiteBlacklistPolicy.normalizeHost("pl"))
        assertNull(SiteBlacklistPolicy.normalizeHost("javascript:alert(1)"))
        assertNull(SiteBlacklistPolicy.normalizeHost("data:text/html,test"))
        assertNull(SiteBlacklistPolicy.normalizeHost("https://user:pass@a.com/"))
        assertNull(SiteBlacklistPolicy.normalizeHost("bad host.com"))
    }

    @Test fun extractRootDomainCollapsesSubdomainsToRegistrableRootWhilePreservingCountryAndMultiTenantSuffixes() {
        assertEquals("youku.com", SiteBlacklistPolicy.extractRootDomain("https://m.youku.com/alipay_video/id_X123.html"))
        assertEquals("youku.com", SiteBlacklistPolicy.extractRootDomain("https://v.youku.com/v_show/id_X123.html"))
        assertEquals("699pic.com", SiteBlacklistPolicy.extractRootDomain("https://xsj.699pic.com/shipin/123"))
        assertEquals("iyf.tv", SiteBlacklistPolicy.extractRootDomain("https://m.iyf.tv/play/abc"))
        assertEquals("me.tv", SiteBlacklistPolicy.extractRootDomain("https://play.me.tv/watch/1"))
        assertEquals("sina.com.cn", SiteBlacklistPolicy.extractRootDomain("https://video.sina.com.cn/p/news/1.html"))
        assertEquals("ebc.net.tw", SiteBlacklistPolicy.extractRootDomain("https://news.ebc.net.tw/news/world/1"))
        assertEquals("nhk.or.jp", SiteBlacklistPolicy.extractRootDomain("https://www3.nhk.or.jp/news/html/1.html"))
        assertNull(SiteBlacklistPolicy.extractRootDomain("https://ichef.bbci.co.uk/ clips/1"))
        assertEquals("bbci.co.uk", SiteBlacklistPolicy.extractRootDomain("https://ichef.bbci.co.uk/clips/1"))
        assertEquals("stary.pc.pl", SiteBlacklistPolicy.extractRootDomain("https://vids.stary.pc.pl/watch?v=1"))
        assertEquals("demo.github.io", SiteBlacklistPolicy.extractRootDomain("https://sub.demo.github.io/video"))
        assertEquals("127.0.0.1", SiteBlacklistPolicy.extractRootDomain("http://127.0.0.1:18081/watch"))
        assertEquals("[::1]", SiteBlacklistPolicy.extractRootDomain("http://[::1]:8080/watch"))
        assertEquals("localhost", SiteBlacklistPolicy.extractRootDomain("http://localhost:8080/"))
        assertNull(SiteBlacklistPolicy.extractRootDomain("javascript:alert(1)"))
    }

    @Test fun isBlockedMatchesExactAndSubdomainsWithoutCollateralPublicSuffixDamage() {
        val blocked = setOf("vids.stary.pc.pl", "a.com")
        assertTrue(SiteBlacklistPolicy.isBlocked("https://vids.stary.pc.pl/v/1", blocked))
        assertTrue(SiteBlacklistPolicy.isBlocked("https://cdn.vids.stary.pc.pl/v/1", blocked))
        assertFalse(SiteBlacklistPolicy.isBlocked("https://other.pc.pl/v/1", blocked))
        assertFalse(SiteBlacklistPolicy.isBlocked("https://stary.pc.pl/v/1", blocked))
        assertFalse(SiteBlacklistPolicy.isBlocked("https://pc.pl/v/1", blocked))

        assertTrue(SiteBlacklistPolicy.isBlocked("https://a.com/watch", blocked))
        assertTrue(SiteBlacklistPolicy.isBlocked("https://www.a.com/watch", blocked))
        assertTrue(SiteBlacklistPolicy.isBlocked("https://sub.a.com/watch", blocked))
        assertFalse(SiteBlacklistPolicy.isBlocked("https://not-a.com/watch", blocked))
    }

    @Test fun validationPipelineSkipsBlacklistedCandidatesBeforeValidationAndCatchesBlacklistedRedirects() {
        val validatedUrls = mutableListOf<String>()
        var blocked = setOf("blocked.example")
        val validator = CandidateValidator { candidate, _ ->
            validatedUrls += candidate.pageUrl
            when (candidate.pageUrl) {
                "https://redirector.example/go" -> {
                    // Simulate user blacklisting the redirect target domain while validation is in-flight.
                    blocked = setOf("blocked.example", "late-blocked.example")
                    RawVideoResult(
                        pageUrl = candidate.pageUrl,
                        resolvedPageUrl = "https://sub.late-blocked.example/watch/9",
                        videoConfirmed = true,
                        title = "Redirected",
                        validationLevel = ValidationLevel.STATIC_DOM,
                        validationConfidence = 80,
                    )
                }
                else -> RawVideoResult(
                    pageUrl = candidate.pageUrl,
                    videoConfirmed = true,
                    title = "Allowed Video",
                    validationLevel = ValidationLevel.STATIC_DOM,
                    validationConfidence = 80,
                )
            }
        }
        val clock = FakeClock(10_000L)
        val pipeline = ValidationPipeline(
            validator = validator,
            clock = clock,
            retainUnvalidatedCandidates = true,
            retainFailedValidationCandidates = true,
            maxValidationsPerPage = 10,
            blacklistedDomains = { blocked },
        )

        val page = ProviderPage(
            results = listOf(
                RawVideoResult("https://sub.blocked.example/direct", true, title = "Blocked Direct"),
                RawVideoResult("https://good.example/direct", true, title = "Good Direct"),
            ),
            candidates = listOf(
                CandidateUrl("https://www.blocked.example/watch/1"),
                CandidateUrl("https://redirector.example/go"),
                CandidateUrl("https://good.example/watch/2"),
            ),
            exhausted = true,
        )

        val validated = pipeline.validate("src", page, SearchFilters(), operation(25_000L), "video")

        assertFalse("https://www.blocked.example/watch/1" in validatedUrls)
        assertEquals(setOf("https://redirector.example/go", "https://good.example/watch/2"), validatedUrls.toSet())
        assertEquals(
            setOf("https://good.example/direct", "https://good.example/watch/2"),
            validated.results.map { it.canonicalPageUrl }.toSet(),
        )
        assertTrue(validated.pendingCandidates.none { "blocked" in it.canonicalPageUrl })
    }

    @Test fun coordinatorApplyBlacklistAndRestoreScrubVerifiedAndPendingResultsContiguously() {
        val clock = FakeClock(10_000L)
        val timer = FakeTimer(clock)
        val store = InMemoryDiscoveryStore()
        var blocked = emptySet<String>()
        val validator = CandidateValidator { candidate, _ ->
            if ("pending" in candidate.pageUrl) null
            else RawVideoResult(
                pageUrl = candidate.pageUrl,
                videoConfirmed = true,
                title = "Clip ${candidate.pageUrl.substringAfterLast('/')}",
                validationLevel = ValidationLevel.STATIC_DOM,
                validationConfidence = 80,
            )
        }
        val pipeline = ValidationPipeline(
            validator = validator,
            clock = clock,
            retainUnvalidatedCandidates = true,
            retainFailedValidationCandidates = true,
            maxValidationsPerPage = 20,
            blacklistedDomains = { blocked },
        )
        val provider = object : VideoSearchProvider {
            override val descriptor = ProviderDescriptor("test-src", "1")
            override fun search(request: SearchRequest, operation: DiscoveryOperation): ProviderPage = ProviderPage(
                candidates = listOf(
                    CandidateUrl("https://bad-a.example/v/1"),
                    CandidateUrl("https://bad-a.example/v/2"),
                    CandidateUrl("https://good.example/v/3"),
                    CandidateUrl("https://bad-a.example/pending/4"),
                    CandidateUrl("https://good.example/pending/5"),
                ),
                exhausted = true,
            )
        }
        val runtime = IsolatedProviderRuntime(pipeline, timer, clock)
        val limits = DiscoveryLimits(pageSize = 2)
        val coordinator = VideoDiscoveryCoordinator(
            registry = ProviderRegistry(listOf(provider)),
            runtime = runtime,
            durableStore = store,
            timer = timer,
            clock = clock,
            limits = limits,
            blacklistedDomains = { blocked },
        )
        try {
            coordinator.setVisibility(foreground = true, discoveryVisible = true)
            coordinator.start("s1", SearchProfile("p1", "clip"))

            // Wait for background isolated runtime to finish.
            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline && coordinator.pendingCandidates().size < 2) {
                Thread.sleep(10)
            }
            val page0 = coordinator.page(0)!!
            val page1 = coordinator.page(1)!!
            assertEquals(2, coordinator.results(page0).size)
            assertEquals(1, coordinator.results(page1).size)
            assertEquals(2, coordinator.pendingCandidates().size)

            // Blacklist bad-a.example, which wipes out ALL of page 0 while page 1 holds good.example/v/3!
            blocked = setOf("bad-a.example")
            coordinator.applyBlacklist(blocked)

            val cpAfter = coordinator.currentCheckpoint()!!
            assertEquals(1, cpAfter.pool.pages.size)
            assertEquals(0, cpAfter.pool.pages[0].pageIndex)
            assertEquals(listOf("https://good.example/v/3"), coordinator.results(cpAfter.pool.pages[0]).map { it.canonicalPageUrl })
            assertEquals(listOf("https://good.example/pending/5"), coordinator.pendingCandidates().map { it.canonicalPageUrl })

            // Verify blocked pending candidate directly returns false even if an old id is supplied.
            assertFalse(coordinator.verifyPending(cpAfter.stamp, "nonexistent"))
        } finally {
            coordinator.close()
            runtime.close()
        }
    }

    @Test fun coordinatorRestoreScrubsPreviouslyPersistedBlacklistedResults() {
        val clock = FakeClock(5_000L)
        val timer = FakeTimer(clock)
        val store = InMemoryDiscoveryStore()
        val stamp = SessionStamp("s-restore", 1)
        val rBad = ResultNormalizer.normalize(
            RawVideoResult("https://www.bad.example/watch/1", true, title = "Bad Clip"),
            "src",
        )!!
        val rGood = ResultNormalizer.normalize(
            RawVideoResult("https://good.example/watch/2", true, title = "Good Clip"),
            "src",
        )!!
        val poolState = PoolState(
            entries = listOf(PoolEntry(rBad, 1000L, 0L), PoolEntry(rGood, 1001L, 1L)),
            pages = listOf(PageSnapshot(stamp, 0L, 0, listOf(rBad.resultId, rGood.resultId), 20)),
            viewRevision = 0L,
            nextOrder = 2L,
        )
        store.transaction {
            putCheckpoint(DiscoveryCheckpoint(stamp, SearchProfile("p1", "clip"), poolState))
        }

        val blocked = setOf("bad.example")
        val runtime = IsolatedProviderRuntime(ValidationPipeline(blacklistedDomains = { blocked }), timer, clock)
        val coordinator = VideoDiscoveryCoordinator(
            registry = ProviderRegistry(emptyList()),
            runtime = runtime,
            durableStore = store,
            timer = timer,
            clock = clock,
            blacklistedDomains = { blocked },
        )
        try {
            assertTrue(coordinator.restore("s-restore"))
            val page = coordinator.page(0)!!
            assertEquals(listOf("https://good.example/watch/2"), coordinator.results(page).map { it.canonicalPageUrl })
        } finally {
            coordinator.close()
            runtime.close()
        }
    }
}
