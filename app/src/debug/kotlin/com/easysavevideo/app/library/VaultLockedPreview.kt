package com.easysavevideo.app.library

import com.easysavevideo.app.ui.shell.EsvDialog
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*
import com.easysavevideo.app.ui.EsvGlyphs

/**
 * Debug-only PPT 19 vault lock preview (developer tools). Vault stays disabled and this is not an
 * entry to it: it takes no parameters, reads no catalog, title, thumbnail or vault state, and its
 * unlock rows are disabled. Locked items are neutral placeholders. Release has an empty stub.
 */
@Composable
internal fun VaultLockedPreviewEntry() {
    val v = LocalEsvVisuals.current
    var open by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        EsvText(stringResource(R.string.developer_tools_vault_preview), style = v.sectionTextStyle)
        EsvText(stringResource(R.string.developer_tools_vault_preview_note), style = v.captionTextStyle, color = v.colors.muted)
        EsvButton(stringResource(R.string.developer_tools_vault_preview_open), { open = true })
    }
    if (open) EsvDialog(onDismissRequest = { open = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        EsvBackdrop(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
                VaultLockedVisual(onBack = { open = false }, modifier = Modifier.widthIn(max = 640.dp))
            }
        }
    }
}

@Composable
private fun VaultLockedVisual(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val v = LocalEsvVisuals.current
    Column(modifier.fillMaxWidth().padding(v.spacingMedium), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(v.spacingCompact)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            LibraryIconAction(EsvGlyphs.chevronStart, stringResource(R.string.developer_tools_vault_back), onBack)
            CenteredText(stringResource(R.string.developer_tools_vault_title), v.titleTextStyle, Modifier.weight(1f).semantics { heading() })
            Spacer(Modifier.size(48.dp))
        }
        Box(Modifier.size(96.dp).background(v.colors.accent.copy(alpha = .12f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(EsvGlyphs.lock, null, Modifier.size(44.dp), tint = v.colors.accent)
        }
        EsvText(stringResource(R.string.developer_tools_vault_free), style = v.captionTextStyle, color = v.colors.onAccent,
            modifier = Modifier.background(v.colors.accent, RoundedCornerShape(v.sheetCorner)).padding(horizontal = v.spacingMedium, vertical = v.spacingExtraSmall))
        CenteredText(stringResource(R.string.developer_tools_vault_heading), esvSubheadingStyle())
        CenteredText(stringResource(R.string.developer_tools_vault_sub), v.captionTextStyle, color = v.colors.muted)
        // Neutral placeholders: never a real title or thumbnail.
        Row(Modifier.widthIn(max = 420.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            repeat(3) { LockedPlaceholderTile(Modifier.weight(1f)) }
        }
        Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            LibraryActionRow(EsvGlyphs.fingerprint, stringResource(R.string.developer_tools_vault_biometric), {}, enabled = false)
            LibraryActionRow(EsvGlyphs.lock, stringResource(R.string.developer_tools_vault_pin), {}, enabled = false)
            CenteredText(stringResource(R.string.developer_tools_vault_not_open), v.captionTextStyle, color = v.colors.error,
                modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite })
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            Icon(EsvGlyphs.lock, null, Modifier.size(18.dp), tint = v.colors.text)
            EsvText(stringResource(R.string.developer_tools_vault_autolock), style = esvCompactBodyStyle())
        }
    }
}

@Composable
private fun LockedPlaceholderTile(modifier: Modifier) {
    val v = LocalEsvVisuals.current
    Column(
        modifier.clip(RoundedCornerShape(v.cardCorner))
            .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
            .padding(v.spacingSmall),
        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(v.colors.muted.copy(alpha = .18f), RoundedCornerShape(v.corner)),
            contentAlignment = Alignment.Center) { Icon(EsvGlyphs.lock, null, Modifier.size(20.dp), tint = v.colors.muted) }
        Box(Modifier.fillMaxWidth(.8f).height(8.dp).background(v.colors.muted.copy(alpha = .25f), RoundedCornerShape(v.corner)))
        Box(Modifier.fillMaxWidth(.5f).height(8.dp).background(v.colors.muted.copy(alpha = .18f), RoundedCornerShape(v.corner)))
    }
}

@Composable
private fun CenteredText(text: String, style: androidx.compose.ui.text.TextStyle, modifier: Modifier = Modifier,
    color: androidx.compose.ui.graphics.Color = LocalEsvVisuals.current.colors.text) {
    Text(text, modifier = modifier, style = style.copy(color = color, textAlign = TextAlign.Center))
}
