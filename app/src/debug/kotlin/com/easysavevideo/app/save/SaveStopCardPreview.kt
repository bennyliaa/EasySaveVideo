package com.easysavevideo.app.save

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*

/**
 * Debug-only visual preview of the PPT 26 stop cards (developer tools). It renders the real card with the
 * real advice text but no actions; it creates no task, record, error or notice. Release has an empty stub.
 */
@Composable
internal fun SaveStopCardPreview() {
    val v = LocalEsvVisuals.current
    Column(verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        EsvText(stringResource(R.string.developer_tools_stop_cards), style = v.sectionTextStyle)
        EsvText(stringResource(R.string.developer_tools_stop_cards_note), style = v.captionTextStyle, color = v.colors.muted)
        listOf(SaveFailureAdvice.STORAGE, SaveFailureAdvice.PROTECTED, SaveFailureAdvice.RECORD_AUDIO,
            SaveFailureAdvice.RESTART_REQUIRED).forEach { advice -> SaveStopCard(advice) {} }
    }
}
