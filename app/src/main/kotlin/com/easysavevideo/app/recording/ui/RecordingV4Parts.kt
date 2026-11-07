package com.easysavevideo.app.recording.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.recording.recordingDurationLabel
import com.easysavevideo.app.theme.*

/** PPT 15 recording mode as a standard selectable chip; selection itself only changes the local draft. */
@Composable
internal fun RecordingModeChip(label: String, selected: Boolean, onSelect: () -> Unit) {
    val v = LocalEsvVisuals.current
    FilterChip(selected = selected, onClick = onSelect, modifier = Modifier.heightIn(min = 48.dp),
        label = { Text(label) },
        colors = FilterChipDefaults.filterChipColors(selectedContainerColor = v.colors.accent, selectedLabelColor = v.colors.onAccent))
}

/** PPT 15: what the Android consent dialog will ask, shown in the app before the start button raises it. */
@Composable
internal fun RecordingConsentExplanation() {
    val v = LocalEsvVisuals.current
    Column(Modifier.fillMaxWidth().border(v.borderWidth, v.colors.accent, RoundedCornerShape(v.cardCorner))
        .background(v.colors.surface, RoundedCornerShape(v.cardCorner)).padding(v.spacingMedium),
        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            Icon(Icons.Default.Info, contentDescription = null, Modifier.size(v.iconSize), tint = v.colors.accent)
            EsvText(stringResource(R.string.rec_v4_consent_title), style = v.sectionTextStyle)
        }
        listOf(R.string.rec_v4_consent_1, R.string.rec_v4_consent_2, R.string.rec_v4_consent_3).forEach {
            EsvText("• " + stringResource(it, stringResource(R.string.ui_app_name)), style = v.captionTextStyle)
        }
    }
}

/**
 * PPT 16 effective time: the value comes from the live recording state (never a wall-clock estimate);
 * null means no sample is confirmed yet and is said so. Announced politely for screen readers.
 */
@Composable
internal fun RecordingEffectiveDuration(effectiveDurationUs: Long?) {
    val v = LocalEsvVisuals.current
    Column(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
        if (effectiveDurationUs != null) EsvText(recordingDurationLabel(effectiveDurationUs), style = v.titleTextStyle)
        EsvText(stringResource(if (effectiveDurationUs != null) R.string.rec_v4_effective_caption else R.string.final_copy_93),
            style = v.captionTextStyle, color = v.colors.muted)
    }
}

/**
 * PPT 16 segment strip from the session's closed segments; while recording, the open segment is the real
 * effective total minus the closed ones (both reported by the session), never extrapolated.
 */
@Composable
internal fun RecordingSegmentStrip(state: RecordingSegmentsPresentation) {
    val v = LocalEsvVisuals.current
    val closedUs = state.closedSegments.sumOf { it.effectiveDurationUs }
    val openUs = (state.effectiveDurationUs - closedUs).coerceAtLeast(0)
    val recordingNow = state.phase == RecordingSegmentsPhase.RECORDING
    if (state.closedSegments.isEmpty() && !recordingNow) return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
        EsvText(stringResource(R.string.rec_v4_segments_title), style = v.captionTextStyle, color = v.colors.muted)
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            state.closedSegments.forEach { segment ->
                RecordingSegmentChip(stringResource(R.string.rec_v4_segment, segment.ordinal + 1, recordingDurationLabel(segment.effectiveDurationUs)), false)
            }
            if (recordingNow) RecordingSegmentChip(stringResource(R.string.rec_v4_segment_current, recordingDurationLabel(openUs)), true)
        }
    }
}

@Composable
private fun RecordingSegmentChip(text: String, live: Boolean) {
    val v = LocalEsvVisuals.current
    Box(Modifier.border(v.borderWidth, if (live) v.colors.accent else v.colors.border, RoundedCornerShape(v.corner))
        .background(v.colors.surface, RoundedCornerShape(v.corner)).padding(horizontal = v.spacingMedium, vertical = v.spacingSmall)) {
        Text(text, style = v.captionTextStyle.copy(color = if (live) v.colors.accent else v.colors.text), textAlign = TextAlign.Center)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecordingChipRow(content: @Composable FlowRowScope.() -> Unit) {
    val v = LocalEsvVisuals.current
    FlowRow(horizontalArrangement = Arrangement.spacedBy(v.spacingSmall), verticalArrangement = Arrangement.spacedBy(v.spacingSmall), content = content)
}
