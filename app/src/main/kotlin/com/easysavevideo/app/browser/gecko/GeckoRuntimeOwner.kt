package com.easysavevideo.app.browser.gecko

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.StorageController

/**
 * Process-scoped owner of the single [GeckoRuntime] instance and built-in [GeckoPageBridge].
 * All methods must run on the main thread.
 */
internal class GeckoRuntimeOwner private constructor(appContext: Context) {
    private val main = Handler(Looper.getMainLooper())
    val bridge = GeckoPageBridge(main)
    @Volatile var available: Boolean = false
        private set
    val runtime: GeckoRuntime?
    @Volatile var defaultUserAgent: String = ""
        private set

    init {
        var created: GeckoRuntime? = null
        try {
            val contentBlocking = ContentBlocking.Settings.Builder()
                .safeBrowsing(ContentBlocking.SafeBrowsing.DEFAULT)
                .enhancedTrackingProtectionLevel(ContentBlocking.EtpLevel.DEFAULT)
                .cookieBehavior(ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY)
                .cookieBehaviorPrivateMode(ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY)
                .build()
            val settings = GeckoRuntimeSettings.Builder()
                .javaScriptEnabled(true)
                .remoteDebuggingEnabled(false)
                .consoleOutput(false)
                .debugLogging(false)
                .loginAutofillEnabled(false)
                .aboutConfigEnabled(false)
                .extensionsWebAPIEnabled(false)
                .contentBlocking(contentBlocking)
                .build()
            created = GeckoRuntime.create(appContext, settings)
            defaultUserAgent = runCatching { GeckoSession.getDefaultUserAgent() }.getOrDefault("")
            created.webExtensionController
                .ensureBuiltIn(GeckoBridgeProtocol.EXT_ASSET_URI, GeckoBridgeProtocol.EXT_ID)
                .accept(
                    { ext ->
                        val builtIn = ext ?: return@accept
                        bridge.onExtensionReady(builtIn)
                        if (builtIn.metaData?.allowedInPrivateBrowsing != true) {
                            created.webExtensionController
                                .setAllowedInPrivateBrowsing(builtIn, true)
                                .accept(
                                    { updated ->
                                        if (updated != null && updated !== builtIn) {
                                            bridge.onExtensionReady(updated)
                                        }
                                    },
                                    { _ -> },
                                )
                        }
                    },
                    { _ -> },
                )
            available = true
        } catch (_: Throwable) {
            created = null
            available = false
        }
        runtime = created
    }

    fun warmUp() {
        runCatching { runtime?.warmUp() }
    }

    fun applyJavaScriptEnabled(enabled: Boolean) {
        runCatching { runtime?.settings?.setJavaScriptEnabled(enabled) }
    }

    fun applyThirdPartyCookies(acceptThirdParty: Boolean) {
        val cb = runtime?.settings?.contentBlocking ?: return
        val behavior = if (acceptThirdParty) {
            ContentBlocking.CookieBehavior.ACCEPT_ALL
        } else {
            ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY
        }
        cb.setCookieBehavior(behavior)
        cb.setCookieBehaviorPrivateMode(behavior)
    }

    fun clearOrdinaryCookies(onComplete: (Boolean) -> Unit) {
        val rt = runtime
        if (rt == null) {
            onComplete(false)
            return
        }
        try {
            rt.storageController.clearData(StorageController.ClearFlags.COOKIES).accept(
                { _ -> onComplete(true) },
                { _ -> onComplete(false) },
            )
        } catch (_: Exception) {
            onComplete(false)
        }
    }

    fun clearCaches() {
        val rt = runtime ?: throw IllegalStateException("GeckoRuntime unavailable")
        rt.storageController.clearData(StorageController.ClearFlags.ALL_CACHES)
    }

    fun clearPrivateContextData(contextId: String, onComplete: () -> Unit) {
        val rt = runtime
        if (rt != null) {
            runCatching { rt.storageController.clearDataForSessionContext(contextId) }
        }
        main.post(onComplete)
    }

    companion object {
        private var instance: GeckoRuntimeOwner? = null

        fun get(context: Context): GeckoRuntimeOwner {
            check(Looper.myLooper() == Looper.getMainLooper())
            return instance ?: GeckoRuntimeOwner(context.applicationContext).also { instance = it }
        }

        fun peek(): GeckoRuntimeOwner? = instance
    }
}
