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

enum class LibraryExportDestination { GALLERY, FILES, SHARE, SAFEBOX }

/** Foreground, exact-version choice only. It carries no system permission or stored destination. */
internal fun exportSelectionIsCurrent(reference: MediaReadRef, items: List<MediaItem>, foreground: Boolean): Boolean =
    foreground && items.any { it.lifecycle == com.easysavevideo.library.MediaLifecycle.READY && it.readRef() == reference }

internal fun exportShareEligible(item: MediaItem): Boolean = item.sizeBytes in 1..SharePolicy.MAX_COPY_BYTES

/**
 * Concise explicit export dialog without system share or verbose descriptions.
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
    val initialFocused = preferred?.takeIf { it != LibraryExportDestination.SHARE }
    var focused by remember(item.itemId, initialFocused) { mutableStateOf(initialFocused) }
    val availableDestinations = listOf(
        LibraryExportDestination.GALLERY,
        LibraryExportDestination.FILES,
        LibraryExportDestination.SAFEBOX,
    )
    EsvDialog(onDismissRequest = onDismiss) {
        Column(
            Modifier.widthIn(max = 520.dp).fillMaxWidth().heightIn(max = 720.dp)
                .background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
                .verticalScroll(rememberScrollState()).padding(v.spacingLarge),
            verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
        ) {
            EsvText(stringResource(R.string.lib5_export_title), style = v.titleTextStyle)
            EsvText(
                "${item.displayName} (${libraryBytes(item.sizeBytes)})",
                style = v.captionTextStyle,
                color = v.colors.muted,
                maxLines = 2,
            )
            val shown = focused?.let { listOf(it) } ?: availableDestinations
            for (destination in shown) {
                val (icon, label) = when (destination) {
                    LibraryExportDestination.GALLERY -> EsvGlyphs.image to R.string.lib5_export_gallery
                    LibraryExportDestination.FILES -> EsvGlyphs.file to R.string.lib5_export_files
                    LibraryExportDestination.SAFEBOX -> EsvGlyphs.lock to R.string.sbox_lib_export_safebox
                    LibraryExportDestination.SHARE -> EsvGlyphs.share to R.string.lib5_export_share
                }
                if (focused == null) {
                    LibraryActionRow(icon, stringResource(label), { onChoose(destination) }, enabled = enabled)
                } else {
                    EsvText(stringResource(label), style = v.sectionTextStyle)
                }
            }
            focused?.let { destination ->
                LibraryCopyNotice(stringResource(R.string.lib5_export_copy_note))
                EsvButton(stringResource(R.string.lib5_export_confirm), { onChoose(destination) },
                    enabled = enabled, modifier = Modifier.fillMaxWidth())
                EsvSecondaryButton(stringResource(R.string.lib5_export_other), { focused = null }, modifier = Modifier.fillMaxWidth())
            }
            EsvSecondaryButton(stringResource(R.string.lib5_export_cancel), onDismiss, modifier = Modifier.fillMaxWidth())
        }
    }
}
