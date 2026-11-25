package com.easysavevideo.app.ui

import com.easysavevideo.app.ui.shell.EsvDialog
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.ui.shell.*
import com.easysavevideo.app.discovery.DiscoveryCardOpenRequest
import com.easysavevideo.app.discovery.discoveryCardOpenRequest
import com.easysavevideo.app.discovery.AndroidDiscoveryController
import com.easysavevideo.app.discovery.DiscoveryBodyRecovery
import com.easysavevideo.app.discovery.discoveryBodyRecovery
import com.easysavevideo.app.discovery.discoveryBodyRecoveryLabel
import com.easysavevideo.app.discovery.dispatchDiscoveryBodyRecovery
import com.easysavevideo.app.discovery.DiscoveryBodyState
import com.easysavevideo.app.discovery.discoveryBodyState
import com.easysavevideo.app.discovery.discoveryBodyText
import com.easysavevideo.app.discovery.BuildDiscovery
import com.easysavevideo.app.discovery.DiscoveryPagerPolicy
import com.easysavevideo.app.discovery.DiscoveryPresentationPolicy
import com.easysavevideo.app.discovery.DiscoveryControlRequest
import com.easysavevideo.app.discovery.DiscoveryLocalAction
import com.easysavevideo.app.discovery.DiscoveryFilterDraft
import com.easysavevideo.app.discovery.DiscoveryFilterClaim
import com.easysavevideo.app.discovery.DiscoveryFilterTextField
import androidx.compose.ui.platform.LocalContext
import com.easysavevideo.app.discovery.DiscoveryWebFallbackPolicy
import com.easysavevideo.app.discovery.FilterCopyText
import com.easysavevideo.app.discovery.OpenSourceCopyText
import com.easysavevideo.app.discovery.DiscoveryFilterPresentationPolicy
import com.easysavevideo.app.discovery.RightsPresentationPolicy
import com.easysavevideo.app.theme.*
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
import com.easysavevideo.app.R
import com.easysavevideo.core.model.*
import com.easysavevideo.discovery.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import com.easysavevideo.discovery.thumbnail.DiscoveryThumbnailStatus
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun DiscoveryScreen(controller: AndroidDiscoveryController, settings: DiscoverySettings, active: Boolean,
    onSettings: (SettingsEdit.DiscoveryEdit) -> Unit, onBrowser: () -> Unit, onOpen: (DiscoveryCardOpenRequest) -> Boolean,
    onLink: (String) -> Unit, onLibrary: () -> Unit, onManageProviders: () -> Unit,
    evaluationControls: @Composable () -> Unit = {},
    onEvaluateCandidate: ((com.easysavevideo.app.discovery.DiscoveryControlTarget?, com.easysavevideo.discovery.PendingVideoCandidate, Long) -> Unit)? = null,
    canClearQuery: () -> Boolean = { false }, settingsEditable: Boolean = true,
    addressVisit: Any, addressAction: Any, canOpenAddress: () -> Boolean, canEditAddress: () -> Boolean,
    onOpenAddress: (String, () -> Boolean) -> Boolean,
    onHistory: () -> Unit = {}, onBookmarks: () -> Unit = {}, onIncognito: () -> Unit = {},
    recentQueries: DiscoveryRecentQueries = DiscoveryRecentQueries.session) {
    val v = LocalEsvVisuals.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
    val tentativeSplit = responsivePaneLayout(maxWidth.value - 2 * v.spacingMedium.value,
        maxHeight.value - 2 * v.spacingSmall.value, LocalDensity.current.fontScale, v.spacingCompact.value).split
    val outerHorizontalPadding = if (tentativeSplit) v.spacingMedium else v.spacingCompact
    val paneLayout = responsivePaneLayout(maxWidth.value - 2 * outerHorizontalPadding.value,
        maxHeight.value - 2 * v.spacingSmall.value, LocalDensity.current.fontScale, v.spacingCompact.value)
    val screenMaxHeight = maxHeight
    val optionsScroll = rememberScrollState()
    val headerScroll = rememberScrollState()
    val density = LocalDensity.current
    // Measured natural height (dp) of the header inputs; re-measured when text size or width changes.
    var measuredInputHeight by remember(density.fontScale, maxWidth) { mutableStateOf<Float?>(null) }
    // The applied query the user expanded the collapsed header for; a new search collapses it again.
    var headerExpandedFor by rememberSaveable { mutableStateOf<String?>(null) }
    var headerInputFocused by remember { mutableStateOf(false) }
    val pagerScroll = rememberScrollState()
    val queryDescription = stringResource(R.string.flow_query_description)
    val state = controller.state
    var options by rememberSaveable { mutableStateOf(false) }
    val optionsIsModal = options && !paneLayout.split
    BackHandler(enabled = options) { options = false }
    var showPending by remember { mutableStateOf(false) }
    var cardOpenRejected by remember { mutableStateOf(false) }
    val localControlActive by rememberUpdatedState(active)
    var localControlState by remember(controller) { mutableStateOf(DiscoveryPrivacyState()) }
    val localControlActions = remember(controller) {
        DiscoveryPrivacyActions({ localControlActive }, {
            val current = controller.state
            DiscoveryPrivacyAvailability(current.ready, current.storageUnavailable, current.controlTarget,
                current.status?.providers?.map { it.providerId }?.toSet().orEmpty(), controller.localControlState.busy)
        }, controller::confirmLocalControl, controller::refreshHistoryStatistics) { localControlState = it }
    }
    DisposableEffect(localControlActions) { onDispose { localControlActions.close() } }
    val localControlPrompt = localControlState.prompt
    val localControlConfirm = localControlPrompt?.request
    var safeDisableConfirm by remember { mutableStateOf<DiscoveryFilterClaim?>(null) }
    var rightsDetails by remember { mutableStateOf<VideoSearchResult?>(null) }
    var blacklistConfirm by remember { mutableStateOf<BlacklistConfirmTarget?>(null) }
    val siteSearchMode = controller.siteSearchMode
    val mode2State = controller.mode2SiteController.state
    fun requestBlacklistConfirm(urlOrHost: String, title: String?) {
        if (!active || (options && !paneLayout.split) || localControlConfirm != null ||
            safeDisableConfirm != null || rightsDetails != null || blacklistConfirm != null) return
        val domain = SiteBlacklistPolicy.normalizeHost(urlOrHost) ?: return
        blacklistConfirm = BlacklistConfirmTarget(domain = domain, title = title)
    }
    val requestBlacklistConfirmResult: (VideoSearchResult) -> Unit = { item ->
        requestBlacklistConfirm(item.canonicalPageUrl, item.title)
    }
    LaunchedEffect(active) { if (!active) blacklistConfirm = null }
    val pendingBrowserQuery = controller.pendingBrowserQuery
    val storedDraft = controller.filterDraft
    val appliedReadable = state.ready && !state.storageUnavailable
    val draft = DiscoveryFilterPresentationPolicy.reconcile(storedDraft, state.profile, state.demo, appliedReadable)
    val editClaim = state.controlTarget?.let { DiscoveryFilterClaim(it, state.demo, draft) }
    val queryClearLifecycle = controller.clearQueryLifecycle
    val cardNavigationLifecycle = controller.cardNavigationLifecycle
    val currentQueryClearInteractive by rememberUpdatedState {
        active && canClearQuery() && !(options && !paneLayout.split) && localControlConfirm == null &&
            safeDisableConfirm == null && rightsDetails == null && blacklistConfirm == null
    }
    val presentationCopy = discoveryPresentationCopy()
    val rightsCopy = rightsPresentationCopy()
    val copyResources = LocalContext.current.resources
    val filterCopy = FilterCopyText { key, args -> copyResources.getString(key.resource, *args) }
    val openSourceCopy = OpenSourceCopyText { key, args -> copyResources.getString(key.resource, *args) }
    val validation = DiscoveryFilterPresentationPolicy.validate(draft, filterCopy)
    val choices = DiscoveryFilterPresentationPolicy.admittedSources(state.admittedProviderDescriptors, state.demo, filterCopy, openText = openSourceCopy)
    val editable = state.ready && !state.storageUnavailable && !controller.filterControlsBusy &&
        storedDraft == draft && editClaim != null
    val canSearch = editable && DiscoveryFilterPresentationPolicy.canSubmit(draft)
    SideEffect {
        if (pendingBrowserQuery != null) controller.applyBrowserQuery(pendingBrowserQuery)
        else if (appliedReadable && storedDraft != draft) controller.updateFilterDraft(storedDraft, draft)
    }
    val focus = LocalFocusManager.current
    // The visit owns text; this attempt's epoch/revision changes only retire its callbacks.
    var addressText by remember(addressVisit) { mutableStateOf(controller.rememberedAddressDraft) }
    LaunchedEffect(siteSearchMode, mode2State.restoredEntryUrl) {
        val restored = mode2State.restoredEntryUrl
        if (siteSearchMode && addressText.isBlank() && !restored.isNullOrBlank() && restored != controller.lastAutoRestoredMode2Url) {
            addressText = restored
            controller.updateRememberedAddressDraft(restored)
            controller.markMode2AutoRestored(restored)
        }
    }
    var addressFeedback by remember(addressVisit) { mutableStateOf<DiscoveryAddressFeedback?>(null) }
    val addressInput = remember(addressAction) { DiscoveryAddressInput() }
    var addressToken by remember(addressInput) { mutableStateOf(addressInput.gate.token) }
    DisposableEffect(addressInput) { onDispose { addressInput.gate.retire() } }
    // Read mutable local modal owners at the callback boundary, even before recomposition.
    // Only layout is refreshed; the Main owner callback stays captured to this visit.
    val addressSplit by rememberUpdatedState(paneLayout.split)
    val addressInteractive = { active && canOpenAddress() && !(options && !addressSplit) &&
        localControlState.prompt == null && safeDisableConfirm == null && rightsDetails == null && blacklistConfirm == null }
    val addressActionCurrent = { addressInteractive() && canEditAddress() }
    val renderedAddress = addressText
    val renderedAddressToken = addressToken
    val openAddress = {
        if (siteSearchMode) {
            if (addressInteractive() && addressActionCurrent() && renderedAddress.isNotEmpty()) {
                focus.clearFocus()
                addressFeedback = null
                controller.mode2SiteController.startSiteCrawl(renderedAddress)
            }
        } else {
            addressInput.submit(renderedAddress, renderedAddressToken, addressInteractive,
                tokenChanged = { addressToken = it }, clearFocus = { focus.clearFocus() },
                open = onOpenAddress, feedback = { addressFeedback = it }, actionCurrent = addressActionCurrent)
        }
    }
    val grid = rememberLazyGridState()
    val pendingGrid = rememberLazyGridState()
    val mode2Grid = rememberLazyGridState()
    val newTabScroll = rememberScrollState()
    val emptyBodyScroll = rememberScrollState()
    var lastPendingQueryKey by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(state.profile.queryKey) {
        if (lastPendingQueryKey != null && lastPendingQueryKey != state.profile.queryKey) {
            pendingGrid.scrollToItem(0)
        }
        lastPendingQueryKey = state.profile.queryKey
    }
    LaunchedEffect(options, state.controlTarget) {
        if (options && state.controlTarget != null) controller.refreshHistoryStatistics(state.controlTarget)
    }
    LaunchedEffect(state.controlTarget, state.storageUnavailable, state.status, controller.localControlState.busy, active) {
        localControlActions.reconcile()
    }
    fun currentClaimValid(claim: DiscoveryFilterClaim): Boolean {
        val current = controller.state
        return DiscoveryFilterPresentationPolicy.validClaim(claim, controller.filterDraft, current.controlTarget,
            current.profile, current.demo, current.ready, current.storageUnavailable, controller.filterControlsBusy)
    }
    fun edit(value: DiscoveryFilterDraft) {
        val claim = editClaim ?: return
        if (currentClaimValid(claim)) controller.updateFilterDraft(storedDraft, value)
    }
    fun editText(field: DiscoveryFilterTextField, value: String) {
        val claim = editClaim ?: return
        controller.editFilterText(claim, field, value)
    }
    fun search(): Boolean {
        if (siteSearchMode) {
            val accepted = controller.mode2SiteController.searchKeyword(draft.query, renderedAddress)
            if (accepted) { focus.clearFocus(); headerExpandedFor = null }
            return accepted
        }
        val accepted = controller.submitFilterDraft(draft, state.controlTarget)
        if (accepted) { focus.clearFocus(); recentQueries.record(draft.query); headerExpandedFor = null }
        return accepted
    }
    val bodyState = discoveryBodyState(
        hasResults = state.results.isNotEmpty(), hasPendingCandidates = state.pendingCandidates.isNotEmpty(),
        showPending = showPending, ready = state.ready, storageUnavailable = state.storageUnavailable,
        searchPending = controller.filterSearchPending, nextPagePending = state.nextPagePending, status = state.status,
    )
    // PPT 6 new-tab page until a query is applied; results, candidates and pending searches use PPT 7/8.
    val newTab = bodyState != DiscoveryBodyState.CONTENT && bodyState != DiscoveryBodyState.PENDING_CANDIDATES &&
        bodyState != DiscoveryBodyState.SEARCHING && state.profile.query.isBlank()
    var statusDetails by rememberSaveable { mutableStateOf(false) }
    var advancedOptions by rememberSaveable { mutableStateOf(false) }
    // PPT 25: an empty body gets the space; the pager appears once any page exists.
    val showPager = !newTab && (state.results.isNotEmpty() || state.materializedPages > 0)
    val webFallbackUrl = DiscoveryWebFallbackPolicy.searchUrl(
        if (draft.query.isNotBlank()) draft.query else state.profile.query,
    )
    val page = state.page
    LaunchedEffect(page, state.controlTarget) { cardOpenRejected = false }
    PreserveDiscoveryReadingAnchor(
        grid = grid,
        pageKey = com.easysavevideo.app.discovery.DiscoveryReadingAnchorPolicy.key(page, state.profile.queryKey, state.demo),
        resultIds = state.results.map { it.resultId },
        restoredFromStamp = state.restoredPageFromStamp,
        visible = active && !siteSearchMode && bodyState == DiscoveryBodyState.CONTENT && !showPending && !optionsIsModal &&
            localControlConfirm == null && safeDisableConfirm == null && rightsDetails == null && blacklistConfirm == null,
        currentPageKey = {
            controller.state.let { current ->
                com.easysavevideo.app.discovery.DiscoveryReadingAnchorPolicy.key(current.page, current.profile.queryKey, current.demo)
            }
        },
        leadingItems = DISCOVERY_STATUS_LEADING_ITEMS,
    )
    LaunchedEffect(page?.stamp, page?.revision, page?.pageIndex, active, siteSearchMode, showPending, optionsIsModal, localControlConfirm, safeDisableConfirm, rightsDetails, blacklistConfirm) {
        if (page == null || !active || showPending || optionsIsModal || localControlConfirm != null || safeDisableConfirm != null || rightsDetails != null) return@LaunchedEffect
        if (siteSearchMode || blacklistConfirm != null) return@LaunchedEffect
        val tracker = ShownVisibilityTracker()
        val results = state.results.associateBy { it.resultId }
        while (true) {
            val layout = grid.layoutInfo
            val visible = layout.visibleItemsInfo.associateBy { it.key.toString() }
            val now = SystemClock.elapsedRealtime()
            results.forEach { (id, result) ->
                val item = visible[id]
                val fraction = if (item == null) 0.0 else DiscoveryPresentationPolicy.fraction(
                    item.offset.x, item.offset.y, item.size.width, item.size.height, layout.viewportSize.width,
                    layout.viewportStartOffset, layout.viewportEndOffset, active, !optionsIsModal && localControlConfirm == null && safeDisableConfirm == null && rightsDetails == null)
                if (tracker.update(id, fraction.coerceIn(0.0, 1.0), now)) controller.recordSeen(page, result, SeenEvent.SHOWN)
            }
            delay(100)
        }
    }
    val thumbnailVisible = active && !siteSearchMode && bodyState == DiscoveryBodyState.CONTENT && !showPending && !optionsIsModal &&
        localControlConfirm == null && safeDisableConfirm == null && rightsDetails == null && blacklistConfirm == null &&
        !state.saveActive && !state.recordingActive && state.status?.powerPolicy?.allowsRequests == true &&
        !controller.filterSearchPending &&
        // Demo pages are revision 0 and never fetch thumbnails; reporting their viewport would trip the session contract.
        !state.demo
    DisposableEffect(controller) { onDispose { controller.clearThumbnailViewport() } }
    LaunchedEffect(page, state.results, thumbnailVisible, state.configurationIntent, state.sourceRevision, state.commonsEnabled,
        state.thumbnailGeneration, controller.thumbnailRequestGeneration) {
        if (page == null || !thumbnailVisible) {
            controller.clearThumbnailViewport()
        } else snapshotFlow {
            grid.layoutInfo.visibleItemsInfo.sortedWith(compareBy({ it.offset.y }, { it.offset.x })).map { it.key.toString() }
                .filter { it != DISCOVERY_STATUS_ITEM_KEY }
        }.distinctUntilChanged().collect { ids -> controller.updateThumbnailViewport(page, state.results, ids) }
    }
    val optionsContent: @Composable (Modifier, DiscoveryFilterPanelPresentation) -> Unit = { panelModifier, presentation ->
        val panel = discoveryFilterPanelVisuals(v, presentation)
        val cardColor = discoveryOptionsCardContainer(presentation)
        val compactScale = LocalDensity.current.fontScale <= 1.3f
        var showCapabilities by rememberSaveable { mutableStateOf(false) }
        var showHistoryNotes by rememberSaveable { mutableStateOf(false) }
        val draftDirty = DiscoveryFilterPresentationPolicy.isDirty(draft)
        val controlReady = active && state.controlTarget != null && !state.storageUnavailable &&
            !controller.localControlState.busy && localControlPrompt == null
        Column(panelModifier.fillMaxWidth().background(panel.background, RoundedCornerShape(panel.corner))
            .clip(RoundedCornerShape(panel.corner))
            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(panel.corner))
            .padding(v.spacingLarge).verticalScroll(optionsScroll), verticalArrangement = Arrangement.spacedBy(v.spacingCompact)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
            ) {
                Box(
                    Modifier.size(36.dp).background(v.colors.accent.copy(alpha = 0.12f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(EsvGlyphs.filter, contentDescription = null, modifier = Modifier.size(18.dp), tint = v.colors.accent)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                    EsvText(stringResource(R.string.flow_discoveryscreen_21), style = v.titleTextStyle, maxLines = 2)
                    if (draftDirty) {
                        DiscoveryOptionsBadge(stringResource(R.string.discovery_options_draft_modified), highlighted = true)
                    }
                }
                EsvButton(stringResource(R.string.flow_discoveryscreen_22), onClick = { options = false })
            }
            if (state.notice != null) {
                DiscoveryOptionsNoticeBanner {
                    state.notice?.let { EsvText(DiscoveryPresentationPolicy.noticeText(it, presentationCopy), style = v.captionTextStyle) }
                }
            }
            // Common choices first (policy, page size, source and duration draft); the rest is one tap away.
            DiscoveryOptionsSectionCard(
                title = stringResource(R.string.discovery_options_section_display),
                containerColor = cardColor,
                icon = EsvGlyphs.list,
            ) {
                EsvText(stringResource(R.string.flow_discoveryscreen_25), style = v.captionTextStyle, color = v.colors.muted)
                // V7 B4: dropdown/segmented controls; the panel keeps its 10..100 page steps and the 1..6 columns.
                DiscoveryRepeatDropdown(settings.repeatPolicy, settingsEditable) { onSettings(SettingsEdit.DiscoveryRepeat(it)) }
                EsvText(stringResource(R.string.discovery_copy_18, settings.pageSize, settings.columns), style = v.captionTextStyle, color = v.colors.muted)
                DiscoveryPageSizeDropdown(settings.pageSize, discoveryPanelPageSizeChoices(settings.pageSize), settingsEditable) {
                    onSettings(SettingsEdit.DiscoveryPageSizeSet(it))
                }
            }
            DiscoveryOptionsSectionCard(
                title = stringResource(R.string.flow_discoveryscreen_35),
                containerColor = cardColor,
                icon = EsvGlyphs.filter,
                trailing = {
                    DiscoveryOptionsBadge(
                        text = if (draft.sourceNamespaces.isEmpty()) stringResource(R.string.discovery_options_sources_reset_all)
                        else stringResource(R.string.discovery_options_sources_selected, draft.sourceNamespaces.size),
                        highlighted = draft.sourceNamespaces.isNotEmpty(),
                    )
                },
            ) {
                EsvText(stringResource(R.string.discovery_options_section_sources), style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Medium))
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    DiscoveryOptionsSourceChip(
                        label = stringResource(R.string.discovery_copy_27),
                        selected = draft.sourceNamespaces.isEmpty(),
                        enabled = editable,
                        contentDescription = stringResource(R.string.discovery_copy_27),
                        filledPrimary = true,
                        onClick = { edit(draft.copy(sourceNamespaces = emptySet())) },
                    )
                    choices.forEach { choice ->
                        val selected = DiscoveryFilterPresentationPolicy.isSelected(draft.sourceNamespaces, choice.namespace)
                        DiscoveryOptionsSourceChip(
                            label = choice.label,
                            selected = selected,
                            enabled = editable && (selected || draft.sourceNamespaces.size < 100),
                            contentDescription = stringResource(
                                if (selected) R.string.discovery_options_source_toggle_remove else R.string.discovery_options_source_toggle_add,
                                choice.label,
                                choice.namespace,
                            ),
                            showRemoveCue = selected,
                            onClick = {
                                edit(
                                    if (selected) DiscoveryFilterPresentationPolicy.removeSource(draft, choice.namespace)
                                    else DiscoveryFilterPresentationPolicy.addSource(draft, choice),
                                )
                            },
                        )
                    }
                }
                if (choices.isEmpty()) EsvText(stringResource(R.string.flow_discoveryscreen_37), style = v.captionTextStyle, color = v.colors.muted)
                DiscoveryFilterPresentationPolicy.unavailableNamespaces(draft.sourceNamespaces, choices).forEach { namespace ->
                    DiscoveryOptionsInfoBox(error = true) {
                        EsvText(stringResource(R.string.discovery_copy_31, namespace), style = v.captionTextStyle, color = v.colors.error)
                        EsvDestructiveButton(
                            if (draft.sourceNamespaces.size == 1) stringResource(R.string.discovery_copy_32, namespace) else stringResource(R.string.discovery_copy_30, namespace),
                            onClick = { edit(DiscoveryFilterPresentationPolicy.removeSource(draft, namespace)) },
                            enabled = editable,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                EsvText(stringResource(R.string.flow_discoveryscreen_39), style = v.captionTextStyle, color = v.colors.muted)
                HorizontalDivider(color = v.colors.border.copy(alpha = 0.14f))
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    EsvText(stringResource(R.string.discovery_options_section_duration), style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Medium))
                    if (draft.minimumSeconds.isNotEmpty() || draft.maximumSeconds.isNotEmpty()) {
                        TextButton(
                            onClick = { edit(draft.copy(minimumSeconds = "", maximumSeconds = "")) },
                            enabled = editable,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(stringResource(R.string.discovery_options_duration_clear), style = esvChipStyle(), color = v.colors.accent)
                        }
                    }
                }
                val minShort = stringResource(R.string.discovery_options_duration_min_short)
                val maxShort = stringResource(R.string.discovery_options_duration_max_short)
                val minFull = stringResource(R.string.discovery_copy_33)
                val maxFull = stringResource(R.string.discovery_copy_34)
                val durPlaceholder = stringResource(R.string.discovery_options_duration_placeholder)
                val durUnit = stringResource(R.string.discovery_options_duration_unit)
                if (compactScale) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingSmall), verticalAlignment = Alignment.Top) {
                        DurationFilterField(minShort, draft.minimumSeconds, editable, Modifier.weight(1f), minFull, durPlaceholder, durUnit) {
                            editText(DiscoveryFilterTextField.MINIMUM_SECONDS, it)
                        }
                        DurationFilterField(maxShort, draft.maximumSeconds, editable, Modifier.weight(1f), maxFull, durPlaceholder, durUnit) {
                            editText(DiscoveryFilterTextField.MAXIMUM_SECONDS, it)
                        }
                    }
                } else {
                    DurationFilterField(minShort, draft.minimumSeconds, editable, Modifier.fillMaxWidth(), minFull, durPlaceholder, durUnit) {
                        editText(DiscoveryFilterTextField.MINIMUM_SECONDS, it)
                    }
                    DurationFilterField(maxShort, draft.maximumSeconds, editable, Modifier.fillMaxWidth(), maxFull, durPlaceholder, durUnit) {
                        editText(DiscoveryFilterTextField.MAXIMUM_SECONDS, it)
                    }
                }
                EsvText(stringResource(R.string.discovery_copy_35), style = v.captionTextStyle, color = v.colors.muted)
                HorizontalDivider(color = v.colors.border.copy(alpha = 0.14f))
                DiscoveryOptionsSwitchRow(
                    title = stringResource(R.string.discovery_options_include_unknown_title),
                    subtitle = stringResource(R.string.discovery_options_include_unknown_desc),
                    icon = EsvGlyphs.history,
                    checked = draft.includeUnknownDuration,
                    enabled = editable,
                ) { checked ->
                    edit(draft.copy(includeUnknownDuration = checked))
                }
                DiscoveryOptionsSwitchRow(
                    title = stringResource(R.string.discovery_options_safe_search_title),
                    subtitle = stringResource(R.string.discovery_options_safe_search_desc),
                    icon = EsvGlyphs.shield,
                    checked = draft.safeSearch,
                    enabled = editable,
                ) { checked ->
                    if (!checked) editClaim?.takeIf(::currentClaimValid)?.let { safeDisableConfirm = it }
                    else edit(draft.copy(safeSearch = true))
                }
                validation.error?.let { err ->
                    DiscoveryOptionsNoticeBanner(error = true) {
                        EsvText(err, style = v.captionTextStyle, color = v.colors.error)
                    }
                }
                // An accepted search closes the options surface so the results are not hidden behind it.
                EsvCompactPrimaryButton(
                    stringResource(R.string.flow_discoveryscreen_43),
                    onClick = { if (search()) options = false },
                    enabled = canSearch,
                    modifier = Modifier.fillMaxWidth(),
                    icon = EsvGlyphs.search,
                )
                if (draftDirty) {
                    EsvSecondaryButton(
                        stringResource(R.string.discovery_options_reset_draft_short),
                        onClick = { edit(DiscoveryFilterPresentationPolicy.fromProfile(state.profile, state.demo)) },
                        enabled = editable,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                EsvText(stringResource(R.string.discovery_copy_26), style = v.captionTextStyle, color = v.colors.muted)
            }
            val blockedList = controller.blockedDomains.toList()
            DiscoveryOptionsSectionCard(
                title = stringResource(R.string.discovery_blacklist_section_title),
                containerColor = cardColor,
                icon = EsvGlyphs.shield,
                trailing = {
                    DiscoveryOptionsBadge(
                        text = stringResource(R.string.discovery_blacklist_count_badge, blockedList.size),
                        highlighted = blockedList.isNotEmpty(),
                    )
                },
            ) {
                EsvText(stringResource(R.string.discovery_blacklist_section_subtitle), style = v.captionTextStyle, color = v.colors.muted)
                if (blockedList.isEmpty()) {
                    EsvText(stringResource(R.string.discovery_blacklist_empty), style = v.captionTextStyle, color = v.colors.muted)
                } else {
                    blockedList.forEach { domain ->
                        val removeDesc = stringResource(R.string.discovery_blacklist_remove_description, domain)
                        Row(
                            Modifier.fillMaxWidth()
                                .background(v.colors.elevated, RoundedCornerShape(v.corner))
                                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.corner))
                                .padding(horizontal = v.spacingSmall, vertical = v.spacingExtraSmall),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                        ) {
                            EsvText(domain, style = esvCompactBodyStyle(), maxLines = 1, modifier = Modifier.weight(1f))
                            TextButton(
                                onClick = { controller.removeBlacklistedDomain(domain) },
                                modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = removeDesc },
                            ) {
                                Text(stringResource(R.string.discovery_blacklist_remove), style = esvChipStyle(), color = v.colors.accent, maxLines = 1)
                            }
                        }
                    }
                    EsvDestructiveButton(
                        stringResource(R.string.discovery_blacklist_clear_all),
                        onClick = { controller.clearBlacklistedDomains() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            DiscoveryOptionsAdvancedToggle(
                expanded = advancedOptions,
                title = stringResource(if (advancedOptions) R.string.discovery_visual_advanced_hide else R.string.discovery_visual_advanced_show),
                subtitle = stringResource(R.string.discovery_options_advanced_subtitle),
                containerColor = cardColor,
                onToggle = { advancedOptions = !advancedOptions },
            )
            // Advanced: sort, layout/request budget, applied summary, source management and local history controls.
            if (advancedOptions) {
                DiscoveryOptionsSectionCard(
                    title = stringResource(R.string.discovery_options_sort_title),
                    containerColor = cardColor,
                    icon = EsvGlyphs.list,
                ) {
                    EsvText(stringResource(R.string.flow_discoveryscreen_23), style = v.captionTextStyle, color = v.colors.muted)
                    val sortEnabled = state.ready && !state.storageUnavailable
                    val sortRows = if (compactScale) ResultSort.entries.chunked(2) else ResultSort.entries.map { listOf(it) }
                    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                        sortRows.forEach { pair ->
                            Row(
                                Modifier.fillMaxWidth().height(IntrinsicSize.Max),
                                horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                            ) {
                                pair.forEach { order ->
                                    DiscoveryOptionsChoiceChip(
                                        label = DiscoveryPresentationPolicy.sortLabel(order, presentationCopy),
                                        selected = state.profile.sortOrder == order,
                                        enabled = sortEnabled,
                                        modifier = Modifier.weight(1f).fillMaxHeight(),
                                        onClick = { controller.updateSort(order) },
                                    )
                                }
                                if (compactScale && pair.size == 1) Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                    EsvText(stringResource(R.string.discovery_copy_17), style = v.captionTextStyle, color = v.colors.muted)
                }
                DiscoveryOptionsSectionCard(
                    title = stringResource(R.string.discovery_options_section_layout_budget),
                    containerColor = cardColor,
                    icon = EsvGlyphs.grid,
                ) {
                    EsvText(stringResource(R.string.discovery_options_columns_label, settings.columns), style = v.captionTextStyle, color = v.colors.muted)
                    DiscoveryColumnsSegmented(settings.columns, settingsEditable) { onSettings(SettingsEdit.DiscoveryColumnsSet(it)) }
                    EsvText(stringResource(R.string.discovery_options_intensity_label), style = v.captionTextStyle, color = v.colors.muted)
                    DiscoveryIntensitySegmented(settings.mode, settingsEditable) { onSettings(SettingsEdit.DiscoveryIntensity(it)) }
                    HorizontalDivider(color = v.colors.border.copy(alpha = 0.14f))
                    DiscoveryPowerControls(state, controller)
                }
                DiscoveryOptionsSectionCard(
                    title = stringResource(R.string.flow_discoveryscreen_31),
                    containerColor = cardColor,
                    icon = EsvGlyphs.check,
                ) {
                    DiscoveryOptionsInfoBox {
                        if (appliedReadable) {
                            EsvText(stringResource(R.string.discovery_copy_22, DiscoveryFilterPresentationPolicy.sourceSummary(state.profile.filters, choices, filterCopy)), style = v.captionTextStyle)
                            EsvText(DiscoveryFilterPresentationPolicy.durationSummary(state.profile.filters, filterCopy), style = v.captionTextStyle)
                            EsvText(stringResource(R.string.discovery_copy_25, if (state.profile.filters.safeSearch) stringResource(R.string.discovery_copy_23) else stringResource(R.string.discovery_copy_24)), style = v.captionTextStyle)
                        } else {
                            EsvText(stringResource(R.string.flow_discoveryscreen_34), style = v.captionTextStyle, color = v.colors.muted)
                        }
                    }
                }
                DiscoveryOptionsSectionCard(
                    title = stringResource(R.string.flow_discoveryscreen_45),
                    containerColor = cardColor,
                    icon = EsvGlyphs.tools,
                ) {
                    EsvSecondaryButton(
                        stringResource(R.string.flow_discoveryscreen_47),
                        onClick = { options = false; onManageProviders() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (state.commonsConfigured) {
                        DiscoveryOptionsSwitchRow(
                            title = stringResource(R.string.discovery_options_commons_toggle_title),
                            subtitle = stringResource(R.string.discovery_copy_39),
                            checked = state.commonsEnabled,
                            enabled = true,
                        ) { enabled ->
                            controller.enableCommons(enabled)
                        }
                    } else {
                        EsvText(stringResource(R.string.discovery_copy_40), style = v.captionTextStyle, color = v.colors.muted)
                    }
                    DiscoveryOptionsSubDisclosure(
                        expanded = showCapabilities,
                        label = stringResource(if (showCapabilities) R.string.discovery_options_capabilities_hide else R.string.discovery_options_capabilities_show),
                        onToggle = { showCapabilities = !showCapabilities },
                    ) {
                        choices.forEach { choice ->
                            EsvText(choice.label, style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Medium))
                            DiscoveryFilterPresentationPolicy.capabilityText(choice, filterCopy, openSourceCopy).forEach { line ->
                                EsvText(line, style = v.captionTextStyle, color = v.colors.muted)
                            }
                        }
                        DiscoveryFilterPresentationPolicy.unknownDescriptorIds(state.admittedProviderDescriptors, choices).forEach {
                            EsvText(stringResource(R.string.discovery_copy_38, it), style = v.captionTextStyle, color = v.colors.muted)
                        }
                        EsvText(DiscoveryFilterPresentationPolicy.nativeHistoryNotice(filterCopy), style = v.captionTextStyle, color = v.colors.muted)
                    }
                    HorizontalDivider(color = v.colors.border.copy(alpha = 0.14f))
                    SearxngSourceSettings(controller.sourceSettings)
                    HorizontalDivider(color = v.colors.border.copy(alpha = 0.14f))
                    VerificationServiceSettings(controller.verificationSettings)
                }
                DiscoveryOptionsSectionCard(
                    title = stringResource(R.string.flow_discoveryscreen_49),
                    containerColor = cardColor,
                    icon = EsvGlyphs.history,
                ) {
                    if (state.demo) {
                        DiscoveryOptionsNoticeBanner(error = true) {
                            EsvText(stringResource(R.string.discovery_copy_44), style = v.captionTextStyle, color = v.colors.error)
                        }
                    }
                    DiscoveryPrivacyOperationStatus(controller) { localControlActive }
                    if (localControlState.stale) {
                        DiscoveryOptionsNoticeBanner(error = true) {
                            EsvText(stringResource(R.string.discovery_privacy_stale), style = v.captionTextStyle, color = v.colors.error)
                            EsvSecondaryButton(stringResource(R.string.discovery_privacy_dismiss), onClick = localControlActions::dismissStale, enabled = active, modifier = Modifier.fillMaxWidth())
                        }
                    }
                    val statistics = state.historyStatistics
                    DiscoveryOptionsInfoBox {
                        if (statistics != null) {
                            EsvText(DiscoveryPresentationPolicy.statisticsText(stringResource(R.string.discovery_copy_45), statistics.currentProfile, presentationCopy), style = v.captionTextStyle)
                            EsvText(DiscoveryPresentationPolicy.statisticsText(stringResource(R.string.discovery_copy_46), statistics.allProfiles, presentationCopy), style = v.captionTextStyle)
                        } else {
                            EsvText(
                                if (state.historyStatisticsUnavailable || state.storageUnavailable) stringResource(R.string.discovery_copy_47)
                                else stringResource(R.string.discovery_copy_48),
                                style = v.captionTextStyle,
                                color = v.colors.muted,
                            )
                        }
                    }
                    EsvSecondaryButton(
                        stringResource(R.string.flow_discoveryscreen_53),
                        onClick = { controller.refreshHistoryStatistics(state.controlTarget) },
                        enabled = controlReady,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    EsvDestructiveButton(
                        stringResource(R.string.discovery_copy_49),
                        onClick = { localControlActions.begin(DiscoveryLocalAction.CLEAR_CURRENT_HISTORY) },
                        enabled = controlReady,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    EsvDestructiveButton(
                        stringResource(R.string.discovery_copy_50),
                        onClick = { localControlActions.begin(DiscoveryLocalAction.CLEAR_ALL_HISTORY) },
                        enabled = controlReady,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    state.status?.providers?.forEach { progress ->
                        HorizontalDivider(color = v.colors.border.copy(alpha = 0.14f))
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                            EsvText(DiscoveryPresentationPolicy.providerProgressText(progress, presentationCopy), style = v.captionTextStyle, color = v.colors.muted)
                            EsvDestructiveButton(
                                stringResource(R.string.discovery_copy_51, progress.providerId),
                                onClick = { localControlActions.begin(DiscoveryLocalAction.RESET_PROVIDER_PROGRESS, progress.providerId) },
                                enabled = controlReady,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }
                    DiscoveryOptionsSubDisclosure(
                        expanded = showHistoryNotes,
                        label = stringResource(if (showHistoryNotes) R.string.discovery_options_notes_hide else R.string.discovery_options_notes_show),
                        onToggle = { showHistoryNotes = !showHistoryNotes },
                    ) {
                        EsvText(stringResource(R.string.discovery_copy_42), style = v.captionTextStyle, color = v.colors.muted)
                        EsvText(stringResource(R.string.discovery_copy_43), style = v.captionTextStyle, color = v.colors.muted)
                        EsvText(DiscoveryPresentationPolicy.retentionNotice(copy = presentationCopy), style = v.captionTextStyle, color = v.colors.muted)
                        EsvText(stringResource(R.string.discovery_copy_52), style = v.captionTextStyle, color = v.colors.muted)
                    }
                    if (BuildDiscovery.supportsDemo) {
                        EsvSecondaryButton(
                            if (state.demo) stringResource(R.string.discovery_copy_53) else stringResource(R.string.discovery_copy_54),
                            onClick = { controller.enableDemo(!state.demo); options = false },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
    }
    // PPT 7: one compact row "‹ 1 2 ›" of materialized pages only (an unknown total never shows a last
    // page), scrolling with the results as the grid's last item so it never covers cards.
    val statusToggle: @Composable () -> Unit = {
        if (!paneLayout.split) {
            IconButton(
                onClick = { statusDetails = !statusDetails },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            ) {
                Icon(
                    EsvGlyphs.info,
                    contentDescription = stringResource(
                        if (statusDetails) R.string.discovery_visual_status_hide else R.string.discovery_visual_status_details
                    ),
                    tint = v.colors.accent,
                )
            }
        } else {
            TextButton(onClick = { statusDetails = !statusDetails }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(if (statusDetails) R.string.discovery_visual_status_hide else R.string.discovery_visual_status_details),
                    style = v.captionTextStyle.copy(color = v.colors.accent))
            }
        }
    }
    val canClearMode1Results = active && !siteSearchMode && state.ready && !state.storageUnavailable &&
        !controller.filterControlsBusy && !optionsIsModal && localControlConfirm == null &&
        safeDisableConfirm == null && rightsDetails == null && blacklistConfirm == null &&
        (renderedAddress.isNotEmpty() || draft.query.isNotBlank() || state.profile.query.isNotBlank() || state.results.isNotEmpty() || state.pendingCandidates.isNotEmpty() || state.materializedPages > 0)
    val clearMode1Results: () -> Unit = {
        if (canClearMode1Results) {
            addressInput.clear(renderedAddressToken, addressActionCurrent(), renderedAddress.isNotEmpty()) { token ->
                addressToken = token
            }
            addressText = ""
            addressFeedback = null
            controller.clearRememberedAddressDraft()
            if (draft.query.isNotEmpty()) {
                editClaim?.let { controller.clearFilterQuery(it, queryClearLifecycle) }
            }
            controller.clearSearchResults()
            focus.clearFocus()
            showPending = false
            headerExpandedFor = null
            cardOpenRejected = false
        }
    }
    val clearResultsButton: @Composable () -> Unit = {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            TextButton(
                onClick = clearMode1Results,
                enabled = canClearMode1Results,
                modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 36.dp).heightIn(min = 36.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(
                    stringResource(R.string.discovery_clear_results),
                    style = esvChipStyle(),
                    color = v.colors.accent,
                    maxLines = 1,
                )
            }
        }
    }
    val pagerContent: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
        ) {
            val prevEnabled = state.ready && !state.storageUnavailable && state.pageIndex > 0
            val nextEnabled = state.ready && !state.storageUnavailable && !state.nextPagePending && DiscoveryPagerPolicy.canAdvance(state.pageIndex, state.materializedPages, state.status)
            val pagerEnabled = state.ready && !state.storageUnavailable && !state.nextPagePending
            val pageSummary = if (state.materializedPages == 0) {
                stringResource(R.string.discovery_pages_none)
            } else {
                stringResource(R.string.discovery_pages_materialized, state.pageIndex + 1, state.materializedPages)
            }
            if (state.materializedPages > 0) {
                EsvPaginationBar(
                    currentPage = state.pageIndex,
                    totalPages = state.materializedPages,
                    pageSize = settings.pageSize,
                    enabled = pagerEnabled,
                    prevEnabled = prevEnabled,
                    nextEnabled = nextEnabled,
                    onPrevious = { controller.movePage(-1, state.controlTarget, state.pageIndex) },
                    onNext = { controller.movePage(1, state.controlTarget, state.pageIndex) },
                    onSelectPage = { index ->
                        when (index) {
                            state.pageIndex - 1 -> controller.movePage(-1, state.controlTarget, state.pageIndex)
                            state.pageIndex + 1 -> controller.movePage(1, state.controlTarget, state.pageIndex)
                            else -> controller.showMaterializedPage(index, state.controlTarget, state.pageIndex)
                        }
                    },
                    pageSizeChoices = ESV_PAGER_PAGE_SIZE_CHOICES,
                    onSelectPageSize = if (settingsEditable) ({ onSettings(SettingsEdit.DiscoveryPageSizeSet(it)) }) else null,
                    prevDescription = stringResource(R.string.flow_discoveryscreen_17),
                    nextDescription = stringResource(R.string.flow_discoveryscreen_19),
                    summaryDescription = pageSummary,
                )
            } else {
                EsvText(pageSummary, style = v.captionTextStyle, color = v.colors.muted)
            }
            TextButton(
                onClick = controller::retry,
                enabled = state.ready && !state.storageUnavailable && !state.nextPagePending && !DiscoveryPagerPolicy.sourcesExhausted(state.status),
                modifier = Modifier.heightIn(min = 36.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            ) { Text(stringResource(R.string.flow_discoveryscreen_20)) }
        }
    }
    // PPT 8 tablet filter sidebar: the four exact policies, source and page size. It reuses the same
    // draft claim and settings edits as the full options panel, which remains one tap away.
    val filterSidebar: @Composable (Modifier) -> Unit = { sidebarModifier ->
        Column(sidebarModifier.background(v.colors.surface, RoundedCornerShape(v.cardCorner))
            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
            .padding(v.spacingLarge)
            .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                DiscoveryGlyph(EsvGlyphs.filter, tint = v.colors.text)
                Spacer(Modifier.width(v.spacingSmall))
                EsvText(stringResource(R.string.discovery_visual_filters_title), style = v.sectionTextStyle)
            }
            DiscoverySidebarSection(stringResource(R.string.discovery_visual_policy_title)) {
                DiscoveryRadioGroup {
                    RepeatPolicy.entries.forEach { policy ->
                        DiscoveryRadioRow(policyText(policy), settings.repeatPolicy == policy, settingsEditable) {
                            onSettings(SettingsEdit.DiscoveryRepeat(policy))
                        }
                    }
                }
            }
            DiscoverySidebarSection(stringResource(R.string.discovery_visual_source_title)) {
                DiscoveryRadioGroup {
                    DiscoveryRadioRow(stringResource(R.string.discovery_copy_27), draft.sourceNamespaces.isEmpty(), editable) {
                        edit(draft.copy(sourceNamespaces = emptySet()))
                    }
                    choices.forEach { choice ->
                        DiscoveryRadioRow(choice.label, draft.sourceNamespaces.size == 1 &&
                            DiscoveryFilterPresentationPolicy.isSelected(draft.sourceNamespaces, choice.namespace), editable) {
                            edit(DiscoveryFilterPresentationPolicy.addSource(draft.copy(sourceNamespaces = emptySet()), choice))
                        }
                    }
                }
                if (choices.isEmpty()) EsvText(stringResource(R.string.flow_discoveryscreen_37), style = v.captionTextStyle, color = v.colors.muted)
                if (DiscoveryFilterPresentationPolicy.isDirty(draft)) EsvButton(stringResource(R.string.discovery_visual_apply_filters),
                    onClick = { search() }, enabled = canSearch, modifier = Modifier.fillMaxWidth())
            }
            DiscoverySidebarSection(stringResource(R.string.discovery_visual_page_size, settings.pageSize)) {
                // V7 B4: a dropdown of the panel's existing ten-item steps (10..100), plus the current value.
                DiscoveryPageSizeDropdown(settings.pageSize, discoveryPanelPageSizeChoices(settings.pageSize), settingsEditable) {
                    onSettings(SettingsEdit.DiscoveryPageSizeSet(it))
                }
            }
            EsvSecondaryButton(stringResource(R.string.discovery_visual_more_options), onClick = { options = true },
                modifier = Modifier.fillMaxWidth())
            Column(verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                EsvText(stringResource(R.string.discovery_visual_open_hint_title), style = v.bodyTextStyle)
                EsvText(stringResource(R.string.discovery_visual_open_hint), style = v.captionTextStyle, color = v.colors.muted)
            }
        }
    }
    val optionsContentState = rememberUpdatedState(optionsContent)
    // Move the same composition: source-editor local drafts/claims survive dialog/sidebar changes.
    val optionsPanel = remember {
        movableContentOf<Modifier, DiscoveryFilterPanelPresentation> { modifier, presentation ->
            optionsContentState.value(modifier, presentation)
        }
    }
    // Plan B (manager-approved 2026-11-07): notices are a full-width status area at the start of the results,
    // scrolling with them, so the fixed-height header never cuts a notice off. Content, conditions and order
    // are unchanged; only the placement moved. [columns] is null where no grid is shown.
    val statusArea: @Composable (Int?) -> Unit = { columns ->
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            if (controller.filterSearchPending) EsvText(stringResource(R.string.flow_discoveryscreen_6), style = v.captionTextStyle)
            else if (appliedReadable && DiscoveryFilterPresentationPolicy.isDirty(draft)) EsvText(
                stringResource(R.string.discovery_copy_0, state.profile.query), style = v.captionTextStyle)
            if (state.demo) EsvText(stringResource(R.string.flow_discoveryscreen_7), color = v.colors.error, style = v.captionTextStyle)
            if (appliedReadable && !state.demo && state.profile.filters.safeSearch && state.commonsConfigured && state.commonsEnabled) EsvText(
                stringResource(R.string.discovery_copy_1), style = v.captionTextStyle, color = v.colors.error)
            if (state.saveActive || state.recordingActive) EsvText(
                if (state.recordingActive) stringResource(R.string.discovery_copy_2)
                else stringResource(R.string.discovery_copy_3),
                style = v.captionTextStyle, color = v.colors.muted)
            if (state.status?.state == DiscoveryState.CAPACITY_REACHED) EsvText(
                stringResource(R.string.discovery_copy_4), style = v.captionTextStyle)
            state.notice?.let { EsvText(DiscoveryPresentationPolicy.noticeText(it, presentationCopy), style = v.captionTextStyle) }
            if (cardOpenRejected) EsvText(stringResource(R.string.discovery_open_unavailable),
                style = v.captionTextStyle, color = v.colors.error)
            if (state.needsExplicitSearch) EsvText(stringResource(R.string.flow_discoveryscreen_9), style = v.captionTextStyle)
            if (statusDetails && !newTab) {
                EsvText(statusText(state.status, state.storageUnavailable, state.ready), style = v.captionTextStyle, color = v.colors.muted)
                if (!state.demo && state.commonsConfigured && state.commonsEnabled) EsvText(stringResource(R.string.flow_discoveryscreen_8), style = v.captionTextStyle)
                EsvText(stringResource(R.string.discovery_copy_5, stringResource(discoverySourceAdmissionLabel(state.localSourceAdmission))), style = v.captionTextStyle)
                state.verificationSummary?.let { summary ->
                    EsvText(stringResource(R.string.discovery_copy_6,
                        stringResource(discoveryVerificationOutcomeLabel(summary.outcome)),
                        stringResource(discoveryVerificationEvidenceLabel(summary.evidence))), style = v.captionTextStyle)
                }
            }
            if (columns != null && columns < settings.columns) EsvText(stringResource(R.string.discovery_grid_adapted, settings.columns, columns),
                style = v.captionTextStyle, color = v.colors.muted)
        }
    }
    EsvBackdrop(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxSize().imePadding().padding(horizontal = if (paneLayout.split) v.spacingMedium else v.spacingCompact, vertical = v.spacingSmall), horizontalArrangement = Arrangement.spacedBy(v.spacingCompact)) {
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(if (paneLayout.split) v.spacingSmall else 4.dp)) {
            // The new-tab hero (brand, address, search) gets a larger but still finite viewport.
            val headerMaxHeight = if (newTab) (screenMaxHeight * .6f).coerceAtLeast(paneLayout.headerMaxHeightDp.dp) else paneLayout.headerMaxHeightDp.dp
            val headerMode = discoveryHeaderMode(measuredInputHeight, headerMaxHeight.value,
                hasSubmittedQuery = state.profile.query.isNotBlank() && !siteSearchMode, newTab = newTab,
                userExpanded = (headerExpandedFor != null && headerExpandedFor == state.profile.queryKey) || headerInputFocused)
            // Expanded (large text): the inputs get the space they measured, still bounded by the window.
            val headerCap = if (headerMode == DiscoveryHeaderMode.EXPANDED)
                ((measuredInputHeight ?: 0f).dp + 56.dp).coerceAtMost(screenMaxHeight * .8f).coerceAtLeast(headerMaxHeight) else headerMaxHeight
            Column(Modifier.fillMaxWidth().heightIn(max = headerCap).verticalScroll(headerScroll),
                verticalArrangement = Arrangement.spacedBy(if (paneLayout.split) v.spacingSmall else 2.dp)) {
            if (headerMode != DiscoveryHeaderMode.COLLAPSED) {
            DisposableEffect(Unit) { onDispose { headerInputFocused = false } }
            Column(Modifier.fillMaxWidth().onFocusChanged { headerInputFocused = it.hasFocus }
                .onSizeChanged { size -> measuredInputHeight = with(density) { size.height.toDp().value } },
                verticalArrangement = Arrangement.spacedBy(if (paneLayout.split) v.spacingSmall else 4.dp)) {

            // Narrow Discover: brand (new tab) and the Settings entry share one row; no lone gear row.
            if (newTab && !siteSearchMode) Box(Modifier.fillMaxWidth()) {
                DiscoveryBrandHeader(Modifier.align(Alignment.Center).padding(horizontal = 48.dp))
                Box(Modifier.align(Alignment.CenterEnd)) { DiscoverySettingsButton(showLabel = !paneLayout.split) }
            }
            val addressModeDescription = stringResource(R.string.discovery_address_mode_label)
            EsvSegmentedTabs(
                labels = listOf(
                    stringResource(R.string.discovery_address_mode_open),
                    stringResource(R.string.discovery_address_mode_site_search),
                ),
                selectedIndex = if (siteSearchMode) 1 else 0,
                onSelect = { index ->
                    addressFeedback = null
                    controller.setSiteSearchMode(index == 1)
                },
                modifier = Modifier.semantics { contentDescription = addressModeDescription },
                compact = !paneLayout.split,
            )
            // Always present, including zero-Provider/startup/error and pending-search bodies.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val addressLayout = discoveryResponsiveLayout(maxWidth.value, LocalDensity.current.fontScale, settings.columns, v.spacingSmall.value)
                val addressDescription = stringResource(R.string.flow_address_description)
                val openLabel = stringResource(if (siteSearchMode) R.string.discovery_site_mode_address_go else R.string.discovery_visual_address_go)
                val AddressField: @Composable (Modifier) -> Unit = { modifier ->
                    DiscoveryCompactInputField(renderedAddress, onValueChange = { value ->
                        addressInput.edit(addressActionCurrent()) { token ->
                            addressToken = token; addressText = value.take(8193); controller.updateRememberedAddressDraft(addressText); addressFeedback = null
                        }
                    }, enabled = addressActionCurrent(),
                        modifier = modifier.semantics { contentDescription = addressDescription },
                        leadingIcon = { DiscoveryGlyph(EsvGlyphs.link, Modifier.size(16.dp)) },
                        placeholder = stringResource(if (siteSearchMode) R.string.discovery_site_mode_address_hint else R.string.discovery_visual_address_hint),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { openAddress() }),
                        trailing = if (renderedAddress.isEmpty() && addressLayout.stackSearch) null else {
                            {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    if (renderedAddress.isNotEmpty()) Box(Modifier.height(30.dp), contentAlignment = Alignment.Center) {
                                        InputClearButton(R.string.input_clear_address,
                                            enabled = renderedAddress.isNotEmpty() && addressActionCurrent(), onClear = {
                                                addressInput.clear(renderedAddressToken, addressActionCurrent(), renderedAddress.isNotEmpty()) { token ->
                                                    addressToken = token; addressText = ""; controller.clearRememberedAddressDraft(); addressFeedback = null
                                                }
                                            })
                                    }
                                    if (!addressLayout.stackSearch) CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                                        IconButton(onClick = openAddress, enabled = renderedAddress.isNotEmpty() && addressActionCurrent(),
                                            modifier = Modifier.size(32.dp)) {
                                            Icon(EsvGlyphs.chevron, contentDescription = openLabel,
                                                modifier = Modifier.size(18.dp),
                                                tint = if (renderedAddress.isNotEmpty() && addressActionCurrent()) v.colors.accent else v.colors.muted)
                                        }
                                    }
                                }
                            }
                        })
                }
                if (addressLayout.stackSearch) Column(verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                    if (newTab && siteSearchMode) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { DiscoverySettingsButton() }
                    AddressField(Modifier.fillMaxWidth())
                    EsvButton(stringResource(if (siteSearchMode) R.string.discovery_site_mode_address_button else R.string.discovery_address_open), onClick = openAddress,
                        enabled = renderedAddress.isNotEmpty() && addressActionCurrent(), modifier = Modifier.fillMaxWidth())
                } else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                    AddressField(Modifier.weight(1f))
                    if (!newTab || siteSearchMode) DiscoverySettingsButton()
                }
            }
            addressFeedback?.let { feedback ->
                EsvText(stringResource(when (feedback) {
                    DiscoveryAddressFeedback.INVALID -> R.string.discovery_address_invalid
                    DiscoveryAddressFeedback.UNAVAILABLE -> R.string.discovery_address_unavailable
                    DiscoveryAddressFeedback.ROUTE_VETO -> R.string.discovery_address_route_veto
                }), style = v.captionTextStyle, color = v.colors.error)
            }
            // Wide results keep a page title (PPT 8/25); the phone new tab is headed by the brand.
            if (!siteSearchMode && !newTab && paneLayout.split) EsvText(stringResource(R.string.flow_discoveryscreen_0), style = v.sectionTextStyle)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
              val layout = discoveryResponsiveLayout(maxWidth.value, LocalDensity.current.fontScale, settings.columns, v.spacingSmall.value)
              val QueryField: @Composable (Modifier) -> Unit = { modifier ->
                DiscoveryCompactInputField(draft.query, onValueChange = { editText(DiscoveryFilterTextField.QUERY, it) },
                    enabled = editable,
                    modifier = modifier.semantics { contentDescription = queryDescription },
                    leadingIcon = { DiscoveryGlyph(EsvGlyphs.search, Modifier.size(16.dp)) },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { search() }),
                    trailing = if (draft.query.isEmpty()) null else {
                        {
                            Box(Modifier.height(30.dp), contentAlignment = Alignment.Center) {
                                InputClearButton(R.string.input_clear_discovery,
                                    enabled = editable && draft.query.isNotEmpty() && currentQueryClearInteractive(),
                                    onClear = { if (currentQueryClearInteractive()) {
                                        editClaim?.let { controller.clearFilterQuery(it, queryClearLifecycle) }
                                    } })
                            }
                        }
                    },
                    placeholder = stringResource(if (siteSearchMode) R.string.discovery_site_mode_query_hint else R.string.flow_discoveryscreen_4))
              }
              val searchLabel = stringResource(if (siteSearchMode) R.string.discovery_site_mode_search_button else if (newTab) R.string.ui_search_videos else R.string.ui_search)
              val searchEnabled = if (siteSearchMode) editable && draft.query.isNotBlank() else canSearch
              if (layout.stackSearch) Column(verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                QueryField(Modifier.fillMaxWidth())
                EsvCompactPrimaryButton(searchLabel, onClick = { search() }, enabled = searchEnabled, modifier = Modifier.fillMaxWidth())
              } else Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                QueryField(Modifier.weight(1f))
                if (paneLayout.split) {
                    EsvCompactPrimaryButton(searchLabel, onClick = { search() }, enabled = searchEnabled)
                } else {
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                        val visual = if (searchEnabled) v.buttonNormal else v.buttonDisabled
                        Button(
                            onClick = { search() },
                            enabled = searchEnabled,
                            shape = RoundedCornerShape(v.buttonCorner),
                            elevation = null,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = visual.background,
                                contentColor = visual.foreground,
                                disabledContainerColor = v.buttonDisabled.background,
                                disabledContentColor = v.buttonDisabled.foreground,
                            ),
                            contentPadding = PaddingValues(horizontal = v.spacingCompact, vertical = 2.dp),
                            modifier = Modifier.height(32.dp),
                        ) {
                            Text(
                                text = searchLabel,
                                style = esvCompactButtonStyle().copy(color = visual.foreground),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
              }
            }
            if (newTab && !siteSearchMode) {
                DiscoveryCenteredText(stringResource(R.string.discovery_visual_tagline), v.captionTextStyle, v.colors.muted)
                if (canClearMode1Results && (renderedAddress.isNotEmpty() || draft.query.isNotBlank())) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { clearResultsButton() }
                }
            }
            // Phone/narrow results: filter chips open the existing options sheet; wide windows show the sidebar.
            if (!siteSearchMode && !newTab && !paneLayout.split) DiscoveryFilterChipRow(
                // Short chip text: "All sources" or the selected source labels; full detail stays in the options panel.
                if (!appliedReadable || state.profile.filters.sourceNamespaces.isEmpty()) stringResource(R.string.discovery_visual_source_all)
                else state.profile.filters.sourceNamespaces.sorted().joinToString(", ") { namespace ->
                    choices.firstOrNull { it.namespace.equals(namespace, ignoreCase = true) }?.label ?: namespace
                }, policyText(settings.repeatPolicy), onOpen = { options = true }, trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (canClearMode1Results) clearResultsButton()
                        statusToggle()
                    }
                })
            // Input-bound draft errors stay with the inputs; every other notice lives in the results status area.
            if (!siteSearchMode) validation.error?.let { EsvText(it, style = v.captionTextStyle, color = v.colors.error) }
            // Technical source/round status stays available on demand instead of crowding the page.
            // Phones show the toggle at the end of the chip row; wide windows (no chips) give it its own row.
            if (!siteSearchMode) {
                if (!newTab && paneLayout.split) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                        if (!newTab && paneLayout.split) statusToggle()
                        if (canClearMode1Results) clearResultsButton()
                    }
                }
            }
            }
            }
            if (headerMode == DiscoveryHeaderMode.COLLAPSED) DiscoveryCollapsedHeader(state.profile.query) {
                headerExpandedFor = state.profile.queryKey }
            if (headerMode == DiscoveryHeaderMode.EXPANDED) TextButton(onClick = { headerExpandedFor = null },
                modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.discovery_header_collapse)) }

            }
            // Outside headerScroll so the candidate switcher is never clipped by headerCap.
            if (!siteSearchMode) {
            if (state.pendingCandidates.isNotEmpty()) EsvSegmentedTabs(
                labels = listOf(
                    stringResource(R.string.discovery_copy_7, state.results.size),
                    stringResource(R.string.discovery_copy_8, state.pendingCandidates.size),
                ),
                selectedIndex = if (bodyState == DiscoveryBodyState.PENDING_CANDIDATES) 1 else 0,
                onSelect = { showPending = (it == 1) },
            )
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val columns = discoveryGridColumns(maxWidth.value, LocalDensity.current.fontScale, settings.columns, v.spacingSmall.value, wide = paneLayout.split)
                Column(Modifier.fillMaxSize()) {
                if (siteSearchMode) {
                    val mode2Interactive = active && !optionsIsModal && localControlConfirm == null &&
                        safeDisableConfirm == null && rightsDetails == null && blacklistConfirm == null
                    DiscoverySiteModePanel(
                        state = mode2State,
                        columns = columns,
                        enabled = mode2Interactive,
                        onToggleFriendLinks = controller.mode2SiteController::setCrawlFriendLinks,
                        onSelectContentFilter = controller.mode2SiteController::setContentFilter,
                        onStopScan = controller.mode2SiteController::stop,
                        onClearResults = {
                            focus.clearFocus()
                            addressInput.clear(renderedAddressToken, addressActionCurrent(), renderedAddress.isNotEmpty()) { token ->
                                addressToken = token
                            }
                            addressText = ""
                            addressFeedback = null
                            controller.clearRememberedAddressDraft()
                            if (draft.query.isNotEmpty()) {
                                editClaim?.let { controller.clearFilterQuery(it, queryClearLifecycle) }
                            }
                            controller.mode2SiteController.clearResults()
                        },
                        onClearScanRecord = {
                            controller.mode2SiteController.clearCurrentScanRecord()
                        },
                        onOpenItem = { item ->
                            if (mode2Interactive && !controller.blacklistStore.isBlockedUrl(item.pageUrl)) {
                                onLink(item.pageUrl)
                            }
                        },
                        onLongClickItem = { item ->
                            requestBlacklistConfirm(item.host, item.title)
                        },
                        thumbnailFor = controller.mode2SiteController::thumbnailFor,
                        hasInputsToClear = renderedAddress.isNotEmpty() || draft.query.isNotBlank(),
                        onSelectPage = controller.mode2SiteController::goToPage,
                        pageSizeChoices = ESV_PAGER_PAGE_SIZE_CHOICES,
                        onSelectPageSize = controller.mode2SiteController::updatePageSize,
                        onContinueScan = { controller.mode2SiteController.continueScan() },
                        onOpenChallengeInBrowser = { url ->
                            if (mode2Interactive && !controller.blacklistStore.isBlockedUrl(url)) {
                                onLink(url)
                            }
                        },
                        onRetryChallengeScan = {
                            if (mode2Interactive) {
                                val target = (mode2State.challengeUrl ?: mode2State.restoredEntryUrl ?: renderedAddress).trim()
                                if (target.isNotEmpty()) {
                                    focus.clearFocus()
                                    if (mode2State.activeKeyword.isNotBlank()) {
                                        controller.mode2SiteController.searchKeyword(mode2State.activeKeyword, target)
                                    } else {
                                        controller.mode2SiteController.startSiteCrawl(target)
                                    }
                                }
                            }
                        },
                        onBlacklistChallengeHost = { host ->
                            if (mode2Interactive && host.isNotBlank()) {
                                requestBlacklistConfirm(host, null)
                            }
                        },
                        gridState = mode2Grid,
                    )
                } else if (bodyState == DiscoveryBodyState.PENDING_CANDIDATES) {
                    // Candidate cards own their scrolling; the status area sits directly above them.
                    statusArea(columns)
                    CompositionLocalProvider(
                        LocalPendingCandidateFooter provides evaluationControls,
                        LocalPendingCandidateGridState provides pendingGrid,
                    ) {
                        PendingCandidateCards(state.pendingCandidates, columns, admission = state.pendingAdmission,
                            onEvaluate = onEvaluateCandidate?.let { action -> { candidate -> action(state.controlTarget, candidate, cardNavigationLifecycle) } }, onVerify = { candidate ->
                            controller.verifyCandidate(state.controlTarget, candidate) }, onLongClick = { candidate ->
                            requestBlacklistConfirm(candidate.canonicalPageUrl, candidate.sourceReported?.title) }) { candidate ->
                            controller.candidateUrl(state.controlTarget, candidate)?.let(onLink)
                        }
                    }
                } else if (newTab) Column(Modifier.fillMaxSize().verticalScroll(newTabScroll),
                    verticalArrangement = Arrangement.spacedBy(if (paneLayout.split) v.spacingCompact else v.spacingSmall)) {
                    statusArea(null)
                    // PPT 6: quick entries and session-only recent searches. Startup/zero-source facts stay visible.
                    DiscoveryHeroBanner()
                    DiscoveryQuickEntries(enabled = active, onHistory = onHistory, onBookmarks = onBookmarks, onIncognito = onIncognito)
                    DiscoveryRecentSearches(recentQueries.queries, enabled = editable,
                        onPick = { editText(DiscoveryFilterTextField.QUERY, it) }, onClear = recentQueries::clear)
                    // The full options surface stays reachable before any search (sources, filters, history controls).
                    TextButton(onClick = { options = true }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(EsvGlyphs.filter, contentDescription = null, Modifier.size(v.iconSize), tint = v.colors.accent)
                        Text(stringResource(R.string.discovery_visual_more_options), modifier = Modifier.padding(start = v.spacingExtraSmall))
                    }
                    if (bodyState != DiscoveryBodyState.IDLE) discoveryBodyText(bodyState)?.let { bodyText ->
                        Column(Modifier.fillMaxWidth().background(v.colors.surface, RoundedCornerShape(v.cardCorner))
                            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                            .padding(v.spacingMedium),
                            verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                            EsvText(stringResource(bodyText.title), style = v.sectionTextStyle)
                            EsvText(stringResource(bodyText.detail), style = v.captionTextStyle, color = v.colors.muted)
                        }
                    }
                    evaluationControls()
                } else if (bodyState != DiscoveryBodyState.CONTENT) Column(
                    Modifier.fillMaxSize().verticalScroll(emptyBodyScroll).padding(
                        horizontal = if (paneLayout.split) v.spacingCompact else v.spacingSmall,
                        vertical = if (paneLayout.split) v.spacingCompact else v.spacingExtraSmall,
                    ),
                    verticalArrangement = Arrangement.spacedBy(if (paneLayout.split) v.spacingSmall else 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // Empty/ended bodies: the status area comes before the empty-state card.
                    statusArea(null)
                    val bodyText = requireNotNull(discoveryBodyText(bodyState))
                    // Compact PPT 25 layout: reason, then the next steps within the first screen.
                    if (paneLayout.split) EsvBrandMark(v.iconSize * 1.5f) else DiscoveryEmptyGraphic()
                    DiscoveryCenteredText(stringResource(bodyText.title), v.sectionTextStyle, v.colors.text)
                    DiscoveryCenteredText(stringResource(bodyText.detail), v.captionTextStyle, v.colors.muted)
                    if (bodyText.showFilterGuidance && state.profile.filters.safeSearch && !state.demo) {
                        EsvText(stringResource(R.string.discovery_copy_12), style = v.captionTextStyle, color = v.colors.muted)
                    }
                    // PPT 25: an ended or empty search offers source/filter exits instead of endless loading.
                    if (bodyState in DISCOVERY_EMPTY_RESULT_STATES) {
                        DiscoveryEmptyNextSteps(enabled = active && state.ready && !state.storageUnavailable && !controller.filterSearchPending,
                            onChangeSource = { options = false; onManageProviders() }, onAdjustFilters = { options = true },
                            onDisableSafeSearch = if (draft.safeSearch && editable && !state.demo) {
                                { editClaim?.takeIf(::currentClaimValid)?.let { safeDisableConfirm = it } }
                            } else null,
                            onApplyDraft = if (canSearch && DiscoveryFilterPresentationPolicy.isDirty(draft)) { { search() } } else null)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(v.spacingSmall, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                    discoveryBodyRecovery(bodyState)?.let { recovery ->
                        if (!(bodyState in DISCOVERY_EMPTY_RESULT_STATES && recovery == DiscoveryBodyRecovery.EDIT_FILTERS)) {
                            EsvButton(stringResource(discoveryBodyRecoveryLabel(recovery)), onClick = {
                                dispatchDiscoveryBodyRecovery(recovery, state, controller.state,
                                    cardNavigationLifecycle, controller.cardNavigationLifecycle,
                                    interactive = currentQueryClearInteractive() && !controller.filterSearchPending,
                                    openSources = { options = false; onManageProviders() },
                                    openFilters = { options = true })
                            }, enabled = active && state.ready && !state.storageUnavailable && !controller.filterSearchPending)
                        }
                    }
                    EsvSecondaryButton(stringResource(R.string.flow_discoveryscreen_14), onClick = onBrowser)
                    if (canClearMode1Results) {
                        EsvSecondaryButton(
                            stringResource(R.string.discovery_clear_results),
                            onClick = clearMode1Results,
                            enabled = canClearMode1Results,
                        )
                    }
                    webFallbackUrl?.let { fallbackUrl ->
                        EsvSecondaryButton(
                            stringResource(R.string.discovery_web_search_fallback),
                            onClick = { onLink(fallbackUrl) },
                            enabled = active,
                        )
                    }
                    if (bodyState == DiscoveryBodyState.SUSPENDED &&
                        state.osPower.state == com.easysavevideo.app.discovery.OsObservationState.OBSERVING) {
                        EsvButton(
                            stringResource(R.string.finite_power_refresh),
                            onClick = controller::refreshSystemSignals,
                            enabled = active && state.ready && !state.storageUnavailable && !controller.filterSearchPending,
                        )
                    }
                    }
                    if (bodyState in DISCOVERY_EMPTY_RESULT_STATES) DiscoveryEmptyTips()
                    evaluationControls()
                } else LazyVerticalGrid(GridCells.Fixed(columns), state = grid, modifier = Modifier.weight(1f).fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(v.spacingSmall), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                    // Always exactly DISCOVERY_STATUS_LEADING_ITEMS leading item, so reading-anchor indices stay exact.
                    item(key = DISCOVERY_STATUS_ITEM_KEY, span = { GridItemSpan(maxLineSpan) }) { statusArea(columns) }
                    items(state.results, key = { it.resultId }) { result ->
                        val openRequest = discoveryCardOpenRequest(state, result, cardNavigationLifecycle)
                        val openEnabled = active && openRequest != null && !controller.filterControlsBusy && !optionsIsModal &&
                            localControlConfirm == null && safeDisableConfirm == null && rightsDetails == null && blacklistConfirm == null
                        val openCard: () -> Unit = {
                            if (currentQueryClearInteractive() && !controller.filterControlsBusy && openRequest != null)
                                cardOpenRejected = !onOpen(openRequest)
                        }
                        val openLabel = stringResource(R.string.flow_discoveryscreen_16)
                        val blacklistLabel = stringResource(R.string.discovery_blacklist_long_press_label)
                        Column(Modifier.fillMaxWidth().border(v.borderWidth, if (paneLayout.split) esvCardBorderColor() else v.colors.border.copy(alpha = 0.16f), RoundedCornerShape(v.cardCorner))
                            .background(v.colors.surface, RoundedCornerShape(v.cardCorner)),
                            verticalArrangement = Arrangement.spacedBy(if (paneLayout.split) v.spacingSmall else 0.dp)) {
                            // One primary action region; secondary actions remain outside its click semantics.
                            Column(Modifier.fillMaxWidth().combinedClickable(enabled = openEnabled, onClickLabel = openLabel,
                                onLongClickLabel = blacklistLabel, role = Role.Button, onClick = openCard,
                                onLongClick = { requestBlacklistConfirmResult(result) }), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                                    .clip(RoundedCornerShape(topStart = v.cardCorner, topEnd = v.cardCorner))
                                    .background(v.backdrop, RoundedCornerShape(topStart = v.cardCorner, topEnd = v.cardCorner)),
                                    contentAlignment = Alignment.Center) {
                                    val thumbnail = controller.thumbnailImage(page, result)
                                    val pixels = thumbnail.image
                                    if (pixels != null) Image(pixels, stringResource(R.string.discovery_thumbnail_image),
                                        Modifier.fillMaxSize(), contentScale = ContentScale.Fit.takeIf { paneLayout.split } ?: ContentScale.Crop)
                                    else {
                                        val label = when (thumbnail.status) {
                                            DiscoveryThumbnailStatus.WAITING -> R.string.discovery_thumbnail_loading
                                            DiscoveryThumbnailStatus.UNAVAILABLE, DiscoveryThumbnailStatus.BUSY,
                                            DiscoveryThumbnailStatus.FENCED, DiscoveryThumbnailStatus.QUEUE_FULL -> R.string.discovery_thumbnail_failed
                                            else -> R.string.discovery_copy_14
                                        }
                                        EsvThemeIcon(stringResource(label), Modifier.size(v.iconSize))
                                    }
                                    // PPT 7: known duration as an end-bottom badge; unknown is said explicitly.
                                    DiscoveryDurationBadge(Modifier.align(Alignment.BottomEnd)) {
                                        EsvText(result.durationMs?.let { DiscoveryPresentationPolicy.durationText(it, presentationCopy) } ?: stringResource(R.string.flow_duration_unknown), style = v.captionTextStyle, color = esvDurationPillFg())
                                    }
                                }
                                Column(Modifier.fillMaxWidth().padding(horizontal = v.spacingSmall, vertical = if (paneLayout.split) v.spacingExtraSmall else 0.dp),
                                    verticalArrangement = Arrangement.spacedBy(if (paneLayout.split) v.spacingExtraSmall else 2.dp)) {
                                    EsvText(result.sourceName, style = v.captionTextStyle, color = v.colors.muted, maxLines = 1)
                                    EsvText(result.title ?: stringResource(R.string.flow_title_unknown),
                                        style = if (paneLayout.split) v.bodyTextStyle else esvCompactBodyStyle().copy(fontWeight = FontWeight.SemiBold), maxLines = 2)
                                    result.description?.takeIf { it.isNotBlank() }?.let { EsvText(it, style = v.captionTextStyle, color = v.colors.muted, maxLines = 1) }
                                    if (result.provenance.any { it.startsWith("searxng-") }) EsvText(
                                        stringResource(R.string.discovery_copy_15), style = v.captionTextStyle, color = v.colors.muted,
                                        maxLines = if (paneLayout.split) Int.MAX_VALUE else 1)
                                }
                            }
                            if (paneLayout.split || columns < 2) Column(Modifier.fillMaxWidth().padding(horizontal = v.spacingSmall)) {
                                RightsPresentationPolicy.summary(result.rights, rightsCopy).take(2).forEach { EsvText(it, style = v.captionTextStyle, color = v.colors.muted, maxLines = 1) }
                            }
                            Row(Modifier.fillMaxWidth().padding(horizontal = if (paneLayout.split) v.spacingSmall else 2.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = { rightsDetails = result }, modifier = Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = if (paneLayout.split) v.spacingSmall else 4.dp)) { Text(stringResource(R.string.discovery_visual_card_rights), style = v.captionTextStyle, maxLines = 1) }
                                TextButton(onClick = openCard, enabled = openEnabled, modifier = Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(horizontal = if (paneLayout.split) v.spacingSmall else 4.dp)) { Text(openLabel, style = v.captionTextStyle, maxLines = 1) }
                            }
                        }
                    }
                    if (showPager) item(key = DISCOVERY_PAGER_ITEM_KEY, span = { GridItemSpan(maxLineSpan) }) { pagerContent() }
                    item(key = "esv:discovery-tools", span = { GridItemSpan(maxLineSpan) }) { evaluationControls() }
                }
                }
            }
            Column(Modifier.fillMaxWidth().heightIn(max = paneLayout.footerMaxHeightDp.dp).verticalScroll(pagerScroll)) {

            if (!siteSearchMode) {
            // Without a grid (no results yet) the pager stays in the footer; otherwise it ends the grid.
            if (showPager && bodyState != DiscoveryBodyState.CONTENT && bodyState != DiscoveryBodyState.PENDING_CANDIDATES) pagerContent()
            if (state.nextPagePending) {
                EsvText(stringResource(R.string.discovery_page_waiting), style = v.captionTextStyle)
                EsvSecondaryButton(stringResource(R.string.discovery_page_cancel), onClick = { controller.cancelNextPage(state.controlTarget) })
            } else if (bodyState == DiscoveryBodyState.CONTENT && DiscoveryPagerPolicy.sourcesExhausted(state.status)) {
                // An empty body already states why; this footer line only accompanies visible results.
                EsvText(stringResource(R.string.discovery_pages_exhausted), style = v.captionTextStyle)
                webFallbackUrl?.let { fallbackUrl ->
                    EsvSecondaryButton(
                        stringResource(R.string.discovery_web_search_fallback),
                        onClick = { onLink(fallbackUrl) },
                        enabled = active,
                    )
                }
            }
            }

            }
        }
        if (options && paneLayout.split) optionsPanel(Modifier.width(paneLayout.sideWidthDp.dp).fillMaxHeight(), DiscoveryFilterPanelPresentation.INLINE)
        // Narrow windows collapse the sidebar; their filter chips open the options sheet instead.
        else if (paneLayout.split && !newTab && !siteSearchMode) filterSidebar(Modifier.width(paneLayout.sideWidthDp.dp).fillMaxHeight())
        }
    }
    if (options && !paneLayout.split) EsvDialog(
        onDismissRequest = { options = false },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        DiscoveryOptionsDialogFrame(Modifier.widthIn(max = 540.dp).fillMaxWidth().padding(horizontal = v.spacingSmall)) {
            optionsPanel(Modifier.heightIn(max = maxHeight.coerceAtMost(680.dp)), DiscoveryFilterPanelPresentation.FLOATING)
        }
    }

    safeDisableConfirm?.let { captured -> EsvDialog(onDismissRequest = { safeDisableConfirm = null }) {
        val valid = currentClaimValid(captured)
        Column(
            Modifier.background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
                .padding(v.spacingLarge),
            verticalArrangement = Arrangement.spacedBy(v.spacingMedium),
        ) {
            EsvText(stringResource(R.string.discovery_copy_55), style = v.titleTextStyle)
            EsvText(stringResource(R.string.discovery_copy_56), style = esvCompactBodyStyle())
            if (!valid) EsvText(stringResource(R.string.discovery_copy_57), style = v.captionTextStyle, color = v.colors.error)
            EsvDestructiveButton(stringResource(R.string.discovery_copy_58), onClick = {
                controller.confirmFilterSafety(captured)
                safeDisableConfirm = null
            }, enabled = valid, modifier = Modifier.fillMaxWidth())
            EsvSecondaryButton(stringResource(R.string.discovery_copy_59), onClick = { safeDisableConfirm = null }, modifier = Modifier.fillMaxWidth())
        }
    } }
    rightsDetails?.let { result -> EsvDialog(onDismissRequest = { rightsDetails = null }) {
        Column(Modifier.fillMaxWidth().heightIn(max = 680.dp).background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
            .padding(v.spacingLarge).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            EsvText(stringResource(R.string.discovery_copy_60), style = v.titleTextStyle)
            EsvSecondaryButton(stringResource(R.string.discovery_copy_61), onClick = { rightsDetails = null }, modifier = Modifier.fillMaxWidth())
            EsvText(stringResource(R.string.discovery_copy_62), style = v.captionTextStyle, color = v.colors.error)
            if (result.rights.snapshots.isEmpty()) EsvText(stringResource(R.string.discovery_copy_63))
            if (result.rights.warnings.isNotEmpty()) EsvText(stringResource(R.string.discovery_copy_64, result.rights.warnings.joinToString { it.name }), style = v.captionTextStyle)
            result.rights.snapshots.forEach { snapshot ->
                RightsPresentationPolicy.details(snapshot, rightsCopy).forEach { EsvText(it, style = v.captionTextStyle) }
                listOf(stringResource(R.string.discovery_copy_65) to snapshot.sourcePageUrl, stringResource(R.string.discovery_copy_66) to snapshot.licenseUrl,
                    stringResource(R.string.discovery_copy_67) to snapshot.metadataTermsUrl).forEach { (label, url) ->
                    RightsPresentationPolicy.safeLink(url)?.let { safe ->
                        EsvText("$label：$safe", style = v.captionTextStyle)
                        EsvButton(stringResource(R.string.discovery_copy_68, label), onClick = { rightsDetails = null; onLink(safe) })
                    }
                }
            }
        }
    } }
    localControlPrompt?.let { prompt -> EsvDialog(onDismissRequest = { localControlActions.cancel(prompt) }) {
        val request = prompt.request
        val valid = localControlActions.canConfirm(prompt)
        Column(Modifier.fillMaxWidth().heightIn(max = 680.dp).background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
            .padding(v.spacingLarge).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
            EsvText(discoveryPrivacyControlTitle(request), style = v.titleTextStyle)
            if (state.demo) EsvText(stringResource(R.string.discovery_copy_69), style = v.captionTextStyle)
            EsvText(discoveryPrivacyControlConsequence(request), style = v.captionTextStyle)
            if (!valid) EsvText(stringResource(R.string.discovery_copy_70), style = v.captionTextStyle, color = v.colors.error)
            EsvDestructiveButton(if (request.action == DiscoveryLocalAction.RESET_PROVIDER_PROGRESS) stringResource(R.string.discovery_copy_71) else stringResource(R.string.discovery_copy_72),
                onClick = { localControlActions.confirm(prompt) }, enabled = valid, modifier = Modifier.fillMaxWidth())
            EsvSecondaryButton(stringResource(R.string.discovery_copy_73), onClick = { localControlActions.cancel(prompt) }, modifier = Modifier.fillMaxWidth())
        }
    } }
    blacklistConfirm?.let { target -> EsvDialog(onDismissRequest = { blacklistConfirm = null }) {
        Column(
            Modifier.background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
                .padding(v.spacingLarge),
            verticalArrangement = Arrangement.spacedBy(v.spacingMedium),
        ) {
            EsvText(stringResource(R.string.discovery_blacklist_confirm_title), style = v.titleTextStyle)
            target.title?.takeIf { it.isNotBlank() }?.let { itemTitle ->
                EsvText(itemTitle, style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Medium), maxLines = 2)
            }
            EsvText(stringResource(R.string.discovery_blacklist_confirm_message, target.domain), style = esvCompactBodyStyle())
            EsvDestructiveButton(
                stringResource(R.string.discovery_blacklist_confirm_action),
                onClick = {
                    controller.addBlacklistedDomain(target.domain)
                    blacklistConfirm = null
                },
                modifier = Modifier.fillMaxWidth(),
            )
            EsvSecondaryButton(
                stringResource(R.string.discovery_blacklist_cancel),
                onClick = { blacklistConfirm = null },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    } }

    }
}
private data class BlacklistConfirmTarget(val domain: String, val title: String?)
@Composable
private fun DurationFilterField(
    label: String,
    value: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    accessibilityLabel: String = label,
    placeholder: String = "",
    unitSuffix: String = "",
    onValue: (String) -> Unit,
) {
    val v = LocalEsvVisuals.current
    var focused by remember { mutableStateOf(false) }
    val fieldShape = RoundedCornerShape(v.corner)
    val borderColor = when {
        !enabled -> v.colors.border.copy(alpha = 0.20f)
        focused -> v.colors.accent
        else -> esvCardBorderColor()
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
        EsvText(label, style = v.captionTextStyle, color = v.colors.muted, maxLines = 1)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .background(if (enabled) v.colors.bg else v.colors.elevated, fieldShape)
                .border(v.borderWidth, borderColor, fieldShape)
                .padding(horizontal = v.spacingCompact, vertical = v.spacingSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
        ) {
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty() && placeholder.isNotEmpty()) {
                    EsvText(placeholder, style = esvCompactBodyStyle(), color = v.colors.muted, maxLines = 1)
                }
                BasicTextField(
                    value = value,
                    onValueChange = { if (it.length <= DiscoveryFilterPresentationPolicy.MAX_DURATION_TEXT) onValue(it) },
                    enabled = enabled,
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { focused = it.hasFocus }
                        .semantics { contentDescription = accessibilityLabel },
                    textStyle = esvCompactBodyStyle().copy(color = if (enabled) v.colors.text else v.colors.muted),
                    cursorBrush = SolidColor(v.colors.accent),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                )
            }
            if (unitSuffix.isNotEmpty()) {
                EsvText(unitSuffix, style = v.captionTextStyle, color = v.colors.muted, maxLines = 1)
            }
        }
    }
}
@Composable
private fun policyText(policy: RepeatPolicy): String = when(policy) {
    RepeatPolicy.PREFER_NEW -> stringResource(R.string.discovery_copy_74); RepeatPolicy.HIDE_WATCHED -> stringResource(R.string.discovery_copy_75)
    RepeatPolicy.HIDE_SHOWN -> stringResource(R.string.discovery_copy_76); RepeatPolicy.SHOW_ALL -> stringResource(R.string.discovery_copy_77)
}
@Composable
private fun statusText(status: DiscoveryStatus?, failed: Boolean, ready: Boolean): String {
    if (failed) return stringResource(R.string.discovery_copy_78)
    if (!ready) return stringResource(R.string.discovery_copy_79)
    if (status?.state == DiscoveryState.UNSUPPORTED_FILTER && status.lastError == DiscoveryError.INVALID_QUERY) return stringResource(R.string.discovery_copy_80)
    if (status?.state == DiscoveryState.UNSUPPORTED_FILTER && status.lastError == DiscoveryError.SOURCE_CONFIGURATION) return stringResource(R.string.discovery_copy_81)
    val title = when(status?.state) {
        DiscoveryState.NO_SOURCES -> stringResource(R.string.discovery_copy_82); DiscoveryState.FILLING -> stringResource(R.string.discovery_copy_83)
        DiscoveryState.BUFFERED -> stringResource(R.string.discovery_copy_84); DiscoveryState.BACKOFF -> stringResource(R.string.discovery_copy_85)
        DiscoveryState.EXHAUSTED -> stringResource(R.string.discovery_copy_86); DiscoveryState.SUSPENDED -> stringResource(R.string.discovery_copy_87)
        DiscoveryState.UNSUPPORTED_FILTER -> stringResource(R.string.discovery_copy_88)
        DiscoveryState.FAILED -> stringResource(R.string.discovery_copy_89); DiscoveryState.CAPACITY_REACHED -> stringResource(R.string.discovery_copy_90)
        else -> stringResource(R.string.discovery_copy_91)
    }
    return stringResource(R.string.discovery_copy_92, title, status?.availableCount ?: 0, status?.requestsThisRound ?: 0) +
        stringResource(R.string.discovery_copy_95, if (status?.powerPolicyUpdatePending == true) stringResource(R.string.discovery_copy_93) else status?.powerPolicy?.maxRequestsPerRound?.toString() ?: stringResource(R.string.discovery_copy_94))
}

@Composable
private fun DiscoveryCompactInputField(
    value: String,
    onValueChange: (String) -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    leadingIcon: @Composable (() -> Unit)? = null,
    placeholder: String = "",
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    trailing: @Composable (() -> Unit)? = null,
) {
    val v = LocalEsvVisuals.current
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(v.corner)
    val borderColor = when {
        !enabled -> v.colors.border.copy(alpha = 0.20f)
        focused -> v.colors.accent
        else -> v.colors.border.copy(alpha = 0.28f)
    }
    Row(
        modifier = modifier
            .heightIn(min = 32.dp)
            .background(if (enabled) v.colors.surface else v.colors.elevated, shape)
            .border(v.borderWidth, borderColor, shape)
            .padding(start = v.spacingSmall, end = if (trailing != null) 2.dp else v.spacingSmall, top = 1.dp, bottom = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
    ) {
        if (leadingIcon != null) leadingIcon()
        Box(Modifier.weight(1f).padding(vertical = 2.dp), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty() && placeholder.isNotEmpty()) {
                Text(
                    text = placeholder,
                    style = esvCompactBodyStyle().copy(color = v.colors.muted),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                enabled = enabled,
                singleLine = true,
                modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.hasFocus },
                textStyle = esvCompactBodyStyle().copy(color = if (enabled) v.colors.text else v.colors.muted),
                cursorBrush = SolidColor(v.colors.accent),
                keyboardOptions = keyboardOptions,
                keyboardActions = keyboardActions,
            )
        }
        if (trailing != null) trailing()
    }
}
