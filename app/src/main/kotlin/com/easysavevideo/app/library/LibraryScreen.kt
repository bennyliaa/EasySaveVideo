package com.easysavevideo.app.library

import android.content.Context
import com.easysavevideo.app.ui.shell.EsvDialog
import com.easysavevideo.app.ui.InputClearButton
import com.easysavevideo.app.BuildConfig
import com.easysavevideo.app.diagnostics.InitializationDiagnostic
import com.easysavevideo.app.diagnostics.initializationDiagnosticText
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items as rowItems
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import com.easysavevideo.app.theme.*
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.easysavevideo.app.R
import com.easysavevideo.app.editor.EditorInitializationStatus
import com.easysavevideo.app.editor.editorEntryEnabled
import com.easysavevideo.app.library.export.AndroidExportRuntime
import com.easysavevideo.app.library.export.offerExportRecoveryRetry
import com.easysavevideo.app.library.thumbnail.AndroidLibraryThumbnails
import com.easysavevideo.app.library.thumbnail.LibraryThumbnail
import com.easysavevideo.app.library.thumbnail.OrdinaryMediaNativeResources
import com.easysavevideo.app.library.thumbnail.libraryThumbnailAdmission
import com.easysavevideo.app.library.thumbnail.libraryVisibleThumbnailIds
import com.easysavevideo.app.ui.EsvGlyphs
import kotlinx.coroutines.delay
import com.easysavevideo.library.*
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * Ordinary local catalog only (PPT 18 phone, PPT 20 tablet). The caller owns foreground lifecycle,
 * exact-reference playback and export. Every action still goes through the runtime's guarded ports.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LibraryScreen(
    runtime: AndroidLibraryRuntime,
    onBack: () -> Unit,
    onPreview: (MediaReadRef) -> Unit,
    /** Opens the explicit export confirmation; a non-null destination preselects it (PPT 20). */
    onExport: ((MediaReadRef, LibraryExportDestination?) -> Unit)? = null,
    onOpenVault: (() -> Unit)? = null,
    onMoveToVault: ((MediaReadRef) -> Unit)? = null,
    onBatchExport: ((LibraryBatchSelection) -> Unit)? = null,
    onEdit: ((MediaItem) -> Unit)? = null,
    exports: AndroidExportRuntime? = null,
    thumbnails: AndroidLibraryThumbnails? = null,
    editorInitialization: EditorInitializationStatus = if (onEdit != null) EditorInitializationStatus.READY else EditorInitializationStatus.INITIALIZING,
    editorDiagnostic: InitializationDiagnostic? = null,
    exportRecoveryIsCurrent: (AndroidExportRuntime) -> Boolean = { false },
) {
    val state = runtime.state
    val v = LocalEsvVisuals.current
    val context = LocalContext.current
    val layoutPrefs = remember(context) { context.getSharedPreferences("library_ui_prefs", Context.MODE_PRIVATE) }
    var grid by rememberSaveable { mutableStateOf(layoutPrefs.getBoolean("library_grid_mode", false)) }
    fun toggleGrid() {
        val next = !grid
        grid = next
        layoutPrefs.edit().putBoolean("library_grid_mode", next).apply()
    }
    var foldersTab by rememberSaveable { mutableStateOf(false) }
    var searchOpen by rememberSaveable { mutableStateOf(false) }
    var footerExpanded by rememberSaveable { mutableStateOf(false) }
    var thumbnailsDisabledByUser by rememberSaveable { mutableStateOf(false) }
    val thumbnailsRequested = thumbnails != null && !thumbnailsDisabledByUser
    var multi by remember { mutableStateOf(LibraryMultiSelection.inactive()) }
    val currentMulti = multi.reconcile(state.items)
    LaunchedEffect(state.query, state.foreground) { multi = LibraryMultiSelection.inactive() }
    LaunchedEffect(state.items, state.ready, state.loading) {
        if (state.ready && !state.loading) multi = multi.reconcile(state.items)
    }
    fun selectedAction(action: (LibrarySelection.Media) -> Unit) {
        val item = librarySingleMultiAction(multi, runtime.state) ?: return
        runtime.select(item)
        val selection = LibrarySelection.Media(item)
        if (runtime.state.selected != selection) return
        multi = LibraryMultiSelection.inactive()
        action(selection)
    }
    fun batchAction() {
        val callback=onBatchExport ?: return
        if(!libraryMultiSelectionInteractive(multi,runtime.state))return
        val selection=LibraryBatchSelection.admit(multi.references.toList(),runtime.state) ?: return
        multi=LibraryMultiSelection.inactive()
        callback(selection)
    }
    val gridState = rememberLazyGridState()
    LaunchedEffect(state.query.cursor, state.query.pageSize) {
        gridState.scrollToItem(0)
    }
    val visibleThumbnailIds by remember { derivedStateOf {
        libraryVisibleThumbnailIds(gridState.layoutInfo.visibleItemsInfo.map { it.key })
    } }
    val interactive = state.foreground && state.ready && !state.busy && !state.loading
    val canEnterMulti = interactive && state.move == null && state.editor == null && state.deletion == null && state.batchDeletion == null
    fun enterMulti(first: MediaItem? = null) {
        if (!canEnterMulti) return
        runtime.dismissSelection(); multi = LibraryMultiSelection.enter(runtime.state.query)
        if (first != null) multi = multi.toggle(first, runtime.state.items)
    }
    var thumbnailAdmissionReady by remember(thumbnails) { mutableStateOf(false) }
    var thumbnailAdmissionFenced by remember(thumbnails) { mutableStateOf(false) }
    LaunchedEffect(thumbnails, state.foreground, thumbnailsRequested) {
        thumbnailAdmissionReady = false
        thumbnailAdmissionFenced = false
        if (thumbnails != null && state.foreground && thumbnailsRequested) {
            // Closing a preview is asynchronous. Never poison this new page with sticky BUSY
            // results while the old native owner is still genuinely releasing its resources.
            while (OrdinaryMediaNativeResources.isOccupied && !OrdinaryMediaNativeResources.requiresRestart) delay(50)
            thumbnailAdmissionFenced = OrdinaryMediaNativeResources.requiresRestart
            thumbnailAdmissionReady = !thumbnailAdmissionFenced
        }
    }
    fun handleBack() {
        if (state.batchDeletion != null) { runtime.cancelDeleteBatch(); return }
        dispatchLibraryBack(runtime.state, multi.active,
            cancelDelete = runtime::cancelDelete, cancelEditor = runtime::cancelEditor,
            exitMulti = { multi = LibraryMultiSelection.inactive() }, dismissSelection = runtime::dismissSelection,
            cancelMove = runtime::cancelMove, up = runtime::up, leave = onBack)
    }
    BackHandler { handleBack() }
    EsvBackdrop(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            val layout = libraryPanelLayout(maxWidth.value, maxHeight.value, LocalDensity.current.fontScale, v.spacingMedium.value)
            val expanded = layout.expanded
            val thumbnailEnabled = libraryThumbnailAdmission(thumbnailsRequested, state.foreground, state.ready,
                state.busy, state.loading, (!expanded && state.selected != null) || state.deletion != null || state.editor != null,
                state.move != null, thumbnailAdmissionReady)
            SideEffect { thumbnails?.updatePage(state.items, enabled = thumbnailEnabled) }
            val showFolders = foldersTab || state.move != null
            val transferAvailable = onExport != null && onBatchExport != null && exports?.state?.busy != true
            Row(Modifier.widthIn(max = if (expanded) maxWidth else 1_200.dp).fillMaxSize().padding(horizontal = v.spacingSmall),
                horizontalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                LibraryHeaderBar(
                    searchOpen = searchOpen,
                    onSearch = {
                        if (searchOpen && state.query.text.isNotEmpty()) runtime.clearSearch(state)
                        searchOpen = !searchOpen
                    },
                    selectEnabled = canEnterMulti && !multi.active && !showFolders,
                    onSelect = { enterMulti() },
                    layoutIcon = if (showFolders || multi.active) null else if (grid) EsvGlyphs.list else EsvGlyphs.grid,
                    layoutLabel = stringResource(libraryViewAction(grid)),
                    onToggleLayout = ::toggleGrid,
                ) { dismiss ->
                    for (candidate in LibrarySort.entries) LibraryMenuItem(stringResource(librarySortLabel(candidate)),
                        { dismiss(); runtime.sort(candidate) }, enabled = interactive, checked = candidate == state.query.sort)
                    LibraryMenuItem(stringResource(libraryReverseAction(state.query.direction)), { dismiss(); runtime.reverseSort() }, enabled = interactive)
                    LibraryMenuItem(stringResource(libraryViewAction(grid)), { dismiss(); toggleGrid() },
                        icon = if (grid) EsvGlyphs.list else EsvGlyphs.grid)
                    LibraryMenuItem(stringResource(R.string.flow_libraryscreen_8), { dismiss(); runtime.createFolder() },
                        enabled = interactive && state.move == null, icon = EsvGlyphs.plus)
                    LibraryMenuItem(stringResource(R.string.flow_libraryscreen_3), { dismiss(); runtime.refresh(preserveSelection = expanded) },
                        enabled = state.foreground && !state.busy && !state.loading, icon = EsvGlyphs.reload)
                    LibraryMenuItem(stringResource(if (thumbnailsRequested) R.string.lib5_thumbnails_stop else R.string.lib5_thumbnails_load),
                        { dismiss(); thumbnailsDisabledByUser = !thumbnailsDisabledByUser }, enabled = interactive && state.move == null && thumbnails != null,
                        icon = EsvGlyphs.image)
                }
                if (searchOpen && state.move == null) Column(Modifier.padding(horizontal = v.spacingSmall)) {
                    LibraryField(state.query.text, runtime::search, stringResource(R.string.flow_library_search), enabled = state.foreground && !state.busy)
                    if (state.query.text.isNotEmpty()) InputClearButton(R.string.library_clear_search,
                        enabled = state.foreground && !state.busy,
                        onClear = { runtime.clearSearch(state) })
                }
                if (state.move == null && !multi.active) LibraryTabs(foldersTab, { foldersTab = it }, enabled = !state.busy)
                val urgentExport = exports != null && (
                    exports.state.busy ||
                        exports.state.directoryConfirmation != null ||
                        exports.state.recoverable > 0 ||
                        exports.state.unverifiedCount > 0 ||
                        exports.state.notice != null ||
                        exports.state.directoryNotice != null ||
                        exports.state.batchResults.isNotEmpty() ||
                        exports.state.batchCleanupPending ||
                        offerExportRecoveryRetry(exports.state.recoveryCheck, exports.state.recoverable)
                    )
                val showHeader = state.query.folderId != null ||
                    thumbnailAdmissionFenced ||
                    (thumbnailsRequested && state.foreground && !thumbnailAdmissionReady) ||
                    thumbnails == null ||
                    urgentExport ||
                    state.move != null ||
                    state.busy ||
                    state.loading ||
                    !state.ready ||
                    state.notice != null ||
                    state.batchMoveResults.isNotEmpty()
                val phoneCompactGrid = !expanded && LocalDensity.current.fontScale <= 1.3f
                LazyVerticalGrid(
                    state = gridState,
                    columns = if (!showFolders && grid) GridCells.Adaptive(if (expanded) 200.dp else if (phoneCompactGrid) 104.dp else 150.dp) else GridCells.Fixed(1),
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    contentPadding = PaddingValues(v.spacingSmall),
                    horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                    verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
                ) {
                    if (showHeader) item(key = "header", span = { GridItemSpan(maxLineSpan) }) {
                        Column(verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                            LibraryLocationRow(state, interactive, onUp = runtime::up, onRoot = { runtime.enterFolder(null) })
                            if (thumbnailAdmissionFenced) EsvText(stringResource(R.string.flow_libraryscreen_6), style = v.captionTextStyle, color = v.colors.error)
                            else if (thumbnailsRequested && state.foreground && !thumbnailAdmissionReady) EsvText(stringResource(R.string.flow_libraryscreen_7), style = v.captionTextStyle, color = v.colors.muted)
                            if (thumbnails == null) EsvText(stringResource(R.string.thumbnail_module_unavailable), style = v.captionTextStyle, color = v.colors.muted)
                            if (urgentExport) exports?.let { LibraryExportStatus(it, state.foreground) { exportRecoveryIsCurrent(it) } }
                            state.move?.let { move -> LibraryMovePanel(runtime, move, interactive) }
                            if (state.busy) EsvText(stringResource(R.string.flow_libraryscreen_15), color = v.colors.muted)
                            else if (state.loading) EsvText(stringResource(R.string.flow_libraryscreen_16), color = v.colors.muted)
                            else if (!state.ready) EsvText(stringResource(R.string.flow_libraryscreen_17), color = v.colors.muted)
                            state.notice?.let {
                                EsvText(it, style = v.captionTextStyle)
                                EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_18), runtime::dismissNotice)
                            }
                            LibraryBatchMoveResults(state)
                        }
                    }
                    if (showFolders) {
                        item(key = "folder_header", span = { GridItemSpan(maxLineSpan) }) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                EsvText(stringResource(R.string.lib5_folders_heading, state.folders.size), style = esvSubheadingStyle(), modifier = Modifier.weight(1f))
                                if (state.move == null) LibraryIconAction(EsvGlyphs.plus, stringResource(R.string.flow_libraryscreen_8), runtime::createFolder, enabled = interactive)
                            }
                        }
                        if (state.ready && !state.loading && state.folders.isEmpty()) item(key = "empty_folders", span = { GridItemSpan(maxLineSpan) }) {
                            LibraryEmptyStateCard(stringResource(R.string.lib5_no_folders))
                        }
                        items(state.folders.drop(state.folderPage * AndroidLibraryRuntime.FOLDER_PAGE_SIZE).take(AndroidLibraryRuntime.FOLDER_PAGE_SIZE), key = { "folder:${it.folderId}" }, span = { GridItemSpan(maxLineSpan) }) { folder ->
                            LibraryFolderTile(folder, enabled = interactive, manageEnabled = interactive && !multi.active,
                                onOpen = { runtime.enterFolder(folder.folderId) },
                                onManage = if (state.move == null) ({ runtime.select(folder) }) else null, modifier = Modifier.fillMaxWidth())
                        }
                        if (state.folders.size > AndroidLibraryRuntime.FOLDER_PAGE_SIZE) item(key = "folder_paging", span = { GridItemSpan(maxLineSpan) }) {
                            Row(horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                                EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_24), { runtime.folderPage(state.folderPage - 1) }, enabled = interactive && state.folderPage > 0)
                                EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_25), { runtime.folderPage(state.folderPage + 1) }, enabled = interactive && (state.folderPage + 1) * AndroidLibraryRuntime.FOLDER_PAGE_SIZE < state.folders.size)
                            }
                        }
                    } else {
                        // PPT 18: folders of this level as a compact strip above the videos.
                        if (state.folders.isNotEmpty() && state.query.text.isEmpty()) item(key = "folder_strip", span = { GridItemSpan(maxLineSpan) }) {
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                                rowItems(state.folders.take(AndroidLibraryRuntime.FOLDER_PAGE_SIZE), key = { "strip:${it.folderId}" }) { folder ->
                                    LibraryFolderTile(folder, enabled = interactive && !multi.active, manageEnabled = false,
                                        onOpen = { runtime.enterFolder(folder.folderId) }, onManage = null, modifier = Modifier.width(164.dp))
                                }
                            }
                        }
                        item(key = "media_header", span = { GridItemSpan(maxLineSpan) }) {
                            val cleanRootVideos = state.query.text.isEmpty() && state.query.folderId == null && !expanded
                            EsvText(
                                stringResource(if (state.query.text.isEmpty()) R.string.lib5_videos_heading else R.string.lib5_search_results),
                                style = if (cleanRootVideos) v.captionTextStyle else esvSubheadingStyle(),
                                color = if (cleanRootVideos) v.colors.muted else v.colors.text,
                            )
                        }
                        if (state.ready && !state.loading && state.items.isEmpty()) item(key = "empty_media", span = { GridItemSpan(maxLineSpan) }) {
                            LibraryEmptyStateCard(stringResource(if (state.query.text.isEmpty()) R.string.lib5_empty_folder else R.string.flow_library_no_match))
                        }
                        items(state.items, key = { "media:${it.itemId}" }) { media ->
                            val selectable = media.lifecycle == MediaLifecycle.READY
                            val caption = stringResource(R.string.lib5_detail_meta, libraryBytes(media.sizeBytes), dateLabel(media))
                            val checked = currentMulti.contains(media)
                            val enabled = if (multi.active) libraryMultiSelectionInteractive(multi, state) && selectable else interactive
                            val onClick = {
                                if (multi.active) { if (libraryMultiSelectionInteractive(multi, runtime.state)) multi = multi.toggle(media, runtime.state.items) }
                                else runtime.select(media)
                            }
                            val onLongClick = if (multi.active || !selectable) null else ({ enterMulti(media) })
                            if (grid) {
                                LibraryMediaTile(media.displayName, durationLabel(media.durationMillis), caption,
                                    multi = multi.active, checked = checked, enabled = enabled,
                                    incomplete = media.isIncomplete,
                                    onClick = onClick, onLongClick = onLongClick,
                                    thumbnail = { modifier ->
                                        if (thumbnails != null && thumbnailsRequested) LibraryThumbnail(media, thumbnails, modifier,
                                            visible = thumbnailEnabled && media.itemId in visibleThumbnailIds)
                                        else LibraryThumbnailPlaceholder(modifier)
                                    })
                            } else {
                                LibraryMediaListRow(media.displayName, durationLabel(media.durationMillis), caption,
                                    resolution = resolutionLabel(media),
                                    multi = multi.active, checked = checked, enabled = enabled,
                                    incomplete = media.isIncomplete,
                                    onClick = onClick, onLongClick = onLongClick,
                                    thumbnail = { modifier ->
                                        if (thumbnails != null && thumbnailsRequested) LibraryThumbnail(media, thumbnails, modifier,
                                            visible = thumbnailEnabled && media.itemId in visibleThumbnailIds, compact = true)
                                        else LibraryThumbnailPlaceholder(modifier, compact = true)
                                    })
                            }
                        }
                        if (state.items.isNotEmpty() || state.query.cursor != null || state.nextCursor != null) item(key = "media_paging", span = { GridItemSpan(maxLineSpan) }) {
                            val pageChipStyle = esvChipStyle()
                            Column(verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                                EsvText(stringResource(R.string.lib5_page, (state.query.cursor?.offset ?: 0) / state.query.pageSize + 1, state.query.pageSize),
                                    style = v.captionTextStyle, color = v.colors.muted)
                                Row(horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                                    EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_29), runtime::previousPage, enabled = interactive && state.query.cursor != null)
                                    EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_30), runtime::nextPage, enabled = interactive && state.nextCursor != null)
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                                    verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                                ) {
                                    listOf(10, 20, 50).forEach { size ->
                                        val selectedSize = state.query.pageSize == size
                                        val chipShape = RoundedCornerShape(v.sheetCorner)
                                        Box(
                                            Modifier.heightIn(min = 36.dp)
                                                .clip(chipShape)
                                                .background(if (selectedSize) v.colors.accent else v.colors.surface, chipShape)
                                                .border(v.borderWidth, if (selectedSize) v.colors.accent else esvCardBorderColor(), chipShape)
                                                .clickable(enabled = interactive && !selectedSize, role = Role.Button) {
                                                    layoutPrefs.edit().putInt("library_page_size", size).apply()
                                                    runtime.setPageSize(size)
                                                }
                                                .padding(horizontal = v.spacingCompact, vertical = 6.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = stringResource(R.string.lib5_page_size_option, size),
                                                style = pageChipStyle.copy(
                                                    color = when {
                                                        selectedSize -> v.colors.onAccent
                                                        interactive -> v.colors.text
                                                        else -> v.colors.muted
                                                    },
                                                    fontWeight = if (selectedSize) FontWeight.SemiBold else FontWeight.Normal,
                                                ),
                                                maxLines = 1,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    item(key = "footer_actions", span = { GridItemSpan(maxLineSpan) }) {
                        Column(
                            Modifier.fillMaxWidth().padding(top = v.spacingSmall),
                            verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
                        ) {
                            if (!expanded) {
                                Row(
                                    Modifier.fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(v.cardCorner))
                                        .background(v.colors.elevated, RoundedCornerShape(v.cardCorner))
                                        .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                                        .clickable(role = Role.Button) { footerExpanded = !footerExpanded }
                                        .padding(horizontal = v.spacingCompact, vertical = v.spacingSmall),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                                ) {
                                    Icon(EsvGlyphs.lock, contentDescription = null, modifier = Modifier.size(18.dp), tint = v.colors.muted)
                                    EsvText(
                                        stringResource(if (onOpenVault != null) R.string.ui_vault else R.string.flow_libraryscreen_2) + " · " + stringResource(R.string.lib5_export_heading),
                                        style = v.captionTextStyle,
                                        color = v.colors.muted,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                    )
                                    Icon(
                                        EsvGlyphs.chevron,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp).rotate(if (footerExpanded) -90f else 90f),
                                        tint = v.colors.muted,
                                    )
                                }
                            }
                            if (expanded || footerExpanded) {
                                if (!urgentExport) {
                                    exports?.let { LibraryExportStatus(it, state.foreground) { exportRecoveryIsCurrent(it) } }
                                }
                                Column(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(v.cardCorner))
                                        .background(v.colors.elevated, RoundedCornerShape(v.cardCorner))
                                        .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                                        .padding(v.spacingSmall),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    if (onOpenVault != null) {
                                        EsvButton(stringResource(R.string.vault_runtime_open), onClick = onOpenVault, enabled = interactive)
                                    } else {
                                        EsvButton(stringResource(R.string.flow_libraryscreen_2), onClick = runtime::unavailableVault, enabled = false)
                                    }
                                    EsvText(stringResource(R.string.flow_libraryscreen_4), style = v.captionTextStyle, color = v.colors.muted)
                                    EsvText(stringResource(R.string.flow_libraryscreen_31), style = v.captionTextStyle, color = v.colors.muted)
                                }
                            }
                        }
                    }
                }
                if (multi.active) LibrarySelectionBar(currentMulti.count, libraryMultiSelectionInteractive(multi, state), transferAvailable,
                    onMove = {
                        if (libraryMultiSelectionInteractive(multi, runtime.state) &&
                            runtime.startMoveBatch(multi.references.toList())) multi = LibraryMultiSelection.inactive()
                    },
                    onShare = ::batchAction,
                    onExport = { if (multi.count > 1) batchAction() else if (onExport != null) selectedAction { selection -> runtime.takeSelectedReadRef(selection)?.let { onExport(it, null) } } },
                    onDelete = {
                        if (libraryMultiSelectionInteractive(multi, runtime.state) &&
                            runtime.requestDeleteBatch(multi.references.toList())) multi = LibraryMultiSelection.inactive()
                    },
                    onCancel = { multi = LibraryMultiSelection.inactive() },
                    menu = { dismiss ->
                        LibraryMenuItem(stringResource(R.string.library_multi_page), { dismiss(); if (libraryMultiSelectionInteractive(multi, runtime.state)) multi = multi.selectPage(runtime.state.items) },
                            enabled = libraryMultiSelectionInteractive(multi, state), icon = EsvGlyphs.select)
                        LibraryMenuItem(stringResource(R.string.library_multi_clear), { dismiss(); multi = multi.clear() }, enabled = currentMulti.count > 0)
                        LibraryMenuItem(stringResource(R.string.library_multi_details), { dismiss(); selectedAction {} },
                            enabled = librarySingleMultiAction(multi, state) != null)
                        LibraryMenuItem(stringResource(R.string.library_multi_rename), { dismiss(); selectedAction { runtime.rename() } },
                            enabled = librarySingleMultiAction(multi, state) != null, icon = EsvGlyphs.edit)
                        LibraryMenuItem(stringResource(R.string.library_multi_cancel), { dismiss(); multi = LibraryMultiSelection.inactive() }, icon = EsvGlyphs.close)
                    },
                    modifier = Modifier.padding(bottom = v.spacingSmall))
                }
                if (expanded) Column(Modifier.width(layout.detailWidthDp.dp).fillMaxHeight().padding(vertical = v.spacingSmall)
                    .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
                    .verticalScroll(rememberScrollState()).padding(v.spacingMedium),
                    verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
                    if (multi.active) {
                        EsvText(stringResource(R.string.library_detail_heading), style = v.sectionTextStyle)
                        EsvText(stringResource(R.string.lib5_selected, currentMulti.count), color = v.colors.muted)
                    } else {
                        if (state.selected == null) EsvText(stringResource(R.string.library_detail_heading), style = v.sectionTextStyle)
                        SelectedDetailContent(runtime, onPreview, onExport, onMoveToVault, onEdit, editorInitialization, editorDiagnostic)
                    }
                }
                when {
                    state.deletion != null -> DeleteDialog(runtime, state.deletion)
                    state.batchDeletion != null -> BatchDeleteDialog(runtime, state.batchDeletion)
                    state.editor != null -> NameDialog(runtime, state.editor)
                    !expanded && state.selected != null -> DetailDialog(runtime, onPreview, onExport, onMoveToVault, onEdit, editorInitialization, editorDiagnostic)
                }
            }
        }
    }
}

@Composable
private fun LibraryEmptyStateCard(message: String) {
    val v = LocalEsvVisuals.current
    Column(
        Modifier.fillMaxWidth()
            .padding(vertical = v.spacingMedium)
            .clip(RoundedCornerShape(v.cardCorner))
            .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
            .padding(horizontal = v.spacingMedium, vertical = v.spacingLarge),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
    ) {
        Box(
            Modifier.size(48.dp).background(v.colors.accent.copy(alpha = 0.12f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(EsvGlyphs.library, contentDescription = null, modifier = Modifier.size(v.iconSize), tint = v.colors.accent)
        }
        Text(
            message,
            style = esvCompactBodyStyle().copy(color = v.colors.muted, textAlign = TextAlign.Center),
        )
    }
}

@Composable
private fun LibraryLocationRow(state: LibraryViewState, interactive: Boolean, onUp: () -> Unit, onRoot: () -> Unit) {
    val v = LocalEsvVisuals.current
    if (state.query.folderId == null) return
    Row(verticalAlignment = Alignment.CenterVertically) {
        LibraryIconAction(EsvGlyphs.chevronStart, stringResource(R.string.flow_libraryscreen_9), onUp, enabled = interactive)
        Icon(EsvGlyphs.library, null, Modifier.size(v.iconSize), tint = v.colors.accent)
        Spacer(Modifier.width(v.spacingSmall))
        EsvText(state.folder?.let { stringResource(R.string.lib5_location_folder, it.displayName) } ?: stringResource(R.string.lib5_location_loading),
            style = v.sectionTextStyle, maxLines = 1, modifier = Modifier.weight(1f))
        state.folder?.let { EsvText(pluralStringResource(R.plurals.lib5_video_count, it.itemCount, it.itemCount), style = v.captionTextStyle, color = v.colors.muted) }
    }
    EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_10), onRoot, enabled = interactive)
}

@Composable
private fun LibraryMovePanel(runtime: AndroidLibraryRuntime, move: LibraryMoveSelection, interactive: Boolean) {
    val v = LocalEsvVisuals.current
    val state = runtime.state
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(v.cardCorner))
            .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
            .padding(v.spacingMedium),
        verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
    ) {
        EsvText(if (move.batchRefs.isEmpty()) stringResource(R.string.lib5_moving_one, move.target.name)
            else stringResource(R.string.library_batch_move_count, move.batchRefs.size), style = v.sectionTextStyle)
        if (move.batchRefs.isNotEmpty()) EsvText(stringResource(R.string.library_batch_move_partial), style = v.captionTextStyle)
        if (move.batchRefs.isNotEmpty()) state.batchMoveNames.forEachIndexed { index, name ->
            EsvText(stringResource(R.string.library_batch_move_item, index + 1, name), style = v.captionTextStyle)
        }
        EsvText(stringResource(if (state.query.folderId == null) R.string.lib5_location_root else R.string.lib5_location_folder,
            state.folder?.displayName ?: ""), style = v.bodyTextStyle)
        EsvText(stringResource(R.string.flow_libraryscreen_12), style = v.captionTextStyle, color = v.colors.muted)
        EsvButton(stringResource(R.string.flow_libraryscreen_13), runtime::confirmMove,
            enabled = interactive && !(move.target is LibrarySelection.Folder && move.target.id == state.query.folderId), modifier = Modifier.fillMaxWidth())
        EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_14), runtime::cancelMove,
            modifier = Modifier.fillMaxWidth(), enabled = !state.busy || move.batchRefs.isNotEmpty())
    }
}

@Composable
private fun LibraryBatchMoveResults(state: LibraryViewState) {
    val v = LocalEsvVisuals.current
    state.batchMoveResults.forEachIndexed { index, result ->
        EsvText(stringResource(R.string.library_batch_move_item, index + 1, state.batchMoveNames.getOrNull(index) ?: "") + " · " +
            stringResource(when (result.status) {
                BatchMoveStatus.MOVED -> R.string.library_batch_moved
                BatchMoveStatus.ALREADY_AT_TARGET -> R.string.library_batch_already
                BatchMoveStatus.STALE -> R.string.library_batch_stale
                BatchMoveStatus.UNAVAILABLE -> R.string.library_batch_unavailable
                BatchMoveStatus.FAILED_UNCONFIRMED -> R.string.library_batch_unknown
                BatchMoveStatus.CANCELLED_BEFORE_START -> R.string.library_batch_cancelled
            }), style = v.captionTextStyle)
    }
}

internal fun batchDeleteStatusResource(status: BatchDeleteStatus): Int = when (status) {
    BatchDeleteStatus.DELETED -> R.string.lib5_bd_deleted
    BatchDeleteStatus.DELETE_PENDING -> R.string.lib5_bd_pending
    BatchDeleteStatus.STALE -> R.string.lib5_bd_stale
    BatchDeleteStatus.UNAVAILABLE -> R.string.lib5_bd_unavailable
    BatchDeleteStatus.FAILED_UNCONFIRMED -> R.string.lib5_bd_unknown
    BatchDeleteStatus.CANCELLED_BEFORE_START -> R.string.lib5_bd_cancelled
}

@Composable
private fun DetailDialog(runtime: AndroidLibraryRuntime, onPreview: (MediaReadRef) -> Unit, onExport: ((MediaReadRef, LibraryExportDestination?) -> Unit)?, onMoveToVault: ((MediaReadRef) -> Unit)?, onEdit: ((MediaItem) -> Unit)?, editorInitialization: EditorInitializationStatus, editorDiagnostic: InitializationDiagnostic?) {
    LibraryDialog(runtime::dismissSelection) { SelectedDetailContent(runtime, onPreview, onExport, onMoveToVault, onEdit, editorInitialization, editorDiagnostic) }
}

@Composable
private fun ColumnScope.SelectedDetailContent(runtime: AndroidLibraryRuntime, onPreview: (MediaReadRef) -> Unit, onExport: ((MediaReadRef, LibraryExportDestination?) -> Unit)?, onMoveToVault: ((MediaReadRef) -> Unit)?, onEdit: ((MediaItem) -> Unit)?, editorInitialization: EditorInitializationStatus, editorDiagnostic: InitializationDiagnostic?) {
    val state = runtime.state
    val v = LocalEsvVisuals.current
    val selected = state.selected
    val current = libraryCurrentDetail(selected, state.items, state.folders)
    when {
        selected == null -> EsvText(stringResource(R.string.library_detail_select), color = v.colors.muted)
        state.loading || state.busy || !state.ready -> {
            EsvText(stringResource(R.string.library_detail_waiting), color = v.colors.muted)
            EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_43), runtime::dismissSelection, modifier = Modifier.fillMaxWidth())
        }
        current == null -> {
            EsvText(stringResource(R.string.library_detail_missing), color = v.colors.muted)
            EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_43), runtime::dismissSelection, modifier = Modifier.fillMaxWidth())
        }
        else -> DetailContent(runtime, current, onPreview, onExport, onMoveToVault, onEdit, editorInitialization, editorDiagnostic)
    }
}

/** PPT 20 detail: preview, name and facts, then management, then export with the plain-copy notice. */
@Composable
private fun ColumnScope.DetailContent(runtime: AndroidLibraryRuntime, selection: LibrarySelection, onPreview: (MediaReadRef) -> Unit, onExport: ((MediaReadRef, LibraryExportDestination?) -> Unit)?, onMoveToVault: ((MediaReadRef) -> Unit)?, onEdit: ((MediaItem) -> Unit)?, editorInitialization: EditorInitializationStatus, editorDiagnostic: InitializationDiagnostic?) {
    val v = LocalEsvVisuals.current
    when (selection) {
        is LibrarySelection.Media -> {
            val media = selection.item
            val playLabel = stringResource(R.string.lib5_detail_play)
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(v.cardCorner))
                .background(v.colors.accent.copy(alpha = .12f))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                .clickable(onClickLabel = playLabel, role = Role.Button) { runtime.takeSelectedReadRef(selection)?.let(onPreview) }
                .semantics { contentDescription = playLabel }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(56.dp).background(v.colors.bg.copy(alpha = .8f), CircleShape), contentAlignment = Alignment.Center) {
                    Icon(EsvGlyphs.play, null, Modifier.size(28.dp), tint = v.colors.accent)
                }
                Box(Modifier.align(Alignment.BottomStart).padding(v.spacingSmall)
                    .background(esvDurationPillBg(), RoundedCornerShape(v.corner)).padding(horizontal = v.spacingSmall, vertical = 2.dp)) {
                    EsvText(durationLabel(media.durationMillis), style = v.captionTextStyle, color = esvDurationPillFg())
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                EsvText(selection.name, style = v.sectionTextStyle, color = if (media.isIncomplete) v.colors.error else v.colors.text, maxLines = 2, modifier = Modifier.weight(1f))
                LibraryIconAction(EsvGlyphs.edit, stringResource(R.string.flow_libraryscreen_41), runtime::rename)
            }
            if (media.isIncomplete) {
                EsvText(stringResource(R.string.lib5_incomplete_download_detail), style = v.captionTextStyle, color = v.colors.error)
            }
            EsvText(stringResource(R.string.lib5_detail_verified, libraryBytes(media.sizeBytes)), style = v.captionTextStyle, color = v.colors.muted)
            EsvText(stringResource(R.string.lib5_detail_meta, durationLabel(media.durationMillis), resolutionLabel(media)), style = v.captionTextStyle, color = v.colors.muted)
            EsvText(dateLabel(media), style = v.captionTextStyle, color = v.colors.muted)
            if (media.dateKind == MediaDateKind.IMPORTED) EsvText(stringResource(R.string.flow_libraryscreen_34), style = v.captionTextStyle, color = v.colors.muted)
            EsvButton(stringResource(R.string.lib5_detail_play), { runtime.takeSelectedReadRef(selection)?.let(onPreview) }, modifier = Modifier.fillMaxWidth())
            LibraryActionGroup(stringResource(R.string.lib5_detail_manage)) {
                LibraryActionRow(EsvGlyphs.edit, stringResource(R.string.flow_libraryscreen_41), runtime::rename)
                LibraryActionRow(EsvGlyphs.moveTo, stringResource(R.string.flow_libraryscreen_42), runtime::startMove)
                if (onMoveToVault != null) LibraryActionRow(EsvGlyphs.lock, stringResource(R.string.vault_media_move), {
                    runtime.takeSelectedReadRef(selection)?.let(onMoveToVault)
                }) else LibraryActionRow(EsvGlyphs.lock, stringResource(R.string.lib5_detail_vault_off), {}, enabled = false)
                LibraryActionRow(EsvGlyphs.tools, stringResource(R.string.lib5_detail_edit), {
                    if (onEdit != null && editorEntryEnabled(true, editorInitialization) && runtime.takeSelectedReadRef(selection) == media.readRef()) onEdit(media)
                }, enabled = editorEntryEnabled(onEdit != null, editorInitialization))
                val editorNotice = when(editorInitialization) {
                    EditorInitializationStatus.INITIALIZING -> R.string.editor_initializing
                    EditorInitializationStatus.STORAGE_UNAVAILABLE -> R.string.editor_storage_unavailable
                    EditorInitializationStatus.RUNTIME_UNAVAILABLE -> R.string.editor_runtime_unavailable
                    EditorInitializationStatus.READY -> null
                }
                editorNotice?.let { EsvText(stringResource(it), style=v.captionTextStyle, color=v.colors.muted) }
                initializationDiagnosticText(BuildConfig.DEBUG, editorDiagnostic)?.let {
                    EsvText(it, style = v.captionTextStyle, color = v.colors.muted)
                }
            }
            LibraryActionGroup(stringResource(R.string.lib5_export_heading)) {
                for ((destination, icon, label) in listOf(
                    Triple(LibraryExportDestination.GALLERY, EsvGlyphs.image, R.string.lib5_export_gallery),
                    Triple(LibraryExportDestination.FILES, EsvGlyphs.file, R.string.lib5_export_files),
                    Triple(LibraryExportDestination.SHARE, EsvGlyphs.share, R.string.lib5_export_share))) {
                    LibraryActionRow(icon, stringResource(label), {
                        if (onExport == null) runtime.unavailableExport()
                        else runtime.takeSelectedReadRef(selection)?.let { onExport(it, destination) }
                    }, enabled = onExport != null)
                }
                LibraryCopyNotice(stringResource(if (onExport == null) R.string.flow_libraryscreen_38 else R.string.lib5_export_copy_note))
            }
            EsvText(stringResource(R.string.flow_libraryscreen_35), style = v.captionTextStyle, color = v.colors.muted)
        }
        is LibrarySelection.Folder -> {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(EsvGlyphs.library, null, Modifier.size(v.iconSize), tint = v.colors.accent)
                Spacer(Modifier.width(v.spacingSmall))
                EsvText(selection.name, style = v.sectionTextStyle, maxLines = 2, modifier = Modifier.weight(1f))
            }
            EsvText(libraryFolderSummary(selection.folder), color = v.colors.muted)
            if (selection.folder.itemCount > 0 || selection.folder.childFolderCount > 0) EsvText(stringResource(R.string.flow_libraryscreen_40), style = v.captionTextStyle, color = v.colors.muted)
            LibraryActionGroup(stringResource(R.string.lib5_detail_manage)) {
                LibraryActionRow(EsvGlyphs.edit, stringResource(R.string.flow_libraryscreen_41), runtime::rename)
                LibraryActionRow(EsvGlyphs.moveTo, stringResource(R.string.flow_libraryscreen_42), runtime::startMove)
            }
        }
    }
    LibraryActionRow(EsvGlyphs.trash, stringResource(if (selection is LibrarySelection.Folder) R.string.lib5_delete_folder else R.string.lib5_delete_media),
        runtime::requestDelete, destructive = true)
    EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_43), runtime::dismissSelection, modifier = Modifier.fillMaxWidth())
    runtime.state.notice?.let { EsvText(it, style = v.captionTextStyle) }
}

@Composable
private fun NameDialog(runtime: AndroidLibraryRuntime, editor: LibraryNameEditor) {
    val v = LocalEsvVisuals.current
    LibraryDialog(runtime::cancelEditor) {
        EsvText(stringResource(if (editor.target == null) R.string.lib5_name_new_folder else R.string.lib5_name_rename), style = v.titleTextStyle)
        LibraryField(editor.name, runtime::editName, stringResource(R.string.lib5_name_label), enabled = !runtime.state.busy)
        EsvText(stringResource(R.string.flow_libraryscreen_44), style = v.captionTextStyle, color = v.colors.muted)
        libraryNameError(editor.name)?.let { EsvText(stringResource(it.resource), style = v.captionTextStyle, color = v.colors.error) }
        EsvButton(stringResource(R.string.flow_libraryscreen_45), runtime::submitName, enabled = libraryNameError(editor.name) == null && !runtime.state.busy, modifier = Modifier.fillMaxWidth())
        EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_46), runtime::cancelEditor, modifier = Modifier.fillMaxWidth())
        runtime.state.notice?.let { EsvText(it, style = v.captionTextStyle) }
    }
}

@Composable
private fun DeleteDialog(runtime: AndroidLibraryRuntime, confirmation: LibraryDeleteSelection) {
    val v = LocalEsvVisuals.current
    val target = confirmation.target
    LibraryDialog(runtime::cancelDelete) {
        EsvText(stringResource(if (target is LibrarySelection.Media) R.string.lib5_delete_media_title else R.string.lib5_delete_folder_title), style = v.titleTextStyle)
        EsvText(target.name)
        EsvText(stringResource(R.string.lib5_delete_identity, target.id, target.revision), style = v.captionTextStyle, color = v.colors.muted)
        if (target is LibrarySelection.Media) {
            EsvText(stringResource(R.string.flow_libraryscreen_48), color = v.colors.error)
            EsvText(stringResource(R.string.flow_libraryscreen_49), style = v.captionTextStyle, color = v.colors.muted)
        } else EsvText(stringResource(R.string.flow_libraryscreen_50), style = v.captionTextStyle)
        EsvDestructiveButton(stringResource(R.string.flow_libraryscreen_51), { runtime.confirmDelete(confirmation) }, modifier = Modifier.fillMaxWidth(), enabled = !runtime.state.busy)
        EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_52), runtime::cancelDelete, modifier = Modifier.fillMaxWidth())
    }
}

/** One explicit confirmation names every selected video; nothing is deleted until it is confirmed. */
@Composable
private fun BatchDeleteDialog(runtime: AndroidLibraryRuntime, confirmation: LibraryBatchDeleteSelection) {
    val v = LocalEsvVisuals.current
    LibraryDialog(runtime::cancelDeleteBatch) {
        EsvText(pluralStringResource(R.plurals.lib5_batch_delete_title, confirmation.refs.size, confirmation.refs.size), style = v.titleTextStyle)
        confirmation.names.forEachIndexed { index, name -> EsvText(stringResource(R.string.library_batch_move_item, index + 1, name), maxLines = 2) }
        EsvText(stringResource(R.string.lib5_batch_delete_body), color = v.colors.error)
        EsvText(stringResource(R.string.flow_libraryscreen_49), style = v.captionTextStyle, color = v.colors.muted)
        EsvDestructiveButton(stringResource(R.string.lib5_batch_delete_confirm), { runtime.confirmDeleteBatch(confirmation) }, modifier = Modifier.fillMaxWidth(), enabled = !runtime.state.busy)
        EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_52), runtime::cancelDeleteBatch, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
internal fun LibraryDialog(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val v = LocalEsvVisuals.current
    EsvDialog(onDismissRequest = onDismiss) {
        Column(Modifier.widthIn(max = 680.dp).fillMaxWidth().heightIn(max = 720.dp)
            .clip(RoundedCornerShape(v.sheetCorner))
            .background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
            .verticalScroll(rememberScrollState()).padding(v.spacingLarge),
            verticalArrangement = Arrangement.spacedBy(v.spacingMedium), content = content)
    }
}

/** Foundation field consumes the same SkinKit snapshot as every other control. */
@Composable
private fun LibraryField(value: String, onValueChange: (String) -> Unit, label: String, enabled: Boolean) {
    val v = LocalEsvVisuals.current
    Column(verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        EsvText(label, style = v.captionTextStyle, color = v.colors.muted)
        BasicTextField(value = value, onValueChange = onValueChange, singleLine = true, enabled = enabled,
            modifier = Modifier.fillMaxWidth().sizeIn(minHeight = 48.dp)
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.corner))
                .background(v.colors.surface, RoundedCornerShape(v.corner)).padding(v.spacingMedium)
                .semantics { contentDescription = label },
            textStyle = v.bodyTextStyle.copy(color = v.colors.text), cursorBrush = SolidColor(v.colors.accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done))
    }
}

@Composable private fun durationLabel(millis:Long?)=libraryDuration(millis,stringResource(R.string.finite_duration_unknown))
@Composable private fun resolutionLabel(media:MediaItem)=libraryResolution(media,stringResource(R.string.finite_resolution_unknown))
@Composable private fun dateLabel(media:MediaItem):String = stringResource(
    if(media.dateKind==MediaDateKind.IMPORTED)R.string.finite_imported_at else R.string.finite_saved_at,
    libraryDate(media,LocalConfiguration.current.locales[0]))
internal fun libraryDuration(millis: Long?, unknownLabel:String): String {
    if (millis == null) return unknownLabel
    val seconds = millis.coerceAtLeast(0) / 1_000
    return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3_600, seconds / 60 % 60, seconds % 60)
}
internal fun libraryBytes(bytes: Long): String = when {
    bytes >= 1_073_741_824 -> String.format(Locale.ROOT, "%.2f GiB", bytes / 1_073_741_824.0)
    bytes >= 1_048_576 -> String.format(Locale.ROOT, "%.1f MiB", bytes / 1_048_576.0)
    bytes >= 1_024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1_024.0)
    else -> "$bytes B"
}
internal fun libraryResolution(media: MediaItem,unknownLabel:String): String = if (media.width == null) unknownLabel else "${media.width} × ${media.height}"
internal fun libraryDate(media: MediaItem,locale:Locale): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT,locale).format(Date(media.createdAtMillis))
