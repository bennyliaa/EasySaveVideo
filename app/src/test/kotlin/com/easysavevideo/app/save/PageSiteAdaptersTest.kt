package com.easysavevideo.app.save

import com.easysavevideo.app.browser.ObservedMediaCue
import com.easysavevideo.core.model.TaskMethod
import org.junit.Assert.*
import org.junit.Test

class PageSiteAdaptersTest {
    @Test fun durationParserHandlesIsoAndNumericWithoutOverflow() {
        assertEquals(5_430_000L, parseIsoOrNumericDurationMillis("PT1H30M30S"))
        assertEquals(312_500L, parseIsoOrNumericDurationMillis("PT5M12.5S"))
        assertEquals(86_445_000L, parseIsoOrNumericDurationMillis("P1DT45S"))
        assertEquals(90_500L, parseIsoOrNumericDurationMillis("90.5"))
        assertNull(parseIsoOrNumericDurationMillis(null))
        assertNull(parseIsoOrNumericDurationMillis(""))
        assertNull(parseIsoOrNumericDurationMillis("PT0S"))
        assertNull(parseIsoOrNumericDurationMillis("-5"))
        assertNull(parseIsoOrNumericDurationMillis("invalid"))
        assertNull(parseIsoOrNumericDurationMillis("P999999D"))
    }

    @Test fun jsonLdAdapterExtractsMediaAndRejectsEmbedPagesAndDrm() {
        val adapter = JsonLdVideoSiteAdapter()
        val pageUrl = "https://video.example.invalid/watch/123"
        assertTrue(adapter.supports(pageUrl))
        assertFalse(adapter.supports("http://video.example.invalid/watch/123"))

        val snapshot = PageDetectionSnapshot(
            pageUrl = pageUrl,
            domItems = listOf(
                PageDomVideoSnapshot("blob:https://video.example.invalid/1", width = 1280, height = 720, expectedAudio = true, isBlob = true),
            ),
            jsonLdItems = listOf(
                PageJsonLdVideoItem(contentUrl = "https://cdn.example.invalid/hls/master.m3u8", encodingFormat = "application/vnd.apple.mpegurl", durationMillis = 60_000L),
                PageJsonLdVideoItem(contentUrl = "https://cdn.example.invalid/media/video.mp4", encodingFormat = "video/mp4", width = 1920, height = 1080),
                PageJsonLdVideoItem(contentUrl = "https://cdn.example.invalid/media/clip.webm", encodingFormat = "video/webm"),
                // HTML embed page or non-media page URL should not be emitted.
                PageJsonLdVideoItem(contentUrl = null, embedUrl = "https://video.example.invalid/embed/123"),
                PageJsonLdVideoItem(contentUrl = "https://video.example.invalid/watch/123", encodingFormat = "text/html"),
                // Private/localhost URL must be rejected.
                PageJsonLdVideoItem(contentUrl = "https://127.0.0.1/media.mp4", encodingFormat = "video/mp4"),
            ),
        )
        val candidates = adapter.enrich(snapshot)
        assertEquals(3, candidates.size)
        assertEquals(TaskMethod.STREAM, candidates[0].method)
        assertTrue(candidates[0].supported)
        assertEquals(1280, candidates[0].width)
        assertEquals(60_000L, candidates[0].durationMillis)
        assertTrue(candidates[0].expectedAudio)

        assertEquals(TaskMethod.DIRECT, candidates[1].method)
        assertTrue(candidates[1].supported)
        assertEquals(1920, candidates[1].width)

        assertEquals(TaskMethod.DIRECT, candidates[2].method)
        assertFalse(candidates[2].supported)

        // Never bypass DRM.
        val drmSnapshot = snapshot.copy(
            domItems = listOf(PageDomVideoSnapshot("blob:https://video.example.invalid/1", protected = true, isBlob = true)),
        )
        assertTrue(adapter.enrich(drmSnapshot).isEmpty())
    }

    @Test fun peerTubeAdapterPrefersMasterHlsAndWebseedWithoutDrmBypass() {
        val adapter = PeerTubeSiteAdapter()
        val pageUrl = "https://tube.example.invalid/w/abc123"
        assertTrue(adapter.supports(pageUrl))
        assertTrue(adapter.supports("https://tube.example.invalid/videos/watch/uuid-1"))
        assertFalse(adapter.supports("https://tube.example.invalid/about"))

        val snapshot = PageDetectionSnapshot(
            pageUrl = pageUrl,
            domItems = listOf(PageDomVideoSnapshot("blob:https://tube.example.invalid/x", width = 1920, height = 1080, expectedAudio = true, isBlob = true)),
            observedCues = listOf(
                ObservedMediaCue("https://tube.example.invalid/static/streaming-playlists/hls/abc/360-fragmented.m3u8", TaskMethod.STREAM, "application/vnd.apple.mpegurl", 1L),
                ObservedMediaCue("https://tube.example.invalid/static/streaming-playlists/hls/abc/master.m3u8", TaskMethod.STREAM, "application/vnd.apple.mpegurl", 2L),
                ObservedMediaCue("https://tube.example.invalid/static/webseed/abc-1080.mp4", TaskMethod.DIRECT, "video/mp4", 3L),
            ),
        )
        val enriched = adapter.enrich(snapshot)
        assertEquals(3, enriched.size)
        val master = enriched.first { it.url.endsWith("master.m3u8") }
        val frag = enriched.first { it.url.endsWith("360-fragmented.m3u8") }
        val mp4 = enriched.first { it.url.endsWith("1080.mp4") }
        assertTrue(master.priorityBoost > mp4.priorityBoost)
        assertTrue(mp4.priorityBoost > frag.priorityBoost)

        val drm = snapshot.copy(domItems = listOf(PageDomVideoSnapshot("blob:https://tube.example.invalid/x", protected = true, isBlob = true)))
        assertTrue(adapter.enrich(drm).isEmpty())
    }

    @Test fun archiveOrgAdapterPrefersFullMp4OverLowResDerivative() {
        val adapter = ArchiveOrgSiteAdapter()
        val pageUrl = "https://archive.org/details/sample_item"
        assertTrue(adapter.supports(pageUrl))
        assertTrue(adapter.supports("https://archive.org/embed/sample_item"))
        assertFalse(adapter.supports("https://example.invalid/details/sample_item"))

        val snapshot = PageDetectionSnapshot(
            pageUrl = pageUrl,
            domItems = listOf(PageDomVideoSnapshot("https://ia800100.us.archive.org/download/sample/video_512kb.mp4", width = 640, height = 360)),
            observedCues = listOf(
                ObservedMediaCue("https://ia800100.us.archive.org/download/sample/video_512kb.mp4", TaskMethod.DIRECT, "video/mp4", 1L),
                ObservedMediaCue("https://ia800100.us.archive.org/download/sample/video.mp4", TaskMethod.DIRECT, "video/mp4", 2L),
            ),
        )
        val enriched = adapter.enrich(snapshot)
        assertEquals(2, enriched.size)
        val low = enriched.first { it.url.endsWith("_512kb.mp4") }
        val full = enriched.first { it.url.endsWith("/video.mp4") }
        assertTrue(full.priorityBoost > low.priorityBoost)
        assertTrue(full.supported)
    }
}
