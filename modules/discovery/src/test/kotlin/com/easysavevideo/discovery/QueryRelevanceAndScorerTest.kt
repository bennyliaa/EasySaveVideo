package com.easysavevideo.discovery

import org.junit.Assert.*
import org.junit.Test

class QueryRelevanceAndScorerTest {
    private val filters = SearchFilters(safeSearch = false)

    @Test fun urlSlugExtractsUtf8PercentEncodedCjkAndHandlesMalformedEscapesSafely() {
        val terms = QueryRelevanceMatcher.parseQueryTerms("海底世界 教程")!!
        val url = "https://video.example.org/videos/%E6%B5%B7%E5%BA%95%E4%B8%96%E7%95%8C-4k.html?utm_source=x"
        assertEquals("videos 海底世界 4k", QueryRelevanceMatcher.extractUrlSlugText(url))
        assertTrue(QueryRelevanceMatcher.scoreUrlSlug(url, terms) > 0)
        assertTrue(QueryRelevanceMatcher.countKeywordHits(null, null, url, terms) > 0)

        // Malformed percent encoding never throws and still yields clean text.
        val malformed = "https://video.example.org/videos/kotlin%ZZtutorial"
        assertTrue(QueryRelevanceMatcher.extractUrlSlugText(malformed).contains("kotlin"))
    }

    @Test fun shortAsciiWholeWordAndCjkBigramPreventAccidentalDriftFalseHits() {
        val goTerms = QueryRelevanceMatcher.parseQueryTerms("go")!!
        assertEquals(0, QueryRelevanceMatcher.countKeywordHits("Logo Design Promo", "Category overview", "https://site.example/logo", goTerms))
        assertEquals(1, QueryRelevanceMatcher.countKeywordHits("Go Language Intro", null, "https://site.example/v", goTerms))

        val cjkTerms = QueryRelevanceMatcher.parseQueryTerms("海底世界")!!
        assertEquals(0, QueryRelevanceMatcher.countKeywordHits("海洋广告", "界外资讯", "https://site.example/ad", cjkTerms))
        assertEquals(0, QueryRelevanceMatcher.countKeywordHits("海洋大促", "春季优惠", "https://site.example/ad", cjkTerms))
        assertTrue(QueryRelevanceMatcher.countKeywordHits("神秘海底纪录", null, "https://site.example/v", cjkTerms) > 0)
    }

    @Test fun compactMatchingAndContextCountingCatchPunctuationAndMetadataCuesWithoutShortFalseHits() {
        val spiderTerms = QueryRelevanceMatcher.parseQueryTerms("spiderman")!!
        assertTrue(QueryRelevanceMatcher.countKeywordHits("Spider-Man: No Way Home", null, "https://site.example/v/1", spiderTerms) > 0)
        assertTrue(QueryRelevanceMatcher.scoreTitle("Spider-Man: No Way Home", spiderTerms) > 0)

        val tomTerms = QueryRelevanceMatcher.parseQueryTerms("猫和老鼠")!!
        assertTrue(QueryRelevanceMatcher.countKeywordHits("经典动画：猫·和·老鼠", null, "https://site.example/v/2", tomTerms) > 0)

        val resTerms = QueryRelevanceMatcher.parseQueryTerms("4k风景")!!
        assertTrue(QueryRelevanceMatcher.countKeywordHits("4K 风景 航拍合集", null, "https://site.example/v/3", resTerms) > 0)

        // Extra page/card context matches episodic video pages whose own <title> is generic.
        val animeTerms = QueryRelevanceMatcher.parseQueryTerms("进击的巨人")!!
        assertTrue(
            QueryRelevanceMatcher.countKeywordHitsWithContext(
                titleRaw = "第01集 - 高清播放",
                descriptionRaw = null,
                pageUrl = "https://site.example/play/9911",
                extraTexts = listOf("进击的巨人 最终季", "热血 奇幻 进击的巨人"),
                terms = animeTerms,
            ) > 0,
        )
    }

    @Test fun opaqueIdVideoPageWithGenericOrMissingTitlePassesGroundingAndBackfillsMetadata() {
        val opaqueGeneric = CandidateUrl(
            "https://video.example.org/w/12345",
            SourceReportedCandidateMetadata(
                title = "Ocean Documentary Tutorial",
                reportedDurationMs = 180_000L,
                reportedThumbnailUrl = "https://cdn.example.org/ocean-id.jpg",
            ),
        )
        val opaqueMissing = CandidateUrl(
            "https://video.example.org/w/67890",
            SourceReportedCandidateMetadata(
                title = "Ocean Coral Reef Clip",
                reportedDurationMs = 95_000L,
            ),
        )
        val validator = CandidateValidator { c, _ ->
            if (c.pageUrl == opaqueGeneric.pageUrl) {
                RawVideoResult(
                    pageUrl = c.pageUrl,
                    videoConfirmed = true,
                    title = "Video",
                    description = null,
                    validationLevel = ValidationLevel.STATIC_DOM,
                    validationConfidence = 80,
                )
            } else {
                RawVideoResult(
                    pageUrl = c.pageUrl,
                    videoConfirmed = true,
                    title = null,
                    description = null,
                    validationLevel = ValidationLevel.STATIC_METADATA,
                    validationConfidence = 82,
                )
            }
        }
        val page = ValidationPipeline(validator, clock = FakeClock(), retainFailedValidationCandidates = true)
            .validate(
                "searxng-1",
                ProviderPage(candidates = listOf(opaqueGeneric, opaqueMissing), exhausted = true),
                filters,
                operation(),
                query = "ocean tutorial",
            )
        assertEquals(2, page.results.size)
        assertTrue(page.pendingCandidates.isEmpty())
        val byUrl = page.results.associateBy { it.canonicalPageUrl }
        assertEquals("Ocean Documentary Tutorial", byUrl.getValue(opaqueGeneric.pageUrl).title)
        assertEquals(180_000L, byUrl.getValue(opaqueGeneric.pageUrl).durationMs)
        assertEquals("https://cdn.example.org/ocean-id.jpg", byUrl.getValue(opaqueGeneric.pageUrl).thumbnailUrl)
        assertEquals("Ocean Coral Reef Clip", byUrl.getValue(opaqueMissing.pageUrl).title)
        assertEquals(95_000L, byUrl.getValue(opaqueMissing.pageUrl).durationMs)

        // Generic title WITH unrelated substantive description still counts as keyword drift.
        val genericTitleUnrelatedDesc = CandidateUrl(
            "https://blog.example.org/w/999",
            SourceReportedCandidateMetadata(title = "Ocean Tutorial"),
        )
        val driftValidator = CandidateValidator { c, _ ->
            RawVideoResult(
                pageUrl = c.pageUrl,
                videoConfirmed = true,
                title = "Player",
                description = "Seasonal furniture clearance discount",
                validationLevel = ValidationLevel.STATIC_DOM,
                validationConfidence = 80,
            )
        }
        val driftPage = ValidationPipeline(driftValidator, clock = FakeClock(), retainFailedValidationCandidates = true)
            .validate(
                "searxng-1",
                ProviderPage(candidates = listOf(genericTitleUnrelatedDesc), exhausted = true),
                filters,
                operation(),
                query = "ocean tutorial",
            )
        assertTrue(driftPage.results.isEmpty())
        assertEquals(PendingCandidateReason.KEYWORD_DRIFT_ZERO_HIT, driftPage.pendingCandidates.single().reason)
    }

    @Test fun browseModeAndPunctuationOnlyQueryNeverFalseRejectVerifiedPages() {
        val candidate = CandidateUrl(
            "https://site.example.org/watch/123",
            SourceReportedCandidateMetadata(title = "Random Video"),
        )
        val validator = CandidateValidator { c, _ ->
            RawVideoResult(
                pageUrl = c.pageUrl,
                videoConfirmed = true,
                title = "Unrelated Title",
                description = "Anything",
                validationLevel = ValidationLevel.STATIC_DOM,
                validationConfidence = 80,
            )
        }
        val pipeline = ValidationPipeline(validator, clock = FakeClock(), retainFailedValidationCandidates = true)
        for (query in listOf("", "   ", "!!! ???")) {
            val page = pipeline.validate("searxng-1", ProviderPage(candidates = listOf(candidate)), filters, operation(), query)
            assertEquals("Query '$query' must not trigger keyword drift", 1, page.results.size)
            assertTrue(page.pendingCandidates.isEmpty())
        }
    }

    @Test fun rootCollapseDoesNotTriggerOnInitialRootOrVideoQueryRedirects() {
        assertFalse(CandidateRelevanceScorer.isRootRedirectCollapse("https://site.example/", "https://site.example/"))
        assertFalse(CandidateRelevanceScorer.isRootRedirectCollapse("https://site.example/videos/1", "https://site.example/?v=123"))
        assertFalse(CandidateRelevanceScorer.isRootRedirectCollapse("https://site.example/videos/1", "https://site.example/watch?v=123"))
        assertTrue(CandidateRelevanceScorer.isRootRedirectCollapse("https://site.example/videos/1", "https://site.example/"))
        assertTrue(CandidateRelevanceScorer.isRootRedirectCollapse("https://site.example/videos/1", "https://site.example/home"))
        assertTrue(CandidateRelevanceScorer.isRootRedirectCollapse("https://site.example/videos/1", "https://site.example/index.html"))
        assertTrue(CandidateRelevanceScorer.isRootRedirectCollapse("https://site.example/videos/1", "https://site.example/login?next=/videos/1"))
    }

    @Test fun cjkDriftAndOverloadWithExplicitQueryFilterOutPromoVideo() {
        val candidate = CandidateUrl(
            "https://blog.example.org/post/42",
            SourceReportedCandidateMetadata(title = "海底世界 4K 教程"),
        )
        val validator = CandidateValidator { c, _ ->
            RawVideoResult(
                pageUrl = c.pageUrl,
                videoConfirmed = true,
                title = "春季家电促销短片",
                description = "全场满减优惠活动",
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = 85,
            )
        }
        val page = ValidationPipeline(validator, clock = FakeClock(), retainFailedValidationCandidates = true)
            .validate("searxng-1", ProviderPage(candidates = listOf(candidate)), filters, operation(), query = "海底世界 教程")
        assertTrue(page.results.isEmpty())
        val pending = page.pendingCandidates.single()
        assertEquals(PendingCandidateReason.KEYWORD_DRIFT_ZERO_HIT, pending.reason)
        assertEquals(EngineOutcome.UNKNOWN, pending.verification?.outcome)
        assertEquals(EngineEvidence.NONE, pending.verification?.evidence)
    }

    @Test fun reportedDurationNeverBypassesIncludeUnknownDurationFalseAndNeverPromotesUnverified() {
        val candidate = CandidateUrl(
            "https://video.example.org/watch/test",
            SourceReportedCandidateMetadata(
                title = "Reported Title",
                reportedDurationMs = 90_000L,
                reportedThumbnailUrl = "https://cdn.example.org/thumb.jpg",
            ),
        )
        val staticDomMissingDuration = CandidateValidator { c, _ ->
            RawVideoResult(
                pageUrl = c.pageUrl,
                videoConfirmed = true,
                title = "Valid Page Title",
                durationMs = null,
                validationLevel = ValidationLevel.STATIC_DOM,
                validationConfidence = 80,
            )
        }
        val excluded = ValidationPipeline(staticDomMissingDuration, clock = FakeClock(), retainFailedValidationCandidates = true)
            .validate("searxng-1", ProviderPage(candidates = listOf(candidate)), filters.copy(includeUnknownDuration = false), operation())
        assertTrue(excluded.results.isEmpty())
        assertTrue(excluded.pendingCandidates.isEmpty())

        val unconfirmed = CandidateValidator { c, _ ->
            RawVideoResult(pageUrl = c.pageUrl, videoConfirmed = false, validationLevel = ValidationLevel.STATIC_DOM)
        }
        val stillPending = ValidationPipeline(unconfirmed, clock = FakeClock(), retainFailedValidationCandidates = true)
            .validate("searxng-1", ProviderPage(candidates = listOf(candidate)), filters, operation())
        assertTrue(stillPending.results.isEmpty())
        assertEquals(PendingCandidateReason.NO_STATIC_EVIDENCE, stillPending.pendingCandidates.single().reason)
    }

    @Test fun negativeUrlSignalsDemoteMildlyWithoutDroppingAndInterleaveEnginesInSameBucket() {
        val pdfDoc = CandidateUrl(
            "https://example.org/docs/ocean.pdf",
            SourceReportedCandidateMetadata(title = "Ocean Guide", reportedEngines = setOf("duckduckgo")),
        )
        val tagPage = CandidateUrl(
            "https://example.org/tag/ocean",
            SourceReportedCandidateMetadata(title = "Ocean Tag", reportedEngines = setOf("bing")),
        )
        val vidEngineA1 = CandidateUrl(
            "https://a1.example.org/watch/ocean-1",
            SourceReportedCandidateMetadata(
                title = "Ocean Clip 1",
                reportedDurationMs = 60_000L,
                reportedEngines = setOf("peertube"),
            ),
        )
        val vidEngineA2 = CandidateUrl(
            "https://a2.example.org/watch/ocean-2",
            SourceReportedCandidateMetadata(
                title = "Ocean Clip 2",
                reportedDurationMs = 60_000L,
                reportedEngines = setOf("peertube"),
            ),
        )
        val vidEngineB = CandidateUrl(
            "https://b1.example.org/video/ocean-3",
            SourceReportedCandidateMetadata(
                title = "Ocean Clip 3",
                reportedDurationMs = 60_000L,
                reportedEngines = setOf("vimeo"),
            ),
        )
        val ordered = CandidateRelevanceScorer.orderForValidation(
            listOf(pdfDoc, tagPage, vidEngineA1, vidEngineA2, vidEngineB),
            query = "ocean",
        )
        assertEquals(vidEngineA1.pageUrl, ordered[0].pageUrl)
        assertEquals(vidEngineB.pageUrl, ordered[1].pageUrl)
        assertEquals(vidEngineA2.pageUrl, ordered[2].pageUrl)
        // Mildly demoted non-video items remain in queue at the tail rather than being dropped.
        assertEquals(setOf(tagPage.pageUrl, pdfDoc.pageUrl), ordered.drop(3).map { it.pageUrl }.toSet())
    }

    @Test fun explicitVerifyPendingPropagatesGroundingRejectionToPendingAndSummaryFence() {
        val clock = FakeClock()
        val timer = FakeTimer(clock)
        val store = InMemoryDiscoveryStore()
        val candidate = CandidateUrl(
            "https://site.example.org/videos/kotlin-lesson-1",
            SourceReportedCandidateMetadata(title = "Kotlin Lesson 1"),
        )
        val provider = object : VideoSearchProvider {
            override val descriptor = ProviderDescriptor("searxng-1", "1", progressScope = ProviderProgressScope.SESSION)
            override fun search(request: SearchRequest, operation: DiscoveryOperation): ProviderPage =
                ProviderPage(candidates = listOf(candidate), exhausted = true)
        }
        val validator = object : CandidateValidator {
            override fun validate(candidate: CandidateUrl, operation: DiscoveryOperation): RawVideoResult? = null
            override fun validateEvidence(candidate: CandidateUrl, operation: DiscoveryOperation) = CandidateValidation(
                RawVideoResult(
                    pageUrl = candidate.pageUrl,
                    resolvedPageUrl = "https://site.example.org/",
                    videoConfirmed = true,
                    title = "Portal Home",
                    validationLevel = ValidationLevel.STATIC_DOM,
                    validationConfidence = 80,
                ),
                VerificationSummary("android-local", EngineOutcome.PAGE_EVIDENCE, EngineEvidence.HTML_VIDEO),
            )
        }
        val pipelineNoInitialValidator = ValidationPipeline(null, clock = clock, retainUnvalidatedCandidates = true)
        val pipelineWithValidator = ValidationPipeline(validator, clock = clock, retainFailedValidationCandidates = true)
        val runtime = object : ProviderRuntime {
            override fun execute(
                provider: VideoSearchProvider,
                request: SearchRequest,
                operation: DiscoveryOperation,
                callback: (ProviderOutcome) -> Unit,
            ): CancellationHandle {
                val rawPage = provider.search(request, operation)
                val validated = if (request.progress == null && rawPage.candidates.single().sourceReported != null &&
                    operation.context.operationId.endsWith("-1")
                ) {
                    pipelineNoInitialValidator.validateTrusted(provider, request, null, rawPage, operation)
                } else {
                    pipelineWithValidator.validateTrusted(provider, request, null, rawPage, operation)
                }
                callback(ProviderOutcome.Success(validated))
                return CancellationHandle {}
            }
        }
        val coordinator = VideoDiscoveryCoordinator(ProviderRegistry(listOf(provider)), runtime, store, timer, clock)
        try {
            coordinator.setVisibility(true, true)
            val stamp = coordinator.start("s-verify", SearchProfile("p-verify", "kotlin lesson", filters = filters))
            val pending = coordinator.pendingCandidates().single()
            assertNull(pending.verification)
            assertTrue(coordinator.verifyPending(stamp, pending.candidateId))
            val updated = coordinator.pendingCandidates().single()
            assertEquals(PendingCandidateReason.ROOT_REDIRECT_COLLAPSE, updated.reason)
            assertEquals(EngineOutcome.UNKNOWN, updated.verification?.outcome)
            assertEquals(EngineEvidence.NONE, updated.verification?.evidence)
            assertEquals(PendingCandidateReason.ROOT_REDIRECT_COLLAPSE, coordinator.verificationSummary()?.reason)
            assertEquals(EngineOutcome.UNKNOWN, coordinator.verificationSummary()?.outcome)
            assertEquals(0, coordinator.status().availableCount)
        } finally {
            coordinator.close()
        }
    }
}
