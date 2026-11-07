package com.easysavevideo.app.library

import com.easysavevideo.app.ui.shell.EsvDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*
import com.easysavevideo.app.ui.EsvGlyphs
import com.easysavevideo.app.library.share.SharePolicy
import com.easysavevideo.library.MediaItem
import com.easysavevideo.library.MediaReadRef

enum class LibraryExportDestination { GALLERY, FILES, SHARE }

/** Foreground, exact-version choice only. It carries no system permission or stored destination. */
internal fun exportSelectionIsCurrent(reference: MediaReadRef, items: List<MediaItem>, foreground: Boolean): Boolean =
    foreground && items.any { it.lifecycle == com.easysavevideo.library.MediaLifecycle.READY && it.readRef() == reference }

internal fun exportShareEligible(item: MediaItem): Boolean = item.sizeBytes in 1..SharePolicy.MAX_COPY_BYTES

/**
 * Explicit export confirmation (PPT 20 "明确导出"). With [preferred] the dialog confirms that one
 * destination; the user can still choose another. Nothing is written until a destination is chosen.
 */
@Composable
internal fun LibraryExportDialog(
    item: MediaItem,
    enabled: Boolean,
    onChoose: (LibraryExportDestination) -> Unit,
    onDismiss: () -> Unit,
    preferred: LibraryExportDestination? = null,
) {
    val v = LocalEsvVisuals.current
    var focused by remember(item.itemId, preferred) { mutableStateOf(preferred) }
    EsvDialog(onDismissRequest = onDismiss) {
        Column(Modifier.widthIn(max = 680.dp).fillMaxWidth().heightIn(max = 720.dp)
            .background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
            .verticalScroll(rememberScrollState()).padding(v.spacingLarge),
            verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
            EsvText(stringResource(R.string.lib5_export_title), style = v.titleTextStyle)
            EsvText(item.displayName, maxLines = 2)
            EsvText(stringResource(R.string.lib5_export_meta, libraryBytes(item.sizeBytes)), style = v.captionTextStyle, color = v.colors.muted)
            EsvText(stringResource(R.string.lib5_export_scope), style = v.captionTextStyle)
            val shown = focused?.let { listOf(it) } ?: LibraryExportDestination.entries
            for (destination in shown) {
                val (icon, label, note) = when (destination) {
                    LibraryExportDestination.GALLERY -> Triple(EsvGlyphs.image, R.string.lib5_export_gallery, stringResource(R.string.lib5_export_gallery_note))
                    LibraryExportDestination.FILES -> Triple(EsvGlyphs.file, R.string.lib5_export_files, stringResource(R.string.lib5_export_files_note))
                    LibraryExportDestination.SHARE -> Triple(EsvGlyphs.share, R.string.lib5_export_share, stringResource(R.string.lib5_export_share_note,
                        libraryBytes(SharePolicy.MAX_COPY_BYTES), SharePolicy.MAX_COPIES, libraryBytes(SharePolicy.MAX_TOTAL_BYTES), SharePolicy.MAX_OPENS))
                }
                val allowed = enabled && (destination != LibraryExportDestination.SHARE || exportShareEligible(item))
                if (focused == null) LibraryActionRow(icon, stringResource(label), { onChoose(destination) }, enabled = allowed)
                else EsvText(stringResource(label), style = v.sectionTextStyle)
                EsvText(note, style = v.captionTextStyle, color = v.colors.muted)
                if (destination == LibraryExportDestination.SHARE && !exportShareEligible(item))
                    EsvText(stringResource(R.string.lib5_export_share_too_large), style = v.captionTextStyle, color = v.colors.error)
            }
            LibraryCopyNotice(stringResource(R.string.lib5_export_copy_note))
            focused?.let { destination ->
                EsvButton(stringResource(R.string.lib5_export_confirm), { onChoose(destination) },
                    enabled = enabled && (destination != LibraryExportDestination.SHARE || exportShareEligible(item)), modifier = Modifier.fillMaxWidth())
                EsvButton(stringResource(R.string.lib5_export_other), { focused = null }, modifier = Modifier.fillMaxWidth())
            }
            EsvButton(stringResource(R.string.lib5_export_cancel), onDismiss, modifier = Modifier.fillMaxWidth())
        }
    }
}
