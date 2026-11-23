package com.easysavevideo.app.ui

import com.easysavevideo.app.ui.shell.EsvDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import com.easysavevideo.app.R
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.discovery.*
import com.easysavevideo.app.theme.*
import com.easysavevideo.commons.maintenance.ProviderRepositorySnapshot
import kotlinx.coroutines.delay

private class ProviderManagementConfirmation(val operation: ProviderManagementOperation, val snapshot: ProviderRepositorySnapshot)

/** Real local repository state. All colors, type, controls, icons and spacing use SkinKit snapshots. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ProviderManagementScreen(
    state: ProviderManagementState,
    configuration: ProviderManagementConfiguration,
    commonsEnabled: Boolean,
    sourceSettings: SearxngConfigurationController,
    canAct: () -> Boolean,
    canToggleCommons: Boolean,
    onEnableCommons: (Boolean) -> Unit,
    onRefresh: () -> Unit,
    onAutoRefresh: () -> Unit,
    onRejectCandidate: () -> Unit,
    onRollback: () -> Unit,
    onBack: () -> Unit,
    declarativeStatus: DeclarativeProviderHostStatus = DeclarativeProviderRegistration.status(),
) {
    val v = LocalEsvVisuals.current
    val resources = LocalContext.current.resources
    val text = ProviderCopyText { key, args -> resources.getString(key.resource, *args) }
    val view = ProviderManagementPresentationPolicy.present(state, configuration, commonsEnabled, text)
    val actions = remember(canAct) { CapturedPrivateActions(false, { true }, canAct) }
    DisposableEffect(actions) { onDispose { actions.close() } }
    var confirmation by remember(actions) { mutableStateOf<ProviderManagementConfirmation?>(null) }
    var searxngDialogOpen by remember(actions) { mutableStateOf(false) }
    val sourceCanStart = remember(actions) {
        { actions.isCurrent() && confirmation == null && !searxngDialogOpen }
    }
    val sourceDialogChanged: (Boolean) -> Unit = remember(actions) { { open -> searxngDialogOpen = open } }
    val latestState by rememberUpdatedState(state)
    val latestRefresh by rememberUpdatedState(onAutoRefresh)
    fun idle() = actions.isCurrent() && confirmation == null && !searxngDialogOpen
    val confirm: (ProviderManagementOperation) -> Unit = { operation ->
        if (idle()) latestState.snapshot?.let { confirmation = ProviderManagementConfirmation(operation, it) }
    }
    val refresh = { if (idle()) onRefresh() }
    val enableCommons: (Boolean) -> Unit = { enabled -> if (idle()) onEnableCommons(enabled) }
    val back = { if (idle()) onBack() }
    LaunchedEffect(actions, state.active, confirmation, searxngDialogOpen) {
        if (!state.active || confirmation != null || searxngDialogOpen) return@LaunchedEffect
        while (true) { delay(5_000); if (idle()) latestRefresh() }
    }
    val snapshot = state.snapshot
    LaunchedEffect(actions, state.active, snapshot?.generation, snapshot?.pendingVersion, snapshot?.canRollback, snapshot?.canRejectCandidate) {
        confirmation = null
    }
    BackHandler { if (confirmation != null) confirmation = null else back() }
    EsvBackdrop(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding()) {
            val wide = maxWidth >= 840.dp
            Column(Modifier.fillMaxSize()
                .padding(horizontal = if (wide) v.spacingMedium else v.spacingCompact, vertical = if (wide) v.spacingMedium else v.spacingSmall)
                .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(if (wide) v.spacingMedium else v.spacingSmall)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                    IconButton(onClick = back, enabled = idle(), modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
                        Icon(EsvGlyphs.chevronStart, contentDescription = stringResource(R.string.provider_dialog_1),
                            modifier = Modifier.size(v.iconSize), tint = if (idle()) v.colors.text else v.colors.muted)
                    }
                    EsvText(stringResource(R.string.provider_dialog_0), style = v.titleTextStyle, modifier = Modifier.weight(1f))
                }
                Column(Modifier.fillMaxWidth()
                    .background(if (wide) v.colors.elevated else v.colors.accent.copy(alpha = 0.08f), RoundedCornerShape(v.cardCorner))
                    .border(v.borderWidth, if (wide) esvCardBorderColor() else v.colors.accent.copy(alpha = 0.24f), RoundedCornerShape(v.cardCorner))
                    .padding(if (wide) v.spacingMedium else v.spacingCompact),
                    verticalArrangement = Arrangement.spacedBy(if (wide) v.spacingSmall else v.spacingExtraSmall)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                        if (!wide) Icon(EsvGlyphs.info, contentDescription = null, modifier = Modifier.size(18.dp), tint = v.colors.accent)
                        EsvText(stringResource(R.string.provider_dialog_2), style = if (wide) v.sectionTextStyle else esvSubheadingStyle(), maxLines = 2, modifier = Modifier.weight(1f))
                    }
                    EsvText(view.summary, style = if (wide) v.bodyTextStyle else esvCompactBodyStyle())
                    EsvText(stringResource(R.string.provider_dialog_3), style = v.captionTextStyle, color = v.colors.muted)
                    EsvText(stringResource(R.string.set6_sources_isolation), style = v.captionTextStyle, color = v.colors.muted)
                    view.notice?.let { EsvText(it, style = v.captionTextStyle, color = v.colors.muted,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                }
                if (wide) {
                    // PPT 22: online update checks do not exist in this version; shown disabled with the reason.
                    Column(Modifier.fillMaxWidth()
                        .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
                        .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                        .padding(v.spacingCompact),
                        verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                            verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                            EsvButton(stringResource(R.string.set6_check_updates), onClick = {}, enabled = false)
                            EsvButton(stringResource(R.string.set6_update_all), onClick = {}, enabled = false)
                        }
                        EsvText(stringResource(R.string.set6_updates_unavailable), style = v.captionTextStyle, color = v.colors.muted)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
                            ConfigurationSection(view, configuration, commonsEnabled, canToggleCommons && state.active && idle(),
                                enableCommons)
                            VersionSection(view, state, refresh, onConfirm = confirm)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
                            HealthSection(view)
                            QuarantineSection(view, state.snapshot != null)
                        }
                    }
                    EsvText(stringResource(R.string.provider_copy_4), style = v.captionTextStyle, color = v.colors.muted)
                    SearxngSourceSettings(sourceSettings, canAct = canAct,
                        canStart = sourceCanStart, onDialogChanged = sourceDialogChanged)
                } else {
                    SearxngSourceSettings(sourceSettings, canAct = canAct,
                        canStart = sourceCanStart, onDialogChanged = sourceDialogChanged)
                    // PPT 22: online update checks do not exist in this version; shown disabled with the reason.
                    Column(Modifier.fillMaxWidth()
                        .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
                        .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                        .padding(v.spacingCompact),
                        verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                            verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                            EsvButton(stringResource(R.string.set6_check_updates), onClick = {}, enabled = false)
                            EsvButton(stringResource(R.string.set6_update_all), onClick = {}, enabled = false)
                        }
                        EsvText(stringResource(R.string.set6_updates_unavailable), style = v.captionTextStyle, color = v.colors.muted)
                    }
                    ConfigurationSection(view, configuration, commonsEnabled, canToggleCommons && state.active && idle(),
                        enableCommons)
                    VersionSection(view, state, refresh, onConfirm = confirm)
                    HealthSection(view)
                    QuarantineSection(view, state.snapshot != null)
                    DeclarativeProviderSection(declarativeStatus)
                    EsvText(stringResource(R.string.provider_copy_4), style = v.captionTextStyle, color = v.colors.muted)
                }
            }
        }
    }
    confirmation?.let { prompt ->
        val action = prompt.operation
        fun current() = actions.isCurrent() && confirmation === prompt && latestState.active &&
            !latestState.busy && latestState.snapshot == prompt.snapshot
        val allowed = current() && when (action) {
            ProviderManagementOperation.REJECT_CANDIDATE -> view.canRejectCandidate
            ProviderManagementOperation.ROLLBACK -> view.canRollback
            ProviderManagementOperation.INSPECT -> false
        }
        EsvDialog(onDismissRequest = { if (confirmation === prompt) confirmation = null }) {
            Column(Modifier.fillMaxWidth().heightIn(max = 620.dp)
                .background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
                .padding(v.spacingLarge).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
                EsvText(if (action == ProviderManagementOperation.REJECT_CANDIDATE) stringResource(R.string.provider_dialog_4, prompt.snapshot.pendingVersion?.toString() ?: stringResource(R.string.discovery_copy_94)) else stringResource(R.string.provider_dialog_5),
                    style = v.titleTextStyle)
                EsvText(if (action == ProviderManagementOperation.REJECT_CANDIDATE)
                    stringResource(R.string.provider_dialog_6)
                    else stringResource(R.string.provider_dialog_7))
                EsvText(stringResource(R.string.provider_copy_3), style = v.captionTextStyle, color = v.colors.muted)
                EsvButton(stringResource(R.string.provider_dialog_8), enabled = allowed, onClick = {
                    if (current() && allowed) {
                        confirmation = null
                        if (action == ProviderManagementOperation.REJECT_CANDIDATE) onRejectCandidate() else onRollback()
                    }
                }, modifier = Modifier.fillMaxWidth())
                EsvSecondaryButton(stringResource(R.string.provider_dialog_9), onClick = { if (confirmation === prompt) confirmation = null }, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ConfigurationSection(view: ProviderManagementPresentation, configuration: ProviderManagementConfiguration,
    enabled: Boolean, canToggle: Boolean, onEnable: (Boolean) -> Unit) {
    ProviderSection(stringResource(R.string.provider_dialog_10), view.configuration) {
        if (configuration.contactConfigured) EsvButton(stringResource(R.string.provider_dialog_13, if (enabled) stringResource(R.string.provider_dialog_11) else stringResource(R.string.provider_dialog_12)),
            onClick = { onEnable(!enabled) }, enabled = canToggle, modifier = Modifier.fillMaxWidth())
        EsvText(stringResource(R.string.provider_dialog_14), style = LocalEsvVisuals.current.captionTextStyle, color = LocalEsvVisuals.current.colors.muted)
    }
}

@Composable
private fun VersionSection(view: ProviderManagementPresentation, state: ProviderManagementState,
    onRefresh: () -> Unit, onConfirm: (ProviderManagementOperation) -> Unit) {
    val v = LocalEsvVisuals.current
    ProviderSection(stringResource(R.string.provider_dialog_15), view.versions) {
        EsvSecondaryButton(stringResource(R.string.provider_dialog_16), onClick = onRefresh, enabled = state.active && !state.busy, modifier = Modifier.fillMaxWidth())
        if (view.canRejectCandidate) EsvDestructiveButton(stringResource(R.string.provider_dialog_17),
            onClick = { onConfirm(ProviderManagementOperation.REJECT_CANDIDATE) }, modifier = Modifier.fillMaxWidth())
        if (view.canRollback) EsvSecondaryButton(stringResource(R.string.provider_dialog_18),
            onClick = { onConfirm(ProviderManagementOperation.ROLLBACK) }, modifier = Modifier.fillMaxWidth())
        if (state.snapshot != null && !view.canRejectCandidate && !view.canRollback)
            EsvText(stringResource(R.string.provider_dialog_19), style = v.captionTextStyle, color = v.colors.muted)
        EsvText(stringResource(R.string.provider_copy_3), style = v.captionTextStyle, color = v.colors.muted)
    }
}

@Composable
private fun HealthSection(view: ProviderManagementPresentation) {
    val v = LocalEsvVisuals.current
    ProviderSection(stringResource(R.string.provider_dialog_20), view.health) {
        EsvText(stringResource(R.string.provider_copy_0), style = v.captionTextStyle, color = v.colors.muted)
        EsvText(stringResource(R.string.provider_copy_2), style = v.captionTextStyle, color = v.colors.muted)
    }
}

@Composable
private fun QuarantineSection(view: ProviderManagementPresentation, loaded: Boolean) {
    val v = LocalEsvVisuals.current
    ProviderSection(stringResource(R.string.provider_dialog_21), view.quarantine.ifEmpty {
        listOf(if (loaded) stringResource(R.string.provider_dialog_22) else stringResource(R.string.provider_dialog_23))
    }) {
        EsvText(stringResource(R.string.provider_copy_1), style = v.captionTextStyle, color = v.colors.muted)
    }
}

@Composable
private fun DeclarativeProviderSection(status: DeclarativeProviderHostStatus) {
    val v = LocalEsvVisuals.current
    val presentation = DeclarativeProviderPresentationPolicy.present(status)
    val lines = presentation.lines.map { line ->
        when (line) {
            is DeclarativeProviderLine.Resource -> stringResource(line.resId)
            is DeclarativeProviderLine.TargetCounts -> stringResource(line.resId, line.configured, line.active)
        }
    }
    ProviderSection(stringResource(presentation.titleRes), lines) {
        EsvText(stringResource(presentation.noteRes), style = v.captionTextStyle, color = v.colors.muted)
    }
}

@Composable
private fun ProviderSection(title: String, lines: List<String>, content: @Composable ColumnScope.() -> Unit = {}) {
    val v = LocalEsvVisuals.current
    Column(Modifier.fillMaxWidth()
        .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
        .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
        .padding(v.spacingCompact),
        verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        EsvText(title, style = esvSubheadingStyle())
        lines.forEach { EsvText(it, style = esvCompactBodyStyle()) }
        content()
    }
}
