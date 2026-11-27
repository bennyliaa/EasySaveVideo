package com.easysavevideo.app.ui.shell

import com.easysavevideo.core.model.*

/** Local auxiliary-page selection only; stable keys, no second navigation or preference owner. */
internal enum class SettingsCategory(val key:String) {
    APPEARANCE("appearance"), LANGUAGE("language"), SOURCES("sources"), BROWSER("browser"), DISCOVERY("discovery"), SAVE("save"), EDITOR("editor"), PRIVACY("privacy"), ENTITLEMENTS("entitlements"), DIAGNOSTICS("diagnostics"), ABOUT("about");
    companion object { fun fromKey(key:String?)=entries.firstOrNull{it.key==key} }
}
/**
 * V6 (PPT 21): the settings page lists these groups; each renders existing category content.
 * "Browser and web pages" stays its own row after "Discovery and display" (manager decision).
 */
internal enum class SettingsGroup(val key: String, val categories: List<SettingsCategory>) {
    DISCOVERY("group_discovery", listOf(SettingsCategory.DISCOVERY, SettingsCategory.SOURCES)),
    BROWSER("group_browser", listOf(SettingsCategory.BROWSER)),
    SAVE("group_save", listOf(SettingsCategory.SAVE)),
    RECORD_EDIT("group_record_edit", listOf(SettingsCategory.EDITOR)),
    /** Vault auto-lock lives in the privacy owner section; it is shown here as its own group. */
    PRIVATE_SPACE("group_private", emptyList()),
    PRIVACY("group_privacy", listOf(SettingsCategory.PRIVACY, SettingsCategory.DIAGNOSTICS)),
    ENTITLEMENTS("group_entitlements", listOf(SettingsCategory.ENTITLEMENTS)),
    APPEARANCE("group_appearance", listOf(SettingsCategory.APPEARANCE, SettingsCategory.LANGUAGE)),
    ABOUT("group_about", listOf(SettingsCategory.ABOUT));
    companion object { fun fromKey(key: String?) = entries.firstOrNull { it.key == key } }
}
/** Which part of the existing privacy owner section a group shows. */
enum class PrivacySection { DATA, PRIVATE_SPACE }
internal data class SettingsGroupPresentation(val active: SettingsGroup?, val groups: Boolean, val detail: Boolean, val backToGroups: Boolean)
internal fun settingsGroupPresentation(key: String?, split: Boolean): SettingsGroupPresentation {
    val selected = SettingsGroup.fromKey(key)
    return SettingsGroupPresentation(selected ?: if (split) SettingsGroup.DISCOVERY else null,
        split || selected == null, split || selected != null, !split && selected != null)
}
internal fun settingsGroupBackAction(notices: Boolean, presentation: SettingsGroupPresentation) = when {
    notices -> SettingsBackAction.CLOSE_NOTICES
    presentation.backToGroups -> SettingsBackAction.CATEGORIES
    else -> SettingsBackAction.EXIT
}

internal data class SettingsPresentation(val active:SettingsCategory?,val categories:Boolean,val detail:Boolean,val backToCategories:Boolean)
internal fun settingsPresentation(key:String?,split:Boolean):SettingsPresentation {
    val selected=SettingsCategory.fromKey(key)
    return SettingsPresentation(selected ?: if(split)SettingsCategory.APPEARANCE else null,
        split || selected==null,split || selected!=null,!split && selected!=null)
}
internal enum class SettingsBackAction { CLOSE_NOTICES, CATEGORIES, EXIT }
internal fun settingsBackAction(notices:Boolean,presentation:SettingsPresentation)=when {
    notices -> SettingsBackAction.CLOSE_NOTICES
    presentation.backToCategories -> SettingsBackAction.CATEGORIES
    else -> SettingsBackAction.EXIT
}
internal fun settingsWithTheme(settings:AppSettings,mode:ThemeMode)=settings.copy(appearance=settings.appearance.copy(themeMode=mode))
internal fun settingsWithLanguage(settings:AppSettings,language:AppLanguage)=settings.copy(appearance=settings.appearance.copy(language=language))
internal fun settingsWithDateFormat(settings:AppSettings,dateFormat:AppDateFormat)=settings.copy(appearance=settings.appearance.copy(dateFormat=dateFormat))
internal fun settingsWithEditorCompression(settings:AppSettings,mode:EditorCompressionMode)=settings.copy(editor=settings.editor.copy(defaultCompression=mode))
internal fun settingsWithBlackBorderCropSaveMode(settings:AppSettings,mode:BlackBorderCropSaveMode)=settings.copy(editor=settings.editor.copy(blackBorderCropSaveMode=mode))

internal fun settingsWithWifiOnly(settings:AppSettings,wifiOnly:Boolean)=settings.copy(save=settings.save.copy(wifiOnly=wifiOnly))

/** Intent values do not carry a stale composable's unrelated preferences. */
sealed interface SettingsEdit {
    fun applyTo(current: AppSettings): AppSettings
    sealed interface BrowserEdit : SettingsEdit
    data class BrowserJavaScript(val enabled: Boolean) : BrowserEdit {
        override fun applyTo(current: AppSettings) = current.copy(browser=current.browser.copy(javaScriptEnabled=enabled))
    }
    data class BrowserThirdPartyCookies(val enabled: Boolean) : BrowserEdit {
        override fun applyTo(current: AppSettings) = current.copy(browser=current.browser.copy(acceptThirdPartyCookies=enabled))
    }
    data class BrowserRestoreTabs(val enabled: Boolean) : BrowserEdit {
        override fun applyTo(current: AppSettings) = current.copy(browser=current.browser.copy(restoreTabs=enabled))
    }
    data class BrowserActiveViews(val delta: Int) : BrowserEdit {
        init { require(delta == -1 || delta == 1) }
        override fun applyTo(current: AppSettings) = current.copy(browser=current.browser.copy(
            maxActiveWebViews=(current.browser.maxActiveWebViews+delta).coerceIn(1,4)))
    }
    sealed interface DiscoveryEdit : SettingsEdit
    data class DiscoveryColumns(val delta: Int) : DiscoveryEdit {
        init { require(delta == -1 || delta == 1) }
        override fun applyTo(current: AppSettings) = current.copy(discovery = current.discovery.copy(
            columns = (current.discovery.columns + delta).coerceIn(1, 6)))
    }
    data class DiscoveryPageSize(val delta: Int) : DiscoveryEdit {
        init { require(delta == -1 || delta == 1) }
        override fun applyTo(current: AppSettings) = current.copy(discovery = current.discovery.copy(
            pageSize = (current.discovery.pageSize + delta).coerceIn(1, 100)))
    }
    /** V7 B4: segmented/dropdown choice of an explicit value; the legal range is unchanged (1..6). */
    data class DiscoveryColumnsSet(val columns: Int) : DiscoveryEdit {
        init { require(columns in 1..6) }
        override fun applyTo(current: AppSettings) = current.copy(discovery = current.discovery.copy(columns = columns))
    }
    /** V7 B4: dropdown choice of an explicit value; the legal range is unchanged (1..100). */
    data class DiscoveryPageSizeSet(val pageSize: Int) : DiscoveryEdit {
        init { require(pageSize in 1..100) }
        override fun applyTo(current: AppSettings) = current.copy(discovery = current.discovery.copy(pageSize = pageSize))
    }
    /** Preserves the existing filter panel's ten-item adjustment without carrying a stale snapshot. */
    data class DiscoveryPagePresetStep(val delta: Int) : DiscoveryEdit {
        init { require(delta == -10 || delta == 10) }
        override fun applyTo(current: AppSettings): AppSettings {
            if (delta < 0 && current.discovery.pageSize <= 10) return current
            return current.copy(discovery = current.discovery.copy(
                pageSize = (current.discovery.pageSize + delta).coerceIn(10, 100)))
        }
    }
    data class DiscoveryRepeat(val policy: RepeatPolicy) : DiscoveryEdit {
        override fun applyTo(current: AppSettings) = current.copy(discovery = current.discovery.copy(repeatPolicy = policy))
    }
    data class DiscoveryIntensity(val mode: DiscoveryMode) : DiscoveryEdit {
        override fun applyTo(current: AppSettings) = current.copy(discovery = current.discovery.copy(mode = mode))
    }
    data class DiscoveryMode2MaxPagesSet(val value: Int) : DiscoveryEdit {
        init { require(value in 8..100) }
        override fun applyTo(current: AppSettings) = current.copy(
            discovery = current.discovery.copy(
                mode2MaxPages = value,
                mode2MaxMainSitePages = minOf(current.discovery.mode2MaxMainSitePages, value),
            ),
        )
    }
    data class DiscoveryMode2MaxMainSitePagesSet(val value: Int) : DiscoveryEdit {
        init { require(value in 4..80) }
        override fun applyTo(current: AppSettings) = current.copy(
            discovery = current.discovery.copy(
                mode2MaxMainSitePages = minOf(value, current.discovery.mode2MaxPages).coerceIn(4, 80),
            ),
        )
    }
    data class DiscoveryMode2TimeoutSecondsSet(val value: Int) : DiscoveryEdit {
        init { require(value in 10..120) }
        override fun applyTo(current: AppSettings) = current.copy(
            discovery = current.discovery.copy(mode2RoundTimeoutSeconds = value),
        )
    }
    data object DiscoveryDefaults : DiscoveryEdit {
        override fun applyTo(current: AppSettings) = current.copy(discovery = DiscoverySettings())
    }
    data class Theme(val mode: ThemeMode) : SettingsEdit {
        override fun applyTo(current: AppSettings) = settingsWithTheme(current, mode)
    }
    data class Language(val language: AppLanguage) : SettingsEdit {
        override fun applyTo(current: AppSettings) = settingsWithLanguage(current, language)
    }
    data class DateFormatChoice(val dateFormat: AppDateFormat) : SettingsEdit {
        override fun applyTo(current: AppSettings) = settingsWithDateFormat(current, dateFormat)
    }
    data class EditorCompression(val mode: EditorCompressionMode) : SettingsEdit {
        override fun applyTo(current: AppSettings) = settingsWithEditorCompression(current, mode)
    }
    data class BlackBorderCropMode(val mode: BlackBorderCropSaveMode) : SettingsEdit {
        override fun applyTo(current: AppSettings) = settingsWithBlackBorderCropSaveMode(current, mode)
    }
    data class DirectConcurrency(val count: Int) : SettingsEdit {
        init { require(count in 1..5) }
        override fun applyTo(current: AppSettings) = current.copy(save = current.save.copy(maxConcurrentDirectTasks = count))
    }
    data class SaveMethodEnabled(val method: TaskMethod, val enabled: Boolean) : SettingsEdit {
        init { require(method == TaskMethod.DIRECT || method == TaskMethod.STREAM || method == TaskMethod.RECORD) }
        override fun applyTo(current: AppSettings) = current.copy(save = current.save.withMethodEnabled(method, enabled))
    }
    data class WifiOnly(val enabled: Boolean) : SettingsEdit {
        override fun applyTo(current: AppSettings) = settingsWithWifiOnly(current, enabled)
    }
    data class SafeBoxAutoLockHours(val hours: Int) : SettingsEdit {
        override fun applyTo(current: AppSettings) = current.copy(
            safeBox = current.safeBox.copy(autoLockHours = hours.coerceIn(1, 720)),
        )
    }
    data class SafeBoxLockOnBackground(val enabled: Boolean) : SettingsEdit {
        override fun applyTo(current: AppSettings) = current.copy(
            safeBox = current.safeBox.copy(lockOnBackground = enabled),
        )
    }
}


/** Both discovery-preference surfaces dispatch against the live owner, after route/lifecycle admission. */
internal fun applyDiscoverySettingsEdit(current: AppSettings, edit: SettingsEdit.DiscoveryEdit,
    ready: Boolean, foreground: Boolean, alive: Boolean, route: EsvDestination, expectedRoute: EsvDestination): AppSettings? {
    if (!ready || !foreground || !alive || route != expectedRoute ||
        expectedRoute !in setOf(EsvDestination.DISCOVER, EsvDestination.SETTINGS)) return null
    return edit.applyTo(current)
}

internal fun mergeLoadedDiscoverySettings(current: AppSettings, loaded: AppSettings,
    discoveryEdited: Boolean, loadSucceeded: Boolean): AppSettings =
    if (loadSucceeded && !discoveryEdited) current.copy(discovery = loaded.discovery) else current

/** No captured settings snapshot; this disposable view authority ends when its control is retired. */
internal class SaveConcurrencySettingsActions(private val canAct: () -> Boolean,
    private val dispatch: (SettingsEdit.DirectConcurrency) -> Unit) {
    private var closed = false
    fun edit(edit: SettingsEdit.DirectConcurrency) { if (!closed && canAct()) dispatch(edit) }
    fun close() { closed = true }
}

/** A successful local load is required even if the application owner survived Activity recreation. */
internal fun applyDirectConcurrencySettingsEdit(current: AppSettings, edit: SettingsEdit.DirectConcurrency,
    ready: Boolean, foreground: Boolean, alive: Boolean, route: EsvDestination): AppSettings? {
    if (!ready || !foreground || !alive || route != EsvDestination.SETTINGS) return null
    return edit.applyTo(current)
}
