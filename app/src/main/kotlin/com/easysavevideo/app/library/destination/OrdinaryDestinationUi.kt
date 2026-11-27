package com.easysavevideo.app.library.destination

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*
import com.easysavevideo.app.ui.EsvAppDialog
import com.easysavevideo.app.ui.EsvGlyphs
import com.easysavevideo.app.ui.LocalPrivateInputAdmission
import com.easysavevideo.app.ui.shell.EsvWindowLocale
import com.easysavevideo.library.destination.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OrdinaryDestinationSettings(runtime: AndroidOrdinaryDestinationRuntime, actionScopeKey: Long = 0,
    canAct: () -> Boolean = { true }, showNotice: Boolean = true) {
    val v = LocalEsvVisuals.current
    val (actions, menuExpanded) = remember(runtime, actionScopeKey, canAct) {
        DestinationSettingsActions(canAct, {
            DestinationSettingsAvailability(runtime.ready, runtime.savingPreference, runtime.choosingFolder,
                runtime.asking, runtime.admitting, runtime.hasRememberedFolder)
        }, runtime::updatePreference, runtime::requestFolder, runtime::cancelFolderSelection,
            runtime::forgetFolder, runtime::clearNotice) to mutableStateOf(false)
    }
    DisposableEffect(actions) { onDispose { actions.close() } }
    val active = canAct()
    val availability = DestinationSettingsAvailability(runtime.ready, runtime.savingPreference, runtime.choosingFolder,
        runtime.asking, runtime.admitting, runtime.hasRememberedFolder)
    val dropdownEnabled = active && availability.mayEdit
    if (!runtime.ready) EsvText(stringResource(R.string.settings_destination_loading), style = v.captionTextStyle)
    if (runtime.savingPreference) EsvText(stringResource(R.string.settings_destination_saving), style = v.captionTextStyle)
    EsvText(stringResource(R.string.ordinary_destination_title), style = v.sectionTextStyle)
    Box(Modifier.fillMaxWidth()) {
        val fieldShape = RoundedCornerShape(v.corner)
        val currentLabel = stringResource(ordinaryDestinationLabelResource(runtime.preference))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(fieldShape)
                .background(if (dropdownEnabled) v.colors.bg else v.colors.elevated, fieldShape)
                .border(v.borderWidth, esvCardBorderColor(), fieldShape)
                .clickable(enabled = dropdownEnabled, role = Role.Button) { menuExpanded.value = true }
                .padding(horizontal = v.spacingCompact, vertical = v.spacingSmall),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
        ) {
            EsvText(
                currentLabel,
                style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Medium),
                color = if (dropdownEnabled) v.colors.text else v.colors.muted,
                modifier = Modifier.weight(1f),
            )
            Icon(
                EsvGlyphs.chevron,
                contentDescription = null,
                modifier = Modifier.size(16.dp).rotate(90f),
                tint = if (dropdownEnabled) v.colors.accent else v.colors.muted,
            )
        }
        DropdownMenu(
            expanded = menuExpanded.value && dropdownEnabled, onDismissRequest = { menuExpanded.value = false },
            modifier = Modifier.background(v.colors.elevated)) { EsvWindowLocale {
                OrdinaryDestinationPreference.entries.forEach { value ->
                    val label = stringResource(ordinaryDestinationLabelResource(value))
                    DropdownMenuItem(
                        leadingIcon = {
                            if (runtime.preference == value) {
                                Icon(EsvGlyphs.check, contentDescription = null, modifier = Modifier.size(16.dp), tint = v.colors.accent)
                            }
                        },
                        text = {
                            EsvText(
                                if (runtime.preference == value) stringResource(R.string.ordinary_destination_selected, label) else label,
                                style = esvCompactBodyStyle().copy(
                                    fontWeight = if (runtime.preference == value) FontWeight.SemiBold else FontWeight.Normal,
                                ),
                                color = if (runtime.preference == value) v.colors.accent else v.colors.text,
                            )
                        },
                        onClick = { menuExpanded.value = false; actions.select(value) },
                        enabled = active && availability.mayEdit &&
                            (value != OrdinaryDestinationPreference.FOLDER_COPY || runtime.hasRememberedFolder || availability.mayChooseFolder),
                        modifier = Modifier.semantics { selected = runtime.preference == value },
                    )
                }
            }
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(v.spacingSmall), verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
        EsvSecondaryButton(stringResource(if (runtime.hasRememberedFolder) R.string.ordinary_destination_reselect_folder else R.string.ordinary_destination_select_folder), onClick = actions::choose,
            enabled = active && availability.mayChooseFolder)
        if (runtime.hasRememberedFolder) EsvSecondaryButton(stringResource(R.string.ordinary_destination_forget_folder), onClick = actions::forget,
            enabled = active && availability.mayEdit)
        if (runtime.choosingFolder) EsvSecondaryButton(stringResource(R.string.ordinary_destination_cancel_folder), onClick = actions::cancel, enabled = active)
    }
    if (showNotice) OrdinaryDestinationNotice(runtime, actions::dismiss)
}

@Suppress("unused")
private val RETAINED_ORDINARY_DESTINATION_RES = intArrayOf(
    R.string.ordinary_destination_description,
    R.string.ordinary_destination_folder_notice,
    R.string.ordinary_destination_change_notice,
)

@Composable
fun OrdinaryDestinationNotice(runtime: AndroidOrdinaryDestinationRuntime, onDismiss: () -> Unit = runtime::clearNotice) {
    val v = LocalEsvVisuals.current
    val admission = LocalPrivateInputAdmission.current
    val request = runtime.currentNoticeIdentity
    runtime.notice?.let {
        EsvText(stringResource(ordinaryDestinationNoticeResource(it)), style = v.captionTextStyle)
        EsvButton(stringResource(R.string.ordinary_destination_close_notice), onClick = {
            if (admission() && request != null && runtime.currentNoticeIdentity === request) onDismiss()
        })
    }
    if (runtime.admitting) EsvText(stringResource(R.string.ordinary_destination_admitting), style = v.captionTextStyle)
}

@Composable
fun OrdinaryDestinationDialog(runtime: AndroidOrdinaryDestinationRuntime) {
    if (!runtime.asking) {
        val notice = runtime.notice ?: return
        val request = runtime.currentNoticeIdentity ?: return
        val v = LocalEsvVisuals.current
        EsvAppDialog(request, { !runtime.asking && runtime.currentNoticeIdentity === request },
            onDismissRequest = { runtime.clearNotice(request) }) {
            val admission = LocalPrivateInputAdmission.current
            Column(Modifier.fillMaxWidth().background(v.colors.surface, RoundedCornerShape(v.corner)).padding(v.spacingLarge),
                verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
                EsvText(stringResource(R.string.ordinary_destination_title), style = v.titleTextStyle)
                EsvText(stringResource(ordinaryDestinationNoticeResource(notice)))
                EsvButton(stringResource(R.string.ordinary_destination_acknowledge), onClick = { if (admission()) runtime.clearNotice(request) })
            }
        }
        return
    }
    val request = runtime.currentSelectionIdentity ?: return
    val v = LocalEsvVisuals.current
    EsvAppDialog(request, { runtime.currentSelectionIdentity === request },
        onDismissRequest = { runtime.cancelSelection(request) }) {
        val admission = LocalPrivateInputAdmission.current
        Column(Modifier.fillMaxWidth().heightIn(max = 600.dp).background(v.colors.surface, RoundedCornerShape(v.corner))
            .verticalScroll(rememberScrollState()).padding(v.spacingLarge), verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
            EsvText(stringResource(R.string.ordinary_destination_prompt_title), style = v.titleTextStyle)
            EsvText(stringResource(R.string.ordinary_destination_prompt_description))
            EsvButton(stringResource(R.string.ordinary_destination_app_library), onClick = { if (admission()) runtime.choose(request, OrdinaryDestinationChoice.APP_LIBRARY) }, modifier = Modifier.fillMaxWidth())
            EsvButton(stringResource(R.string.ordinary_destination_album_copy), onClick = { if (admission()) runtime.choose(request, OrdinaryDestinationChoice.ALBUM_COPY) }, modifier = Modifier.fillMaxWidth())
            EsvButton(stringResource(R.string.ordinary_destination_remembered_folder_copy), onClick = { if (admission()) runtime.choose(request, OrdinaryDestinationChoice.FOLDER_COPY) },
                enabled = runtime.hasRememberedFolder, modifier = Modifier.fillMaxWidth())
            EsvText(stringResource(R.string.ordinary_destination_prompt_folder_notice), style = v.captionTextStyle)
            EsvButton(stringResource(R.string.ordinary_destination_cancel_creation), onClick = { if (admission()) runtime.cancelSelection(request) }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
fun OrdinaryDestinationHistory(runtime: AndroidOrdinaryDestinationRuntime) {
    val admission = LocalPrivateInputAdmission.current
    val v = LocalEsvVisuals.current
    EsvText(stringResource(R.string.ordinary_destination_history_title), style = v.titleTextStyle)
    OrdinaryDestinationNotice(runtime)
    runtime.statuses.filter { it.internalSaved }.take(8).forEach { status ->
        EsvText(stringResource(R.string.ordinary_destination_task_summary, status.creationId.take(8)), style = v.captionTextStyle)
        val display = ordinaryCopyDisplay(status)
        EsvText(stringResource(ordinaryCopyStateResource(display.state),
            stringResource(ordinaryCopyKindResource(display.kind))), style = v.captionTextStyle)
        if (ordinaryCopyCanCancel(status)) EsvButton(stringResource(R.string.ordinary_destination_cancel_copy), onClick = { if (admission()) runtime.cancelCopy(status.creationId) })
    }
    EsvText(stringResource(R.string.ordinary_destination_history_notice), style = v.captionTextStyle, color = v.colors.muted)
    EsvButton(stringResource(R.string.ordinary_destination_reconcile), onClick = { if (admission()) runtime.reconcile() })
}
