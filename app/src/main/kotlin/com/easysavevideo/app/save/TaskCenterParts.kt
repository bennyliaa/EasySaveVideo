package com.easysavevideo.app.save

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*
import com.easysavevideo.app.ui.EsvGlyphs
import com.easysavevideo.core.model.TaskMethod
import com.easysavevideo.core.model.TaskState
import com.easysavevideo.save.SaveRecord

/** PPT 12 list card: method, repository state and progress. Tapping opens the details; it never acts on the task. */
@Composable
internal fun TaskListCard(record: SaveRecord, selected: Boolean, onSelect: () -> Unit) {
    val v = LocalEsvVisuals.current
    val label = stringResource(R.string.task_v3_open)
    Column(Modifier.fillMaxWidth()
        .border(v.borderWidth, if (selected) v.colors.accent else v.colors.border, RoundedCornerShape(v.cardCorner))
        .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
        .clickable(onClickLabel = label, role = Role.Button, onClick = onSelect)
        .semantics { this.selected = selected }
        .padding(v.spacingMedium), verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            Icon(taskMethodGlyph(record.request.method), contentDescription = null, Modifier.size(v.iconSize), tint = v.colors.accent)
            EsvText(stringResource(taskMethodTextResource(record.request.method)), style = v.bodyTextStyle, modifier = Modifier.weight(1f), maxLines = 1)
            EsvText(stringResource(taskStateTextResource(record)), style = v.captionTextStyle, maxLines = 1,
                color = when (record.task.state) {
                    TaskState.FAILED -> v.colors.error
                    TaskState.SUCCEEDED -> v.colors.accent
                    else -> v.colors.muted
                })
        }
        EsvText(stringResource(R.string.flow_task_id, record.task.taskId.take(8)), style = v.captionTextStyle, color = v.colors.muted)
        // Finished cards repeat only the repository's verification evidence; nothing is estimated.
        if (record.task.state == TaskState.SUCCEEDED) record.verification?.let { evidence ->
            EsvText(stringResource(R.string.save_display_verified, saveSizeText(evidence.sizeBytes), saveResolutionText(evidence.width, evidence.height),
                saveSecondsText(evidence.durationMillis / 1000), saveAudioTracksText(evidence.audioTrackCount)), style = v.captionTextStyle, maxLines = 1)
        }
        TaskProgressBlock(record)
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
    if (fraction != null) {
        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth(),
            color = v.colors.accent, trackColor = v.colors.border)
        EsvText(stringResource(R.string.task_v3_percent, (fraction * 100).toInt()) + " · " +
            stringResource(R.string.flow_transfer_progress, saveSizeText(checkpoint!!.offset), saveSizeText(checkpoint.totalBytes)),
            style = v.captionTextStyle)
    } else if (running) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = v.colors.accent, trackColor = v.colors.border)
    }
}

/** PPT 13 stage list: download, verify, add to library, each with its repository-derived status. */
@Composable
internal fun TaskStageList(record: SaveRecord) {
    val v = LocalEsvVisuals.current
    Column(verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        taskStages(record.task.state, record.phase, record.transfer?.bytesOnDisk != null).forEach { (stage, status) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                TaskStageMarker(status)
                Column {
                    EsvText(stringResource(when (stage) {
                        // A recording task captures its media; it never downloads.
                        TaskStage.TRANSFER -> if (record.request.method == TaskMethod.RECORD) R.string.task_v3_stage_record
                            else R.string.task_v3_stage_transfer
                        TaskStage.VERIFY -> R.string.task_v3_stage_verify
                        TaskStage.PUBLISH -> R.string.task_v3_stage_publish
                    }), style = v.bodyTextStyle)
                    EsvText(stringResource(when (status) {
                        TaskStageStatus.PENDING -> R.string.task_v3_status_pending
                        TaskStageStatus.ACTIVE -> R.string.task_v3_status_active
                        TaskStageStatus.WAITING -> R.string.task_v3_status_waiting
                        TaskStageStatus.DONE -> R.string.task_v3_status_done
                        TaskStageStatus.FAILED -> R.string.task_v3_status_failed
                        TaskStageStatus.CANCELLED -> R.string.task_v3_status_cancelled
                    }), style = v.captionTextStyle, color = when (status) {
                        TaskStageStatus.ACTIVE -> v.colors.accent
                        TaskStageStatus.FAILED -> v.colors.error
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
