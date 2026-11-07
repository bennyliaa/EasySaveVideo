package com.easysavevideo.save.network

import okhttp3.ConnectionSpec
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.CookieHandler
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.HttpCookie
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

/**
 * Plan A end-to-end: the real OkHttp pipeline (BridgeInterceptor included) behind OkHttpsURLConnection
 * never reads or writes a process-global CookieHandler, even one holding a cookie for the exact origin.
 *
 * TEST-ONLY: the loopback resolver, default socket factory and cleartext spec below are applied to a
 * copy of the production client inside this test source set; main has no such bypass (see the
 * source-contract test at the end of this file).
 */
class SaveTransportCookieIsolationTest {
    private class CountingCookieManager : CookieManager(null, CookiePolicy.ACCEPT_ALL) {
        val reads = AtomicInteger(); val writes = AtomicInteger()
        override fun get(uri: URI, requestHeaders: Map<String, List<String>>): Map<String, List<String>> {
            reads.incrementAndGet(); return super.get(uri, requestHeaders)
        }
        override fun put(uri: URI, responseHeaders: Map<String, List<String>>) {
            writes.incrementAndGet(); super.put(uri, responseHeaders)
        }
    }

    private class OneShotServer(private val response: (Int) -> String) : AutoCloseable {
        private val socket = ServerSocket(0, 4, InetAddress.getLoopbackAddress())
        val port = socket.localPort
        val requests = CopyOnWriteArrayList<String>()
        private val worker = Thread {
            try {
                while (!socket.isClosed) {
                    socket.accept().use { client ->
                        client.soTimeout = 5_000
                        val reader = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val head = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.joinToString("\n")
                        requests += head
                        client.getOutputStream().write(response(port).toByteArray(Charsets.ISO_8859_1))
                        client.getOutputStream().flush()
                    }
                }
            } catch (_: Exception) { /* closed */ }
        }.apply { isDaemon = true; start() }
        override fun close() { socket.close(); worker.join(5_000) }
    }

    private fun loopbackClient(): OkHttpClient = saveTransportClient(UnrestrictedTransferNetworkBinding, 5_000, 5_000)
        .newBuilder()
        .dns(object : Dns { override fun lookup(hostname: String) = listOf(InetAddress.getLoopbackAddress()) })
        .socketFactory(SocketFactory.getDefault())
        .connectionSpecs(listOf(ConnectionSpec.CLEARTEXT))
        .build()

    private fun <T> withGlobalCookies(port: Int, block: (CountingCookieManager) -> T): T {
        val original = CookieHandler.getDefault()
        val manager = CountingCookieManager()
        manager.cookieStore.add(URI("http://localhost:$port/"), HttpCookie("preset", "global").apply { path = "/"; version = 0 })
        try {
            CookieHandler.setDefault(manager)
            return block(manager)
        } finally { CookieHandler.setDefault(original) }
    }

    @Test fun globalCookieIsNeverSentAndSetCookieIsNeverStoredAndRedirectIsNotFollowed() {
        OneShotServer { port ->
            "HTTP/1.1 302 Found\r\nLocation: http://localhost:$port/next\r\nSet-Cookie: injected=1; Path=/\r\n" +
                "Content-Length: 0\r\nConnection: close\r\n\r\n"
        }.use { server ->
            withGlobalCookies(server.port) { manager ->
                val client = loopbackClient()
                val connection = OkHttpsURLConnection(URL("http://localhost:${server.port}/video")) { _, _ -> client }
                connection.setRequestProperty("Accept-Encoding", "identity")
                connection.setRequestProperty("Connection", "close")
                assertEquals(302, connection.responseCode)
                assertEquals("http://localhost:${server.port}/next", connection.getHeaderField("Location"))
                connection.disconnect()
                waitFor { server.requests.size >= 1 }
                Thread.sleep(200)
                assertEquals("Redirect must not be followed", 1, server.requests.size)
                val raw = server.requests.single()
                assertFalse(raw, raw.lines().any { it.startsWith("Cookie:", true) })
                assertFalse(raw, raw.contains("okhttp", true))
                assertEquals(0, manager.reads.get())
                assertEquals(0, manager.writes.get())
                assertEquals(listOf("preset"), manager.cookieStore.cookies.map { it.name })
            }
        }
    }

    @Test fun explicitLeaseCookieIsTheOnlyCookieOnTheWireAndBodyIsDelivered() {
        OneShotServer { _ ->
            "HTTP/1.1 200 OK\r\nSet-Cookie: injected=2\r\nContent-Length: 5\r\nConnection: close\r\n\r\nhello"
        }.use { server ->
            withGlobalCookies(server.port) { manager ->
                val connection = OkHttpsURLConnection(URL("http://localhost:${server.port}/v")) { _, _ -> loopbackClient() }
                connection.setRequestProperty("Cookie", "lease=explicit")
                assertEquals(200, connection.responseCode)
                assertEquals("hello", connection.inputStream.use { it.readBytes().decodeToString() })
                connection.disconnect()
                val cookieLines = server.requests.single().lines().filter { it.startsWith("Cookie:", true) }
                assertEquals(listOf("Cookie: lease=explicit"), cookieLines)
                assertEquals(0, manager.reads.get() + manager.writes.get())
                assertEquals(listOf("preset"), manager.cookieStore.cookies.map { it.name })
            }
        }
    }

    /** Source contract: main's DNS always enforces requirePublic and exposes no relaxing parameter. */
    @Test fun mainTransportHasNoLoopbackOrPrivateBypass() {
        val main = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        val source = File(main, "com/easysavevideo/save/network/OkHttpsURLConnection.kt").readText()
        val dns = source.substringAfter("internal class BoundPublicDns").substringBefore("\n}\n")
        assertTrue(dns.contains("answers.forEach(HttpsRequestPolicy::requirePublic)"))
        assertTrue(dns.contains("network.resolve(hostname)"))
        val signature = source.substringAfter("internal fun saveTransportClient(").substringBefore("): OkHttpClient")
        assertEquals("network: TransferNetworkBinding, connectTimeoutMillis: Int,\n                                 readTimeoutMillis: Int",
            signature)
        assertTrue(source.contains(".dns(BoundPublicDns(network))"))
        assertTrue(source.contains(".connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))"))
        val allMain = main.walkTopDown().filter { it.isFile && it.extension == "kt" }.map { it.readText() }.joinToString("\n")
        for (forbidden in listOf("allowLoopback", "allowPrivate", "ConnectionSpec.CLEARTEXT", "getLoopbackAddress",
            "JavaNetCookieJar", "HttpLoggingInterceptor", "eventListener("))
            assertFalse(forbidden, allMain.contains(forbidden))
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(condition())
    }
}
