package com.easysavevideo.save.network

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.Timeout
import okio.buffer
import java.io.IOException
import java.net.CookieHandler
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpCookie
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** A scripted reply for one cookie-isolated adapter request. No network work is ever performed. */
internal class IsolatedReply(val code: Int = 200, bytes: ByteArray = ByteArray(0),
                             val headers: List<Pair<String, String>> = emptyList()) {
    @Volatile var closed = false
    private val data = Buffer().write(bytes)
    val body: ResponseBody = object : ResponseBody() {
        private val tracked: BufferedSource = object : ForwardingSource(data as Source) {
            override fun close() { closed = true; super.close() }
        }.buffer()
        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = bytes.size.toLong()
        override fun source(): BufferedSource = tracked
    }
}

/** A cookie-isolating factory that returns real OkHttpsURLConnection adapters over scripted calls. */
internal class IsolatedFactory(vararg replies: IsolatedReply) : CookieIsolatingConnectionFactory {
    private val pending = ArrayDeque(replies.toList())
    val replies = replies.toList()
    val requests = CopyOnWriteArrayList<Request>()
    override fun open(uri: URI, connectTimeoutMillis: Int): HttpURLConnection = OkHttpsURLConnection(uri.toURL()) { _, _ ->
        Call.Factory { request -> ScriptedIsolatedCall(request) {
            requests += it
            val reply = synchronized(pending) { pending.removeFirst() }
            Response.Builder().request(it).protocol(Protocol.HTTP_1_1).code(reply.code).message("Synthetic")
                .body(reply.body).apply { reply.headers.forEach { (name, value) -> addHeader(name, value) } }.build()
        } }
    }
}

/** The release-factory label on a platform-style connection: must still fail closed. */
internal class MislabelledFactory(private val delegate: DirectConnectionFactory) : CookieIsolatingConnectionFactory {
    override fun open(uri: URI, connectTimeoutMillis: Int): HttpURLConnection = delegate.open(uri, connectTimeoutMillis)
}

private class ScriptedIsolatedCall(private val request: Request, private val respond: (Request) -> Response) : Call {
    @Volatile private var cancelled = false
    @Volatile private var executed = false
    override fun request() = request
    override fun execute(): Response {
        executed = true
        if (cancelled) throw IOException("Canceled")
        return respond(request)
    }
    override fun enqueue(responseCallback: Callback) = throw AssertionError("No async calls")
    override fun cancel() { cancelled = true }
    override fun isExecuted() = executed
    override fun isCanceled() = cancelled
    override fun timeout() = Timeout.NONE
    override fun clone(): Call = throw AssertionError("No clones")
}

/** A process-global handler with a preset cookie for every origin; counts any read or write. */
internal class RecordingGlobalCookies : CookieManager(null, CookiePolicy.ACCEPT_ALL) {
    val reads = AtomicInteger(); val writes = AtomicInteger()
    override fun get(uri: URI, requestHeaders: Map<String, List<String>>): Map<String, List<String>> {
        reads.incrementAndGet(); return mapOf("Cookie" to listOf("global=leak"))
    }
    override fun put(uri: URI, responseHeaders: Map<String, List<String>>) {
        writes.incrementAndGet(); super.put(uri, responseHeaders)
    }
    companion object {
        fun <T> installed(block: (RecordingGlobalCookies) -> T): T {
            val original = CookieHandler.getDefault()
            val handler = RecordingGlobalCookies().apply {
                cookieStore.add(URI("https://media.example.invalid/"), HttpCookie("preset", "global").apply { path = "/"; version = 0 })
            }
            try { CookieHandler.setDefault(handler); return block(handler) } finally { CookieHandler.setDefault(original) }
        }
    }
}
