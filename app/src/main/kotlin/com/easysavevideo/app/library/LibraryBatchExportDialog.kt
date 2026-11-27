package com.easysavevideo.app.library

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*
import com.easysavevideo.app.ui.EsvGlyphs

@Composable
internal fun LibraryBatchExportDialog(
    selection: LibraryBatchSelection,
    current: Boolean,
    enabled: Boolean,
    onChoose: (LibraryExportDestination) -> Unit,
    onDismiss: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    LibraryDialog(onDismiss) {
        // LibraryDialog owns the bounded scroll viewport. A second vertical scroll
        // would receive its parent's infinite content height and fail measurement.
        Column(verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            EsvText(stringResource(R.string.lib5_export_title), style = v.titleTextStyle)
            EsvText(
                stringResource(R.string.lib5_selected, selection.items.size),
                style = v.captionTextStyle,
                color = v.colors.muted,
            )
            if (!current) {
                EsvText(stringResource(R.string.library_batch_transfer_stale), color = v.colors.error)
            }
            val interactive = enabled && current
            LibraryActionRow(
                icon = EsvGlyphs.image,
                label = stringResource(R.string.lib5_export_gallery),
                onClick = { onChoose(LibraryExportDestination.GALLERY) },
                enabled = interactive,
            )
            LibraryActionRow(
                icon = EsvGlyphs.file,
                label = stringResource(R.string.lib5_export_files),
                onClick = { onChoose(LibraryExportDestination.FILES) },
                enabled = interactive,
            )
            LibraryActionRow(
                icon = EsvGlyphs.lock,
                label = stringResource(R.string.sbox_lib_export_safebox),
                onClick = { onChoose(LibraryExportDestination.SAFEBOX) },
                enabled = interactive,
            )
            EsvSecondaryButton(
                stringResource(R.string.lib5_export_cancel),
                onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
