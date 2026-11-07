package com.easysavevideo.app.library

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
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextAlign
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

/** PPT 18 header: page title with search, select and an overflow menu. */
@Composable
internal fun LibraryHeaderBar(searchOpen: Boolean, onSearch: () -> Unit, selectEnabled: Boolean, onSelect: () -> Unit,
    menu: @Composable (dismiss: () -> Unit) -> Unit) {
    val v = LocalEsvVisuals.current
    var menuOpen by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        EsvText(stringResource(R.string.flow_libraryscreen_0), style = v.titleTextStyle,
            modifier = Modifier.weight(1f).semantics { heading() })
        LibraryIconAction(EsvGlyphs.search, stringResource(if (searchOpen) R.string.lib5_search_close else R.string.lib5_search_open),
            onSearch, active = searchOpen)
        LibraryIconAction(EsvGlyphs.select, stringResource(R.string.lib5_select), onSelect, enabled = selectEnabled)
        Box {
            LibraryIconAction(EsvGlyphs.more, stringResource(R.string.lib5_more), { menuOpen = true })
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false },
                modifier = Modifier.background(v.colors.elevated)) { menu { menuOpen = false } }
        }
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
    Row(Modifier.fillMaxWidth().selectableGroup()) {
        for ((folders, label) in listOf(false to R.string.lib5_tab_videos, true to R.string.lib5_tab_folders)) {
            val isSelected = folders == foldersTab
            Column(Modifier.weight(1f).heightIn(min = 48.dp)
                .selectable(selected = isSelected, enabled = enabled, role = Role.Tab, onClick = { onSelect(folders) }),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                EsvText(stringResource(label), style = v.sectionTextStyle, color = if (isSelected) v.colors.accent else v.colors.muted)
                Spacer(Modifier.height(v.spacingExtraSmall))
                Box(Modifier.width(48.dp).height(3.dp).background(if (isSelected) v.colors.accent else v.colors.bg.copy(alpha = 0f),
                    RoundedCornerShape(v.corner)))
            }
        }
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
    Row(modifier.background(v.colors.surface, RoundedCornerShape(v.cardCorner)).clip(RoundedCornerShape(v.cardCorner))
        .combinedClickable(enabled = enabled, onClickLabel = openLabel, role = Role.Button, onClick = onOpen)
        .padding(start = v.spacingMedium, top = v.spacingSmall, bottom = v.spacingSmall),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).background(v.colors.accent.copy(alpha = .14f), RoundedCornerShape(v.corner)), contentAlignment = Alignment.Center) {
            Icon(EsvGlyphs.library, null, Modifier.size(v.iconSize), tint = v.colors.accent)
        }
        Column(Modifier.weight(1f).padding(horizontal = v.spacingSmall)) {
            EsvText(folder.displayName, style = v.bodyTextStyle, maxLines = 1)
            EsvText(summary, style = v.captionTextStyle, color = v.colors.muted, maxLines = 1)
        }
        if (onManage != null) LibraryIconAction(EsvGlyphs.more, stringResource(R.string.flow_libraryscreen_23), onManage, enabled = manageEnabled)
    }
}

/** PPT 18 media tile: thumbnail with duration badge, selection check, name and size. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LibraryMediaTile(name: String, duration: String, caption: String, multi: Boolean, checked: Boolean,
    enabled: Boolean, onClick: () -> Unit, onLongClick: (() -> Unit)?, thumbnail: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier) {
    val v = LocalEsvVisuals.current
    val selectLabel = stringResource(R.string.library_multi_item, name)
    val openLabel = stringResource(R.string.flow_libraryscreen_27)
    val interaction = if (multi) Modifier.semantics(mergeDescendants = true) {
        role = Role.Checkbox; toggleableState = androidx.compose.ui.state.ToggleableState(checked)
        contentDescription = selectLabel
    } else Modifier
    Column(modifier.clip(RoundedCornerShape(v.cardCorner)).background(v.colors.surface, RoundedCornerShape(v.cardCorner))
        .then(interaction)
        .combinedClickable(enabled = enabled, onClickLabel = if (multi) selectLabel else openLabel, onClick = onClick,
            onLongClick = onLongClick)
        .padding(v.spacingExtraSmall), verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(v.corner))
            .then(if (checked) Modifier.border(2.dp, v.colors.accent, RoundedCornerShape(v.corner)) else Modifier)) {
            thumbnail(Modifier.fillMaxWidth())
            Box(Modifier.align(Alignment.BottomEnd).padding(v.spacingExtraSmall)
                .background(v.colors.bg.copy(alpha = .86f), RoundedCornerShape(v.corner)).padding(horizontal = v.spacingExtraSmall)) {
                EsvText(duration, style = v.captionTextStyle)
            }
            if (multi) Box(Modifier.align(Alignment.TopEnd).padding(v.spacingExtraSmall).size(24.dp)
                .background(if (checked) v.colors.accent else v.colors.bg.copy(alpha = .7f), CircleShape)
                .border(v.borderWidth.coerceAtLeast(1.dp), if (checked) v.colors.accent else v.colors.border, CircleShape),
                contentAlignment = Alignment.Center) {
                if (checked) Icon(EsvGlyphs.check, null, Modifier.size(16.dp), tint = v.colors.onAccent)
            }
        }
        Column(Modifier.padding(horizontal = v.spacingExtraSmall, vertical = v.spacingExtraSmall)) {
            EsvText(name, style = v.bodyTextStyle, maxLines = 1)
            EsvText(caption, style = v.captionTextStyle, color = v.colors.muted, maxLines = 1)
        }
    }
}

/** Explicit placeholder when no thumbnail module or request exists; never media pixels. */
@Composable
internal fun LibraryThumbnailPlaceholder(modifier: Modifier = Modifier) {
    val v = LocalEsvVisuals.current
    Box(modifier.fillMaxWidth().aspectRatio(16f / 9f).background(v.colors.accent.copy(alpha = .10f)), contentAlignment = Alignment.Center) {
        Icon(EsvGlyphs.play, null, Modifier.size(28.dp), tint = v.colors.accent.copy(alpha = .7f))
    }
}

/** PPT 18 selection bar; replaces normal navigation actions while selection is active. */
@Composable
internal fun LibrarySelectionBar(count: Int, interactive: Boolean, transferAvailable: Boolean,
    onMove: () -> Unit, onShare: () -> Unit, onExport: () -> Unit, onDelete: () -> Unit, onCancel: () -> Unit,
    menu: @Composable (dismiss: () -> Unit) -> Unit, modifier: Modifier = Modifier) {
    val v = LocalEsvVisuals.current
    var menuOpen by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().background(v.colors.elevated, RoundedCornerShape(v.cardCorner))
        .padding(horizontal = v.spacingSmall, vertical = v.spacingExtraSmall)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            EsvText(stringResource(R.string.lib5_selected, count), style = v.sectionTextStyle, color = v.colors.accent,
                modifier = Modifier.weight(1f).padding(start = v.spacingSmall).semantics { liveRegion = LiveRegionMode.Polite })
            LibraryIconAction(EsvGlyphs.close, stringResource(R.string.library_multi_cancel), onCancel)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            LibraryBarAction(EsvGlyphs.moveTo, stringResource(R.string.lib5_action_move), onMove, interactive && count > 0)
            LibraryBarAction(EsvGlyphs.share, stringResource(R.string.lib5_action_share), onShare, interactive && count > 0 && transferAvailable)
            LibraryBarAction(EsvGlyphs.download, stringResource(R.string.lib5_action_export), onExport, interactive && count > 0 && transferAvailable)
            LibraryBarAction(EsvGlyphs.trash, stringResource(R.string.lib5_action_delete), onDelete, interactive && count > 0)
            Box {
                LibraryBarAction(EsvGlyphs.more, stringResource(R.string.lib5_action_more), { menuOpen = true }, true)
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false },
                    modifier = Modifier.background(v.colors.elevated)) { menu { menuOpen = false } }
            }
        }
    }
}

@Composable
private fun LibraryBarAction(icon: ImageVector, label: String, onClick: () -> Unit, enabled: Boolean) {
    val v = LocalEsvVisuals.current
    val tint = if (enabled) v.colors.text else v.colors.muted
    Column(Modifier.widthIn(min = 56.dp).heightIn(min = 56.dp).clip(RoundedCornerShape(v.corner))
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
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(v.corner))
        .background(v.colors.bg.copy(alpha = .55f), RoundedCornerShape(v.corner))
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
    Row(Modifier.fillMaxWidth().background(v.colors.accent.copy(alpha = .10f), RoundedCornerShape(v.corner)).padding(v.spacingMedium),
        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        Icon(EsvGlyphs.lock, null, Modifier.size(v.iconSize), tint = v.colors.accent)
        EsvText(text, style = v.captionTextStyle, modifier = Modifier.weight(1f))
    }
}

/**
 * PPT 19 vault lock visual. It is static by construction: it takes no catalog, title, thumbnail or
 * vault state, so it cannot leak private content. Vault stays disabled; the unlock buttons are
 * disabled and the page says plainly that nothing is encrypted yet.
 */
@Composable
internal fun VaultLockedVisual(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val v = LocalEsvVisuals.current
    Column(modifier.fillMaxWidth().padding(v.spacingMedium), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            LibraryIconAction(EsvGlyphs.chevronStart, stringResource(R.string.lib5_vault_back), onBack)
            LibraryAlignedText(stringResource(R.string.lib5_vault_title), style = v.titleTextStyle, textAlignCenter = true,
                modifier = Modifier.weight(1f).semantics { heading() })
            Spacer(Modifier.size(48.dp))
        }
        Spacer(Modifier.height(v.spacingLarge))
        Box(Modifier.size(112.dp).background(v.colors.accent.copy(alpha = .12f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(EsvGlyphs.lock, null, Modifier.size(48.dp), tint = v.colors.accent)
        }
        EsvText(stringResource(R.string.lib5_vault_free), style = v.captionTextStyle, color = v.colors.onAccent,
            modifier = Modifier.background(v.colors.accent, RoundedCornerShape(v.buttonCorner)).padding(horizontal = v.spacingMedium, vertical = v.spacingExtraSmall))
        LibraryAlignedText(stringResource(R.string.lib5_vault_heading), style = v.sectionTextStyle, textAlignCenter = true)
        LibraryAlignedText(stringResource(R.string.lib5_vault_sub), style = v.captionTextStyle, color = v.colors.muted, textAlignCenter = true)
        Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            LibraryActionRow(EsvGlyphs.fingerprint, stringResource(R.string.lib5_vault_biometric), {}, enabled = false)
            LibraryActionRow(EsvGlyphs.lock, stringResource(R.string.lib5_vault_pin), {}, enabled = false)
            LibraryAlignedText(stringResource(R.string.lib5_vault_not_open), style = v.captionTextStyle, color = v.colors.error,
                textAlignCenter = true, modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite })
        }
        Spacer(Modifier.height(v.spacingLarge))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            Icon(EsvGlyphs.lock, null, Modifier.size(18.dp), tint = v.colors.text)
            EsvText(stringResource(R.string.lib5_vault_autolock), style = v.bodyTextStyle)
        }
        LibraryAlignedText(stringResource(R.string.lib5_vault_autolock_sub), style = v.captionTextStyle, color = v.colors.muted, textAlignCenter = true)
    }
}

@Composable
private fun LibraryAlignedText(text: String, style: androidx.compose.ui.text.TextStyle, textAlignCenter: Boolean, modifier: Modifier = Modifier,
    color: androidx.compose.ui.graphics.Color = LocalEsvVisuals.current.colors.text) {
    Text(text, modifier = modifier, style = style.copy(color = color, textAlign = if (textAlignCenter) TextAlign.Center else TextAlign.Start))
}
