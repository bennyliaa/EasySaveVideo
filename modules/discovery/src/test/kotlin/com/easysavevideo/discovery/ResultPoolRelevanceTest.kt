package com.easysavevideo.discovery

import com.easysavevideo.core.model.RepeatPolicy
import org.junit.Assert.*
import org.junit.Test

class ResultPoolRelevanceTest {
    private val pool = ResultPool()
    private val stamp = SessionStamp("rel-session", 1)

    private fun result(
        id: String,
        title: String? = null,
        description: String? = null,
        namespace: String = "ns-a",
        provider: String = "p1",
        thumb: String? = null,
        durationMs: Long? = null,
        validationLevel: ValidationLevel = ValidationLevel.UNVERIFIED,
        validationConfidence: Int = 0,
        rights: ResultRights = ResultRights(),
    ): VideoSearchResult = ResultNormalizer.normalize(
        RawVideoResult(
            pageUrl = "https://video.example/$namespace/$id",
            videoConfirmed = true,
            title = title,
            sourceName = namespace,
            sourceNamespace = namespace,
            sourceVideoId = id,
            thumbnailUrl = thumb,
            durationMs = durationMs,
            description = description,
            rights = rights,
            validationLevel = validationLevel,
            validationConfidence = validationConfidence,
        ),
        provider,
    )!!

    @Test fun mergeRetainsHigherValidationAndMergesMetadataRespectingRightsGuard() {
        val low = result(
            "1",
            title = null,
            description = "Short",
            provider = "p1",
            thumb = null,
            durationMs = null,
            validationLevel = ValidationLevel.SOURCE_REPORTED,
            validationConfidence = 50,
        )
        val high = result(
            "1",
            title = "Filled Title",
            description = "Much longer detailed description",
            provider = "p2",
            thumb = "https://img.example/1.jpg",
            durationMs = 45_000L,
            validationLevel = ValidationLevel.STATIC_METADATA,
            validationConfidence = 95,
        )
        val mergedForward = pool.admit(PoolState(), listOf(low, high), 1L).state.entries.single().result
        val mergedReverse = pool.admit(PoolState(), listOf(high, low), 1L).state.entries.single().result
        for (merged in listOf(mergedForward, mergedReverse)) {
            assertEquals("Filled Title", merged.title)
            assertEquals("https://img.example/1.jpg", merged.thumbnailUrl)
            assertEquals(45_000L, merged.durationMs)
            assertEquals("Much longer detailed description", merged.description)
            assertEquals(ValidationLevel.STATIC_METADATA, merged.validationLevel)
            assertEquals(95, merged.validationConfidence)
            assertEquals(setOf("p1", "p2"), merged.provenance)
        }
    }

    @Test fun relevanceRanksExactAndTokenTitleHitsOverDescriptionAndUnrelatedResults() {
        val unrelatedRich = result(
            "unrelated",
            title = "Mountain Hiking",
            description = "Nature walk",
            thumb = "https://img.example/u.jpg",
            durationMs = 120_000L,
            validationLevel = ValidationLevel.DYNAMIC_XHR,
            validationConfidence = 99,
        )
        val descOnly = result(
            "desc",
            title = "Wildlife Clips",
            description = "Deep ocean documentary with coral",
        )
        val partialTitle = result(
            "partial",
            title = "Ocean Waves",
        )
        val phraseTitle = result(
            "phrase",
            title = "Amazing Ocean Documentary 4K",
        )
        val exactTitle = result(
            "exact",
            title = "  ＯＣＥＡＮ  Documentary ",
        )

        val state = pool.admit(
            PoolState(),
            listOf(unrelatedRich, descOnly, partialTitle, phraseTitle, exactTitle),
            1L,
        ).state
        val ordered = pool.available(state, RepeatPolicy.SHOW_ALL, ResultSort.RELEVANCE, "ocean documentary") { null }
            .map { it.result.sourceVideoId }
        assertEquals(listOf("exact", "phrase", "partial", "desc", "unrelated"), ordered)
        // Reversing entry list order must produce identical deterministic output.
        val reversedOrdered = pool.available(
            state.copy(entries = state.entries.reversed()),
            RepeatPolicy.SHOW_ALL,
            ResultSort.RELEVANCE,
            "ocean documentary",
        ) { null }.map { it.result.sourceVideoId }
        assertEquals(ordered, reversedOrdered)
    }

    @Test fun relevanceSupportsCjkAndMixedCjkAsciiTokens() {
        val unrelated = result("0", title = "汽车评测")
        val partial = result("1", title = "世界旅游指南")
        val cjkDesc = result("2", title = "自然纪录片", description = "探索神秘的海底世界")
        val cjkExact = result("3", title = "海底世界 4K")

        val state = pool.admit(PoolState(), listOf(unrelated, partial, cjkDesc, cjkExact), 1L).state
        val ordered = pool.available(state, RepeatPolicy.SHOW_ALL, ResultSort.RELEVANCE, "海底世界 4k") { null }
            .map { it.result.sourceVideoId }
        assertEquals(listOf("3", "1", "2", "0"), ordered)
    }

    @Test fun provenanceAndMetadataCompletenessBreakTiesWithinMatchTier() {
        val bare = result("bare", title = "Space Shuttle", namespace = "ns-a", provider = "p1")
        val complete = result(
            "complete",
            title = "Space Shuttle",
            namespace = "ns-a",
            provider = "p1",
            thumb = "https://img.example/s.jpg",
            durationMs = 30_000L,
            validationLevel = ValidationLevel.STATIC_METADATA,
            validationConfidence = 95,
        )
        val multiSource = result("multi", title = "Space Shuttle", namespace = "ns-a", provider = "p1")
        val multiDup = result("multi", title = "Space Shuttle", namespace = "ns-a", provider = "p2")

        val state = pool.admit(PoolState(), listOf(bare, complete, multiSource, multiDup), 1L).state
        val ordered = pool.available(state, RepeatPolicy.SHOW_ALL, ResultSort.RELEVANCE, "space shuttle") { null }
            .map { it.result.sourceVideoId }
        assertEquals("bare", ordered.last())
        assertTrue(ordered.indexOf("complete") < ordered.indexOf("bare"))
        assertTrue(ordered.indexOf("multi") < ordered.indexOf("bare"))
    }

    @Test fun sourceDiversityInterleavesEqualRelevanceBucketsWhilePreferNewHistoryStillWins() {
        val yt1 = result("y1", title = "Coral Reef", namespace = "youtube")
        val yt2 = result("y2", title = "Coral Reef", namespace = "youtube")
        val yt3 = result("y3", title = "Coral Reef", namespace = "youtube")
        val pt1 = result("p1", title = "Coral Reef", namespace = "peertube")
        val pt2 = result("p2", title = "Coral Reef", namespace = "peertube")
        val archiveHigher = result("a1", title = "Coral Reef Documentary", namespace = "archive-org")

        val state = pool.admit(PoolState(), listOf(yt1, yt2, yt3, pt1, pt2, archiveHigher), 1L).state
        val ordered = pool.available(state, RepeatPolicy.SHOW_ALL, ResultSort.RELEVANCE, "coral reef") { null }
            .map { it.result.sourceVideoId }
        assertEquals(listOf("y1", "p1", "y2", "p2", "y3", "a1"), ordered)

        // SeenHistoryPolicy.priority strictly outranks relevance score.
        val shown = mapOf(yt1.fingerprint to SeenRecord("p", yt1.fingerprint, 1L, shownAt = 10L))
        val preferNew = pool.available(state, RepeatPolicy.PREFER_NEW, ResultSort.RELEVANCE, "coral reef", shown::get)
            .map { it.result.sourceVideoId }
        assertEquals("y1", preferNew.last())
    }

    @Test fun coordinatorPagePassesQueryToRelevanceMaterialization() {
        val clock = FakeClock()
        val timer = FakeTimer(clock)
        val runtime = FakeRuntime()
        val store = InMemoryDiscoveryStore()
        val registry = ProviderRegistry(listOf(StubProvider(ProviderDescriptor("p1", "1"))))
        val coordinator = VideoDiscoveryCoordinator(registry, runtime, store, timer, clock)
        try {
            coordinator.setVisibility(true, true)
            coordinator.start("s1", SearchProfile("prof", "ocean whale"))
            val weak = result("1", title = "Forest")
            val strong = result("2", title = "Ocean Whale")
            runtime.calls[0].callback(
                ProviderOutcome.Success(ValidatedProviderPage(listOf(weak, strong), null, null, true))
            )
            val page = coordinator.page(0)!!
            assertEquals(listOf(strong.resultId, weak.resultId), page.orderedResultIds)
        } finally {
            coordinator.close()
        }
    }
}
