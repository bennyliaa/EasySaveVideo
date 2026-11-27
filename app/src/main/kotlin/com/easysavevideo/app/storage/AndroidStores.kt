package com.easysavevideo.app.storage

import android.content.Context
import android.os.Build
import android.util.AtomicFile
import com.easysavevideo.app.browser.BrowserInputPolicy
import com.easysavevideo.core.model.*
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Corrupt or legacy concurrency values fall back to the default (3) within 1..5. */
internal fun readDirectConcurrencyPreference(read: () -> Int): Int = try {
    read().takeIf { it in 1..5 } ?: 3
} catch (_: ClassCastException) { 3 }

/** Primitive settings only. All calls are made on the bounded single IO executor. */
class AndroidSettingsStore(context: Context,
    private val acceptedVaultPolicy: () -> VaultAutoLockPolicy? = { null },
    private val acceptedSaveMethodSettings: (() -> SaveSettings?)? = null,
) : SettingsStore {
    private val application = context.applicationContext
    private val prefs = context.getSharedPreferences("browser_settings_v1", Context.MODE_PRIVATE)
    @Volatile private var loadedSuccessfully = false
    override fun load(): AppSettings {
        loadedSuccessfully = false
        return AppSettings(browser = BrowserSettings(
        restoreTabs = prefs.getBoolean("restore_tabs", true),
        maxActiveWebViews = prefs.getInt("active_views", 3).coerceIn(1, 4),
        javaScriptEnabled = prefs.getBoolean("javascript", true),
        acceptThirdPartyCookies = prefs.getBoolean("third_party_cookies", false),
    ), discovery = DiscoverySettings(
        columns = prefs.getInt("discovery_columns", 2).coerceIn(1, 6),
        pageSize = prefs.getInt("discovery_page_size", 20).coerceIn(1, 100),
        repeatPolicy = RepeatPolicy.entries.firstOrNull { it.name == prefs.getString("discovery_repeat", null) } ?: RepeatPolicy.PREFER_NEW,
        mode = DiscoveryMode.entries.firstOrNull { it.name == prefs.getString("discovery_mode", null) } ?: DiscoveryMode.BALANCED,
        mode2MaxPages = prefs.getInt("discovery_mode2_max_pages", 24).coerceIn(8, 100),
        mode2MaxMainSitePages = prefs.getInt("discovery_mode2_max_main_pages", 16).coerceIn(4, 80),
        mode2RoundTimeoutSeconds = prefs.getInt("discovery_mode2_timeout_sec", 25).coerceIn(10, 120),
    ), save = SaveSettings(
        wifiOnly = prefs.getBoolean("save_wifi_only", false),
        maxConcurrentDirectTasks = readDirectConcurrencyPreference { prefs.getInt("save_direct_concurrency", 3) },
        directEnabled = readSaveMethodPreference { prefs.getBoolean("save_direct_enabled", true) },
        streamEnabled = readSaveMethodPreference { prefs.getBoolean("save_stream_enabled", true) },
        recordEnabled = readSaveMethodPreference { prefs.getBoolean("save_record_enabled", true) },
    ), vaultAutoLockPolicy = readVaultAutoLockPreference { prefs.getString("vault_auto_lock_policy", null) },
    safeBox = SafeBoxSettings(
        autoLockHours = runCatching { prefs.getInt("safebox_auto_lock_hours", 1) }.getOrDefault(1).coerceIn(1, 720),
        lockOnBackground = runCatching { prefs.getBoolean("safebox_lock_on_background", false) }.getOrDefault(false),
    ),
    editor = EditorSettings(
        EditorCompressionMode.fromKey(prefs.getString("editor_default_compression", null)),
        BlackBorderCropSaveMode.fromKey(prefs.getString("editor_black_border_save_mode", null)),
    ),
    appearance = AppearanceSettings(
        ThemeMode.fromKey(prefs.getString("ui_theme_mode", null)),
        if (Build.VERSION.SDK_INT >= 33) {
            val locales = application.getSystemService(android.app.LocaleManager::class.java).applicationLocales
            AppLanguage.fromTag(if (locales.isEmpty) "" else locales[0].toLanguageTag())
        } else AppLanguage.fromTag(prefs.getString("ui_language", null)),
        AppDateFormat.fromKey(prefs.getString("ui_date_format", null)),
    )).also { loadedSuccessfully = true }
    }
    override fun save(settings: AppSettings) = save(settings, includeSaveNetworkPreference = true,
        includeSaveConcurrencyPreference = true, includeVaultPolicy = loadedSuccessfully)
    /** Failed/unfinished loads cannot replace unknown save fields; explicit Wi-Fi edits are independent. */
    fun save(settings: AppSettings, includeSaveNetworkPreference: Boolean, includeSaveConcurrencyPreference: Boolean,
        includeVaultPolicy: Boolean = false) {
        SettingsWriteBoundary.commit(includeVaultPolicy,
            { if (loadedSuccessfully) acceptedVaultPolicy() else null }) { livePolicy ->
            prefs.edit().putBoolean("restore_tabs", settings.browser.restoreTabs)
            .apply { if (includeSaveNetworkPreference) putBoolean("save_wifi_only", settings.save.wifiOnly) }
            .apply { if (includeSaveConcurrencyPreference) putInt("save_direct_concurrency", settings.save.maxConcurrentDirectTasks) }
            .apply {
                // Methods share concurrency's successful-load admission, but resolve their live owner here.
                saveMethodPreferencesForWrite(includeSaveConcurrencyPreference, loadedSuccessfully,
                    settings.save, acceptedSaveMethodSettings)?.let { liveMethods ->
                    putBoolean("save_direct_enabled", liveMethods.directEnabled)
                    putBoolean("save_stream_enabled", liveMethods.streamEnabled)
                    putBoolean("save_record_enabled", liveMethods.recordEnabled)
                }
            }
            .apply { if (livePolicy != null) putString("vault_auto_lock_policy", livePolicy.key) }
            .putInt("active_views", settings.browser.maxActiveWebViews)
            .putBoolean("javascript", settings.browser.javaScriptEnabled)
            .putBoolean("third_party_cookies", settings.browser.acceptThirdPartyCookies)
            .putInt("discovery_columns", settings.discovery.columns).putInt("discovery_page_size", settings.discovery.pageSize)
            .putString("discovery_repeat", settings.discovery.repeatPolicy.name).putString("discovery_mode", settings.discovery.mode.name)
            .putInt("discovery_mode2_max_pages", settings.discovery.mode2MaxPages)
            .putInt("discovery_mode2_max_main_pages", settings.discovery.mode2MaxMainSitePages)
            .putInt("discovery_mode2_timeout_sec", settings.discovery.mode2RoundTimeoutSeconds)
            .putString("editor_default_compression", settings.editor.defaultCompression.key)
            .putString("editor_black_border_save_mode", settings.editor.blackBorderCropSaveMode.key)
            .putInt("safebox_auto_lock_hours", settings.safeBox.autoLockHours.coerceIn(1, 720))
            .putBoolean("safebox_lock_on_background", settings.safeBox.lockOnBackground)
            .putString("ui_theme_mode", settings.appearance.themeMode.key)
            .putString("ui_date_format", settings.appearance.dateFormat.key)
            .apply { if (Build.VERSION.SDK_INT < 33) putString("ui_language", settings.appearance.language.tag) }.commit()
        }
        if (Build.VERSION.SDK_INT >= 33) {
            // The platform is the sole locale persistence owner on API33+.
            val manager = application.getSystemService(android.app.LocaleManager::class.java)
            val requested = android.os.LocaleList.forLanguageTags(settings.appearance.language.tag)
            if (manager.applicationLocales != requested) manager.applicationLocales = requested
        }
    }
}

/** Sensitive functional state, separate from logs; no cookies or history blobs. Bounded, atomic. */
class AndroidBrowserSessionStore(context: Context) : BrowserSessionStore {
    private val file = AtomicFile(File(context.noBackupFilesDir, "browser_session_v1.bin"))
    override fun load(): BrowserSessionCheckpoint? {
        if (!file.baseFile.exists()) return null
        require(file.baseFile.length() <= BrowserSessionCodec.MAX_BYTES)
        return BrowserSessionCodec.decode(file.readFully())
    }
    override fun save(checkpoint: BrowserSessionCheckpoint) {
        val bytes = BrowserSessionCodec.encode(checkpoint)
        val stream = file.startWrite()
        try { stream.write(bytes); file.finishWrite(stream) } catch (failure: Exception) { file.failWrite(stream); throw failure }
    }
}

/** No platform logs or exception strings. 256 KiB total, seven days, ERROR enums only. */
class AndroidErrorSink(context: Context) : ErrorSink, AutoCloseable {
    private val directory = File(context.noBackupFilesDir, "technical_errors")
    private val executor = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(32), ThreadPoolExecutor.DiscardPolicy())
    init { executor.execute { runCatching { prune(System.currentTimeMillis()) } } }
    private fun prune(now: Long) {
        val day = now / (24 * 3600 * 1000L)
        directory.listFiles().orEmpty().filter { file ->
            val writtenDay = file.name.substringBefore('.').toLongOrNull()
            writtenDay == null || writtenDay < day - 6
        }.forEach { it.delete() }
        directory.listFiles().orEmpty().sortedByDescending { it.name }.drop(5).forEach { it.delete() }
    }
    override fun report(error: ErrorEnvelope) {
        runCatching { executor.execute {
            runCatching {
                directory.mkdirs()
                val now = System.currentTimeMillis()
                val day = now / (24 * 3600 * 1000L)
                prune(now)
                val current = File(directory, "$day.log")
                // Fixed daily buckets cannot indefinitely extend old records' retention.
                if (current.length() < 51 * 1024) current.appendText(
                    "$now ERROR ${error.module.name} ${error.code.name} api=${Build.VERSION.SDK_INT} http=${error.safeContext.httpStatus ?: 0}\n")
                directory.listFiles().orEmpty().sortedByDescending { it.name }.drop(5).forEach { it.delete() }
            }
        } }
    }
    fun clearAll(onDone: (() -> Unit)? = null) {
        val clearTask = {
            runCatching { directory.listFiles().orEmpty().forEach { it.deleteRecursively() } }
            runCatching { onDone?.invoke() }
        }
        if (!executor.isShutdown) {
            val scheduled = runCatching { executor.execute { clearTask() } }.isSuccess
            if (!scheduled) clearTask()
        } else {
            clearTask()
        }
    }
    override fun close() { executor.shutdown() }
}
