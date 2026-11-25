package com.easysavevideo.discovery

import org.junit.Assert.*
import org.junit.Test

class DownloadedPageUrlNormalizerTest {
    @Test fun normalizesSchemeHostDefaultPortTrailingSlashAndFragments() {
        assertEquals(
            "https://video.example.org/watch/42",
            DownloadedPageUrlNormalizer.normalize("  HTTPS://Video.Example.ORG:443/watch/42/#comments "),
        )
        assertEquals(
            "http://video.example.org/",
            DownloadedPageUrlNormalizer.normalize("http://VIDEO.EXAMPLE.ORG:80"),
        )
        assertEquals(
            "https://video.example.org:8443/play?v=abc123&t=10",
            DownloadedPageUrlNormalizer.normalize("https://video.example.org:8443/play/?v=abc123&t=10#top"),
        )
    }

    @Test fun rejectsBlankNonHttpControlCharsAndOversizedInputs() {
        assertNull(DownloadedPageUrlNormalizer.normalize(null))
        assertNull(DownloadedPageUrlNormalizer.normalize("   "))
        assertNull(DownloadedPageUrlNormalizer.normalize("javascript:alert(1)"))
        assertNull(DownloadedPageUrlNormalizer.normalize("file:///sdcard/video.mp4"))
        assertNull(DownloadedPageUrlNormalizer.normalize("https://example.org/a\nb"))
        assertNull(DownloadedPageUrlNormalizer.normalize("https://example.org/" + "a".repeat(2050)))
    }

    @Test fun matchesCanonicalDownloadedUrls() {
        val saved = setOfNotNull(
            DownloadedPageUrlNormalizer.normalize("https://Media.Example.com/watch/99/"),
        )
        assertTrue(DownloadedPageUrlNormalizer.matches("https://media.example.com:443/watch/99#player", saved))
        assertFalse(DownloadedPageUrlNormalizer.matches("https://media.example.com/watch/100", saved))
        assertFalse(DownloadedPageUrlNormalizer.matches("https://media.example.com/watch/99", emptySet()))
    }
}
