package com.easysavevideo.app.ui

import com.easysavevideo.app.ui.shell.EsvWindowLocale
import androidx.compose.ui.window.Dialog
import com.easysavevideo.app.ui.shell.BrowserSettingsDetail
import com.easysavevideo.app.ui.shell.SettingsEdit
import com.easysavevideo.app.library.destination.AndroidOrdinaryDestinationRuntime
import com.easysavevideo.app.library.destination.OrdinaryDestinationSettings

import android.view.View
import android.view.ViewGroup
import com.easysavevideo.app.browser.privacy.PrivateBrowsingPhase
import com.easysavevideo.app.browser.privacy.privateProfileImeFlags
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.window.DialogProperties
import kotlin.reflect.KProperty
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.pluralStringResource
import com.easysavevideo.app.browser.bookmarks.*
import com.easysavevideo.app.browser.history.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import com.easysavevideo.app.recording.FullscreenRecordingPhase
import com.easysavevideo.app.recording.FullscreenRecordingPolicy
import com.easysavevideo.app.recording.FullscreenRecordingUiState
import com.easysavevideo.app.save.AndroidSaveRuntime
import com.easysavevideo.app.save.PreviewSeekPolicy
import com.easysavevideo.app.save.SaveSelectionPanel
import com.easysavevideo.app.save.SaveSelectionPresentation
import com.easysavevideo.app.save.SaveSelectionDialog
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.easysavevideo.app.browser.NewTabSubmissionGate
import com.easysavevideo.app.browser.NewTabInputPolicy
import com.easysavevideo.app.browser.NewTabInputMode
import com.easysavevideo.app.browser.NewTabInput
import com.easysavevideo.app.browser.BrowserVideoPresence
import com.easysavevideo.app.browser.SystemBrowserHost
import com.easysavevideo.app.entitlements.BuildEntitlements
import com.easysavevideo.app.entitlements.DevelopmentEntitlementPanel
import com.easysavevideo.app.entitlements.SubscriptionTrialManager
import com.easysavevideo.app.theme.*
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.easysavevideo.app.R
import com.easysavevideo.core.model.*

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun BrowserScreen(
    browser: SystemBrowserHost,
    settings: AppSettings,
    onSettings: (SettingsEdit.BrowserEdit) -> Unit,
    filePrompt: SystemBrowserHost.FileChoice?,
    onFileCancel: (SystemBrowserHost.FileChoice) -> Unit,
    onFileConfirm: (SystemBrowserHost.FileChoice) -> Unit,
    openExternal: () -> Unit,
    onDiscovery: () -> Unit,
    onManageProviders: () -> Unit,
    onSave: () -> Unit,
    onSaveTasks: () -> Unit,
    onLibrary: () -> Unit,
    saveScanning: Boolean,
    saveNotice: String?,
    onDismissSaveNotice: () -> Unit,
    destinations: AndroidOrdinaryDestinationRuntime? = null,
    bookmarks: AndroidBookmarkRuntime? = null,
    ordinaryHistory: AndroidHistoryRuntime? = null,
    saveRuntime: AndroidSaveRuntime? = null,
    interactiveJsDialogs: Boolean = true,
    onVideoSearchDraft: ((String) -> Unit)? = null,
    newTabInputGeneration: Long = 0,
    canSubmitNewTabInput: (Long) -> Boolean = { false },
    settingsEditable: Boolean = false,
    isFilePromptCurrent: (SystemBrowserHost.FileChoice) -> Boolean = { false },
    onPresentationApplied: () -> Unit = {},
    quickPanel: BrowserQuickPanel? = null,
    onQuickPanelHandled: () -> Unit = {},
    pendingIncognitoUrl: String? = null,
    onPendingIncognitoUrlConsumed: () -> Unit = {},
    resumeAfterConfiguration: Boolean = false,
    onResumeHandled: () -> Unit = {},
    onPresentationLayout: () -> Unit = {},
    fullscreenLandscape: Boolean = false,
    onToggleFullscreenLandscape: () -> Unit = {},
    onFullscreenSave: () -> Unit = onSave,
    fullscreenRecordingState: FullscreenRecordingUiState = FullscreenRecordingUiState(),
    onFullscreenStartRecording: () -> Unit = {},
    onFullscreenPauseRecording: () -> Unit = {},
    onFullscreenResumeRecording: () -> Unit = {},
    onFullscreenStopRecording: () -> Unit = {},
    onFullscreenDiscardRecording: () -> Unit = {},
    onNavigateBack: (() -> Unit)? = null,
    onOpenSubscription: (() -> Unit)? = null,
) {
    val visuals = LocalEsvVisuals.current
    val addressDescription = stringResource(R.string.flow_address_description)
    val closeTabDescription = stringResource(R.string.flow_close_tab_description)
    var moreControls by rememberSaveable { mutableStateOf(false) }
    var tabsExpanded by rememberSaveable { mutableStateOf(false) }
    val state = browser.state
    val selected = state.selectedTab
    val privateMode = selected?.incognito == true
    val privatePhase = browser.privateStatus.phase
    val privateReady = browser.privateEntryAvailable
    // This is the exact root-generation admission published by Main, never a latest-value bridge.
    val inputAdmission = LocalPrivateInputAdmission.current
    val dialogEnvironment = LocalPrivateAppDialogEnvironment.current
    fun inputAllowed(): Boolean = (!privateMode || dialogEnvironment != null) && inputAdmission()
    val modalOwnerIdentity = remember(browser, selected?.context, selected?.epoch, browser.saveInspectionRevision) { Any() }
    val privateExitRequest = remember(modalOwnerIdentity) { BrowserDialogRequestState() }
    var confirmPrivateExit by privateExitRequest
    val privateQueryNotice = stringResource(R.string.private_browser_query_unavailable)
    val settingsRequest = remember(modalOwnerIdentity) { BrowserDialogRequestState() }
    var settingsOpen by settingsRequest
    val subscriptionPromptRequest = remember(modalOwnerIdentity) { BrowserDialogRequestState() }
    var subscriptionPromptOpen by subscriptionPromptRequest
    val subStateRevision = SubscriptionTrialManager.stateRevision + BuildEntitlements.stateRevision
    val saveSubscribed = remember(subStateRevision) {
        SubscriptionTrialManager.isSaveSubscriptionSatisfied(BuildEntitlements.source.snapshot())
    }
    val bookmarksRequest = rememberSaveable(modalOwnerIdentity, saver = BrowserDialogRequestState.Saver) { BrowserDialogRequestState() }
    var bookmarksOpen by bookmarksRequest
    val bookmarkListState = rememberLazyListState()
    val cookiesRequest = remember(modalOwnerIdentity) { BrowserDialogRequestState() }
    var confirmCookies by cookiesRequest
    val historyRequest = rememberSaveable(modalOwnerIdentity, saver = BrowserDialogRequestState.Saver) { BrowserDialogRequestState() }
    var historyOpen by historyRequest
    val historyListState = rememberLazyListState()
    val historyOwner = remember(ordinaryHistory, newTabInputGeneration, selected?.context, selected?.epoch) { HistoryPanelActionOwner() }
    val historyClaim = historyOwner.token
    DisposableEffect(historyOwner) { onDispose { historyOwner.retire() } }
    fun closeHistory() { historyOwner.invalidate(); historyOpen = false }
    fun historyCanAct(): Boolean = historyOwner.current(historyClaim) && historyOpen &&
        interactiveJsDialogs && canSubmitNewTabInput(newTabInputGeneration) &&
        selected != null && selected.context == browser.state.selectedTab?.context &&
        selected.epoch == browser.state.selectedTab?.epoch && browser.state.selectedTab?.incognito == false &&
        !settingsOpen && !bookmarksOpen && !confirmCookies && !confirmPrivateExit && filePrompt == null &&
        !saveScanning && saveRuntime?.scanning != true && saveRuntime?.selection == null &&
        saveRuntime?.preparingStream != true && saveRuntime?.hlsPreparation == null &&
        destinations?.asking != true && destinations?.notice == null && browser.jsDialog == null &&
        browser.fullScreenView == null && !browser.pickerInFlight && !browser.hasPendingFileChoice

    // Read this observable revision even when a same-document navigation leaves tab state unchanged.
    val bookmarkRevision = browser.bookmarkNavigationRevision
    val bookmarkPage = remember(state, bookmarkRevision, browser.viewRevision) { browser.bookmarkPage() }
    var address by remember(selected?.context?.tabId) { mutableStateOf(selected?.address?.value.orEmpty()) }
    var editing by remember(selected?.context?.tabId) { mutableStateOf(false) }
    val videoSubmission = remember(selected?.context, selected?.epoch, newTabInputGeneration) { NewTabSubmissionGate() }
    DisposableEffect(videoSubmission) { onDispose { videoSubmission.retire() } }
    var videoInput by remember(selected?.context?.tabId) { mutableStateOf("") }
    var videoMode by remember(selected?.context?.tabId) { mutableStateOf(NewTabInputMode.AUTO) }
    var videoInputError by remember(selected?.context?.tabId) { mutableStateOf(false) }
    val addressClearGate = remember(selected?.context, selected?.epoch, newTabInputGeneration) { InputClearGate() }
    val videoClearGate = remember(videoSubmission) { InputClearGate() }
    // Observable tokens invalidate old callbacks even when edits return to the same string.
    var addressClearToken by remember(addressClearGate) { mutableStateOf(addressClearGate.token) }
    var videoClearToken by remember(videoClearGate) { mutableStateOf(videoClearGate.token) }
    val addressClearClaim = addressClearToken
    val videoClearClaim = videoClearToken
    val clearInspectionRevision = browser.saveInspectionRevision
    DisposableEffect(addressClearGate, videoClearGate) {
        onDispose { addressClearGate.retire(); videoClearGate.retire() }
    }
    val currentClearEnvironment = {
        interactiveJsDialogs && canSubmitNewTabInput(newTabInputGeneration) &&
            !settingsOpen && !bookmarksOpen && !historyOpen && !confirmCookies && !confirmPrivateExit && filePrompt == null && !saveScanning && saveRuntime?.scanning != true &&
            saveRuntime?.selection == null && saveRuntime?.preparingStream != true && saveRuntime?.hlsPreparation == null &&
            destinations?.asking != true && destinations?.notice == null &&
            browser.jsDialog == null && browser.fullScreenView == null && !browser.pickerInFlight && !browser.hasPendingFileChoice
    }
    fun clearOwnerCurrent(): Boolean = inputAllowed() && canClearBrowserDraft(selected, browser.state.selectedTab,
        clearInspectionRevision, browser.saveInspectionRevision, currentClearEnvironment())
    fun clearAddressDraft() {
        if (!addressClearGate.accept(addressClearClaim, clearOwnerCurrent(), address.isNotEmpty())) return
        addressClearToken = addressClearGate.token
        editing = true
        address = ""
    }
    fun clearVideoDraft() {
        val allowed = clearOwnerCurrent() && NewTabInputPolicy.canSubmit(selected, browser.state.selectedTab, true)
        if (!videoClearGate.accept(videoClearClaim, allowed, videoInput.isNotEmpty())) return
        videoClearToken = videoClearGate.token
        videoInput = ""
        videoInputError = false
    }
    DisposableEffect(browser, interactiveJsDialogs) {
        browser.setJsDialogUiVisible(interactiveJsDialogs)
        onDispose { browser.setJsDialogUiVisible(false) }
    }
    SideEffect {
        browser.setJsDialogUiBlocked(settingsOpen || bookmarksOpen || historyOpen || confirmCookies || confirmPrivateExit || filePrompt != null ||
            saveRuntime?.selection != null || saveRuntime?.preparingStream == true || saveRuntime?.hlsPreparation != null)
    }
    DisposableEffect(browser) { onDispose { browser.setVideoPresenceUiVisible(false) } }
    SideEffect {
        browser.setVideoPresenceUiVisible(interactiveJsDialogs && !settingsOpen && !bookmarksOpen && !historyOpen &&
            !confirmCookies && !confirmPrivateExit && filePrompt == null && !saveScanning && saveRuntime?.selection == null &&
            saveRuntime?.preparingStream != true && saveRuntime?.hlsPreparation == null)
    }
    val focus = LocalFocusManager.current
    fun submitVideoInput() {
        if (!inputAllowed()) return
        // A queued IME/click from a closed or replaced tab cannot hand off a different tab.
        if (!NewTabInputPolicy.canSubmit(selected, browser.state.selectedTab, canSubmitNewTabInput(newTabInputGeneration)) || onVideoSearchDraft == null ||
            settingsOpen || bookmarksOpen || historyOpen || confirmCookies || confirmPrivateExit || filePrompt != null ||
            saveRuntime?.selection != null || saveRuntime?.preparingStream == true || saveRuntime?.hlsPreparation != null) return
        val input = NewTabInputPolicy.interpret(videoInput, videoMode)
        // Private queries must not enter the ordinary, persistent Discovery controller.
        if (privateMode && input is NewTabInput.Query) { browser.showNotice(privateQueryNotice); return }
        if (input == NewTabInput.Invalid) { videoInputError = true; return }
        if (!videoSubmission.claim(selected, browser.state.selectedTab, canSubmitNewTabInput(newTabInputGeneration))) return
        videoClearGate.retire()
        videoClearToken = videoClearGate.token
        when (input) {
            is NewTabInput.Address -> { videoInputError = false; focus.clearFocus(); browser.navigate(input.value) }
            is NewTabInput.Query -> { videoInputError = false; focus.clearFocus(); onVideoSearchDraft(input.value) }
            NewTabInput.Invalid -> videoInputError = true
        }
    }
    LaunchedEffect(selected?.address?.value) {
        if (!editing) {
            address = selected?.address?.value.orEmpty()
            addressClearToken = addressClearGate.invalidate()
        }
    }
    val noticePageKey = Triple(selected?.context?.tabId, selected?.epoch, selected?.address?.value?.substringBefore('#'))
    var lastNoticePageKey by remember { mutableStateOf(noticePageKey) }
    LaunchedEffect(noticePageKey) {
        if (noticePageKey != lastNoticePageKey) {
            lastNoticePageKey = noticePageKey
            onDismissSaveNotice()
        }
    }
    fun go() {
        if (!inputAllowed() || !canNavigateBrowserAddress(selected, browser.state.selectedTab, clearInspectionRevision,
                browser.saveInspectionRevision, currentClearEnvironment())) return
        editing = false; focus.clearFocus(); browser.navigate(address)
    }
    fun modalOwnerCurrent(): Boolean = interactiveJsDialogs &&
        selected?.context == browser.state.selectedTab?.context && selected?.epoch == browser.state.selectedTab?.epoch &&
        clearInspectionRevision == browser.saveInspectionRevision && privateMode == browser.isPrivateMode
    fun privateModeActionEnvironment(checkMainGeneration: Boolean = true): Boolean = interactiveJsDialogs &&
        (!checkMainGeneration || canSubmitNewTabInput(newTabInputGeneration)) &&
        !saveScanning && saveRuntime?.scanning != true && saveRuntime?.selection == null &&
        saveRuntime?.preparingStream != true && saveRuntime?.hlsPreparation == null &&
        destinations?.asking != true && destinations?.notice == null && filePrompt == null &&
        browser.jsDialog == null && browser.fullScreenView == null && !browser.pickerInFlight && !browser.hasPendingFileChoice
    fun rootActionAllowed(): Boolean = inputAllowed() && modalOwnerCurrent() &&
        canSubmitNewTabInput(newTabInputGeneration)
    fun privateModeActionAllowed(): Boolean = inputAllowed() && modalOwnerCurrent() && privateModeActionEnvironment()
    fun prepareModeChange() {
        focus.clearFocus(); editing = false; address = ""; videoInput = ""; videoInputError = false
        closeHistory(); bookmarksOpen = false; settingsOpen = false; confirmCookies = false; moreControls = false
        addressClearToken = addressClearGate.invalidate(); videoClearToken = videoClearGate.invalidate()
    }
    // Discover quick entries (PPT 6) ask once for an existing surface. The request is consumed first and
    // runs only through the same guards as the matching button; a refused request leaves the page as is.
    LaunchedEffect(quickPanel) {
        val request = quickPanel ?: return@LaunchedEffect
        onQuickPanelHandled()
        when (request) {
            BrowserQuickPanel.HISTORY -> ordinaryHistory?.let { runtime ->
                if (rootActionAllowed() && canSubmitNewTabInput(newTabInputGeneration) && browser.state.selectedTab?.incognito == false) {
                    historyOwner.invalidate()
                    editing = false; focus.clearFocus(); settingsOpen = false; bookmarksOpen = false
                    historyOpen = true
                    runtime.load()
                }
            }
            BrowserQuickPanel.BOOKMARKS -> if (bookmarks != null && rootActionAllowed()) {
                editing = false; focus.clearFocus(); closeHistory(); settingsOpen = false; bookmarksOpen = true
            }
            BrowserQuickPanel.INCOGNITO -> if (!privateMode && privateReady && privateModeActionAllowed()) {
                focus.clearFocus(); if (browser.enterPrivateMode()) prepareModeChange()
            }
        }
    }
    val latestPrivateModeActionAllowed by rememberUpdatedState({ privateModeActionAllowed() })
    LaunchedEffect(privateMode, pendingIncognitoUrl) {
        val targetUrl = pendingIncognitoUrl ?: return@LaunchedEffect
        if (!browser.isPrivateMode) {
            repeat(24) {
                if (browser.isPrivateMode) return@repeat
                if (browser.privateEntryAvailable && latestPrivateModeActionAllowed()) {
                    focus.clearFocus()
                    if (browser.enterPrivateMode()) prepareModeChange()
                }
                delay(50)
            }
        }
        if (browser.isPrivateMode) {
            onPendingIncognitoUrlConsumed()
            browser.navigateFromList(targetUrl)
        }
    }
    // After a configuration change the recreated host has the tab but no WebView. Reopen the current
    // ordinary address once through the same guard as "Open or retry address"; inspection is never started.
    // Read the guard of the latest composition: the first one may predate the restored tab.
    val latestRootActionAllowed by rememberUpdatedState({ rootActionAllowed() })
    LaunchedEffect(resumeAfterConfiguration) {
        if (!resumeAfterConfiguration) return@LaunchedEffect
        repeat(40) {
            val tab = browser.state.selectedTab
            if (tab != null && (tab.address == null || tab.incognito || browser.selectedView() != null)) { onResumeHandled(); return@LaunchedEffect }
            if (tab != null && browser.platformAvailable && latestRootActionAllowed()) { onResumeHandled(); browser.reload(); return@LaunchedEffect }
            kotlinx.coroutines.delay(250)
        }
        onResumeHandled()
    }
    val backSelection = saveRuntime?.currentSelectionPresentationIdentity
    val interactiveSaveSelection = saveRuntime?.selection != null && saveRuntime.backgroundSaveInFlight == false
    var recordingToolbarRevealed by remember { mutableStateOf(false) }
    var pendingToolbarReveal by remember { mutableStateOf(false) }
    var resumeInFlight by remember { mutableStateOf(false) }
    var autoPausedVideoForRecordingToolbar by remember { mutableStateOf(false) }
    var previousRecordingPhase by remember { mutableStateOf(FullscreenRecordingPhase.IDLE) }
    val coroutineScope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val latestRecordingState by rememberUpdatedState(fullscreenRecordingState)
    val latestOnPauseRecording by rememberUpdatedState(onFullscreenPauseRecording)
    val latestOnResumeRecording by rememberUpdatedState(onFullscreenResumeRecording)
    val latestOnStopRecording by rememberUpdatedState(onFullscreenStopRecording)
    val latestOnDiscardRecording by rememberUpdatedState(onFullscreenDiscardRecording)

    fun syncPauseVideoForRecordingToolbar() {
        if (!browser.fullscreenMediaPaused) {
            autoPausedVideoForRecordingToolbar = true
            browser.applyFullscreenMediaPaused(true)
        }
    }

    fun requestRevealRecordingToolbar() {
        if (resumeInFlight) return
        when (latestRecordingState.phase) {
            FullscreenRecordingPhase.PAUSED -> {
                if (latestRecordingState.canPauseResume) syncPauseVideoForRecordingToolbar()
                recordingToolbarRevealed = true
                pendingToolbarReveal = false
            }
            FullscreenRecordingPhase.RECORDING, FullscreenRecordingPhase.RESUMING -> {
                if (latestRecordingState.canPauseResume) {
                    // Pause the recorder before pausing the web video so frozen frames are not captured.
                    pendingToolbarReveal = true
                    latestOnPauseRecording()
                } else {
                    recordingToolbarRevealed = true
                    pendingToolbarReveal = false
                }
            }
            FullscreenRecordingPhase.PREPARING -> {
                pendingToolbarReveal = true
            }
            FullscreenRecordingPhase.IDLE, FullscreenRecordingPhase.STOPPING -> Unit
        }
    }

    fun requestCleanResume() {
        if (resumeInFlight) return
        resumeInFlight = true
        recordingToolbarRevealed = false
        pendingToolbarReveal = false
        autoPausedVideoForRecordingToolbar = false
        coroutineScope.launch {
            try {
                // Ensure the dedicated toolbar is removed and composited out, then wait for live video
                // playback before resuming the recorder so no paused frames are recorded into output.
                withFrameNanos { }
                withFrameNanos { }
                val hiddenAtMs = android.os.SystemClock.elapsedRealtime()
                if (browser.fullScreenView != null) {
                    val playbackReady = kotlinx.coroutines.CompletableDeferred<Unit>()
                    browser.applyFullscreenMediaPaused(paused = false, awaitPlaying = true) {
                        playbackReady.complete(Unit)
                    }
                    kotlinx.coroutines.withTimeoutOrNull(1_800L) { playbackReady.await() }
                }
                val remainingHideMs = FullscreenRecordingPolicy.RESUME_HIDE_DELAY_MS -
                    (android.os.SystemClock.elapsedRealtime() - hiddenAtMs)
                if (remainingHideMs > 0L) delay(remainingHideMs)
                if (latestRecordingState.phase == FullscreenRecordingPhase.PAUSED && browser.fullScreenView != null) {
                    latestOnResumeRecording()
                }
            } finally {
                resumeInFlight = false
            }
        }
    }

    BackHandler(enabled = (interactiveSaveSelection || subscriptionPromptOpen || historyOpen || bookmarksOpen || settingsOpen || browser.fullScreenView != null || browser.selectedCanGoBack() || (!privateMode && onNavigateBack != null))) {
        if (!rootActionAllowed()) return@BackHandler
        if (latestRecordingState.active && browser.fullScreenView != null) {
            if (!recordingToolbarRevealed) {
                requestRevealRecordingToolbar()
            }
            return@BackHandler
        }
        if (subscriptionPromptOpen) {
            subscriptionPromptOpen = false
        }
        else if (interactiveSaveSelection) {
            if (saveRuntime?.currentSelectionPresentationIdentity === backSelection) saveRuntime.dismissSelection()
        }
        else if (historyOpen) { closeHistory(); focus.clearFocus() }
        else if (bookmarksOpen) { bookmarksOpen = false; focus.clearFocus() }
        else if (settingsOpen) settingsOpen = false
        else if (browser.fullScreenView != null || browser.selectedCanGoBack()) {
            if (!browser.back() && !privateMode) onNavigateBack?.invoke()
        } else if (!privateMode) {
            onNavigateBack?.invoke()
        }
    }
    fun openHistory(token: HistoryRowToken) {
        ordinaryHistory?.let { runtime ->
            openHistoryRow(token, ::historyCanAct, runtime::addressForOpen, browser::openOrdinaryHistory,
                stillOwnsPanel = { historyOwner.current(historyClaim) && historyOpen &&
                    canSubmitNewTabInput(newTabInputGeneration) }) {
                closeHistory(); editing = false; focus.clearFocus()
            }
        }
    }
    val inspectorContent: @Composable (Modifier, SaveSelectionPresentation) -> Unit = { modifier, presentation ->
        saveRuntime?.let { SaveSelectionPanel(it, browser, modifier, presentation, onRecord = null) }
    }
    val latestInspectorContent = rememberUpdatedState(inspectorContent)
    val inspectorPanel = remember { movableContentOf<Modifier, SaveSelectionPresentation> { modifier, presentation -> latestInspectorContent.value(modifier, presentation) } }
    var webGestureFeedback by remember { mutableStateOf<WebVideoGestureFeedback?>(null) }
    var webZoomScale by remember { mutableFloatStateOf(1f) }
    var primaryGestureLayout by remember { mutableStateOf<FullscreenVideoGestureLayout?>(null) }
    var overlayGestureLayout by remember { mutableStateOf<FullscreenVideoGestureLayout?>(null) }
    var fullscreenControlsVisible by remember { mutableStateOf(true) }
    var fullscreenControlsNonce by remember { mutableIntStateOf(0) }
    var fullscreenScrubMillis by remember { mutableStateOf<Long?>(null) }
    val handleFullscreenVideoTap: (Float) -> Unit = { yFraction ->
        val recState = latestRecordingState
        if (recState.active) {
            if (recordingToolbarRevealed && recState.phase == FullscreenRecordingPhase.PAUSED) {
                requestCleanResume()
            } else {
                requestRevealRecordingToolbar()
            }
        } else {
            val next = FullscreenControlsOverlayPolicy.nextVisibilityOnTap(fullscreenControlsVisible, yFraction)
            fullscreenControlsVisible = next
            if (next) {
                fullscreenControlsNonce++
                browser.refreshFullscreenMediaState()
            }
        }
    }
    val handleFullscreenDoubleTap: () -> Unit = {
        if (rootActionAllowed() && browser.fullScreenView != null) {
            if (latestRecordingState.active) {
                handleFullscreenVideoTap(0.5f)
            } else {
                browser.toggleFullscreenPlayPause()
                if (!FullscreenRecordingPolicy.shouldSuppressCaptureOverlays(latestRecordingState.phase)) {
                    webGestureFeedback = WebVideoGestureFeedback(
                        if (browser.fullscreenMediaPaused) WebVideoGestureKind.PAUSE else WebVideoGestureKind.PLAY,
                    )
                }
            }
        }
    }
    val handleFullscreenGestureFeedback: (WebVideoGestureFeedback?) -> Unit = { feedback ->
        webGestureFeedback = if (feedback != null && FullscreenRecordingPolicy.shouldSuppressCaptureOverlays(latestRecordingState.phase)) {
            null
        } else {
            feedback
        }
    }
    LaunchedEffect(webGestureFeedback) {
        if (webGestureFeedback != null) {
            delay(900)
            webGestureFeedback = null
        }
    }
    CompositionLocalProvider(LocalPrivatePresentation provides (privateMode || LocalPrivatePresentation.current)) {
    EsvBackdrop(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize().imePadding().onGloballyPositioned { onPresentationLayout() }) {
            val pane = responsivePaneLayout(maxWidth.value, maxHeight.value, LocalDensity.current.fontScale, visuals.spacingMedium.value)
            val wide = pane.split
            val isFullscreen = browser.fullScreenView != null
            LaunchedEffect(fullscreenRecordingState.phase, isFullscreen) {
                val phase = fullscreenRecordingState.phase
                if (!isFullscreen || phase in setOf(FullscreenRecordingPhase.IDLE, FullscreenRecordingPhase.STOPPING)) {
                    recordingToolbarRevealed = false
                    pendingToolbarReveal = false
                    resumeInFlight = false
                    autoPausedVideoForRecordingToolbar = false
                }
                if (phase != FullscreenRecordingPhase.IDLE) {
                    fullscreenControlsVisible = false
                    webGestureFeedback = null
                } else if (isFullscreen && previousRecordingPhase != FullscreenRecordingPhase.IDLE) {
                    fullscreenControlsVisible = true
                    fullscreenControlsNonce++
                    browser.refreshFullscreenMediaState()
                }
                if (previousRecordingPhase in setOf(FullscreenRecordingPhase.IDLE, FullscreenRecordingPhase.PREPARING) &&
                    phase == FullscreenRecordingPhase.RECORDING
                ) {
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    if (!pendingToolbarReveal) {
                        browser.applyFullscreenMediaPaused(paused = false)
                    }
                }
                if (phase == FullscreenRecordingPhase.RECORDING && pendingToolbarReveal) {
                    if (fullscreenRecordingState.canPauseResume) {
                        latestOnPauseRecording()
                    } else {
                        recordingToolbarRevealed = true
                        pendingToolbarReveal = false
                    }
                }
                previousRecordingPhase = phase
            }
            LaunchedEffect(fullscreenRecordingState.phase, pendingToolbarReveal) {
                if (!pendingToolbarReveal) return@LaunchedEffect
                when (fullscreenRecordingState.phase) {
                    FullscreenRecordingPhase.PAUSED -> {
                        if (fullscreenRecordingState.canPauseResume) syncPauseVideoForRecordingToolbar()
                        browser.refreshFullscreenMediaState()
                        delay(FullscreenRecordingPolicy.PAUSE_SETTLE_DELAY_MS)
                        recordingToolbarRevealed = true
                        pendingToolbarReveal = false
                    }
                    FullscreenRecordingPhase.PREPARING -> {
                        delay(FullscreenRecordingPolicy.PREPARING_FALLBACK_REVEAL_MS)
                        recordingToolbarRevealed = true
                        pendingToolbarReveal = false
                    }
                    else -> Unit
                }
            }
            LaunchedEffect(isFullscreen) {
                if (isFullscreen) {
                    fullscreenControlsVisible = !latestRecordingState.active
                    fullscreenControlsNonce++
                    fullscreenScrubMillis = null
                    browser.refreshFullscreenMediaState()
                } else {
                    fullscreenControlsVisible = true
                    fullscreenScrubMillis = null
                    webGestureFeedback = null
                    webZoomScale = 1f
                    overlayGestureLayout = null
                }
            }
            var recordingStartEndedPulse by remember { mutableIntStateOf(0) }
            var autoStopTriggeredForRecording by remember { mutableStateOf(false) }
            LaunchedEffect(fullscreenRecordingState.active, isFullscreen) {
                if (isFullscreen && fullscreenRecordingState.active) {
                    recordingStartEndedPulse = browser.fullscreenVideoEndedPulse
                    autoStopTriggeredForRecording = false
                } else {
                    autoStopTriggeredForRecording = false
                }
            }
            LaunchedEffect(
                isFullscreen,
                fullscreenRecordingState.phase,
                browser.fullscreenLoopEnabled,
                browser.fullscreenVideoEndedPulse,
            ) {
                if (isFullscreen &&
                    !autoStopTriggeredForRecording &&
                    FullscreenRecordingPolicy.shouldAutoStopOnVideoEnd(
                        phase = fullscreenRecordingState.phase,
                        loopEnabled = browser.fullscreenLoopEnabled,
                        endedPulseAdvanced = browser.fullscreenVideoEndedPulse > recordingStartEndedPulse,
                    )
                ) {
                    autoStopTriggeredForRecording = true
                    recordingToolbarRevealed = false
                    pendingToolbarReveal = false
                    autoPausedVideoForRecordingToolbar = false
                    latestOnStopRecording()
                }
            }
            LaunchedEffect(
                isFullscreen,
                fullscreenControlsVisible,
                fullscreenRecordingState.active,
                fullscreenRecordingState.phase,
                browser.fullscreenLoopEnabled,
            ) {
                val shouldPollForControls = isFullscreen && fullscreenControlsVisible && !fullscreenRecordingState.active
                val shouldPollForRecordingEnd = isFullscreen &&
                    !browser.fullscreenLoopEnabled &&
                    fullscreenRecordingState.phase in setOf(
                        FullscreenRecordingPhase.RECORDING,
                        FullscreenRecordingPhase.RESUMING,
                    )
                if (shouldPollForControls || shouldPollForRecordingEnd) {
                    while (true) {
                        browser.refreshFullscreenMediaState()
                        delay(500L)
                    }
                }
            }
            LaunchedEffect(browser.fullscreenMediaControlPulse, fullscreenRecordingState.active) {
                if (isFullscreen && !fullscreenRecordingState.active && browser.fullscreenMediaControlPulse > 0) {
                    if (browser.fullscreenMediaPaused) {
                        fullscreenControlsVisible = true
                        fullscreenControlsNonce++
                    } else if (fullscreenControlsVisible) {
                        fullscreenControlsNonce++
                    }
                }
            }
            LaunchedEffect(
                isFullscreen,
                fullscreenControlsVisible,
                fullscreenControlsNonce,
                browser.fullscreenMediaPaused,
                fullscreenScrubMillis,
            ) {
                if (isFullscreen &&
                    fullscreenControlsVisible &&
                    !browser.fullscreenMediaPaused &&
                    fullscreenScrubMillis == null
                ) {
                    delay(FullscreenControlsOverlayPolicy.AUTO_HIDE_DELAY_MS)
                    fullscreenControlsVisible = false
                }
            }
            val inspector = browserInspectorLayout(
                pane,
                saveRuntime?.selection != null && saveRuntime.backgroundSaveInFlight == false,
                (saveRuntime?.preparingStream == true || saveRuntime?.hlsPreparation != null) && saveRuntime.backgroundSaveInFlight == false,
                settingsOpen || bookmarksOpen || historyOpen,
            )
            Column(Modifier.fillMaxSize()) {
                // PPT 9: one compact bar (back, forward, address, reload/stop, tab count, menu). The former
                // header actions live in the inline menu below; it is not a popup window (private mode safe).
                if (!isFullscreen) Row(Modifier.fillMaxWidth().padding(horizontal = if (wide) visuals.spacingSmall else visuals.spacingExtraSmall, vertical = visuals.spacingExtraSmall),
                    verticalAlignment = Alignment.CenterVertically) {
                    val canGoBackInTab = browser.selectedCanGoBack() && browser.selectedView() != null
                    val canNavigateBack = canGoBackInTab || (!privateMode && onNavigateBack != null)
                    IconButton(
                        onClick = {
                            if (rootActionAllowed()) {
                                if (canGoBackInTab) {
                                    if (!browser.back() && !privateMode) onNavigateBack?.invoke()
                                } else if (!privateMode) {
                                    onNavigateBack?.invoke()
                                }
                            }
                        },
                        enabled = canNavigateBack,
                    ) {
                        Icon(EsvGlyphs.chevronStart, contentDescription = stringResource(R.string.flow_browserscreen_11))
                    }
                    if (wide) IconButton(onClick = { if (rootActionAllowed()) browser.forward() }, enabled = selected?.canGoForward == true && browser.selectedView() != null) {
                        Icon(EsvGlyphs.chevron, contentDescription = stringResource(R.string.flow_browserscreen_12))
                    }
                    var addressFocused by remember { mutableStateOf(false) }
                    BasicTextField(
                        value = address,
                        onValueChange = { if (clearOwnerCurrent()) { editing = true; address = it.take(8192); addressClearToken = addressClearGate.invalidate() } },
                        singleLine = true,
                        textStyle = esvCompactBodyStyle().copy(color = visuals.colors.text),
                        cursorBrush = SolidColor(visuals.colors.accent),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go, autoCorrectEnabled = if (privateMode) false else null),
                        keyboardActions = KeyboardActions(onGo = { go() }),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .onFocusChanged { addressFocused = it.isFocused }
                            .semantics { contentDescription = addressDescription },
                        decorationBox = { innerTextField ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 2.dp)
                                    .heightIn(min = 42.dp)
                                    .background(
                                        if (wide) visuals.colors.surface else visuals.colors.elevated,
                                        RoundedCornerShape(if (wide) visuals.corner else visuals.sheetCorner),
                                    )
                                    .border(
                                        visuals.borderWidth,
                                        if (addressFocused) visuals.colors.accent else visuals.colors.border.copy(alpha = if (wide) 0.35f else 0.22f),
                                        RoundedCornerShape(if (wide) visuals.corner else visuals.sheetCorner),
                                    )
                                    .padding(
                                        start = visuals.spacingCompact,
                                        end = visuals.spacingCompact,
                                        top = visuals.spacingExtraSmall,
                                        bottom = visuals.spacingExtraSmall,
                                    ),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(visuals.spacingExtraSmall),
                            ) {
                                // Phones give the address the width (PPT 9).
                                if (wide) Icon(
                                    if (privateMode) EsvGlyphs.incognito else EsvGlyphs.link,
                                    contentDescription = null,
                                    Modifier.size(visuals.iconSize),
                                    tint = if (addressFocused) visuals.colors.accent else visuals.colors.muted,
                                )
                                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                    if (address.isEmpty()) Text(
                                        stringResource(R.string.flow_browserscreen_5),
                                        style = esvCompactBodyStyle().copy(color = visuals.colors.muted),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    innerTextField()
                                }
                            }
                        },
                    )
                    if (editing && address.isNotBlank()) IconButton(onClick = { go() }) {
                        Icon(EsvGlyphs.chevron, contentDescription = stringResource(R.string.flow_browserscreen_6), tint = visuals.colors.accent)
                    } else if (selected?.loadState == BrowserLoadState.LOADING) IconButton(onClick = { if (rootActionAllowed()) browser.stopSelected() }) {
                        Icon(EsvGlyphs.close, contentDescription = stringResource(R.string.flow_browserscreen_13))
                    } else IconButton(onClick = { if (rootActionAllowed()) browser.reload() }, enabled = selected?.address != null) {
                        Icon(EsvGlyphs.reload, contentDescription = stringResource(R.string.flow_browserscreen_14))
                    }
                    val tabCountLabel = pluralStringResource(R.plurals.browser_v2_tabs, state.tabs.size, state.tabs.size)
                    IconButton(onClick = { if (rootActionAllowed()) tabsExpanded = !tabsExpanded },
                        modifier = Modifier.semantics { contentDescription = tabCountLabel; this.selected = tabsExpanded || wide }) {
                        Box(Modifier.size(visuals.iconSize + visuals.spacingSmall).border(visuals.borderWidth * 2, visuals.colors.border.copy(alpha = 0.55f), RoundedCornerShape(visuals.corner)),
                            contentAlignment = Alignment.Center) { Text("${state.tabs.size}", style = visuals.captionTextStyle.copy(color = visuals.colors.text)) }
                    }
                    IconButton(onClick = { if (rootActionAllowed()) moreControls = !moreControls }) {
                        Icon(EsvGlyphs.more, contentDescription = stringResource(if (moreControls) R.string.flow_less else R.string.flow_more))
                    }
                }
                if (!isFullscreen) {
                if (selected?.loadState == BrowserLoadState.LOADING) LinearProgressIndicator(
                    progress = { selected.progressPercent.coerceIn(0, 100) / 100f }, modifier = Modifier.fillMaxWidth(),
                    color = visuals.colors.accent, trackColor = visuals.colors.border)
                if (selected?.address != null && !privateMode) Row(
                    Modifier.fillMaxWidth().background(visuals.colors.elevated)
                        .padding(horizontal = if (wide) visuals.spacingMedium else visuals.spacingCompact, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!wide) Box(Modifier.size(6.dp).background(visuals.colors.accent.copy(alpha = 0.70f), CircleShape))
                    EsvText(stringResource(R.string.browser_v2_third_party_page),
                        style = visuals.captionTextStyle, color = visuals.colors.muted, maxLines = 1)
                }
                // Tabs: always visible on wide windows (PPT 11); behind the tab-count button on phones.
                if (wide || tabsExpanded) LazyRow(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = visuals.spacingMedium),
                    horizontalArrangement = Arrangement.spacedBy(visuals.spacingSmall)) {
                    items(state.tabs, key = { it.context.tabId }) { tab ->
                        Row(Modifier.border(visuals.borderWidth,
                            if (tab.context.tabId == state.selectedTabId) visuals.colors.accent else visuals.colors.border,
                            RoundedCornerShape(visuals.corner)), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { if (rootActionAllowed()) { editing = false; browser.selectTab(tab.context.tabId) } },
                                modifier = Modifier.heightIn(min = 48.dp).widthIn(max = 220.dp).semantics { this.selected = tab.context.tabId == state.selectedTabId }) {
                                Text(if (tab.incognito) stringResource(R.string.private_browser_tab) else tab.title?.take(28) ?: tab.address?.value?.take(28) ?: stringResource(R.string.flow_new_tab),
                                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            IconButton(onClick = { if (rootActionAllowed()) browser.closeTab(tab.context.tabId) },
                                modifier = Modifier.semantics { contentDescription = closeTabDescription }) {
                                Icon(EsvGlyphs.close, contentDescription = null, Modifier.size(visuals.iconSize))
                            }
                        }
                    }
                }
                val rawOnSave = onSave
                val onSave: () -> Unit = {
                    if (!saveSubscribed) {
                        moreControls = false
                        subscriptionPromptOpen = true
                    } else {
                        rawOnSave()
                    }
                }
                if (moreControls) Row(Modifier.fillMaxWidth().padding(horizontal = visuals.spacingMedium)
                    .background(visuals.colors.surface, RoundedCornerShape(visuals.cardCorner)).padding(visuals.spacingSmall)) {
                    FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(visuals.spacingExtraSmall)) {
                    BrowserMenuAction(stringResource(if (saveScanning) R.string.flow_inspecting else R.string.video_presence_manual),
                        onClick = { if (rootActionAllowed()) onSave() }, enabled = if (!saveSubscribed) selected?.address != null else browserInspectEnabled(selected?.loadState == BrowserLoadState.READY,
                            saveScanning, saveRuntime?.selection != null,
                            saveRuntime?.preparingStream == true || saveRuntime?.hlsPreparation != null))
                    bookmarks?.let { runtime ->
                        BrowserMenuAction(stringResource(R.string.flow_browserscreen_9), onClick = {
                            if (!rootActionAllowed()) return@BrowserMenuAction
                            editing = false; focus.clearFocus()
                            val page = browser.acceptBookmarkPage(bookmarkPage)
                            if (page == null) runtime.stalePage() else runtime.add(page)
                        }, enabled = runtime.state.ready && !runtime.state.busy && bookmarkPage != null)
                        BrowserMenuAction(stringResource(R.string.flow_browserscreen_10), onClick = { if (rootActionAllowed()) { editing = false; focus.clearFocus(); closeHistory(); settingsOpen = false; bookmarksOpen = !bookmarksOpen } })
                    }
                    ordinaryHistory?.let { runtime ->
                        BrowserMenuAction(stringResource(R.string.history_open_panel), onClick = {
                            if (rootActionAllowed() && canSubmitNewTabInput(newTabInputGeneration) && browser.state.selectedTab?.incognito == false) {
                                historyOwner.invalidate()
                                editing = false; focus.clearFocus(); settingsOpen = false; bookmarksOpen = false
                                historyOpen = !historyOpen
                                if (historyOpen) runtime.load()
                            }
                        }, enabled = selected?.incognito == false)
                    }
                    if (!wide) BrowserMenuAction(stringResource(R.string.flow_browserscreen_12), onClick = { if (rootActionAllowed()) browser.forward() }, enabled = selected?.canGoForward == true && browser.selectedView() != null)
                    BrowserMenuAction(stringResource(R.string.flow_browserscreen_1), onClick = { if (rootActionAllowed()) onDiscovery() })
                    BrowserMenuAction(stringResource(R.string.flow_browserscreen_7), onClick = { if (rootActionAllowed()) onSaveTasks() })
                    BrowserMenuAction(stringResource(R.string.flow_browserscreen_8), onClick = { if (rootActionAllowed()) onLibrary() })
                    BrowserMenuAction(stringResource(R.string.flow_browserscreen_2), onClick = { if (rootActionAllowed()) { closeHistory(); bookmarksOpen = false; settingsOpen = !settingsOpen; focus.clearFocus() } })
                    // App Settings (the shell shows no top bar here on narrow windows).
                    com.easysavevideo.app.ui.shell.LocalEsvPageSettingsEntry.current?.let { entry ->
                        BrowserMenuAction(stringResource(R.string.ui_settings), onClick = { if (rootActionAllowed()) entry.open() }, enabled = entry.enabled)
                    }
                    if (privateMode) BrowserMenuAction(stringResource(R.string.private_browser_return_ordinary),
                        enabled = privateModeActionAllowed(), onClick = {
                            if (!privateModeActionAllowed()) return@BrowserMenuAction
                            focus.clearFocus(); if (browser.returnToOrdinaryMode()) prepareModeChange()
                        })
                    if (privatePhase == PrivateBrowsingPhase.ACTIVE) BrowserMenuAction(stringResource(R.string.private_browser_exit),
                        enabled = privateModeActionAllowed(), onClick = { if (privateModeActionAllowed()) confirmPrivateExit = true })
                    }
                }
                if (!bookmarksOpen) bookmarks?.state?.notice?.let { message ->
                    BookmarkNoticeRow(message, bookmarks::dismissNotice,
                        Modifier.background(visuals.colors.surface).padding(visuals.spacingMedium), canAct = ::rootActionAllowed)
                }
                saveRuntime?.let { com.easysavevideo.app.save.SaveFailureBrowserReminder(it) }
                saveNotice?.let { message ->
                    Row(Modifier.fillMaxWidth().background(visuals.colors.surface).padding(visuals.spacingMedium),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(visuals.spacingSmall)) {
                        EsvText(message, modifier = Modifier.weight(1f), style = visuals.captionTextStyle)
                        EsvButton(stringResource(R.string.flow_browserscreen_15), onClick = { if (rootActionAllowed()) onDismissSaveNotice() })
                    }
                }
                browser.notice?.let { message ->
                    Row(Modifier.fillMaxWidth().background(visuals.colors.surface).padding(visuals.spacingMedium),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(visuals.spacingSmall)) {
                        EsvText(browserNoticeText(message), modifier = Modifier.weight(1f), style = visuals.captionTextStyle)
                        EsvButton(stringResource(R.string.flow_browserscreen_15), onClick = { if (rootActionAllowed()) browser.dismissNotice() })
                    }
                }
                if (!browser.isPrivateMode && !privateMode && browser.challengeThirdPartyCookieHint && !settings.browser.acceptThirdPartyCookies) {
                    Column(Modifier.fillMaxWidth().background(visuals.colors.surface)) {
                        Column(
                            Modifier.fillMaxWidth().padding(
                                horizontal = if (wide) visuals.spacingMedium else visuals.spacingCompact,
                                vertical = visuals.spacingSmall,
                            ),
                            verticalArrangement = Arrangement.spacedBy(visuals.spacingExtraSmall),
                        ) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(visuals.spacingSmall),
                            ) {
                                EsvText(
                                    stringResource(R.string.browser_challenge_third_party_cookie_hint),
                                    modifier = Modifier.weight(1f),
                                    style = visuals.captionTextStyle,
                                )
                                IconButton(onClick = { if (rootActionAllowed()) browser.dismissChallengeThirdPartyCookieHint() }) {
                                    Icon(
                                        EsvGlyphs.close,
                                        contentDescription = stringResource(R.string.browser_challenge_dismiss),
                                        modifier = Modifier.size(visuals.iconSize),
                                        tint = visuals.colors.muted,
                                    )
                                }
                            }
                            EsvSecondaryButton(
                                text = stringResource(R.string.browser_challenge_enable_and_reload),
                                onClick = {
                                    if (rootActionAllowed() && settingsEditable) {
                                        onSettings(SettingsEdit.BrowserThirdPartyCookies(true))
                                        browser.reload()
                                    }
                                },
                                enabled = settingsEditable,
                                maxLines = 2,
                            )
                        }
                        Box(Modifier.fillMaxWidth().height(1.dp).background(visuals.colors.border.copy(alpha = 0.2f)))
                    }
                }
                }
                // Fixed sibling slot: the existing AndroidView below stays mounted across fullscreen toggles.
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    Box(Modifier.weight(1f).fillMaxHeight().padding(top = if (isFullscreen) 0.dp else visuals.spacingSmall)) {
                        val revision = browser.viewRevision
                        val view = browser.selectedView()
                        val blockedPage = selected?.loadState in setOf(BrowserLoadState.FAILED, BrowserLoadState.CANCELLED, BrowserLoadState.RENDERER_UNAVAILABLE)
                        if (view != null && !blockedPage) key(selected?.context?.tabId, revision, view) {
                            AndroidView(factory = { context ->
                                FullscreenVideoGestureLayout(context).apply {
                                    (view.parent as? ViewGroup)?.removeView(view)
                                    // Detach revokes the fixed View binding. Rebind the existing exact
                                    // covered claim before attachment; UI never captures a new claim.
                                    val bound = if (!privateMode || browser.beforePrivateViewAttachment(view)) view else View(context)
                                    setTargetView(bound)
                                    setFullscreenActive(isFullscreen)
                                    onFeedback = handleFullscreenGestureFeedback
                                    onZoomChanged = { webZoomScale = it }
                                    onFullscreenTap = handleFullscreenVideoTap
                                    onFullscreenDoubleTap = handleFullscreenDoubleTap
                                    primaryGestureLayout = this
                                }
                            }, update = { container ->
                                container.setFullscreenActive(isFullscreen)
                                container.onFeedback = handleFullscreenGestureFeedback
                                container.onZoomChanged = { webZoomScale = it }
                                container.onFullscreenTap = handleFullscreenVideoTap
                                container.onFullscreenDoubleTap = handleFullscreenDoubleTap
                                primaryGestureLayout = container
                            }, modifier = Modifier.fillMaxSize())
                        }
                        LaunchedEffect(selected?.address, pendingIncognitoUrl, quickPanel, privateMode) {
                            if (selected?.address == null && pendingIncognitoUrl == null && quickPanel == null && !privateMode) {
                                onDiscovery()
                            }
                        }
                        val showEmpty = view == null || blockedPage
                        if (showEmpty) Column(Modifier.fillMaxSize().background(visuals.colors.bg).padding(visuals.spacingLarge)
                            .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            EsvText(if (!browser.platformAvailable) stringResource(R.string.flow_web_unavailable) else if (selected?.loadState == BrowserLoadState.CANCELLED) stringResource(R.string.flow_web_stopped) else if (selected?.error != null) stringResource(browserErrorResource(selected.error!!.code)) else stringResource(R.string.flow_browse_empty),
                                style = visuals.titleTextStyle)
                            Spacer(Modifier.height(visuals.spacingMedium))
                            if (false && selected?.address == null && onVideoSearchDraft != null) {
                                OutlinedTextField(value = videoInput, onValueChange = { if (clearOwnerCurrent() && NewTabInputPolicy.canSubmit(selected, browser.state.selectedTab, true)) { videoInput = it.take(8193); videoInputError = false; videoClearToken = videoClearGate.invalidate() } },
                                    modifier = Modifier.fillMaxWidth(), textStyle = visuals.bodyTextStyle, singleLine = true,
                                    label = { Text(stringResource(R.string.new_tab_video_input)) }, isError = videoInputError,
                                    trailingIcon = { InputClearButton(R.string.input_clear_new_tab,
                                        enabled = videoInput.isNotEmpty() && videoClearGate.active && clearOwnerCurrent() &&
                                            NewTabInputPolicy.canSubmit(selected, browser.state.selectedTab, true),
                                        onClear = ::clearVideoDraft) },
                                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go, autoCorrectEnabled = if (privateMode) false else null),
                                    keyboardActions = KeyboardActions(onGo = { submitVideoInput() }),
                                    shape = RoundedCornerShape(visuals.corner),
                                    colors = esvTextFieldColors())
                                // Wrapped mode buttons keep the same SkinKit spacing vertically as horizontally.
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(visuals.spacingSmall),
                                    verticalArrangement = Arrangement.spacedBy(visuals.spacingSmall)) {
                                    NewTabInputMode.entries.filter { !privateMode || it != NewTabInputMode.VIDEO }.forEach { mode ->
                                        val modeLabel = stringResource(when (mode) {
                                            NewTabInputMode.AUTO -> R.string.new_tab_auto
                                            NewTabInputMode.ADDRESS -> R.string.new_tab_address
                                            NewTabInputMode.VIDEO -> R.string.new_tab_video
                                        })
                                        val onModeSelect = { if (clearOwnerCurrent()) { videoMode = mode; videoInputError = false; videoClearToken = videoClearGate.invalidate() } }
                                        val modeModifier = Modifier.semantics { this.selected = videoMode == mode }
                                        if (videoMode == mode) EsvButton(modeLabel, onClick = onModeSelect, modifier = modeModifier)
                                        else EsvSecondaryButton(modeLabel, onClick = onModeSelect, modifier = modeModifier)
                                    }
                                }
                                EsvText(stringResource(R.string.new_tab_draft_help), style = visuals.captionTextStyle)
                                if (videoInputError) EsvText(stringResource(R.string.new_tab_invalid), color = visuals.colors.error)
                                EsvButton(stringResource(if (NewTabInputPolicy.interpret(videoInput, videoMode) is NewTabInput.Address)
                                    R.string.new_tab_open_address else R.string.new_tab_continue),
                                    onClick = { submitVideoInput() }, enabled = videoInput.isNotBlank())
                                Spacer(Modifier.height(visuals.spacingMedium))
                            }
                            if (selected?.address != null) EsvButton(stringResource(R.string.flow_browserscreen_19), onClick = { if (rootActionAllowed()) browser.reload() })
                            if (!browser.platformAvailable && selected?.address != null) EsvButton(stringResource(R.string.flow_browserscreen_20), onClick = { if (rootActionAllowed()) openExternal() })
                        }
                    }
                    if (!isFullscreen) {
                        if (inspector.sidePane) inspectorPanel(Modifier.width(pane.sideWidthDp.dp).fillMaxHeight(), SaveSelectionPresentation.INLINE)
                        if (bookmarksOpen && wide && bookmarks != null) Box(Modifier.width(360.dp).fillMaxHeight().background(visuals.colors.surface)) {
                            BookmarkPanel(bookmarks, bookmarkListState, onOpen = { item ->
                                if (rootActionAllowed()) bookmarks.addressForOpen(item)?.let { target ->
                                    bookmarksOpen = false; editing = false; focus.clearFocus(); browser.navigate(target)
                                }
                            }, onClose = { if (rootActionAllowed()) { bookmarksOpen = false; focus.clearFocus() } }, canAct = ::rootActionAllowed)
                        }
                        if (historyOpen && wide && ordinaryHistory != null) Box(Modifier.width(360.dp).fillMaxHeight().background(visuals.colors.surface)) {
                            HistoryPanel(ordinaryHistory, historyListState, onOpen = ::openHistory,
                                onClose = { closeHistory(); focus.clearFocus() }, canAct = ::historyCanAct)
                        }
                        if (settingsOpen && wide) Box(Modifier.width(360.dp).fillMaxHeight().background(visuals.colors.surface)) {
                            SettingsPanel(settings, onSettings, browser, onClose = { settingsOpen = false }, clearCookies = { confirmCookies = true },
                                onManageProviders = { settingsOpen = false; onManageProviders() }, destinations = destinations, editable = settingsEditable)
                        }
                    }
                }
                // PPT 9: save / record action bar. Inspection stays user-triggered; presence is only a hint.
                if (!isFullscreen && selected?.address != null) Column(Modifier.fillMaxWidth().background(visuals.colors.surface)) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(visuals.colors.border.copy(alpha = 0.2f)))
                    Column(Modifier.fillMaxWidth().padding(horizontal = if (wide) visuals.spacingMedium else visuals.spacingCompact, vertical = visuals.spacingSmall),
                        verticalArrangement = Arrangement.spacedBy(visuals.spacingExtraSmall)) {
                        if (browser.videoPresence == BrowserVideoPresence.PRESENT) EsvText(stringResource(R.string.video_presence_found),
                            style = visuals.captionTextStyle, color = visuals.colors.muted, maxLines = 2)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(visuals.spacingSmall),
                            verticalAlignment = Alignment.CenterVertically) {
                            val saveInspectEnabled = browserInspectEnabled(selected.loadState == BrowserLoadState.READY, saveScanning,
                                saveRuntime?.selection != null, saveRuntime?.preparingStream == true || saveRuntime?.hlsPreparation != null)
                            EsvCompactPrimaryButton(stringResource(if (saveScanning) R.string.flow_inspecting else R.string.browser_v2_save_video),
                                onClick = {
                                    if (rootActionAllowed()) {
                                        if (!saveSubscribed) subscriptionPromptOpen = true else onSave()
                                    }
                                }, modifier = Modifier.weight(1f),
                                enabled = if (!saveSubscribed) true else saveInspectEnabled,
                                visuallyDisabled = !saveSubscribed,
                                icon = EsvGlyphs.download)
                        }
                    }
                }
            }
            if (bookmarksOpen && !wide && bookmarks != null) {
                val request = bookmarksRequest.identity!!
                EsvDialog(request, { bookmarksRequest.identity === request && modalOwnerCurrent() },
                    onDismiss = { bookmarksOpen = false; focus.clearFocus() }) {
                    val admission = LocalPrivateInputAdmission.current
                    BookmarkPanel(bookmarks, bookmarkListState, onOpen = { item ->
                        if (admission()) bookmarks.addressForOpen(item)?.let { target ->
                            bookmarksOpen = false; editing = false; focus.clearFocus(); browser.navigate(target)
                        }
                    }, onClose = { if (admission()) { bookmarksOpen = false; focus.clearFocus() } }, canAct = admission)
                }
            }
            if (historyOpen && !wide && ordinaryHistory != null) {
                val request = historyRequest.identity!!
                EsvDialog(request, { historyRequest.identity === request && modalOwnerCurrent() },
                    onDismiss = { closeHistory(); focus.clearFocus() }) {
                    val admission = LocalPrivateInputAdmission.current
                    HistoryPanel(ordinaryHistory, historyListState, onOpen = { if (admission()) openHistory(it) },
                        onClose = { if (admission()) { closeHistory(); focus.clearFocus() } },
                        canAct = { admission() && historyCanAct() })
                }
            }
            if (settingsOpen && !wide) {
                val request = settingsRequest.identity!!
                EsvDialog(request, { settingsRequest.identity === request && modalOwnerCurrent() },
                    onDismiss = { settingsOpen = false }) {
                    SettingsPanel(settings, onSettings, browser, onClose = { settingsOpen = false }, clearCookies = { confirmCookies = true },
                        onManageProviders = { settingsOpen = false; onManageProviders() }, destinations = destinations, editable = settingsEditable)
                }
            }
            if (subscriptionPromptOpen) {
                val request = subscriptionPromptRequest.identity!!
                SubscriptionPurchaseDialog(
                    requestIdentity = request,
                    isRequestCurrent = { subscriptionPromptRequest.identity === request && modalOwnerCurrent() },
                    onDismiss = { subscriptionPromptOpen = false },
                    onOpenSubscriptionSettings = if (!privateMode && onOpenSubscription != null) {
                        {
                            if (browser.fullScreenView != null) browser.hideFullscreen()
                            onOpenSubscription()
                        }
                    } else null,
                )
            }
            if (inspector.modal) saveRuntime?.let { runtime ->
                if (runtime.preparingStream || runtime.hlsPreparation != null) SaveSelectionDialog(runtime, browser)
                else runtime.currentSelectionPresentationIdentity?.let { request ->
                    EsvAppDialog(request, { runtime.currentSelectionPresentationIdentity === request }, runtime::dismissSelection,
                        properties = DialogProperties(usePlatformDefaultWidth = false)) {
                        val maxHeight = this@BoxWithConstraints.maxHeight
                        Box(Modifier.fillMaxSize().padding(horizontal = visuals.spacingSmall, vertical = visuals.spacingSmall),
                            contentAlignment = Alignment.BottomCenter) {
                            inspectorPanel(Modifier.heightIn(max = maxHeight.coerceAtMost(680.dp)), SaveSelectionPresentation.FLOATING)
                        }
                    }
                }
            }
            browser.fullScreenView?.let { view ->
                Box(Modifier.fillMaxSize()) {
                    if (view !== browser.selectedView()) {
                        Box(Modifier.fillMaxSize().background(visuals.colors.bg)) {
                            AndroidView(factory = { context ->
                                FullscreenVideoGestureLayout(context).apply {
                                    (view.parent as? ViewGroup)?.removeView(view)
                                    val bound = if (!privateMode || browser.beforePrivateViewAttachment(view)) view else View(context)
                                    setTargetView(bound)
                                    setFullscreenActive(true)
                                    onFeedback = handleFullscreenGestureFeedback
                                    onZoomChanged = { webZoomScale = it }
                                    onFullscreenTap = handleFullscreenVideoTap
                                    onFullscreenDoubleTap = handleFullscreenDoubleTap
                                    overlayGestureLayout = this
                                }
                            }, update = { container ->
                                container.setFullscreenActive(true)
                                container.onFeedback = handleFullscreenGestureFeedback
                                container.onZoomChanged = { webZoomScale = it }
                                container.onFullscreenTap = handleFullscreenVideoTap
                                container.onFullscreenDoubleTap = handleFullscreenDoubleTap
                                overlayGestureLayout = container
                            }, modifier = Modifier.fillMaxSize())
                        }
                    }
                    if (!FullscreenRecordingPolicy.shouldSuppressCaptureOverlays(fullscreenRecordingState.phase)) {
                        webGestureFeedback?.let { feedback ->
                            val label = when (feedback.kind) {
                                WebVideoGestureKind.BRIGHTNESS -> stringResource(R.string.web_video_brightness_badge, feedback.percent)
                                WebVideoGestureKind.VOLUME -> stringResource(R.string.web_video_volume_badge, feedback.percent)
                                WebVideoGestureKind.ZOOM -> stringResource(
                                    R.string.web_video_zoom_badge,
                                    VideoZoomTransformState(scale = feedback.zoomScale).formattedMultiplier(),
                                )
                                WebVideoGestureKind.PLAY -> stringResource(R.string.web_video_playing_badge)
                                WebVideoGestureKind.PAUSE -> stringResource(R.string.web_video_paused_badge)
                            }
                            Box(
                                Modifier.align(Alignment.Center)
                                    .clip(RoundedCornerShape(visuals.sheetCorner))
                                    .background(esvDurationPillBg(), RoundedCornerShape(visuals.sheetCorner))
                                    .padding(horizontal = visuals.spacingMedium, vertical = visuals.spacingSmall),
                            ) {
                                EsvText(label, style = esvCompactBodyStyle(), color = esvDurationPillFg(), maxLines = 1)
                            }
                        }
                    }
                    androidx.compose.animation.AnimatedVisibility(
                        visible = fullscreenControlsVisible &&
                            !FullscreenRecordingPolicy.shouldHideNormalFullscreenControls(fullscreenRecordingState),
                        enter = androidx.compose.animation.fadeIn(),
                        exit = androidx.compose.animation.fadeOut(),
                        modifier = Modifier.align(Alignment.TopCenter),
                    ) {
                        Row(
                            Modifier.statusBarsPadding()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FullscreenTopPillButton(
                                text = stringResource(R.string.flow_browserscreen_22),
                                primary = true,
                                onClick = { if (rootActionAllowed() && browser.fullScreenView === view) browser.hideFullscreen() },
                            )
                            if (webZoomScale > VideoZoomTransformState.ZOOM_ACTIVE_THRESHOLD) {
                                FullscreenTopPillButton(
                                    text = stringResource(R.string.player_zoom_reset),
                                    onClick = {
                                        if (rootActionAllowed() && browser.fullScreenView === view) {
                                            fullscreenControlsNonce++
                                            val activeHost = if (view === browser.selectedView()) primaryGestureLayout else overlayGestureLayout
                                            activeHost?.resetZoom()
                                        }
                                    },
                                )
                            }
                            val fullscreenSaveBusy = saveScanning || saveRuntime?.backgroundSaveInFlight == true
                            val fullscreenSaveEnabled = selected?.address != null && browserInspectEnabled(
                                pageReady = selected.loadState == BrowserLoadState.READY,
                                scanning = fullscreenSaveBusy,
                                hasCandidates = saveRuntime?.selection != null,
                                streamSelection = saveRuntime?.preparingStream == true || saveRuntime?.hlsPreparation != null,
                            )
                            FullscreenTopPillButton(
                                text = stringResource(if (fullscreenSaveBusy) R.string.flow_inspecting else R.string.browser_v2_save_video),
                                onClick = {
                                    if (rootActionAllowed() && browser.fullScreenView === view) {
                                        fullscreenControlsNonce++
                                        if (!saveSubscribed) subscriptionPromptOpen = true else onFullscreenSave()
                                    }
                                },
                                enabled = if (!saveSubscribed) true else fullscreenSaveEnabled,
                                visuallyDisabled = !saveSubscribed,
                            )
                            FullscreenTopPillButton(
                                text = stringResource(R.string.fullscreen_record_button),
                                onClick = {
                                    if (rootActionAllowed() && browser.fullScreenView === view) {
                                        if (!saveSubscribed) {
                                            fullscreenControlsNonce++
                                            subscriptionPromptOpen = true
                                        } else {
                                            fullscreenControlsVisible = false
                                            onFullscreenStartRecording()
                                        }
                                    }
                                },
                                enabled = if (!saveSubscribed) true else fullscreenRecordingState.canStart,
                                visuallyDisabled = !saveSubscribed,
                                showRecordDot = true,
                            )
                            FullscreenTopPillButton(
                                text = stringResource(
                                    if (browser.fullscreenLoopEnabled) R.string.player_loop_mode_loop else R.string.player_loop_mode_single,
                                ),
                                active = browser.fullscreenLoopEnabled,
                                onClick = {
                                    if (rootActionAllowed() && browser.fullScreenView === view) {
                                        fullscreenControlsNonce++
                                        browser.toggleFullscreenLoop()
                                    }
                                },
                            )
                            FullscreenTopPillButton(
                                text = stringResource(if (fullscreenLandscape) R.string.player_rotate_portrait else R.string.player_rotate_landscape),
                                onClick = {
                                    if (rootActionAllowed() && browser.fullScreenView === view) {
                                        fullscreenControlsNonce++
                                        onToggleFullscreenLandscape()
                                    }
                                },
                            )
                        }
                    }
                    androidx.compose.animation.AnimatedVisibility(
                        visible = FullscreenRecordingPolicy.shouldShowDedicatedToolbar(
                            phase = fullscreenRecordingState.phase,
                            revealed = recordingToolbarRevealed,
                            canPauseResume = fullscreenRecordingState.canPauseResume,
                        ),
                        enter = androidx.compose.animation.fadeIn(),
                        exit = androidx.compose.animation.ExitTransition.None,
                        modifier = Modifier.align(Alignment.TopCenter),
                    ) {
                        FullscreenRecordingToolbar(
                            phase = fullscreenRecordingState.phase,
                            effectiveDurationUs = fullscreenRecordingState.effectiveDurationUs,
                            canPauseResume = fullscreenRecordingState.canPauseResume,
                            resumeInFlight = resumeInFlight,
                            fullscreenLandscape = fullscreenLandscape,
                            onToggleLandscape = {
                                if (rootActionAllowed() && browser.fullScreenView === view) {
                                    onToggleFullscreenLandscape()
                                }
                            },
                            onResume = {
                                if (rootActionAllowed() && browser.fullScreenView === view) {
                                    requestCleanResume()
                                }
                            },
                            onStopAndSave = {
                                if (rootActionAllowed() && browser.fullScreenView === view) {
                                    recordingToolbarRevealed = false
                                    pendingToolbarReveal = false
                                    autoPausedVideoForRecordingToolbar = false
                                    latestOnStopRecording()
                                }
                            },
                            onDiscard = {
                                if (rootActionAllowed() && browser.fullScreenView === view) {
                                    recordingToolbarRevealed = false
                                    pendingToolbarReveal = false
                                    autoPausedVideoForRecordingToolbar = false
                                    latestOnDiscardRecording()
                                }
                            },
                        )
                    }
                    val showPausedRecordingProgressBar = FullscreenRecordingPolicy.shouldShowDedicatedToolbar(
                        phase = fullscreenRecordingState.phase,
                        revealed = recordingToolbarRevealed,
                        canPauseResume = fullscreenRecordingState.canPauseResume,
                    ) && fullscreenRecordingState.phase == FullscreenRecordingPhase.PAUSED
                    androidx.compose.animation.AnimatedVisibility(
                        visible = (fullscreenControlsVisible &&
                            !FullscreenRecordingPolicy.shouldHideNormalFullscreenControls(fullscreenRecordingState)) ||
                            showPausedRecordingProgressBar,
                        enter = androidx.compose.animation.fadeIn(),
                        exit = if (fullscreenRecordingState.active) {
                            androidx.compose.animation.ExitTransition.None
                        } else {
                            androidx.compose.animation.fadeOut()
                        },
                        modifier = Modifier.align(Alignment.BottomCenter),
                    ) {
                        val totalDurationMs = browser.fullscreenDurationMillis.coerceAtLeast(0L)
                        val displayedPosMs = (fullscreenScrubMillis ?: browser.fullscreenPositionMillis)
                            .let { pos -> if (totalDurationMs > 0L) pos.coerceIn(0L, totalDurationMs) else pos.coerceAtLeast(0L) }
                        val sliderFraction = PreviewSeekPolicy.fraction(displayedPosMs, totalDurationMs)
                        val bottomBarInteraction = remember { MutableInteractionSource() }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .navigationBarsPadding()
                                .padding(horizontal = 12.dp, vertical = 10.dp)
                                .clip(RoundedCornerShape(visuals.sheetCorner))
                                .background(esvDurationPillBg(), RoundedCornerShape(visuals.sheetCorner))
                                .clickable(
                                    interactionSource = bottomBarInteraction,
                                    indication = null,
                                ) {
                                    if (!fullscreenRecordingState.active) {
                                        fullscreenControlsVisible = true
                                        fullscreenControlsNonce++
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            IconButton(
                                onClick = {
                                    if (rootActionAllowed() && browser.fullScreenView === view) {
                                        if (fullscreenRecordingState.active) {
                                            requestCleanResume()
                                        } else {
                                            fullscreenControlsNonce++
                                            browser.toggleFullscreenPlayPause()
                                        }
                                    }
                                },
                                modifier = Modifier.size(44.dp),
                            ) {
                                Icon(
                                    imageVector = if (browser.fullscreenMediaPaused) EsvGlyphs.play else EsvGlyphs.pause,
                                    contentDescription = stringResource(
                                        if (browser.fullscreenMediaPaused) R.string.player_play else R.string.player_pause,
                                    ),
                                    modifier = Modifier.size(20.dp),
                                    tint = esvDurationPillFg(),
                                )
                            }
                            Text(
                                text = PreviewSeekPolicy.formatTimestamp(displayedPosMs),
                                style = visuals.captionTextStyle.copy(
                                    color = esvDurationPillFg(),
                                    fontWeight = FontWeight.Medium,
                                    fontFeatureSettings = "tnum",
                                ),
                                maxLines = 1,
                                softWrap = false,
                            )
                            FullscreenVideoScrubBar(
                                fraction = sliderFraction,
                                enabled = totalDurationMs > 0L,
                                activeColor = visuals.colors.accent,
                                inactiveColor = esvDurationPillFg().copy(alpha = 0.30f),
                                onFractionChange = { fraction ->
                                    if (totalDurationMs > 0L) {
                                        fullscreenControlsNonce++
                                        fullscreenScrubMillis = PreviewSeekPolicy.fromFraction(fraction, totalDurationMs)
                                    }
                                },
                                onScrubFinished = {
                                    val target = fullscreenScrubMillis
                                    fullscreenScrubMillis = null
                                    if (target != null && rootActionAllowed() && browser.fullScreenView === view) {
                                        fullscreenControlsNonce++
                                        browser.seekFullscreenMedia(target)
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = PreviewSeekPolicy.formatTimestamp(totalDurationMs),
                                style = visuals.captionTextStyle.copy(
                                    color = esvDurationPillFg().copy(alpha = 0.85f),
                                    fontWeight = FontWeight.Medium,
                                    fontFeatureSettings = "tnum",
                                ),
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
            // This is the actual AndroidView-containing subcomposition, not Main's outer apply.
            // Its callback carries the exact route entry, presentation owner and apply ticket.
            SideEffect { onPresentationApplied() }
        }
    }
    if (interactiveJsDialogs) browser.jsDialog?.let { request ->
        BrowserJsDialog(request, browser::finishJsDialog, isRequestCurrent = { browser.jsDialog === request && modalOwnerCurrent() })
    }
    if (confirmCookies) {
        val request = cookiesRequest.identity!!
        EsvDialog(request, { cookiesRequest.identity === request && modalOwnerCurrent() }, onDismiss = { confirmCookies = false }) {
            val admission = LocalPrivateInputAdmission.current
            Column(verticalArrangement = Arrangement.spacedBy(visuals.spacingMedium)) {
                EsvText(stringResource(R.string.flow_browserscreen_23), style = visuals.titleTextStyle)
                EsvText(stringResource(R.string.flow_browserscreen_24))
                EsvButton(stringResource(R.string.flow_browserscreen_25), onClick = { if (admission()) { confirmCookies = false; browser.clearCookies(feedbackCurrent = ::rootActionAllowed) {} } }, modifier = Modifier.fillMaxWidth())
                EsvSecondaryButton(stringResource(R.string.flow_browserscreen_26), onClick = { if (admission()) confirmCookies = false }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
    filePrompt?.let { choice ->
        EsvDialog(choice, { isFilePromptCurrent(choice) && modalOwnerCurrent() }, onDismiss = { onFileCancel(choice) }) {
            val admission = LocalPrivateInputAdmission.current
            Column(verticalArrangement = Arrangement.spacedBy(visuals.spacingMedium)) {
                EsvText(stringResource(R.string.flow_browserscreen_27), style = visuals.titleTextStyle)
                EsvText(stringResource(R.string.browser_copy_origin, choice.origin))
                EsvText(stringResource(R.string.flow_browserscreen_29))
                EsvButton(stringResource(R.string.flow_browserscreen_30), onClick = { if (admission()) onFileConfirm(choice) }, modifier = Modifier.fillMaxWidth())
                EsvSecondaryButton(stringResource(R.string.flow_browserscreen_26), onClick = { if (admission()) onFileCancel(choice) }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
    if (confirmPrivateExit) {
        val request = privateExitRequest.identity!!
        EsvDialog(request, { privateExitRequest.identity === request && modalOwnerCurrent() }, onDismiss = { confirmPrivateExit = false }) {
            val admission = LocalPrivateInputAdmission.current
            // The dialog has its own generation; opening it correctly revoked the main editor.
            fun canExit() = admission() && privateModeActionEnvironment(checkMainGeneration = false)
            Column(verticalArrangement = Arrangement.spacedBy(visuals.spacingMedium)) {
                EsvText(stringResource(R.string.private_browser_exit_title), style = visuals.titleTextStyle)
                EsvText(stringResource(R.string.private_browser_exit_body))
                EsvButton(stringResource(R.string.private_browser_exit), onClick = {
                    if (canExit()) { confirmPrivateExit = false; prepareModeChange(); browser.exitPrivateSession() }
                }, modifier = Modifier.fillMaxWidth(), enabled = canExit())
                EsvSecondaryButton(stringResource(R.string.flow_browserscreen_26), onClick = { if (admission()) confirmPrivateExit = false }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
    }
}

internal fun canNavigateBrowserAddress(expected: BrowserTab?, current: BrowserTab?,
    expectedRevision: Long, currentRevision: Long, interactive: Boolean): Boolean =
    canClearBrowserDraft(expected, current, expectedRevision, currentRevision, interactive) &&
        expected?.incognito == current?.incognito

/** A request to the installed keyboard, not a guarantee that third-party keyboards obey it. */
internal fun privateBrowserImeFlags(existing: Int, privateMode: Boolean): Int =
    if (privateMode) privateProfileImeFlags(existing) else existing

/** A fresh process-local request even if a Boolean closes/reopens before recomposition. */
internal class BrowserDialogRequestState(initiallyOpen: Boolean = false) {
    var identity: Any? by mutableStateOf(if (initiallyOpen) Any() else null)
        private set
    operator fun getValue(thisRef: Any?, property: KProperty<*>): Boolean = identity != null
    operator fun setValue(thisRef: Any?, property: KProperty<*>, open: Boolean) {
        identity = if (open) Any() else null
    }
    companion object {
        val Saver = Saver<BrowserDialogRequestState, Boolean>(
            save = { it.identity != null }, restore = { BrowserDialogRequestState(it) })
    }
}

/** Exact UI callback owner; disposal is monotonic even if the underlying request remains pending. */
internal class EsvDialogRequestOwner(private val stillCurrent: () -> Boolean) {
    private var active = true
    fun isCurrent(): Boolean = active && stillCurrent()
    fun close() { active = false }
}
private class EsvDialogReferenceKey(private val reference: Any) {
    override fun equals(other: Any?): Boolean = other is EsvDialogReferenceKey && reference === other.reference
    override fun hashCode(): Int = System.identityHashCode(reference)
}

/** One branch point for the finite app-owned dialogs. Ordinary Compose Dialog stays unchanged. */
@Composable
internal fun EsvAppDialog(
    requestIdentity: Any,
    isRequestCurrent: () -> Boolean,
    onDismissRequest: () -> Unit,
    properties: DialogProperties = DialogProperties(),
    content: @Composable () -> Unit,
) {
    val privateMode = LocalPrivatePresentation.current
    val owner = remember(privateMode, EsvDialogReferenceKey(requestIdentity)) { EsvDialogRequestOwner(isRequestCurrent) }
    DisposableEffect(owner) { onDispose { owner.close() } }
    val guardedContent: @Composable () -> Unit = {
        // Read inside the actual dialog composition: the private host installs its own root here.
        val inputAdmission = LocalPrivateInputAdmission.current
        val admission = { owner.isCurrent() && inputAdmission() }
        // Both window kinds re-provide the Activity context; re-apply the in-app language (API31/32).
        CompositionLocalProvider(LocalPrivateInputAdmission provides admission) { EsvWindowLocale(content) }
    }
    val dismiss = { if (owner.isCurrent()) onDismissRequest() }
    if (privateMode) {
        // Missing private environment fails closed in PrivateAppDialog; never fall back to raw.
        PrivateAppDialog(requestIdentity, dismiss, properties, owner::isCurrent, guardedContent)
    } else {
        Dialog(onDismissRequest = dismiss, properties = properties, content = guardedContent)
    }
}

@Composable private fun EsvDialog(requestIdentity: Any, isRequestCurrent: () -> Boolean,
    onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val v = LocalEsvVisuals.current
    EsvAppDialog(requestIdentity, isRequestCurrent, onDismiss) {
        Box(Modifier.fillMaxWidth().heightIn(max = 680.dp).background(v.colors.elevated, RoundedCornerShape(v.sheetCorner)).padding(v.spacingLarge)) { content() }
    }
}
@Composable private fun SettingsPanel(settings: AppSettings, update: (SettingsEdit.BrowserEdit) -> Unit, browser: SystemBrowserHost,
    onClose: () -> Unit, clearCookies: () -> Unit, onManageProviders: () -> Unit, destinations: AndroidOrdinaryDestinationRuntime?, editable: Boolean) {
    val v = LocalEsvVisuals.current
    val admission = LocalPrivateInputAdmission.current
    var noticesOpen by remember { mutableStateOf(false) }
    if (noticesOpen) {
        com.easysavevideo.app.licenses.ThirdPartyNotices { if (admission()) noticesOpen = false }
        return
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(v.spacingMedium),
        verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
        EsvText(stringResource(R.string.flow_browserscreen_32), style = v.titleTextStyle)
        EsvButton(stringResource(R.string.flow_browserscreen_33), onClick = { if (admission()) onClose() })
        key(admission) {
            // Its internal latest-value adapter must not retarget an old generation's actions.
            BrowserSettingsDetail(settings.browser, editable && admission()) { if (admission()) update(it) }
        }
        EsvButton(stringResource(R.string.flow_browserscreen_41), onClick = { if (admission()) clearCookies() })
        EsvButton(stringResource(R.string.flow_browserscreen_42), onClick = { if (admission()) browser.clearCache() })
        EsvText(stringResource(R.string.flow_browserscreen_43), style = v.captionTextStyle)
        destinations?.let { OrdinaryDestinationSettings(it, canAct = admission) }
        EsvButton(stringResource(R.string.flow_browserscreen_44), onClick = { if (admission()) onManageProviders() })
        EsvText(stringResource(R.string.flow_browserscreen_45), style = v.captionTextStyle)
        EsvButton(stringResource(R.string.flow_browserscreen_46), onClick = { if (admission()) noticesOpen = true })
        DevelopmentEntitlementPanel(canAct = admission)
    }
}
@Composable private fun Toggle(label: String, enabled: Boolean, onChange: (Boolean) -> Unit) {
    EsvButton(stringResource(R.string.browser_copy_toggle, label,
        stringResource(if (enabled) R.string.browser_copy_on else R.string.browser_copy_off)), onClick = { onChange(!enabled) }, modifier = Modifier.fillMaxWidth())
}
internal fun browserErrorResource(code: ErrorCode): Int = when (code) {
    ErrorCode.TLS_REJECTED -> R.string.browser_copy_error_tls
    ErrorCode.RENDERER_GONE -> R.string.browser_copy_error_renderer
    ErrorCode.DEADLINE_EXCEEDED, ErrorCode.NETWORK_TIMEOUT -> R.string.browser_copy_error_timeout
    ErrorCode.NETWORK_UNAVAILABLE -> R.string.browser_copy_error_network
    ErrorCode.HTTP_FAILURE -> R.string.browser_copy_error_http
    else -> R.string.browser_copy_error_unavailable
}


/** Slim video-player progress bar keeping the accent track and a compact circular thumb. */
@Composable
private fun FullscreenVideoScrubBar(
    fraction: Float,
    enabled: Boolean,
    activeColor: Color,
    inactiveColor: Color,
    onFractionChange: (Float) -> Unit,
    onScrubFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var dragging by remember { mutableStateOf(false) }
    val currentOnFractionChange by rememberUpdatedState(onFractionChange)
    val currentOnScrubFinished by rememberUpdatedState(onScrubFinished)
    val clamped = fraction.coerceIn(0f, 1f)

    Canvas(
        modifier = modifier
            .heightIn(min = 36.dp)
            .then(
                if (!enabled) {
                    Modifier
                } else {
                    Modifier
                        .pointerInput(enabled) {
                            val thumbRadiusPx = 5.dp.toPx()
                            detectTapGestures { offset ->
                                currentOnFractionChange(scrubFractionAt(offset.x, size.width, thumbRadiusPx))
                                currentOnScrubFinished()
                            }
                        }
                        .pointerInput(enabled) {
                            val thumbRadiusPx = 5.dp.toPx()
                            detectHorizontalDragGestures(
                                onDragStart = { offset ->
                                    dragging = true
                                    currentOnFractionChange(scrubFractionAt(offset.x, size.width, thumbRadiusPx))
                                },
                                onHorizontalDrag = { change, _ ->
                                    change.consume()
                                    currentOnFractionChange(scrubFractionAt(change.position.x, size.width, thumbRadiusPx))
                                },
                                onDragEnd = {
                                    dragging = false
                                    currentOnScrubFinished()
                                },
                                onDragCancel = {
                                    dragging = false
                                    currentOnScrubFinished()
                                },
                            )
                        }
                },
            ),
    ) {
        val trackHeight = (if (dragging) 5.dp else 3.5.dp).toPx()
        val thumbRadius = (if (dragging) 7.dp else 5.dp).toPx()
        val usableWidth = (size.width - thumbRadius * 2f).coerceAtLeast(1f)
        val centerY = size.height / 2f
        val thumbX = thumbRadius + usableWidth * clamped
        val cornerRadius = CornerRadius(trackHeight / 2f, trackHeight / 2f)

        drawRoundRect(
            color = inactiveColor,
            topLeft = Offset(thumbRadius, centerY - trackHeight / 2f),
            size = Size(usableWidth, trackHeight),
            cornerRadius = cornerRadius,
        )
        val activeWidth = (thumbX - thumbRadius).coerceAtLeast(0f)
        if (activeWidth > 0f) {
            drawRoundRect(
                color = activeColor,
                topLeft = Offset(thumbRadius, centerY - trackHeight / 2f),
                size = Size(activeWidth, trackHeight),
                cornerRadius = cornerRadius,
            )
        }
        if (enabled) {
            drawCircle(
                color = activeColor,
                radius = thumbRadius,
                center = Offset(thumbX, centerY),
            )
        }
    }
}

private fun scrubFractionAt(x: Float, widthPx: Int, thumbRadiusPx: Float): Float {
    val usable = (widthPx - thumbRadiusPx * 2f).coerceAtLeast(1f)
    return ((x - thumbRadiusPx) / usable).coerceIn(0f, 1f)
}

/** Compact single-line pill action for fullscreen video controls. */
@Composable
private fun FullscreenTopPillButton(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    visuallyDisabled: Boolean = false,
    primary: Boolean = false,
    active: Boolean = false,
    showRecordDot: Boolean = false,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.buttonCorner)
    val mutedLook = !enabled || visuallyDisabled
    val bg = when {
        primary -> v.buttonNormal.background
        mutedLook -> v.colors.elevated
        active -> v.colors.accent
        else -> v.colors.surface
    }
    val fg = when {
        primary -> v.buttonNormal.foreground
        mutedLook -> v.colors.muted
        active -> v.colors.onAccent
        else -> v.colors.text
    }
    val borderColor = when {
        primary -> v.buttonNormal.background
        active -> v.colors.accent
        else -> v.colors.border.copy(alpha = if (!mutedLook) 0.40f else 0.22f)
    }
    Box(
        modifier = Modifier
            .heightIn(min = 32.dp)
            .clip(shape)
            .background(bg, shape)
            .border(v.borderWidth, borderColor, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            if (showRecordDot) {
                Box(
                    Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (!mutedLook) v.colors.error else v.colors.muted),
                )
            }
            Text(
                text = text,
                style = esvCompactButtonStyle().let {
                    it.copy(
                        fontSize = it.fontSize * 0.82f,
                        lineHeight = it.lineHeight * 0.82f,
                        color = fg,
                    )
                },
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Dedicated top recording bar shown ONLY while paused (or on fallback tap during prepare),
 * staying completely hidden during active frame capture so no button pixels enter the recorded MP4.
 */
@Composable
private fun FullscreenRecordingToolbar(
    phase: FullscreenRecordingPhase,
    effectiveDurationUs: Long,
    canPauseResume: Boolean,
    resumeInFlight: Boolean,
    fullscreenLandscape: Boolean,
    onToggleLandscape: () -> Unit,
    onResume: () -> Unit,
    onStopAndSave: () -> Unit,
    onDiscard: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val pillShape = RoundedCornerShape(v.sheetCorner)
    val actionShape = RoundedCornerShape(v.buttonCorner)
    val barInteraction = remember { MutableInteractionSource() }
    val pillBg = esvDurationPillBg()
    val pillFg = esvDurationPillFg()
    Row(
        modifier = Modifier
            .statusBarsPadding()
            .padding(horizontal = 4.dp, vertical = 6.dp)
            .horizontalScroll(rememberScrollState())
            .clip(pillShape)
            .background(pillBg, pillShape)
            .border(v.borderWidth, v.colors.border.copy(alpha = 0.30f), pillShape)
            .clickable(
                interactionSource = barInteraction,
                indication = null,
            ) { /* Consume background taps so touching spacing inside the bar does not pass through to video. */ }
            .padding(horizontal = 7.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (phase == FullscreenRecordingPhase.PAUSED) {
            Icon(
                imageVector = EsvGlyphs.pause,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = pillFg,
            )
        } else {
            Box(
                Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(v.colors.error),
            )
        }
        val statusLabel = if (phase == FullscreenRecordingPhase.PREPARING) {
            stringResource(R.string.fullscreen_record_preparing)
        } else {
            val formattedTime = PreviewSeekPolicy.formatTimestamp((effectiveDurationUs / 1_000L).coerceAtLeast(0L))
            "${stringResource(R.string.fullscreen_record_paused)} $formattedTime"
        }
        Text(
            text = statusLabel,
            style = v.captionTextStyle.let {
                it.copy(
                    fontSize = it.fontSize * 0.82f,
                    lineHeight = it.lineHeight * 0.82f,
                    color = pillFg,
                    fontWeight = FontWeight.SemiBold,
                    fontFeatureSettings = "tnum",
                )
            },
            maxLines = 1,
            softWrap = false,
        )
        if (phase == FullscreenRecordingPhase.PAUSED && canPauseResume) {
            FullscreenRecordingToolbarAction(
                text = stringResource(R.string.fullscreen_record_resume),
                background = pillFg.copy(alpha = 0.18f),
                foreground = pillFg,
                border = pillFg.copy(alpha = 0.40f),
                shape = actionShape,
                enabled = !resumeInFlight,
                onClick = onResume,
            )
        }
        if (phase != FullscreenRecordingPhase.PREPARING) {
            FullscreenRecordingToolbarAction(
                text = stringResource(R.string.fullscreen_record_stop_save),
                background = v.colors.accent,
                foreground = v.colors.onAccent,
                border = v.colors.accent,
                shape = actionShape,
                enabled = !resumeInFlight,
                onClick = onStopAndSave,
            )
        }
        FullscreenRecordingToolbarAction(
            text = stringResource(if (fullscreenLandscape) R.string.player_rotate_portrait else R.string.player_rotate_landscape),
            background = v.colors.elevated.copy(alpha = 0.16f),
            foreground = pillFg,
            border = pillFg.copy(alpha = 0.28f),
            shape = actionShape,
            enabled = !resumeInFlight,
            onClick = onToggleLandscape,
        )
        FullscreenRecordingToolbarAction(
            text = stringResource(R.string.fullscreen_record_discard),
            background = v.colors.elevated.copy(alpha = 0.16f),
            foreground = pillFg.copy(alpha = 0.88f),
            border = pillFg.copy(alpha = 0.25f),
            shape = actionShape,
            enabled = !resumeInFlight,
            onClick = onDiscard,
        )
    }
}

@Composable
private fun FullscreenRecordingToolbarAction(
    text: String,
    background: Color,
    foreground: Color,
    border: Color,
    shape: RoundedCornerShape,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    Box(
        modifier = Modifier
            .heightIn(min = 28.dp)
            .clip(shape)
            .background(background, shape)
            .border(v.borderWidth, border, shape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 3.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = esvCompactButtonStyle().let {
                it.copy(
                    fontSize = it.fontSize * 0.78f,
                    lineHeight = it.lineHeight * 0.78f,
                    color = foreground,
                )
            },
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** One inline menu action: a standard text button with the existing localized label. */
@Composable
private fun BrowserMenuAction(text: String, onClick: () -> Unit, enabled: Boolean = true) {
    TextButton(onClick = onClick, enabled = enabled, modifier = Modifier.heightIn(min = 48.dp)) { Text(text) }
}
