package com.easysavevideo.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.EsvText
import com.easysavevideo.app.theme.LocalEsvVisuals

/** Lazy-grid key of the leading full-span status area; result keys are fingerprints and never take this form. */
internal const val DISCOVERY_STATUS_ITEM_KEY = "esv:discovery-status"
/** The status area is the only item rendered before the first result. */
internal const val DISCOVERY_STATUS_LEADING_ITEMS = 1

/** Plan C (manager-approved 2026-11-07): how the Discover header shows its inputs. Layout only. */
internal enum class DiscoveryHeaderMode { FULL, COLLAPSED, EXPANDED }

/**
 * Collapse only when the measured inputs do not fit the header cap (large text), and only after a search was
 * applied: a new tab or a page with no applied query always shows the full inputs, so first use sees them.
 * An unmeasured header is shown in full (that is how it gets measured).
 */
internal fun discoveryHeaderMode(measuredInputHeightDp: Float?, capDp: Float, hasSubmittedQuery: Boolean,
    newTab: Boolean, userExpanded: Boolean): DiscoveryHeaderMode = when {
    newTab || !hasSubmittedQuery || measuredInputHeightDp == null || !measuredInputHeightDp.isFinite() ||
        !capDp.isFinite() || measuredInputHeightDp <= capDp -> DiscoveryHeaderMode.FULL
    userExpanded -> DiscoveryHeaderMode.EXPANDED
    else -> DiscoveryHeaderMode.COLLAPSED
}

/** One row of at least 48dp: the applied query (display only, never logged) and an Edit search action. */
@Composable
internal fun DiscoveryCollapsedHeader(appliedQuery: String, onEdit: () -> Unit) {
    val v = LocalEsvVisuals.current
    val description = stringResource(R.string.discovery_header_edit_description, appliedQuery)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).background(v.colors.surface, RoundedCornerShape(v.corner))
        .padding(horizontal = v.spacingSmall).semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically) {
        Icon(EsvGlyphs.search, contentDescription = null, tint = v.colors.muted)
        EsvText(appliedQuery, style = v.bodyTextStyle, maxLines = 1,
            modifier = Modifier.weight(1f).padding(horizontal = v.spacingSmall))
        TextButton(onClick = onEdit, modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = description }) {
            Text(stringResource(R.string.discovery_header_edit))
        }
    }
}
