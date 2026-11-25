package com.easysavevideo.app.discovery

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * Contract & boundary tests for AndroidLocalVerificationRenderer (P2-TR-08 / S11).
 */
class AndroidLocalVerificationRendererTest {
    private fun rendererSource(): String =
        File("src/main/kotlin/com/easysavevideo/app/discovery/AndroidLocalVerificationRenderer.kt").readText()

    @Test
    fun s11RendererSupports256KiBHtmlCovering120KiBPageAnd1200000EncodedCap() {
        assertEquals(262_144, AndroidLocalVerificationRenderer.MAX_HTML_BYTES)
        assertEquals(1_200_000, AndroidLocalVerificationRenderer.MAX_ENCODED_JS_CHARS)

        val size120KiB = 122_880
        assertTrue(AndroidLocalVerificationRenderer.acceptsInput(ByteArray(size120KiB), dynamicAllowed = true))
        assertTrue(AndroidLocalVerificationRenderer.acceptsInput(ByteArray(262_144), dynamicAllowed = true))
        assertFalse(AndroidLocalVerificationRenderer.acceptsInput(ByteArray(262_145), dynamicAllowed = true))
        assertFalse(AndroidLocalVerificationRenderer.acceptsInput(ByteArray(0), dynamicAllowed = true))
        assertFalse(AndroidLocalVerificationRenderer.acceptsInput(ByteArray(size120KiB), dynamicAllowed = false))

        assertTrue(AndroidLocalVerificationRenderer.OBSERVATION_SCRIPT.contains("<=262144"))
        assertTrue(AndroidLocalVerificationRenderer.acceptsEncodedResult("x".repeat(1_200_000)))
        assertFalse(AndroidLocalVerificationRenderer.acceptsEncodedResult("x".repeat(1_200_001)))
        assertFalse(AndroidLocalVerificationRenderer.acceptsEncodedResult(null))

        val rendered120KiB = "<main><video src='https://cdn.example/v.mp4'></video></main>".padEnd(size120KiB, ' ')
        assertEquals(size120KiB, AndroidLocalVerificationRenderer.filterOutputBytes(rendered120KiB)?.size)
        assertEquals(262_144, AndroidLocalVerificationRenderer.filterOutputBytes("a".repeat(262_144))?.size)
        assertNull(AndroidLocalVerificationRenderer.filterOutputBytes("a".repeat(262_145)))

        val source = rendererSource()
        assertFalse("Old 65536 hard cap must not remain", source.contains("65536"))
        assertFalse("Old 400000 encoded cap must not remain", source.contains("400000"))
    }

    @Test
    fun offlineSandboxZeroNetworkSyntheticOriginAndQuarantineInvariantsHold() {
        val source = rendererSource()
        for (required in listOf(
            "usePrivateMode(true)",
            "contextId(contextId)",
            "useTrackingProtection(true)",
            "suspendMediaWhenInactive(true)",
            "127.0.0.1",
            "Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'",
            "onLoadRequest",
            "onSubframeLoadRequest",
            "onNewSession",
            "AllowOrDeny.DENY",
            "ContentPermission.VALUE_DENY",
            "prompt.dismiss()",
            "registerOfflineUrl",
            "unregisterOfflineUrl",
            "clearPrivateContextData",
            "https://esv-verification.invalid/",
            "isPhysicallyIdle",
        )) {
            assertTrue("Missing sandbox security invariant: $required", source.contains(required))
        }
    }
}
