package com.easysavevideo.app.safebox

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.MediaItem as ExoMediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.easysavevideo.app.R
import com.easysavevideo.app.library.LibraryThumbnailPlaceholder
import com.easysavevideo.app.save.PreviewSeekPolicy
import com.easysavevideo.app.theme.EsvButton
import com.easysavevideo.app.theme.EsvText
import com.easysavevideo.app.theme.LocalEsvVisuals
import com.easysavevideo.app.theme.esvCardBorderColor
import com.easysavevideo.app.theme.esvCompactBodyStyle
import com.easysavevideo.app.theme.esvDurationPillBg
import com.easysavevideo.app.theme.esvDurationPillFg
import com.easysavevideo.app.ui.EsvGlyphs
import com.easysavevideo.app.ui.shell.EsvDialog
import com.easysavevideo.library.LibraryQuery
import com.easysavevideo.library.LibraryRepository
import com.easysavevideo.library.MediaItem
import com.easysavevideo.library.MediaLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private sealed interface SafeBoxModal {
    data object NewFolder : SafeBoxModal
    data class RenameFolder(val folder: SafeBoxFolderItem) : SafeBoxModal
    data class DeleteFolder(val folder: SafeBoxFolderItem) : SafeBoxModal
    data object ImportMenu : SafeBoxModal
    data object NewTextFile : SafeBoxModal
    data class FileActions(val file: SafeBoxFileItem) : SafeBoxModal
    data class RenameFile(val file: SafeBoxFileItem) : SafeBoxModal
    data class MoveFiles(val itemIds: List<String>) : SafeBoxModal
    data class DeleteFiles(val itemIds: List<String>) : SafeBoxModal
    data class ExportFiles(val itemIds: List<String>) : SafeBoxModal
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SafeBoxScreen(
    runtime: AndroidSafeBoxRuntime,
    libraryItems: List<MediaItem>,
    libraryRepository: LibraryRepository?,
    onOpenSettings: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val context = LocalContext.current
    val rootLabel = stringResource(R.string.sbox_root_folder)
    val state = runtime.state

    val prefs = remember(context) {
        context.applicationContext.getSharedPreferences("safebox_ui_prefs", Context.MODE_PRIVATE)
    }
    var splitRatio by remember {
        mutableFloatStateOf(
            prefs.getFloat("split_ratio", SafeBoxPolicy.DEFAULT_SPLIT_RATIO)
                .coerceIn(SafeBoxPolicy.MIN_SPLIT_RATIO, SafeBoxPolicy.MAX_SPLIT_RATIO),
        )
    }
    var foldersPaneVisible by remember {
        mutableStateOf(prefs.getBoolean("folders_pane_visible", true))
    }

    var multiSelectMode by remember(state.phase, state.selectedFolderId) { mutableStateOf(false) }
    var selectedFileIds by remember(state.phase, state.selectedFolderId) { mutableStateOf(emptySet<String>()) }
    var activeModal by remember(state.phase) { mutableStateOf<SafeBoxModal?>(null) }
    var pendingTreeExportIds by remember { mutableStateOf<List<String>>(emptyList()) }
    var pendingSingleCreateId by remember { mutableStateOf<String?>(null) }
    var activeToast by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(state.pendingToast) {
        val next = runtime.consumeToast() ?: return@LaunchedEffect
        activeToast = next
        delay(2_600L)
        if (activeToast == next) activeToast = null
    }

    LaunchedEffect(state.pendingExportRequestId) {
        val exportId = runtime.consumeExportRequest() ?: return@LaunchedEffect
        activeModal = SafeBoxModal.ExportFiles(listOf(exportId))
    }

    val openMultipleDocumentsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris: List<Uri> ->
        runtime.systemPickerInFlight = false
        if (uris.isNotEmpty()) {
            runtime.importExternalUris(uris, rootLabel, context)
        }
    }

    val openDocumentTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri: Uri? ->
        runtime.systemPickerInFlight = false
        val ids = pendingTreeExportIds
        pendingTreeExportIds = emptyList()
        if (treeUri != null && ids.isNotEmpty()) {
            runtime.exportFilesToTreeUri(ids, treeUri, context)
            multiSelectMode = false
            selectedFileIds = emptySet()
        }
    }

    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*"),
    ) { destUri: Uri? ->
        runtime.systemPickerInFlight = false
        val itemId = pendingSingleCreateId
        pendingSingleCreateId = null
        if (destUri != null && itemId != null) {
            runtime.exportSingleFileToUri(itemId, destUri, context)
            multiSelectMode = false
            selectedFileIds = emptySet()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(v.colors.bg)
            .statusBarsPadding(),
    ) {
        // Top Header Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (state.phase == SafeBoxAuthPhase.UNLOCKED) EsvGlyphs.unlock else EsvGlyphs.lock,
                contentDescription = null,
                tint = v.colors.accent,
                modifier = Modifier.size(22.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                EsvText(
                    text = stringResource(R.string.sbox_title),
                    style = v.sectionTextStyle.copy(fontWeight = FontWeight.Bold),
                    maxLines = 1,
                )
                if (state.phase == SafeBoxAuthPhase.UNLOCKED) {
                    EsvText(
                        text = stringResource(
                            R.string.sbox_remaining_time,
                            SafeBoxPolicy.formatRemainingMillis(state.autoLockRemainingMs),
                        ),
                        style = v.captionTextStyle,
                        color = v.colors.muted,
                        maxLines = 1,
                    )
                }
            }

            if (state.phase == SafeBoxAuthPhase.UNLOCKED) {
                SmallChipButton(
                    label = stringResource(R.string.sbox_lock_now),
                    accent = false,
                    onClick = runtime::lockNow,
                )
            }

            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier.size(40.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = stringResource(R.string.ui_settings),
                    tint = v.colors.text,
                )
            }
        }

        if (state.busy) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = v.colors.accent,
                trackColor = v.colors.border.copy(alpha = 0.2f),
            )
        } else {
            HorizontalDivider(thickness = 1.dp, color = v.colors.border.copy(alpha = 0.2f))
        }

        if (state.pendingRootExportCount > 0 && state.phase != SafeBoxAuthPhase.UNLOCKED) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .background(v.colors.accent.copy(alpha = 0.14f), RoundedCornerShape(v.corner))
                    .border(v.borderWidth, v.colors.accent.copy(alpha = 0.45f), RoundedCornerShape(v.corner))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                EsvText(
                    text = stringResource(R.string.sbox_pending_root_export_banner, state.pendingRootExportCount),
                    style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
                    color = v.colors.text,
                )
            }
        }

        activeToast?.let { toastMsg ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .background(v.colors.accent.copy(alpha = 0.14f), RoundedCornerShape(v.corner))
                    .border(v.borderWidth, v.colors.accent.copy(alpha = 0.45f), RoundedCornerShape(v.corner))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                EsvText(
                    text = toastMsg,
                    style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
                    color = v.colors.text,
                )
            }
        }

        when (state.phase) {
            SafeBoxAuthPhase.LOADING -> {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    EsvText(text = stringResource(R.string.sbox_busy_working), color = v.colors.muted)
                }
            }

            SafeBoxAuthPhase.SETUP_REQUIRED -> {
                SafeBoxSetupPasswordCard(
                    busy = state.busy,
                    errorRes = state.authErrorRes,
                    onClearError = runtime::clearAuthError,
                    onSubmit = { pwd, confirm -> runtime.setupPassword(pwd, confirm, rootLabel) },
                )
            }

            SafeBoxAuthPhase.LOCKED -> {
                SafeBoxUnlockCard(
                    busy = state.busy,
                    errorRes = state.authErrorRes,
                    onClearError = runtime::clearAuthError,
                    onSubmit = { pwd -> runtime.unlock(pwd, rootLabel) },
                )
            }

            SafeBoxAuthPhase.UNLOCKED -> {
                val selectedFolderObj = state.allFolders.firstOrNull { it.folderId == state.selectedFolderId }
                // Folder Pane Visibility Toggle Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(v.colors.surface)
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SmallChipButton(
                        label = stringResource(if (foldersPaneVisible) R.string.sbox_hide_folders else R.string.sbox_show_folders),
                        accent = !foldersPaneVisible,
                        onClick = {
                            val next = !foldersPaneVisible
                            foldersPaneVisible = next
                            prefs.edit().putBoolean("folders_pane_visible", next).apply()
                        },
                    )
                    if (!foldersPaneVisible) {
                        EsvText(
                            text = stringResource(R.string.sbox_current_folder_badge, selectedFolderObj?.name ?: rootLabel),
                            style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
                            color = v.colors.muted,
                        )
                    }
                }
                HorizontalDivider(thickness = 1.dp, color = v.colors.border.copy(alpha = 0.16f))

                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    val density = LocalDensity.current
                    val splitterWidth = 14.dp
                    val availableWidth = (maxWidth - splitterWidth).coerceAtLeast(160.dp)
                    val totalPx = with(density) { availableWidth.toPx().coerceAtLeast(1f) }
                    val leftPaneWidth = availableWidth * splitRatio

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
                                Box(
                                    modifier = Modifier
                                        .size(30.dp)
                                        .clip(CircleShape)
                                        .background(v.colors.accent.copy(alpha = 0.15f), CircleShape)
                                        .clickable { activeModal = SafeBoxModal.NewFolder },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = EsvGlyphs.plus,
                                        contentDescription = stringResource(R.string.sbox_new_folder),
                                        tint = v.colors.accent,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }

                            if (selectedFolderObj != null && selectedFolderObj.folderId != null) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    TinyActionPill(
                                        label = stringResource(R.string.sbox_rename),
                                        onClick = { activeModal = SafeBoxModal.RenameFolder(selectedFolderObj) },
                                    )
                                    TinyActionPill(
                                        label = stringResource(R.string.sbox_delete),
                                        danger = true,
                                        onClick = { activeModal = SafeBoxModal.DeleteFolder(selectedFolderObj) },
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
                                items(
                                    items = state.pagedFolders,
                                    key = { it.folderId ?: "__root__" },
                                ) { folder ->
                                    val selected = folder.folderId == state.selectedFolderId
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
                                            .clickable {
                                                runtime.selectFolder(folder.folderId, rootLabel)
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
                                            text = "${folder.name} (${folder.fileCount})",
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
                            CompactPaginationBar(
                                currentPage = state.folderPage,
                                totalPages = state.folderTotalPages,
                                pageSize = state.folderPageSize,
                                onPageChange = runtime::setFolderPage,
                                onCyclePageSize = {
                                    val idx = SafeBoxPolicy.PAGE_SIZE_OPTIONS.indexOf(state.folderPageSize)
                                    val nextSize = SafeBoxPolicy.PAGE_SIZE_OPTIONS[(idx + 1) % SafeBoxPolicy.PAGE_SIZE_OPTIONS.size]
                                    runtime.setFolderPageSize(nextSize)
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
                                            prefs.edit().putFloat("split_ratio", splitRatio).apply()
                                        },
                                        onHorizontalDrag = { change, dragAmount ->
                                            change.consume()
                                            val deltaRatio = dragAmount / totalPx
                                            splitRatio = (splitRatio + deltaRatio).coerceIn(
                                                SafeBoxPolicy.MIN_SPLIT_RATIO,
                                                SafeBoxPolicy.MAX_SPLIT_RATIO,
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

                        // RIGHT PANE: Selected Folder File List + Actions + File Pagination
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
                                    text = "${selectedFolderObj?.name ?: rootLabel} (${state.allFilesInFolder.size})",
                                    style = v.captionTextStyle.copy(fontWeight = FontWeight.Bold),
                                    maxLines = 1,
                                )

                                if (!multiSelectMode) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        SmallChipButton(
                                            label = stringResource(R.string.sbox_import),
                                            accent = true,
                                            onClick = { activeModal = SafeBoxModal.ImportMenu },
                                        )
                                        SmallChipButton(
                                            label = stringResource(R.string.sbox_new_text),
                                            accent = false,
                                            onClick = { activeModal = SafeBoxModal.NewTextFile },
                                        )
                                        if (state.allFilesInFolder.isNotEmpty()) {
                                            SmallChipButton(
                                                label = stringResource(R.string.sbox_multi_select),
                                                accent = false,
                                                onClick = {
                                                    multiSelectMode = true
                                                    selectedFileIds = emptySet()
                                                },
                                            )
                                        }
                                    }
                                } else {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        EsvText(
                                            text = stringResource(R.string.sbox_selected_count, selectedFileIds.size),
                                            style = v.captionTextStyle.copy(fontWeight = FontWeight.Bold),
                                            color = v.colors.accent,
                                        )
                                        SmallChipButton(
                                            label = stringResource(R.string.sbox_select_page),
                                            accent = false,
                                            onClick = {
                                                val pageIds = state.pagedFiles.map { it.itemId }.toSet()
                                                selectedFileIds = if (pageIds.all { it in selectedFileIds }) {
                                                    selectedFileIds - pageIds
                                                } else {
                                                    selectedFileIds + pageIds
                                                }
                                            },
                                        )
                                        SmallChipButton(
                                            label = stringResource(R.string.sbox_cancel),
                                            accent = false,
                                            onClick = {
                                                multiSelectMode = false
                                                selectedFileIds = emptySet()
                                            },
                                        )
                                    }
                                    if (selectedFileIds.isNotEmpty()) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            SmallChipButton(
                                                label = stringResource(R.string.sbox_move_to_folder),
                                                accent = true,
                                                onClick = { activeModal = SafeBoxModal.MoveFiles(selectedFileIds.toList()) },
                                            )
                                            SmallChipButton(
                                                label = stringResource(R.string.sbox_export),
                                                accent = false,
                                                onClick = { activeModal = SafeBoxModal.ExportFiles(selectedFileIds.toList()) },
                                            )
                                            if (selectedFileIds.size == 1) {
                                                val single = state.allFilesInFolder.firstOrNull { it.itemId in selectedFileIds }
                                                if (single != null) {
                                                    SmallChipButton(
                                                        label = stringResource(R.string.sbox_rename),
                                                        accent = false,
                                                        onClick = { activeModal = SafeBoxModal.RenameFile(single) },
                                                    )
                                                }
                                            }
                                            SmallChipButton(
                                                label = stringResource(R.string.sbox_delete),
                                                accent = false,
                                                danger = true,
                                                onClick = { activeModal = SafeBoxModal.DeleteFiles(selectedFileIds.toList()) },
                                            )
                                        }
                                    }
                                }
                            }

                            HorizontalDivider(thickness = 1.dp, color = v.colors.border.copy(alpha = 0.16f))

                            if (state.pagedFiles.isEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth()
                                        .padding(16.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    EsvText(
                                        text = stringResource(R.string.sbox_empty_files),
                                        style = v.captionTextStyle,
                                        color = v.colors.muted,
                                    )
                                }
                            } else {
                                LazyColumn(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth(),
                                    contentPadding = PaddingValues(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    items(
                                        items = state.pagedFiles,
                                        key = { it.itemId },
                                    ) { file ->
                                        val isChecked = file.itemId in selectedFileIds
                                        val rowShape = RoundedCornerShape(v.cardCorner)
                                        val isVideoItem = file.category == SafeBoxFileCategory.VIDEO
                                        var videoThumb by remember(file.itemId) {
                                            mutableStateOf(runtime.peekCachedVideoThumbnail(file.itemId))
                                        }
                                        if (isVideoItem && videoThumb == null) {
                                            LaunchedEffect(file.itemId) {
                                                runtime.loadVideoThumbnail(file, rootLabel) { loaded ->
                                                    if (loaded != null) videoThumb = loaded
                                                }
                                            }
                                        }
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(rowShape)
                                                .background(
                                                    if (isChecked) v.colors.accent.copy(alpha = 0.12f) else v.colors.surface,
                                                    rowShape,
                                                )
                                                .border(
                                                    if (isChecked) 2.dp else v.borderWidth,
                                                    if (isChecked) v.colors.accent else esvCardBorderColor(),
                                                    rowShape,
                                                )
                                                .combinedClickable(
                                                    onClick = {
                                                        if (multiSelectMode) {
                                                            selectedFileIds = if (isChecked) {
                                                                selectedFileIds - file.itemId
                                                            } else {
                                                                selectedFileIds + file.itemId
                                                            }
                                                        } else if (file.category != SafeBoxFileCategory.OTHER) {
                                                            runtime.openFileViewer(file)
                                                        } else {
                                                            activeModal = SafeBoxModal.FileActions(file)
                                                        }
                                                    },
                                                    onLongClick = {
                                                        multiSelectMode = true
                                                        selectedFileIds = selectedFileIds + file.itemId
                                                    },
                                                )
                                                .padding(horizontal = 8.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            if (isVideoItem) {
                                                val thumbShape = RoundedCornerShape(v.corner)
                                                val durationStyle = v.captionTextStyle.copy(
                                                    fontSize = v.captionTextStyle.fontSize * 0.78f,
                                                    lineHeight = v.captionTextStyle.lineHeight * 0.78f,
                                                )
                                                Box(
                                                    modifier = Modifier
                                                        .width(if (foldersPaneVisible) 92.dp else 108.dp)
                                                        .aspectRatio(16f / 9f)
                                                        .clip(thumbShape)
                                                        .background(v.colors.elevated, thumbShape)
                                                        .border(v.borderWidth, v.colors.border.copy(alpha = 0.14f), thumbShape),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    val bmp = videoThumb
                                                    if (bmp != null) {
                                                        Image(
                                                            bitmap = bmp,
                                                            contentDescription = null,
                                                            contentScale = ContentScale.Crop,
                                                            modifier = Modifier.fillMaxSize(),
                                                        )
                                                    } else {
                                                        LibraryThumbnailPlaceholder(
                                                            modifier = Modifier.fillMaxSize(),
                                                            compact = true,
                                                        )
                                                    }
                                                    Box(
                                                        modifier = Modifier
                                                            .align(Alignment.BottomEnd)
                                                            .padding(3.dp)
                                                            .background(esvDurationPillBg(), RoundedCornerShape(v.corner))
                                                            .padding(horizontal = 4.dp, vertical = 1.dp),
                                                    ) {
                                                        EsvText(
                                                            text = PreviewSeekPolicy.formatTimestamp(file.durationMs),
                                                            style = durationStyle,
                                                            color = esvDurationPillFg(),
                                                            maxLines = 1,
                                                        )
                                                    }
                                                }
                                            } else if (multiSelectMode) {
                                                Checkbox(
                                                    checked = isChecked,
                                                    onCheckedChange = null,
                                                    modifier = Modifier.size(20.dp),
                                                )
                                            } else {
                                                val glyph = when (file.category) {
                                                    SafeBoxFileCategory.TEXT -> EsvGlyphs.edit
                                                    SafeBoxFileCategory.DOCX -> EsvGlyphs.file
                                                    SafeBoxFileCategory.VIDEO -> EsvGlyphs.play
                                                    SafeBoxFileCategory.IMAGE -> EsvGlyphs.image
                                                    SafeBoxFileCategory.OTHER -> EsvGlyphs.file
                                                }
                                                Box(
                                                    modifier = Modifier
                                                        .size(30.dp)
                                                        .background(v.colors.accent.copy(alpha = 0.12f), RoundedCornerShape(8.dp)),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Icon(
                                                        imageVector = glyph,
                                                        contentDescription = null,
                                                        tint = v.colors.accent,
                                                        modifier = Modifier.size(16.dp),
                                                    )
                                                }
                                            }

                                            Column(
                                                modifier = Modifier.weight(1f),
                                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                            ) {
                                                EsvText(
                                                    text = file.name,
                                                    style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Medium),
                                                    maxLines = 1,
                                                )
                                                if (isVideoItem) {
                                                    val sizeRes = if (file.width > 0 && file.height > 0) {
                                                        "${formatFileSize(file.sizeBytes)} · ${file.width}×${file.height}"
                                                    } else {
                                                        formatFileSize(file.sizeBytes)
                                                    }
                                                    EsvText(
                                                        text = sizeRes,
                                                        style = v.captionTextStyle,
                                                        color = v.colors.muted,
                                                        maxLines = 1,
                                                    )
                                                    EsvText(
                                                        text = formatShortDate(file.updatedAtMs),
                                                        style = v.captionTextStyle,
                                                        color = v.colors.muted,
                                                        maxLines = 1,
                                                    )
                                                } else {
                                                    EsvText(
                                                        text = "${formatFileSize(file.sizeBytes)} · ${formatShortDate(file.updatedAtMs)}",
                                                        style = v.captionTextStyle,
                                                        color = v.colors.muted,
                                                        maxLines = 1,
                                                    )
                                                }
                                            }

                                            if (multiSelectMode) {
                                                if (isVideoItem) {
                                                    Box(
                                                        modifier = Modifier
                                                            .size(22.dp)
                                                            .background(
                                                                if (isChecked) v.colors.accent else v.colors.bg.copy(alpha = 0.7f),
                                                                CircleShape,
                                                            )
                                                            .border(
                                                                v.borderWidth.coerceAtLeast(1.dp),
                                                                if (isChecked) v.colors.accent else v.colors.border,
                                                                CircleShape,
                                                            ),
                                                        contentAlignment = Alignment.Center,
                                                    ) {
                                                        if (isChecked) {
                                                            Icon(
                                                                imageVector = EsvGlyphs.check,
                                                                contentDescription = null,
                                                                modifier = Modifier.size(14.dp),
                                                                tint = v.colors.onAccent,
                                                            )
                                                        }
                                                    }
                                                }
                                            } else {
                                                IconButton(
                                                    onClick = { activeModal = SafeBoxModal.FileActions(file) },
                                                    modifier = Modifier.size(32.dp),
                                                ) {
                                                    Icon(
                                                        imageVector = EsvGlyphs.more,
                                                        contentDescription = stringResource(R.string.sbox_file_details_title),
                                                        tint = v.colors.muted,
                                                        modifier = Modifier.size(18.dp),
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            HorizontalDivider(thickness = 1.dp, color = v.colors.border.copy(alpha = 0.16f))
                            BoxWithConstraints(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(v.colors.surface)
                                    .padding(horizontal = 4.dp, vertical = 2.dp),
                            ) {
                                val safeTotalPages = state.fileTotalPages.coerceAtLeast(1)
                                if (foldersPaneVisible || maxWidth < 310.dp) {
                                    CompactPaginationBar(
                                        currentPage = state.filePage,
                                        totalPages = safeTotalPages,
                                        pageSize = state.filePageSize,
                                        onPageChange = runtime::setFilePage,
                                        onCyclePageSize = {
                                            val idx = SafeBoxPolicy.PAGE_SIZE_OPTIONS.indexOf(state.filePageSize)
                                            val nextSize = SafeBoxPolicy.PAGE_SIZE_OPTIONS[(idx + 1) % SafeBoxPolicy.PAGE_SIZE_OPTIONS.size]
                                            runtime.setFilePageSize(nextSize)
                                        },
                                    )
                                } else {
                                    com.easysavevideo.app.ui.EsvPaginationBar(
                                        currentPage = state.filePage,
                                        totalPages = safeTotalPages,
                                        pageSize = state.filePageSize,
                                        enabled = !state.busy,
                                        prevEnabled = !state.busy && state.filePage > 0,
                                        nextEnabled = !state.busy && state.filePage < safeTotalPages - 1,
                                        onPrevious = { runtime.setFilePage(state.filePage - 1) },
                                        onNext = { runtime.setFilePage(state.filePage + 1) },
                                        onSelectPage = runtime::setFilePage,
                                        pageSizeChoices = com.easysavevideo.app.ui.ESV_PAGER_PAGE_SIZE_CHOICES,
                                        onSelectPageSize = runtime::setFilePageSize,
                                        prevDescription = stringResource(R.string.sbox_page_prev),
                                        nextDescription = stringResource(R.string.sbox_page_next),
                                        summaryDescription = stringResource(R.string.sbox_page_compact, state.filePage + 1, safeTotalPages),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // BUILT-IN VIEWERS & EDITORS
    state.openTextEditor?.let { editorState ->
        SafeBoxTextViewerEditorDialog(
            editorState = editorState,
            busy = state.busy,
            onToggleEdit = { runtime.setTextEditorMode(it) },
            onDraftChange = runtime::updateTextEditorDraft,
            onSave = { runtime.saveEditedTextFile(rootLabel, context) },
            onRequestRename = {
                val target = state.allFilesInFolder.firstOrNull { it.itemId == editorState.itemId }
                runtime.closeViewer()
                if (target != null) activeModal = SafeBoxModal.RenameFile(target)
            },
            onRequestDelete = {
                val id = editorState.itemId
                runtime.closeViewer()
                activeModal = SafeBoxModal.DeleteFiles(listOf(id))
            },
            onClose = runtime::closeViewer,
        )
    }

    state.openDocxPreview?.let { docxState ->
        SafeBoxDocxViewerDialog(
            docxState = docxState,
            onClose = runtime::closeViewer,
        )
    }

    state.openMediaPreview?.takeIf { !it.isVideo }?.let { mediaState ->
        SafeBoxMediaViewerDialog(
            mediaState = mediaState,
            onClose = runtime::closeViewer,
        )
    }

    // MODALS FOR FOLDER & FILE CRUD / IMPORT / EXPORT
    when (val modal = activeModal) {
        SafeBoxModal.NewFolder -> {
            SingleNameInputDialog(
                title = stringResource(R.string.sbox_dialog_new_folder_title),
                fieldLabel = stringResource(R.string.sbox_folder_name_label),
                initialValue = "",
                onDismiss = { activeModal = null },
                onConfirm = { input, onResultError ->
                    runtime.createFolder(input, rootLabel) { errRes ->
                        if (errRes == null) activeModal = null else onResultError(errRes)
                    }
                },
            )
        }

        is SafeBoxModal.RenameFolder -> {
            SingleNameInputDialog(
                title = stringResource(R.string.sbox_dialog_rename_folder_title),
                fieldLabel = stringResource(R.string.sbox_folder_name_label),
                initialValue = modal.folder.name,
                onDismiss = { activeModal = null },
                onConfirm = { input, onResultError ->
                    val fid = modal.folder.folderId ?: return@SingleNameInputDialog
                    runtime.renameFolder(fid, input, rootLabel) { errRes ->
                        if (errRes == null) activeModal = null else onResultError(errRes)
                    }
                },
            )
        }

        is SafeBoxModal.DeleteFolder -> {
            ConfirmMessageDialog(
                title = stringResource(R.string.sbox_dialog_delete_folder_title),
                body = stringResource(R.string.sbox_dialog_delete_folder_body, modal.folder.name, modal.folder.fileCount),
                onDismiss = { activeModal = null },
                onConfirm = {
                    val fid = modal.folder.folderId
                    activeModal = null
                    if (fid != null) runtime.deleteFolder(fid, rootLabel, context)
                },
            )
        }

        SafeBoxModal.ImportMenu -> {
            val currentFolderName = state.allFolders.firstOrNull { it.folderId == state.selectedFolderId }?.name ?: rootLabel
            var loadedLibraryItems by remember(libraryItems) {
                mutableStateOf(libraryItems.filter { it.lifecycle == MediaLifecycle.READY })
            }
            LaunchedEffect(libraryRepository, loadedLibraryItems.isEmpty()) {
                if (loadedLibraryItems.isEmpty() && libraryRepository != null) {
                    val queried = withContext(Dispatchers.IO) {
                        runCatching { libraryRepository.query(LibraryQuery(pageSize = 30)).items }.getOrDefault(emptyList())
                    }
                    if (queried.isNotEmpty()) loadedLibraryItems = queried
                }
            }
            SafeBoxImportDialog(
                folderName = currentFolderName,
                libraryItems = loadedLibraryItems,
                onDismiss = { activeModal = null },
                onPickDeviceFiles = {
                    activeModal = null
                    runtime.systemPickerInFlight = true
                    runCatching {
                        openMultipleDocumentsLauncher.launch(arrayOf("*/*"))
                    }.onFailure {
                        runtime.systemPickerInFlight = false
                    }
                },
                onImportLibraryItems = { chosen, removeOriginal ->
                    activeModal = null
                    runtime.importFromMediaLibrary(chosen, removeOriginal, libraryRepository, rootLabel, context)
                },
            )
        }

        SafeBoxModal.NewTextFile -> {
            SafeBoxNewTextFileDialog(
                onDismiss = { activeModal = null },
                onCreate = { name, body, onErr ->
                    runtime.createNewTextFile(name, body, rootLabel, context) { errRes ->
                        if (errRes == null) activeModal = null else onErr(errRes)
                    }
                },
            )
        }

        is SafeBoxModal.FileActions -> {
            val file = modal.file
            SafeBoxFileActionsDialog(
                file = file,
                onDismiss = { activeModal = null },
                onOpenView = if (file.category != SafeBoxFileCategory.OTHER) {
                    {
                        activeModal = null
                        runtime.openFileViewer(file)
                    }
                } else null,
                onExport = { activeModal = SafeBoxModal.ExportFiles(listOf(file.itemId)) },
                onRename = { activeModal = SafeBoxModal.RenameFile(file) },
                onMove = { activeModal = SafeBoxModal.MoveFiles(listOf(file.itemId)) },
                onDelete = { activeModal = SafeBoxModal.DeleteFiles(listOf(file.itemId)) },
            )
        }

        is SafeBoxModal.RenameFile -> {
            SingleNameInputDialog(
                title = stringResource(R.string.sbox_rename_file_title),
                fieldLabel = stringResource(R.string.sbox_file_name_label),
                initialValue = modal.file.name,
                onDismiss = { activeModal = null },
                onConfirm = { input, onErr ->
                    runtime.renameFile(modal.file.itemId, input, rootLabel) { errRes ->
                        if (errRes == null) {
                            activeModal = null
                            multiSelectMode = false
                            selectedFileIds = emptySet()
                        } else {
                            onErr(errRes)
                        }
                    }
                },
            )
        }

        is SafeBoxModal.MoveFiles -> {
            SafeBoxMoveToFolderDialog(
                count = modal.itemIds.size,
                folders = state.allFolders,
                currentFolderId = state.selectedFolderId,
                onDismiss = { activeModal = null },
                onSelectTarget = { targetFolderId ->
                    activeModal = null
                    runtime.moveFiles(modal.itemIds, targetFolderId, rootLabel, context)
                    multiSelectMode = false
                    selectedFileIds = emptySet()
                },
                onCreateFolderAndMove = { newFolderName, onErr ->
                    runtime.createFolderAndMoveFiles(newFolderName, modal.itemIds, rootLabel, context) { errRes ->
                        if (errRes == null) {
                            activeModal = null
                            multiSelectMode = false
                            selectedFileIds = emptySet()
                        } else {
                            onErr(errRes)
                        }
                    }
                },
            )
        }

        is SafeBoxModal.DeleteFiles -> {
            ConfirmMessageDialog(
                title = stringResource(R.string.sbox_delete_files_title),
                body = stringResource(R.string.sbox_delete_files_body, modal.itemIds.size),
                onDismiss = { activeModal = null },
                onConfirm = {
                    val ids = modal.itemIds
                    activeModal = null
                    runtime.deleteFiles(ids, rootLabel, context)
                    multiSelectMode = false
                    selectedFileIds = emptySet()
                },
            )
        }

        is SafeBoxModal.ExportFiles -> {
            val selectedItems = state.allFilesInFolder.filter { it.itemId in modal.itemIds }
            val hasVideo = selectedItems.any { it.category == SafeBoxFileCategory.VIDEO }
            val singleItem = selectedItems.singleOrNull()
            SafeBoxExportDialog(
                count = modal.itemIds.size,
                canExportToLibrary = hasVideo,
                canSaveSingleAs = singleItem != null,
                onDismiss = { activeModal = null },
                onExportToDirectory = {
                    pendingTreeExportIds = modal.itemIds
                    activeModal = null
                    runtime.systemPickerInFlight = true
                    runCatching {
                        openDocumentTreeLauncher.launch(null)
                    }.onFailure {
                        runtime.systemPickerInFlight = false
                        pendingTreeExportIds = emptyList()
                    }
                },
                onExportSingleAs = {
                    val item = singleItem ?: return@SafeBoxExportDialog
                    pendingSingleCreateId = item.itemId
                    activeModal = null
                    runtime.systemPickerInFlight = true
                    runCatching {
                        createDocumentLauncher.launch(item.name)
                    }.onFailure {
                        runtime.systemPickerInFlight = false
                        pendingSingleCreateId = null
                    }
                },
                onExportToLibrary = {
                    activeModal = null
                    runtime.exportVideosToMediaLibrary(modal.itemIds, context)
                    multiSelectMode = false
                    selectedFileIds = emptySet()
                },
            )
        }

        null -> Unit
    }
}

@Composable
private fun SafeBoxSetupPasswordCard(
    busy: Boolean,
    errorRes: Int?,
    onClearError: () -> Unit,
    onSubmit: (String, String) -> Unit,
) {
    val v = LocalEsvVisuals.current
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    var showConfirm by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            EsvText(
                text = stringResource(R.string.sbox_setup_title),
                style = v.titleTextStyle,
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(v.colors.error.copy(alpha = 0.12f), RoundedCornerShape(v.corner))
                    .border(v.borderWidth, v.colors.error.copy(alpha = 0.45f), RoundedCornerShape(v.corner))
                    .padding(12.dp),
            ) {
                EsvText(
                    text = stringResource(R.string.sbox_setup_warning),
                    style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
                    color = v.colors.error,
                )
            }

            SafeBoxPasswordInputField(
                label = stringResource(R.string.sbox_password_label),
                value = password,
                showPlain = showPassword,
                onToggleShow = { showPassword = !showPassword },
                onValueChange = {
                    onClearError()
                    password = it
                },
            )

            SafeBoxPasswordInputField(
                label = stringResource(R.string.sbox_password_confirm_label),
                value = confirm,
                showPlain = showConfirm,
                onToggleShow = { showConfirm = !showConfirm },
                onValueChange = {
                    onClearError()
                    confirm = it
                },
            )

            errorRes?.let { res ->
                EsvText(
                    text = stringResource(res),
                    style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
                    color = v.colors.error,
                )
            }

            EsvButton(
                text = stringResource(R.string.sbox_setup_submit),
                enabled = !busy && password.isNotEmpty(),
                onClick = { onSubmit(password, confirm) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun SafeBoxUnlockCard(
    busy: Boolean,
    errorRes: Int?,
    onClearError: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    val v = LocalEsvVisuals.current
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = EsvGlyphs.lock,
                    contentDescription = null,
                    tint = v.colors.accent,
                    modifier = Modifier.size(24.dp),
                )
                EsvText(
                    text = stringResource(R.string.sbox_unlock_title),
                    style = v.titleTextStyle,
                )
            }

            EsvText(
                text = stringResource(R.string.sbox_unlock_hint),
                style = v.captionTextStyle,
                color = v.colors.muted,
            )

            SafeBoxPasswordInputField(
                label = stringResource(R.string.sbox_password_label),
                value = password,
                showPlain = showPassword,
                onToggleShow = { showPassword = !showPassword },
                onValueChange = {
                    onClearError()
                    password = it
                },
            )

            errorRes?.let { res ->
                EsvText(
                    text = stringResource(res),
                    style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
                    color = v.colors.error,
                )
            }

            EsvButton(
                text = stringResource(R.string.sbox_unlock_submit),
                enabled = !busy && password.isNotEmpty(),
                onClick = { onSubmit(password) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun SafeBoxPasswordInputField(
    label: String,
    value: String,
    showPlain: Boolean,
    onToggleShow: (() -> Unit)?,
    onValueChange: (String) -> Unit,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.corner)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        EsvText(
            text = label,
            style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .background(v.colors.bg, shape)
                .border(v.borderWidth, esvCardBorderColor(), shape)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (showPlain) VisualTransformation.None else PasswordVisualTransformation(),
                textStyle = esvCompactBodyStyle().copy(color = v.colors.text),
                cursorBrush = SolidColor(v.colors.accent),
                modifier = Modifier.weight(1f),
            )
            if (onToggleShow != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(onClick = onToggleShow)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    EsvText(
                        text = stringResource(if (showPlain) R.string.sbox_password_hide else R.string.sbox_password_show),
                        style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
                        color = v.colors.accent,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactPaginationBar(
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
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TinyActionPill(
            label = "<",
            enabled = currentPage > 0,
            onClick = { onPageChange(currentPage - 1) },
        )
        EsvText(
            text = stringResource(R.string.sbox_page_compact, currentPage + 1, totalPages),
            style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
            color = v.colors.text,
        )
        TinyActionPill(
            label = ">",
            enabled = currentPage < totalPages - 1,
            onClick = { onPageChange(currentPage + 1) },
        )
        TinyActionPill(
            label = stringResource(R.string.sbox_page_size_item, pageSize),
            onClick = onCyclePageSize,
        )
    }
}

@Composable
private fun SmallChipButton(
    label: String,
    accent: Boolean,
    danger: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(v.corner)
    val bgColor = when {
        !enabled -> v.colors.surface.copy(alpha = 0.5f)
        danger -> v.colors.error.copy(alpha = 0.14f)
        accent -> v.colors.accent
        else -> v.colors.surface
    }
    val fgColor = when {
        !enabled -> v.colors.muted
        danger -> v.colors.error
        accent -> v.colors.onAccent
        else -> v.colors.text
    }
    Box(
        modifier = Modifier
            .heightIn(min = 32.dp)
            .clip(shape)
            .background(bgColor, shape)
            .border(v.borderWidth, esvCardBorderColor(accent), shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        EsvText(
            text = label,
            style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
            color = fgColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun TinyActionPill(
    label: String,
    enabled: Boolean = true,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = Modifier
            .heightIn(min = 26.dp)
            .clip(shape)
            .background(if (danger) v.colors.error.copy(alpha = 0.12f) else v.colors.surface, shape)
            .border(v.borderWidth, esvCardBorderColor(), shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) {
        EsvText(
            text = label,
            style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
            color = when {
                !enabled -> v.colors.muted.copy(alpha = 0.5f)
                danger -> v.colors.error
                else -> v.colors.text
            },
            maxLines = 1,
        )
    }
}

@Composable
private fun SafeBoxTextViewerEditorDialog(
    editorState: SafeBoxTextEditorState,
    busy: Boolean,
    onToggleEdit: (Boolean) -> Unit,
    onDraftChange: (String) -> Unit,
    onSave: () -> Unit,
    onRequestRename: () -> Unit,
    onRequestDelete: () -> Unit,
    onClose: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    EsvDialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = v.colors.bg,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(v.colors.surface)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        EsvText(
                            text = editorState.fileName,
                            style = v.sectionTextStyle.copy(fontWeight = FontWeight.Bold),
                            maxLines = 1,
                        )
                        EsvText(
                            text = stringResource(if (editorState.editing) R.string.sbox_edit else R.string.sbox_view_only),
                            style = v.captionTextStyle,
                            color = v.colors.accent,
                        )
                    }
                    if (!editorState.editing) {
                        SmallChipButton(
                            label = stringResource(R.string.sbox_edit),
                            accent = true,
                            onClick = { onToggleEdit(true) },
                        )
                    } else {
                        SmallChipButton(
                            label = stringResource(R.string.sbox_save),
                            accent = true,
                            enabled = !busy,
                            onClick = onSave,
                        )
                    }
                    SmallChipButton(
                        label = stringResource(R.string.sbox_rename),
                        accent = false,
                        onClick = onRequestRename,
                    )
                    SmallChipButton(
                        label = stringResource(R.string.sbox_delete),
                        accent = false,
                        danger = true,
                        onClick = onRequestDelete,
                    )
                    SmallChipButton(
                        label = stringResource(R.string.sbox_close),
                        accent = false,
                        onClick = onClose,
                    )
                }

                HorizontalDivider(thickness = 1.dp, color = v.colors.border.copy(alpha = 0.2f))

                if (editorState.editing) {
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(12.dp)
                            .background(v.colors.surface, RoundedCornerShape(v.corner))
                            .border(v.borderWidth, esvCardBorderColor(true), RoundedCornerShape(v.corner))
                            .padding(12.dp),
                    ) {
                        BasicTextField(
                            value = editorState.content,
                            onValueChange = onDraftChange,
                            textStyle = v.bodyTextStyle.copy(color = v.colors.text),
                            cursorBrush = SolidColor(v.colors.accent),
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(14.dp),
                    ) {
                        EsvText(
                            text = editorState.content,
                            style = v.bodyTextStyle,
                            color = v.colors.text,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SafeBoxDocxViewerDialog(
    docxState: SafeBoxDocxPreviewState,
    onClose: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    EsvDialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = v.colors.bg,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(v.colors.surface)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        EsvText(
                            text = docxState.fileName,
                            style = v.sectionTextStyle.copy(fontWeight = FontWeight.Bold),
                            maxLines = 1,
                        )
                        EsvText(
                            text = stringResource(R.string.sbox_docx_viewer_title),
                            style = v.captionTextStyle,
                            color = v.colors.muted,
                        )
                    }
                    SmallChipButton(
                        label = stringResource(R.string.sbox_close),
                        accent = false,
                        onClick = onClose,
                    )
                }
                HorizontalDivider(thickness = 1.dp, color = v.colors.border.copy(alpha = 0.2f))
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(14.dp),
                ) {
                    EsvText(
                        text = docxState.extractedText.ifBlank { docxState.fileName },
                        style = v.bodyTextStyle,
                        color = v.colors.text,
                    )
                }
            }
        }
    }
}

@Composable
private fun SafeBoxMediaViewerDialog(
    mediaState: SafeBoxMediaPreviewState,
    onClose: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val context = LocalContext.current

    EsvDialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = v.colors.bg,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(v.colors.surface)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    EsvText(
                        text = mediaState.fileName,
                        style = v.sectionTextStyle.copy(fontWeight = FontWeight.Bold),
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    SmallChipButton(
                        label = stringResource(R.string.sbox_close),
                        accent = false,
                        onClick = onClose,
                    )
                }
                HorizontalDivider(thickness = 1.dp, color = v.colors.border.copy(alpha = 0.2f))

                if (mediaState.isVideo) {
                    var isPlaying by remember(mediaState.tempPlainPath) { mutableStateOf(true) }
                    val player = remember(mediaState.tempPlainPath) {
                        ExoPlayer.Builder(context).build().apply {
                            setMediaItem(ExoMediaItem.fromUri(Uri.fromFile(File(mediaState.tempPlainPath))))
                            repeatMode = Player.REPEAT_MODE_ONE
                            playWhenReady = true
                            prepare()
                        }
                    }
                    DisposableEffect(player) {
                        onDispose { player.release() }
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .clickable {
                                if (player.isPlaying) {
                                    player.pause()
                                    isPlaying = false
                                } else {
                                    player.play()
                                    isPlaying = true
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        AndroidView(
                            factory = { ctx ->
                                TextureView(ctx).also { tv ->
                                    player.setVideoTextureView(tv)
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                        if (!isPlaying) {
                            Box(
                                modifier = Modifier
                                    .size(56.dp)
                                    .background(v.colors.surface.copy(alpha = 0.85f), CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = EsvGlyphs.play,
                                    contentDescription = null,
                                    tint = v.colors.accent,
                                    modifier = Modifier.size(28.dp),
                                )
                            }
                        }
                    }
                } else {
                    val bitmap = remember(mediaState.tempPlainPath) {
                        runCatching { BitmapFactory.decodeFile(mediaState.tempPlainPath) }.getOrNull()
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (bitmap != null) {
                            Image(
                                bitmap = bitmap.asImageBitmap(),
                                contentDescription = mediaState.fileName,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SingleNameInputDialog(
    title: String,
    fieldLabel: String,
    initialValue: String,
    onDismiss: () -> Unit,
    onConfirm: (String, (Int) -> Unit) -> Unit,
) {
    val v = LocalEsvVisuals.current
    var text by remember { mutableStateOf(initialValue) }
    var errorRes by remember { mutableStateOf<Int?>(null) }

    EsvDialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(v.colors.surface, RoundedCornerShape(v.sheetCorner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            EsvText(text = title, style = v.sectionTextStyle.copy(fontWeight = FontWeight.Bold))
            EsvText(text = fieldLabel, style = v.captionTextStyle, color = v.colors.muted)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 46.dp)
                    .background(v.colors.bg, RoundedCornerShape(v.corner))
                    .border(v.borderWidth, esvCardBorderColor(true), RoundedCornerShape(v.corner))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                BasicTextField(
                    value = text,
                    onValueChange = {
                        errorRes = null
                        text = it
                    },
                    singleLine = true,
                    textStyle = esvCompactBodyStyle().copy(color = v.colors.text),
                    cursorBrush = SolidColor(v.colors.accent),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            errorRes?.let { res ->
                EsvText(text = stringResource(res), style = v.captionTextStyle, color = v.colors.error)
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    EsvText(text = stringResource(R.string.sbox_cancel), color = v.colors.muted)
                }
                Spacer(Modifier.width(8.dp))
                SmallChipButton(
                    label = stringResource(R.string.sbox_confirm),
                    accent = true,
                    onClick = { onConfirm(text) { err -> errorRes = err } },
                )
            }
        }
    }
}

@Composable
private fun SafeBoxNewTextFileDialog(
    onDismiss: () -> Unit,
    onCreate: (String, String, (Int) -> Unit) -> Unit,
) {
    val v = LocalEsvVisuals.current
    var name by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var errorRes by remember { mutableStateOf<Int?>(null) }

    EsvDialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(v.colors.surface, RoundedCornerShape(v.sheetCorner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            EsvText(text = stringResource(R.string.sbox_new_text_title), style = v.sectionTextStyle.copy(fontWeight = FontWeight.Bold))
            EsvText(text = stringResource(R.string.sbox_file_name_label), style = v.captionTextStyle, color = v.colors.muted)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .background(v.colors.bg, RoundedCornerShape(v.corner))
                    .border(v.borderWidth, esvCardBorderColor(true), RoundedCornerShape(v.corner))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                BasicTextField(
                    value = name,
                    onValueChange = {
                        errorRes = null
                        name = it
                    },
                    singleLine = true,
                    textStyle = esvCompactBodyStyle().copy(color = v.colors.text),
                    cursorBrush = SolidColor(v.colors.accent),
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            EsvText(text = stringResource(R.string.sbox_text_content_label), style = v.captionTextStyle, color = v.colors.muted)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .background(v.colors.bg, RoundedCornerShape(v.corner))
                    .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.corner))
                    .padding(10.dp),
            ) {
                BasicTextField(
                    value = content,
                    onValueChange = { content = it },
                    textStyle = v.bodyTextStyle.copy(color = v.colors.text),
                    cursorBrush = SolidColor(v.colors.accent),
                    modifier = Modifier.fillMaxSize(),
                )
            }

            errorRes?.let { res ->
                EsvText(text = stringResource(res), style = v.captionTextStyle, color = v.colors.error)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    EsvText(text = stringResource(R.string.sbox_cancel), color = v.colors.muted)
                }
                Spacer(Modifier.width(8.dp))
                SmallChipButton(
                    label = stringResource(R.string.sbox_save),
                    accent = true,
                    onClick = { onCreate(name, content) { err -> errorRes = err } },
                )
            }
        }
    }
}

@Composable
private fun ConfirmMessageDialog(
    title: String,
    body: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    EsvDialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(v.colors.surface, RoundedCornerShape(v.sheetCorner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            EsvText(text = title, style = v.sectionTextStyle.copy(fontWeight = FontWeight.Bold))
            EsvText(text = body, style = v.bodyTextStyle, color = v.colors.muted)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    EsvText(text = stringResource(R.string.sbox_cancel), color = v.colors.muted)
                }
                Spacer(Modifier.width(8.dp))
                SmallChipButton(
                    label = stringResource(R.string.sbox_delete),
                    accent = false,
                    danger = true,
                    onClick = onConfirm,
                )
            }
        }
    }
}

@Composable
private fun SafeBoxImportDialog(
    folderName: String,
    libraryItems: List<MediaItem>,
    onDismiss: () -> Unit,
    onPickDeviceFiles: () -> Unit,
    onImportLibraryItems: (List<MediaItem>, Boolean) -> Unit,
) {
    val v = LocalEsvVisuals.current
    var showLibraryPicker by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }
    var removeSource by remember { mutableStateOf(false) }

    EsvDialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(v.colors.surface, RoundedCornerShape(v.sheetCorner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            EsvText(
                text = stringResource(R.string.sbox_import_title, folderName),
                style = v.sectionTextStyle.copy(fontWeight = FontWeight.Bold),
            )

            if (!showLibraryPicker) {
                val cardShape = RoundedCornerShape(v.corner)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(cardShape)
                        .background(v.colors.bg, cardShape)
                        .border(v.borderWidth, esvCardBorderColor(true), cardShape)
                        .clickable(onClick = onPickDeviceFiles)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    EsvText(
                        text = stringResource(R.string.sbox_import_from_device),
                        style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Bold),
                    )
                    EsvText(
                        text = stringResource(R.string.sbox_import_from_device_desc),
                        style = v.captionTextStyle,
                        color = v.colors.muted,
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(cardShape)
                        .background(v.colors.bg, cardShape)
                        .border(v.borderWidth, esvCardBorderColor(), cardShape)
                        .clickable { showLibraryPicker = true }
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    EsvText(
                        text = stringResource(R.string.sbox_import_from_library),
                        style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Bold),
                    )
                    EsvText(
                        text = stringResource(R.string.sbox_import_from_library_desc),
                        style = v.captionTextStyle,
                        color = v.colors.muted,
                    )
                }

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss) {
                        EsvText(text = stringResource(R.string.sbox_cancel), color = v.colors.muted)
                    }
                }
            } else {
                if (libraryItems.isEmpty()) {
                    EsvText(
                        text = stringResource(R.string.sbox_import_library_empty),
                        style = v.captionTextStyle,
                        color = v.colors.muted,
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        items(libraryItems, key = { it.itemId }) { media ->
                            val checked = media.itemId in selectedIds
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(v.corner))
                                    .background(v.colors.bg, RoundedCornerShape(v.corner))
                                    .border(v.borderWidth, esvCardBorderColor(checked), RoundedCornerShape(v.corner))
                                    .clickable {
                                        selectedIds = if (checked) selectedIds - media.itemId else selectedIds + media.itemId
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Checkbox(checked = checked, onCheckedChange = null, modifier = Modifier.size(20.dp))
                                EsvText(
                                    text = media.displayName,
                                    style = v.captionTextStyle.copy(fontWeight = FontWeight.Medium),
                                    maxLines = 1,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = removeSource,
                                role = Role.Checkbox,
                                onValueChange = { removeSource = it },
                            )
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(checked = removeSource, onCheckedChange = null)
                        EsvText(
                            text = stringResource(R.string.sbox_import_remove_source),
                            style = v.captionTextStyle,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) {
                        EsvText(text = stringResource(R.string.sbox_cancel), color = v.colors.muted)
                    }
                    Spacer(Modifier.width(8.dp))
                    if (selectedIds.isNotEmpty()) {
                        SmallChipButton(
                            label = stringResource(R.string.sbox_import_confirm_count, selectedIds.size),
                            accent = true,
                            onClick = {
                                val chosen = libraryItems.filter { it.itemId in selectedIds }
                                onImportLibraryItems(chosen, removeSource)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SafeBoxFileActionsDialog(
    file: SafeBoxFileItem,
    onDismiss: () -> Unit,
    onOpenView: (() -> Unit)?,
    onExport: () -> Unit,
    onRename: () -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    EsvDialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(v.colors.surface, RoundedCornerShape(v.sheetCorner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            EsvText(text = file.name, style = v.sectionTextStyle.copy(fontWeight = FontWeight.Bold), maxLines = 2)
            EsvText(
                text = stringResource(R.string.sbox_file_meta_size, formatFileSize(file.sizeBytes)),
                style = v.captionTextStyle,
                color = v.colors.muted,
            )
            EsvText(
                text = stringResource(R.string.sbox_file_meta_updated, formatShortDate(file.updatedAtMs)),
                style = v.captionTextStyle,
                color = v.colors.muted,
            )

            HorizontalDivider(color = v.colors.border.copy(alpha = 0.18f))

            if (onOpenView != null) {
                EsvButton(
                    text = stringResource(R.string.sbox_open_view),
                    onClick = onOpenView,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    SmallChipButton(
                        label = stringResource(R.string.sbox_export),
                        accent = onOpenView == null,
                        onClick = onExport,
                    )
                }
                Box(modifier = Modifier.weight(1f)) {
                    SmallChipButton(
                        label = stringResource(R.string.sbox_rename),
                        accent = false,
                        onClick = onRename,
                    )
                }
                Box(modifier = Modifier.weight(1f)) {
                    SmallChipButton(
                        label = stringResource(R.string.sbox_move),
                        accent = false,
                        onClick = onMove,
                    )
                }
                Box(modifier = Modifier.weight(1f)) {
                    SmallChipButton(
                        label = stringResource(R.string.sbox_delete),
                        accent = false,
                        danger = true,
                        onClick = onDelete,
                    )
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) {
                    EsvText(text = stringResource(R.string.sbox_close), color = v.colors.muted)
                }
            }
        }
    }
}

@Composable
private fun SafeBoxMoveToFolderDialog(
    count: Int,
    folders: List<SafeBoxFolderItem>,
    currentFolderId: String?,
    onDismiss: () -> Unit,
    onSelectTarget: (String?) -> Unit,
    onCreateFolderAndMove: (String, (Int) -> Unit) -> Unit,
) {
    val v = LocalEsvVisuals.current
    val targets = remember(folders, currentFolderId) { folders.filter { it.folderId != currentFolderId } }
    var newFolderName by remember { mutableStateOf("") }
    var errorRes by remember { mutableStateOf<Int?>(null) }

    EsvDialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(v.colors.surface, RoundedCornerShape(v.sheetCorner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            EsvText(
                text = stringResource(R.string.sbox_move_files_title, count),
                style = v.sectionTextStyle.copy(fontWeight = FontWeight.Bold),
            )

            if (targets.isEmpty()) {
                EsvText(
                    text = stringResource(R.string.sbox_move_no_other_folders),
                    style = v.captionTextStyle,
                    color = v.colors.muted,
                )
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(targets, key = { it.folderId ?: "__root__" }) { folder ->
                        val shape = RoundedCornerShape(v.corner)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(shape)
                                .background(v.colors.bg, shape)
                                .border(v.borderWidth, esvCardBorderColor(), shape)
                                .clickable { onSelectTarget(folder.folderId) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(EsvGlyphs.library, null, tint = v.colors.accent, modifier = Modifier.size(18.dp))
                            EsvText(
                                text = "${folder.name} (${folder.fileCount})",
                                style = esvCompactBodyStyle(),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = v.colors.border.copy(alpha = 0.18f))

            EsvText(
                text = stringResource(R.string.sbox_move_create_and_move),
                style = v.captionTextStyle.copy(fontWeight = FontWeight.SemiBold),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(42.dp)
                        .background(v.colors.bg, RoundedCornerShape(v.corner))
                        .border(v.borderWidth, esvCardBorderColor(true), RoundedCornerShape(v.corner))
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    BasicTextField(
                        value = newFolderName,
                        onValueChange = {
                            errorRes = null
                            newFolderName = it
                        },
                        singleLine = true,
                        textStyle = esvCompactBodyStyle().copy(color = v.colors.text),
                        cursorBrush = SolidColor(v.colors.accent),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                SmallChipButton(
                    label = stringResource(R.string.sbox_move_create_btn),
                    accent = true,
                    onClick = {
                        onCreateFolderAndMove(newFolderName) { err -> errorRes = err }
                    },
                )
            }
            errorRes?.let { res ->
                EsvText(text = stringResource(res), style = v.captionTextStyle, color = v.colors.error)
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) {
                    EsvText(text = stringResource(R.string.sbox_cancel), color = v.colors.muted)
                }
            }
        }
    }
}

@Composable
private fun SafeBoxExportDialog(
    count: Int,
    canExportToLibrary: Boolean,
    canSaveSingleAs: Boolean,
    onDismiss: () -> Unit,
    onExportToDirectory: () -> Unit,
    onExportSingleAs: () -> Unit,
    onExportToLibrary: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val cardShape = RoundedCornerShape(v.corner)
    EsvDialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(v.colors.surface, RoundedCornerShape(v.sheetCorner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            EsvText(
                text = stringResource(R.string.sbox_export_title, count),
                style = v.sectionTextStyle.copy(fontWeight = FontWeight.Bold),
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(v.colors.bg, cardShape)
                    .border(v.borderWidth, esvCardBorderColor(true), cardShape)
                    .clickable(onClick = onExportToDirectory)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                EsvText(
                    text = stringResource(R.string.sbox_export_to_folder),
                    style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Bold),
                )
                EsvText(
                    text = stringResource(R.string.sbox_export_to_folder_desc),
                    style = v.captionTextStyle,
                    color = v.colors.muted,
                )
            }

            if (canSaveSingleAs) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(cardShape)
                        .background(v.colors.bg, cardShape)
                        .border(v.borderWidth, esvCardBorderColor(), cardShape)
                        .clickable(onClick = onExportSingleAs)
                        .padding(12.dp),
                ) {
                    EsvText(
                        text = stringResource(R.string.sbox_export_single_as),
                        style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Bold),
                    )
                }
            }

            if (canExportToLibrary) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(cardShape)
                        .background(v.colors.bg, cardShape)
                        .border(v.borderWidth, esvCardBorderColor(), cardShape)
                        .clickable(onClick = onExportToLibrary)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    EsvText(
                        text = stringResource(R.string.sbox_export_to_library),
                        style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Bold),
                    )
                    EsvText(
                        text = stringResource(R.string.sbox_export_to_library_desc),
                        style = v.captionTextStyle,
                        color = v.colors.muted,
                    )
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) {
                    EsvText(text = stringResource(R.string.sbox_cancel), color = v.colors.muted)
                }
            }
        }
    }
}

private fun formatFileSize(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe < 1024L -> "${safe} B"
        safe < 1024L * 1024L -> String.format(Locale.ROOT, "%.1f KiB", safe / 1024.0)
        safe < 1024L * 1024L * 1024L -> String.format(Locale.ROOT, "%.1f MiB", safe / (1024.0 * 1024.0))
        else -> String.format(Locale.ROOT, "%.2f GiB", safe / (1024.0 * 1024.0 * 1024.0))
    }
}

@Composable
private fun formatShortDate(epochMs: Long): String {
    if (epochMs <= 0L) return ""
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    return com.easysavevideo.app.theme.formatEsvDateTime(epochMs, com.easysavevideo.app.theme.LocalEsvDateFormat.current, locale)
}
