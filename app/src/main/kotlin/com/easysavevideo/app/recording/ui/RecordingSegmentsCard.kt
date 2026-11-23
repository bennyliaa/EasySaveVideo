package com.easysavevideo.app.recording.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import com.easysavevideo.app.recording.recordingAudioStatusResource
import com.easysavevideo.app.recording.recordingSegmentsPhaseResource
import androidx.compose.ui.res.stringResource
import com.easysavevideo.app.R
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.easysavevideo.app.recording.recordingDurationLabel
import com.easysavevideo.app.theme.*
import com.easysavevideo.recording.MAX_RECORDING_RESUME_BOUNDARIES
import java.util.Locale

@Composable
fun RecordingSegmentsCard(
    state: RecordingSegmentsPresentation,
    canPauseResume: Boolean,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStopAndSave: () -> Unit,
    onDiscard: () -> Unit,
    onRetrySegments: (() -> Unit)?,
    onDiscardSegments: (() -> Unit)?,
    onOpenVerifiedEditor: (() -> Unit)?,
    retainedSessionCount: Int = 0,
    onNextSegments: (() -> Unit)? = null,
) {
    val v = LocalEsvVisuals.current
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(v.cardCorner))
            .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
            .border(v.borderWidth, esvCardBorderColor(state.active), RoundedCornerShape(v.cardCorner))
            .padding(v.spacingCompact),
        verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
    ) {
        val phaseLabel = stringResource(recordingSegmentsPhaseResource(state.phase, state.verifiedOutputAvailable))
        EsvText(phaseLabel, style = esvSubheadingStyle(), modifier = Modifier.semantics { stateDescription = phaseLabel })
        // PPT 16: effective time and segment strip first, from the session state only.
        RecordingEffectiveDuration(state.effectiveDurationUs)
        RecordingSegmentStrip(state)
        if (retainedSessionCount > 0) EsvText(stringResource(R.string.rec7_retained_count, retainedSessionCount), style = v.captionTextStyle)
        if ((retainedSessionCount > 1 || retainedSessionCount > 0 && state.closedSegments.isEmpty()) && !state.active && onNextSegments != null)
            EsvSecondaryButton(stringResource(R.string.rec7_next_group), onNextSegments, modifier = Modifier.fillMaxWidth())
        EsvText(stringResource(R.string.rec7_scope_full), style = v.captionTextStyle)
        state.recipe?.let {
            EsvText(localizedRecordingRegionSummary(it.bounds), style = v.captionTextStyle)
            EsvText(localizedRecordingEffectiveCropSummary(it), style = v.captionTextStyle)
        }
        EsvText(stringResource(R.string.rec7_seg_effective, recordingDurationLabel(state.effectiveDurationUs)), style = v.captionTextStyle)
        EsvText(stringResource(recordingAudioStatusResource(state.audioStatus)), style = v.captionTextStyle)
        EsvText(stringResource(R.string.rec7_seg_resumes, state.effectiveResumeCount, MAX_RECORDING_RESUME_BOUNDARIES), style = v.captionTextStyle)
        if (state.effectiveResumeCount >= 28) EsvText(
            if (state.effectiveResumeCount >= MAX_RECORDING_RESUME_BOUNDARIES) stringResource(R.string.rec7_seg_resume_max)
            else stringResource(R.string.rec7_seg_resume_left, MAX_RECORDING_RESUME_BOUNDARIES - state.effectiveResumeCount), style = v.captionTextStyle, color = v.colors.error)
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(v.corner))
                .background(v.colors.elevated, RoundedCornerShape(v.corner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.corner))
                .padding(v.spacingSmall),
            verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
        ) {
            EsvText(stringResource(R.string.rec7_seg_closed_title), style = esvSubheadingStyle())
            if (state.closedSegments.isEmpty()) EsvText(stringResource(R.string.rec7_seg_none), style = v.captionTextStyle, color = v.colors.muted)
            state.closedSegments.forEach { segment ->
                val seconds = String.format(Locale.ROOT, "%.3f", segment.effectiveDurationUs / 1_000_000.0)
                val status = when {
                    !segment.retained -> stringResource(R.string.rec7_seg_cleaned)
                    segment.cleanupPending -> stringResource(R.string.rec7_seg_cleanup_pending)
                    segment.verified -> stringResource(R.string.rec7_seg_verified)
                    else -> stringResource(R.string.rec7_seg_unverified)
                }
                EsvText(stringResource(R.string.rec7_seg_row, segment.ordinal + 1, seconds, status), style = v.captionTextStyle)
            }
        }
        EsvText(stringResource(R.string.rec7_seg_success_rule), style = v.captionTextStyle, color = v.colors.muted)
        state.notice?.let { EsvDiagnosticNotice(it) }
        val showPause = state.phase == RecordingSegmentsPhase.RECORDING
        val showResume = state.phase == RecordingSegmentsPhase.PAUSED && state.effectiveResumeCount < MAX_RECORDING_RESUME_BOUNDARIES
        if (showPause || showResume || state.canStop) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                if (showPause) EsvSecondaryButton(stringResource(R.string.rec7_seg_pause), onPause,
                    enabled = canPauseResume, modifier = Modifier.weight(1f))
                if (showResume) EsvCompactPrimaryButton(stringResource(R.string.rec7_seg_resume), onResume,
                    enabled = canPauseResume, modifier = Modifier.weight(1f))
                if (state.canStop) EsvCompactPrimaryButton(stringResource(R.string.rec7_seg_stop), onStopAndSave,
                    modifier = Modifier.weight(1f))
            }
        }
        if (state.phase in setOf(RecordingSegmentsPhase.RECORDING, RecordingSegmentsPhase.PAUSED) && !canPauseResume)
            EsvText(stringResource(R.string.rec7_seg_pause_entitlement), style = v.captionTextStyle, color = v.colors.muted)
        if (state.phase in setOf(RecordingSegmentsPhase.PROCESSING, RecordingSegmentsPhase.VERIFYING))
            EsvText(stringResource(R.string.rec7_seg_processing_note), style = v.captionTextStyle, color = v.colors.muted)
        if (state.phase in setOf(RecordingSegmentsPhase.RECOVERY_REQUIRED, RecordingSegmentsPhase.FAILED)) {
            EsvText(stringResource(R.string.rec7_seg_recovery_note), style = v.captionTextStyle, color = v.colors.muted)
            EsvText(stringResource(R.string.rec7_seg_vfr_note), style = v.captionTextStyle, color = v.colors.muted)
            if (state.canRetryProcessing && onRetrySegments != null) EsvCompactPrimaryButton(stringResource(R.string.rec7_seg_retry), onRetrySegments, modifier = Modifier.fillMaxWidth())
            if (state.canDiscard)
                EsvDestructiveButton(stringResource(R.string.rec7_seg_discard_recovery), onDiscardSegments ?: onDiscard, modifier = Modifier.fillMaxWidth())
        } else if (state.canDiscard) EsvDestructiveButton(stringResource(R.string.rec7_seg_discard), onDiscard, modifier = Modifier.fillMaxWidth())
        if (state.canDiscard) EsvText(stringResource(R.string.rec7_seg_discard_note), style = v.captionTextStyle, color = v.colors.muted)
        if (state.canCleanRetainedSources && onDiscardSegments != null) {
            EsvSecondaryButton(stringResource(R.string.rec7_seg_clean_sources), onDiscardSegments, modifier = Modifier.fillMaxWidth())
            EsvText(stringResource(R.string.rec7_seg_clean_sources_note), style = v.captionTextStyle, color = v.colors.muted)
        }
        if (state.verifiedOutputAvailable && onOpenVerifiedEditor != null) {
            EsvCompactPrimaryButton(stringResource(R.string.rec7_seg_open_editor), onOpenVerifiedEditor, modifier = Modifier.fillMaxWidth())
            EsvText(stringResource(R.string.rec7_seg_editor_note), style = v.captionTextStyle, color = v.colors.muted)
        }
    }
}
