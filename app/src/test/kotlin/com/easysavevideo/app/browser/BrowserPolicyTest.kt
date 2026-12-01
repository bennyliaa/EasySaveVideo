package com.easysavevideo.app.browser
import org.junit.Assert.*
import org.junit.Test
class BrowserPolicyTest {
    @Test fun acceptsOnlyPublicWebSchemes() {
        listOf("javascript:alert(1)","file:///tmp/a", "content://x/a", "intent://x", "https://user:pass@example.com", "https://example.com\\@bad.test", "https://x:0/a").forEach {
            assertNull(it, BrowserInputPolicy.address(it))
        }
        assertEquals("https://example.com", BrowserInputPolicy.address("example.com", true)?.value)
        assertNotNull(BrowserInputPolicy.address("http://127.0.0.1:8080/fixture"))
    }
    @Test fun originNormalizesPortsButNeverIncludesPath() {
        assertEquals("https://example.com", BrowserInputPolicy.origin("https://EXAMPLE.com:443/private?token=a"))
        assertEquals("http://example.com:8080", BrowserInputPolicy.origin("http://example.com:8080/a"))
    }
    @Test fun mimeValuesAreBoundedAndSanitized() {
        assertArrayEquals(arrayOf("image/*", "video/mp4"), BrowserInputPolicy.safeAcceptTypes(arrayOf("image/*, video/mp4", "../bad", "", "image/*")))
    }
    @Test fun previousPageCannotFinishNewNavigationBeforeStart() {
        val admission = NavigationAdmission("https://b.test")
        assertFalse(admission.onStarted("https://a.test"))
        assertFalse(admission.accepts("https://a.test"))
        assertFalse(admission.accepts("https://b.test"))
        assertTrue(admission.onStarted("https://b.test"))
        assertTrue(admission.accepts("https://b.test"))
        assertFalse(admission.accepts("https://a.test"))
    }
    @Test fun redirectNeedsExplicitAdmissionAndStopIsTerminal() {
        val admission = NavigationAdmission("https://a.test")
        assertFalse(admission.onStarted("https://b.test"))
        admission.allowRedirect("https://b.test")
        assertTrue(admission.onStarted("https://b.test"))
        admission.cancel()
        admission.allowRedirect("https://c.test")
        assertFalse(admission.onStarted("https://c.test"))
        assertFalse(admission.accepts("https://b.test"))
    }
    @Test fun historyAllowsFirstStartThenRejectsUnannouncedPage() {
        val admission = NavigationAdmission(null)
        assertTrue(admission.onStarted("https://a.test"))
        assertFalse(admission.onStarted("https://b.test"))
    }

    @Test fun navigationAdmissionUpdateStartedAcceptsNormalizedSpaUrlAndRejectsForeignUrl() {
        val admission = NavigationAdmission("https://example.com/watch")
        assertTrue(admission.onStarted("https://example.com/watch"))

        // During LOADING, SPA replaceState or trailing-slash redirect updates the admitted URL.
        admission.updateStarted("https://example.com/watch/")
        assertTrue(admission.accepts("https://example.com/watch/"))
        assertFalse(admission.accepts("https://example.com/watch"))
        assertFalse(admission.accepts("https://other.test/popup"))
    }

    @Test fun bareHostMode1BrowserInputsSupportPortsColonQueriesAndIdnWhileRejectingKeywordsAndUnsafeSchemes() {
        assertEquals("https://bilibili.com", BrowserInputPolicy.address("bilibili.com", allowBareHost = true)?.value)
        assertEquals("https://m.youtube.com/watch?v=abc", BrowserInputPolicy.address("m.youtube.com/watch?v=abc", allowBareHost = true)?.value)
        assertEquals("https://example.com/watch?t=01:30", BrowserInputPolicy.address("example.com/watch?t=01:30", allowBareHost = true)?.value)
        assertEquals("https://example.com:8443/live", BrowserInputPolicy.address("example.com:8443/live", allowBareHost = true)?.value)
        assertEquals("http://192.168.1.10:8080/video", BrowserInputPolicy.address("192.168.1.10:8080/video", allowBareHost = true)?.value)
        assertEquals("http://localhost:3000", BrowserInputPolicy.address("localhost:3000", allowBareHost = true)?.value)
        assertEquals("https://xn--fiq228c.com/v", BrowserInputPolicy.address("中文.com/v", allowBareHost = true)?.value)

        listOf(
            "javascript:alert(1)",
            "mailto:test@example.com",
            "data:text/html,hello",
            "猕猴桃",
            "video keywords",
        ).forEach { bad ->
            assertNull("Expected null for $bad", BrowserInputPolicy.address(bad, allowBareHost = true))
        }
    }
}
