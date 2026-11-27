package com.easysavevideo.app.save

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*
import com.easysavevideo.app.ui.EsvGlyphs
import com.easysavevideo.core.model.TaskMethod
import com.easysavevideo.core.model.TaskState
import com.easysavevideo.save.SaveRecord
import java.util.Locale

/** Scenic SkinKit wave thumbnail used by task list cards (PPT 12) and task detail header (PPT 13). */
@Composable
internal fun TaskVisualThumbnail(method: TaskMethod, failed: Boolean, modifier: Modifier = Modifier) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.corner)
    val tint = if (failed) v.colors.error else v.colors.accent
    val skyBrush = Brush.verticalGradient(listOf(v.colors.surface, tint.copy(alpha = 0.22f)))
    val waveBack = tint.copy(alpha = 0.18f)
    val waveFront = tint.copy(alpha = 0.34f)
    Box(
        modifier
            .clip(shape)
            .background(skyBrush, shape)
            .border(v.borderWidth, tint.copy(alpha = 0.24f), shape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            val back = Path().apply {
                moveTo(0f, h * 0.56f)
                cubicTo(w * 0.30f, h * 0.40f, w * 0.66f, h * 0.72f, w, h * 0.48f)
                lineTo(w, h)
                lineTo(0f, h)
                close()
            }
            drawPath(back, color = waveBack)
            val front = Path().apply {
                moveTo(0f, h * 0.74f)
                cubicTo(w * 0.36f, h * 0.86f, w * 0.72f, h * 0.62f, w, h * 0.72f)
                lineTo(w, h)
                lineTo(0f, h)
                close()
            }
            drawPath(front, color = waveFront)
        }
        Box(
            Modifier.size(30.dp).background(v.colors.surface.copy(alpha = 0.84f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(taskMethodGlyph(method), contentDescription = null, Modifier.size(16.dp), tint = tint)
        }
    }
}

/** PPT 12 list card: method, date/time, source URL, repository state and progress. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun TaskListCard(
    record: SaveRecord,
    selected: Boolean,
    onSelect: () -> Unit,
    fileName: String? = null,
    createdAtMillis: Long? = null,
    sourceUrl: String? = null,
    onOpenSourceUrl: ((String) -> Unit)? = null,
    multiSelect: Boolean = false,
    checked: Boolean = false,
    onLongSelect: (() -> Unit)? = null,
) {
    val v = LocalEsvVisuals.current
    val dateFormat = LocalEsvDateFormat.current
    val locales = LocalConfiguration.current.locales
    val locale = if (locales.isEmpty) Locale.ROOT else locales[0]
    val formattedDate = createdAtMillis?.takeIf { it > 0L }?.let { formatEsvDateTime(it, dateFormat, locale) }.orEmpty()
    val label = stringResource(R.string.task_v3_open)
    val longLabel = stringResource(R.string.task_v3_long_press_delete)
    val openSourceDesc = stringResource(R.string.task_v8_open_source_mode1_desc)
    val failed = record.task.state == TaskState.FAILED ||
        (record.task.state == TaskState.WAITING_USER && (record.error != null || (record.request.method == TaskMethod.RECORD && record.transfer == null)))
    val highlighted = if (multiSelect) checked else selected
    Row(Modifier.fillMaxWidth()
        .border(if (highlighted) 2.dp else v.borderWidth, if (highlighted) v.colors.accent else v.colors.border.copy(alpha = 0.18f), RoundedCornerShape(v.cardCorner))
        .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
        .combinedClickable(
            onClickLabel = label,
            onLongClickLabel = if (multiSelect) null else longLabel,
            role = if (multiSelect) Role.Checkbox else Role.Button,
            onClick = onSelect,
            onLongClick = if (multiSelect) null else onLongSelect,
        )
        .semantics {
            if (multiSelect) toggleableState = ToggleableState(checked) else this.selected = selected
        }
        .padding(horizontal = v.spacingCompact, vertical = v.spacingCompact),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        if (multiSelect) {
            Box(
                Modifier.size(22.dp)
                    .background(if (checked) v.colors.accent else v.colors.surface, CircleShape)
                    .border(v.borderWidth.coerceAtLeast(1.dp), if (checked) v.colors.accent else v.colors.border, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (checked) Icon(EsvGlyphs.check, null, Modifier.size(14.dp), tint = v.colors.onAccent)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                EsvText(
                    text = fileName ?: stringResource(taskMethodTextResource(record.request.method)),
                    style = esvCompactBodyStyle().copy(fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                )
                val badgeBg = when {
                    failed -> v.colors.error.copy(alpha = 0.10f)
                    record.task.state == TaskState.SUCCEEDED -> v.colors.accent.copy(alpha = 0.12f)
                    else -> v.colors.elevated
                }
                val badgeFg = when {
                    failed -> v.colors.error
                    record.task.state == TaskState.SUCCEEDED -> v.colors.text
                    else -> v.colors.muted
                }
                Box(
                    Modifier.background(badgeBg, RoundedCornerShape(v.sheetCorner))
                        .padding(horizontal = v.spacingSmall, vertical = 2.dp),
                ) {
                    EsvText(stringResource(taskStateTextResource(record)), style = esvChipStyle(), maxLines = 1, color = badgeFg)
                }
                if (!multiSelect) Icon(EsvGlyphs.more, contentDescription = null, modifier = Modifier.size(16.dp), tint = v.colors.muted)
            }
            val methodLabel = stringResource(taskMethodTextResource(record.request.method))
            val metaLine = when {
                fileName != null && formattedDate.isNotEmpty() -> "$methodLabel · $formattedDate"
                fileName != null -> methodLabel
                formattedDate.isNotEmpty() -> formattedDate
                else -> ""
            }
            if (metaLine.isNotEmpty()) {
                EsvText(
                    metaLine,
                    style = v.captionTextStyle,
                    color = v.colors.muted,
                    maxLines = 1,
                )
            }
            val hasSourceUrl = !sourceUrl.isNullOrBlank()
            val canOpenSource = hasSourceUrl && !multiSelect && onOpenSourceUrl != null
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(v.corner))
                    .then(
                        if (canOpenSource) {
                            Modifier
                                .background(v.colors.accent.copy(alpha = 0.08f), RoundedCornerShape(v.corner))
                                .clickable(role = Role.Button, onClickLabel = openSourceDesc) {
                                    onOpenSourceUrl?.invoke(sourceUrl!!)
                                }
                                .semantics { contentDescription = openSourceDesc }
                                .padding(horizontal = 6.dp, vertical = 4.dp)
                        } else {
                            Modifier.padding(vertical = 2.dp)
                        },
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = EsvGlyphs.link,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = if (canOpenSource) v.colors.accent else v.colors.muted,
                )
                Text(
                    text = if (hasSourceUrl) {
                        stringResource(R.string.task_v8_source_url_prefix, sourceUrl!!)
                    } else {
                        stringResource(R.string.task_v8_source_url_unknown)
                    },
                    style = v.captionTextStyle.copy(
                        color = if (canOpenSource) v.colors.accent else v.colors.muted,
                        fontWeight = if (canOpenSource) FontWeight.Medium else FontWeight.Normal,
                        textDirection = TextDirection.Ltr,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            // Finished cards repeat only the repository's verification evidence; nothing is estimated.
            if (record.task.state == TaskState.SUCCEEDED) record.verification?.let { evidence ->
                EsvText(stringResource(R.string.save_display_verified, saveSizeText(evidence.sizeBytes), saveResolutionText(evidence.width, evidence.height),
                    saveSecondsText(evidence.durationMillis / 1000), saveAudioTracksText(evidence.audioTrackCount)), style = v.captionTextStyle, maxLines = 1)
            }
            TaskProgressBlock(record)
        }
    }
}

/**
 * PPT 12/13 progress. A percentage only when the repository reports offset and total; otherwise an
 * indeterminate bar while running and plain stage text. No percentage is ever estimated.
 */
@Composable
internal fun TaskProgressBlock(record: SaveRecord) {
    val v = LocalEsvVisuals.current
    if (record.task.state.isTerminal) return
    val checkpoint = record.checkpoint
    val fraction = taskTransferFraction(checkpoint?.offset, checkpoint?.totalBytes)
    val running = record.task.state == TaskState.RUNNING
    val barModifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(v.corner))
    val trackColor = v.colors.border.copy(alpha = 0.25f)
    if (fraction != null) {
        LinearProgressIndicator(progress = { fraction }, modifier = barModifier,
            color = v.colors.accent, trackColor = trackColor)
        EsvText(stringResource(R.string.task_v3_percent, (fraction * 100).toInt()) + " · " +
            stringResource(R.string.flow_transfer_progress, saveSizeText(checkpoint!!.offset), saveSizeText(checkpoint.totalBytes)),
            style = v.captionTextStyle)
    } else if (running) {
        LinearProgressIndicator(modifier = barModifier, color = v.colors.accent, trackColor = trackColor)
    }
}

/** PPT 13 stage list: download, verify, add to library, each with its repository-derived status. */
@Composable
internal fun TaskStageList(record: SaveRecord) {
    val v = LocalEsvVisuals.current
    val stages = taskStages(record.task.state, record.phase, record.transfer?.bytesOnDisk != null)
    Column {
        stages.forEachIndexed { index, (stage, status) ->
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    TaskStageMarker(status)
                    if (index < stages.lastIndex) {
                        Box(Modifier.width(2.dp).height(18.dp).background(
                            if (status == TaskStageStatus.DONE) v.colors.accent else v.colors.border.copy(alpha = 0.30f)))
                    }
                }
                Column(Modifier.padding(bottom = if (index < stages.lastIndex) v.spacingExtraSmall else 0.dp)) {
                    EsvText(stringResource(when (stage) {
                        // A recording task captures its media; it never downloads.
                        TaskStage.TRANSFER -> if (record.request.method == TaskMethod.RECORD) R.string.task_v3_stage_record
                            else R.string.task_v3_stage_transfer
                        TaskStage.VERIFY -> R.string.task_v3_stage_verify
                        TaskStage.PUBLISH -> R.string.task_v3_stage_publish
                    }), style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Medium))
                    EsvText(stringResource(when (status) {
                        TaskStageStatus.PENDING -> R.string.task_v3_status_pending
                        TaskStageStatus.ACTIVE -> R.string.task_v3_status_active
                        TaskStageStatus.WAITING -> if (record.error != null || (record.request.method == TaskMethod.RECORD && record.transfer == null)) {
                            R.string.task_v3_status_failed
                        } else {
                            R.string.flow_status_interrupted
                        }
                        TaskStageStatus.DONE -> R.string.task_v3_status_done
                        TaskStageStatus.FAILED -> R.string.task_v3_status_failed
                        TaskStageStatus.CANCELLED -> R.string.task_v3_status_cancelled
                    }), style = v.captionTextStyle, color = when {
                        status == TaskStageStatus.ACTIVE -> v.colors.accent
                        status == TaskStageStatus.FAILED || (status == TaskStageStatus.WAITING && (record.error != null || (record.request.method == TaskMethod.RECORD && record.transfer == null))) -> v.colors.error
                        else -> v.colors.muted
                    })
                }
            }
        }
    }
}

@Composable
private fun TaskStageMarker(status: TaskStageStatus) {
    val v = LocalEsvVisuals.current
    val size = v.iconSize
    when (status) {
        TaskStageStatus.DONE -> Box(Modifier.size(size).background(v.colors.accent, CircleShape), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Check, contentDescription = null, Modifier.size(size * 0.7f), tint = v.colors.onAccent)
        }
        TaskStageStatus.FAILED, TaskStageStatus.CANCELLED -> Box(Modifier.size(size).border(v.borderWidth * 2, v.colors.error, CircleShape),
            contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Close, contentDescription = null, Modifier.size(size * 0.6f), tint = v.colors.error)
        }
        TaskStageStatus.ACTIVE -> Box(Modifier.size(size).border(v.borderWidth * 3, v.colors.accent, CircleShape))
        TaskStageStatus.WAITING, TaskStageStatus.PENDING -> Box(Modifier.size(size).border(v.borderWidth, v.colors.muted, CircleShape))
    }
}

internal fun taskMethodGlyph(method: TaskMethod) = when (method) {
    TaskMethod.STREAM -> EsvGlyphs.link
    TaskMethod.RECORD -> EsvGlyphs.record
    else -> EsvGlyphs.download
}
