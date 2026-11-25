package com.easysavevideo.app.discovery

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.easysavevideo.app.browser.gecko.GeckoBridgeProtocol
import com.easysavevideo.app.browser.gecko.GeckoRuntimeOwner
import com.easysavevideo.app.browser.gecko.GeckoSessionBridgeListener
import com.easysavevideo.discovery.DiscoveryOperation
import com.easysavevideo.discovery.EngineRequest
import com.easysavevideo.verification.local.LocalDynamicRenderer
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.WebRequestError
import org.mozilla.geckoview.WebResponse
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Ephemeral isolated headless GeckoView renderer for pre-fetched HTML verification.
 * Runs in an isolated private context against a single-use localhost HTTP response with
 * strict CSP and webRequest subresource blocking so zero network fetches or persistent cookies escape.
 */
class AndroidLocalVerificationRenderer(context: Context) : LocalDynamicRenderer {
    companion object {
        internal const val MAX_HTML_BYTES = 262_144
        internal const val MAX_ENCODED_JS_CHARS = 1_200_000
        internal const val SYNTHETIC_ORIGIN = "https://esv-verification.invalid/"
        internal val OBSERVATION_SCRIPT =
            "(function(){var s=document.documentElement.outerHTML;return s.length<=$MAX_HTML_BYTES?s:null})()"

        internal fun acceptsInput(html: ByteArray, dynamicAllowed: Boolean): Boolean =
            dynamicAllowed && html.size in 1..MAX_HTML_BYTES

        internal fun acceptsEncodedResult(encoded: String?): Boolean =
            encoded != null && encoded.length <= MAX_ENCODED_JS_CHARS

        internal fun filterOutputBytes(text: String?): ByteArray? =
            text?.toByteArray(Charsets.UTF_8)?.takeIf { it.size <= MAX_HTML_BYTES }
    }

    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val busy = AtomicBoolean(false)

    override fun isPhysicallyIdle(): Boolean = !busy.get()

    override fun render(html: ByteArray, request: EngineRequest, operation: DiscoveryOperation): ByteArray? {
        if (Looper.myLooper() == Looper.getMainLooper() || !acceptsInput(html, request.dynamicAllowed) ||
            !busy.compareAndSet(false, true)
        ) {
            return null
        }

        fun nowMs(): Long = System.nanoTime() / 1_000_000L
        fun hasTime(): Boolean = nowMs() < request.deadlineMonotonicMillis && !operation.cancellation.isCancelled

        val serverSocket = try {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        } catch (_: Exception) {
            busy.set(false)
            return null
        }

        val token = UUID.randomUUID().toString().replace("-", "")
        val path = "/esv_verify_$token"
        val oneShotUrl = "http://127.0.0.1:${serverSocket.localPort}$path"
        val contextId = "esv-verify-$token"

        val done = CountDownLatch(1)
        val cleaned = CountDownLatch(1)
        val sessionRef = AtomicReference<GeckoSession?>()
        val ownerRef = AtomicReference<GeckoRuntimeOwner?>()
        val value = AtomicReference<ByteArray?>()
        val completedScript = AtomicBoolean(true)
        val stopped = AtomicBoolean(false)
        val observationStarted = AtomicBoolean(false)
        val mainLoadConsumed = AtomicBoolean(false)
        val servedOneShot = AtomicBoolean(false)

        fun current(): Boolean = !stopped.get() && hasTime()

        val httpThread = Thread(
            {
                try {
                    serverSocket.use { srv ->
                        srv.soTimeout = maxOf(250, minOf(3_000L, request.deadlineMonotonicMillis - nowMs())).toInt()
                        val client = srv.accept()
                        client.use { sock ->
                            sock.soTimeout = 1_000
                            val input = sock.getInputStream()
                            val headerBuf = StringBuilder(512)
                            var p3 = 0
                            var p2 = 0
                            var p1 = 0
                            var count = 0
                            while (count < 4096) {
                                val b = input.read()
                                if (b < 0) break
                                count++
                                headerBuf.append(b.toChar())
                                if (p3 == '\r'.code && p2 == '\n'.code && p1 == '\r'.code && b == '\n'.code) break
                                p3 = p2
                                p2 = p1
                                p1 = b
                            }
                            val requestLine = headerBuf.toString().lineSequence().firstOrNull().orEmpty()
                            val out = sock.getOutputStream()
                            if (requestLine.startsWith("GET $path ") && servedOneShot.compareAndSet(false, true)) {
                                val headers = (
                                    "HTTP/1.1 200 OK\r\n" +
                                        "Content-Type: text/html; charset=utf-8\r\n" +
                                        "Content-Length: ${html.size}\r\n" +
                                        "Cache-Control: no-store\r\n" +
                                        "Content-Security-Policy: default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'\r\n" +
                                        "Connection: close\r\n\r\n"
                                    ).toByteArray(Charsets.US_ASCII)
                                out.write(headers)
                                out.write(html)
                            } else {
                                val forbidden = (
                                    "HTTP/1.1 403 Forbidden\r\n" +
                                        "Content-Length: 0\r\n" +
                                        "Connection: close\r\n\r\n"
                                    ).toByteArray(Charsets.US_ASCII)
                                out.write(forbidden)
                            }
                            out.flush()
                        }
                    }
                } catch (_: Throwable) {
                }
            },
            "esv-verify-http",
        ).apply {
            isDaemon = true
            start()
        }

        main.post {
            if (!current()) {
                done.countDown()
                return@post
            }
            try {
                val owner = GeckoRuntimeOwner.get(context)
                ownerRef.set(owner)
                val runtime = owner.runtime
                if (!owner.available || runtime == null) {
                    done.countDown()
                    return@post
                }
                val settings = GeckoSessionSettings.Builder()
                    .usePrivateMode(true)
                    .contextId(contextId)
                    .useTrackingProtection(true)
                    .suspendMediaWhenInactive(true)
                    .allowJavascript(true)
                    .build()
                val session = GeckoSession(settings)
                sessionRef.set(session)

                session.permissionDelegate = object : GeckoSession.PermissionDelegate {
                    override fun onAndroidPermissionsRequest(
                        session: GeckoSession,
                        permissions: Array<out String>?,
                        callback: GeckoSession.PermissionDelegate.Callback,
                    ) {
                        callback.reject()
                    }

                    override fun onContentPermissionRequest(
                        session: GeckoSession,
                        perm: GeckoSession.PermissionDelegate.ContentPermission,
                    ): GeckoResult<Int> =
                        GeckoResult.fromValue(GeckoSession.PermissionDelegate.ContentPermission.VALUE_DENY)

                    override fun onMediaPermissionRequest(
                        session: GeckoSession,
                        uri: String,
                        video: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                        audio: Array<out GeckoSession.PermissionDelegate.MediaSource>?,
                        callback: GeckoSession.PermissionDelegate.MediaCallback,
                    ) {
                        callback.reject()
                    }
                }

                session.promptDelegate = object : GeckoSession.PromptDelegate {
                    override fun onAlertPrompt(
                        session: GeckoSession,
                        prompt: GeckoSession.PromptDelegate.AlertPrompt,
                    ) = GeckoResult.fromValue(prompt.dismiss())

                    override fun onBeforeUnloadPrompt(
                        session: GeckoSession,
                        prompt: GeckoSession.PromptDelegate.BeforeUnloadPrompt,
                    ) = GeckoResult.fromValue(prompt.dismiss())

                    override fun onRepostConfirmPrompt(
                        session: GeckoSession,
                        prompt: GeckoSession.PromptDelegate.RepostConfirmPrompt,
                    ) = GeckoResult.fromValue(prompt.dismiss())

                    override fun onButtonPrompt(
                        session: GeckoSession,
                        prompt: GeckoSession.PromptDelegate.ButtonPrompt,
                    ) = GeckoResult.fromValue(prompt.dismiss())

                    override fun onTextPrompt(
                        session: GeckoSession,
                        prompt: GeckoSession.PromptDelegate.TextPrompt,
                    ) = GeckoResult.fromValue(prompt.dismiss())

                    override fun onAuthPrompt(
                        session: GeckoSession,
                        prompt: GeckoSession.PromptDelegate.AuthPrompt,
                    ) = GeckoResult.fromValue(prompt.dismiss())

                    override fun onChoicePrompt(
                        session: GeckoSession,
                        prompt: GeckoSession.PromptDelegate.ChoicePrompt,
                    ) = GeckoResult.fromValue(prompt.dismiss())

                    override fun onFilePrompt(
                        session: GeckoSession,
                        prompt: GeckoSession.PromptDelegate.FilePrompt,
                    ) = GeckoResult.fromValue(prompt.dismiss())

                    override fun onPopupPrompt(
                        session: GeckoSession,
                        prompt: GeckoSession.PromptDelegate.PopupPrompt,
                    ) = GeckoResult.fromValue(prompt.dismiss())
                }

                session.navigationDelegate = object : GeckoSession.NavigationDelegate {
                    override fun onLoadRequest(
                        session: GeckoSession,
                        req: GeckoSession.NavigationDelegate.LoadRequest,
                    ): GeckoResult<AllowOrDeny> {
                        val allow = !stopped.get() && req.uri == oneShotUrl && mainLoadConsumed.compareAndSet(false, true)
                        return GeckoResult.fromValue(if (allow) AllowOrDeny.ALLOW else AllowOrDeny.DENY)
                    }

                    override fun onSubframeLoadRequest(
                        session: GeckoSession,
                        req: GeckoSession.NavigationDelegate.LoadRequest,
                    ): GeckoResult<AllowOrDeny> = GeckoResult.fromValue(AllowOrDeny.DENY)

                    override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? = null

                    override fun onLoadError(
                        session: GeckoSession,
                        uri: String?,
                        error: WebRequestError,
                    ): GeckoResult<String>? {
                        done.countDown()
                        return null
                    }
                }

                session.contentDelegate = object : GeckoSession.ContentDelegate {
                    override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                        stopped.set(true)
                        done.countDown()
                    }

                    override fun onCrash(session: GeckoSession) {
                        stopped.set(true)
                        completedScript.set(true)
                        done.countDown()
                    }

                    override fun onKill(session: GeckoSession) {
                        stopped.set(true)
                        completedScript.set(true)
                        done.countDown()
                    }
                }

                session.progressDelegate = object : GeckoSession.ProgressDelegate {
                    override fun onPageStop(session: GeckoSession, success: Boolean) {
                        if (!success || !current()) {
                            done.countDown()
                            return
                        }
                        // One bounded observation series; timers/selectors are compiled, not supplied by pages.
                        if (observationStarted.getAndSet(true)) return
                        val observationEnd = minOf(request.deadlineMonotonicMillis - 100L, nowMs() + 800L)
                        var attempts = 0
                        fun observe() {
                            if (!current()) {
                                done.countDown()
                                return
                            }
                            attempts++
                            completedScript.set(false)
                            val timeoutMs = maxOf(100L, minOf(500L, request.deadlineMonotonicMillis - nowMs()))
                            owner.bridge.extractVerificationHtml(session, MAX_HTML_BYTES, timeoutMs) { text ->
                                completedScript.set(true)
                                if (!current()) {
                                    done.countDown()
                                    return@extractVerificationHtml
                                }
                                val bytes = filterOutputBytes(text)
                                if (bytes != null) {
                                    if (text?.contains("<video", ignoreCase = true) == true ||
                                        attempts >= 16 ||
                                        nowMs() >= observationEnd
                                    ) {
                                        value.set(bytes)
                                        done.countDown()
                                    } else {
                                        main.postDelayed({ observe() }, 50L)
                                    }
                                } else if (text == null && attempts < 16 && nowMs() < observationEnd) {
                                    main.postDelayed({ observe() }, 50L)
                                } else {
                                    done.countDown()
                                }
                            }
                        }
                        observe()
                    }
                }

                owner.bridge.registerSession(
                    session,
                    object : GeckoSessionBridgeListener {
                        override fun currentDocumentUrl(): String = oneShotUrl
                        override fun isPrivateSession(): Boolean = true
                        override fun onNetCue(event: GeckoBridgeProtocol.NetCueEvent) = Unit
                    },
                )
                session.open(runtime)
                session.setActive(true)
                val regTimeout = maxOf(200L, minOf(3_000L, request.deadlineMonotonicMillis - nowMs()))
                owner.bridge.registerOfflineUrl(oneShotUrl, regTimeout) { registered ->
                    if (!current() || !registered) {
                        done.countDown()
                    } else {
                        session.loadUri(oneShotUrl)
                    }
                }
            } catch (_: Exception) {
                completedScript.set(true)
                done.countDown()
            }
        }

        try {
            while (current() && !done.await(10L, TimeUnit.MILLISECONDS)) {
                // Bounded wait loop until script finishes, cancellation triggers, or deadline expires.
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            stopped.set(true)
            runCatching { serverSocket.close() }
            runCatching { httpThread.join(100L) }
            main.post {
                var destructionReturned = false
                try {
                    val owner = ownerRef.getAndSet(null)
                    owner?.bridge?.unregisterOfflineUrl(oneShotUrl)
                    sessionRef.getAndSet(null)?.let { session ->
                        owner?.bridge?.unregisterSession(session)
                        runCatching { session.stop() }
                        runCatching { session.close() }
                    }
                    owner?.clearPrivateContextData(contextId) {}
                    destructionReturned = true
                } catch (_: Exception) {
                    // Unproven cleanup keeps the physical slot quarantined.
                } finally {
                    // A hung/unfinished renderer cannot be claimed physically idle merely because teardown ran.
                    if (destructionReturned && (completedScript.get() || cleaned.count == 0L)) {
                        busy.set(false)
                    }
                    cleaned.countDown()
                }
            }
            try {
                cleaned.await(500L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }

        return if (!operation.cancellation.isCancelled && nowMs() < request.deadlineMonotonicMillis &&
            completedScript.get() && !busy.get()
        ) {
            value.get()
        } else {
            null
        }
    }
}
