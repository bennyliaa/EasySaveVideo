package com.easysavevideo.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.discovery.*
import com.easysavevideo.app.theme.*
import com.easysavevideo.app.ui.shell.EsvDialog
import com.easysavevideo.commons.maintenance.ProviderRepositorySnapshot
import kotlinx.coroutines.delay

private class ProviderManagementConfirmation(val operation: ProviderManagementOperation, val snapshot: ProviderRepositorySnapshot)

/** Consumer-facing source management screen. */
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
    val enableCommons: (Boolean) -> Unit = { enabled -> if (idle()) onEnableCommons(enabled) }
    val back = { if (idle()) onBack() }
    @Suppress("UNUSED_VARIABLE")
    val retainedCallbacks = onRefresh to declarativeStatus
    LaunchedEffect(actions, state.active, confirmation, searxngDialogOpen) {
        if (!state.active || confirmation != null || searxngDialogOpen) return@LaunchedEffect
        while (true) { delay(5_000); if (idle()) latestRefresh() }
    }
    val snapshot = state.snapshot
    LaunchedEffect(actions, state.active, snapshot?.generation, snapshot?.pendingVersion, snapshot?.canRollback, snapshot?.canRejectCandidate) {
        confirmation = null
    }
    BackHandler { if (confirmation != null) confirmation = null else back() }
    val toggleAllowed = configuration.contactConfigured && canToggleCommons && state.active && idle()
    EsvBackdrop(Modifier.fillMaxSize()) {
        BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding()) {
            val wide = maxWidth >= 840.dp
            Column(
                Modifier.fillMaxSize()
                    .padding(
                        horizontal = if (wide) v.spacingMedium else v.spacingCompact,
                        vertical = if (wide) v.spacingMedium else v.spacingSmall,
                    )
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(if (wide) v.spacingMedium else v.spacingSmall),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                ) {
                    IconButton(onClick = back, enabled = idle(), modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
                        Icon(
                            EsvGlyphs.chevronStart,
                            contentDescription = stringResource(R.string.provider_dialog_1),
                            modifier = Modifier.size(v.iconSize),
                            tint = if (idle()) v.colors.text else v.colors.muted,
                        )
                    }
                    EsvText(stringResource(R.string.provider_dialog_0), style = v.titleTextStyle, modifier = Modifier.weight(1f))
                }
                Column(
                    Modifier.fillMaxWidth()
                        .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
                        .border(v.borderWidth, esvCardBorderColor(commonsEnabled), RoundedCornerShape(v.cardCorner))
                        .padding(v.spacingCompact),
                    verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
                ) {
                    Row(
                        Modifier.fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .toggleable(
                                value = commonsEnabled,
                                enabled = toggleAllowed,
                                role = Role.Switch,
                                onValueChange = enableCommons,
                            ),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            EsvText(stringResource(R.string.provider_dialog_2), style = esvSubheadingStyle())
                            EsvText(
                                stringResource(if (commonsEnabled) R.string.searxng_settings_enabled else R.string.searxng_settings_disabled),
                                style = v.captionTextStyle,
                                color = if (commonsEnabled) v.colors.accent else v.colors.muted,
                            )
                        }
                        Switch(checked = commonsEnabled, onCheckedChange = null, enabled = toggleAllowed)
                    }
                    if (view.canRejectCandidate) {
                        EsvDestructiveButton(
                            stringResource(R.string.provider_dialog_17),
                            onClick = { confirm(ProviderManagementOperation.REJECT_CANDIDATE) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (view.canRollback) {
                        EsvSecondaryButton(
                            stringResource(R.string.provider_dialog_18),
                            onClick = { confirm(ProviderManagementOperation.ROLLBACK) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                SearxngSourceSettings(sourceSettings, canAct = canAct,
                    canStart = sourceCanStart, onDialogChanged = sourceDialogChanged)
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
            Column(
                Modifier.fillMaxWidth().heightIn(max = 620.dp)
                    .background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
                    .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
                    .padding(v.spacingLarge).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(v.spacingMedium),
            ) {
                EsvText(
                    if (action == ProviderManagementOperation.REJECT_CANDIDATE)
                        stringResource(R.string.provider_dialog_4, prompt.snapshot.pendingVersion?.toString() ?: stringResource(R.string.discovery_copy_94))
                    else stringResource(R.string.provider_dialog_5),
                    style = v.titleTextStyle,
                )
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
