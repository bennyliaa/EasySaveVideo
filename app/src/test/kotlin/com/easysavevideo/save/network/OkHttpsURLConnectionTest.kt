package com.easysavevideo.save.network

import com.easysavevideo.save.SaveError
import com.easysavevideo.save.SaveFailure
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
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Scripted OkHttp calls only: no DNS, socket or TLS work happens in these tests. */
class OkHttpsURLConnectionTest {
    private val url = URL("https://media.example.invalid/selected.mp4?synthetic=1")

    private class TrackedBody(bytes: ByteArray, private val failRead: Boolean = false) : ResponseBody() {
        @Volatile var closed = false
        private val data = Buffer().write(bytes)
        private val tracked: BufferedSource = object : ForwardingSource(data as Source) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (failRead) throw IOException("synthetic-read")
                return super.read(sink, byteCount)
            }
            override fun close() { closed = true; super.close() }
        }.buffer()
        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = -1
        override fun source(): BufferedSource = tracked
    }

    private class ScriptedCall(private val request: Request, private val respond: (Request) -> Response) : Call {
        @Volatile var cancelled = false
        @Volatile var executed = false
        val cancelledLatch = CountDownLatch(1)
        override fun request() = request
        override fun execute(): Response {
            executed = true
            if (cancelled) throw IOException("Canceled")
            return respond(request)
        }
        override fun enqueue(responseCallback: Callback) = throw AssertionError("No async calls")
        override fun cancel() { cancelled = true; cancelledLatch.countDown() }
        override fun isExecuted() = executed
        override fun isCanceled() = cancelled
        override fun timeout() = Timeout.NONE
        override fun clone(): Call = throw AssertionError("No clones")
    }

    private class Script(val respond: (Request) -> Response) {
        val timeouts = mutableListOf<Pair<Int, Int>>()
        val calls = mutableListOf<ScriptedCall>()
        fun connection(url: URL) = OkHttpsURLConnection(url) { connect, read ->
            timeouts += connect to read
            Call.Factory { request -> ScriptedCall(request) { respond(it) }.also { calls += it } }
        }
    }

    private fun response(request: Request, code: Int = 200, body: ResponseBody = TrackedBody(ByteArray(0)),
                         headers: List<Pair<String, String>> = emptyList()): Response = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(code).message("Synthetic").body(body)
        .apply { headers.forEach { (name, value) -> addHeader(name, value) } }.build()

    @Test fun statusHeadersAndBodyStreamAreExposedThroughTheUrlConnectionSurface() {
        val body = TrackedBody("0123456789".toByteArray())
        val script = Script { response(it, 206, body, listOf("Content-Range" to "bytes 0-9/10", "Content-Length" to "10",
            "ETag" to "\"v1\"", "Set-Cookie" to "a=1", "Set-Cookie" to "b=2")) }
        val connection = script.connection(url)
        assertEquals(206, connection.responseCode)
        assertEquals("bytes 0-9/10", connection.getHeaderField("content-range"))
        assertEquals(10L, connection.contentLengthLong)
        assertEquals(listOf("a=1", "b=2"), connection.headerFields.entries.single { it.key.equals("set-cookie", true) }.value)
        assertEquals("0123456789", connection.inputStream.use { it.readBytes().decodeToString() })
        assertTrue(body.closed)
        assertEquals(1, script.calls.size)
    }

    @Test fun requestCarriesOnlyExplicitHeadersAndAPlatformAgentWithoutOkhttp() {
        val seen = AtomicReference<Request>()
        val script = Script { seen.set(it); response(it) }
        val connection = script.connection(url).apply {
            requestMethod = "GET"
            setRequestProperty("Accept-Encoding", "identity")
            setRequestProperty("Range", "bytes=4-")
            setRequestProperty("Connection", "close")
        }
        assertEquals(200, connection.responseCode)
        val request = seen.get()
        assertEquals("GET", request.method)
        assertEquals(url.toString(), request.url.toString())
        assertEquals("bytes=4-", request.header("Range"))
        assertEquals("identity", request.header("Accept-Encoding"))
        assertNull(request.header("Cookie"))
        assertNull(request.header("Authorization"))
        val agent = request.header("User-Agent")
        assertNotNull(agent)
        for ((name, value) in request.headers) assertFalse("$name contains okhttp", value.contains("okhttp", true))
        connection.disconnect()
    }

    @Test fun explicitLeaseCookieIsTheOnlyCookieSent() {
        val seen = AtomicReference<Request>()
        val connection = Script { seen.set(it); response(it) }.connection(url)
        connection.setRequestProperty("Cookie", "lease=explicit")
        assertEquals(200, connection.responseCode)
        assertEquals(listOf("lease=explicit"), seen.get().headers("Cookie"))
        connection.disconnect()
    }

    @Test fun timeoutsAreHandedToTheRouteBoundClientAtExecution() {
        val script = Script { response(it) }
        val connection = script.connection(url).apply { connectTimeout = 1234; readTimeout = 5678 }
        assertEquals(200, connection.responseCode)
        assertEquals(listOf(1234 to 5678), script.timeouts)
        connection.disconnect()
    }

    @Test fun redirectsAreReturnedUnfollowed() {
        val script = Script { response(it, 302, headers = listOf("Location" to "https://cdn.example.invalid/next.mp4")) }
        val connection = script.connection(url)
        assertEquals(302, connection.responseCode)
        assertEquals("https://cdn.example.invalid/next.mp4", connection.getHeaderField("Location"))
        assertEquals(1, script.calls.size)
        connection.disconnect()
    }

    @Test fun unsafeSettersFailClosed() {
        val connection = Script { response(it) }.connection(url)
        fails { connection.instanceFollowRedirects = true }
        fails { connection.useCaches = true }
        fails { connection.doOutput = true }
        fails { connection.requestMethod = "POST" }
        fails { connection.sslSocketFactory = javax.net.ssl.HttpsURLConnection.getDefaultSSLSocketFactory() }
        fails { connection.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true } }
        assertFalse(connection.instanceFollowRedirects)
        assertFalse(connection.useCaches)
        assertFalse(connection.usingProxy())
    }

    @Test fun disconnectBeforeExecutionPreventsAnyCall() {
        val script = Script { response(it) }
        val connection = script.connection(url)
        connection.disconnect()
        try { connection.responseCode; fail() } catch (_: IOException) { }
        assertTrue(script.calls.isEmpty())
    }

    @Test fun watchdogDisconnectCancelsABlockedExecute() {
        val entered = CountDownLatch(1)
        lateinit var script: Script
        script = Script {
            entered.countDown()
            // A real call fails with IOException once cancelled; the scripted call waits for cancel().
            check(script.calls.last().cancelledLatch.await(5, TimeUnit.SECONDS))
            throw IOException("Canceled")
        }
        val connection = script.connection(url)
        val failure = AtomicReference<Throwable>()
        val worker = Thread {
            try { connection.responseCode } catch (t: Throwable) { failure.set(t) }
        }
        worker.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        connection.disconnect()
        worker.join(5_000)
        assertFalse(worker.isAlive)
        assertTrue(failure.get() is IOException)
        assertTrue(script.calls.single().cancelled)
    }

    @Test fun responseArrivingAfterCancellationIsClosedNotReturned() {
        val body = TrackedBody(ByteArray(4))
        lateinit var connection: OkHttpsURLConnection
        val script = Script { request -> connection.disconnect(); response(request, body = body) }
        connection = script.connection(url)
        try { connection.responseCode; fail() } catch (_: IOException) { }
        assertTrue(body.closed)
    }

    @Test fun bodyIsClosedAfterDisconnectOnEveryPath() {
        // Normal completion, abandoned body, failed read and HTTP error: disconnect() always releases.
        val cases = listOf<(OkHttpsURLConnection) -> Unit>(
            { c -> c.inputStream.use { it.readBytes() } },
            { c -> c.responseCode },
            { c -> try { c.inputStream.read() } catch (_: IOException) { } },
            { c -> try { c.inputStream } catch (_: IOException) { } },
        )
        for ((index, action) in cases.withIndex()) {
            val body = TrackedBody(ByteArray(8), failRead = index == 2)
            val connection = Script { response(it, if (index == 3) 404 else 200, body) }.connection(url)
            action(connection)
            connection.disconnect()
            assertTrue("case $index", body.closed)
            connection.disconnect() // idempotent
        }
    }

    @Test fun requestHeadersCannotChangeAfterExecution() {
        val connection = Script { response(it) }.connection(url)
        assertEquals(200, connection.responseCode)
        try { connection.setRequestProperty("Cookie", "late=1"); fail() } catch (_: IllegalStateException) { }
        connection.disconnect()
    }

    private fun fails(action: () -> Unit) {
        try { action(); fail("Expected fail-closed") } catch (failure: SaveFailure) { assertEquals(SaveError.POLICY_BLOCKED, failure.code) }
    }
}
