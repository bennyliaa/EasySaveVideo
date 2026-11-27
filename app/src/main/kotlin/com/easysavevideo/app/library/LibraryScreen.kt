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
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items as listItems
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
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
import com.easysavevideo.app.library.crop.AndroidBlackBorderCropRuntime
import com.easysavevideo.app.library.crop.AndroidVideoCropTrimRuntime
import com.easysavevideo.app.library.crop.BlackBorderCropItemTarget
import com.easysavevideo.app.library.crop.VideoCropTrimScreen
import com.easysavevideo.app.library.export.AndroidExportRuntime
import com.easysavevideo.core.model.AppDateFormat
import com.easysavevideo.core.model.BlackBorderCropSaveMode
import com.easysavevideo.app.library.export.offerExportRecoveryRetry
import com.easysavevideo.app.library.thumbnail.AndroidLibraryThumbnails
import com.easysavevideo.app.library.thumbnail.LibraryThumbnail
import com.easysavevideo.app.library.thumbnail.OrdinaryMediaNativeResources
import com.easysavevideo.app.library.thumbnail.libraryThumbnailAdmission
import com.easysavevideo.app.library.thumbnail.libraryVisibleThumbnailIds
import com.easysavevideo.app.ui.EsvGlyphs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.easysavevideo.library.*
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private const val LIB_MIN_SPLIT_RATIO = 0.22f
private const val LIB_MAX_SPLIT_RATIO = 0.60f
private const val LIB_DEFAULT_SPLIT_RATIO = 0.35f
private val LIB_FOLDER_PAGE_SIZES = listOf(10, 20, 30)

private data class LibFolderNavEntry(
    val folder: LibraryFolder?,
    val name: String,
    val itemCount: Int,
)

/**
 * Ordinary local catalog with SafeBox-aligned split folder/file layout:
 * collapsible left folder list + center draggable splitter + right selected-folder video list.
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
    blackBorderCrop: AndroidBlackBorderCropRuntime? = null,
    videoCropTrim: AndroidVideoCropTrimRuntime? = null,
    blackBorderCropSaveMode: BlackBorderCropSaveMode = BlackBorderCropSaveMode.KEEP_BACKUP,
    libraryRepository: LibraryRepository? = null,
) {
    val state = runtime.state
    val v = LocalEsvVisuals.current
    val context = LocalContext.current
    val rootLabel = stringResource(R.string.sbox_root_folder)

    LaunchedEffect(blackBorderCrop?.state?.refreshGeneration) {
        val gen = blackBorderCrop?.state?.refreshGeneration ?: 0
        if (gen > 0) {
            runtime.refresh()
            blackBorderCrop?.consumeToast()?.let { msg ->
                android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    LaunchedEffect(videoCropTrim?.refreshGeneration) {
        val gen = videoCropTrim?.refreshGeneration ?: 0
        if (gen > 0) {
            runtime.refresh()
            videoCropTrim?.consumeToast()?.let { msg ->
                android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    val layoutPrefs = remember(context) { context.getSharedPreferences("library_ui_prefs", Context.MODE_PRIVATE) }
    var grid by rememberSaveable { mutableStateOf(layoutPrefs.getBoolean("library_grid_mode", false)) }
    fun toggleGrid() {
        val next = !grid
        grid = next
        layoutPrefs.edit().putBoolean("library_grid_mode", next).apply()
    }
    var foldersPaneVisible by remember {
        mutableStateOf(layoutPrefs.getBoolean("lib_folders_pane_visible", true))
    }
    var splitRatio by remember {
        mutableFloatStateOf(
            layoutPrefs.getFloat("lib_split_ratio", LIB_DEFAULT_SPLIT_RATIO)
                .coerceIn(LIB_MIN_SPLIT_RATIO, LIB_MAX_SPLIT_RATIO),
        )
    }
    var folderPageSize by remember {
        mutableIntStateOf(
            layoutPrefs.getInt("lib_folder_page_size", 10).let { saved ->
                if (saved in LIB_FOLDER_PAGE_SIZES) saved else 10
            },
        )
    }
    var leftFolderPage by rememberSaveable { mutableIntStateOf(0) }

    var rootFolders by remember { mutableStateOf<List<LibraryFolder>>(emptyList()) }
    var rootVideoCount by remember { mutableIntStateOf(0) }
    LaunchedEffect(libraryRepository, state.catalogVersion, state.query.folderId, state.folders, state.totalItemCount, state.ready) {
        if (libraryRepository != null) {
            val snapshot = withContext(Dispatchers.IO) {
                runCatching {
                    val folders = libraryRepository.folders(null)
                    val rootCount = libraryRepository.query(LibraryQuery(folderId = null, pageSize = 1)).totalCount ?: 0
                    folders to rootCount
                }.getOrNull()
            }
            if (snapshot != null) {
                rootFolders = snapshot.first
                rootVideoCount = snapshot.second
            }
        } else if (state.query.folderId == null) {
            rootFolders = state.folders
            rootVideoCount = state.totalItemCount ?: state.items.size
        }
    }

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
        val callback = onBatchExport ?: return
        if (!libraryMultiSelectionInteractive(multi, runtime.state)) return
        val selection = LibraryBatchSelection.admit(multi.references.toList(), runtime.state) ?: return
        multi = LibraryMultiSelection.inactive()
        callback(selection)
    }
    val gridState = rememberLazyGridState()
    LaunchedEffect(state.query.cursor, state.query.pageSize, state.query.folderId) {
        gridState.scrollToItem(0)
    }
    val visibleThumbnailIds by remember {
        derivedStateOf {
            libraryVisibleThumbnailIds(gridState.layoutInfo.visibleItemsInfo.map { it.key })
        }
    }
    val interactive = state.foreground && state.ready && !state.busy && !state.loading
    val canEnterMulti = interactive && state.move == null && state.editor == null && state.deletion == null && state.batchDeletion == null
    fun enterMulti(first: MediaItem? = null) {
        if (!canEnterMulti) return
        runtime.dismissSelection()
        multi = LibraryMultiSelection.enter(runtime.state.query)
        if (first != null) multi = multi.toggle(first, runtime.state.items)
    }
    var thumbnailAdmissionReady by remember(thumbnails) {
        mutableStateOf(!OrdinaryMediaNativeResources.isOccupied && !OrdinaryMediaNativeResources.requiresRestart)
    }
    var thumbnailAdmissionFenced by remember(thumbnails) {
        mutableStateOf(OrdinaryMediaNativeResources.requiresRestart)
    }
    LaunchedEffect(thumbnails, state.foreground, thumbnailsRequested) {
        if (thumbnails != null && state.foreground && thumbnailsRequested) {
            if (OrdinaryMediaNativeResources.isOccupied && !OrdinaryMediaNativeResources.requiresRestart) {
                thumbnailAdmissionReady = false
                while (OrdinaryMediaNativeResources.isOccupied && !OrdinaryMediaNativeResources.requiresRestart) delay(50)
            }
            thumbnailAdmissionFenced = OrdinaryMediaNativeResources.requiresRestart
            thumbnailAdmissionReady = !thumbnailAdmissionFenced
        } else {
            thumbnailAdmissionReady = false
            thumbnailAdmissionFenced = false
        }
    }
    fun handleBack() {
        if (state.batchDeletion != null) { runtime.cancelDeleteBatch(); return }
        dispatchLibraryBack(runtime.state, multi.active,
            cancelDelete = {
                if (runtime.state.deletion?.target is LibrarySelection.Folder) {
                    if (!runtime.state.busy) runtime.dismissSelection()
                } else runtime.cancelDelete()
            },
            cancelEditor = {
                if (runtime.state.editor?.target is LibrarySelection.Folder) {
                    if (!runtime.state.busy) runtime.dismissSelection()
                } else runtime.cancelEditor()
            },
            exitMulti = { multi = LibraryMultiSelection.inactive() },
            dismissSelection = runtime::dismissSelection,
            cancelMove = runtime::cancelMove,
            up = runtime::up,
            leave = onBack)
    }
    BackHandler { handleBack() }

    val allFolderEntries = remember(rootLabel, rootVideoCount, rootFolders, state.folder) {
        buildList {
            add(LibFolderNavEntry(folder = null, name = rootLabel, itemCount = rootVideoCount))
            rootFolders.forEach { f ->
                add(LibFolderNavEntry(folder = f, name = f.displayName, itemCount = f.itemCount))
            }
            val currentNested = state.folder
            if (currentNested != null && rootFolders.none { it.folderId == currentNested.folderId }) {
                add(LibFolderNavEntry(folder = currentNested, name = currentNested.displayName, itemCount = currentNested.itemCount))
            }
        }
    }
    val folderTotalPages = ((allFolderEntries.size - 1).coerceAtLeast(0) / folderPageSize) + 1
    val clampedFolderPage = leftFolderPage.coerceIn(0, folderTotalPages - 1)
    if (clampedFolderPage != leftFolderPage) {
        leftFolderPage = clampedFolderPage
    }
    val pagedFolderEntries = remember(allFolderEntries, clampedFolderPage, folderPageSize) {
        allFolderEntries.drop(clampedFolderPage * folderPageSize).take(folderPageSize)
    }
    val activeFolderObj = remember(rootFolders, state.query.folderId, state.folder) {
        if (state.query.folderId == null) null
        else rootFolders.firstOrNull { it.folderId == state.query.folderId } ?: state.folder
    }
    val currentFolderDisplayName = activeFolderObj?.displayName ?: rootLabel
    val currentFolderTotalCount = state.totalItemCount ?: activeFolderObj?.itemCount ?: state.items.size

    EsvBackdrop(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            val layout = libraryPanelLayout(maxWidth.value, maxHeight.value, LocalDensity.current.fontScale, v.spacingMedium.value)
            val expanded = layout.expanded
            val thumbnailEnabled = libraryThumbnailAdmission(thumbnailsRequested, state.foreground, state.ready,
                state.busy, state.loading, (!expanded && state.selected != null) || state.deletion != null || state.editor != null,
                state.move != null, thumbnailAdmissionReady)
            SideEffect { thumbnails?.updatePage(state.items, enabled = thumbnailEnabled) }
            val transferAvailable = onExport != null && onBatchExport != null && exports?.state?.busy != true

            Row(
                Modifier.widthIn(max = if (expanded) maxWidth else 1_200.dp).fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(if (expanded) v.spacingMedium else 0.dp),
            ) {
                Column(Modifier.weight(1f).fillMaxHeight()) {
                    // Top header bar
                    LibraryHeaderBar(
                        searchOpen = searchOpen,
                        onSearch = {
                            if (searchOpen && state.query.text.isNotEmpty()) runtime.clearSearch(state)
                            searchOpen = !searchOpen
                        },
                        selectEnabled = canEnterMulti && !multi.active,
                        onSelect = { enterMulti() },
                        layoutIcon = if (multi.active) null else if (grid) EsvGlyphs.list else EsvGlyphs.grid,
                        layoutLabel = stringResource(libraryViewAction(grid)),
                        onToggleLayout = ::toggleGrid,
                    ) { dismiss ->
                        for (candidate in LibrarySort.entries) LibraryMenuItem(stringResource(librarySortLabel(candidate)),
                            { dismiss(); runtime.sort(candidate) }, enabled = interactive, checked = candidate == state.query.sort)
                        LibraryMenuItem(stringResource(libraryReverseAction(state.query.direction)), { dismiss(); runtime.reverseSort() }, enabled = interactive)
                        LibraryMenuItem(stringResource(libraryViewAction(grid)), { dismiss(); toggleGrid() },
                            icon = if (grid) EsvGlyphs.list else EsvGlyphs.grid)
                        LibraryMenuItem(stringResource(R.string.flow_libraryscreen_8), { dismiss(); runtime.createFolderAtRoot() },
                            enabled = interactive && state.move == null, icon = EsvGlyphs.plus)
                        LibraryMenuItem(stringResource(R.string.flow_libraryscreen_3), { dismiss(); runtime.refresh(preserveSelection = expanded) },
                            enabled = state.foreground && !state.busy && !state.loading, icon = EsvGlyphs.reload)
                        LibraryMenuItem(stringResource(if (thumbnailsRequested) R.string.lib5_thumbnails_stop else R.string.lib5_thumbnails_load),
                            { dismiss(); thumbnailsDisabledByUser = !thumbnailsDisabledByUser }, enabled = interactive && state.move == null && thumbnails != null,
                            icon = EsvGlyphs.image)
                    }

                    HorizontalDivider(thickness = 1.dp, color = v.colors.border.copy(alpha = 0.16f))

                    // SafeBox-style Folder Pane Visibility Toggle Strip (no narrow/wide/ratio controls)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(v.colors.surface)
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        LibrarySmallChipButton(
                            label = stringResource(if (foldersPaneVisible) R.string.sbox_hide_folders else R.string.sbox_show_folders),
                            accent = !foldersPaneVisible,
                            onClick = {
                                val next = !foldersPaneVisible
                                foldersPaneVisible = next
                                layoutPrefs.edit().putBoolean("lib_folders_pane_visible", next).apply()
                            },
                        )
                        if (!foldersPaneVisible) {
                            EsvText(
                                text = stringResource(R.string.sbox_current_folder_badge, currentFolderDisplayName),
                                style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
                                color = v.colors.muted,
                            )
                        }
                    }

                    HorizontalDivider(thickness = 1.dp, color = v.colors.border.copy(alpha = 0.16f))

                    // Split workspace: Left Folder List + Center Draggable Splitter + Right Video List
                    BoxWithConstraints(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    ) {
                        val density = LocalDensity.current
                        val splitterWidth = 14.dp
                        val availableSplitWidth = (maxWidth - splitterWidth).coerceAtLeast(160.dp)
                        val totalPx = with(density) { availableSplitWidth.toPx().coerceAtLeast(1f) }
                        val leftPaneWidth = availableSplitWidth * splitRatio

                        Row(modifier = Modifier.fillMaxSize()) {
                            if (foldersPaneVisible) {
                                // LEFT PANE: Folder List + Folder CRUD + Folder Pagination
                                Column(
                                    modifier = Modifier
                                        .width(leftPaneWidth)
                                        .fillMaxHeight()
                                        .background(v.colors.surface.copy(alpha = 0.55f)),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        EsvText(
                                            text = stringResource(R.string.sbox_folders_header),
                                            style = v.captionTextStyle.copy(fontWeight = FontWeight.Bold),
                                            maxLines = 1,
                                            modifier = Modifier.weight(1f),
                                        )
                                        val canCreateFolder = interactive && state.move == null
                                        Box(
                                            modifier = Modifier
                                                .size(30.dp)
                                                .clip(CircleShape)
                                                .background(
                                                    v.colors.accent.copy(alpha = if (canCreateFolder) 0.15f else 0.06f),
                                                    CircleShape,
                                                )
                                                .clickable(enabled = canCreateFolder, onClick = runtime::createFolderAtRoot),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                imageVector = EsvGlyphs.plus,
                                                contentDescription = stringResource(R.string.flow_libraryscreen_8),
                                                tint = if (canCreateFolder) v.colors.accent else v.colors.muted,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                    }

                                    if (activeFolderObj != null && state.move == null) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .horizontalScroll(rememberScrollState())
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            LibraryTinyActionPill(
                                                label = stringResource(R.string.sbox_rename),
                                                enabled = interactive,
                                                onClick = { runtime.renameFolderDirect(activeFolderObj) },
                                            )
                                            LibraryTinyActionPill(
                                                label = stringResource(R.string.sbox_delete),
                                                danger = true,
                                                enabled = interactive,
                                                onClick = { runtime.requestDeleteFolderDirect(activeFolderObj) },
                                            )
                                        }
                                    }

                                    HorizontalDivider(thickness = 1.dp, color = v.colors.border.copy(alpha = 0.16f))

                                    LazyColumn(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxWidth(),
                                        contentPadding = PaddingValues(6.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        listItems(
                                            items = pagedFolderEntries,
                                            key = { it.folder?.folderId ?: "__root__" },
                                        ) { entry ->
                                            val targetFolderId = entry.folder?.folderId
                                            val selected = targetFolderId == state.query.folderId
                                            val itemShape = RoundedCornerShape(v.corner)
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(itemShape)
                                                    .background(
                                                        if (selected) v.colors.accent.copy(alpha = 0.16f) else v.colors.surface,
                                                        itemShape,
                                                    )
                                                    .border(v.borderWidth, esvCardBorderColor(selected), itemShape)
                                                    .clickable(enabled = !state.busy) {
                                                        if (state.query.folderId != targetFolderId) {
                                                            runtime.enterFolder(targetFolderId)
                                                        }
                                                    }
                                                    .padding(horizontal = 8.dp, vertical = 9.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Icon(
                                                    imageVector = EsvGlyphs.library,
                                                    contentDescription = null,
                                                    tint = if (selected) v.colors.accent else v.colors.muted,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                                EsvText(
                                                    text = "${entry.name} (${entry.itemCount})",
                                                    style = v.captionTextStyle.copy(
                                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                                    ),
                                                    color = v.colors.text,
                                                    maxLines = 2,
                                                    modifier = Modifier.weight(1f),
                                                )
                                            }
                                        }
                                    }

                                    HorizontalDivider(thickness = 1.dp, color = v.colors.border.copy(alpha = 0.16f))
                                    LibraryFolderCompactPager(
                                        currentPage = clampedFolderPage + 1,
                                        totalPages = folderTotalPages,
                                        pageSize = folderPageSize,
                                        onPageChange = { nextOneBased ->
                                            leftFolderPage = (nextOneBased - 1).coerceIn(0, folderTotalPages - 1)
                                        },
                                        onCyclePageSize = {
                                            val idx = LIB_FOLDER_PAGE_SIZES.indexOf(folderPageSize)
                                            val nextSize = LIB_FOLDER_PAGE_SIZES[(idx + 1) % LIB_FOLDER_PAGE_SIZES.size]
                                            folderPageSize = nextSize
                                            leftFolderPage = 0
                                            layoutPrefs.edit().putInt("lib_folder_page_size", nextSize).apply()
                                        },
                                    )
                                }

                                // CENTER DRAGGABLE SPLITTER
                                Box(
                                    modifier = Modifier
                                        .width(splitterWidth)
                                        .fillMaxHeight()
                                        .background(v.colors.surface)
                                        .pointerInput(totalPx) {
                                            detectHorizontalDragGestures(
                                                onDragEnd = {
                                                    layoutPrefs.edit().putFloat("lib_split_ratio", splitRatio).apply()
                                                },
                                                onHorizontalDrag = { change, dragAmount ->
                                                    change.consume()
                                                    val deltaRatio = dragAmount / totalPx
                                                    splitRatio = (splitRatio + deltaRatio).coerceIn(
                                                        LIB_MIN_SPLIT_RATIO,
                                                        LIB_MAX_SPLIT_RATIO,
                                                    )
                                                },
                                            )
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .width(1.dp)
                                            .fillMaxHeight()
                                            .background(v.colors.border.copy(alpha = 0.35f)),
                                    )
                                    Box(
                                        modifier = Modifier
                                            .width(4.dp)
                                            .height(44.dp)
                                            .clip(CircleShape)
                                            .background(v.colors.accent.copy(alpha = 0.65f), CircleShape),
                                    )
                                }
                            }

                            // RIGHT PANE: Selected Folder Video List + Actions + Pagination
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                                    .background(v.colors.bg),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(v.colors.surface.copy(alpha = 0.4f))
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    EsvText(
                                        text = "$currentFolderDisplayName ($currentFolderTotalCount)",
                                        style = v.captionTextStyle.copy(fontWeight = FontWeight.Bold),
                                        maxLines = 1,
                                    )
                                    if (searchOpen && state.move == null) {
                                        LibraryField(
                                            state.query.text,
                                            runtime::search,
                                            stringResource(R.string.flow_library_search),
                                            enabled = state.foreground && !state.busy,
                                        )
                                        if (state.query.text.isNotEmpty()) {
                                            InputClearButton(
                                                R.string.library_clear_search,
                                                enabled = state.foreground && !state.busy,
                                                onClear = { runtime.clearSearch(state) },
                                            )
                                        }
                                    }
                                }

                                HorizontalDivider(thickness = 1.dp, color = v.colors.border.copy(alpha = 0.16f))

                                val cropState = blackBorderCrop?.state
                                if (cropState != null && (cropState.busy || cropState.notice != null)) {
                                    Column(
                                        Modifier.fillMaxWidth()
                                            .padding(horizontal = v.spacingSmall, vertical = v.spacingExtraSmall)
                                            .clip(RoundedCornerShape(v.cardCorner))
                                            .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
                                            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                                            .padding(v.spacingSmall),
                                        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                                    ) {
                                        if (cropState.busy) {
                                            EsvText(
                                                stringResource(
                                                    R.string.lib_crop_black_progress,
                                                    cropState.currentIndex.coerceAtLeast(1),
                                                    cropState.totalCount.coerceAtLeast(1),
                                                    cropState.currentName,
                                                ),
                                                style = v.captionTextStyle,
                                            )
                                            LinearProgressIndicator(
                                                modifier = Modifier.fillMaxWidth(),
                                                color = v.colors.accent,
                                                trackColor = v.colors.border,
                                            )
                                            EsvSecondaryButton(
                                                stringResource(R.string.lib_crop_black_cancel),
                                                onClick = blackBorderCrop::cancel,
                                            )
                                        } else if (cropState.notice != null) {
                                            EsvText(cropState.notice, style = v.captionTextStyle)
                                            EsvSecondaryButton(
                                                stringResource(R.string.flow_libraryscreen_18),
                                                onClick = blackBorderCrop::dismissNotice,
                                            )
                                        }
                                    }
                                }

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
                                val showHeader = state.folder?.parentId != null ||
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
                                    columns = if (grid) GridCells.Adaptive(if (expanded) 180.dp else if (phoneCompactGrid) 104.dp else 140.dp) else GridCells.Fixed(1),
                                    modifier = Modifier.weight(1f).fillMaxHeight(),
                                    contentPadding = PaddingValues(6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (showHeader) item(key = "header", span = { GridItemSpan(maxLineSpan) }) {
                                        Column(verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                                            if (state.folder?.parentId != null) {
                                                LibraryLocationRow(state, interactive, onUp = runtime::up, onRoot = { runtime.enterFolder(null) })
                                            }
                                            if (thumbnailAdmissionFenced) EsvText(stringResource(R.string.flow_libraryscreen_6), style = v.captionTextStyle, color = v.colors.error)
                                            else if (thumbnailsRequested && state.foreground && !thumbnailAdmissionReady) EsvText(stringResource(R.string.flow_libraryscreen_7), style = v.captionTextStyle, color = v.colors.muted)
                                            if (thumbnails == null) EsvText(stringResource(R.string.thumbnail_module_unavailable), style = v.captionTextStyle, color = v.colors.muted)
                                            if (urgentExport) exports?.let { LibraryExportStatus(it, state.foreground) { exportRecoveryIsCurrent(it) } }
                                            state.move?.let { move -> LibraryMovePanel(runtime, move, interactive) }
                                            if (state.busy) EsvText(stringResource(R.string.flow_libraryscreen_15), color = v.colors.muted)
                                            else if (state.loading && state.items.isEmpty()) EsvText(stringResource(R.string.flow_libraryscreen_16), color = v.colors.muted)
                                            else if (!state.ready && state.items.isEmpty()) EsvText(stringResource(R.string.flow_libraryscreen_17), color = v.colors.muted)
                                            state.notice?.let {
                                                EsvText(it, style = v.captionTextStyle)
                                                EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_18), runtime::dismissNotice)
                                            }
                                            LibraryBatchMoveResults(state)
                                        }
                                    }

                                    if (state.query.text.isNotEmpty()) {
                                        item(key = "search_header", span = { GridItemSpan(maxLineSpan) }) {
                                            EsvText(
                                                stringResource(R.string.lib5_search_results),
                                                style = esvSubheadingStyle(),
                                                color = v.colors.text,
                                            )
                                        }
                                    }

                                    if (state.ready && !state.loading && state.items.isEmpty()) {
                                        item(key = "empty_media", span = { GridItemSpan(maxLineSpan) }) {
                                            LibraryEmptyStateCard(stringResource(if (state.query.text.isEmpty()) R.string.lib5_empty_folder else R.string.flow_library_no_match))
                                        }
                                    }

                                    items(state.items, key = { "media:${it.itemId}" }) { media ->
                                        val selectable = media.lifecycle == MediaLifecycle.READY
                                        val sizeAndResolution = stringResource(R.string.lib5_detail_meta, libraryBytes(media.sizeBytes), resolutionLabel(media))
                                        val activeDateFormat = LocalEsvDateFormat.current
                                        val savedTime = if (activeDateFormat == AppDateFormat.SYSTEM) {
                                            libraryDate(media, LocalConfiguration.current.locales[0])
                                        } else {
                                            formatEsvDateTime(media.createdAtMillis, activeDateFormat, LocalConfiguration.current.locales[0])
                                        }
                                        val checked = currentMulti.contains(media)
                                        val enabled = if (multi.active) libraryMultiSelectionInteractive(multi, state) && selectable else interactive
                                        val onClick: () -> Unit = {
                                            if (multi.active) {
                                                if (libraryMultiSelectionInteractive(multi, runtime.state)) multi = multi.toggle(media, runtime.state.items)
                                            } else runtime.takeItemReadRef(media)?.let(onPreview)
                                        }
                                        val onLongClick = if (multi.active || !selectable) null else ({ enterMulti(media) })
                                        if (grid) {
                                            LibraryMediaTile(media.displayName, durationLabel(media.durationMillis), sizeAndResolution, savedTime,
                                                multi = multi.active, checked = checked, enabled = enabled,
                                                incomplete = media.isIncomplete,
                                                onClick = onClick, onLongClick = onLongClick,
                                                thumbnail = { modifier ->
                                                    if (thumbnails != null && thumbnailsRequested) LibraryThumbnail(media, thumbnails, modifier,
                                                        visible = thumbnailEnabled && media.itemId in visibleThumbnailIds)
                                                    else LibraryThumbnailPlaceholder(modifier)
                                                })
                                        } else {
                                            LibraryMediaListRow(media.displayName, durationLabel(media.durationMillis), sizeAndResolution, savedTime,
                                                multi = multi.active, checked = checked, enabled = enabled,
                                                incomplete = media.isIncomplete,
                                                onMore = if (!multi.active && selectable) ({ runtime.select(media) }) else null,
                                                onClick = onClick, onLongClick = onLongClick,
                                                thumbnail = { modifier ->
                                                    if (thumbnails != null && thumbnailsRequested) LibraryThumbnail(media, thumbnails, modifier,
                                                        visible = thumbnailEnabled && media.itemId in visibleThumbnailIds, compact = true)
                                                    else LibraryThumbnailPlaceholder(modifier, compact = true)
                                                })
                                        }
                                    }

                                    if (footerExpanded) {
                                        item(key = "footer_actions", span = { GridItemSpan(maxLineSpan) }) {
                                            Column(
                                                Modifier.fillMaxWidth().padding(top = v.spacingSmall),
                                                verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
                                            ) {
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

                                if (multi.active) {
                                    LibrarySelectionBar(
                                        currentMulti.count,
                                        libraryMultiSelectionInteractive(multi, state),
                                        transferAvailable,
                                        onMove = {
                                            if (libraryMultiSelectionInteractive(multi, runtime.state) &&
                                                runtime.startMoveBatch(multi.references.toList())
                                            ) multi = LibraryMultiSelection.inactive()
                                        },
                                        onExport = {
                                            if (multi.count > 1) batchAction()
                                            else if (onExport != null) selectedAction { selection -> runtime.takeSelectedReadRef(selection)?.let { onExport(it, null) } }
                                        },
                                        onDelete = {
                                            if (libraryMultiSelectionInteractive(multi, runtime.state) &&
                                                runtime.requestDeleteBatch(multi.references.toList())
                                            ) multi = LibraryMultiSelection.inactive()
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
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                                        onTrimBlackBorders = if (blackBorderCrop == null) null else ({
                                            if (libraryMultiSelectionInteractive(multi, runtime.state) && !blackBorderCrop.state.busy) {
                                                val byRef = runtime.state.items
                                                    .filter { it.lifecycle == MediaLifecycle.READY }
                                                    .associateBy { it.readRef() }
                                                val targets = currentMulti.references.mapNotNull { ref ->
                                                    byRef[ref]?.let { item -> BlackBorderCropItemTarget(ref = ref, displayName = item.displayName) }
                                                }
                                                if (targets.isNotEmpty() && blackBorderCrop.startBatch(targets, blackBorderCropSaveMode, context)) {
                                                    multi = LibraryMultiSelection.inactive()
                                                }
                                            }
                                        }),
                                        trimBlackBordersEnabled = blackBorderCrop != null && !blackBorderCrop.state.busy && videoCropTrim?.session == null,
                                        onCropVideo = if (videoCropTrim == null) null else ({
                                            val singleItem = librarySingleMultiAction(multi, runtime.state)
                                            if (singleItem != null && videoCropTrim.session == null && blackBorderCrop?.state?.busy != true) {
                                                if (videoCropTrim.openSession(singleItem.readRef(), singleItem.displayName)) {
                                                    multi = LibraryMultiSelection.inactive()
                                                }
                                            }
                                        }),
                                        cropVideoEnabled = videoCropTrim != null && videoCropTrim.session == null && blackBorderCrop?.state?.busy != true,
                                    )
                                }

                                HorizontalDivider(thickness = 1.dp, color = v.colors.border.copy(alpha = 0.16f))
                                BoxWithConstraints(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(v.colors.surface)
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                ) {
                                    val pageSize = state.query.pageSize.coerceAtLeast(1)
                                    val currentPage = (state.query.cursor?.offset ?: 0) / pageSize
                                    val totalPages = state.totalItemCount?.let { count ->
                                        if (count <= 0) 1 else ((count - 1) / pageSize) + 1
                                    } ?: (currentPage + 1 + if (state.nextCursor != null) 1 else 0)
                                    if (maxWidth < 310.dp) {
                                        LibraryFolderCompactPager(
                                            currentPage = currentPage + 1,
                                            totalPages = totalPages,
                                            pageSize = pageSize,
                                            onPageChange = { nextOneBased ->
                                                if (interactive) {
                                                    val targetZero = nextOneBased - 1
                                                    when {
                                                        targetZero == currentPage - 1 -> runtime.previousPage()
                                                        targetZero == currentPage + 1 -> runtime.nextPage()
                                                        else -> runtime.goToPage(targetZero)
                                                    }
                                                }
                                            },
                                            onCyclePageSize = {
                                                if (interactive) {
                                                    val choices = com.easysavevideo.app.ui.ESV_PAGER_PAGE_SIZE_CHOICES
                                                    val idx = choices.indexOf(pageSize)
                                                    val nextSize = choices[(idx + 1) % choices.size]
                                                    layoutPrefs.edit().putInt("library_page_size", nextSize).apply()
                                                    runtime.setPageSize(nextSize)
                                                }
                                            },
                                        )
                                    } else {
                                        com.easysavevideo.app.ui.EsvPaginationBar(
                                            currentPage = currentPage,
                                            totalPages = totalPages,
                                            pageSize = pageSize,
                                            enabled = interactive,
                                            prevEnabled = interactive && state.query.cursor != null,
                                            nextEnabled = interactive && state.nextCursor != null,
                                            onPrevious = runtime::previousPage,
                                            onNext = runtime::nextPage,
                                            onSelectPage = runtime::goToPage,
                                            pageSizeChoices = com.easysavevideo.app.ui.ESV_PAGER_PAGE_SIZE_CHOICES,
                                            onSelectPageSize = { size ->
                                                layoutPrefs.edit().putInt("library_page_size", size).apply()
                                                runtime.setPageSize(size)
                                            },
                                            prevDescription = stringResource(R.string.flow_libraryscreen_29),
                                            nextDescription = stringResource(R.string.flow_libraryscreen_30),
                                            summaryDescription = stringResource(R.string.lib5_page, currentPage + 1, pageSize),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (videoCropTrim?.session != null) {
                    VideoCropTrimScreen(
                        runtime = videoCropTrim,
                        saveMode = blackBorderCropSaveMode,
                    )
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
private fun LibrarySmallChipButton(
    label: String,
    accent: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.corner)
    val bg = when {
        !enabled -> v.colors.elevated.copy(alpha = 0.45f)
        accent -> v.colors.accent
        else -> v.colors.elevated
    }
    val fg = when {
        !enabled -> v.colors.muted
        accent -> v.colors.onAccent
        else -> v.colors.text
    }
    Box(
        modifier = Modifier
            .heightIn(min = 32.dp)
            .clip(shape)
            .background(bg, shape)
            .border(v.borderWidth, esvCardBorderColor(accent && enabled), shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = v.captionTextStyle.copy(color = fg, fontWeight = FontWeight.SemiBold),
            maxLines = 1,
        )
    }
}

@Composable
private fun LibraryTinyActionPill(
    label: String,
    danger: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.corner)
    val fg = when {
        !enabled -> v.colors.muted
        danger -> v.colors.error
        else -> v.colors.text
    }
    Box(
        modifier = Modifier
            .clip(shape)
            .background(v.colors.elevated, shape)
            .border(v.borderWidth, if (danger && enabled) v.colors.error.copy(alpha = 0.4f) else esvCardBorderColor(), shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = v.captionTextStyle.copy(color = fg, fontWeight = FontWeight.Medium),
            maxLines = 1,
        )
    }
}

@Composable
private fun LibraryFolderCompactPager(
    currentPage: Int,
    totalPages: Int,
    pageSize: Int,
    onPageChange: (Int) -> Unit,
    onCyclePageSize: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(v.colors.surface)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        LibraryTinyActionPill(
            label = "<",
            enabled = currentPage > 1,
            onClick = { onPageChange(currentPage - 1) },
        )
        EsvText(
            text = stringResource(R.string.sbox_page_compact, currentPage, totalPages),
            style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
            color = v.colors.text,
        )
        LibraryTinyActionPill(
            label = ">",
            enabled = currentPage < totalPages,
            onClick = { onPageChange(currentPage + 1) },
        )
        LibraryTinyActionPill(
            label = stringResource(R.string.sbox_page_size_item, pageSize),
            onClick = onCyclePageSize,
        )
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
        if (state.query.folderId != null) {
            LibraryActionRow(
                icon = EsvGlyphs.library,
                label = stringResource(R.string.sbox_root_folder),
                onClick = { runtime.enterFolder(null) },
                enabled = interactive,
            )
        }
        state.folders.take(AndroidLibraryRuntime.FOLDER_PAGE_SIZE).forEach { folder ->
            if (!(move.target is LibrarySelection.Folder && move.target.id == folder.folderId)) {
                LibraryActionRow(
                    icon = EsvGlyphs.library,
                    label = folder.displayName,
                    onClick = { runtime.enterFolder(folder.folderId) },
                    enabled = interactive,
                )
            }
        }
        EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_8), runtime::createFolder,
            modifier = Modifier.fillMaxWidth(), enabled = interactive)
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

/** PPT 20 detail: preview, name and facts, then management, then export (without system share). */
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
                val editorNotice = when (editorInitialization) {
                    EditorInitializationStatus.INITIALIZING -> R.string.editor_initializing
                    EditorInitializationStatus.STORAGE_UNAVAILABLE -> R.string.editor_storage_unavailable
                    EditorInitializationStatus.RUNTIME_UNAVAILABLE -> R.string.editor_runtime_unavailable
                    EditorInitializationStatus.READY -> null
                }
                editorNotice?.let { EsvText(stringResource(it), style = v.captionTextStyle, color = v.colors.muted) }
                initializationDiagnosticText(BuildConfig.DEBUG, editorDiagnostic)?.let {
                    EsvText(it, style = v.captionTextStyle, color = v.colors.muted)
                }
            }
            LibraryActionGroup(stringResource(R.string.lib5_export_heading)) {
                for ((destination, icon, label) in listOf(
                    Triple(LibraryExportDestination.GALLERY, EsvGlyphs.image, R.string.lib5_export_gallery),
                    Triple(LibraryExportDestination.FILES, EsvGlyphs.file, R.string.lib5_export_files),
                    Triple(LibraryExportDestination.SAFEBOX, EsvGlyphs.lock, R.string.sbox_lib_export_safebox),
                )) {
                    LibraryActionRow(icon, stringResource(label), {
                        if (onExport == null) runtime.unavailableExport()
                        else runtime.takeSelectedReadRef(selection)?.let { onExport(it, destination) }
                    }, enabled = onExport != null)
                }
                if (onExport == null) {
                    LibraryCopyNotice(stringResource(R.string.flow_libraryscreen_38))
                }
            }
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
    val onCancel: () -> Unit = {
        if (editor.target is LibrarySelection.Folder) {
            if (!runtime.state.busy) runtime.dismissSelection()
        } else {
            runtime.cancelEditor()
        }
    }
    LibraryDialog(onCancel) {
        EsvText(stringResource(if (editor.target == null) R.string.lib5_name_new_folder else R.string.lib5_name_rename), style = v.titleTextStyle)
        LibraryField(editor.name, runtime::editName, stringResource(R.string.lib5_name_label), enabled = !runtime.state.busy)
        EsvText(stringResource(R.string.flow_libraryscreen_44), style = v.captionTextStyle, color = v.colors.muted)
        libraryNameError(editor.name)?.let { EsvText(stringResource(it.resource), style = v.captionTextStyle, color = v.colors.error) }
        EsvButton(stringResource(R.string.flow_libraryscreen_45), runtime::submitName, enabled = libraryNameError(editor.name) == null && !runtime.state.busy, modifier = Modifier.fillMaxWidth())
        EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_46), onCancel, modifier = Modifier.fillMaxWidth())
        runtime.state.notice?.let { EsvText(it, style = v.captionTextStyle) }
    }
}

@Composable
private fun DeleteDialog(runtime: AndroidLibraryRuntime, confirmation: LibraryDeleteSelection) {
    val v = LocalEsvVisuals.current
    val target = confirmation.target
    val onCancel: () -> Unit = {
        if (target is LibrarySelection.Folder) {
            if (!runtime.state.busy) runtime.dismissSelection()
        } else {
            runtime.cancelDelete()
        }
    }
    LibraryDialog(onCancel) {
        EsvText(stringResource(if (target is LibrarySelection.Media) R.string.lib5_delete_media_title else R.string.lib5_delete_folder_title), style = v.titleTextStyle)
        EsvText(target.name)
        EsvText(stringResource(R.string.lib5_delete_identity, target.id, target.revision), style = v.captionTextStyle, color = v.colors.muted)
        if (target is LibrarySelection.Media) {
            EsvText(stringResource(R.string.flow_libraryscreen_48), color = v.colors.error)
            EsvText(stringResource(R.string.flow_libraryscreen_49), style = v.captionTextStyle, color = v.colors.muted)
        } else EsvText(stringResource(R.string.flow_libraryscreen_50), style = v.captionTextStyle)
        EsvDestructiveButton(stringResource(R.string.flow_libraryscreen_51), { runtime.confirmDelete(confirmation) }, modifier = Modifier.fillMaxWidth(), enabled = !runtime.state.busy)
        EsvSecondaryButton(stringResource(R.string.flow_libraryscreen_52), onCancel, modifier = Modifier.fillMaxWidth())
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

@Composable private fun durationLabel(millis: Long?) = libraryDuration(millis, stringResource(R.string.finite_duration_unknown))
@Composable private fun resolutionLabel(media: MediaItem) = libraryResolution(media, stringResource(R.string.finite_resolution_unknown))
@Composable private fun dateLabel(media: MediaItem): String {
    val activeDateFormat = LocalEsvDateFormat.current
    val formatted = if (activeDateFormat == AppDateFormat.SYSTEM) {
        libraryDate(media, LocalConfiguration.current.locales[0])
    } else {
        formatEsvDateTime(media.createdAtMillis, activeDateFormat, LocalConfiguration.current.locales[0])
    }
    return stringResource(
        if (media.dateKind == MediaDateKind.IMPORTED) R.string.finite_imported_at else R.string.finite_saved_at,
        formatted,
    )
}
internal fun libraryDuration(millis: Long?, unknownLabel: String): String {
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
internal fun libraryResolution(media: MediaItem, unknownLabel: String): String = if (media.width == null) unknownLabel else "${media.width} × ${media.height}"
internal fun libraryDate(media: MediaItem, locale: Locale): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(Date(media.createdAtMillis))
