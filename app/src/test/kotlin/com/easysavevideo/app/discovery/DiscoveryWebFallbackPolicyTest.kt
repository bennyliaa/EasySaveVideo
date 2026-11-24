package com.easysavevideo.app.discovery

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class DiscoveryWebFallbackPolicyTest {
    private val appRoot = listOf(File("src"), File("app/src")).first { it.isDirectory }.parentFile

    @Test fun validQueriesBuildDuckDuckGoVideoSearchUrlAndBlankOrMalformedQueriesReturnNull() {
        assertEquals(
            "https://duckduckgo.com/?q=open+documentary&ia=videos",
            DiscoveryWebFallbackPolicy.searchUrl("  open documentary  "),
        )
        assertEquals(
            "https://duckduckgo.com/?q=%E6%B5%B7%E6%B4%8B+%26+%E5%B1%B1%E5%B7%9D&ia=videos",
            DiscoveryWebFallbackPolicy.searchUrl("海洋 & 山川"),
        )
        assertNotNull(DiscoveryWebFallbackPolicy.searchUrl("a".repeat(512)))
        for (invalid in listOf(
            "",
            "   \t  ",
            "a".repeat(513),
            "bad\nquery",
            "bad\u0000query",
            "bad\uD800query",
            "bad\uDC00query",
        )) {
            assertNull(invalid, DiscoveryWebFallbackPolicy.searchUrl(invalid))
        }
    }

    @Test fun discoveryScreenWiresWebSearchFallbackInEmptyAndExhaustedStatesOutsideCards() {
        val screen = File(appRoot, "src/main/kotlin/com/easysavevideo/app/ui/DiscoveryScreen.kt").readText()
        val emptyBody = screen.substringAfter("else if (bodyState != DiscoveryBodyState.CONTENT)")
            .substringBefore("if (bodyState in DISCOVERY_EMPTY_RESULT_STATES) DiscoveryEmptyTips()")
        assertTrue(emptyBody.contains("webFallbackUrl?.let"))
        assertTrue(emptyBody.contains("R.string.discovery_web_search_fallback"))
        assertTrue(emptyBody.contains("onLink(fallbackUrl)"))

        val footer = screen.substringAfter("Column(Modifier.fillMaxWidth().heightIn(max = paneLayout.footerMaxHeightDp.dp)")
        assertTrue(footer.contains("DiscoveryPagerPolicy.sourcesExhausted(state.status)"))
        assertTrue(footer.contains("webFallbackUrl?.let"))
        assertTrue(footer.contains("R.string.discovery_web_search_fallback"))
        assertTrue(footer.contains("onLink(fallbackUrl)"))

        val buildText = File(appRoot, "build.gradle.kts").readText()
        assertTrue(buildText.contains("\"src/main/kotlin/com/easysavevideo/app/discovery/DiscoveryWebFallbackPolicy.kt\""))
    }
}
