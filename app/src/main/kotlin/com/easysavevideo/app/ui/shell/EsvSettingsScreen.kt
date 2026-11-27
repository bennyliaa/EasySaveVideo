package com.easysavevideo.app.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.activity.compose.BackHandler
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.BuildConfig
import com.easysavevideo.app.R
import com.easysavevideo.app.vault.VaultRuntimeAvailability
import com.easysavevideo.core.model.*
import com.easysavevideo.app.theme.*
import com.easysavevideo.app.licenses.ThirdPartyNotices
import com.easysavevideo.app.ui.EsvGlyphs
import com.easysavevideo.app.ui.responsivePaneLayout

/**
 * PPT 21 grouped settings (phone list → detail), PPT 23 tablet panes (groups | detail | discovery side
 * panel when wide). Every control is an existing one; values still go through [onChange].
 */
@Composable
fun EsvSettingsScreen(settings:AppSettings,onChange:(SettingsEdit)->Unit,onSources:()->Unit,onBack:()->Unit, diagnostics: @Composable () -> Unit = {}, discoveryEditable: Boolean = true, persistenceWarning: Boolean = false, loadWarning: Boolean = false, privacy: @Composable (PrivacySection) -> Unit = {}, entitlements: @Composable () -> Unit = {}, saveDestination: @Composable () -> Unit = {}, browserEditable: Boolean = false, saveConcurrencyEditable: Boolean = false, onVault: (() -> Unit)? = null, saveMethodsEditable: Boolean = false, discoveryExtra: @Composable () -> Unit = {}) {
    var groupKey by rememberSaveable { mutableStateOf<String?>(null) }
    var notices by rememberSaveable { mutableStateOf(false) }
    val noticesListState = rememberLazyListState()
    val v=LocalEsvVisuals.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Reuse the existing remaining-content geometry policy; no settings-specific thresholds.
        val pane=responsivePaneLayout(maxWidth.value,maxHeight.value,LocalDensity.current.fontScale,v.spacingMedium.value)
        val presentation=settingsGroupPresentation(groupKey,pane.split)
        val back=settingsGroupBackAction(notices,presentation)
        fun goBack() { when(back) {
            SettingsBackAction.CLOSE_NOTICES -> notices=false
            SettingsBackAction.CATEGORIES -> groupKey=null
            SettingsBackAction.EXIT -> onBack()
        } }
        BackHandler(enabled=back!=SettingsBackAction.EXIT){goBack()}
        // PPT 23: a third pane for source and history details, only when the detail still keeps its room.
        val sidePanel=pane.split && presentation.active==SettingsGroup.DISCOVERY &&
            maxWidth.value>=pane.sideWidthDp+480f+SETTINGS_SIDE_PANEL_DP+2*v.spacingMedium.value
        if(notices) ThirdPartyNotices(onClose={notices=false}, listState=noticesListState)
        else if(pane.split) {
            Column(Modifier.fillMaxSize().padding(v.spacingMedium),verticalArrangement=Arrangement.spacedBy(v.spacingSmall)) {
                SettingsHeading(onBack={goBack()}, persistenceWarning=persistenceWarning,loadWarning=loadWarning)
                Row(Modifier.weight(1f).fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(v.spacingMedium)) {
                    Column(Modifier.width(pane.sideWidthDp.dp).fillMaxHeight().verticalScroll(rememberScrollState())) {
                        SettingsCategories(presentation.active){groupKey=it.key}
                    }
                    Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(v.spacingSmall)) {
                        SettingsGroupDetail(requireNotNull(presentation.active),settings,onChange,onSources,diagnostics,discoveryEditable,browserEditable,saveConcurrencyEditable,saveMethodsEditable,discoveryExtra,privacy,entitlements,saveDestination,onVault){notices=true}
                    }
                    if(sidePanel) Column(Modifier.width(SETTINGS_SIDE_PANEL_DP.dp).fillMaxHeight().verticalScroll(rememberScrollState()),
                        verticalArrangement=Arrangement.spacedBy(v.spacingSmall)) {
                        DiscoverySidePanel(onSources){groupKey=SettingsGroup.PRIVACY.key}
                    }
                }
            }
        } else {
            // One bounded scroll owns the whole compact page, including its heading at low height.
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal=v.spacingMedium,vertical=v.spacingSmall),
                verticalArrangement=Arrangement.spacedBy(v.spacingSmall)) {
                SettingsHeading(onBack={goBack()}, persistenceWarning=persistenceWarning,loadWarning=loadWarning)
                if(presentation.groups)SettingsCategories(null){groupKey=it.key}
                if(presentation.detail)SettingsGroupDetail(requireNotNull(presentation.active),settings,onChange,onSources,diagnostics,discoveryEditable,browserEditable,saveConcurrencyEditable,saveMethodsEditable,discoveryExtra,privacy,entitlements,saveDestination,onVault){notices=true}
            }
        }
    }
}
internal const val SETTINGS_SIDE_PANEL_DP = 320f
@Composable private fun SettingsHeading(onBack:()->Unit,persistenceWarning:Boolean,loadWarning:Boolean) {
    val v=LocalEsvVisuals.current
    Column(verticalArrangement=Arrangement.spacedBy(v.spacingExtraSmall)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(v.spacingSmall)) {
            IconButton(onClick=onBack,modifier=Modifier.sizeIn(minWidth=48.dp,minHeight=48.dp)) {
                Icon(EsvGlyphs.chevronStart,contentDescription=stringResource(R.string.ui_back),modifier=Modifier.size(v.iconSize),tint=v.colors.text)
            }
            EsvText(stringResource(R.string.ui_settings),style=v.titleTextStyle)
        }
        if(loadWarning) EsvText(stringResource(R.string.settings_load_warning),style=v.captionTextStyle,color=v.colors.error)
        if(persistenceWarning) EsvText(stringResource(R.string.settings_persistence_warning),style=v.captionTextStyle,color=v.colors.error)
    }
}
@Composable private fun categoryLabel(category:SettingsCategory):String=stringResource(when(category) {
    SettingsCategory.APPEARANCE -> R.string.ui_appearance
    SettingsCategory.LANGUAGE -> R.string.ui_language
    SettingsCategory.SOURCES -> R.string.ui_sources
    SettingsCategory.BROWSER -> R.string.settings_browser_title
    SettingsCategory.DISCOVERY -> R.string.ui_settings_discovery
    SettingsCategory.SAVE -> R.string.ui_settings_save
    SettingsCategory.EDITOR -> R.string.ui_settings_editor
    SettingsCategory.PRIVACY -> R.string.settings_privacy_title
    SettingsCategory.ENTITLEMENTS -> R.string.entitlements_title
    SettingsCategory.DIAGNOSTICS -> R.string.diagnostics_title
    SettingsCategory.ABOUT -> R.string.ui_settings_about
})
internal fun settingsGroupTitle(group:SettingsGroup):Int=when(group) {
    SettingsGroup.DISCOVERY -> R.string.set6_group_discovery
    SettingsGroup.BROWSER -> R.string.set6_group_browser
    SettingsGroup.SAVE -> R.string.set6_group_save
    SettingsGroup.RECORD_EDIT -> R.string.set6_group_record_edit
    SettingsGroup.PRIVATE_SPACE -> R.string.set6_group_private
    SettingsGroup.PRIVACY -> R.string.set6_group_privacy
    SettingsGroup.ENTITLEMENTS -> R.string.set6_group_entitlements
    SettingsGroup.APPEARANCE -> R.string.set6_group_appearance
    SettingsGroup.ABOUT -> R.string.set6_group_about
}
internal fun settingsGroupSubtitle(group:SettingsGroup):Int=when(group) {
    SettingsGroup.DISCOVERY -> R.string.set6_group_discovery_sub
    SettingsGroup.BROWSER -> R.string.set6_group_browser_sub
    SettingsGroup.SAVE -> R.string.set6_group_save_sub
    SettingsGroup.RECORD_EDIT -> R.string.set6_group_record_edit_sub
    SettingsGroup.PRIVATE_SPACE -> R.string.set6_group_private_sub
    SettingsGroup.PRIVACY -> R.string.set6_group_privacy_sub
    SettingsGroup.ENTITLEMENTS -> R.string.set6_group_entitlements_sub
    SettingsGroup.APPEARANCE -> R.string.set6_group_appearance_sub
    SettingsGroup.ABOUT -> R.string.set6_group_about_sub
}
private fun settingsGroupIcon(group:SettingsGroup):ImageVector=when(group) {
    SettingsGroup.DISCOVERY -> EsvGlyphs.search
    SettingsGroup.BROWSER -> EsvGlyphs.incognito
    SettingsGroup.SAVE -> EsvGlyphs.library
    SettingsGroup.RECORD_EDIT -> EsvGlyphs.record
    SettingsGroup.PRIVATE_SPACE -> EsvGlyphs.lock
    SettingsGroup.PRIVACY -> EsvGlyphs.shield
    SettingsGroup.ENTITLEMENTS -> EsvGlyphs.crown
    SettingsGroup.APPEARANCE -> EsvGlyphs.palette
    SettingsGroup.ABOUT -> EsvGlyphs.info
}
/** PPT 23 third pane: source summary and history shortcuts; the actions themselves live in their groups. */
@Composable private fun DiscoverySidePanel(onSources:()->Unit,onHistory:()->Unit) {
    val v=LocalEsvVisuals.current
    SettingsCard {
        EsvText(stringResource(R.string.set6_sources_title),style=v.sectionTextStyle)
        EsvText(stringResource(R.string.set6_sources_body),style=v.captionTextStyle,color=v.colors.muted)
        EsvButton(stringResource(R.string.ui_sources),onSources,modifier=Modifier.fillMaxWidth())
        EsvText(stringResource(R.string.set6_sources_isolation),style=v.captionTextStyle,color=v.colors.muted)
    }
    SettingsCard {
        EsvText(stringResource(R.string.set6_history_title),style=v.sectionTextStyle)
        EsvButton(stringResource(R.string.set6_history_open),onHistory,modifier=Modifier.fillMaxWidth())
        EsvText(stringResource(R.string.set6_history_no_files),style=v.captionTextStyle,color=v.colors.muted)
    }
    SettingsCard {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(v.spacingSmall)) {
            Icon(EsvGlyphs.link,null,Modifier.size(v.iconSize),tint=v.colors.accent)
            EsvText(stringResource(R.string.set6_address_always),style=v.captionTextStyle,modifier=Modifier.weight(1f))
        }
    }
}
@Composable private fun SettingsCard(content: @Composable ColumnScope.() -> Unit) {
    val v=LocalEsvVisuals.current
    Column(Modifier.fillMaxWidth()
        .background(v.colors.surface,RoundedCornerShape(v.cardCorner))
        .border(v.borderWidth,esvCardBorderColor(),RoundedCornerShape(v.cardCorner))
        .padding(horizontal=v.spacingMedium,vertical=v.spacingCompact),
        verticalArrangement=Arrangement.spacedBy(v.spacingSmall),content=content)
}
/** PPT 21 group rows: icon, title, one-line summary and a chevron; selection is announced as a tab. */
@Composable private fun SettingsCategories(active:SettingsGroup?,onSelect:(SettingsGroup)->Unit) {
    val v=LocalEsvVisuals.current
    Column(Modifier.selectableGroup(),verticalArrangement=Arrangement.spacedBy(v.spacingSmall)) {
        SettingsGroup.entries.forEach { group ->
            val selected=active==group
            val shape=RoundedCornerShape(v.cardCorner)
            Row(Modifier.fillMaxWidth().heightIn(min=52.dp).clip(shape)
                .background(if(selected)v.colors.accent.copy(alpha=.12f) else v.colors.surface,shape)
                .border(v.borderWidth,esvCardBorderColor(selected),shape)
                .selectable(selected=selected,role=Role.Tab,onClick={onSelect(group)})
                .padding(horizontal=v.spacingCompact,vertical=10.dp),
                verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(v.spacingCompact)) {
                Box(Modifier.size(36.dp).background(v.colors.accent.copy(alpha=0.12f),RoundedCornerShape(v.corner)),
                    contentAlignment=Alignment.Center) {
                    Icon(settingsGroupIcon(group),null,Modifier.size(20.dp),tint=v.colors.accent)
                }
                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)) {
                    EsvText(stringResource(settingsGroupTitle(group)),color=v.colors.text, // V7 B2: accent text on the accent tint is below 4.5:1
                        style=esvCompactBodyStyle().copy(fontWeight=if(selected)FontWeight.Bold else FontWeight.SemiBold))
                    EsvText(stringResource(settingsGroupSubtitle(group)),style=v.captionTextStyle,color=v.colors.muted,maxLines=2)
                }
                Icon(EsvGlyphs.chevron,null,Modifier.size(v.iconSize),tint=v.colors.muted)
            }
        }
    }
}
@Composable private fun SettingsGroupDetail(group:SettingsGroup,settings:AppSettings,onChange:(SettingsEdit)->Unit,
    onSources:()->Unit,diagnostics: @Composable () -> Unit,discoveryEditable:Boolean,browserEditable:Boolean,saveConcurrencyEditable:Boolean,saveMethodsEditable:Boolean,discoveryExtra: @Composable () -> Unit,privacy: @Composable (PrivacySection) -> Unit,entitlements: @Composable () -> Unit,saveDestination: @Composable () -> Unit,onVault:(()->Unit)?,onNotices:()->Unit) {
    val v=LocalEsvVisuals.current
    EsvText(stringResource(settingsGroupTitle(group)),style=v.titleTextStyle)
    if(group==SettingsGroup.PRIVATE_SPACE) SettingsCard {
        if(group==SettingsGroup.PRIVATE_SPACE) privacy(PrivacySection.PRIVATE_SPACE)
    }
    group.categories.forEach { category ->
        if (category == SettingsCategory.ENTITLEMENTS) {
            if (group.categories.size > 1) EsvText(categoryLabel(category),style=v.sectionTextStyle)
            entitlements()
        } else {
            SettingsCard {
                if(category==SettingsCategory.DIAGNOSTICS) EsvText(stringResource(R.string.set6_no_upload),style=v.captionTextStyle,color=v.colors.muted)
                SettingsDetail(category,settings,onChange,onSources,diagnostics,discoveryEditable,browserEditable,saveConcurrencyEditable,saveMethodsEditable,discoveryExtra,privacy,entitlements,saveDestination,onVault,onNotices,
                    showHeading=group.categories.size>1)
            }
        }
    }
    if(group==SettingsGroup.RECORD_EDIT) EsvText(stringResource(R.string.set6_record_unavailable),style=v.captionTextStyle,color=v.colors.muted)
}
@Composable private fun SettingsDetail(category:SettingsCategory,settings:AppSettings,onChange:(SettingsEdit)->Unit,
    onSources:()->Unit,diagnostics: @Composable () -> Unit,discoveryEditable:Boolean,browserEditable:Boolean,saveConcurrencyEditable:Boolean,saveMethodsEditable:Boolean,discoveryExtra: @Composable () -> Unit,privacy: @Composable (PrivacySection) -> Unit,entitlements: @Composable () -> Unit,saveDestination: @Composable () -> Unit,onVault:(()->Unit)?,onNotices:()->Unit,showHeading:Boolean) {
    val v=LocalEsvVisuals.current
    if(showHeading)EsvText(categoryLabel(category),style=v.sectionTextStyle)
    when(category) {
        SettingsCategory.APPEARANCE -> {
            EsvText(stringResource(R.string.ui_theme))
            Column(Modifier.selectableGroup()) { ThemeMode.entries.forEach { mode ->
                val label=when(mode){ThemeMode.SYSTEM->R.string.ui_system;ThemeMode.LIGHT->R.string.ui_light;ThemeMode.DARK->R.string.ui_dark}
                Row(Modifier.fillMaxWidth().heightIn(min=48.dp).selectable(selected=settings.appearance.themeMode==mode,
                    role=Role.RadioButton,onClick={onChange(SettingsEdit.Theme(mode))}),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    RadioButton(selected=settings.appearance.themeMode==mode,onClick=null);EsvText(stringResource(label))
                }
            } }
            HorizontalDivider(color=v.colors.border.copy(alpha=.18f))
            EsvText(stringResource(R.string.ui_date_format),style=v.sectionTextStyle)
            Column(Modifier.selectableGroup()) { AppDateFormat.entries.forEach { fmt ->
                val fmtLabel=when(fmt) {
                    AppDateFormat.YMD_DASH -> R.string.ui_date_ymd_dash
                    AppDateFormat.YMD_SLASH -> R.string.ui_date_ymd_slash
                    AppDateFormat.DMY_SLASH -> R.string.ui_date_dmy_slash
                    AppDateFormat.MDY_SLASH -> R.string.ui_date_mdy_slash
                    AppDateFormat.SYSTEM -> R.string.ui_date_system
                }
                Row(Modifier.fillMaxWidth().heightIn(min=48.dp).selectable(selected=settings.appearance.dateFormat==fmt,
                    role=Role.RadioButton,onClick={onChange(SettingsEdit.DateFormatChoice(fmt))}),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    RadioButton(selected=settings.appearance.dateFormat==fmt,onClick=null);EsvText(stringResource(fmtLabel))
                }
            } }
        }
        SettingsCategory.LANGUAGE -> Column(Modifier.selectableGroup()) { AppLanguage.entries.forEach { language ->
            val label=when(language){AppLanguage.SYSTEM->R.string.ui_system;AppLanguage.CHINESE->R.string.ui_chinese;AppLanguage.ENGLISH->R.string.ui_english}
            Row(Modifier.fillMaxWidth().heightIn(min=48.dp).selectable(selected=settings.appearance.language==language,
                role=Role.RadioButton,onClick={onChange(SettingsEdit.Language(language))}),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                RadioButton(selected=settings.appearance.language==language,onClick=null);EsvText(stringResource(label))
            }
        } }
        SettingsCategory.SOURCES -> {
            EsvText(stringResource(R.string.ui_settings_sources_description),style=v.captionTextStyle,color=v.colors.muted)
            EsvButton(stringResource(R.string.ui_sources),onSources,modifier=Modifier.fillMaxWidth())
        }
        SettingsCategory.BROWSER -> BrowserSettingsDetail(settings.browser,browserEditable,onChange)
        SettingsCategory.DISCOVERY -> DiscoverySettingsDetail(settings.discovery,discoveryEditable,onChange,extraSection=discoveryExtra)
        SettingsCategory.SAVE -> {
            ReadOnlySaveMethodsSection()
            HorizontalDivider(color=v.colors.border.copy(alpha=.18f))
            Row(Modifier.fillMaxWidth().heightIn(min=48.dp).toggleable(value=settings.save.wifiOnly,role=Role.Switch,
                onValueChange={onChange(SettingsEdit.WifiOnly(it))}), verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                EsvText(stringResource(R.string.ui_save_wifi_only),modifier=Modifier.weight(1f))
                Switch(checked=settings.save.wifiOnly,onCheckedChange=null)
            }
            HorizontalDivider(color=v.colors.border.copy(alpha=.18f))
            SaveConcurrencySettingsControl(settings.save.maxConcurrentDirectTasks,saveConcurrencyEditable,onChange)
            HorizontalDivider(color=v.colors.border.copy(alpha=.18f))
            saveDestination()
            HorizontalDivider(color=v.colors.border.copy(alpha=.18f))
            SaveCapabilitiesAndLimitsSection()
        }
        SettingsCategory.EDITOR -> {
            EsvText(stringResource(R.string.ui_editor_default_compression))
            EsvText(stringResource(R.string.ui_editor_default_compression_description),style=v.captionTextStyle,color=v.colors.muted)
            Column(Modifier.selectableGroup()) { EditorCompressionMode.entries.forEach { mode ->
                val label=when(mode) {
                    EditorCompressionMode.ORIGINAL_QUALITY -> R.string.ui_editor_original_quality
                    EditorCompressionMode.SAVE_SPACE -> R.string.ui_editor_save_space
                }
                Row(Modifier.fillMaxWidth().heightIn(min=48.dp).selectable(selected=settings.editor.defaultCompression==mode,
                    role=Role.RadioButton,onClick={onChange(SettingsEdit.EditorCompression(mode))}),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    RadioButton(selected=settings.editor.defaultCompression==mode,onClick=null);EsvText(stringResource(label))
                }
            } }
            HorizontalDivider(color=v.colors.border.copy(alpha=.18f))
            EsvText(stringResource(R.string.ui_editor_black_border_mode_title))
            EsvText(stringResource(R.string.ui_editor_black_border_mode_description),style=v.captionTextStyle,color=v.colors.muted)
            Column(Modifier.selectableGroup()) { BlackBorderCropSaveMode.entries.forEach { saveMode ->
                val modeLabel=when(saveMode) {
                    BlackBorderCropSaveMode.KEEP_BACKUP -> R.string.ui_editor_black_border_keep_backup
                    BlackBorderCropSaveMode.OVERWRITE -> R.string.ui_editor_black_border_overwrite
                }
                Row(Modifier.fillMaxWidth().heightIn(min=48.dp).selectable(selected=settings.editor.blackBorderCropSaveMode==saveMode,
                    role=Role.RadioButton,onClick={onChange(SettingsEdit.BlackBorderCropMode(saveMode))}),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    RadioButton(selected=settings.editor.blackBorderCropSaveMode==saveMode,onClick=null);EsvText(stringResource(modeLabel))
                }
            } }
        }
        SettingsCategory.PRIVACY -> privacy(PrivacySection.DATA)
        SettingsCategory.ENTITLEMENTS -> entitlements()
        SettingsCategory.DIAGNOSTICS -> diagnostics()
        SettingsCategory.ABOUT -> {
            EsvText(stringResource(R.string.set6_version,BuildConfig.VERSION_NAME))
            EsvSecondaryButton(stringResource(R.string.ui_licenses),onNotices,modifier=Modifier.fillMaxWidth())
            EsvText(stringResource(R.string.ui_store_unavailable),style=v.captionTextStyle,color=v.colors.muted)
        }
    }
}

@Composable private fun ReadOnlySaveMethodsSection() {
    val v=LocalEsvVisuals.current
    EsvText(stringResource(R.string.save_methods_title),style=v.sectionTextStyle)
    for (method in listOf(TaskMethod.DIRECT, TaskMethod.STREAM, TaskMethod.RECORD)) {
        val label = when (method) {
            TaskMethod.DIRECT -> R.string.save_methods_direct
            TaskMethod.STREAM -> R.string.save_methods_stream
            else -> R.string.save_methods_record
        }
        Row(
            Modifier.fillMaxWidth().heightIn(min=44.dp),
            verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(v.spacingSmall),
        ) {
            EsvText(stringResource(label),modifier=Modifier.weight(1f))
            Switch(checked=true,onCheckedChange=null,enabled=false)
        }
    }
}

@Composable private fun SaveConcurrencySettingsControl(count: Int, editable: Boolean,
    onEdit: (SettingsEdit.DirectConcurrency) -> Unit) {
    val v=LocalEsvVisuals.current
    val enabledNow by rememberUpdatedState(editable)
    val editNow by rememberUpdatedState(onEdit)
    val actions=remember { SaveConcurrencySettingsActions({enabledNow}) { editNow(it) } }
    DisposableEffect(actions) { onDispose { actions.close() } }
    EsvText(stringResource(R.string.save_concurrency_title),style=v.sectionTextStyle)
    if (!editable) EsvText(stringResource(R.string.save_concurrency_waiting),style=v.captionTextStyle)
    Row(Modifier.fillMaxWidth().selectableGroup(),horizontalArrangement=Arrangement.spacedBy(v.spacingExtraSmall)) {
        for (option in 1..5) {
            val selected=count==option
            val optionLabel=stringResource(when(option) {
                1 -> R.string.save_concurrency_one
                2 -> R.string.save_concurrency_two
                3 -> R.string.save_concurrency_three
                4 -> R.string.save_concurrency_four
                else -> R.string.save_concurrency_five
            })
            val shape=RoundedCornerShape(v.corner)
            Box(Modifier.weight(1f)
                .clip(shape)
                .background(if(selected)v.colors.accent else v.colors.elevated,shape)
                .border(v.borderWidth,if(selected)v.colors.accent else esvCardBorderColor(),shape)
                .heightIn(min=48.dp).selectable(selected=count==option,
                    enabled=editable,role=Role.RadioButton,onClick={actions.edit(SettingsEdit.DirectConcurrency(option))})
                .semantics { contentDescription = optionLabel },
                contentAlignment=Alignment.Center) {
                EsvText("$option",
                    style=esvCompactBodyStyle().copy(fontWeight=if(selected)FontWeight.Bold else FontWeight.Medium),
                    color=if(!editable)v.colors.muted else if(selected)v.colors.onAccent else v.colors.text)
            }
        }
    }
}

@Composable private fun SaveCapabilitiesAndLimitsSection() {
    val v=LocalEsvVisuals.current
    var showLimits by rememberSaveable { mutableStateOf(false) }
    val shape=RoundedCornerShape(v.corner)
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(v.spacingExtraSmall)) {
        Row(
            Modifier.fillMaxWidth()
                .heightIn(min=44.dp)
                .clip(shape)
                .background(v.colors.elevated,shape)
                .border(v.borderWidth,esvCardBorderColor(showLimits),shape)
                .clickable(role=Role.Button,onClick={showLimits=!showLimits})
                .padding(horizontal=v.spacingCompact,vertical=v.spacingSmall),
            verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(v.spacingSmall),
        ) {
            Icon(EsvGlyphs.info,null,Modifier.size(18.dp),tint=v.colors.accent)
            EsvText(
                stringResource(if(showLimits)R.string.flow_limits_hide else R.string.flow_limits_show),
                style=esvCompactBodyStyle().copy(fontWeight=FontWeight.Medium),
                modifier=Modifier.weight(1f),
            )
            Icon(
                EsvGlyphs.chevron,
                null,
                Modifier.size(16.dp).rotate(if(showLimits)270f else 90f),
                tint=v.colors.muted,
            )
        }
        if (showLimits) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal=v.spacingExtraSmall,vertical=2.dp),
                verticalArrangement=Arrangement.spacedBy(v.spacingExtraSmall),
            ) {
                EsvText(stringResource(R.string.flow_savetaskscreen_4),style=v.captionTextStyle,color=v.colors.muted)
                EsvText(stringResource(R.string.flow_savetaskscreen_5),style=v.captionTextStyle,color=v.colors.muted)
                EsvText(stringResource(R.string.flow_savetaskscreen_6),style=v.captionTextStyle,color=v.colors.muted)
                EsvText(stringResource(R.string.flow_savetaskscreen_7),style=v.captionTextStyle,color=v.colors.muted)
                EsvText(stringResource(R.string.flow_savetaskscreen_8),style=v.captionTextStyle,color=v.colors.muted)
                EsvText(stringResource(R.string.flow_savetaskscreen_9),style=v.captionTextStyle,color=v.colors.muted)
            }
        }
    }
}
