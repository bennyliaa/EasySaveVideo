package com.easysavevideo.app.recording.ui

import com.easysavevideo.recording.RegionNormalizedRect
import com.easysavevideo.recording.RegionPreviewSnapshot

enum class RecordingSelectionMode { BASIC, PROPORTIONAL, AUTHORIZED_FRAME }

/** Mode names for sentences such as "request %s again"; display copy lives in resources. */
internal fun recordingSelectionModeResource(mode: RecordingSelectionMode): Int = when (mode) {
    RecordingSelectionMode.BASIC -> com.easysavevideo.app.R.string.rec7_mode_basic
    RecordingSelectionMode.PROPORTIONAL -> com.easysavevideo.app.R.string.rec7_mode_proportional
    RecordingSelectionMode.AUTHORIZED_FRAME -> com.easysavevideo.app.R.string.rec7_mode_frame
}


internal fun recordingPreviewSelectionError(snapshot: RegionPreviewSnapshot, bounds: RegionNormalizedRect, nowUs: Long): String? =
    recordingPreviewProblem(snapshot, bounds, nowUs)?.chinese

internal fun recordingPreviewProblem(
    snapshot: RegionPreviewSnapshot,
    bounds: RegionNormalizedRect,
    nowUs: Long,
): RecordingRegionProblem? = when {
    nowUs < snapshot.capturedAtMonotonicUs || nowUs >= snapshot.expiresAtMonotonicUs ->
        RecordingRegionProblem.FRAME_EXPIRED
    else -> recordingRegionProblem(bounds, RecordingRegionSetup(
        snapshot.observation.geometry, snapshot.observation.scopeEvidence,
    ))
}

/** Local click/disposal deduplication only. The runtime independently authenticates every callback. */
internal class RecordingPreviewUiFence(private val snapshot: RegionPreviewSnapshot) {
    private enum class Phase { OPEN, CONFIRMED, CANCELLED, RETIRED }
    private var phase = Phase.OPEN

    fun confirm(token: RegionPreviewSnapshot, bounds: RegionNormalizedRect, nowUs: Long,
        enabled: Boolean, drawingAvailable: Boolean): Boolean {
        if (phase != Phase.OPEN || token != snapshot || !enabled || !drawingAvailable ||
            recordingPreviewSelectionError(token, bounds, nowUs) != null) return false
        phase = Phase.CONFIRMED
        return true
    }

    /** Backgrounding may revoke even an accepted click until actual retirement. */
    fun cancel(): Boolean {
        if (phase in setOf(Phase.CANCELLED, Phase.RETIRED)) return false
        phase = Phase.CANCELLED
        return true
    }

    fun retire(): Boolean {
        if (phase == Phase.RETIRED) return false
        phase = Phase.RETIRED
        return true
    }
}

/** Main-thread owned-window focus lifetime, separate from Activity lifecycle and host readiness. */
internal class RecordingPreviewWindowFocusFence {
    private var focusedOnce = false
    private var revoked = false
    private var retired = false
    val canUseWindow: Boolean get() = !revoked && !retired

    /** True requests immediate masking/cancellation exactly once. */
    fun onFocusChanged(hasFocus: Boolean, intentionallyRetiring: Boolean): Boolean {
        if (!canUseWindow || intentionallyRetiring) return false
        if (hasFocus) {
            focusedOnce = true
            return false
        }
        if (!focusedOnce) return false
        revoked = true
        return true
    }

    fun retire() { retired = true }
}
