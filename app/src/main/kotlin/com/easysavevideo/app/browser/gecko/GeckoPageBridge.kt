package com.easysavevideo.app.browser.gecko

import android.os.Handler
import android.os.Looper
import com.easysavevideo.app.browser.DocumentMediaCueStore
import com.easysavevideo.app.browser.ObservedMediaCue
import org.json.JSONObject
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebExtension
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicLong

/** Pure-Kotlin helper constants & parsing helpers for unit testing without Android Runtime. */
internal object GeckoBridgeProtocol {
    const val EXT_ASSET_URI = "resource://android/assets/esv-gecko-bridge/"
    const val EXT_ID = "esv-gecko-bridge@easysavevideo.local"
    const val NET_APP = "esvNetBridge"
    const val PAGE_APP = "esvPageBridge"
    const val MAX_COOKIE_HEADER_CHARS = 16_384

    data class NetCueEvent(
        val tabId: Int,
        val sessionToken: String,
        val isPrivate: Boolean,
        val url: String,
        val documentUrl: String,
        val isMainFrame: Boolean,
        val statusCode: Int,
        val referer: String?,
        val origin: String?,
        val requestHeaders: Map<String, String>,
        val responseHeaders: Map<String, String>,
        val isChallengeSubresource: Boolean,
        val isChallengeMain: Boolean,
    )

    fun parseNetCue(raw: JSONObject): NetCueEvent? = parseNetCueFields(
        tabId = raw.optInt("tabId", -1),
        sessionToken = raw.optString("sessionToken"),
        isPrivate = raw.optBoolean("isPrivate", false),
        url = raw.optString("url"),
        documentUrl = raw.optString("documentUrl"),
        isMainFrame = raw.optBoolean("isMainFrame", false),
        statusCode = raw.optInt("statusCode", 0),
        referer = raw.optString("referer").takeIf { it.isNotEmpty() },
        origin = raw.optString("origin").takeIf { it.isNotEmpty() },
        range = raw.optString("range").takeIf { it.isNotEmpty() },
        accept = raw.optString("accept").takeIf { it.isNotEmpty() },
        contentType = raw.optString("contentType").takeIf { it.isNotEmpty() },
        contentLength = raw.optString("contentLength").takeIf { it.isNotEmpty() },
        cfMitigated = raw.optString("cfMitigated").takeIf { it.isNotEmpty() },
        isChallengeSubresource = raw.optBoolean("isChallengeSubresource", false),
        isChallengeMain = raw.optBoolean("isChallengeMain", false),
    )

    fun parseNetCueFields(
        tabId: Int = -1,
        sessionToken: String = "",
        isPrivate: Boolean = false,
        url: String? = null,
        documentUrl: String? = null,
        isMainFrame: Boolean = false,
        statusCode: Int = 0,
        referer: String? = null,
        origin: String? = null,
        range: String? = null,
        accept: String? = null,
        contentType: String? = null,
        contentLength: String? = null,
        cfMitigated: String? = null,
        isChallengeSubresource: Boolean = false,
        isChallengeMain: Boolean = false,
    ): NetCueEvent? {
        val validUrl = url?.takeIf { it.length in 1..8192 } ?: return null
        val safeReferer = DocumentMediaCueStore.sanitizePublicHttpsReferer(referer?.takeIf { it.isNotEmpty() })
        val safeOrigin = DocumentMediaCueStore.sanitizePublicHttpsOrigin(origin?.takeIf { it.isNotEmpty() })
        val reqHeaders = LinkedHashMap<String, String>(4)
        if (safeReferer != null) reqHeaders["Referer"] = safeReferer
        if (safeOrigin != null) reqHeaders["Origin"] = safeOrigin
        range?.takeIf { it.isNotEmpty() }?.let { reqHeaders["Range"] = it }
        accept?.takeIf { it.isNotEmpty() }?.let { reqHeaders["Accept"] = it }

        val respHeaders = LinkedHashMap<String, String>(3)
        contentType?.takeIf { it.isNotEmpty() }?.let { respHeaders["Content-Type"] = it }
        contentLength?.takeIf { it.isNotEmpty() }?.let { respHeaders["Content-Length"] = it }
        cfMitigated?.takeIf { it.isNotEmpty() }?.let { respHeaders["cf-mitigated"] = it }

        return NetCueEvent(
            tabId = tabId,
            sessionToken = sessionToken,
            isPrivate = isPrivate,
            url = validUrl,
            documentUrl = documentUrl.orEmpty(),
            isMainFrame = isMainFrame,
            statusCode = statusCode,
            referer = safeReferer,
            origin = safeOrigin,
            requestHeaders = reqHeaders,
            responseHeaders = respHeaders,
            isChallengeSubresource = isChallengeSubresource,
            isChallengeMain = isChallengeMain,
        )
    }

    fun sanitizeCookieHeader(raw: String?): String? =
        raw?.takeIf { it.isNotBlank() && it.none { ch -> ch == '\r' || ch == '\n' || ch < ' ' } }
            ?.take(MAX_COOKIE_HEADER_CHARS)

    data class FullscreenVideoState(
        val found: Boolean,
        val paused: Boolean,
        val currentTimeSeconds: Double,
        val durationSeconds: Double,
        val loop: Boolean,
        val ended: Boolean = false,
    )

    fun parseFullscreenVideoState(raw: String?): FullscreenVideoState? {
        val text = raw?.takeIf { it.isNotBlank() } ?: return null
        return try {
            val obj = JSONObject(text)
            val found = obj.optBoolean("found", false)
            val paused = obj.optBoolean("paused", false)
            val current = obj.optDouble("currentTime", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            val duration = obj.optDouble("duration", 0.0).takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            val loop = obj.optBoolean("loop", false)
            val ended = obj.optBoolean("ended", false)
            FullscreenVideoState(found, paused, current, duration, loop, ended)
        } catch (_: Exception) {
            null
        }
    }
}

internal interface GeckoSessionBridgeListener {
    fun currentDocumentUrl(): String?
    fun isPrivateSession(): Boolean
    fun onNetCue(event: GeckoBridgeProtocol.NetCueEvent)
    fun onDocumentDomReady(href: String) = Unit
    fun onFullscreenVideoEnded() = Unit
}

/**
 * Main-thread bridge between the built-in WebExtension (`esv-gecko-bridge`) and active [GeckoSession]s.
 * Zero page JS hooking; `netCue` comes strictly from passive WebExtension `webRequest` observers.
 */
internal class GeckoPageBridge(
    private val main: Handler = Handler(Looper.getMainLooper()),
) {
    private class PendingRequest(
        val onResult: (Any?) -> Unit,
        val timeoutTask: Runnable,
    )

    private val reqSeq = AtomicLong(0L)
    private val sessions = IdentityHashMap<GeckoSession, GeckoSessionBridgeListener>()
    private val pendingExtensionAttach = LinkedHashMap<GeckoSession, Boolean>()
    private val pagePortsBySession = IdentityHashMap<GeckoSession, WebExtension.Port>()
    private val sessionsByToken = HashMap<String, GeckoSession>()
    private val tokensBySession = IdentityHashMap<GeckoSession, String>()
    private val sessionsByTabId = HashMap<Int, GeckoSession>()
    private val pendingNetCommands = ArrayList<JSONObject>(16)
    private val pendingRpc = HashMap<String, PendingRequest>()
    private var attachedExtension: WebExtension? = null
    private var netPort: WebExtension.Port? = null

    val netMessageDelegate = object : WebExtension.MessageDelegate {
        override fun onConnect(port: WebExtension.Port) {
            if (port.name != GeckoBridgeProtocol.NET_APP) return
            netPort = port
            port.setDelegate(object : WebExtension.PortDelegate {
                override fun onPortMessage(message: Any, p: WebExtension.Port) {
                    val obj = message as? JSONObject ?: return
                    handleNetMessage(obj)
                }

                override fun onDisconnect(p: WebExtension.Port) {
                    if (netPort === p) netPort = null
                }
            })
            if (pendingNetCommands.isNotEmpty()) {
                val queued = pendingNetCommands.toList()
                pendingNetCommands.clear()
                queued.forEach { cmd ->
                    runCatching { port.postMessage(cmd) }
                }
            }
        }
    }

    val sessionMessageDelegate = object : WebExtension.MessageDelegate {
        override fun onConnect(port: WebExtension.Port) {
            if (port.name != GeckoBridgeProtocol.PAGE_APP) return
            val session = port.sender.session ?: return
            if (!port.sender.isTopLevel || session !in sessions) return
            pagePortsBySession[session] = port
            port.setDelegate(object : WebExtension.PortDelegate {
                override fun onPortMessage(message: Any, p: WebExtension.Port) {
                    val obj = message as? JSONObject ?: return
                    if (pagePortsBySession[session] !== p) return
                    handlePageMessage(session, obj)
                }

                override fun onDisconnect(p: WebExtension.Port) {
                    if (pagePortsBySession[session] === p) {
                        pagePortsBySession.remove(session)
                    }
                }
            })
        }
    }

    fun onExtensionReady(extension: WebExtension) {
        checkMain()
        attachedExtension = extension
        extension.setMessageDelegate(netMessageDelegate, GeckoBridgeProtocol.NET_APP)
        val waiting = pendingExtensionAttach.keys.toList()
        pendingExtensionAttach.clear()
        waiting.forEach { session ->
            if (session in sessions) {
                runCatching {
                    session.webExtensionController.setMessageDelegate(
                        extension,
                        sessionMessageDelegate,
                        GeckoBridgeProtocol.PAGE_APP,
                    )
                }
            }
        }
    }

    fun registerSession(session: GeckoSession, listener: GeckoSessionBridgeListener) {
        checkMain()
        sessions[session] = listener
        val ext = attachedExtension
        if (ext != null) {
            runCatching {
                session.webExtensionController.setMessageDelegate(
                    ext,
                    sessionMessageDelegate,
                    GeckoBridgeProtocol.PAGE_APP,
                )
            }
        } else {
            pendingExtensionAttach[session] = true
        }
    }

    fun unregisterSession(session: GeckoSession) {
        checkMain()
        sessions.remove(session)
        pendingExtensionAttach.remove(session)
        pagePortsBySession.remove(session)?.let { port ->
            runCatching { port.disconnect() }
        }
        tokensBySession.remove(session)?.let { token ->
            sessionsByToken.remove(token)
        }
        val tabIter = sessionsByTabId.entries.iterator()
        while (tabIter.hasNext()) {
            if (tabIter.next().value === session) tabIter.remove()
        }
    }

    fun checkVideoPresence(session: GeckoSession, timeoutMs: Long = 1_000L, callback: (String?) -> Unit) {
        checkMain()
        sendPageCommand(session, "checkVideoPresence", null, timeoutMs) { result ->
            callback(result as? String)
        }
    }

    fun inspectPageSave(session: GeckoSession, timeoutMs: Long = 5_000L, callback: (String?) -> Unit) {
        checkMain()
        sendPageCommand(session, "inspectPageSave", null, timeoutMs) { result ->
            callback(result as? String)
        }
    }

    fun getVideoState(session: GeckoSession, timeoutMs: Long = 1_200L, callback: (GeckoBridgeProtocol.FullscreenVideoState?) -> Unit) {
        checkMain()
        sendPageCommand(session, "getVideoState", null, timeoutMs) { result ->
            callback(GeckoBridgeProtocol.parseFullscreenVideoState(result as? String))
        }
    }

    fun toggleVideoPlayPause(session: GeckoSession, timeoutMs: Long = 1_200L, callback: (GeckoBridgeProtocol.FullscreenVideoState?) -> Unit) {
        checkMain()
        sendPageCommand(session, "toggleVideoPlayPause", null, timeoutMs) { result ->
            callback(GeckoBridgeProtocol.parseFullscreenVideoState(result as? String))
        }
    }

    fun setVideoPaused(
        session: GeckoSession,
        paused: Boolean,
        awaitPlaying: Boolean = false,
        timeoutMs: Long = 1_200L,
        callback: (GeckoBridgeProtocol.FullscreenVideoState?) -> Unit,
    ) {
        checkMain()
        val extra = JSONObject().put("paused", paused)
        if (awaitPlaying) extra.put("awaitPlaying", true)
        sendPageCommand(session, "setVideoPaused", extra, timeoutMs) { result ->
            callback(GeckoBridgeProtocol.parseFullscreenVideoState(result as? String))
        }
    }

    fun seekVideo(session: GeckoSession, seconds: Double, timeoutMs: Long = 1_200L, callback: (GeckoBridgeProtocol.FullscreenVideoState?) -> Unit) {
        checkMain()
        val extra = JSONObject().put("seconds", seconds.coerceAtLeast(0.0))
        sendPageCommand(session, "seekVideo", extra, timeoutMs) { result ->
            callback(GeckoBridgeProtocol.parseFullscreenVideoState(result as? String))
        }
    }

    fun setVideoLoop(session: GeckoSession, loop: Boolean, timeoutMs: Long = 1_200L, callback: (GeckoBridgeProtocol.FullscreenVideoState?) -> Unit) {
        checkMain()
        val extra = JSONObject().put("loop", loop)
        sendPageCommand(session, "setVideoLoop", extra, timeoutMs) { result ->
            callback(GeckoBridgeProtocol.parseFullscreenVideoState(result as? String))
        }
    }

    fun setFullscreenControlsHidden(
        session: GeckoSession,
        hidden: Boolean,
        timeoutMs: Long = 1_200L,
        callback: (Boolean) -> Unit = {},
    ) {
        checkMain()
        val extra = JSONObject().put("hidden", hidden)
        sendPageCommand(session, "setFullscreenControlsHidden", extra, timeoutMs) { result ->
            callback(result == true)
        }
    }

    fun extractVerificationHtml(
        session: GeckoSession,
        maxBytes: Int,
        timeoutMs: Long = 800L,
        callback: (String?) -> Unit,
    ) {
        checkMain()
        val extra = JSONObject().put("maxBytes", maxBytes)
        sendPageCommand(session, "extractOuterHtml", extra, timeoutMs) { result ->
            callback(result as? String)
        }
    }

    fun queryCookies(
        url: String,
        privateMode: Boolean,
        timeoutMs: Long = 1_500L,
        callback: (String?) -> Unit,
    ) {
        checkMain()
        val reqId = nextReqId()
        registerPendingRpc(reqId, timeoutMs) { value ->
            callback(GeckoBridgeProtocol.sanitizeCookieHeader(value as? String))
        }
        val msg = JSONObject()
            .put("cmd", "getCookies")
            .put("reqId", reqId)
            .put("url", url)
            .put("privateMode", privateMode)
        if (!sendNetCommand(msg)) {
            completePendingRpc(reqId, null)
        }
    }

    fun registerOfflineUrl(url: String, timeoutMs: Long = 3_000L, callback: (Boolean) -> Unit) {
        checkMain()
        val reqId = nextReqId()
        registerPendingRpc(reqId, timeoutMs) { value ->
            callback(value == true)
        }
        val msg = JSONObject()
            .put("cmd", "registerOfflineUrl")
            .put("reqId", reqId)
            .put("url", url)
        sendNetCommand(msg, queueIfDisconnected = true)
    }

    fun unregisterOfflineUrl(url: String) {
        checkMain()
        val msg = JSONObject()
            .put("cmd", "unregisterOfflineUrl")
            .put("url", url)
        sendNetCommand(msg, queueIfDisconnected = false)
    }

    private fun handlePageMessage(session: GeckoSession, msg: JSONObject) {
        when (msg.optString("type")) {
            "hello" -> {
                val token = msg.optString("sessionToken").takeIf { it.isNotEmpty() } ?: return
                tokensBySession[session]?.let { old -> sessionsByToken.remove(old) }
                tokensBySession[session] = token
                sessionsByToken[token] = session
            }
            "domReady" -> {
                val href = msg.optString("href").takeIf { it.isNotEmpty() } ?: return
                sessions[session]?.onDocumentDomReady(href)
            }
            "fullscreenVideoEnded" -> {
                sessions[session]?.onFullscreenVideoEnded()
            }
            "presenceResult" -> {
                val reqId = msg.optString("reqId")
                val value = if (msg.isNull("result")) null else msg.optString("result")
                completePendingRpc(reqId, value)
            }
            "saveInspectResult" -> {
                val reqId = msg.optString("reqId")
                val payload = if (msg.isNull("payload")) null else msg.optString("payload")
                completePendingRpc(reqId, payload)
            }
            "outerHtmlResult" -> {
                val reqId = msg.optString("reqId")
                val html = if (msg.isNull("html")) null else msg.optString("html")
                completePendingRpc(reqId, html)
            }
            "videoStateResult" -> {
                val reqId = msg.optString("reqId")
                val state = if (msg.isNull("state")) null else msg.optString("state")
                completePendingRpc(reqId, state)
            }
            "fullscreenControlsResult" -> {
                val reqId = msg.optString("reqId")
                val ok = msg.optBoolean("ok", false)
                completePendingRpc(reqId, ok)
            }
        }
    }

    private fun handleNetMessage(msg: JSONObject) {
        when (msg.optString("type")) {
            "offlineRegistered" -> {
                completePendingRpc(msg.optString("reqId"), true)
            }
            "cookiesResult" -> {
                val reqId = msg.optString("reqId")
                val cookie = if (msg.isNull("cookie")) null else msg.optString("cookie")
                completePendingRpc(reqId, cookie)
            }
            "tabBound" -> {
                val tabId = msg.optInt("tabId", -1)
                val token = msg.optString("sessionToken")
                if (tabId >= 0 && token.isNotEmpty()) {
                    sessionsByToken[token]?.let { session ->
                        sessionsByTabId[tabId] = session
                    }
                }
            }
            "netCue" -> {
                val event = GeckoBridgeProtocol.parseNetCue(msg) ?: return
                val targetSession = resolveSession(event) ?: return
                sessions[targetSession]?.onNetCue(event)
            }
        }
    }

    private fun resolveSession(event: GeckoBridgeProtocol.NetCueEvent): GeckoSession? {
        if (event.sessionToken.isNotEmpty()) {
            sessionsByToken[event.sessionToken]?.let { if (it in sessions) return it }
        }
        if (event.tabId >= 0) {
            sessionsByTabId[event.tabId]?.let { if (it in sessions) return it }
        }
        val docUrl = event.documentUrl.ifEmpty { if (event.isMainFrame) event.url else "" }
        if (docUrl.isNotEmpty()) {
            for ((session, listener) in sessions) {
                if (listener.isPrivateSession() == event.isPrivate && listener.currentDocumentUrl() == docUrl) {
                    return session
                }
            }
        }
        val matchingSessions = sessions.entries.filter { it.value.isPrivateSession() == event.isPrivate }
        if (matchingSessions.size == 1) {
            return matchingSessions[0].key
        }
        return null
    }

    private fun sendPageCommand(
        session: GeckoSession,
        cmd: String,
        extra: JSONObject?,
        timeoutMs: Long,
        onResult: (Any?) -> Unit,
    ) {
        val port = pagePortsBySession[session]
        if (port == null || session !in sessions) {
            onResult(null)
            return
        }
        val reqId = nextReqId()
        registerPendingRpc(reqId, timeoutMs, onResult)
        val payload = (extra ?: JSONObject())
            .put("cmd", cmd)
            .put("reqId", reqId)
        try {
            port.postMessage(payload)
        } catch (_: Exception) {
            completePendingRpc(reqId, null)
        }
    }

    private fun sendNetCommand(msg: JSONObject, queueIfDisconnected: Boolean = false): Boolean {
        val port = netPort
        if (port == null) {
            if (queueIfDisconnected && pendingNetCommands.size < 32) {
                pendingNetCommands.add(msg)
                return true
            }
            return false
        }
        return try {
            port.postMessage(msg)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun registerPendingRpc(reqId: String, timeoutMs: Long, onResult: (Any?) -> Unit) {
        val timeoutTask = Runnable {
            pendingRpc.remove(reqId)?.onResult?.invoke(null)
        }
        pendingRpc[reqId] = PendingRequest(onResult, timeoutTask)
        main.postDelayed(timeoutTask, timeoutMs)
    }

    private fun completePendingRpc(reqId: String, value: Any?) {
        val pending = pendingRpc.remove(reqId) ?: return
        main.removeCallbacks(pending.timeoutTask)
        pending.onResult(value)
    }

    private fun nextReqId(): String = "r-${reqSeq.incrementAndGet()}"

    private fun checkMain() {
        check(Looper.myLooper() == Looper.getMainLooper())
    }
}
