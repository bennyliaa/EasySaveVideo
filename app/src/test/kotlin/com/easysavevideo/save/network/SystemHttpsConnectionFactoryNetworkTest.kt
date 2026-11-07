package com.easysavevideo.save.network

import com.easysavevideo.save.SaveError
import com.easysavevideo.save.SaveFailure
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.Protocol
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.net.URL
import java.net.URLConnection
import java.security.cert.Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

/**
 * No real DNS/socket calls. Plan A: the factory returns a cookie-isolated OkHttp adapter bound to the
 * supplied route; DNS, raw sockets and the actual-peer TLS check all go through that same route.
 */
class SystemHttpsConnectionFactoryNetworkTest {
    private val uri = URI("https://selected.example.invalid/video")
    private val host = "selected.example.invalid"

    @Test fun suppliedRouteIsCapturedWithoutOpeningAnyPlatformConnection() {
        val network = Network()
        val connection = SystemHttpsConnectionFactory().open(uri, 1234, network)
        assertTrue(connection is OkHttpsURLConnection)
        assertTrue(connection is CookieIsolatedConnection)
        assertEquals(uri.toURL(), connection.url)
        assertFalse(connection.instanceFollowRedirects)
        assertFalse(connection.useCaches)
        // Lazy like HttpURLConnection: nothing is opened, resolved or connected by open().
        assertTrue(network.opens.isEmpty())
        assertTrue(network.lookups.isEmpty())
        assertEquals(0, network.socketRequests)
    }

    @Test fun routeBoundClientHasNoCookiesCacheRedirectsProxyOrAuthentication() {
        val client = saveTransportClient(Network(), 1234, 5678)
        assertSame(CookieJar.NO_COOKIES, client.cookieJar)
        assertNull(client.cache)
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertFalse(client.retryOnConnectionFailure)
        assertEquals(Proxy.NO_PROXY, client.proxy)
        assertSame(Authenticator.NONE, client.authenticator)
        assertSame(Authenticator.NONE, client.proxyAuthenticator)
        assertEquals(listOf(Protocol.HTTP_1_1), client.protocols)
        assertTrue(client.interceptors.isEmpty())
        assertTrue(client.networkInterceptors.isEmpty())
        assertEquals(1234, client.connectTimeoutMillis)
        assertEquals(5678, client.readTimeoutMillis)
        assertEquals(0, client.callTimeoutMillis)
        assertTrue(client.sslSocketFactory is PublicPeerTlsSocketFactory)
        assertTrue(client.dns is BoundPublicDns)
        assertTrue(client.socketFactory is BoundSocketFactory)
        assertEquals(0, client.connectionPool.connectionCount())
    }

    @Test fun suppliedRouteResolvesAndCreatesSocketsForTheClient() {
        val network = Network()
        val client = saveTransportClient(network, 1234, 1234)
        assertEquals(listOf(network.publicPeer), client.dns.lookup(host))
        assertSame(network.socket, client.socketFactory.createSocket())
        assertEquals(listOf(host), network.lookups)
        assertEquals(1, network.socketRequests)
        assertTrue(network.opens.isEmpty())
    }

    @Test fun disallowedRoutePerformsZeroOpeningDnsOrSocketWork() {
        val network = Network().also { it.allowed = false }
        fails(SaveError.WIFI_REQUIRED) { SystemHttpsConnectionFactory().open(uri, 10, network) }
        val client = saveTransportClient(network, 10, 10)
        fails(SaveError.WIFI_REQUIRED) { client.dns.lookup(host) }
        fails(SaveError.WIFI_REQUIRED) { client.socketFactory.createSocket() }
        assertTrue(network.opens.isEmpty())
        assertTrue(network.lookups.isEmpty())
        assertEquals(0, network.socketRequests)
    }

    @Test fun invalidTargetsAreRejectedBeforeAnyRouteWork() {
        val network = Network()
        for (target in listOf("http://selected.example.invalid/", "https://127.0.0.1/", "https://localhost/v"))
            fails(SaveError.POLICY_BLOCKED) { SystemHttpsConnectionFactory().open(URI(target), 10, network) }
        assertTrue(network.lookups.isEmpty())
    }

    @Test fun noDnsFallbackAfterBoundResolverFails() {
        val network = Network().also { it.resolveFailure = IOException("synthetic-private-detail") }
        try { BoundPublicDns(network).lookup(host); fail() } catch (_: IOException) { }
        assertEquals(1, network.lookups.size)
        assertEquals(0, network.socketRequests)
    }

    @Test fun policyChangeAfterDnsRejectsBeforeSocketCreation() {
        val network = Network().also { it.afterResolve = { it.allowed = false } }
        fails(SaveError.WIFI_REQUIRED) { BoundPublicDns(network).lookup(host) }
        assertEquals(0, network.socketRequests)
    }

    @Test fun boundPrivateOrEmptyDnsFailsBeforeSocketCreation() {
        for (answers in listOf(arrayOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1))),
            arrayOf(network8(), InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))), emptyArray())) {
            val network = Network().also { it.dnsAddresses = answers }
            fails(SaveError.POLICY_BLOCKED) { BoundPublicDns(network).lookup(host) }
            assertEquals(0, network.socketRequests)
        }
    }

    @Test fun policyChangeAfterSocketCreationClosesBeforeTcpConnect() {
        val network = Network().also { it.afterSocket = { it.allowed = false } }
        fails(SaveError.WIFI_REQUIRED) { BoundSocketFactory(network).createSocket() }
        assertTrue(network.socket.closed)
        assertEquals(0, network.socket.connects)
    }

    @Test fun failedRawSocketCloseIsNeverSuppressedByWifiFailure() {
        val network = Network().also { it.afterSocket = { it.allowed = false }; it.socket.failClose = true }
        fails(SaveError.RESOURCE_RELEASE_UNCONFIRMED) { BoundSocketFactory(network).createSocket() }
    }

    @Test fun preconnectedSocketOverloadsFailClosed() {
        val factory = BoundSocketFactory(Network())
        fails(SaveError.POLICY_BLOCKED) { factory.createSocket(host, 443) }
        fails(SaveError.POLICY_BLOCKED) { factory.createSocket(network8(), 443) }
    }

    // The actual-peer TLS layer is unchanged; OkHttp calls its layered createSocket(socket, host, ...) form.
    @Test fun layeredSocketChecksActualPeerAndDelegatesToSystemTlsWithOriginalHost() {
        val network = Network()
        val tls = PublicPeerTlsSocketFactory(network.tls, 1234, network)
        assertSame(network.socket, tls.createSocket(network.socket, host, 443, true))
        assertEquals(host, network.tls.host)
        assertEquals(1, network.tls.calls)
        assertArrayEquals(network.tls.defaultCipherSuites, tls.defaultCipherSuites)
    }

    @Test fun boundDnsApprovalStillCannotBypassActualPrivatePeerCheck() {
        val network = Network().also { it.socket.actualPeer = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)) }
        fails(SaveError.POLICY_BLOCKED) {
            PublicPeerTlsSocketFactory(network.tls, 10, network).createSocket(network.socket, host, 443, true)
        }
        assertTrue(network.socket.closed)
        assertEquals(0, network.tls.calls)
    }

    @Test fun layeredPlatformSocketIsClosedWhenRouteChangesBeforeTls() {
        val network = Network()
        val tls = PublicPeerTlsSocketFactory(network.tls, 10, network)
        network.allowed = false
        fails(SaveError.WIFI_REQUIRED) { tls.createSocket(network.socket, host, 443, true) }
        assertTrue(network.socket.closed)
        assertEquals(0, network.tls.calls)
    }

    @Test fun failedLayeredSocketCloseIsNeverSuppressedByWifiFailure() {
        val network = Network().also { it.socket.failClose = true }
        val tls = PublicPeerTlsSocketFactory(network.tls, 10, network)
        network.allowed = false
        fails(SaveError.RESOURCE_RELEASE_UNCONFIRMED) { tls.createSocket(network.socket, host, 443, true) }
    }

    @Test fun layeredTlsLinkageFailuresCloseOwnedSocket() {
        val network = Network().also { it.tls.failLinkage = true }
        fails(SaveError.UNKNOWN_TECHNICAL_ERROR) {
            PublicPeerTlsSocketFactory(network.tls, 10, network).createSocket(network.socket, host, 443, true)
        }
        assertTrue(network.socket.closed)
    }

    @Test fun tlsLinkageWithSocketCloseLinkageAlwaysReportsReleaseUnconfirmed() {
        val network = Network().also { it.tls.failLinkage = true; it.socket.closeLinkage = true }
        fails(SaveError.RESOURCE_RELEASE_UNCONFIRMED) {
            PublicPeerTlsSocketFactory(network.tls, 10, network).createSocket(network.socket, host, 443, true)
        }
    }

    private fun network8() = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))

    private class Network : TransferNetworkBinding {
        val publicPeer = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
        val tls = Tls()
        val connection = Connection().also {
            it.sslSocketFactory = tls
            it.hostnameVerifier = HostnameVerifier { _, _ -> false }
        }
        val socket = RawSocket(publicPeer)
        val opens = mutableListOf<URI>()
        val lookups = mutableListOf<String>()
        var allowed = true; var socketRequests = 0
        var dnsAddresses = arrayOf(publicPeer)
        var afterOpen: (() -> Unit)? = null
        var afterResolve: (() -> Unit)? = null
        var afterSocket: (() -> Unit)? = null
        var resolveFailure: Exception? = null
        override fun check() { if (!allowed) throw SaveFailure(SaveError.WIFI_REQUIRED) }
        override fun openConnection(uri: URI): URLConnection { opens += uri; afterOpen?.invoke(); return connection }
        override fun resolve(host: String): Array<InetAddress> {
            lookups += host; resolveFailure?.let { throw it }; afterResolve?.invoke(); return dnsAddresses
        }
        override fun createSocket(): Socket { socketRequests++; afterSocket?.invoke(); return socket }
    }
    private class Connection : HttpsURLConnection(URL("https://fixture.invalid/")) {
        var disconnects = 0; var failDisconnect = false; var disconnectLinkage = false; var failTlsSetup = false
        override fun connect() = Unit
        override fun disconnect() {
            disconnects++
            if (disconnectLinkage) throw LinkageError("synthetic-disconnect")
            if (failDisconnect) throw IOException("synthetic")
        }
        override fun getSSLSocketFactory(): SSLSocketFactory {
            if (failTlsSetup) throw LinkageError("synthetic-ssl-setup")
            return super.getSSLSocketFactory()
        }
        override fun usingProxy() = false
        override fun getCipherSuite() = "synthetic-cipher"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }
    private class RawSocket(var actualPeer: InetAddress) : Socket() {
        var closed = false; var failClose = false; var closeLinkage = false; var connects = 0
        var endpoint: SocketAddress? = null; var connectTimeout = -1
        var afterConnect: (() -> Unit)? = null
        override fun isConnected() = true
        override fun getInetAddress() = actualPeer
        override fun connect(endpoint: SocketAddress, timeout: Int) {
            connects++; this.endpoint = endpoint; connectTimeout = timeout; afterConnect?.invoke()
        }
        override fun close() {
            if (closeLinkage) throw LinkageError("synthetic-socket-close")
            if (failClose) throw IOException("synthetic")
            closed = true
        }
    }
    private class Tls : SSLSocketFactory() {
        var calls = 0; var host: String? = null; var failLinkage = false
        override fun getDefaultCipherSuites() = arrayOf("synthetic-default")
        override fun getSupportedCipherSuites() = arrayOf("synthetic-supported")
        override fun createSocket(socket: Socket, host: String, port: Int, autoClose: Boolean): Socket {
            calls++; this.host = host
            if (failLinkage) throw LinkageError("synthetic-tls-wrap")
            return socket
        }
        override fun createSocket(host: String, port: Int): Socket = throw AssertionError("No real sockets")
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = throw AssertionError("No real sockets")
        override fun createSocket(host: InetAddress, port: Int): Socket = throw AssertionError("No real sockets")
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket = throw AssertionError("No real sockets")
    }
    private fun fails(code: SaveError, action: () -> Any?): SaveFailure {
        try { action(); fail("Expected $code") }
        catch (failure: SaveFailure) { assertEquals(code, failure.code); return failure }
        throw AssertionError()
    }
}
