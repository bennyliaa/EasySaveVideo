package com.easysavevideo.discovery

import org.junit.Assert.*
import org.junit.Test

/**
 * P2-M0 / P2-M1 offline reproducible baseline and verification suite for S01..S04.
 * Runs against in-memory deterministic fixtures without external network access.
 */
class Phase2DiscoveryBaselineTest {
    private val filters = SearchFilters(safeSearch = false)

    @Test fun s01PreValidationTriageMixOfTagWikiAndHighMatchVideos() {
        val query = "kotlin coroutine tutorial"
        val lowQuality = (0 until 8).map { i ->
            val path = if (i % 2 == 0) "/tag/topic-$i" else "/wiki/Concept_$i"
            CandidateUrl(
                "https://example.org$path",
                SourceReportedCandidateMetadata(
                    title = if (i == 0) "Kotlin Tag Archive" else "Reference Page $i",
                    sourceName = "example.org",
                    description = "General index entry $i",
                ),
            )
        }
        val neutral = (8 until 14).map { i ->
            CandidateUrl(
                "https://example.org/post/$i",
                SourceReportedCandidateMetadata(
                    title = "Weekly Digest $i",
                    sourceName = "example.org",
                    description = "News roundup $i",
                ),
            )
        }
        val highMatchVideos = (14 until 20).map { i ->
            CandidateUrl(
                "https://video.example.org/watch/kotlin-coroutine-tutorial-$i",
                SourceReportedCandidateMetadata(
                    title = "Kotlin Coroutine Tutorial Part ${i - 13}",
                    sourceName = "video.example.org",
                    description = "Complete kotlin coroutine tutorial video lesson",
                    reportedDurationMs = 300_000L + i * 1000L,
                    reportedThumbnailUrl = "https://cdn.example.org/thumb-$i.jpg",
                ),
            )
        }
        val allCandidates = lowQuality + neutral + highMatchVideos
        val validatedUrls = mutableListOf<String>()
        val validator = CandidateValidator { candidate, _ ->
            validatedUrls += candidate.pageUrl
            if (candidate.pageUrl.contains("/watch/kotlin-coroutine-tutorial-")) {
                RawVideoResult(
                    pageUrl = candidate.pageUrl,
                    videoConfirmed = true,
                    title = candidate.sourceReported?.title,
                    description = candidate.sourceReported?.description,
                    durationMs = candidate.sourceReported?.reportedDurationMs,
                    thumbnailUrl = candidate.sourceReported?.reportedThumbnailUrl,
                    validationLevel = ValidationLevel.STATIC_METADATA,
                    validationConfidence = 90,
                )
            } else {
                null
            }
        }
        val pipeline = ValidationPipeline(
            validator = validator,
            clock = FakeClock(),
            retainUnvalidatedCandidates = true,
            retainFailedValidationCandidates = true,
            maxValidationsPerPage = 10,
        )
        val provider = object : VideoSearchProvider {
            override val descriptor = ProviderDescriptor("searxng-1", "1", progressScope = ProviderProgressScope.SESSION)
            override fun search(request: SearchRequest, operation: DiscoveryOperation): ProviderPage =
                ProviderPage(candidates = allCandidates, exhausted = true)
        }
        val page = pipeline.validateTrusted(
            provider,
            SearchRequest(SessionStamp("s01", 1), SearchProfile("p01", query, filters = filters), null, provider.descriptor),
            null,
            ProviderPage(candidates = allCandidates, exhausted = true),
            operation(),
        )
        val highMatchUrls = highMatchVideos.map { it.pageUrl }.toSet()
        val verifiedHighMatch = page.results.count { it.canonicalPageUrl in highMatchUrls }
        val wastedOnTagWiki = validatedUrls.count { it.contains("/tag/") || it.contains("/wiki/") }
        assertEquals(10, validatedUrls.size)
        assertEquals(6, verifiedHighMatch)
        assertEquals(highMatchUrls, validatedUrls.take(6).toSet())
        assertTrue("Expected most /tag/ and /wiki/ pages skipped, wasted=$wastedOnTagWiki", wastedOnTagWiki <= 1)
        assertEquals(14, page.pendingCandidates.size)
        assertTrue(page.pendingCandidates.all { it.reason != null })
    }

    @Test fun s02VerifiedVideoPageMissingDurationAndThumbnailSafeBackfill() {
        val candidate = CandidateUrl(
            "https://video.example.org/watch/ocean-tutorial",
            SourceReportedCandidateMetadata(
                title = "Ocean Documentary Tutorial",
                sourceName = "video.example.org",
                description = "Deep ocean video tutorial",
                reportedDurationMs = 185_000L,
                reportedPublishedAtEpochMillis = 1_700_000_000_000L,
                reportedThumbnailUrl = "https://cdn.example.org/ocean.jpg",
            ),
        )
        val validator = CandidateValidator { c, _ ->
            RawVideoResult(
                pageUrl = c.pageUrl,
                videoConfirmed = true,
                title = "Video",
                description = "Deep ocean documentary",
                durationMs = null,
                thumbnailUrl = null,
                publishedAtEpochMillis = null,
                validationLevel = ValidationLevel.STATIC_DOM,
                validationConfidence = 80,
            )
        }
        val pipeline = ValidationPipeline(
            validator = validator,
            clock = FakeClock(),
            retainUnvalidatedCandidates = true,
            retainFailedValidationCandidates = true,
        )
        val page = pipeline.validate("searxng-1", ProviderPage(candidates = listOf(candidate), exhausted = true), filters, operation())
        val result = page.results.single()
        assertEquals("Ocean Documentary Tutorial", result.title)
        assertEquals(185_000L, result.durationMs)
        assertEquals("https://cdn.example.org/ocean.jpg", result.thumbnailUrl)
        assertEquals(1_700_000_000_000L, result.publishedAtEpochMillis)
        assertEquals(ValidationLevel.STATIC_DOM, result.validationLevel)
        assertEquals(80, result.validationConfidence)

        // Unsafe thumbnail (non-HTTPS) and non-generic page title must not be overwritten/promoted.
        val unsafeCandidate = CandidateUrl(
            "https://video.example.org/watch/clip-2",
            SourceReportedCandidateMetadata(
                title = "Source Claimed Title",
                reportedDurationMs = 50_000L,
                reportedThumbnailUrl = "http://cdn.example.org/insecure.jpg",
            ),
        )
        val authoritativeValidator = CandidateValidator { c, _ ->
            RawVideoResult(
                pageUrl = c.pageUrl,
                videoConfirmed = true,
                title = "Authoritative Page Title",
                durationMs = 42_000L,
                thumbnailUrl = null,
                validationLevel = ValidationLevel.STATIC_DOM,
                validationConfidence = 80,
            )
        }
        val safePage = ValidationPipeline(authoritativeValidator, clock = FakeClock())
            .validate("searxng-1", ProviderPage(candidates = listOf(unsafeCandidate), exhausted = true), filters, operation())
        val safeResult = safePage.results.single()
        assertEquals("Authoritative Page Title", safeResult.title)
        assertEquals(42_000L, safeResult.durationMs)
        assertNull(safeResult.thumbnailUrl)
    }

    @Test fun s03RootRedirectCollapseAndUnrelatedPromoVideoDrift() {
        val query = "kotlin coroutine tutorial"
        val rootCollapsed = CandidateUrl(
            "https://site.example.org/videos/kotlin-coroutine-lesson-1",
            SourceReportedCandidateMetadata(title = "Kotlin Coroutine Lesson 1"),
        )
        val loginCollapsed = CandidateUrl(
            "https://site.example.org/watch/kotlin-lesson-2",
            SourceReportedCandidateMetadata(title = "Kotlin Coroutine Lesson 2"),
        )
        val promoDrift = CandidateUrl(
            "https://blog.example.org/posts/article-99",
            SourceReportedCandidateMetadata(title = "Kotlin Coroutine Tutorial"),
        )
        val relevant = CandidateUrl(
            "https://video.example.org/watch/kotlin-coroutine-real",
            SourceReportedCandidateMetadata(title = "Kotlin Coroutine Real Lesson"),
        )
        val validator = CandidateValidator { c, _ ->
            when (c.pageUrl) {
                rootCollapsed.pageUrl -> RawVideoResult(
                    pageUrl = "https://site.example.org/",
                    videoConfirmed = true,
                    title = "Welcome Home",
                    description = "Main portal page",
                    validationLevel = ValidationLevel.STATIC_DOM,
                    validationConfidence = 80,
                )
                loginCollapsed.pageUrl -> RawVideoResult(
                    pageUrl = c.pageUrl,
                    resolvedPageUrl = "https://site.example.org/login?next=%2Fwatch",
                    videoConfirmed = true,
                    title = "Sign In",
                    validationLevel = ValidationLevel.STATIC_METADATA,
                    validationConfidence = 85,
                )
                promoDrift.pageUrl -> RawVideoResult(
                    pageUrl = c.pageUrl,
                    videoConfirmed = true,
                    title = "Summer Travel Sale Promo",
                    description = "Book flights and hotels now",
                    validationLevel = ValidationLevel.STATIC_DOM,
                    validationConfidence = 80,
                )
                else -> RawVideoResult(
                    pageUrl = c.pageUrl,
                    videoConfirmed = true,
                    title = "Kotlin Coroutine Real Lesson",
                    validationLevel = ValidationLevel.STATIC_DOM,
                    validationConfidence = 80,
                )
            }
        }
        val provider = object : VideoSearchProvider {
            override val descriptor = ProviderDescriptor("searxng-1", "1", progressScope = ProviderProgressScope.SESSION)
            override fun search(request: SearchRequest, operation: DiscoveryOperation) =
                ProviderPage(candidates = listOf(rootCollapsed, loginCollapsed, promoDrift, relevant), exhausted = true)
        }
        val pipeline = ValidationPipeline(
            validator = validator,
            clock = FakeClock(),
            retainUnvalidatedCandidates = true,
            retainFailedValidationCandidates = true,
        )
        val page = pipeline.validateTrusted(
            provider,
            SearchRequest(SessionStamp("s03", 1), SearchProfile("p03", query, filters = filters), null, provider.descriptor),
            null,
            ProviderPage(candidates = listOf(rootCollapsed, loginCollapsed, promoDrift, relevant), exhausted = true),
            operation(),
        )
        assertEquals(listOf(relevant.pageUrl), page.results.map { it.canonicalPageUrl })
        assertEquals(3, page.pendingCandidates.size)
        val byUrl = page.pendingCandidates.associateBy { it.canonicalPageUrl }
        assertEquals(PendingCandidateReason.ROOT_REDIRECT_COLLAPSE, byUrl.getValue(rootCollapsed.pageUrl).reason)
        assertEquals(PendingCandidateReason.ROOT_REDIRECT_COLLAPSE, byUrl.getValue(loginCollapsed.pageUrl).reason)
        assertEquals(PendingCandidateReason.KEYWORD_DRIFT_ZERO_HIT, byUrl.getValue(promoDrift.pageUrl).reason)
        assertTrue(page.pendingCandidates.all { it.verification?.outcome == EngineOutcome.UNKNOWN })
        assertTrue(page.pendingCandidates.all { it.verification?.evidence == EngineEvidence.NONE })
    }

    @Test fun s04PendingMixedPoolOrdering() {
        val query = "kotlin coroutine tutorial"
        val clock = FakeClock()
        val timer = FakeTimer(clock)
        val runtime = FakeRuntime()
        val provider = StubProvider(ProviderDescriptor("searxng-1", "1"))
        val coordinator = VideoDiscoveryCoordinator(ProviderRegistry(listOf(provider)), runtime, InMemoryDiscoveryStore(), timer, clock)
        try {
            coordinator.setVisibility(true, true)
            coordinator.start("s04", SearchProfile("p04", query, filters = filters))
            val tag = PendingCandidatePolicy.normalize(
                CandidateUrl("https://example.org/tag/kotlin", SourceReportedCandidateMetadata(title = "Kotlin Tag")),
                "searxng-1", filters,
            )!!
            val unrelated = PendingCandidatePolicy.normalize(
                CandidateUrl("https://example.org/news/daily", SourceReportedCandidateMetadata(title = "Daily Tech Brief")),
                "searxng-1", filters,
            )!!
            val highMatchVideo = PendingCandidatePolicy.normalize(
                CandidateUrl(
                    "https://video.example.org/videos/kotlin-coroutine-tutorial",
                    SourceReportedCandidateMetadata(
                        title = "Kotlin Coroutine Tutorial",
                        reportedDurationMs = 320_000L,
                        reportedThumbnailUrl = "https://cdn.example.org/kotlin.jpg",
                    ),
                ),
                "searxng-1", filters,
            )!!
            val partialVideo = PendingCandidatePolicy.normalize(
                CandidateUrl(
                    "https://video.example.org/watch/kotlin-basics",
                    SourceReportedCandidateMetadata(title = "Kotlin Basics", reportedDurationMs = 180_000L),
                ),
                "searxng-1", filters,
            )!!
            val collapsed = PendingCandidatePolicy.normalize(
                CandidateUrl(
                    "https://site.example.org/videos/kotlin-coroutine-tutorial",
                    SourceReportedCandidateMetadata(title = "Kotlin Coroutine Tutorial"),
                ),
                "searxng-1", filters, query, PendingCandidateReason.ROOT_REDIRECT_COLLAPSE,
                VerificationSummary("local", EngineOutcome.UNKNOWN, EngineEvidence.NONE, PendingCandidateReason.ROOT_REDIRECT_COLLAPSE),
            )!!
            runtime.calls.single().callback(
                ProviderOutcome.Success(
                    ValidatedProviderPage(emptyList(), null, null, true, listOf(tag, unrelated, collapsed, highMatchVideo, partialVideo))
                )
            )
            val ordered = coordinator.pendingCandidates()
            assertEquals(
                listOf(
                    highMatchVideo.canonicalPageUrl,
                    partialVideo.canonicalPageUrl,
                    tag.canonicalPageUrl,
                    unrelated.canonicalPageUrl,
                    collapsed.canonicalPageUrl,
                ),
                ordered.map { it.canonicalPageUrl },
            )
            assertTrue(ordered.first().cue.keywordMatched)
            assertTrue(ordered.first().cue.hasDurationHint)
            assertTrue(ordered.first().cue.hasThumbnailHint)
            assertTrue(ordered.first().cue.hasVideoUrlHint)
            assertFalse(ordered[3].cue.keywordMatched)
            assertFalse(ordered.first().toString().contains("kotlin"))
            assertFalse(ordered.first().cue.toString().contains("kotlin"))
        } finally {
            coordinator.close()
        }
    }
}
