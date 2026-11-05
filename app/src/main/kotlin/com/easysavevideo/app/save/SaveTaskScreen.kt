package com.easysavevideo.app.save

import com.easysavevideo.library.MediaLifecycle
import com.easysavevideo.app.library.destination.OrdinaryDestinationHistory

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.Alignment
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import com.easysavevideo.app.ui.responsivePaneLayout
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.Color
import com.easysavevideo.app.ui.EsvAppDialog
import com.easysavevideo.app.ui.LocalPrivateInputAdmission
import com.easysavevideo.app.ui.LocalPrivatePresentation
import com.easysavevideo.app.ui.CapturedPrivateActions
import com.easysavevideo.app.browser.SystemBrowserHost
import com.easysavevideo.app.theme.*
import androidx.compose.ui.res.stringResource
import com.easysavevideo.app.R
import com.easysavevideo.app.recording.recordingAudioOutcomeResource
import com.easysavevideo.app.recording.recordingStopReasonResource
import com.easysavevideo.core.model.TaskState
import com.easysavevideo.core.model.TaskMethod
import com.easysavevideo.save.*
import java.net.URI

@Composable
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
fun SaveTaskScreen(
    runtime: AndroidSaveRuntime,
    browser: SystemBrowserHost,
    onRecord: (() -> Unit)? = null,
    onPreview: ((SaveRecord) -> Unit)? = null,
    onLibrary: (() -> Unit)? = null,
    onBrowser: (() -> Unit)? = null,
    onBack: () -> Unit,
    canOpenBrowserForAuthentication: () -> Boolean = { false },
    recoveryIsCurrent: (AndroidSaveRuntime) -> Boolean = { false },
    canAct: () -> Boolean,
) {
    val v = LocalEsvVisuals.current
    val inputAdmission = LocalPrivateInputAdmission.current
    val privateMode = LocalPrivatePresentation.current
    val actions = remember(runtime, browser, privateMode, inputAdmission, canAct) {
        CapturedPrivateActions(privateMode, inputAdmission, canAct)
    }
    DisposableEffect(actions) { onDispose { actions.close() } }
    val taskAdmission = remember(actions) { actions::isCurrent }
    val currentRecoveryAdmission by rememberUpdatedState(recoveryIsCurrent)
    val recoveryAction = remember(runtime) { runtime.recoveryRetryAction { currentRecoveryAdmission(runtime) } }
    DisposableEffect(recoveryAction) { onDispose { recoveryAction.close() } }
    var showLimits by rememberSaveable { mutableStateOf(false) }
    var historyOpen by rememberSaveable { mutableStateOf(false) }
    var selectedTaskId by rememberSaveable { mutableStateOf<String?>(null) }
    // Until the user picks a tab, open the in-progress tab whenever any task is still active.
    var tabChoice by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val showActive = tabChoice ?: runtime.records.any { taskIsActive(it.task.state) }
    val listState = rememberLazyListState()
    val headerScroll = rememberScrollState()
    val detailScroll = remember(selectedTaskId) { androidx.compose.foundation.ScrollState(0) }
    val detail = selectedTaskDetail(runtime.records, selectedTaskId)
    CompositionLocalProvider(LocalPrivateInputAdmission provides taskAdmission) {
    BackHandler(onBack = { actions.run(onBack) })
    val header: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
            // PPT 12: title, then one compact row of the existing exits instead of three full-width buttons.
            EsvText(stringResource(R.string.flow_savetaskscreen_0), style = v.titleTextStyle)
            // Wraps instead of scrolling so no exit is pushed off narrow screens (V3 acceptance).
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                TextButton(onClick = { actions.run(onBack) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(com.easysavevideo.app.ui.EsvGlyphs.chevronStart, contentDescription = null, Modifier.size(v.iconSize))
                    Text(stringResource(R.string.flow_savetaskscreen_1))
                }
                onLibrary?.let { open -> TextButton(onClick = { actions.run(open) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(com.easysavevideo.app.ui.EsvGlyphs.library, contentDescription = null, Modifier.size(v.iconSize))
                    Text(stringResource(R.string.flow_savetaskscreen_2), modifier = Modifier.padding(start = v.spacingExtraSmall))
                } }
                onRecord?.let { open -> TextButton(onClick = { actions.run(open) }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(com.easysavevideo.app.ui.EsvGlyphs.record, contentDescription = null, Modifier.size(v.iconSize))
                    Text(stringResource(R.string.flow_savetaskscreen_3), modifier = Modifier.padding(start = v.spacingExtraSmall))
                } }
            }
            // The free/access note stays one tap away with the other limits.
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                TextButton(onClick = { actions.run { showLimits = !showLimits } }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(if (showLimits) R.string.flow_limits_hide else R.string.flow_limits_show))
                }
                // The copy history is folded by default so the task list starts near the top; a pending notice keeps it open.
                if (runtime.destinations != null) TextButton(onClick = { actions.run { historyOpen = !historyOpen } }, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(R.string.ordinary_destination_history_title))
                }
            }
            if (showLimits) EsvText(stringResource(R.string.flow_savetaskscreen_4), style = v.captionTextStyle, color = v.colors.muted)
            if (showLimits) {
            EsvText(stringResource(R.string.flow_savetaskscreen_5), style = v.captionTextStyle, color = v.colors.muted)
            EsvText(stringResource(R.string.flow_savetaskscreen_6), style = v.captionTextStyle, color = v.colors.muted)
            EsvText(stringResource(R.string.flow_savetaskscreen_7), style = v.captionTextStyle, color = v.colors.muted)
            EsvText(stringResource(R.string.flow_savetaskscreen_8), style = v.captionTextStyle, color = v.colors.muted)
            EsvText(stringResource(R.string.flow_savetaskscreen_9), style = v.captionTextStyle, color = v.colors.muted)
            }
            if (runtime.draining) EsvText(if (runtime.networkDraining) stringResource(R.string.final_copy_46)
                else stringResource(R.string.final_copy_47), color = v.colors.error)
            runtime.notice?.let { text ->
                EsvText(saveRuntimeNoticeText(text), color = v.colors.error)
                EsvButton(stringResource(R.string.flow_savetaskscreen_10), onClick = { actions.run(runtime::dismissNotice) })
            }
            SaveMethodAlternativeFeedback(runtime)
            // Independent of records/counts: a failed journal snapshot must not hide local repair.
            // PPT 14: recovery results are grouped in one titled notice; actions are unchanged.
            if (runtime.pendingSaveRecoveries.isNotEmpty() || runtime.recoveryCancelTaskIds.isNotEmpty())
                EsvText(stringResource(R.string.task_v3_recovery_title), style = v.sectionTextStyle)
            runtime.pendingSaveRecoveries.forEach { ticket ->
                EsvText(stringResource(R.string.save_recovery_failed, ticket.taskId.take(8)), color = v.colors.error)
                EsvButton(stringResource(R.string.save_recovery_retry), onClick = { actions.run { recoveryAction.invoke(ticket) } },
                    enabled = ticket.taskId !in runtime.pendingCommands)
                EsvButton(stringResource(R.string.flow_savetaskscreen_21), onClick = { actions.run { recoveryAction.cancel(ticket.taskId, runtime::cancel) } },
                    enabled = ticket.taskId !in runtime.pendingCommands)
            }
            runtime.recoveryCancelTaskIds.forEach { taskId ->
                EsvText(stringResource(R.string.save_recovery_cancel_pending, taskId.take(8)), color = v.colors.error)
                EsvButton(stringResource(R.string.flow_savetaskscreen_21), onClick = { actions.run { recoveryAction.cancel(taskId, runtime::cancel) } },
                    enabled = taskId !in runtime.pendingCommands)
            }
            runtime.destinations?.let { destinations ->
                if (historyOpen || destinations.notice != null) OrdinaryDestinationHistory(destinations)
            }
            if (!runtime.ready) EsvText(stringResource(R.string.flow_savetaskscreen_11))
            else if (runtime.records.isEmpty()) EsvText(stringResource(R.string.flow_savetaskscreen_12))
        }
    }
    EsvBackdrop(Modifier.fillMaxSize()) {
      BoxWithConstraints(Modifier.fillMaxSize().imePadding().padding(v.spacingMedium)) {
        val layout = responsivePaneLayout(maxWidth.value, maxHeight.value, LocalDensity.current.fontScale, v.spacingMedium.value)
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
          // Phones open one task's details in place of the list (PPT 13); wide windows show both (PPT 14).
          val phoneDetail = !layout.split && detail != null
          BackHandler(enabled = phoneDetail) { actions.run { selectedTaskId = null } }
          if (!phoneDetail) Column(Modifier.fillMaxWidth().heightIn(max = layout.headerMaxHeightDp.dp).verticalScroll(headerScroll)) { header() }
          Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
            val listModifier = if (layout.split) Modifier.width(layout.sideWidthDp.dp).fillMaxHeight() else Modifier.fillMaxSize()
            val activeCount = runtime.records.count { taskIsActive(it.task.state) }
            val shown = runtime.records.filter { taskIsActive(it.task.state) == showActive }
            if (phoneDetail) Column(Modifier.fillMaxSize().verticalScroll(detailScroll), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
              TextButton(onClick = { actions.run { selectedTaskId = null } }, modifier = Modifier.heightIn(min = 48.dp)) {
                Icon(com.easysavevideo.app.ui.EsvGlyphs.chevronStart, contentDescription = null, Modifier.size(v.iconSize))
                Text(stringResource(R.string.task_v3_back_to_list))
              }
              SaveTaskDetail(detail!!, runtime, browser, onRecord, onPreview, onBrowser, canOpenBrowserForAuthentication)
            } else LazyColumn(listModifier, state = listState, verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
              // PPT 12 tabs: in progress versus finished; counts come from the repository records.
              item(key = "esv:task-tabs") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                  FilterChip(selected = showActive, onClick = { actions.run { tabChoice = true } }, modifier = Modifier.heightIn(min = 48.dp),
                    label = { Text(stringResource(R.string.task_v3_tab_active, activeCount)) },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = v.colors.accent, selectedLabelColor = v.colors.onAccent))
                  FilterChip(selected = !showActive, onClick = { actions.run { tabChoice = false } }, modifier = Modifier.heightIn(min = 48.dp),
                    label = { Text(stringResource(R.string.task_v3_tab_done, runtime.records.size - activeCount)) },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = v.colors.accent, selectedLabelColor = v.colors.onAccent))
                }
              }
              if (runtime.ready && runtime.records.isNotEmpty() && shown.isEmpty()) item(key = "esv:task-empty") {
                EsvText(stringResource(R.string.task_v3_empty_tab), style = v.captionTextStyle, color = v.colors.muted)
              }
              items(shown, key = { it.task.taskId }) { record ->
                TaskListCard(record, selected = record.task.taskId == selectedTaskId,
                  onSelect = { actions.run { selectedTaskId = record.task.taskId } })
              }
            }
            if (layout.split) Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(detailScroll), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
              EsvText(stringResource(R.string.task_detail_heading), style = v.sectionTextStyle)
              if (detail != null) SaveTaskDetail(detail, runtime, browser, onRecord, onPreview, onBrowser, canOpenBrowserForAuthentication)
              else EsvText(stringResource(if (selectedTaskId == null) R.string.task_detail_empty else R.string.task_detail_unavailable))
              if (selectedTaskId != null) EsvButton(stringResource(R.string.task_detail_clear), onClick = { actions.run { selectedTaskId = null } })
            }
          }
        }
      }
    }
    }
}

@Composable
private fun SaveTaskDetail(record: SaveRecord, runtime: AndroidSaveRuntime, browser: SystemBrowserHost,
    onRecord: (() -> Unit)?, onPreview: ((SaveRecord) -> Unit)?, onBrowser: (() -> Unit)?,
    canOpenBrowserForAuthentication: () -> Boolean) {
    val admission = LocalPrivateInputAdmission.current
    val v = LocalEsvVisuals.current
    Column(Modifier.fillMaxWidth().background(v.colors.surface, RoundedCornerShape(v.cardCorner)).padding(v.spacingMedium),
        verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        EsvText("${stringResource(taskMethodTextResource(record.request.method))} · ${stringResource(taskStateTextResource(record))}", style = v.titleTextStyle)
        EsvText(stringResource(R.string.flow_task_id, record.task.taskId.take(8)), style = v.captionTextStyle, color = v.colors.muted)
        // PPT 13: download -> verify -> add to library, then the repository-reported progress.
        TaskStageList(record)
        TaskProgressBlock(record)
        if (record.task.state == TaskState.SUCCEEDED) {
            runtime.discoverySaveOutcomes[record.task.taskId]?.let { outcome ->
                EsvText(stringResource(saveDiscoveryOutcomeResource(outcome.history)), style = v.captionTextStyle, color = v.colors.muted)
            }
            val evidence = record.verification
            val disposition = record.receipt?.let { runtime.mediaDispositions[it.mediaId] }
            EsvText(when (disposition) {
                MediaLifecycle.READY -> stringResource(R.string.flow_disposition_ready)
                MediaLifecycle.DELETE_PENDING -> stringResource(R.string.flow_disposition_pending)
                MediaLifecycle.DELETED -> stringResource(R.string.flow_disposition_deleted)
                null -> stringResource(R.string.flow_disposition_unknown)
            })
            if (evidence != null) EsvText(stringResource(R.string.save_display_verified,
                saveSizeText(evidence.sizeBytes), saveResolutionText(evidence.width, evidence.height),
                saveSecondsText(evidence.durationMillis / 1000), saveAudioTracksText(evidence.audioTrackCount)), style = v.captionTextStyle)
            onPreview?.let { preview -> EsvButton(stringResource(R.string.flow_savetaskscreen_16), onClick = { if (admission()) preview(record) }, enabled = disposition == MediaLifecycle.READY && runtime.currentRecordingId == null && !runtime.draining) }
            EsvText(stringResource(R.string.flow_savetaskscreen_17), style = v.captionTextStyle, color = v.colors.muted)
        } else if (record.task.state in setOf(TaskState.RUNNING, TaskState.WAITING_USER, TaskState.QUEUED)) {
            val checkpoint = record.checkpoint
            val bytes = record.transfer?.bytesOnDisk
            EsvText(if (bytes != null) {
                    stringResource(R.string.flow_output_pending, saveSizeText(bytes))
                }
                else if (checkpoint != null) stringResource(R.string.flow_transfer_progress, saveSizeText(checkpoint.offset), saveSizeText(checkpoint.totalBytes))
                else if (record.request.method == TaskMethod.RECORD) stringResource(R.string.flow_record_progress)
                else stringResource(R.string.flow_progress_unknown), style = v.captionTextStyle)
        }
        record.transfer?.recordingExpectation?.let { recording ->
            EsvText(stringResource(R.string.save_display_recording,
                saveDurationText(recording.effectiveDurationUs),
                saveResolutionText(recording.actualProfile.width, recording.actualProfile.height)), style = v.captionTextStyle)
            EsvText(stringResource(recordingAudioOutcomeResource(recording.audioOutcome)), style = v.captionTextStyle)
            EsvText(stringResource(recordingStopReasonResource(recording.stopReason)), style = v.captionTextStyle)
        }
        if (record.request.method == TaskMethod.RECORD && !record.task.state.isTerminal) onRecord?.let { open ->
            EsvButton(stringResource(R.string.flow_savetaskscreen_19), onClick = { if (admission()) open() })
        }
        record.error?.let { EsvText(stringResource(saveFailureTextResource(it)), color = v.colors.error, style = v.captionTextStyle) }
        SaveFailureGuidance(record, runtime, onBrowser)
        SaveAuthenticationGuidance(record, runtime, onBrowser, canOpenBrowserForAuthentication)
        SaveAuthenticationOriginGuidance(record, runtime, browser, onBrowser, canOpenBrowserForAuthentication)
        if (record.task.state == TaskState.WAITING_USER) EsvText(if (record.request.method == TaskMethod.RECORD && record.transfer == null)
            stringResource(R.string.final_copy_48)
        else when (record.waitReason) {
            SaveWaitReason.BACKGROUND -> stringResource(R.string.final_copy_49)
            SaveWaitReason.AUTHENTICATION -> stringResource(R.string.final_copy_50)
            SaveWaitReason.NETWORK -> stringResource(if (record.error == SaveError.WIFI_REQUIRED) {
                if (record.request.method == TaskMethod.STREAM && record.transfer == null) R.string.save_wifi_stream_wait else R.string.save_wifi_required
            } else R.string.final_copy_51)
            SaveWaitReason.STORAGE -> stringResource(R.string.final_copy_52)
            else -> stringResource(R.string.final_copy_53)
        }, style = v.captionTextStyle)
        if (record.task.taskId in runtime.pendingCommands) EsvText(stringResource(R.string.flow_savetaskscreen_20), style = v.captionTextStyle)
        Column(verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            if (record.task.state == TaskState.WAITING_USER &&
                (record.request.method != TaskMethod.RECORD || record.transfer != null)) EsvButton(stringResource(if (record.request.method == TaskMethod.RECORD) R.string.flow_reverify else R.string.flow_resume), onClick = { if (admission()) runtime.resume(record.task.taskId, browser) },
                enabled = !runtime.draining && record.task.taskId !in runtime.pendingCommands)
            if (!record.task.state.isTerminal) EsvButton(stringResource(R.string.flow_savetaskscreen_21), onClick = { if (admission()) runtime.cancel(record.task.taskId) },
                enabled = record.task.taskId !in runtime.pendingCommands)
        }
    }
}

@Composable
fun SaveSelectionDialog(runtime: AndroidSaveRuntime, browser: SystemBrowserHost) {
    val request = runtime.currentSelectionPresentationIdentity ?: return
    if (runtime.preparingStream || runtime.hlsPreparation != null) {
        HlsSelectionDialog(runtime, request)
        return
    }
    if (runtime.selection == null) return
    EsvAppDialog(request, { runtime.currentSelectionPresentationIdentity === request }, runtime::dismissSelection) {
        SaveSelectionPanel(runtime, browser, Modifier.heightIn(max = 680.dp), SaveSelectionPresentation.FLOATING)
    }

}
enum class SaveSelectionPresentation { INLINE, FLOATING }
internal data class SaveSelectionVisuals(val background: Color, val corner: Dp, val padding: Dp)
internal fun saveSelectionVisuals(v: EsvComposeVisuals, presentation: SaveSelectionPresentation) = when (presentation) {
    SaveSelectionPresentation.INLINE -> SaveSelectionVisuals(v.colors.surface, v.cardCorner, v.spacingMedium)
    SaveSelectionPresentation.FLOATING -> SaveSelectionVisuals(v.colors.elevated, v.sheetCorner, v.spacingExtraLarge)
}

@Composable
fun SaveSelectionPanel(runtime: AndroidSaveRuntime, browser: SystemBrowserHost, modifier: Modifier = Modifier,
    presentation: SaveSelectionPresentation = SaveSelectionPresentation.INLINE, onRecord: (() -> Unit)? = null) {
    val v = LocalEsvVisuals.current
    val selection = runtime.selection ?: return
    val admission = LocalPrivateInputAdmission.current
    fun ownsSelection() = admission() && runtime.selection === selection &&
        runtime.currentSelectionPresentationIdentity === selection
    val panel = saveSelectionVisuals(v, presentation)
    Column(modifier.fillMaxWidth().background(panel.background, RoundedCornerShape(panel.corner))
        .verticalScroll(rememberScrollState()).padding(panel.padding), verticalArrangement = Arrangement.spacedBy(v.spacingCompact)) {
        EsvText(stringResource(R.string.flow_savetaskscreen_22), style = v.titleTextStyle)
        // One line by default; the full candidate and access notes stay one tap away.
        var notesOpen by remember(selection) { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            EsvText(stringResource(R.string.save_v2_disclaimer_short), style = v.captionTextStyle, color = v.colors.muted,
                modifier = Modifier.weight(1f))
            TextButton(onClick = { notesOpen = !notesOpen }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(if (notesOpen) R.string.save_v2_learn_less else R.string.save_v2_learn_more))
            }
        }
        if (notesOpen) {
            EsvText(stringResource(R.string.flow_savetaskscreen_23), style = v.captionTextStyle, color = v.colors.muted)
            EsvText(stringResource(R.string.flow_savetaskscreen_24), style = v.captionTextStyle, color = v.colors.muted)
        }
        // PPT 10: one card per detected media; each states its method, Free / Save Pro, and that size is unknown.
        selection.candidates.forEach { candidate ->
            Column(Modifier.fillMaxWidth().border(v.borderWidth, v.colors.border, RoundedCornerShape(v.cardCorner))
                .background(v.colors.surface, RoundedCornerShape(v.cardCorner)).padding(v.spacingSmall),
                verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                    Icon(if (candidate.method == TaskMethod.STREAM) com.easysavevideo.app.ui.EsvGlyphs.link else com.easysavevideo.app.ui.EsvGlyphs.download,
                        contentDescription = null, Modifier.size(v.iconSize), tint = v.colors.accent)
                    EsvText(pageSaveCandidateLabel(candidate.displayIndices), style = v.bodyTextStyle, modifier = Modifier.weight(1f))
                    SaveTierBadge(candidate.method)
                }
                EsvText(stringResource(R.string.save_display_candidate,
                    URI(candidate.url.value).host ?: stringResource(R.string.final_copy_54),
                    if (candidate.width != null && candidate.height != null) saveResolutionText(candidate.width, candidate.height)
                        else stringResource(R.string.final_copy_55),
                    candidate.durationMillis?.let { saveSecondsText(it / 1000) } ?: stringResource(R.string.final_copy_56)),
                    style = v.captionTextStyle, color = v.colors.muted)
                EsvText(stringResource(R.string.save_v2_size_unknown), style = v.captionTextStyle, color = v.colors.muted)
                EsvButton(when {
                    candidate.protected -> stringResource(R.string.final_copy_57)
                    !candidate.supported -> stringResource(R.string.final_copy_58)
                    runtime.isSaveMethodDisabled(candidate.method) -> stringResource(R.string.save_runtime_notice_method_disabled)
                    !runtime.canSave(candidate.method) -> stringResource(R.string.final_copy_59)
                    !runtime.canStartSave(candidate.method) -> stringResource(R.string.save_runtime_notice_save_unavailable)
                    candidate.method == TaskMethod.STREAM -> stringResource(R.string.final_copy_60)
                    else -> stringResource(R.string.final_copy_61)
                },
                    onClick = { if (ownsSelection() && selection.isCurrent()) runtime.choose(candidate, browser) },
                    enabled = candidate.supported && !candidate.protected && runtime.canStartSave(candidate.method) && ownsSelection() && selection.isCurrent(),
                    modifier = Modifier.fillMaxWidth())
            }
        }
        // The destination is chosen by the existing picker after a method starts; this row only says so.
        Row(Modifier.fillMaxWidth().padding(vertical = v.spacingExtraSmall), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            Icon(com.easysavevideo.app.ui.EsvGlyphs.library, contentDescription = null, Modifier.size(v.iconSize), tint = v.colors.muted)
            Column(Modifier.weight(1f)) {
                EsvText(stringResource(R.string.save_v2_destination_title), style = v.bodyTextStyle)
                EsvText(stringResource(R.string.save_v2_destination_body), style = v.captionTextStyle, color = v.colors.muted)
            }
        }
        EsvText(stringResource(R.string.save_v2_methods_title), style = v.sectionTextStyle)
        listOf(TaskMethod.DIRECT, TaskMethod.STREAM, TaskMethod.RECORD).forEach { method ->
            val available = !runtime.isSaveMethodDisabled(method) && runtime.canSave(method)
            Row(Modifier.fillMaxWidth().border(v.borderWidth, v.colors.border, RoundedCornerShape(v.corner)).padding(v.spacingSmall),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                Column(Modifier.weight(1f)) {
                    EsvText(stringResource(when (method) {
                        TaskMethod.DIRECT -> R.string.save_v2_method_direct
                        TaskMethod.STREAM -> R.string.save_v2_method_stream
                        else -> R.string.save_v2_method_record
                    }), style = v.bodyTextStyle)
                    EsvText(stringResource(when (method) {
                        TaskMethod.DIRECT -> R.string.save_v2_method_direct_body
                        TaskMethod.STREAM -> R.string.save_v2_method_stream_body
                        else -> R.string.save_v2_method_record_body
                    }), style = v.captionTextStyle, color = v.colors.muted)
                    EsvText(stringResource(when {
                        runtime.isSaveMethodDisabled(method) -> R.string.save_runtime_notice_method_disabled
                        !runtime.canSave(method) -> R.string.final_copy_59
                        else -> R.string.save_v2_available
                    }), style = v.captionTextStyle, color = if (available) v.colors.accent else v.colors.muted)
                }
                SaveTierBadge(method)
            }
            // ③ is never started from here: it opens the existing recording flow (user confirmation, then system grant).
            if (method == TaskMethod.RECORD && onRecord != null) TextButton(onClick = { if (ownsSelection()) { runtime.dismissSelection(); onRecord() } },
                modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.save_v2_open_record)) }
        }
        EsvButton(stringResource(R.string.flow_savetaskscreen_32), onClick = { if (ownsSelection()) runtime.dismissSelection() })
    }
}

/** PPT 10/34 marking: ① is free; ② and ③ belong to Save Pro. Display only; access checks stay in the runtime. */
@Composable
internal fun SaveTierBadge(method: TaskMethod) {
    val v = LocalEsvVisuals.current
    val free = method == TaskMethod.DIRECT
    Box(Modifier.border(v.borderWidth, v.colors.accent, RoundedCornerShape(v.corner))
        .background(if (free) v.colors.accent else v.colors.surface, RoundedCornerShape(v.corner))
        .padding(horizontal = v.spacingSmall, vertical = v.spacingExtraSmall)) {
        EsvText(stringResource(if (free) R.string.save_v2_free else R.string.save_v2_pro), style = v.captionTextStyle,
            color = if (free) v.colors.onAccent else v.colors.accent, maxLines = 1)
    }
}
@Composable
private fun HlsSelectionDialog(runtime: AndroidSaveRuntime, request: Any) {
    val v = LocalEsvVisuals.current
    val prepared = runtime.hlsPreparation
    EsvAppDialog(request, { runtime.currentSelectionPresentationIdentity === request }, runtime::dismissSelection) {
        val admission = LocalPrivateInputAdmission.current
        fun ownsPreparation() = admission() && runtime.currentSelectionPresentationIdentity === request &&
            runtime.hlsPreparation === prepared
        Column(Modifier.fillMaxWidth().heightIn(max = 680.dp).background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
            .verticalScroll(rememberScrollState()).padding(v.spacingLarge), verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
            EsvText(stringResource(R.string.flow_savetaskscreen_26), style = v.titleTextStyle)
            EsvText(stringResource(R.string.flow_savetaskscreen_27), style = v.captionTextStyle)
            if (prepared == null) EsvText(stringResource(R.string.flow_savetaskscreen_28))
            else {
                if (runtime.alternativePrepared) EsvText(stringResource(R.string.save_alternative_ready), style = v.captionTextStyle)
                EsvText(stringResource(R.string.save_display_hls_budget, saveSizeText(prepared.bytesTransferred)), style = v.captionTextStyle)
                if (prepared.directMedia) EsvButton(stringResource(R.string.flow_savetaskscreen_30), onClick = { if (ownsPreparation()) runtime.chooseHlsVariant(null) },
                    enabled = ownsPreparation() && runtime.canStartSave(TaskMethod.STREAM))
                prepared.variants.forEach { variant ->
                    val metadata = variant.metadata
                    val width = metadata.width
                    val height = metadata.height
                    val size = if (width != null && height != null) saveResolutionText(width, height)
                        else stringResource(R.string.save_display_resolution_undeclared)
                    EsvButton(stringResource(R.string.save_display_hls_variant,
                        saveIntegerText(variant.index.toLong() + 1), size, saveIntegerText(metadata.bandwidth / 1000)),
                        onClick = { if (ownsPreparation()) runtime.chooseHlsVariant(variant.identity) },
                        enabled = ownsPreparation() && runtime.canStartSave(TaskMethod.STREAM))
                }
            }
            EsvButton(stringResource(R.string.flow_savetaskscreen_32), onClick = { if (ownsPreparation()) runtime.dismissSelection() })
        }
    }
}

internal fun saveMethodLabel(method: TaskMethod): String = when (method) {
    TaskMethod.BROWSER -> "浏览任务"
    TaskMethod.DIRECT -> "① 直接下载"
    TaskMethod.STREAM -> "② 流媒体"
    TaskMethod.RECORD -> "③ 录制"
    TaskMethod.EDIT -> "编辑任务"
}
internal fun saveExecutionLabel(method: TaskMethod): String = when (method) {
    TaskMethod.BROWSER -> "浏览处理中"
    TaskMethod.DIRECT -> "下载中"
    TaskMethod.STREAM -> "下载 / 封装中"
    TaskMethod.RECORD -> "录制会话处理中"
    TaskMethod.EDIT -> "编辑处理中"
}
internal fun saveArtifactProgressLabel(method: TaskMethod, size: String): String = when (method) {
    TaskMethod.DIRECT -> "已传输 $size，等待验证或提交。"
    TaskMethod.STREAM -> "已生成 $size 的独立 MP4，等待验证或提交。"
    TaskMethod.RECORD -> "已关闭 $size 的录制 MP4，等待验证或提交；尚未保存成功。"
    TaskMethod.BROWSER, TaskMethod.EDIT -> "已准备 $size，等待验证或提交。"
}

internal fun taskLabel(record: SaveRecord): String = when (record.task.state) {
    TaskState.QUEUED -> "排队中"
    TaskState.RUNNING -> when (record.phase) {
        SavePhase.PREPARING -> "准备中"
        SavePhase.EXECUTING -> saveExecutionLabel(record.request.method)
        SavePhase.NORMALIZING -> "本地格式规范化中"
        SavePhase.ADOPTING -> "准备验证规范化输出"
        SavePhase.VERIFYING -> "本地验证中"
        SavePhase.COMMITTING -> "提交中"
        SavePhase.CLEANUP -> "收尾中"
        SavePhase.CANCELLING -> "正在取消"
        else -> "处理中"
    }
    TaskState.WAITING_USER -> "等待操作"
    TaskState.INTERRUPTED -> "已中断"
    TaskState.SUCCEEDED -> "完成"
    TaskState.FAILED -> "失败"
    TaskState.CANCELLED -> "已取消"
}
