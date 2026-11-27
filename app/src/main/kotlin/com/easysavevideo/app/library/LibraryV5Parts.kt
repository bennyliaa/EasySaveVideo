package com.easysavevideo.app.library

import com.easysavevideo.app.ui.shell.EsvWindowLocale
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*
import com.easysavevideo.app.ui.EsvGlyphs
import com.easysavevideo.library.LibraryFolder

/** One 48 dp glyph action, tinted only from the SkinKit snapshot. */
@Composable
internal fun LibraryIconAction(icon: ImageVector, label: String, onClick: () -> Unit, enabled: Boolean = true, active: Boolean = false) {
    val v = LocalEsvVisuals.current
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(v.iconSize),
            tint = when { !enabled -> v.colors.muted; active -> v.colors.accent; else -> v.colors.text })
    }
}

/** PPT 18 header: page title with search, view toggle, select and an overflow menu. */
@Composable
internal fun LibraryHeaderBar(
    searchOpen: Boolean,
    onSearch: () -> Unit,
    selectEnabled: Boolean,
    onSelect: () -> Unit,
    layoutIcon: ImageVector? = null,
    layoutLabel: String? = null,
    onToggleLayout: (() -> Unit)? = null,
    menu: @Composable (dismiss: () -> Unit) -> Unit,
) {
    val v = LocalEsvVisuals.current
    var menuOpen by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        EsvText(stringResource(R.string.flow_libraryscreen_0), style = v.titleTextStyle,
            modifier = Modifier.weight(1f).padding(start = v.spacingSmall).semantics { heading() })
        LibraryIconAction(EsvGlyphs.search, stringResource(if (searchOpen) R.string.lib5_search_close else R.string.lib5_search_open),
            onSearch, active = searchOpen)
        if (layoutIcon != null && layoutLabel != null && onToggleLayout != null) {
            LibraryIconAction(layoutIcon, layoutLabel, onToggleLayout)
        }
        LibraryIconAction(EsvGlyphs.select, stringResource(R.string.lib5_select), onSelect, enabled = selectEnabled)
        Box {
            LibraryIconAction(EsvGlyphs.more, stringResource(R.string.lib5_more), { menuOpen = true })
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false },
                modifier = Modifier.background(v.colors.elevated)) { EsvWindowLocale { menu { menuOpen = false } } }
        }
        com.easysavevideo.app.ui.DiscoverySettingsButton()
    }
}

@Composable
internal fun LibraryMenuItem(label: String, onClick: () -> Unit, enabled: Boolean = true, icon: ImageVector? = null, checked: Boolean = false) {
    val v = LocalEsvVisuals.current
    DropdownMenuItem(text = { Text(label, style = v.bodyTextStyle.copy(color = if (enabled) v.colors.text else v.colors.muted)) },
        onClick = onClick, enabled = enabled,
        leadingIcon = icon?.let { { Icon(it, null, Modifier.size(v.iconSize), tint = if (enabled) v.colors.text else v.colors.muted) } },
        trailingIcon = if (checked) { { Icon(EsvGlyphs.check, null, Modifier.size(v.iconSize), tint = v.colors.accent) } } else null,
        modifier = Modifier.heightIn(min = 48.dp).semantics { if (checked) selected = true })
}

/** PPT 18 tabs: Videos / Folders. Selection is announced as a tab state. */
@Composable
internal fun LibraryTabs(foldersTab: Boolean, onSelect: (Boolean) -> Unit, enabled: Boolean) {
    val v = LocalEsvVisuals.current
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            for ((folders, label) in listOf(false to R.string.lib5_tab_videos, true to R.string.lib5_tab_folders)) {
                val isSelected = folders == foldersTab
                Column(Modifier.weight(1f).heightIn(min = 48.dp)
                    .selectable(selected = isSelected, enabled = enabled, role = Role.Tab, onClick = { onSelect(folders) }),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Bottom) {
                    EsvText(stringResource(label), style = esvSubheadingStyle(), color = if (isSelected) v.colors.accent else v.colors.muted, maxLines = 1)
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.width(64.dp).height(3.dp).background(if (isSelected) v.colors.accent else v.colors.bg.copy(alpha = 0f),
                        RoundedCornerShape(v.corner)))
                }
            }
        }
        HorizontalDivider(color = v.colors.border.copy(alpha = 0.16f))
    }
}

@Composable
internal fun libraryFolderSummary(folder: LibraryFolder): String = stringResource(R.string.lib5_folder_summary,
    pluralStringResource(R.plurals.lib5_video_count, folder.itemCount, folder.itemCount),
    pluralStringResource(R.plurals.lib5_subfolder_count, folder.childFolderCount, folder.childFolderCount))

/** Folder tile (PPT 18 top row / folders tab): open on tap, manage from its own action. */
@Composable
internal fun LibraryFolderTile(folder: LibraryFolder, enabled: Boolean, manageEnabled: Boolean, onOpen: () -> Unit,
    onManage: (() -> Unit)?, modifier: Modifier = Modifier) {
    val v = LocalEsvVisuals.current
    val summary = libraryFolderSummary(folder)
    val openLabel = stringResource(R.string.flow_libraryscreen_22)
    Row(modifier.clip(RoundedCornerShape(v.cardCorner))
        .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
        .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
        .combinedClickable(enabled = enabled, onClickLabel = openLabel, role = Role.Button, onClick = onOpen)
        .padding(start = v.spacingCompact, top = v.spacingSmall, bottom = v.spacingSmall,
            end = if (onManage == null) v.spacingCompact else v.spacingExtraSmall),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).background(v.colors.accent.copy(alpha = .12f), RoundedCornerShape(v.corner)), contentAlignment = Alignment.Center) {
            Icon(EsvGlyphs.library, null, Modifier.size(v.iconSize), tint = v.colors.accent)
        }
        Column(Modifier.weight(1f).padding(horizontal = v.spacingSmall)) {
            EsvText(folder.displayName, style = esvCompactBodyStyle(), maxLines = 1)
            EsvText(summary, style = v.captionTextStyle, color = v.colors.muted, maxLines = 1)
        }
        if (onManage != null) LibraryIconAction(EsvGlyphs.more, stringResource(R.string.flow_libraryscreen_23), onManage, enabled = manageEnabled)
    }
}

/** PPT 18 media tile: clean 4:3 rounded thumbnail with duration badge, borderless title and caption below. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LibraryMediaTile(name: String, duration: String, sizeAndResolution: String, savedTime: String, multi: Boolean, checked: Boolean,
    enabled: Boolean, onClick: () -> Unit, onLongClick: (() -> Unit)?, thumbnail: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier, incomplete: Boolean = false) {
    val v = LocalEsvVisuals.current
    val selectLabel = stringResource(R.string.library_multi_item, name)
    val openLabel = stringResource(R.string.flow_libraryscreen_27)
    val interaction = if (multi) Modifier.semantics(mergeDescendants = true) {
        role = Role.Checkbox; toggleableState = androidx.compose.ui.state.ToggleableState(checked)
        contentDescription = selectLabel
    } else Modifier
    val thumbShape = RoundedCornerShape(v.corner)
    val durationStyle = v.captionTextStyle.copy(
        fontSize = v.captionTextStyle.fontSize * 0.80f,
        lineHeight = v.captionTextStyle.lineHeight * 0.80f,
    )
    val metaStyle = v.captionTextStyle.copy(
        fontSize = v.captionTextStyle.fontSize * 0.86f,
        lineHeight = v.captionTextStyle.lineHeight * 0.86f,
    )
    Column(modifier.clip(RoundedCornerShape(v.corner))
        .then(interaction)
        .combinedClickable(enabled = enabled, onClickLabel = if (multi) selectLabel else openLabel, onClick = onClick,
            onLongClick = onLongClick)) {
        Box(
            Modifier.fillMaxWidth()
                .aspectRatio(4f / 3f)
                .clip(thumbShape)
                .background(v.colors.elevated, thumbShape)
                .border(if (checked) 2.dp else v.borderWidth, if (checked) v.colors.accent else v.colors.border.copy(alpha = 0.14f), thumbShape),
            contentAlignment = Alignment.Center,
        ) {
            thumbnail(Modifier.fillMaxSize())
            Box(Modifier.align(Alignment.BottomEnd).padding(4.dp)
                .background(esvDurationPillBg(), RoundedCornerShape(v.corner))
                .padding(horizontal = 4.dp, vertical = 1.dp)) {
                EsvText(duration, style = durationStyle, color = esvDurationPillFg(), maxLines = 1)
            }
            if (multi) Box(Modifier.align(Alignment.TopEnd).padding(4.dp).size(22.dp)
                .background(if (checked) v.colors.accent else v.colors.bg.copy(alpha = .7f), CircleShape)
                .border(v.borderWidth.coerceAtLeast(1.dp), if (checked) v.colors.accent else v.colors.border, CircleShape),
                contentAlignment = Alignment.Center) {
                if (checked) Icon(EsvGlyphs.check, null, Modifier.size(14.dp), tint = v.colors.onAccent)
            }
        }
        Column(Modifier.fillMaxWidth().padding(top = 4.dp, start = 2.dp, end = 2.dp, bottom = 2.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp)) {
            EsvText(name, style = esvChipStyle(), color = if (incomplete) v.colors.error else v.colors.text, maxLines = 1)
            val metaLine = if (incomplete) "$sizeAndResolution · ${stringResource(R.string.lib5_incomplete_download)}" else sizeAndResolution
            EsvText(metaLine, style = metaStyle, color = if (incomplete) v.colors.error else v.colors.muted, maxLines = 1)
            EsvText(savedTime, style = metaStyle, color = v.colors.muted, maxLines = 1)
        }
    }
}

/** Horizontal media list row with 16:9 thumbnail, duration badge, title, size/resolution and saved time. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LibraryMediaListRow(
    name: String,
    duration: String,
    sizeAndResolution: String,
    savedTime: String,
    multi: Boolean,
    checked: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)?,
    thumbnail: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
    incomplete: Boolean = false,
    onMore: (() -> Unit)? = null,
) {
    val v = LocalEsvVisuals.current
    val selectLabel = stringResource(R.string.library_multi_item, name)
    val openLabel = stringResource(R.string.flow_libraryscreen_27)
    val interaction = if (multi) Modifier.semantics(mergeDescendants = true) {
        role = Role.Checkbox; toggleableState = androidx.compose.ui.state.ToggleableState(checked)
        contentDescription = selectLabel
    } else Modifier
    val thumbShape = RoundedCornerShape(v.corner)
    val durationStyle = v.captionTextStyle.copy(
        fontSize = v.captionTextStyle.fontSize * 0.78f,
        lineHeight = v.captionTextStyle.lineHeight * 0.78f,
    )
    Row(
        modifier.fillMaxWidth()
            .clip(RoundedCornerShape(v.cardCorner))
            .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
            .border(
                if (checked) 2.dp else v.borderWidth,
                if (checked) v.colors.accent else esvCardBorderColor(),
                RoundedCornerShape(v.cardCorner),
            )
            .then(interaction)
            .combinedClickable(
                enabled = enabled,
                onClickLabel = if (multi) selectLabel else openLabel,
                onClick = onClick,
                onLongClick = onLongClick,
            )
            .padding(v.spacingSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
    ) {
        Box(
            Modifier.width(108.dp)
                .aspectRatio(16f / 9f)
                .clip(thumbShape)
                .background(v.colors.elevated, thumbShape)
                .border(v.borderWidth, v.colors.border.copy(alpha = 0.14f), thumbShape),
            contentAlignment = Alignment.Center,
        ) {
            thumbnail(Modifier.fillMaxSize())
            Box(
                Modifier.align(Alignment.BottomEnd).padding(3.dp)
                    .background(esvDurationPillBg(), RoundedCornerShape(v.corner))
                    .padding(horizontal = 4.dp, vertical = 1.dp),
            ) {
                EsvText(duration, style = durationStyle, color = esvDurationPillFg(), maxLines = 1)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            EsvText(name, style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Medium), color = if (incomplete) v.colors.error else v.colors.text, maxLines = 1)
            val metaLine = if (incomplete) "$sizeAndResolution · ${stringResource(R.string.lib5_incomplete_download)}" else sizeAndResolution
            EsvText(metaLine, style = v.captionTextStyle, color = if (incomplete) v.colors.error else v.colors.muted, maxLines = 1)
            EsvText(savedTime, style = v.captionTextStyle, color = v.colors.muted, maxLines = 1)
        }
        if (multi) {
            Box(
                Modifier.size(22.dp)
                    .background(if (checked) v.colors.accent else v.colors.bg.copy(alpha = .7f), CircleShape)
                    .border(v.borderWidth.coerceAtLeast(1.dp), if (checked) v.colors.accent else v.colors.border, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                if (checked) Icon(EsvGlyphs.check, null, Modifier.size(14.dp), tint = v.colors.onAccent)
            }
        } else if (onMore != null) {
            IconButton(
                onClick = onMore,
                enabled = enabled,
                modifier = Modifier.size(32.dp),
            ) {
                Icon(EsvGlyphs.more, stringResource(R.string.lib5_more), Modifier.size(16.dp), tint = v.colors.muted)
            }
        } else {
            Icon(EsvGlyphs.more, null, Modifier.size(16.dp), tint = v.colors.muted)
        }
    }
}

/** Explicit scenic placeholder when no thumbnail module or request exists; never media pixels. */
@Composable
internal fun LibraryThumbnailPlaceholder(modifier: Modifier = Modifier, compact: Boolean = false) {
    val v = LocalEsvVisuals.current
    val skyBrush = Brush.verticalGradient(listOf(v.colors.surface, v.colors.accent.copy(alpha = 0.22f)))
    val waveBack = v.colors.accent.copy(alpha = 0.20f)
    val waveFront = v.colors.accent.copy(alpha = 0.36f)
    Box(modifier.fillMaxSize().background(skyBrush), contentAlignment = Alignment.Center) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            val back = Path().apply {
                moveTo(0f, h * 0.52f)
                cubicTo(w * 0.30f, h * 0.36f, w * 0.66f, h * 0.68f, w, h * 0.44f)
                lineTo(w, h); lineTo(0f, h); close()
            }
            drawPath(back, color = waveBack)
            val front = Path().apply {
                moveTo(0f, h * 0.72f)
                cubicTo(w * 0.36f, h * 0.84f, w * 0.72f, h * 0.58f, w, h * 0.68f)
                lineTo(w, h); lineTo(0f, h); close()
            }
            drawPath(front, color = waveFront)
        }
        Box(
            Modifier.then(if (compact) Modifier else Modifier.padding(bottom = 14.dp))
                .size(if (compact) 22.dp else 28.dp)
                .background(v.colors.surface.copy(alpha = 0.84f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(EsvGlyphs.play, null, Modifier.size(if (compact) 11.dp else 14.dp), tint = v.colors.accent)
        }
    }
}

/** PPT 18 selection bar; replaces normal navigation actions while selection is active. */
@Composable
internal fun LibrarySelectionBar(count: Int, interactive: Boolean, transferAvailable: Boolean,
    onMove: () -> Unit, onExport: () -> Unit, onDelete: () -> Unit, onCancel: () -> Unit,
    menu: @Composable (dismiss: () -> Unit) -> Unit, modifier: Modifier = Modifier,
    onTrimBlackBorders: (() -> Unit)? = null, trimBlackBordersEnabled: Boolean = false,
    onCropVideo: (() -> Unit)? = null, cropVideoEnabled: Boolean = false) {
    val v = LocalEsvVisuals.current
    var menuOpen by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth()
        .clip(RoundedCornerShape(v.cardCorner))
        .background(v.colors.elevated, RoundedCornerShape(v.cardCorner))
        .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
        .padding(horizontal = v.spacingSmall, vertical = v.spacingExtraSmall)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            EsvText(stringResource(R.string.lib5_selected, count), style = v.sectionTextStyle, color = v.colors.accent,
                modifier = Modifier.weight(1f).padding(start = v.spacingSmall).semantics { liveRegion = LiveRegionMode.Polite })
            LibraryIconAction(EsvGlyphs.close, stringResource(R.string.library_multi_cancel), onCancel)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            if (onTrimBlackBorders != null) {
                LibraryBarAction(
                    EsvGlyphs.aspectFit,
                    stringResource(R.string.lib_action_trim_black_borders),
                    onTrimBlackBorders,
                    interactive && count > 0 && trimBlackBordersEnabled,
                )
            }
            if (onCropVideo != null) {
                LibraryBarAction(
                    EsvGlyphs.crop,
                    stringResource(R.string.lib_action_crop_video),
                    onCropVideo,
                    interactive && count == 1 && cropVideoEnabled,
                )
            }
            LibraryBarAction(EsvGlyphs.moveTo, stringResource(R.string.lib5_action_move), onMove, interactive && count > 0)
            LibraryBarAction(EsvGlyphs.download, stringResource(R.string.lib5_action_export), onExport, interactive && count > 0 && transferAvailable)
            LibraryBarAction(EsvGlyphs.trash, stringResource(R.string.lib5_action_delete), onDelete, interactive && count > 0)
            Box {
                LibraryBarAction(EsvGlyphs.more, stringResource(R.string.lib5_action_more), { menuOpen = true }, true)
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false },
                    modifier = Modifier.background(v.colors.elevated)) { EsvWindowLocale { menu { menuOpen = false } } }
            }
        }
    }
}

@Composable
private fun LibraryBarAction(icon: ImageVector, label: String, onClick: () -> Unit, enabled: Boolean) {
    val v = LocalEsvVisuals.current
    val tint = if (enabled) v.colors.text else v.colors.muted
    Column(Modifier.widthIn(min = 48.dp).heightIn(min = 52.dp).clip(RoundedCornerShape(v.corner))
        .combinedClickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(v.spacingExtraSmall),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Icon(icon, null, Modifier.size(v.iconSize), tint = tint)
        EsvText(label, style = v.captionTextStyle, color = tint, maxLines = 1)
    }
}

/** A titled group of row actions for the detail panel (PPT 20 "管理操作" / "导出与分享"). */
@Composable
internal fun LibraryActionGroup(title: String?, content: @Composable ColumnScope.() -> Unit) {
    val v = LocalEsvVisuals.current
    Column(verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
        title?.let { EsvText(it, style = v.sectionTextStyle, modifier = Modifier.semantics { heading() }) }
        content()
    }
}

@Composable
internal fun LibraryActionRow(icon: ImageVector, label: String, onClick: () -> Unit, enabled: Boolean = true, destructive: Boolean = false) {
    val v = LocalEsvVisuals.current
    val tint = when { !enabled -> v.colors.muted; destructive -> v.colors.error; else -> v.colors.text }
    val bg = if (destructive) v.colors.error.copy(alpha = 0.08f) else v.colors.surface
    val borderColor = if (destructive) v.colors.error.copy(alpha = 0.35f) else esvCardBorderColor()
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(v.corner))
        .background(bg, RoundedCornerShape(v.corner))
        .border(v.borderWidth, borderColor, RoundedCornerShape(v.corner))
        .combinedClickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = v.spacingMedium, vertical = v.spacingSmall),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
        Icon(icon, null, Modifier.size(v.iconSize), tint = tint)
        EsvText(label, style = v.bodyTextStyle, color = tint, modifier = Modifier.weight(1f))
    }
}

/** The single "plain copy" notice shown before any export (PPT 20 "私密副本"). */
@Composable
internal fun LibraryCopyNotice(text: String) {
    val v = LocalEsvVisuals.current
    Row(Modifier.fillMaxWidth()
        .clip(RoundedCornerShape(v.corner))
        .background(v.colors.accent.copy(alpha = .10f), RoundedCornerShape(v.corner))
        .border(v.borderWidth, v.colors.accent.copy(alpha = 0.35f), RoundedCornerShape(v.corner))
        .padding(v.spacingMedium),
        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        Icon(EsvGlyphs.lock, null, Modifier.size(v.iconSize), tint = v.colors.accent)
        EsvText(text, style = v.captionTextStyle, modifier = Modifier.weight(1f))
    }
}

