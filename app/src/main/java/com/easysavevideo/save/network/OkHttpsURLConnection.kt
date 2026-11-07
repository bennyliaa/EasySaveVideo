package com.easysavevideo.save.network

import com.easysavevideo.save.SaveError
import com.easysavevideo.save.SaveFailure
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.security.KeyStore
import java.security.cert.Certificate
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response

/**
 * Marks a save connection whose transport never consults java.net.CookieHandler. Transfers only
 * accept a process-global handler for connections carrying this marker; any platform or unknown
 * URLConnection still fails closed while such a handler is installed.
 */
internal interface CookieIsolatedConnection

/**
 * One GET over an OkHttp Call, exposing exactly the URLConnection surface the save transfers use.
 * The request is executed lazily on the first response access, like HttpURLConnection. Cookies come
 * only from explicit request headers (RequestContextLeaseStore leases); no jar, cache, redirect,
 * proxy or authenticator exists. disconnect() cancels the call and closes the response body; it is
 * the watchdog's abort path and is safe before, during and after execution.
 */
internal class OkHttpsURLConnection(
    url: URL,
    private val calls: (connectTimeoutMillis: Int, readTimeoutMillis: Int) -> Call.Factory,
) : HttpsURLConnection(url), CookieIsolatedConnection {
    private val lock = Any()
    private val headers = LinkedHashMap<String, MutableList<String>>()
    @Volatile private var call: Call? = null
    @Volatile private var response: Response? = null
    @Volatile private var cancelled = false

    init {
        instanceFollowRedirects = false
        super.setUseCaches(false)
        super.setDoInput(true)
    }

    override fun setInstanceFollowRedirects(followRedirects: Boolean) {
        if (followRedirects) throw SaveFailure(SaveError.POLICY_BLOCKED)
        super.setInstanceFollowRedirects(false)
    }
    override fun setUseCaches(usecaches: Boolean) { if (usecaches) throw SaveFailure(SaveError.POLICY_BLOCKED) }
    override fun setDoOutput(dooutput: Boolean) { if (dooutput) throw SaveFailure(SaveError.POLICY_BLOCKED) }
    override fun setRequestMethod(method: String) {
        if (method != "GET") throw SaveFailure(SaveError.POLICY_BLOCKED)
        super.setRequestMethod(method)
    }
    // TLS is owned by saveTransportClient (public-peer check + system trust); it cannot be replaced here.
    override fun setSSLSocketFactory(sf: SSLSocketFactory?): Unit = throw SaveFailure(SaveError.POLICY_BLOCKED)
    override fun setHostnameVerifier(v: HostnameVerifier?): Unit = throw SaveFailure(SaveError.POLICY_BLOCKED)

    override fun setRequestProperty(key: String, value: String?) {
        synchronized(lock) {
            check(response == null && call == null)
            headers.keys.filter { it.equals(key, true) }.forEach(headers::remove)
            if (value != null) headers[key] = mutableListOf(value)
        }
    }
    override fun addRequestProperty(key: String, value: String?) {
        synchronized(lock) {
            check(response == null && call == null)
            if (value == null) return
            val existing = headers.keys.firstOrNull { it.equals(key, true) }
            if (existing == null) headers[key] = mutableListOf(value) else headers.getValue(existing).add(value)
        }
    }
    override fun getRequestProperty(key: String): String? = synchronized(lock) {
        headers.entries.firstOrNull { it.key.equals(key, true) }?.value?.lastOrNull()
    }
    override fun getRequestProperties(): Map<String, List<String>> = synchronized(lock) {
        headers.mapValues { it.value.toList() }
    }

    override fun connect() { execute() }

    private fun execute(): Response {
        response?.let { return it }
        val pending = synchronized(lock) {
            response?.let { return it }
            if (cancelled) throw IOException("Canceled")
            call ?: calls(connectTimeout, readTimeout).newCall(buildRequest()).also { call = it }
        }
        val executed = pending.execute()
        synchronized(lock) {
            if (cancelled) {
                executed.close()
                throw IOException("Canceled")
            }
            response = executed
        }
        connected = true
        return executed
    }

    private fun buildRequest(): Request {
        val builder = Request.Builder().url(url).get()
        headers.forEach { (name, values) -> values.forEach { builder.addHeader(name, it) } }
        // OkHttp's bridge would otherwise send "okhttp/<version>"; keep the platform URLConnection agent.
        if (headers.keys.none { it.equals("User-Agent", true) }) builder.header("User-Agent", platformUserAgent())
        return builder.build()
    }

    override fun getResponseCode(): Int = execute().code
    override fun getResponseMessage(): String? = execute().message
    override fun getHeaderFields(): Map<String, List<String>> {
        val names = execute().headers
        val fields = LinkedHashMap<String, MutableList<String>>()
        for (index in 0 until names.size) fields.getOrPut(names.name(index)) { mutableListOf() }.add(names.value(index))
        return fields
    }
    override fun getHeaderField(name: String?): String? = name?.let { execute().headers.values(it).lastOrNull() }
    override fun getHeaderFieldKey(n: Int): String? = execute().headers.let { if (n in 0 until it.size) it.name(n) else null }
    override fun getHeaderField(n: Int): String? = execute().headers.let { if (n in 0 until it.size) it.value(n) else null }
    override fun getContentLengthLong(): Long = getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
    override fun getContentLength(): Int = contentLengthLong.let { if (it in 0..Int.MAX_VALUE) it.toInt() else -1 }
    override fun getContentType(): String? = getHeaderField("Content-Type")

    override fun getInputStream(): InputStream {
        val executed = execute()
        if (executed.code >= 400) throw IOException("HTTP ${executed.code}")
        return executed.body?.byteStream() ?: throw IOException("No body")
    }
    override fun getErrorStream(): InputStream? = response?.takeIf { it.code >= 400 }?.body?.byteStream()

    /** Cancels an in-flight call and closes any response body. Idempotent; a later connect() fails. */
    override fun disconnect() {
        val (pending, executed) = synchronized(lock) {
            cancelled = true
            Pair(call, response)
        }
        pending?.cancel()
        executed?.close()
    }

    override fun usingProxy(): Boolean = false
    override fun getCipherSuite(): String =
        response?.handshake?.cipherSuite?.javaName ?: throw IllegalStateException("No TLS session")
    override fun getLocalCertificates(): Array<Certificate>? = response?.handshake?.localCertificates?.toTypedArray()
    override fun getServerCertificates(): Array<Certificate> =
        response?.handshake?.peerCertificates?.toTypedArray() ?: throw IllegalStateException("No TLS session")

    private companion object {
        fun platformUserAgent(): String = System.getProperty("http.agent")?.takeIf { agent ->
            agent.isNotBlank() && agent.none { it < ' ' || it == '\u007f' } && !agent.contains("okhttp", true)
        } ?: "Java/${System.getProperty("java.version") ?: "unknown"}"
    }
}

/** Shared immutable configuration; every connection derives its own route-bound client from it. */
private val baseSaveClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .proxy(Proxy.NO_PROXY)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        .build()
}

private val systemTrustManager: X509TrustManager by lazy {
    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        .apply { init(null as KeyStore?) }
        .trustManagers.filterIsInstance<X509TrustManager>().first()
}

/**
 * Route-bound client for one save connection. DNS uses the binding's resolver and requires every
 * answer to be public; raw sockets come from the binding; TLS layers the system socket factory over
 * PublicPeerTlsSocketFactory, which re-checks the actual connected peer. System trust is unchanged.
 * There is deliberately no parameter that relaxes any of these checks.
 */
internal fun saveTransportClient(network: TransferNetworkBinding, connectTimeoutMillis: Int,
                                 readTimeoutMillis: Int): OkHttpClient = baseSaveClient.newBuilder()
    .cookieJar(CookieJar.NO_COOKIES)
    .cache(null)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .proxy(Proxy.NO_PROXY)
    .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
    .dns(BoundPublicDns(network))
    .socketFactory(BoundSocketFactory(network))
    .sslSocketFactory(PublicPeerTlsSocketFactory(HttpsURLConnection.getDefaultSSLSocketFactory(),
        connectTimeoutMillis, network), systemTrustManager)
    .connectTimeout(connectTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
    .readTimeout(readTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
    .writeTimeout(connectTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
    // The overall deadline belongs to the transfer watchdog, which aborts through disconnect().
    .callTimeout(0, TimeUnit.MILLISECONDS)
    .build()

/** Resolve only on the selected route, and only accept globally routable answers. */
internal class BoundPublicDns(private val network: TransferNetworkBinding) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        network.requireApproved()
        val answers = network.resolve(hostname)
        network.requireApproved()
        if (answers.isEmpty()) throw SaveFailure(SaveError.POLICY_BLOCKED)
        answers.forEach(HttpsRequestPolicy::requirePublic)
        return answers.toList()
    }
}

/** Only unconnected sockets from the selected route; OkHttp connects them to a DNS-checked address. */
internal class BoundSocketFactory(private val network: TransferNetworkBinding) : SocketFactory() {
    override fun createSocket(): Socket {
        network.requireApproved()
        val socket = network.createSocket()
        try {
            network.requireApproved()
            return socket
        } catch (failure: Exception) {
            try { socket.close() } catch (_: Exception) { throw SaveFailure(SaveError.RESOURCE_RELEASE_UNCONFIRMED) }
            throw failure
        }
    }
    override fun createSocket(host: String?, port: Int): Socket = throw SaveFailure(SaveError.POLICY_BLOCKED)
    override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
        throw SaveFailure(SaveError.POLICY_BLOCKED)
    override fun createSocket(host: InetAddress?, port: Int): Socket = throw SaveFailure(SaveError.POLICY_BLOCKED)
    override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
        throw SaveFailure(SaveError.POLICY_BLOCKED)
}
