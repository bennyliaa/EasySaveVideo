package com.easysavevideo.app.recording.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.recording.recordingDurationLabel
import com.easysavevideo.app.theme.*
import com.easysavevideo.app.ui.EsvGlyphs

/** PPT 15 recording mode as a selectable capsule pill; selection itself only changes the local draft. */
@Composable
internal fun RecordingModeChip(
    label: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    boxedWhenUnselected: Boolean = false,
    onSelect: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.sheetCorner)
    val bgModifier = when {
        selected -> Modifier.background(v.colors.accent, shape)
        boxedWhenUnselected -> Modifier.background(v.colors.surface, shape).border(v.borderWidth, esvCardBorderColor(), shape)
        else -> Modifier.background(v.colors.surface.copy(alpha = 0f), shape)
    }
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .then(bgModifier)
            .selectable(selected = selected, role = Role.Tab, onClick = onSelect)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = esvChipStyle().copy(
                fontSize = v.captionTextStyle.fontSize * 0.88f,
                lineHeight = v.captionTextStyle.lineHeight * 0.84f,
                color = if (selected) v.colors.onAccent else v.colors.text,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            ),
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** PPT 15 scenic coastal cove scope preview diagram backed exclusively by SkinKit tokens. */
@Composable
internal fun RecordingScopePreviewCard(
    summary: String,
    advancedMode: Boolean,
    previewMode: Boolean,
    modifier: Modifier = Modifier,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.cardCorner)
    val skyTop = v.colors.surface
    val skyHorizon = v.colors.accent.copy(alpha = 0.24f)
    val sunHalo = v.colors.surface.copy(alpha = 0.70f)
    val headlandLeft = v.colors.border.copy(alpha = 0.34f)
    val headlandRight = v.colors.border.copy(alpha = 0.24f)
    val waveDeep = v.colors.accent.copy(alpha = 0.20f)
    val waveMid = v.colors.accent.copy(alpha = 0.34f)
    val waveNear = v.colors.accent.copy(alpha = 0.50f)
    val waveFront = v.colors.accent.copy(alpha = 0.72f)
    val foam = v.colors.surface.copy(alpha = 0.58f)
    val cropFill = v.colors.accent.copy(alpha = 0.14f)
    val cropStroke = v.colors.surface
    val pillBg = esvDurationPillBg()
    val pillFg = esvDurationPillFg()
    val recDot = v.colors.error
    Column(modifier.fillMaxWidth()) {
        Box(
            Modifier.fillMaxWidth()
                .height(122.dp)
                .clip(shape)
                .background(skyTop, shape)
                .border(v.borderWidth, if (advancedMode) v.colors.accent else v.colors.border.copy(alpha = 0.20f), shape),
        ) {
            Canvas(Modifier.matchParentSize()) {
                val w = size.width
                val h = size.height
                drawRect(Brush.verticalGradient(listOf(skyTop, skyHorizon)))
                drawCircle(color = sunHalo, radius = h * 0.26f, center = Offset(w * 0.62f, h * 0.24f))
                val cliffLeft = Path().apply {
                    moveTo(0f, h * 0.36f)
                    cubicTo(w * 0.14f, h * 0.34f, w * 0.28f, h * 0.50f, w * 0.42f, h * 0.56f)
                    lineTo(w * 0.42f, h)
                    lineTo(0f, h)
                    close()
                }
                drawPath(cliffLeft, color = headlandLeft)
                val cliffRight = Path().apply {
                    moveTo(w, h * 0.42f)
                    cubicTo(w * 0.86f, h * 0.40f, w * 0.74f, h * 0.52f, w * 0.60f, h * 0.58f)
                    lineTo(w, h * 0.62f)
                    close()
                }
                drawPath(cliffRight, color = headlandRight)
                val deep = Path().apply {
                    moveTo(0f, h * 0.54f)
                    cubicTo(w * 0.32f, h * 0.46f, w * 0.64f, h * 0.64f, w, h * 0.50f)
                    lineTo(w, h); lineTo(0f, h); close()
                }
                drawPath(deep, color = waveDeep)
                val mid = Path().apply {
                    moveTo(0f, h * 0.66f)
                    cubicTo(w * 0.30f, h * 0.74f, w * 0.68f, h * 0.52f, w, h * 0.62f)
                    lineTo(w, h); lineTo(0f, h); close()
                }
                drawPath(mid, color = waveMid)
                val near = Path().apply {
                    moveTo(0f, h * 0.78f)
                    cubicTo(w * 0.36f, h * 0.68f, w * 0.70f, h * 0.86f, w, h * 0.74f)
                    lineTo(w, h); lineTo(0f, h); close()
                }
                drawPath(near, color = waveNear)
                val front = Path().apply {
                    moveTo(0f, h * 0.88f)
                    cubicTo(w * 0.32f, h * 0.94f, w * 0.70f, h * 0.80f, w, h * 0.86f)
                    lineTo(w, h); lineTo(0f, h); close()
                }
                drawPath(front, color = waveFront)
                val foamLine = Path().apply {
                    moveTo(0f, h * 0.78f)
                    cubicTo(w * 0.36f, h * 0.68f, w * 0.70f, h * 0.86f, w, h * 0.74f)
                }
                drawPath(foamLine, color = foam, style = Stroke(width = 1.6.dp.toPx()))
                if (advancedMode) {
                    val cropLeft = if (previewMode) w * 0.18f else w * 0.24f
                    val cropTop = h * 0.16f
                    val cropWidth = if (previewMode) w * 0.56f else w * 0.48f
                    val cropHeight = h * 0.66f
                    drawRoundRect(
                        color = cropFill,
                        topLeft = Offset(cropLeft, cropTop),
                        size = Size(cropWidth, cropHeight),
                        cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                    )
                    drawRoundRect(
                        color = cropStroke,
                        topLeft = Offset(cropLeft, cropTop),
                        size = Size(cropWidth, cropHeight),
                        cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                        style = Stroke(
                            width = 1.6.dp.toPx(),
                            pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()), 0f),
                        ),
                    )
                }
            }
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(v.spacingSmall)
                    .background(pillBg, CircleShape)
                    .padding(horizontal = v.spacingSmall, vertical = 3.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Canvas(Modifier.size(7.dp)) { drawCircle(recDot) }
                    Icon(EsvGlyphs.record, contentDescription = null, Modifier.size(13.dp), tint = pillFg)
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 6.dp, start = 2.dp, end = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(EsvGlyphs.info, contentDescription = null, Modifier.size(14.dp), tint = v.colors.accent)
            EsvText(summary, style = v.captionTextStyle, color = v.colors.muted, maxLines = 2, modifier = Modifier.weight(1f))
        }
    }
}

/** PPT 15: what the Android consent dialog will ask, shown in the app before the start button raises it. */
@Composable
internal fun RecordingConsentExplanation() {
    val v = LocalEsvVisuals.current
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(v.cardCorner))
            .background(v.colors.accent.copy(alpha = 0.10f), RoundedCornerShape(v.cardCorner))
            .border(v.borderWidth, v.colors.accent.copy(alpha = 0.45f), RoundedCornerShape(v.cardCorner))
            .padding(horizontal = v.spacingCompact, vertical = v.spacingSmall),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
            Icon(EsvGlyphs.info, contentDescription = null, Modifier.size(18.dp), tint = v.colors.accent)
            EsvText(stringResource(R.string.rec_v4_consent_title), style = esvCompactBodyStyle().copy(fontWeight = FontWeight.SemiBold))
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
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(v.cardCorner))
            .background(v.colors.elevated, RoundedCornerShape(v.cardCorner))
            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
            .padding(v.spacingMedium)
            .semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
    ) {
        if (effectiveDurationUs != null) {
            Text(
                recordingDurationLabel(effectiveDurationUs),
                style = v.titleTextStyle.copy(
                    fontSize = v.titleTextStyle.fontSize * 1.25f,
                    lineHeight = v.titleTextStyle.lineHeight * 1.25f,
                    fontWeight = FontWeight.Bold,
                ),
                color = v.colors.text,
                textAlign = TextAlign.Center,
            )
        }
        Text(
            stringResource(if (effectiveDurationUs != null) R.string.rec_v4_effective_caption else R.string.final_copy_93),
            style = v.captionTextStyle,
            color = v.colors.muted,
            textAlign = TextAlign.Center,
        )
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
    Box(
        Modifier.clip(RoundedCornerShape(v.corner))
            .background(v.colors.elevated, RoundedCornerShape(v.corner))
            .border(v.borderWidth, esvCardBorderColor(live), RoundedCornerShape(v.corner))
            .padding(horizontal = v.spacingMedium, vertical = v.spacingSmall),
    ) {
        Text(
            text,
            style = v.captionTextStyle.copy(
                color = if (live) v.colors.accent else v.colors.text,
                fontWeight = if (live) FontWeight.SemiBold else v.captionTextStyle.fontWeight,
            ),
            textAlign = TextAlign.Center,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RecordingChipRow(content: @Composable (itemModifier: Modifier, singleRow: Boolean) -> Unit) {
    val v = LocalEsvVisuals.current
    val singleRow = LocalDensity.current.fontScale <= 1.3f
    if (singleRow) {
        Row(
            Modifier.fillMaxWidth()
                .background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            content(Modifier.weight(1f), true)
        }
    } else {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
            verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
        ) {
            content(Modifier, false)
        }
    }
}
