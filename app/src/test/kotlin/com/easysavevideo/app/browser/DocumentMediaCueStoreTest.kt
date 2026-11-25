package com.easysavevideo.app.browser

import com.easysavevideo.core.model.TaskMethod
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DocumentMediaCueStoreTest {
    @Test fun classifiesStreamAndDirectFormatsAndPreservesSignedQueryBytes() {
        var now = 1_000L
        val store = DocumentMediaCueStore { now }

        val hlsUrl = "https://cdn.example.invalid/hls/master.m3u8?token=A%2FB&exp=9999"
        val mp4Url = "https://cdn.example.invalid/media/video.mp4?sig=x%3Dy"
        val movUrl = "https://cdn.example.invalid/media/clip.mov"
        val webmUrl = "https://cdn.example.invalid/media/clip.webm"

        val hls = store.record("tab-1", 1L, 2L, hlsUrl)
        now = 2_000L
        val mp4 = store.record("tab-1", 1L, 2L, mp4Url)
        val mov = store.record("tab-1", 1L, 2L, movUrl)
        val webm = store.record("tab-1", 1L, 2L, webmUrl)

        assertNotNull(hls)
        assertEquals(hlsUrl, hls!!.url)
        assertEquals(TaskMethod.STREAM, hls.method)
        assertEquals("application/vnd.apple.mpegurl", hls.mimeHint)
        assertEquals(1_000L, hls.observedAtMillis)
        assertEquals("ObservedMediaCue([redacted])", hls.toString())

        assertEquals(TaskMethod.DIRECT, mp4!!.method)
        assertEquals("video/mp4", mp4.mimeHint)
        assertEquals(mp4Url, mp4.url)

        assertEquals(TaskMethod.DIRECT, mov!!.method)
        assertEquals("video/quicktime", mov.mimeHint)

        assertEquals(TaskMethod.DIRECT, webm!!.method)
        assertEquals("video/webm", webm.mimeHint)

        assertEquals(4, store.cues("tab-1", 1L, 2L).size)
    }

    @Test fun ignoresSegmentsNonMediaAndUnsafeOrNonPublicUrls() {
        val store = DocumentMediaCueStore { 500L }
        val rejected = listOf(
            "http://cdn.example.invalid/video.mp4",
            "blob:https://cdn.example.invalid/1234",
            "data:video/mp4;base64,AAAA",
            "file:///sdcard/video.mp4",
            "https://user:pass@cdn.example.invalid/video.mp4",
            "https://cdn.example.invalid/video.mp4#frag",
            "https://localhost/video.mp4",
            "https://sub.localhost/video.m3u8",
            "https://host.local/video.mp4",
            "https://host.internal/video.m3u8",
            "https://127.0.0.1/video.mp4",
            "https://10.0.0.1/video.m3u8",
            "https://172.16.5.4/video.mp4",
            "https://192.168.1.10/video.mp4",
            "https://169.254.169.254/latest.m3u8",
            "https://[::1]/video.mp4",
            "https://[fd00::1]/video.m3u8",
            "https://cdn.example.invalid/seg001.ts",
            "https://cdn.example.invalid/chunk.m4s",
            "https://cdn.example.invalid/manifest.mpd",
            "https://cdn.example.invalid/thumb.jpg",
            "https://cdn.example.invalid/player.js",
            "https://cdn.example.invalid/watch",
        )
        rejected.forEach { url ->
            assertNull(url, store.record("tab-1", 1L, 1L, url))
        }
        assertTrue(store.cues("tab-1", 1L, 1L).isEmpty())
    }

    @Test fun excludesObviousAdAnalyticsAndPixelUrlsWithoutBlockingLegitimateCdnPaths() {
        val store = DocumentMediaCueStore { 500L }
        val adOrAnalytics = listOf(
            "https://pubads.g.doubleclick.net/gampad/ads.m3u8",
            "https://pagead2.googlesyndication.com/creative/video.mp4",
            "https://ads.example.invalid/preroll.mp4",
            "https://adserver.example.invalid/slot.m3u8",
            "https://analytics.example.invalid/beacon.mp4",
            "https://pixel.example.invalid/track.mp4",
            "https://cdn.example.invalid/ads/spot.mp4",
            "https://cdn.example.invalid/vast/preroll.m3u8",
            "https://cdn.example.invalid/player/clip.mp4?ad_type=preroll",
            "https://cdn.example.invalid/player/clip.mp4?is_ad=1",
            "https://cdn.example.invalid/player/clip.mp4?type=vast",
        )
        adOrAnalytics.forEach { url ->
            assertNull(url, store.record("tab-1", 1L, 1L, url))
        }
        assertTrue(store.cues("tab-1", 1L, 1L).isEmpty())

        // Legitimate words containing "ad" (e.g. adelaide, upload, download, header) remain admitted.
        val valid = listOf(
            "https://cdn.example.invalid/adelaide/master.m3u8?token=ok",
            "https://cdn.example.invalid/upload/download/clip.mp4?expires=999",
        )
        valid.forEach { url ->
            assertNotNull(url, store.record("tab-1", 1L, 1L, url))
        }
        assertEquals(2, store.cues("tab-1", 1L, 1L).size)
    }

    @Test fun deduplicatesAndEnforcesThirtyTwoCueBoundPerDocument() {
        val store = DocumentMediaCueStore { 1L }
        repeat(40) { idx ->
            val url = "https://cdn.example.invalid/stream-$idx.m3u8"
            val result = store.record("tab-1", 1L, 1L, url)
            if (idx < 32) assertNotNull(result) else assertNull(result)
        }
        // Duplicate of an already captured cue returns the cue without exceeding 32.
        assertNotNull(store.record("tab-1", 1L, 1L, "https://cdn.example.invalid/stream-0.m3u8"))
        assertEquals(32, store.cues("tab-1", 1L, 1L).size)
    }

    @Test fun isolatesKeysPromotesLoadingRevisionAndClearsOnLifecycleEvents() {
        val store = DocumentMediaCueStore { 10L }
        store.record("tab-1", 1L, 1L, "https://cdn.example.invalid/loading.m3u8")
        store.record("tab-2", 1L, 1L, "https://cdn.example.invalid/priv.m3u8", privateMode = true)

        assertTrue(store.cues("tab-1", 2L, 1L).isEmpty())
        assertTrue(store.cues("tab-1", 1L, 2L).isEmpty())

        // Promoting loading revision 1 -> 2 transfers cues and handles concurrent late write to rev 1.
        store.promoteRevision("tab-1", 1L, fromRevision = 1L, toRevision = 2L)
        store.record("tab-1", 1L, 1L, "https://cdn.example.invalid/late-loading.mp4")
        assertTrue(store.cues("tab-1", 1L, 1L).isEmpty())
        assertEquals(2, store.cues("tab-1", 1L, 2L).size)

        // Private mode clear removes tab-2 without clearing ordinary tab-1.
        store.clearPrivate()
        assertTrue(store.cues("tab-2", 1L, 1L).isEmpty())
        assertEquals(2, store.cues("tab-1", 1L, 2L).size)

        store.clearTab("tab-1")
        assertTrue(store.cues("tab-1", 1L, 2L).isEmpty())

        store.record("tab-1", 3L, 1L, "https://cdn.example.invalid/a.mp4")
        store.clearAll()
        assertTrue(store.cues("tab-1", 3L, 1L).isEmpty())
    }

    @Test fun classifiesSemanticAndHeaderHintsWhileFilteringSegmentsAndAssets() {
        val store = DocumentMediaCueStore { 5_000L }

        val hlsSemantic = store.record("tab-s", 1L, 1L, "https://cdn.example.invalid/manifest?format=hls&token=abc")
        val mp4Semantic = store.record("tab-s", 1L, 1L, "https://cdn.example.invalid/videoplayback?mime=video/mp4&id=42")
        val hlsPathSemantic = store.record("tab-s", 1L, 1L, "https://cdn.example.invalid/hls/stream/track")
        val matrixParamConfirmed = store.record("tab-s", 1L, 1L, "https://cdn.example.invalid/play/master.m3u8;jsessionid=1?sig=9")
        val rangeHint = store.record(
            tabId = "tab-s",
            epoch = 1L,
            documentRevision = 1L,
            url = "https://cdn.example.invalid/blob/chunked_media",
            requestHeaders = mapOf("Range" to "bytes=0-1023", "Accept" to "*/*"),
            isMainFrame = false,
        )

        assertEquals(CueConfidence.SEMANTIC_HINT, hlsSemantic?.confidence)
        assertEquals(TaskMethod.STREAM, hlsSemantic?.method)
        assertEquals(CueConfidence.SEMANTIC_HINT, mp4Semantic?.confidence)
        assertEquals(TaskMethod.DIRECT, mp4Semantic?.method)
        assertEquals("video/mp4", mp4Semantic?.mimeHint)
        assertEquals(CueConfidence.SEMANTIC_HINT, hlsPathSemantic?.confidence)
        assertEquals(TaskMethod.STREAM, hlsPathSemantic?.method)
        assertEquals(CueConfidence.CONFIRMED_EXT, matrixParamConfirmed?.confidence)
        assertTrue(matrixParamConfirmed?.masterHint == true)
        assertEquals(CueConfidence.HEADER_HINT, rangeHint?.confidence)
        assertEquals(TaskMethod.DIRECT, rangeHint?.method)

        val rejectedUrls = listOf(
            "https://cdn.example.invalid/seg_001.ts",
            "https://cdn.example.invalid/seg_001.m4s?token=1",
            "https://cdn.example.invalid/init.m4f",
            "https://cdn.example.invalid/audio.aac",
            "https://cdn.example.invalid/subtitles.vtt",
            "https://cdn.example.invalid/subtitles.srt",
            "https://cdn.example.invalid/enc.key",
            "https://cdn.example.invalid/poster.png",
            "https://cdn.example.invalid/player.js",
            "https://cdn.example.invalid/style.css",
            "https://cdn.example.invalid/font.woff2",
            "https://cdn.example.invalid/manifest.mpd",
            "http://cdn.example.invalid/insecure.mp4",
            "https://127.0.0.1/local.mp4",
        )
        for (url in rejectedUrls) {
            assertNull("Expected $url to be rejected", store.record("tab-s", 1L, 1L, url))
        }
        assertNull(
            store.record(
                "tab-s",
                1L,
                1L,
                "https://cdn.example.invalid/watch?format=hls",
                requestHeaders = mapOf("Accept" to "text/html,application/xhtml+xml"),
                isMainFrame = true,
            ),
        )
        assertNull(
            store.record(
                "tab-s",
                1L,
                1L,
                "https://cdn.example.invalid/document/page",
                requestHeaders = mapOf("Range" to "bytes=0-4095", "Accept" to "text/html"),
                isMainFrame = false,
            ),
        )
    }

    @Test fun sanitizesRefererOriginIgnoresSecretsAndUpgradesDuplicateCues() {
        val store = DocumentMediaCueStore { 9_000L }
        val url = "https://cdn.example.invalid/stream/play?id=77"

        val initial = store.record(
            tabId = "tab-r",
            epoch = 1L,
            documentRevision = 1L,
            url = url,
            requestHeaders = mapOf(
                "Range" to "bytes=0-1023",
                "Accept" to "*/*",
                "Cookie" to "sid=supersecret",
                "Authorization" to "Bearer secret-token",
                "Referer" to "https://iframe.example.invalid/embed/player?v=1",
                "Origin" to "https://iframe.example.invalid",
            ),
            isMainFrame = false,
        )
        assertNotNull(initial)
        assertEquals(CueConfidence.HEADER_HINT, initial!!.confidence)
        assertEquals("https://iframe.example.invalid/embed/player?v=1", initial.referer)
        assertEquals("https://iframe.example.invalid", initial.origin)
        assertEquals("ObservedMediaCue([redacted])", initial.toString())

        val upgraded = store.record(
            tabId = "tab-r",
            epoch = 1L,
            documentRevision = 1L,
            url = "https://cdn.example.invalid/media/clip.mp4",
            requestHeaders = mapOf(
                "Referer" to "http://insecure.example.invalid/page",
                "Origin" to "https://valid.example.invalid/unexpected/path",
            ),
            isMainFrame = false,
        )
        assertNull(upgraded!!.referer)
        assertNull(upgraded.origin)

        assertNull(DocumentMediaCueStore.sanitizePublicHttpsReferer("https://10.0.0.1/internal"))
        assertNull(DocumentMediaCueStore.sanitizePublicHttpsReferer("https://a.example.invalid/\r\nX-Inject: 1"))
        assertNull(DocumentMediaCueStore.sanitizePublicHttpsReferer("https://a.example.invalid/" + "x".repeat(2050)))

        store.record(
            tabId = "tab-r",
            epoch = 1L,
            documentRevision = 1L,
            url = url,
            requestHeaders = mapOf("Accept" to "application/vnd.apple.mpegurl"),
            isMainFrame = false,
        )
        val stored = store.cues("tab-r", 1L, 1L).first { it.url == url }
        assertEquals(TaskMethod.STREAM, stored.method)
        assertEquals(CueConfidence.HEADER_HINT, stored.confidence)
        assertEquals("https://iframe.example.invalid/embed/player?v=1", stored.referer)

        assertNull(store.record("tab-r", 1L, 1L, "$url#frag"))
    }

    @Test fun highConfidenceMediaEvictsOldestHeaderHintWhenCueCapacityReached() {
        var now = 100L
        val store = DocumentMediaCueStore { now++ }
        for (i in 0 until 32) {
            assertNotNull(
                store.record(
                    "tab-cap",
                    1L,
                    1L,
                    "https://cdn.example.invalid/chunk/$i",
                    requestHeaders = mapOf("Range" to "bytes=0-1023", "Accept" to "*/*"),
                ),
            )
        }
        assertNull(
            store.record(
                "tab-cap",
                1L,
                1L,
                "https://cdn.example.invalid/chunk/32",
                requestHeaders = mapOf("Range" to "bytes=0-1023", "Accept" to "*/*"),
            ),
        )
        val master = store.record("tab-cap", 1L, 1L, "https://cdn.example.invalid/hls/master.m3u8")
        assertNotNull(master)
        val cues = store.cues("tab-cap", 1L, 1L)
        assertEquals(32, cues.size)
        assertFalse(cues.any { it.url == "https://cdn.example.invalid/chunk/0" })
        assertTrue(cues.any { it.url == "https://cdn.example.invalid/hls/master.m3u8" })
    }

    @Test fun concurrentWritesFromBackgroundThreadsRemainBoundedAndConsistent() {
        val store = DocumentMediaCueStore { 1L }
        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (0 until 80).map { i ->
                pool.submit {
                    store.record("tab-1", 1L, 1L, "https://cdn.example.invalid/v$i.m3u8")
                }
            }
            futures.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(32, store.cues("tab-1", 1L, 1L).size)
    }
}
