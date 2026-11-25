package com.easysavevideo.verification.local

import com.easysavevideo.discovery.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Proxy
import java.util.Locale
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException
import org.jsoup.Jsoup

/** Inline-only rendering: external script/subresource traffic is never authorized here. */
interface LocalDynamicRenderer {
    fun isPhysicallyIdle(): Boolean
    fun render(html: ByteArray, request: EngineRequest, operation: DiscoveryOperation): ByteArray?
}

/** One reserved HTTP exchange, including OkHttp follow-ups that would otherwise be implicit. */
internal class LocalSingleExchange { val started = AtomicBoolean() }

/** Original bounded B implementation; source admission is supplied by the composition root. */
class LocalVerificationEngine private constructor(private val renderer: LocalDynamicRenderer?,
    private val fixtureLoopbackOnly: Boolean,
    private val monotonicMillis: () -> Long,
    private val scriptedCallFactory: ((Request) -> Call)?) : VerificationEngine, AutoCloseable {
    /** Public construction always uses the production-constrained OkHttp transport. */
    constructor(renderer: LocalDynamicRenderer? = null, fixtureLoopbackOnly: Boolean = false,
        monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 }) :
        this(renderer, fixtureLoopbackOnly, monotonicMillis, null)
    constructor() : this(null, false, { System.nanoTime() / 1_000_000 }, null)

    companion object {
        private const val MAX_PAGE_BYTES = 524_288L
        private const val MAX_REFUSED_ORIGINS = 64
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val NUMERIC_HOST_REGEX = Regex("[0-9.]+")

        /**
         * Module-internal offline composition seam. Only immutable, per-instance Call creation changes.
         * It forces public mode with no renderer; real admission, robots, bounds and cleanup still run.
         * Scripted calls bypass DNS/TLS/interceptors and prove no live-network or wire-retry guarantees.
         * Internal/JvmSynthetic is source API hygiene, not a reflection security boundary.
         */
        @JvmSynthetic
        internal fun withScriptedPublicCalls(newCall: (Request) -> Call,
            monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 }): LocalVerificationEngine =
            LocalVerificationEngine(null, false, monotonicMillis, newCall)
    }

    override val id = "android-local"
    override val capabilities = setOf(EngineCapability.STATIC_PAGE, EngineCapability.LOCAL_MATCHING) +
        if (renderer != null) setOf(EngineCapability.DYNAMIC_PAGE) else emptySet()
    override val sendsDataToAnotherProcess = false
    private val busy = AtomicBoolean()
    private val closed = AtomicBoolean()
    private val activeCall = AtomicReference<Call?>()
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "ESV-local-verification").apply { isDaemon = true } }
    private val parser = LocalHtmlEvidenceParser()
    private val robotsCache = if (scriptedCallFactory == null) LocalRobotsCache.shared else LocalRobotsCache()
    private val refusedLock = Any()
    private val refusedOrigins = LinkedHashMap<String, Boolean>(MAX_REFUSED_ORIGINS, 0.75f, true)

    private fun isOriginRefused(origin: String): Boolean = synchronized(refusedLock) {
        origin in refusedOrigins
    }

    private fun refuseOrigin(origin: String) = synchronized(refusedLock) {
        if (origin !in refusedOrigins && refusedOrigins.size >= MAX_REFUSED_ORIGINS) {
            val eldest = refusedOrigins.entries.iterator()
            if (eldest.hasNext()) {
                eldest.next()
                eldest.remove()
            }
        }
        refusedOrigins[origin] = true
    }

    override fun isAvailable() = !closed.get()
    override fun close() {
        closed.set(true)
        activeCall.get()?.let { try { it.cancel() } catch (_: Exception) { } }
        // Never discard a queued owner: its finally must release the physical slot.
        executor.shutdown()
    }
    override fun isPhysicallyIdle() = !busy.get() && (renderer?.isPhysicallyIdle() != false)
    private class Stopped(val outcome: EngineOutcome) : IOException("ESV_LOCAL_STOPPED")
    private data class BodyRead(val bytes: ByteArray, val truncated: Boolean = false)
    private data class ReadResult(
        val outcome: EngineOutcome? = null,
        val bytes: ByteArray? = null,
        val redirectTo: HttpUrl? = null,
        val robotsAllowAll: Boolean = false,
        val truncated: Boolean = false,
        val responseCharset: java.nio.charset.Charset? = null,
    )

    override fun verify(request: EngineRequest, operation: DiscoveryOperation): EngineResult {
        val calls = AtomicInteger()
        val readBytes = AtomicLong()
        val uncertainBytes = AtomicBoolean()
        val cap = minOf(request.maxBytes, MAX_PAGE_BYTES)
        fun result(outcome: EngineOutcome, known: Boolean = true, evidence: EngineEvidence = EngineEvidence.NONE,
            raw: RawVideoResult? = null): EngineResult {
            // Preserve the old compiled/fixture full-cap reservation. New preflights share one cap;
            // rejected unread bodies/late owners conservatively reserve its remainder, never a second cap.
            val charged = if (calls.get() == 0) 0L else if (!request.network.requiresRobotsCheck || uncertainBytes.get() || !known)
                cap.coerceAtLeast(0) else readBytes.get()
            return EngineResult(request.requestId, request.generation, id, outcome, evidence, raw,
                calls.get(), charged, known)
        }
        fun state(): EngineOutcome? = when {
            operation.cancellation.isCancelled || Thread.currentThread().isInterrupted || closed.get() -> EngineOutcome.CANCELLED
            monotonicMillis() >= request.deadlineMonotonicMillis -> EngineOutcome.TIMEOUT
            !request.network.isCurrent(request.candidate, operation) -> EngineOutcome.DENIED
            else -> null
        }
        fun fence() { state()?.let { throw Stopped(it) } }
        fun hasPublicOrLoopbackIp(host: String): Boolean {
            if (!host.contains(':') && !host.matches(NUMERIC_HOST_REGEX)) return true
            val address = try { InetAddress.getByName(host) } catch (_: Exception) { return false }
            return if (fixtureLoopbackOnly) address.isLoopbackAddress else VerificationOriginPolicy.publicAddress(address.address)
        }
        fun validTargetUrl(candidateUrl: HttpUrl, checkAllowedOrigins: Boolean): String? {
            val targetOrigin = "${candidateUrl.scheme}://${candidateUrl.host}:${candidateUrl.port}"
            if (checkAllowedOrigins && targetOrigin !in request.network.allowedOrigins) return null
            if (isOriginRefused(targetOrigin)) return null
            if ((request.network.requireTls || !fixtureLoopbackOnly) && !candidateUrl.isHttps) return null
            if (candidateUrl.username.isNotEmpty() || candidateUrl.password.isNotEmpty() || candidateUrl.fragment != null) return null
            if (candidateUrl.toString().length > 4096) return null
            if (fixtureLoopbackOnly && (candidateUrl.host != "127.0.0.1" || request.network.requiresRobotsCheck)) return null
            if (!fixtureLoopbackOnly && VerificationOriginPolicy.origin(candidateUrl.toString()) != targetOrigin) return null
            if (!hasPublicOrLoopbackIp(candidateUrl.host)) return null
            return targetOrigin
        }

        val url = try { request.candidate.pageUrl.toHttpUrl() } catch (_: Exception) { return result(EngineOutcome.DENIED) }
        if (request.network.maxRedirects !in 0..2) return result(EngineOutcome.DENIED)
        val initialOrigin = validTargetUrl(url, checkAllowedOrigins = true) ?: return result(EngineOutcome.DENIED)
        if (closed.get()) return result(EngineOutcome.UNAVAILABLE)
        state()?.let { return result(it) }
        if (request.maxRequests < (if (request.network.requiresRobotsCheck) 2 else 1) || cap < 1)
            return result(EngineOutcome.UNAVAILABLE)
        if (!isPhysicallyIdle() || !busy.compareAndSet(false, true)) return result(EngineOutcome.UNAVAILABLE)
        val future = try { executor.submit<EngineResult> {
            val originClients = linkedMapOf<String, OkHttpClient>()
            fun clientFor(target: HttpUrl, targetOrigin: String): OkHttpClient? {
                if (scriptedCallFactory != null) return null
                return originClients.getOrPut(targetOrigin) {
                    val dns = LocalPublicDns(target.host, fixtureLoopbackOnly, ::fence)
                    val transport = OkHttpClient.Builder().dns(dns).proxy(Proxy.NO_PROXY).cookieJar(CookieJar.NO_COOKIES)
                        .authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
                        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                        .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
                        .addNetworkInterceptor { chain ->
                            fence()
                            val wire = chain.request()
                            val once = wire.tag(LocalSingleExchange::class.java)
                            if (once == null || !once.started.compareAndSet(false, true) ||
                                wire.url.scheme != target.scheme || wire.url.host != target.host || wire.url.port != target.port ||
                                wire.header("Authorization") != null || wire.header("Proxy-Authorization") != null ||
                                wire.header("Cookie") != null) throw IOException("ESV_EXCHANGE_DENIED")
                            chain.proceed(wire)
                        }.build()
                    // The test-only Call seam intentionally cannot establish DNS or TLS evidence.
                    dns.lookup(target.host)
                    transport
                }
            }
            try {
                fence()
                fun readIdentityBody(stream: InputStream, length: Long, bodyCap: Long, allowTruncate: Boolean): BodyRead? {
                    val buffer = ByteArrayOutputStream()
                    val chunk = ByteArray(4096)
                    var truncated = false
                    while (true) {
                        fence()
                        val room = bodyCap - buffer.size()
                        // No cap+1 probe: unknown-length robots data exactly at the cap abstains;
                        // oversize or cap-filling HTML pages return the bounded prefix with truncated = true.
                        if (room == 0L) {
                            if (length == bodyCap) break
                            if (!allowTruncate) {
                                uncertainBytes.set(true); return null
                            }
                            uncertainBytes.set(true)
                            truncated = true
                            break
                        }
                        val n = stream.read(chunk, 0, minOf(chunk.size.toLong(), room).toInt())
                        if (n > 0) { readBytes.addAndGet(n.toLong()); buffer.write(chunk, 0, n) }
                        fence()
                        if (n < 0) break
                        if (n == 0) { uncertainBytes.set(true); return null }
                        if (length >= 0 && buffer.size().toLong() == length) break
                    }
                    if (!truncated && length >= 0 && buffer.size().toLong() != length) {
                        uncertainBytes.set(true); return null
                    }
                    return BodyRead(buffer.toByteArray(), truncated)
                }
                fun readGzipBody(stream: InputStream, length: Long, bodyCap: Long, allowTruncate: Boolean): BodyRead? {
                    var wireLimitHit = false
                    val wire = object : InputStream() {
                        var wireBytesRead: Long = 0L
                        override fun read(): Int {
                            fence()
                            if (wireBytesRead >= bodyCap) {
                                if (!allowTruncate) {
                                    val probe = stream.read()
                                    fence()
                                    if (probe >= 0) throw Stopped(EngineOutcome.UNKNOWN)
                                    return -1
                                }
                                wireLimitHit = true
                                return -1
                            }
                            val v = stream.read()
                            fence()
                            if (v >= 0) wireBytesRead++
                            return v
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (len == 0) return 0
                            fence()
                            if (wireBytesRead >= bodyCap) {
                                if (!allowTruncate) {
                                    val probe = stream.read()
                                    fence()
                                    if (probe >= 0) throw Stopped(EngineOutcome.UNKNOWN)
                                    return -1
                                }
                                wireLimitHit = true
                                return -1
                            }
                            val allowance = if (allowTruncate) {
                                minOf(len.toLong(), bodyCap - wireBytesRead).toInt()
                            } else {
                                minOf(len.toLong(), bodyCap - wireBytesRead + 1).toInt()
                            }
                            val n = stream.read(b, off, allowance)
                            fence()
                            if (n < 0) return -1
                            if (n == 0 || n > allowance) throw Stopped(EngineOutcome.UNKNOWN)
                            if (!allowTruncate && wireBytesRead + n > bodyCap) throw Stopped(EngineOutcome.UNKNOWN)
                            wireBytesRead += n
                            return n
                        }
                        // Close is owned by response.close() in finally; keep Inflater.end() non-blocking.
                        override fun close() {}
                    }
                    val buffer = ByteArrayOutputStream()
                    val chunk = ByteArray(4096)
                    var truncated = false
                    try {
                        GZIPInputStream(wire, 4096).use { gzip ->
                            while (true) {
                                fence()
                                val room = bodyCap - buffer.size()
                                if (room == 0L) {
                                    val probe = gzip.read(chunk, 0, 1)
                                    fence()
                                    if (probe >= 0) {
                                        uncertainBytes.set(true)
                                        if (!allowTruncate) return null
                                        truncated = true
                                    }
                                    break
                                }
                                val allowance = minOf(chunk.size.toLong(), room).toInt()
                                val n = gzip.read(chunk, 0, allowance)
                                fence()
                                if (n < 0) break
                                if (n == 0) { uncertainBytes.set(true); return null }
                                readBytes.addAndGet(n.toLong())
                                buffer.write(chunk, 0, n)
                            }
                        }
                        if (!truncated && !wireLimitHit && wire.read() >= 0) {
                            uncertainBytes.set(true); return null
                        }
                    } catch (stopped: Stopped) {
                        if (stopped.outcome == EngineOutcome.UNKNOWN) {
                            uncertainBytes.set(true); return null
                        }
                        throw stopped
                    } catch (_: ZipException) {
                        fence()
                        uncertainBytes.set(true)
                        return if (allowTruncate && wireLimitHit && buffer.size() > 0) {
                            BodyRead(buffer.toByteArray(), truncated = true)
                        } else null
                    } catch (_: EOFException) {
                        fence()
                        uncertainBytes.set(true)
                        return if (allowTruncate && (wireLimitHit || buffer.size().toLong() >= bodyCap) && buffer.size() > 0) {
                            BodyRead(buffer.toByteArray(), truncated = true)
                        } else null
                    }
                    if (wireLimitHit) {
                        uncertainBytes.set(true)
                        truncated = true
                    }
                    if (!truncated && length >= 0 && wire.wireBytesRead != length) {
                        uncertainBytes.set(true); return null
                    }
                    return BodyRead(buffer.toByteArray(), truncated)
                }
                fun resolveRedirectLocation(received: Response, target: HttpUrl): HttpUrl? {
                    val locations = received.headers("Location")
                    if (locations.size != 1) return null
                    val rawLocation = locations.single().trim()
                    if (rawLocation.isEmpty() || rawLocation.length > 4096 ||
                        rawLocation.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
                    val resolved = target.resolve(rawLocation) ?: return null
                    validTargetUrl(resolved, checkAllowedOrigins = false) ?: return null
                    return resolved
                }
                fun exchange(target: HttpUrl, targetOrigin: String, robots: Boolean, allowRedirect: Boolean): ReadResult {
                    fence()
                    val left = cap - readBytes.get()
                    if (calls.get() >= request.maxRequests || left <= 0) return ReadResult(EngineOutcome.UNKNOWN)
                    val bodyCap = if (robots) minOf(left, LocalRobotsPolicy.MAX_BYTES.toLong()) else left
                    val transport = clientFor(target, targetOrigin)
                    val wireRequest = Request.Builder().url(target).tag(LocalSingleExchange::class.java, LocalSingleExchange())
                        .header("Accept", if (robots) "text/plain" else "text/html")
                        .header("Accept-Encoding", "gzip, identity").header("User-Agent", LocalRobotsPolicy.USER_AGENT).get().build()
                    // Reserve before Call construction. A failing/foreign-null factory never falls back.
                    calls.incrementAndGet()
                    val call = if (scriptedCallFactory == null) requireNotNull(transport).newCall(wireRequest) else scriptedCallFactory.invoke(wireRequest)
                    activeCall.set(call)
                    var response: Response? = null
                    try {
                        call.timeout().timeout((request.deadlineMonotonicMillis - monotonicMillis()).coerceAtLeast(1), TimeUnit.MILLISECONDS)
                        fence()
                        val received = call.execute()
                        response = received
                        fence() // A late response cannot start a body read or become evidence.
                        val headerBytes = received.headers.toString().toByteArray(Charsets.UTF_8).size
                        if (headerBytes > request.network.maxHeaderBytes || received.request.url != target ||
                            listOf("Content-Type", "Content-Length", "Content-Encoding", "Transfer-Encoding").any { received.headers.values(it).size > 1 }) {
                            uncertainBytes.set(true); return ReadResult(EngineOutcome.DENIED)
                        }
                        if (received.code == 429) {
                            refuseOrigin(targetOrigin); uncertainBytes.set(true); return ReadResult(EngineOutcome.RATE_LIMITED)
                        }
                        if (received.code in setOf(401, 403, 407) ||
                            received.header("WWW-Authenticate") != null || received.header("Proxy-Authenticate") != null ||
                            received.header("cf-mitigated")?.equals("challenge", true) == true) {
                            refuseOrigin(targetOrigin); uncertainBytes.set(true); return ReadResult(EngineOutcome.DENIED)
                        }
                        if (received.code in 300..399) {
                            if (!allowRedirect || received.code !in REDIRECT_CODES) {
                                if (request.network.maxRedirects == 0 || received.code !in REDIRECT_CODES) {
                                    refuseOrigin(targetOrigin)
                                }
                                uncertainBytes.set(true); return ReadResult(EngineOutcome.DENIED)
                            }
                            val nextTarget = resolveRedirectLocation(received, target)
                            if (nextTarget == null) {
                                uncertainBytes.set(true); return ReadResult(EngineOutcome.DENIED)
                            }
                            return ReadResult(redirectTo = nextTarget)
                        }
                        if (robots && received.code == 404) {
                            return ReadResult(robotsAllowAll = true)
                        }
                        if (received.code != 200) { uncertainBytes.set(true); return ReadResult(EngineOutcome.UNKNOWN) }
                        val type = received.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
                        val expectedTypes = if (robots) setOf("text/plain") else setOf("text/html", "application/xhtml+xml")
                        val media = received.body?.contentType()
                        val encoding = received.header("Content-Encoding")?.trim()?.lowercase(Locale.ROOT)
                        val responseCharset = if (robots) {
                            if (media?.charset(Charsets.UTF_8) != Charsets.UTF_8) {
                                uncertainBytes.set(true); return ReadResult(EngineOutcome.UNKNOWN)
                            }
                            Charsets.UTF_8
                        } else {
                            received.header("Content-Type")?.let(parser::extractCharsetFromHeader)
                        }
                        if (type !in expectedTypes || (encoding != null && encoding != "identity" && encoding != "gzip")) {
                            uncertainBytes.set(true); return ReadResult(EngineOutcome.UNKNOWN)
                        }
                        val body = received.body ?: run { uncertainBytes.set(true); return ReadResult(EngineOutcome.UNKNOWN) }
                        val length = body.contentLength()
                        val declaredLength = received.header("Content-Length")
                        // This is an application payload budget, not exact HTTP/TLS wire metering.
                        // OkHttp may prebuffer; unknown extents reserve the one full shared cap.
                        // They can succeed on EOF below the cap, never by reading a cap+1 probe.
                        if (length < 0) uncertainBytes.set(true)
                        val transfer = received.header("Transfer-Encoding")
                        if (transfer != null && (declaredLength != null || !transfer.equals("chunked", true))) {
                            uncertainBytes.set(true); return ReadResult(EngineOutcome.DENIED)
                        }
                        if (length < -1 || declaredLength?.let { it.toLongOrNull()?.takeIf { n -> n >= 0 } } == null && declaredLength != null ||
                            declaredLength?.toLongOrNull()?.let { length >= 0 && it != length } == true ||
                            (robots && length > bodyCap)) {
                            uncertainBytes.set(true); return ReadResult(EngineOutcome.UNKNOWN)
                        }
                        if (length > bodyCap) uncertainBytes.set(true)
                        val bodyRead = if (encoding == "gzip") {
                            readGzipBody(body.byteStream(), length, bodyCap, allowTruncate = !robots)
                        } else {
                            readIdentityBody(body.byteStream(), length, bodyCap, allowTruncate = !robots)
                        } ?: return ReadResult(EngineOutcome.UNKNOWN)
                        return ReadResult(bytes = bodyRead.bytes, truncated = bodyRead.truncated, responseCharset = responseCharset)
                    } finally {
                        // Cancel before close: no response-close drain may create another body budget.
                        // Keep activeCall and the physical owner until closing actually completes.
                        try { call.cancel() } finally {
                            try { response?.close() } finally { activeCall.compareAndSet(call, null) }
                        }
                    }
                }

                var hop = 0
                var currentUrl = url
                var currentOrigin = initialOrigin
                val bytes: ByteArray
                val pageTruncated: Boolean
                val pageCharset: java.nio.charset.Charset?
                while (true) {
                    if (hop > 0 && validTargetUrl(currentUrl, checkAllowedOrigins = false) != currentOrigin) {
                        return@submit result(EngineOutcome.DENIED)
                    }
                    if (request.network.requiresRobotsCheck) {
                        val path = currentUrl.encodedPath + (currentUrl.encodedQuery?.let { "?$it" } ?: "")
                        val cached = robotsCache.get(currentOrigin, monotonicMillis())
                        when (cached) {
                            is LocalRobotsCache.Entry.AllowAll -> fence()
                            is LocalRobotsCache.Entry.Policy -> {
                                when (LocalRobotsPolicy.evaluate(cached.bytes, path)) {
                                    LocalRobotsPolicy.Decision.DENY -> return@submit result(EngineOutcome.DENIED)
                                    LocalRobotsPolicy.Decision.UNKNOWN -> return@submit result(EngineOutcome.UNKNOWN)
                                    LocalRobotsPolicy.Decision.ALLOW -> fence()
                                }
                            }
                            null -> {
                                val robotsUrl = currentUrl.newBuilder().encodedPath("/robots.txt").query(null).fragment(null).build()
                                val preflight = exchange(robotsUrl, currentOrigin, robots = true, allowRedirect = false)
                                preflight.outcome?.let { return@submit result(it) }
                                if (preflight.robotsAllowAll) {
                                    robotsCache.putAllowAll(currentOrigin, monotonicMillis())
                                    fence()
                                } else {
                                    val robotsBytes = requireNotNull(preflight.bytes)
                                    val decision = LocalRobotsPolicy.evaluate(robotsBytes, path)
                                    if (decision == LocalRobotsPolicy.Decision.ALLOW || decision == LocalRobotsPolicy.Decision.DENY) {
                                        robotsCache.putPolicy(currentOrigin, robotsBytes, monotonicMillis())
                                    }
                                    when (decision) {
                                        LocalRobotsPolicy.Decision.DENY -> return@submit result(EngineOutcome.DENIED)
                                        LocalRobotsPolicy.Decision.UNKNOWN -> return@submit result(EngineOutcome.UNKNOWN)
                                        LocalRobotsPolicy.Decision.ALLOW -> fence()
                                    }
                                }
                            }
                        }
                    }
                    val page = exchange(currentUrl, currentOrigin, robots = false, allowRedirect = hop < request.network.maxRedirects)
                    if (page.redirectTo != null) {
                        hop++
                        currentUrl = page.redirectTo
                        currentOrigin = "${currentUrl.scheme}://${currentUrl.host}:${currentUrl.port}"
                        continue
                    }
                    page.outcome?.let { return@submit result(it) }
                    bytes = requireNotNull(page.bytes)
                    pageTruncated = page.truncated
                    pageCharset = page.responseCharset
                    break
                }

                fence()
                val text = if (bytes.size !in 1..MAX_PAGE_BYTES.toInt()) null else {
                    parser.decodeHtmlBytes(bytes, pageCharset)
                }
                val document = text?.let { Jsoup.parse(it, currentUrl.toString()) }
                fence()
                val static = document?.let { parser.parseDocument(it, currentUrl.toString()) }
                fence()
                val redirectedUrl = currentUrl.toString().takeIf { hop > 0 && it != request.candidate.pageUrl }
                if (static != null) {
                    return@submit result(
                        EngineOutcome.PAGE_EVIDENCE,
                        evidence = EngineEvidence.HTML_VIDEO,
                        raw = static.raw.copy(pageUrl = request.candidate.pageUrl, resolvedPageUrl = redirectedUrl),
                    )
                }
                if (document != null && parser.isStandaloneChallenge(document)) {
                    refuseOrigin(currentOrigin)
                    return@submit result(EngineOutcome.DENIED)
                }
                if (!pageTruncated && request.dynamicAllowed && renderer != null && request.deadlineMonotonicMillis - monotonicMillis() >= 250) {
                    fence()
                    val rendered = renderer.render(bytes, request, operation)
                    fence()
                    val dynamic = rendered?.takeIf { it.size <= cap }?.let { parser.parse(it, currentUrl.toString()) }
                    fence()
                    if (dynamic != null) {
                        return@submit result(
                            EngineOutcome.PAGE_EVIDENCE,
                            evidence = EngineEvidence.DYNAMIC_VIDEO,
                            raw = dynamic.raw.copy(pageUrl = request.candidate.pageUrl, resolvedPageUrl = redirectedUrl),
                        )
                    }
                }
                result(EngineOutcome.UNKNOWN)
            } catch (stopped: Stopped) {
                result(stopped.outcome)
            } catch (_: Exception) {
                uncertainBytes.set(true)
                result(state() ?: EngineOutcome.ERROR)
            } finally {
                try {
                    activeCall.get()?.let { try { it.cancel() } catch (_: Exception) { } }
                    originClients.values.forEach { client ->
                        client.connectionPool.evictAll()
                        client.dispatcher.executorService.shutdown()
                    }
                } finally { activeCall.set(null); busy.set(false) }
            }
        } } catch (_: RejectedExecutionException) {
            busy.set(false)
            return result(EngineOutcome.UNAVAILABLE)
        }
        while (true) {
            state()?.let { outcome ->
                activeCall.get()?.let { try { it.cancel() } catch (_: Exception) { } }
                return result(outcome, known = false)
            }
            try {
                val completed = future.get(10, TimeUnit.MILLISECONDS)
                // Session revocation and cancellation beat even a completed evidence result.
                state()?.let { return result(it) }
                return completed
            } catch (_: TimeoutException) { }
            catch (_: InterruptedException) {
                activeCall.get()?.let { try { it.cancel() } catch (_: Exception) { } }
                Thread.currentThread().interrupt()
                return result(EngineOutcome.CANCELLED, known = false)
            } catch (_: Exception) {
                activeCall.get()?.let { try { it.cancel() } catch (_: Exception) { } }
                return result(EngineOutcome.ERROR, known = false)
            }
        }
    }
}
