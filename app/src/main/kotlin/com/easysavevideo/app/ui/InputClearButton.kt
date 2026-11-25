package com.easysavevideo.app.ui

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R

/** A visible, localized action; its hit target cannot be reduced by a theme token. A text button fits
 * inside the field's trailing slot without covering the outline (UI V1 acceptance). */
@Composable
internal fun InputClearButton(description: Int, enabled: Boolean, onClear: () -> Unit) {
    val label = stringResource(description)
    TextButton(onClick = onClear, enabled = enabled,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp, vertical = 0.dp),
        modifier = Modifier.widthIn(min = 48.dp).heightIn(min = 48.dp).semantics { contentDescription = label },
    ) {
        Text(stringResource(R.string.input_clear))
    }
}
