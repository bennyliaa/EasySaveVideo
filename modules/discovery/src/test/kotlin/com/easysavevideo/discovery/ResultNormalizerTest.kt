package com.easysavevideo.discovery

import org.junit.Assert.*
import org.junit.Test

class ResultNormalizerTest {
    @Test fun canonicalUrlStripsTrackingParamsAndPreservesVideoIdentityParams() {
        val stripped = ResultNormalizer.canonicalUrl(
            "HTTPS://WWW.EXAMPLE.COM:443/watch?utm_source=x&utm_medium=y&utm_campaign=z&utm_term=a&utm_content=b&utm_custom=c&fbclid=1&gclid=2&spm=3&vd_source=4&si=5&feature=6&ref_src=7&v=dQw4w9WgXcQ&id=99&p=2&list=PL1&t=42s"
        )
        assertEquals("https://www.example.com/watch?v=dQw4w9WgXcQ&id=99&p=2&list=PL1&t=42s", stripped)
        assertEquals(
            "https://example.com/clip",
            ResultNormalizer.canonicalUrl("https://example.com/clip?UTM_SOURCE=UPPER&fbclid=abc"),
        )
        assertEquals(
            "https://example.com/watch?token=x&id=1#part",
            ResultNormalizer.canonicalUrl("https://example.com/watch?token=x&id=1#part"),
        )
    }

    @Test fun youtubeAliasesDeduplicateAcrossHostsAndShareIdentity() {
        val short = ResultNormalizer.normalize(
            RawVideoResult("https://youtu.be/dQw4w9WgXcQ?si=share123&t=10", true, title = "Clip"),
            "searxng-1",
        )!!
        val watch = ResultNormalizer.normalize(
            RawVideoResult("https://www.youtube.com/watch?v=dQw4w9WgXcQ&feature=youtu.be&utm_source=x", true, durationMs = 212_000),
            "searxng-2",
        )!!
        val mobile = ResultNormalizer.normalize(
            RawVideoResult("https://m.youtube.com/watch?v=dQw4w9WgXcQ", true),
            "searxng-3",
        )!!

        assertEquals("youtube", short.sourceNamespace)
        assertEquals("dQw4w9WgXcQ", short.sourceVideoId)
        assertEquals(short.fingerprint, watch.fingerprint)
        assertEquals(short.fingerprint, mobile.fingerprint)
        assertTrue(short.identityAliases.intersect(watch.identityAliases).isNotEmpty())

        val pool = ResultPool()
        val state = pool.admit(PoolState(), listOf(short, watch, mobile), 1_000L).state
        assertEquals(1, state.entries.size)
        val merged = state.entries.single().result
        assertEquals(setOf("searxng-1", "searxng-2", "searxng-3"), merged.provenance)
        assertEquals("Clip", merged.title)
        assertEquals(212_000L, merged.durationMs)
    }

    @Test fun bilibiliAliasesDeduplicateMobileAndDesktopUrlsAndRespectParts() {
        val mobile = ResultNormalizer.normalize(
            RawVideoResult("https://m.bilibili.com/video/BV1xx411c7mD?spm=123&vd_source=abc", true, title = "Bili"),
            "p1",
        )!!
        val desktop = ResultNormalizer.normalize(
            RawVideoResult("https://www.bilibili.com/video/BV1xx411c7mD/?p=1&utm_source=share", true, durationMs = 60_000),
            "p2",
        )!!
        val partTwo = ResultNormalizer.normalize(
            RawVideoResult("https://www.bilibili.com/video/BV1xx411c7mD?p=2", true, title = "Part 2"),
            "p2",
        )!!

        assertEquals("bilibili", mobile.sourceNamespace)
        assertEquals("BV1xx411c7mD", mobile.sourceVideoId)
        assertEquals(mobile.fingerprint, desktop.fingerprint)
        assertNotEquals(mobile.fingerprint, partTwo.fingerprint)

        val state = ResultPool().admit(PoolState(), listOf(mobile, desktop, partTwo), 1_000L).state
        assertEquals(2, state.entries.size)
    }

    @Test fun peerTubeWatchAndShortUrlsDeduplicateAcrossProviderAndL1Verification() {
        val uuidUpper = "9C9DE5E8-0A1E-484A-B099-E80766180A6D"
        val uuidLower = uuidUpper.lowercase()
        val fromUrlShort = ResultNormalizer.normalize(
            RawVideoResult("https://framatube.org/w/$uuidUpper", true, sourceNamespace = "searxng-1"),
            "searxng-1",
        )!!
        val fromUrlWatch = ResultNormalizer.normalize(
            RawVideoResult("https://framatube.org/videos/watch/$uuidLower", true),
            "searxng-2",
        )!!
        val fromProvider = ResultNormalizer.normalize(
            RawVideoResult(
                "https://framatube.org/w/shortBase58Id",
                true,
                sourceNamespace = "peertube",
                sourceVideoId = uuidLower,
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = 95,
            ),
            "peertube",
        )!!

        assertEquals(uuidLower, fromUrlShort.sourceVideoId)
        assertEquals("peertube", fromUrlWatch.sourceNamespace)
        assertEquals(fromUrlShort.fingerprint, fromUrlWatch.fingerprint)
        assertEquals(fromUrlWatch.fingerprint, fromProvider.fingerprint)

        val state = ResultPool().admit(PoolState(), listOf(fromUrlShort, fromUrlWatch, fromProvider), 1_000L).state
        assertEquals(1, state.entries.size)
        val merged = state.entries.single().result
        assertEquals(setOf("searxng-1", "searxng-2", "peertube"), merged.provenance)
        assertEquals(ValidationLevel.STATIC_METADATA, merged.validationLevel)
        assertEquals(95, merged.validationConfidence)

        // Explicit sourceNamespace filter still preserves provider-tagged results.
        assertNotNull(
            ResultNormalizer.normalize(
                RawVideoResult("https://framatube.org/w/$uuidUpper", true, sourceNamespace = "searxng-1"),
                "searxng-1",
                SearchFilters(sourceNamespaces = setOf("searxng-1"), safeSearch = false),
            )
        )
    }

    @Test fun validationLevelAndConfidencePropagateAndOutOfRangeConfidenceRejects() {
        val normalized = ResultNormalizer.normalize(
            RawVideoResult(
                "https://example.org/watch?id=1",
                true,
                validationLevel = ValidationLevel.DYNAMIC_XHR,
                validationConfidence = 88,
            ),
            "p1",
        )!!
        assertEquals(ValidationLevel.DYNAMIC_XHR, normalized.validationLevel)
        assertEquals(88, normalized.validationConfidence)
        assertNull(ResultNormalizer.normalize(RawVideoResult("https://example.org/watch?id=1", true, validationConfidence = -1), "p1"))
        assertNull(ResultNormalizer.normalize(RawVideoResult("https://example.org/watch?id=1", true, validationConfidence = 101), "p1"))
    }

    @Test fun canonicalAssetUrlAndThumbnailUrlPreserveQueryParamsWhilePageUrlStripsTracking() {
        val commonsThumb = "https://thumb.wikimedia.org/wikipedia/commons/thumb/c/c0/A.webm/320px-A.webm.jpg?utm_source=commons.wikimedia.org&utm_campaign=imageinfo"
        assertEquals(commonsThumb, ResultNormalizer.canonicalAssetUrl(commonsThumb))
        assertEquals(
            "https://cdn.example.com/thumb.jpg?token=abc&utm_source=cdn",
            ResultNormalizer.canonicalAssetUrl("HTTPS://CDN.EXAMPLE.COM:443/thumb.jpg?token=abc&utm_source=cdn"),
        )
        assertNull(ResultNormalizer.canonicalAssetUrl("javascript:alert(1)"))
        assertNull(ResultNormalizer.canonicalAssetUrl("https://user@cdn.example.com/thumb.jpg"))

        val normalized = ResultNormalizer.normalize(
            RawVideoResult(
                pageUrl = "https://commons.wikimedia.org/wiki/File:A.webm?utm_source=share&si=xyz",
                videoConfirmed = true,
                thumbnailUrl = commonsThumb,
            ),
            "wikimedia-commons",
        )!!
        assertEquals("https://commons.wikimedia.org/wiki/File:A.webm", normalized.canonicalPageUrl)
        assertEquals(commonsThumb, normalized.thumbnailUrl)
    }
}
