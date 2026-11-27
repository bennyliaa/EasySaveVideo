package com.easysavevideo.app.recording

import com.easysavevideo.recording.CaptureDescriptor
import com.easysavevideo.recording.RecordingAudioChoice
import com.easysavevideo.recording.RecordingAudioStatus
import com.easysavevideo.recording.RecordingRequest
import com.easysavevideo.recording.RecordingSnapshot
import com.easysavevideo.recording.RecordingState
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FullscreenRecordingPolicyTest {
    private val resRoot = listOf(File("src/main/res"), File("app/src/main/res")).first { it.isDirectory }

    private fun snapshotFor(id: String, state: RecordingState): RecordingSnapshot {
        val descriptor = CaptureDescriptor(id, 1L, RecordingAudioChoice.INTERNAL)
        val request = RecordingRequest(id, id, descriptor)
        return RecordingSnapshot(
            request = request,
            state = state,
            revision = 1L,
            audioStatus = RecordingAudioStatus.INITIALIZING,
            stopReason = null,
            error = null,
            resourceOccupied = false,
            publicationAllowed = false,
            outcome = null,
        )
    }

    @Test
    fun phaseMapsConsentPreparingActivePausedAndTerminalStates() {
        assertEquals(
            FullscreenRecordingPhase.IDLE,
            FullscreenRecordingPolicy.phaseFrom(snapshotFor("r1", RecordingState.RECORDING), null, consentInFlight = false),
        )
        assertEquals(
            FullscreenRecordingPhase.IDLE,
            FullscreenRecordingPolicy.phaseFrom(snapshotFor("r1", RecordingState.RECORDING), "r1", consentInFlight = true),
        )
        assertEquals(
            FullscreenRecordingPhase.PREPARING,
            FullscreenRecordingPolicy.phaseFrom(snapshotFor("other", RecordingState.RECORDING), "r1", consentInFlight = false),
        )
        assertEquals(
            FullscreenRecordingPhase.PREPARING,
            FullscreenRecordingPolicy.phaseFrom(null, "r1", consentInFlight = false),
        )
        for (preparing in listOf(
            RecordingState.PREPARING,
            RecordingState.AWAITING_USER_CONFIRMATION,
            RecordingState.AWAITING_AUDIO_PERMISSION,
            RecordingState.AWAITING_SYSTEM_CONSENT,
        )) {
            assertEquals(
                preparing.name,
                FullscreenRecordingPhase.PREPARING,
                FullscreenRecordingPolicy.phaseFrom(snapshotFor("r1", preparing), "r1", consentInFlight = false),
            )
        }
        assertEquals(
            FullscreenRecordingPhase.RECORDING,
            FullscreenRecordingPolicy.phaseFrom(snapshotFor("r1", RecordingState.RECORDING), "r1", consentInFlight = false),
        )
        assertEquals(
            FullscreenRecordingPhase.PAUSED,
            FullscreenRecordingPolicy.phaseFrom(snapshotFor("r1", RecordingState.PAUSED), "r1", consentInFlight = false),
        )
        assertEquals(
            FullscreenRecordingPhase.RESUMING,
            FullscreenRecordingPolicy.phaseFrom(snapshotFor("r1", RecordingState.RESUMING), "r1", consentInFlight = false),
        )
        for (stopping in listOf(RecordingState.STOPPING, RecordingState.FINALIZING, RecordingState.CANCELLING)) {
            assertEquals(
                stopping.name,
                FullscreenRecordingPhase.STOPPING,
                FullscreenRecordingPolicy.phaseFrom(snapshotFor("r1", stopping), "r1", consentInFlight = false),
            )
        }
        for (terminal in listOf(
            RecordingState.CAPTURE_FINISHED,
            RecordingState.CANCELLED,
            RecordingState.FAILED,
            RecordingState.RECOVERY_REQUIRED,
            RecordingState.IDLE,
        )) {
            assertEquals(
                terminal.name,
                FullscreenRecordingPhase.IDLE,
                FullscreenRecordingPolicy.phaseFrom(snapshotFor("r1", terminal), "r1", consentInFlight = false),
            )
        }
    }

    @Test
    fun dedicatedToolbarNeverShowsDuringActiveFrameCaptureWhenPauseIsAvailable() {
        assertFalse(FullscreenRecordingPolicy.shouldShowDedicatedToolbar(FullscreenRecordingPhase.RECORDING, revealed = true, canPauseResume = true))
        assertFalse(FullscreenRecordingPolicy.shouldShowDedicatedToolbar(FullscreenRecordingPhase.RESUMING, revealed = true, canPauseResume = true))
        assertFalse(FullscreenRecordingPolicy.shouldShowDedicatedToolbar(FullscreenRecordingPhase.STOPPING, revealed = true, canPauseResume = true))
        assertFalse(FullscreenRecordingPolicy.shouldShowDedicatedToolbar(FullscreenRecordingPhase.IDLE, revealed = true, canPauseResume = true))
        assertFalse(FullscreenRecordingPolicy.shouldShowDedicatedToolbar(FullscreenRecordingPhase.PAUSED, revealed = false, canPauseResume = true))

        assertTrue(FullscreenRecordingPolicy.shouldShowDedicatedToolbar(FullscreenRecordingPhase.PAUSED, revealed = true, canPauseResume = true))
        assertTrue(FullscreenRecordingPolicy.shouldShowDedicatedToolbar(FullscreenRecordingPhase.PREPARING, revealed = true, canPauseResume = true))
        assertTrue(FullscreenRecordingPolicy.shouldShowDedicatedToolbar(FullscreenRecordingPhase.RECORDING, revealed = true, canPauseResume = false))
    }

    @Test
    fun overlayAndOrientationGuardsMatchActiveCapturePhases() {
        val activeState = FullscreenRecordingUiState(
            active = true,
            phase = FullscreenRecordingPhase.RECORDING,
            canStart = false,
            canPauseResume = true,
        )
        assertTrue(FullscreenRecordingPolicy.shouldHideNormalFullscreenControls(activeState))
        assertFalse(FullscreenRecordingPolicy.shouldLockOrientation(activeState))
        assertTrue(FullscreenRecordingPolicy.shouldSuppressCaptureOverlays(FullscreenRecordingPhase.PREPARING))
        assertTrue(FullscreenRecordingPolicy.shouldSuppressCaptureOverlays(FullscreenRecordingPhase.RECORDING))
        assertTrue(FullscreenRecordingPolicy.shouldSuppressCaptureOverlays(FullscreenRecordingPhase.RESUMING))
        assertFalse(FullscreenRecordingPolicy.shouldSuppressCaptureOverlays(FullscreenRecordingPhase.PAUSED))
        assertFalse(FullscreenRecordingPolicy.shouldSuppressCaptureOverlays(FullscreenRecordingPhase.STOPPING))
        assertFalse(FullscreenRecordingPolicy.shouldSuppressCaptureOverlays(FullscreenRecordingPhase.IDLE))
    }

    @Test
    fun autoStopOnVideoEndRespectsRecordingPhaseLoopAndFreshEndedPulse() {
        assertTrue(
            FullscreenRecordingPolicy.shouldAutoStopOnVideoEnd(
                phase = FullscreenRecordingPhase.RECORDING,
                loopEnabled = false,
                endedPulseAdvanced = true,
            ),
        )
        assertTrue(
            FullscreenRecordingPolicy.shouldAutoStopOnVideoEnd(
                phase = FullscreenRecordingPhase.RESUMING,
                loopEnabled = false,
                endedPulseAdvanced = true,
            ),
        )
        assertFalse(
            FullscreenRecordingPolicy.shouldAutoStopOnVideoEnd(
                phase = FullscreenRecordingPhase.RECORDING,
                loopEnabled = true,
                endedPulseAdvanced = true,
            ),
        )
        assertFalse(
            FullscreenRecordingPolicy.shouldAutoStopOnVideoEnd(
                phase = FullscreenRecordingPhase.RECORDING,
                loopEnabled = false,
                endedPulseAdvanced = false,
            ),
        )
        assertFalse(
            FullscreenRecordingPolicy.shouldAutoStopOnVideoEnd(
                phase = FullscreenRecordingPhase.PAUSED,
                loopEnabled = false,
                endedPulseAdvanced = true,
            ),
        )
        assertFalse(
            FullscreenRecordingPolicy.shouldAutoStopOnVideoEnd(
                phase = FullscreenRecordingPhase.IDLE,
                loopEnabled = false,
                endedPulseAdvanced = true,
            ),
        )
    }

    @Test
    fun fullscreenBridgeCentersVideoAndSignalsPlaybackEnd() {
        val appDir = listOf(File("."), File("app")).first { File(it, "src/main/assets").isDirectory }
        val contentJs = File(appDir, "src/main/assets/esv-gecko-bridge/content.js").readText()
        assertTrue(contentJs.contains("data-esv-fs-video"))
        assertTrue(contentJs.contains("object-fit: contain !important;"))
        assertTrue(contentJs.contains("fullscreenVideoEnded"))
        assertTrue(contentJs.contains("addEventListener('ended'"))
        val bridgeKt = File(appDir, "src/main/kotlin/com/easysavevideo/app/browser/gecko/GeckoPageBridge.kt").readText()
        assertTrue(bridgeKt.contains("""obj.optBoolean("ended", false)"""))
        assertTrue(bridgeKt.contains(""""fullscreenVideoEnded""""))
        val state = com.easysavevideo.app.browser.gecko.GeckoBridgeProtocol.FullscreenVideoState(
            found = true,
            paused = true,
            currentTimeSeconds = 12.5,
            durationSeconds = 12.5,
            loop = false,
            ended = true,
        )
        assertTrue(state.ended)
        assertTrue(state.paused)
    }

    @Test
    fun fullscreenRecordingResourcesArePairedAcrossEnglishAndSimplifiedChinese() {
        fun parse(locale: String): Map<String, String> {
            val factory = DocumentBuilderFactory.newInstance()
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            val nodes = factory.newDocumentBuilder()
                .parse(File(resRoot, "$locale/fullscreen_recording.xml"))
                .getElementsByTagName("string")
            return (0 until nodes.length).associate { idx ->
                nodes.item(idx).attributes.getNamedItem("name").nodeValue to nodes.item(idx).textContent
            }
        }
        val en = parse("values")
        val zh = parse("values-zh-rCN")
        assertEquals(8, en.size)
        assertEquals(en.keys, zh.keys)
        en.forEach { (key, value) ->
            assertTrue(key, value.isNotBlank())
            assertFalse("$key should not contain CJK characters", value.any { it in '\u4E00'..'\u9FFF' })
        }
        zh.forEach { (key, value) ->
            assertTrue(key, value.isNotBlank())
        }
    }

    @Test
    fun ordinaryContinuousRecordingDoesNotMountLegacyBottomControls() {
        val appDir = listOf(File("."), File("app")).first { File(it, "src/main/kotlin").isDirectory }
        val bridgeSource = File(appDir, "src/main/kotlin/com/easysavevideo/app/recording/PrivateRecordingBridge.kt").readText()
        val publishBody = bridgeSource
            .substringAfter("private fun publishContinuous")
            .substringBefore("private fun stop(value:")
        val guardIndex = publishBody.indexOf("if (snapshot == null || !runtime.continuousRecordingIsPrivate) { presentation = null; return }")
        val publishIndex = publishBody.indexOf("presentation = PrivateRecordingPresentationUi(")
        assertTrue(guardIndex >= 0)
        assertTrue(publishIndex > guardIndex)
    }
}
