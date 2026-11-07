package com.easysavevideo.app.recording

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import com.easysavevideo.app.R
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.easysavevideo.app.theme.*
import com.easysavevideo.app.recording.ui.*
import com.easysavevideo.recording.*
import java.util.Locale

/** UI observes the service-owned capture; it never owns projection, encoder, or output resources. */
@Composable
fun RecordingScreen(
    snapshot: RecordingSnapshot?,
    effectiveDurationUs: Long?,
    consent: RecordingConsentController,
    canStart: Boolean,
    canPauseResume: Boolean,
    onStart: (RecordingAudioChoice) -> String?,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStopAndSave: () -> Unit,
    onDiscard: () -> Unit,
    onBack: () -> Unit,
    notice: String? = null,
    /** State of the save task that owns [snapshot]; a finished capture reports the task outcome, not the capture. */
    sessionTaskState: com.easysavevideo.core.model.TaskState? = null,
    regionSetup: RecordingRegionSetup? = null,
    onStartRegion: ((RecordingAudioChoice, RegionCaptureRecipe) -> String?)? = null,
    segments: RecordingSegmentsPresentation? = null,
    onRetrySegments: (() -> Unit)? = null,
    onDiscardSegments: (() -> Unit)? = null,
    onOpenVerifiedEditor: (() -> Unit)? = null,
    retainedSessionCount: Int = 0,
    onNextSegments: (() -> Unit)? = null,
    onStartAuthorizedPreview: ((RecordingAudioChoice) -> String?)? = null,
    initialSelectionMode: RecordingSelectionMode = RecordingSelectionMode.BASIC,
    onSelectionModeChange: (RecordingSelectionMode) -> Unit = {},
    onCreationSelectionChanged: () -> Unit = {},
) {
    val v = LocalEsvVisuals.current
    var audioChoice by remember { mutableStateOf<RecordingAudioChoice?>(null) }
    var detailsOpen by remember { mutableStateOf(false) }
    var mode by remember(initialSelectionMode) { mutableStateOf(initialSelectionMode) }
    var selectedRecipe by remember { mutableStateOf<RegionCaptureRecipe?>(null) }
    var editingSetup by remember { mutableStateOf<RecordingRegionSetup?>(null) }
    val active = segments?.active ?: (snapshot?.state?.let(::recordingHasActiveSession) == true)
    val selectionCurrent = recordingSelectionIsCurrent(selectedRecipe, regionSetup)
    val advancedMode = mode != RecordingSelectionMode.BASIC
    val previewMode = mode == RecordingSelectionMode.AUTHORIZED_FRAME
    val startAllowed = when (mode) {
        RecordingSelectionMode.BASIC -> canStart
        RecordingSelectionMode.PROPORTIONAL -> regionSetup?.canStart == true && onStartRegion != null && selectionCurrent
        RecordingSelectionMode.AUTHORIZED_FRAME -> regionSetup?.canStart == true && onStartAuthorizedPreview != null
    }
    val showingAdvanced = advancedMode || segments?.active == true
    // V5: a finished session keeps its verified outcome on screen first; setup returns only on an explicit tap.
    val finishedOutcome = !active && recordingOutcomeIsFinal(segments?.phase, if (segments == null) snapshot?.state else null, sessionTaskState)
    var outcomeAcknowledged by remember(segments?.phase, snapshot?.state, sessionTaskState) { mutableStateOf(false) }
    val showOutcomeFirst = finishedOutcome && !outcomeAcknowledged && !consent.requestInFlight
    fun selectMode(next: RecordingSelectionMode) { onCreationSelectionChanged(); mode = next; onSelectionModeChange(next) }
    fun leave() { if (consent.requestInFlight || consent.audioPermissionDenied) consent.cancel(); onBack() }
    fun begin(choice: RecordingAudioChoice) {
        if (!startAllowed || consent.requestInFlight || active) return
        if (previewMode) {
            // The host returns to the browser and waits for its visible draw before consent.
            // Starting consent here would capture this recording-control page instead.
            onStartAuthorizedPreview?.invoke(choice)
            return
        }
        val request = if (advancedMode) selectedRecipe?.takeIf { recordingSelectionIsCurrent(it, regionSetup) }
            ?.let { onStartRegion?.invoke(choice, it) } else onStart(choice)
        request?.let { consent.begin(it, choice == RecordingAudioChoice.INTERNAL) }
    }
    BackHandler(onBack = ::leave)
    EsvBackdrop(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().systemBarsPadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 840.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(v.spacingMedium), verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
                EsvText(stringResource(R.string.advanced_copy_11), style = v.titleTextStyle)
                TextButton(onClick = ::leave, modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(com.easysavevideo.app.ui.EsvGlyphs.chevronStart, contentDescription = null, Modifier.size(v.iconSize))
                    Text(stringResource(R.string.advanced_copy_12))
                }
                Column(Modifier.fillMaxWidth().background(v.colors.surface, RoundedCornerShape(v.corner))
                    .padding(v.spacingMedium), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                    EsvText(stringResource(R.string.advanced_copy_13), style = v.sectionTextStyle)
                    if (showingAdvanced) EsvText(stringResource(R.string.final_copy_65))
                    EsvText(if (showingAdvanced) stringResource(R.string.final_copy_66)
                        else stringResource(R.string.private_record_disclosure, stringResource(R.string.ui_app_name)), style = v.captionTextStyle, color = v.colors.muted)
                    if (!showingAdvanced && android.os.Build.VERSION.SDK_INT <= 32)
                        EsvText(stringResource(R.string.private_record_legacy_recents, stringResource(R.string.ui_app_name)), style = v.captionTextStyle)
                    if (showingAdvanced) {
                        EsvText(stringResource(R.string.final_copy_68), style = v.captionTextStyle)
                        EsvText(if (previewMode) stringResource(R.string.rec7_preview_scope) else stringResource(R.string.final_copy_69), style = v.captionTextStyle)
                        EsvText(stringResource(R.string.final_copy_70), style = v.captionTextStyle, color = v.colors.muted)
                    }
                // PPT 15: scope and audio facts first; the long limits stay one tap away.
                    TextButton(onClick = { detailsOpen = !detailsOpen }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(if (detailsOpen) R.string.rec_v4_details_hide else R.string.rec_v4_details_show))
                    }
                    if (detailsOpen) {
                    EsvText(stringResource(R.string.final_copy_71), style = v.captionTextStyle, color = v.colors.muted)
                    EsvText(stringResource(R.string.final_copy_72), style = v.captionTextStyle, color = v.colors.muted)
                    EsvText(stringResource(R.string.final_copy_73), style = v.captionTextStyle, color = v.colors.muted)
                    EsvText(if (showingAdvanced) stringResource(R.string.rec7_advanced_limits)
                        else stringResource(R.string.private_record_limits), style = v.captionTextStyle, color = v.colors.muted)
                    if (!showingAdvanced) EsvText(stringResource(R.string.private_record_verification_help), style = v.captionTextStyle, color = v.colors.muted)
                    if (showingAdvanced) EsvText(stringResource(R.string.final_copy_74), style = v.captionTextStyle, color = v.colors.muted)
                    }
                }
                if (!active && !consent.requestInFlight && !showOutcomeFirst) {
                    if (regionSetup != null) {
                        EsvText(stringResource(R.string.advanced_copy_14), style = v.sectionTextStyle)
                        // PPT 15: modes as selectable chips (selection state is announced by the chip).
                        RecordingChipRow {
                            RecordingModeChip(stringResource(R.string.final_copy_76), !advancedMode) { selectMode(RecordingSelectionMode.BASIC) }
                            RecordingModeChip(stringResource(R.string.final_copy_77), mode == RecordingSelectionMode.PROPORTIONAL) { selectMode(RecordingSelectionMode.PROPORTIONAL) }
                            if (onStartAuthorizedPreview != null)
                                RecordingModeChip(stringResource(R.string.final_copy_78), previewMode) { selectMode(RecordingSelectionMode.AUTHORIZED_FRAME) }
                        }
                        if (advancedMode) {
                            EsvText(stringResource(R.string.final_copy_79), style = v.captionTextStyle, color = v.colors.muted)
                            regionSetup.unavailableReason?.let { EsvText(it, style = v.captionTextStyle, color = v.colors.error) }
                            if (previewMode) {
                                EsvText(stringResource(R.string.rec7_preview_scope), style = v.captionTextStyle)
                                EsvText(stringResource(R.string.final_copy_80), style = v.captionTextStyle)
                            } else {
                                EsvButton(if (selectionCurrent) stringResource(R.string.final_copy_81) else stringResource(R.string.final_copy_82), { editingSetup = regionSetup },
                                    enabled = regionSetup.geometry != null && regionSetup.scopeEvidence != null, modifier = Modifier.fillMaxWidth())
                                selectedRecipe?.let { selected ->
                                    EsvText(com.easysavevideo.app.recording.ui.localizedRecordingRegionSummary(selected.bounds), style = v.captionTextStyle)
                                    EsvText(com.easysavevideo.app.recording.ui.localizedRecordingEffectiveCropSummary(selected), style = v.captionTextStyle)
                                    if (!selectionCurrent) EsvText(stringResource(R.string.final_copy_83), color = v.colors.error, style = v.captionTextStyle)
                                } ?: EsvText(stringResource(R.string.final_copy_84), style = v.captionTextStyle, color = v.colors.muted)
                            }
                        }
                    }
                    EsvText(stringResource(R.string.advanced_copy_15), style = v.sectionTextStyle)
                    com.easysavevideo.app.ui.DiscoveryRadioGroup {
                        com.easysavevideo.app.ui.DiscoveryRadioRow(stringResource(R.string.final_copy_86), audioChoice == RecordingAudioChoice.INTERNAL, true) {
                            onCreationSelectionChanged(); audioChoice = RecordingAudioChoice.INTERNAL }
                        com.easysavevideo.app.ui.DiscoveryRadioRow(stringResource(R.string.final_copy_88), audioChoice == RecordingAudioChoice.NONE, true) {
                            onCreationSelectionChanged(); audioChoice = RecordingAudioChoice.NONE }
                    }
                    EsvText(stringResource(R.string.rec_v4_mic, stringResource(R.string.ui_app_name)), style = v.captionTextStyle, color = v.colors.muted)
                    // PPT 15: explain the Android consent dialog in the app before the start button raises it.
                    if (!previewMode) RecordingConsentExplanation()
                    if (!(if (advancedMode) regionSetup?.canStart == true else canStart)) EsvText(stringResource(R.string.advanced_copy_16), style = v.captionTextStyle, color = v.colors.muted)
                    // Explicit call: a bound local-function reference was memoized across recompositions and kept
                    // the first composition's startAllowed (false until a region is confirmed), so advanced start did nothing.
                    if (!consent.audioPermissionDenied) EsvButton(if (previewMode) stringResource(R.string.final_copy_89) else stringResource(R.string.final_copy_90), onClick = { audioChoice?.let { begin(it) } },
                        enabled = startAllowed && audioChoice != null, modifier = Modifier.fillMaxWidth())
                    // V6: say exactly why the start control is disabled, next to it. Retained segment groups
                    // never block a new recording (device-checked), so they are not listed as a reason.
                    if (!consent.audioPermissionDenied) recordingStartBlockers(advancedMode, previewMode,
                        if (advancedMode) regionSetup?.canStart == true else canStart, selectionCurrent, audioChoice != null).forEach {
                        EsvText(stringResource(recordingStartBlockerResource(it)), style = v.captionTextStyle, color = v.colors.error)
                    }
                }
                if (consent.requestInFlight) {
                    EsvText(if (consent.waitingForAudio) stringResource(R.string.final_copy_91) else stringResource(R.string.final_copy_92))
                    EsvButton(stringResource(R.string.advanced_copy_17), onClick = consent::cancel)
                }
                if (consent.audioPermissionDenied) {
                    EsvText(stringResource(R.string.advanced_copy_18), color = v.colors.error)
                    EsvButton(stringResource(R.string.rec7_switch_silent, stringResource(com.easysavevideo.app.recording.ui.recordingSelectionModeResource(mode))), onClick = { onCreationSelectionChanged(); audioChoice = RecordingAudioChoice.NONE; begin(RecordingAudioChoice.NONE) },
                        enabled = startAllowed && !consent.requestInFlight)
                    EsvButton(stringResource(R.string.advanced_copy_19), onClick = consent::cancel)
                }
                consent.notice?.let { EsvDiagnosticNotice(stringResource(it)) }
                notice?.let { EsvDiagnosticNotice(it) }
                segments?.let { current ->
                    RecordingSegmentsCard(current, canPauseResume, onPause, onResume, onStopAndSave, onDiscard,
                        onRetrySegments, onDiscardSegments, onOpenVerifiedEditor, retainedSessionCount, onNextSegments)
                }
                if (segments == null) snapshot?.let { current ->
                    Column(Modifier.fillMaxWidth().background(v.colors.surface, RoundedCornerShape(v.corner))
                        .padding(v.spacingMedium), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                        val outcomeTitle = recordingSessionOutcomeTitle(current.state, sessionTaskState)
                        EsvText(stringResource(outcomeTitle ?: recordingStateResource(current.state)), style = v.titleTextStyle)
                        // PPT 16: the effective time from the live session, not a timer.
                        RecordingEffectiveDuration(effectiveDurationUs)
                        EsvText(stringResource(R.string.advanced_copy_20), style = v.captionTextStyle)
                        current.actualProfile?.let { profile ->
                            EsvText(stringResource(R.string.rec7_canvas, profile.width, profile.height, profile.frameRate), style = v.captionTextStyle)
                        }
                        EsvText(effectiveDurationUs?.let { stringResource(R.string.rec7_effective, recordingDurationLabel(it)) }
                            ?: stringResource(R.string.final_copy_93), style = v.captionTextStyle)
                        EsvText(stringResource(recordingAudioStatusResource(current.audioStatus)), style = v.captionTextStyle)
                        EsvText(stringResource(R.string.rec7_resumes, current.effectiveResumeCount), style = v.captionTextStyle)
                        if (current.effectiveResumeCount >= 28) EsvText(
                            if (current.effectiveResumeCount == 32) stringResource(R.string.final_copy_94)
                            else stringResource(R.string.rec7_resumes_near, 32 - current.effectiveResumeCount), color = v.colors.error, style = v.captionTextStyle)
                        (current.outcome as? RecordingOutcome.Completed)?.expectation?.let {
                            EsvText(stringResource(recordingAudioOutcomeResource(it.audioOutcome)), style = v.captionTextStyle)
                        }
                        current.stopReason?.let { EsvText(stringResource(recordingStopReasonResource(it)), style = v.captionTextStyle) }
                        current.error?.let { EsvText(stringResource(recordingErrorResource(it)), style = v.captionTextStyle, color = v.colors.error) }
                        if (current.state == RecordingState.RECORDING) EsvButton(stringResource(R.string.advanced_copy_21), onClick = onPause, enabled = canPauseResume)
                        if (current.state == RecordingState.PAUSED) {
                            if (current.effectiveResumeCount >= 32) EsvButton(stringResource(R.string.advanced_copy_22), onClick = onStopAndSave)
                            else EsvButton(stringResource(R.string.advanced_copy_23), onClick = onResume, enabled = canPauseResume)
                        }
                        if (current.state in setOf(RecordingState.RECORDING, RecordingState.PAUSED) && !canPauseResume)
                            EsvText(stringResource(R.string.final_copy_95), style = v.captionTextStyle, color = v.colors.muted)
                        if (recordingCanStop(current.state)) EsvButton(stringResource(R.string.advanced_copy_24), onClick = onStopAndSave, modifier = Modifier.fillMaxWidth())
                        if (active && current.state != RecordingState.CANCELLING) EsvButton(stringResource(R.string.advanced_copy_25), onClick = onDiscard, modifier = Modifier.fillMaxWidth())
                        if (current.state == RecordingState.CAPTURE_FINISHED) EsvText(stringResource(
                            recordingSessionOutcomeCaption(sessionTaskState) ?: R.string.advanced_copy_26), style = v.captionTextStyle)
                    }
                }
                if (showOutcomeFirst) EsvButton(stringResource(R.string.rec_v5_new_recording), onClick = { outcomeAcknowledged = true },
                    modifier = Modifier.fillMaxWidth())
            }
        }
    }
    editingSetup?.let { opened ->
        RecordingRegionDialog(opened, regionSetup,
            initialBounds = selectedRecipe?.takeIf { it.source == opened.geometry }?.bounds ?: RegionNormalizedRect.FULL,
            enabled = !active && !consent.requestInFlight,
            onConfirm = { selected ->
                if (!active && !consent.requestInFlight && recordingSelectionIsCurrent(selected, regionSetup)) { onCreationSelectionChanged(); selectedRecipe = selected }
                editingSetup = null
            }, onCancel = { editingSetup = null })
    }
}

internal enum class RecordingStartBlocker { CHOOSE_AUDIO, CONFIRM_REGION, NOT_READY }

/** Conditions currently keeping the start control disabled, in the order the user can resolve them. */
internal fun recordingStartBlockers(advancedMode: Boolean, previewMode: Boolean, ready: Boolean,
    selectionCurrent: Boolean, audioChosen: Boolean): List<RecordingStartBlocker> = buildList {
    if (!ready) add(RecordingStartBlocker.NOT_READY)
    if (advancedMode && !previewMode && !selectionCurrent) add(RecordingStartBlocker.CONFIRM_REGION)
    if (!audioChosen) add(RecordingStartBlocker.CHOOSE_AUDIO)
}
internal fun recordingStartBlockerResource(blocker: RecordingStartBlocker): Int = when (blocker) {
    RecordingStartBlocker.CHOOSE_AUDIO -> R.string.rec_v6_blocked_audio
    RecordingStartBlocker.CONFIRM_REGION -> R.string.rec_v6_blocked_region
    RecordingStartBlocker.NOT_READY -> R.string.rec_v6_blocked_ready
}

/** A verified save, or a capture whose owning task reached a terminal state, is the page's final state. */
internal fun recordingOutcomeIsFinal(segmentsPhase: com.easysavevideo.app.recording.ui.RecordingSegmentsPhase?, basicState: RecordingState?,
    task: com.easysavevideo.core.model.TaskState?): Boolean = when {
    segmentsPhase != null -> segmentsPhase == com.easysavevideo.app.recording.ui.RecordingSegmentsPhase.SUCCEEDED
    basicState == RecordingState.CAPTURE_FINISHED -> task in setOf(com.easysavevideo.core.model.TaskState.SUCCEEDED,
        com.easysavevideo.core.model.TaskState.FAILED, com.easysavevideo.core.model.TaskState.CANCELLED)
    else -> false
}

internal fun recordingHasActiveSession(state: RecordingState): Boolean = state in setOf(
    RecordingState.PREPARING, RecordingState.RECORDING, RecordingState.PAUSED,
    RecordingState.RESUMING, RecordingState.STOPPING, RecordingState.FINALIZING,
    RecordingState.CANCELLING,
)
internal fun recordingCanStop(state: RecordingState): Boolean = state in setOf(
    RecordingState.PREPARING, RecordingState.RECORDING, RecordingState.PAUSED, RecordingState.RESUMING,
)
internal fun recordingDurationLabel(durationUs: Long): String {
    val seconds = durationUs.coerceAtLeast(0) / 1_000_000
    return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
}
