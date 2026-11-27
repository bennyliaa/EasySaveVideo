package com.easysavevideo.app.recording

import com.easysavevideo.recording.RecordingSnapshot
import com.easysavevideo.recording.RecordingState

/** Discrete fullscreen recording overlay phases mapped from [RecordingSnapshot]. */
enum class FullscreenRecordingPhase {
    IDLE,
    PREPARING,
    RECORDING,
    PAUSED,
    RESUMING,
    STOPPING,
}

/** UI state exposed to fullscreen playback controls for single-entry recording. */
data class FullscreenRecordingUiState(
    val active: Boolean = false,
    val phase: FullscreenRecordingPhase = FullscreenRecordingPhase.IDLE,
    val canStart: Boolean = false,
    val canPauseResume: Boolean = false,
    val effectiveDurationUs: Long = 0L,
)

/**
 * Coordinates fullscreen recording toolbar visibility and transition settling delays so neither the
 * normal fullscreen buttons nor the dedicated recording toolbar are captured into the output video.
 */
object FullscreenRecordingPolicy {
    const val PAUSE_SETTLE_DELAY_MS: Long = 100L
    const val RESUME_HIDE_DELAY_MS: Long = 140L
    const val PREPARING_FALLBACK_REVEAL_MS: Long = 1_500L

    fun phaseFrom(
        snapshot: RecordingSnapshot?,
        activeRecordingId: String?,
        consentInFlight: Boolean,
    ): FullscreenRecordingPhase {
        if (activeRecordingId == null || consentInFlight) return FullscreenRecordingPhase.IDLE
        val owned = snapshot?.takeIf { it.request?.requestId == activeRecordingId }
            ?: return FullscreenRecordingPhase.PREPARING
        return when (owned.state) {
            RecordingState.PREPARING,
            RecordingState.AWAITING_USER_CONFIRMATION,
            RecordingState.AWAITING_AUDIO_PERMISSION,
            RecordingState.AWAITING_SYSTEM_CONSENT,
            -> FullscreenRecordingPhase.PREPARING
            RecordingState.RECORDING -> FullscreenRecordingPhase.RECORDING
            RecordingState.PAUSED -> FullscreenRecordingPhase.PAUSED
            RecordingState.RESUMING -> FullscreenRecordingPhase.RESUMING
            RecordingState.STOPPING,
            RecordingState.FINALIZING,
            RecordingState.CANCELLING,
            -> FullscreenRecordingPhase.STOPPING
            RecordingState.CAPTURE_FINISHED,
            RecordingState.CANCELLED,
            RecordingState.FAILED,
            RecordingState.RECOVERY_REQUIRED,
            RecordingState.IDLE,
            -> FullscreenRecordingPhase.IDLE
        }
    }

    fun isActive(phase: FullscreenRecordingPhase): Boolean = phase != FullscreenRecordingPhase.IDLE

    fun shouldHideNormalFullscreenControls(state: FullscreenRecordingUiState): Boolean = state.active

    fun shouldSuppressCaptureOverlays(phase: FullscreenRecordingPhase): Boolean =
        phase in setOf(
            FullscreenRecordingPhase.PREPARING,
            FullscreenRecordingPhase.RECORDING,
            FullscreenRecordingPhase.RESUMING,
        )

    fun shouldLockOrientation(state: FullscreenRecordingUiState): Boolean = false

    fun shouldAutoStopOnVideoEnd(
        phase: FullscreenRecordingPhase,
        loopEnabled: Boolean,
        endedPulseAdvanced: Boolean,
    ): Boolean =
        !loopEnabled &&
            endedPulseAdvanced &&
            phase in setOf(FullscreenRecordingPhase.RECORDING, FullscreenRecordingPhase.RESUMING)

    fun shouldShowDedicatedToolbar(
        phase: FullscreenRecordingPhase,
        revealed: Boolean,
        canPauseResume: Boolean,
    ): Boolean {
        if (!revealed) return false
        return when (phase) {
            FullscreenRecordingPhase.PAUSED,
            FullscreenRecordingPhase.PREPARING,
            -> true
            FullscreenRecordingPhase.RECORDING -> !canPauseResume
            FullscreenRecordingPhase.RESUMING,
            FullscreenRecordingPhase.STOPPING,
            FullscreenRecordingPhase.IDLE,
            -> false
        }
    }
}
