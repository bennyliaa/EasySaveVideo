package com.easysavevideo.app.browser

import com.easysavevideo.app.browser.gecko.GeckoBridgeProtocol
import com.easysavevideo.core.model.TaskMethod
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeckoBridgeAndMediaCueTest {
    @Test
    fun parseNetCueCapturesMediaHeadersAndChallengeSignalsWhileSanitizingUrls() {
        val cue = GeckoBridgeProtocol.parseNetCueFields(
            tabId = 7,
            sessionToken = "tok-1",
            isPrivate = false,
            url = "https://cdn.example.invalid/stream/segment_list",
            documentUrl = "https://video.example.invalid/watch/123",
            isMainFrame = false,
            statusCode = 200,
            referer = "https://video.example.invalid/watch/123?token=abc",
            origin = "https://video.example.invalid",
            range = "bytes=0-1023",
            accept = "*/*",
            contentType = "application/vnd.apple.mpegurl",
            contentLength = "4096",
            isChallengeSubresource = false,
            isChallengeMain = false,
        )
        assertNotNull(cue)
        cue!!
        assertEquals(7, cue.tabId)
        assertEquals("tok-1", cue.sessionToken)
        assertFalse(cue.isPrivate)
        assertFalse(cue.isMainFrame)
        assertEquals(200, cue.statusCode)
        assertEquals("https://video.example.invalid/watch/123?token=abc", cue.referer)
        assertEquals("https://video.example.invalid", cue.origin)
        assertEquals("application/vnd.apple.mpegurl", cue.responseHeaders["Content-Type"])
        assertEquals("bytes=0-1023", cue.requestHeaders["Range"])

        val originWithPath = GeckoBridgeProtocol.parseNetCueFields(
            tabId = 7,
            url = "https://cdn.example.invalid/stream/v.mp4",
            origin = "https://video.example.invalid/unexpected/path",
        )
        assertNull(originWithPath?.origin)

        val challengeCue = GeckoBridgeProtocol.parseNetCueFields(
            tabId = 8,
            isPrivate = true,
            url = "https://challenges.cloudflare.com/turnstile/v0/api.js",
            documentUrl = "https://protected.example.invalid/page",
            isMainFrame = false,
            statusCode = 200,
            referer = "http://127.0.0.1/local",
            origin = "javascript:alert(1)",
            cfMitigated = "challenge",
            isChallengeSubresource = true,
            isChallengeMain = false,
        )
        assertNotNull(challengeCue)
        challengeCue!!
        assertTrue(challengeCue.isPrivate)
        assertTrue(challengeCue.isChallengeSubresource)
        assertEquals("challenge", challengeCue.responseHeaders["cf-mitigated"])
        assertNull(challengeCue.referer)
        assertNull(challengeCue.origin)

        assertNull(GeckoBridgeProtocol.parseNetCueFields(tabId = 1, url = null))
        assertNull(GeckoBridgeProtocol.parseNetCueFields(tabId = 1, url = ""))
    }

    @Test
    fun sanitizeCookieHeaderRejectsControlCharactersAndCapsLength() {
        assertEquals("cf_clearance=abc; __cf_bm=def", GeckoBridgeProtocol.sanitizeCookieHeader("cf_clearance=abc; __cf_bm=def"))
        assertNull(GeckoBridgeProtocol.sanitizeCookieHeader(null))
        assertNull(GeckoBridgeProtocol.sanitizeCookieHeader("   "))
        assertNull(GeckoBridgeProtocol.sanitizeCookieHeader("a=1\r\nb=2"))
        assertNull(GeckoBridgeProtocol.sanitizeCookieHeader("a=1\nb=2"))
        assertNull(GeckoBridgeProtocol.sanitizeCookieHeader("a=1\u0000b=2"))

        val oversized = "k=" + "x".repeat(GeckoBridgeProtocol.MAX_COOKIE_HEADER_CHARS + 500)
        val clamped = GeckoBridgeProtocol.sanitizeCookieHeader(oversized)
        assertNotNull(clamped)
        assertEquals(GeckoBridgeProtocol.MAX_COOKIE_HEADER_CHARS, clamped!!.length)
    }

    @Test
    fun documentMediaCueStoreResponseHeaderClassificationAndNonMediaRejection() {
        val store = DocumentMediaCueStore(nowMillis = { 10_000L })

        val hlsCue = store.record(
            tabId = "tab-1",
            epoch = 1L,
            documentRevision = 1L,
            url = "https://cdn.example.invalid/opaque/item?id=99",
            isMainFrame = false,
            responseHeaders = mapOf("Content-Type" to "application/vnd.apple.mpegurl; charset=utf-8"),
        )
        assertNotNull(hlsCue)
        assertEquals(TaskMethod.STREAM, hlsCue!!.method)
        assertEquals(CueConfidence.CONFIRMED_EXT, hlsCue.confidence)

        val mp4Cue = store.record(
            tabId = "tab-1",
            epoch = 1L,
            documentRevision = 1L,
            url = "https://cdn.example.invalid/opaque/blob/77",
            isMainFrame = false,
            responseHeaders = mapOf("Content-Type" to "video/mp4"),
        )
        assertNotNull(mp4Cue)
        assertEquals(TaskMethod.DIRECT, mp4Cue!!.method)
        assertEquals(CueConfidence.CONFIRMED_EXT, mp4Cue.confidence)

        val genericVideoCue = store.record(
            tabId = "tab-2",
            epoch = 1L,
            documentRevision = 1L,
            url = "https://cdn.example.invalid/opaque/stream/12",
            isMainFrame = false,
            responseHeaders = mapOf("Content-Type" to "video/x-matroska"),
        )
        assertNotNull(genericVideoCue)
        assertEquals(TaskMethod.DIRECT, genericVideoCue!!.method)
        assertEquals(CueConfidence.HEADER_HINT, genericVideoCue.confidence)

        for (rejectedMime in listOf(
            "text/html; charset=utf-8",
            "image/jpeg",
            "application/javascript",
            "video/mp2t",
        )) {
            assertNull(
                "Expected rejection for MIME $rejectedMime",
                store.record(
                    tabId = "tab-3",
                    epoch = 1L,
                    documentRevision = 1L,
                    url = "https://cdn.example.invalid/hls/fake.mp4",
                    isMainFrame = false,
                    responseHeaders = mapOf("Content-Type" to rejectedMime),
                ),
            )
        }
    }

    @Test
    fun browserScreenKeepsLiveGeckoViewAttachedInPlaceDuringFullscreenAndManifestHandlesRotation() {
        val root = listOf(File("."), File("app")).first { File(it, "src/main/kotlin").isDirectory }
        val browserScreen = File(root, "src/main/kotlin/com/easysavevideo/app/ui/BrowserScreen.kt").readText()
        assertTrue(browserScreen.contains("val isFullscreen = browser.fullScreenView != null"))
        assertTrue(browserScreen.contains("if (view != null && !blockedPage) key("))
        assertFalse(browserScreen.contains("if (view != null && !blockedPage && browser.fullScreenView !== view)"))
        assertTrue(browserScreen.contains("if (view !== browser.selectedView())"))

        val manifest = File(root, "src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden"))
    }
}
