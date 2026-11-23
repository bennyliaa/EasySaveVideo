package com.easysavevideo.app.ui

import com.easysavevideo.app.ui.shell.EsvDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*

/** Debug source set only: one collapsed row at the end of Discover; the panels open in a dialog.
 * Closing the dialog disposes them; like leaving Discovery, that cancels an in-flight report export.
 * Release compiles an empty entry with no strings. */
@Composable internal fun DeveloperToolsEntry(content: @Composable () -> Unit) {
    val v = LocalEsvVisuals.current
    var open by rememberSaveable { mutableStateOf(false) }
    TextButton(
        onClick = { open = true },
        modifier = Modifier.heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = v.spacingSmall, vertical = 0.dp),
    ) {
        Icon(EsvGlyphs.tools, contentDescription = null, modifier = Modifier.size(v.iconSize), tint = v.colors.muted)
        Text(stringResource(R.string.developer_tools_show),
            style = v.captionTextStyle.copy(color = v.colors.muted), modifier = Modifier.padding(start = v.spacingSmall))
    }
    if (open) EsvDialog(onDismissRequest = { open = false }) {
        Column(Modifier.fillMaxWidth().heightIn(max = 680.dp).background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
            .padding(v.spacingLarge).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                EsvText(stringResource(R.string.developer_tools_title), style = v.sectionTextStyle, modifier = Modifier.weight(1f))
                TextButton(onClick = { open = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.developer_tools_hide)) }
            }
            content()
        }
    }
}
