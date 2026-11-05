package com.easysavevideo.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*

/** Debug source set only: a collapsed operator entry. Release compiles an empty entry with no strings. */
@Composable internal fun DeveloperToolsEntry(content: @Composable () -> Unit) {
    val v = LocalEsvVisuals.current
    var open by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        TextButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = 48.dp)) {
            Icon(EsvGlyphs.tools, contentDescription = null, tint = v.colors.muted)
            Text(stringResource(if (open) R.string.developer_tools_hide else R.string.developer_tools_show),
                style = v.captionTextStyle.copy(color = v.colors.muted), modifier = Modifier.padding(start = v.spacingSmall))
        }
        // Collapsing disposes the panels; like leaving Discovery, that cancels an in-flight report export.
        if (open) Column(Modifier.fillMaxWidth().background(v.colors.surface, RoundedCornerShape(v.cardCorner)).padding(v.spacingMedium),
            verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            EsvText(stringResource(R.string.developer_tools_title), style = v.sectionTextStyle)
            content()
        }
    }
}
