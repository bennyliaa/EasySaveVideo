package com.easysavevideo.providers

import com.easysavevideo.commons.CommonsError
import com.easysavevideo.commons.CommonsFailure
import com.easysavevideo.commons.CommonsRetryAfter
import com.easysavevideo.commons.CommonsText
import com.easysavevideo.commons.CommonsUrlPolicy
import com.easysavevideo.commons.Json
import com.easysavevideo.commons.isWellFormedUnicode
import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.discovery.BoundedProviderInputStream
import com.easysavevideo.discovery.CancellationHandle
import com.easysavevideo.discovery.DiscoveryCancellation
import com.easysavevideo.discovery.DiscoveryError
import com.easysavevideo.discovery.DiscoveryFailure
import com.easysavevideo.discovery.DiscoveryOperation
import com.easysavevideo.discovery.DiscoveryTimer
import com.easysavevideo.discovery.JvmDiscoveryTimer
import com.easysavevideo.discovery.ProviderPage
import com.easysavevideo.discovery.ResultNormalizer
import com.easysavevideo.discovery.VerificationOriginPolicy
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.KeyStore
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Bounded HTTP request contract for public metadata providers and offline test seams. */
data class ProviderHttpRequest(
    val url: URI,
    val headers: Map<String, String>,
    val deadlineEpochMillis: Long,
    val connectTimeoutMillis: Int,
    val maxBodyBytes: Long,
    val method: String = "GET",
    val requestBody: ByteArray? = null,
) {
    override fun toString(): String = "ProviderHttpRequest([redacted])"
}

/** Bounded HTTP response contract. Closing closes the underlying body stream. */
class ProviderHttpResponse(
    val status: Int,
    val url: URI,
    val headers: Map<String, List<String>>,
    val body: InputStream,
    private val onClose: (() -> Unit)? = null,
) : AutoCloseable {
    override fun close() {
        try {
            body.close()
        } finally {
            onClose?.invoke()
        }
    }

    override fun toString(): String = "ProviderHttpResponse(status=$status)"
}

interface ProviderHttpCall {
    fun execute(): ProviderHttpResponse
    fun cancel()
}

fun interface ProviderHttpTransport {
    fun create(request: ProviderHttpRequest): ProviderHttpCall
}

/**
 * Shared hardened HTTP executor and JSON field sanitizers for open public video providers.
 * Enforces public HTTPS, DNS public-IP checks, 5s connect / 15s total deadline, 2 MiB body cap,
 * cancellation checks, 429/503 Retry-After cooldown, and zero cookies/redirects/logging.
 */
internal class PublicProviderHttpClient(
    baseUrl: String,
    client: OkHttpClient?,
    private val clock: EpochClock,
    transportOverride: ProviderHttpTransport?,
    private val timer: DiscoveryTimer = SharedProviderTimer,
) {
    val normalizedBaseUrl: String = validateBaseUrl(baseUrl)
    private val transport: ProviderHttpTransport = transportOverride ?: OkHttpProviderTransport(buildClient(client), clock)
    private val inFlight = AtomicBoolean(false)
    private val retryNotBefore = AtomicLong(0L)

    fun executeJsonGet(
        uri: URI,
        operation: DiscoveryOperation,
        parse: (ByteArray, () -> Unit) -> ProviderPage,
    ): ProviderPage {
        val requestHeaders = mapOf(
            "Accept" to "application/json",
            "Accept-Encoding" to "identity",
            "User-Agent" to USER_AGENT,
            "Connection" to "close",
        )
        return executeGet(
            initialUri = uri,
            requestHeaders = requestHeaders,
            allowedRedirectHosts = emptySet(),
            operation = operation,
            validateContentType = { parts ->
                parts?.firstOrNull() == "application/json" &&
                    parts.drop(1).all { it in setOf("charset=utf-8", "charset=\"utf-8\"") }
            },
        ) { rawBytes, _, check ->
            parse(rawBytes, check)
        }
    }

    fun executeHtmlGet(
        uri: URI,
        headers: Map<String, String>,
        operation: DiscoveryOperation,
        allowedRedirectHosts: Set<String> = emptySet(),
        parse: (ByteArray, URI, () -> Unit) -> ProviderPage,
    ): ProviderPage = executeGet(
        initialUri = uri,
        requestHeaders = headers,
        allowedRedirectHosts = allowedRedirectHosts,
        operation = operation,
        validateContentType = { parts ->
            val mediaType = parts?.firstOrNull()
            mediaType == "text/html" || mediaType == "application/xhtml+xml" || mediaType == "text/plain"
        },
        parse = parse,
    )

    fun executeJsonOrTextGet(
        uri: URI,
        headers: Map<String, String>,
        operation: DiscoveryOperation,
        allowedRedirectHosts: Set<String> = emptySet(),
        parse: (ByteArray, () -> Unit) -> ProviderPage,
    ): ProviderPage = executeGet(
        initialUri = uri,
        requestHeaders = headers,
        allowedRedirectHosts = allowedRedirectHosts,
        operation = operation,
        validateContentType = { parts ->
            val mediaType = parts?.firstOrNull()
            mediaType == "application/json" || mediaType == "text/html" ||
                mediaType == "text/plain" || mediaType == "text/javascript" ||
                mediaType == "application/javascript" || mediaType == "application/x-javascript"
        },
    ) { rawBytes, _, check ->
        parse(rawBytes, check)
    }

    fun executeJsonPost(
        uri: URI,
        jsonBodyBytes: ByteArray,
        headers: Map<String, String>,
        operation: DiscoveryOperation,
        parse: (ByteArray, () -> Unit) -> ProviderPage,
    ): ProviderPage {
        require(jsonBodyBytes.size <= MAX_REQUEST_BODY_BYTES) { "POST body exceeds limit" }
        val mergedHeaders = headers.toMutableMap().apply {
            put("Content-Type", "application/json; charset=utf-8")
        }
        return executeGet(
            initialUri = uri,
            requestHeaders = mergedHeaders,
            allowedRedirectHosts = emptySet(),
            operation = operation,
            method = "POST",
            requestBody = jsonBodyBytes,
            validateContentType = { parts ->
                val mediaType = parts?.firstOrNull()
                mediaType == "application/json" || mediaType == "text/html" ||
                    mediaType == "text/plain" || mediaType == "text/javascript"
            },
        ) { rawBytes, _, check ->
            parse(rawBytes, check)
        }
    }

    private fun executeGet(
        initialUri: URI,
        requestHeaders: Map<String, String>,
        allowedRedirectHosts: Set<String>,
        operation: DiscoveryOperation,
        method: String = "GET",
        requestBody: ByteArray? = null,
        validateContentType: (List<String>?) -> Boolean,
        parse: (ByteArray, URI, () -> Unit) -> ProviderPage,
    ): ProviderPage {
        val nowStart = clock.nowMillis()
        val deadline = minOf(operation.context.deadlineEpochMillis, plusMillis(nowStart, MAX_DEADLINE_MILLIS))
        val timedOut = AtomicBoolean(false)
        fun check() {
            if (timedOut.get()) throw DiscoveryFailure(DiscoveryError.DEADLINE_EXCEEDED)
            if (operation.cancellation.isCancelled || Thread.currentThread().isInterrupted) {
                throw DiscoveryFailure(DiscoveryError.CANCELLED)
            }
            if (clock.nowMillis() >= deadline) throw DiscoveryFailure(DiscoveryError.DEADLINE_EXCEEDED)
        }
        check()
        if (!inFlight.compareAndSet(false, true)) throw DiscoveryFailure(DiscoveryError.BUSY, retryable = true)
        try {
            val notBefore = retryNotBefore.get()
            if (clock.nowMillis() < notBefore) {
                throw DiscoveryFailure(DiscoveryError.RATE_LIMITED, retryable = true, retryAtEpochMillis = notBefore)
            }
            val maximumBytes = minOf(MAX_BODY_BYTES, operation.context.resourceBudget.maxBytes ?: Long.MAX_VALUE)
            if (maximumBytes < 1L) throw DiscoveryFailure(DiscoveryError.RESPONSE_TOO_LARGE)
            var currentUri = initialUri
            var redirectsRemaining = if (allowedRedirectHosts.isEmpty()) 0 else MAX_REDIRECTS
            while (true) {
                check()
                val remaining = (deadline - clock.nowMillis()).coerceAtLeast(1L)
                val connectTimeout = minOf(MAX_CONNECT_MILLIS, remaining).coerceAtLeast(1L).toInt()
                val httpRequest = ProviderHttpRequest(
                    url = currentUri,
                    headers = requestHeaders,
                    deadlineEpochMillis = deadline,
                    connectTimeoutMillis = connectTimeout,
                    maxBodyBytes = maximumBytes,
                    method = method,
                    requestBody = requestBody,
                )
                val call = try {
                    transport.create(httpRequest)
                } catch (_: Exception) {
                    check()
                    throw DiscoveryFailure(DiscoveryError.PROVIDER_FAILURE, retryable = true)
                }
                val localCancellation = DiscoveryCancellation()
                val cancellationFinished = CountDownLatch(1)
                val transportCancellation = localCancellation.onCancel {
                    try {
                        call.cancel()
                    } finally {
                        cancellationFinished.countDown()
                    }
                }
                var userCancellation: CancellationHandle? = null
                var deadlineHandle: CancellationHandle? = null
                var nextRedirectUri: URI? = null
                var resultPage: ProviderPage? = null
                try {
                    userCancellation = operation.cancellation.onCancel { localCancellation.cancel() }
                    deadlineHandle = timer.schedule((deadline - clock.nowMillis()).coerceAtLeast(0L)) {
                        timedOut.set(true)
                        localCancellation.cancel()
                    }
                    check()
                    val response = call.execute()
                    response.use { res ->
                        check()
                        if (res.url != currentUri) {
                            throw DiscoveryFailure(DiscoveryError.PROVIDER_FAILURE, retryable = false)
                        }
                        val headers = parseHeaders(res.headers)
                        if (res.status in setOf(301, 302, 303, 307, 308) && redirectsRemaining > 0) {
                            val candidate = resolveAllowedRedirect(currentUri, headers["location"], allowedRedirectHosts)
                                ?: throw DiscoveryFailure(DiscoveryError.PROVIDER_FAILURE, retryable = false)
                            redirectsRemaining--
                            nextRedirectUri = candidate
                        } else if (res.status in 300..399) {
                            throw DiscoveryFailure(DiscoveryError.PROVIDER_FAILURE, retryable = false)
                        } else if (res.status == 429 || res.status == 503) {
                            val until = CommonsRetryAfter.retryAt(headers["retry-after"], clock.nowMillis())
                            retryNotBefore.accumulateAndGet(until, ::maxOf)
                            throw DiscoveryFailure(
                                DiscoveryError.RATE_LIMITED,
                                retryable = true,
                                retryAtEpochMillis = retryNotBefore.get(),
                            )
                        } else if (res.status == 401 || res.status == 403) {
                            throw DiscoveryFailure(DiscoveryError.PROVIDER_FAILURE, retryable = false)
                        } else if (res.status in 500..599) {
                            throw DiscoveryFailure(DiscoveryError.PROVIDER_FAILURE, retryable = true)
                        } else if (res.status != 200) {
                            throw DiscoveryFailure(DiscoveryError.PROVIDER_FAILURE, retryable = false)
                        } else {
                            val contentTypeParts = headers["content-type"]?.lowercase(Locale.ROOT)?.split(';')?.map { it.trim() }
                            if (!validateContentType(contentTypeParts)) {
                                throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
                            }
                            val encoding = headers["content-encoding"]?.trim()?.lowercase(Locale.ROOT)
                            val isGzip = when (encoding) {
                                null, "", "identity" -> false
                                "gzip" -> true
                                else -> throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
                            }
                            val declared = headers["content-length"]?.let { value ->
                                if (value.isEmpty() || value.any { it !in '0'..'9' }) {
                                    throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
                                }
                                value.toLongOrNull() ?: throw DiscoveryFailure(DiscoveryError.RESPONSE_TOO_LARGE)
                            }
                            if (declared != null && declared > maximumBytes) {
                                throw DiscoveryFailure(DiscoveryError.RESPONSE_TOO_LARGE)
                            }
                            val rawBytes = readBounded(res.body, maximumBytes, isGzip, declared, ::check)
                            check()
                            headers["retry-after"]?.let {
                                retryNotBefore.accumulateAndGet(CommonsRetryAfter.retryAt(it, clock.nowMillis()), ::maxOf)
                            }
                            val page = try {
                                parse(rawBytes, currentUri, ::check)
                            } catch (failure: CommonsFailure) {
                                throw failure.toDiscoveryFailure()
                            }
                            check()
                            resultPage = page
                        }
                    }
                } catch (failure: DiscoveryFailure) {
                    throw failure
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw DiscoveryFailure(DiscoveryError.CANCELLED)
                } catch (_: Exception) {
                    check()
                    throw DiscoveryFailure(DiscoveryError.PROVIDER_FAILURE, retryable = true)
                } finally {
                    deadlineHandle?.cancel()
                    userCancellation?.cancel()
                    if (!localCancellation.isCancelled) localCancellation.cancel()
                    var interrupted = false
                    while (true) {
                        try {
                            cancellationFinished.await()
                            break
                        } catch (_: InterruptedException) {
                            interrupted = true
                        }
                    }
                    transportCancellation.cancel()
                    if (interrupted) Thread.currentThread().interrupt()
                }
                if (nextRedirectUri != null) {
                    currentUri = nextRedirectUri!!
                    continue
                }
                return resultPage!!
            }
        } finally {
            inFlight.set(false)
        }
    }

    private fun resolveAllowedRedirect(base: URI, rawLocation: String?, allowedHosts: Set<String>): URI? {
        val location = rawLocation?.trim()?.takeIf { it.isNotEmpty() && it.length <= 2048 } ?: return null
        val resolved = try { base.resolve(location) } catch (_: Exception) { return null }
        val text = resolved.toASCIIString()
        if (!resolved.scheme.equals("https", ignoreCase = true) || resolved.isOpaque || resolved.rawUserInfo != null) return null
        val host = resolved.host?.lowercase(Locale.ROOT) ?: return null
        if (host !in allowedHosts) return null
        if (VerificationOriginPolicy.origin(text) == null) return null
        return resolved
    }

    private fun readBounded(
        input: InputStream,
        maximumBytes: Long,
        isGzip: Boolean,
        declaredLength: Long?,
        check: () -> Unit,
    ): ByteArray {
        val wireLimited = BoundedProviderInputStream(input, maximumBytes)
        val stream = if (isGzip) {
            BoundedProviderInputStream(GZIPInputStream(wireLimited), maximumBytes)
        } else {
            wireLimited
        }
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        try {
            while (true) {
                check()
                val allowance = minOf(buffer.size.toLong(), maximumBytes - out.size() + 1L).toInt()
                val count = stream.read(buffer, 0, allowance)
                check()
                if (count < 0) break
                if (count == 0) throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
                if (out.size().toLong() + count > maximumBytes) {
                    throw DiscoveryFailure(DiscoveryError.RESPONSE_TOO_LARGE)
                }
                out.write(buffer, 0, count)
            }
        } catch (_: ZipException) {
            throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        }
        if (!isGzip && declaredLength != null && declaredLength != out.size().toLong()) {
            throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        }
        return out.toByteArray()
    }

    private fun parseHeaders(raw: Map<String, List<String>>): Map<String, String> {
        if (raw.size > 100) throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        val result = linkedMapOf<String, String>()
        var bytes = 0
        var fields = 0
        for ((name, values) in raw) {
            if (!HEADER_NAME_REGEX.matches(name) || values.size > 100) {
                throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
            }
            for (value in values) {
                if (++fields > 100 || value.length > 32_768) {
                    throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
                }
                bytes += name.length + value.toByteArray(Charsets.UTF_8).size
                if (bytes > 32_768 || value.any { it == '\r' || it == '\n' || it.code == 0 }) {
                    throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
                }
            }
            val lower = name.lowercase(Locale.ROOT)
            if (lower in TRACKED_HEADERS) {
                if (lower in result || values.size != 1) throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
                result[lower] = values.single()
            }
        }
        return result
    }

    private class OkHttpProviderTransport(
        private val client: OkHttpClient,
        private val clock: EpochClock,
    ) : ProviderHttpTransport {
        override fun create(request: ProviderHttpRequest): ProviderHttpCall {
            val remaining = (request.deadlineEpochMillis - clock.nowMillis()).coerceAtLeast(1L)
            val perCallClient = client.newBuilder()
                .connectTimeout(request.connectTimeoutMillis.toLong().coerceIn(1L, MAX_CONNECT_MILLIS), TimeUnit.MILLISECONDS)
                .readTimeout(remaining.coerceAtMost(MAX_DEADLINE_MILLIS), TimeUnit.MILLISECONDS)
                .writeTimeout(remaining.coerceAtMost(MAX_DEADLINE_MILLIS), TimeUnit.MILLISECONDS)
                .callTimeout(remaining.coerceAtMost(MAX_DEADLINE_MILLIS), TimeUnit.MILLISECONDS)
                .build()
            val isPost = request.method.equals("POST", ignoreCase = true)
            val builder = Request.Builder().url(request.url.toASCIIString())
            if (isPost) {
                val contentType = request.headers.entries
                    .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                    ?.value
                    ?.toMediaTypeOrNull()
                builder.post((request.requestBody ?: ByteArray(0)).toRequestBody(contentType))
            } else {
                builder.get()
            }
            request.headers.forEach { (name, value) ->
                if (!isPost || !name.equals("Content-Type", ignoreCase = true)) {
                    builder.header(name, value)
                }
            }
            val okRequest = builder.build()
            val call = perCallClient.newCall(okRequest)
            return object : ProviderHttpCall {
                override fun execute(): ProviderHttpResponse {
                    val response: Response = call.execute()
                    val body = response.body
                    if (body == null) {
                        response.close()
                        throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
                    }
                    val responseUrl = if (response.priorResponse == null && response.request.url == okRequest.url) {
                        request.url
                    } else {
                        response.request.url.toUri()
                    }
                    return ProviderHttpResponse(
                        status = response.code,
                        url = responseUrl,
                        headers = response.headers.toMultimap(),
                        body = body.byteStream(),
                        onClose = { response.close() },
                    )
                }

                override fun cancel() {
                    call.cancel()
                }
            }
        }
    }

    companion object {
        const val MAX_BODY_BYTES = 2L * 1024 * 1024
        const val MAX_REQUEST_BODY_BYTES = 16 * 1024
        const val MAX_CONNECT_MILLIS = 5_000L
        const val MAX_DEADLINE_MILLIS = 15_000L
        private const val MAX_REDIRECTS = 3
        private const val USER_AGENT = "EasySaveVideo/1.0"
        private val HEADER_NAME_REGEX = Regex("[A-Za-z0-9-]{1,128}")
        private val TRACKED_HEADERS = setOf("content-type", "content-length", "content-encoding", "retry-after", "location")

        fun validateBaseUrl(raw: String): String {
            val trimmed = raw.trimEnd('/')
            require(trimmed.length in 1..2048 && isWellFormedUnicode(trimmed))
            require(trimmed.none { it.isWhitespace() || it.isISOControl() || it == '\\' })
            val uri = try { URI(trimmed) } catch (e: Exception) { throw IllegalArgumentException("Invalid baseUrl", e) }
            require(uri.scheme == "https" && !uri.isOpaque && uri.rawUserInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null)
            require(uri.normalize().rawPath == uri.rawPath)
            require(VerificationOriginPolicy.origin(trimmed) != null) { "Base URL must be public HTTPS origin" }
            return trimmed
        }

        fun createSharedBaseOkHttpClient(): OkHttpClient = OkHttpClient.Builder().apply {
            installSystemTlsWithoutClientCredentials(this)
            proxy(Proxy.NO_PROXY)
            dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = 32
                maxRequestsPerHost = 16
            })
            connectionPool(ConnectionPool(12, 45, TimeUnit.SECONDS))
        }.build()

        private object ValidatedProviderDnsCache {
            private const val TTL_MS = 5 * 60_000L
            private data class Entry(val addresses: List<InetAddress>, val expiresAtMs: Long)
            private val map = java.util.concurrent.ConcurrentHashMap<String, Entry>()

            fun lookup(hostname: String, delegate: Dns): List<InetAddress> {
                val now = System.currentTimeMillis()
                map[hostname]?.takeIf { now < it.expiresAtMs }?.let { return it.addresses }
                val answers = delegate.lookup(hostname)
                if (answers.isEmpty() || answers.any { addr ->
                        addr.isAnyLocalAddress || addr.isLoopbackAddress ||
                            addr.isLinkLocalAddress || addr.isSiteLocalAddress ||
                            (addr.address.size == 4 && !CommonsUrlPolicy.isPublicAddress(addr))
                    }
                ) {
                    throw UnknownHostException("Non-public address rejected")
                }
                val publicAnswers = answers.filter(CommonsUrlPolicy::isPublicAddress)
                    .sortedBy { if (it.address.size == 4) 0 else 1 }
                if (publicAnswers.isEmpty()) {
                    throw UnknownHostException("Non-public address rejected")
                }
                if (map.size > 256) map.clear()
                map[hostname] = Entry(publicAnswers, now + TTL_MS)
                return publicAnswers
            }
        }

        private fun buildClient(base: OkHttpClient?): OkHttpClient {
            val delegateDns = base?.dns ?: Dns.SYSTEM
            val builder = (base?.newBuilder() ?: OkHttpClient.Builder().apply {
                installSystemTlsWithoutClientCredentials(this)
                proxy(Proxy.NO_PROXY)
                connectionPool(ConnectionPool(2, 30, TimeUnit.SECONDS))
            })
                .cookieJar(CookieJar.NO_COOKIES)
                .authenticator(Authenticator.NONE)
                .proxyAuthenticator(Authenticator.NONE)
                .cache(null)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(true)
                .connectTimeout(MAX_CONNECT_MILLIS, TimeUnit.MILLISECONDS)
                .readTimeout(MAX_DEADLINE_MILLIS, TimeUnit.MILLISECONDS)
                .writeTimeout(MAX_DEADLINE_MILLIS, TimeUnit.MILLISECONDS)
                .callTimeout(MAX_DEADLINE_MILLIS, TimeUnit.MILLISECONDS)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        if (delegateDns === Dns.SYSTEM) {
                            return ValidatedProviderDnsCache.lookup(hostname, delegateDns)
                        }
                        val answers = delegateDns.lookup(hostname)
                        if (answers.isEmpty() || answers.any { addr ->
                                addr.isAnyLocalAddress || addr.isLoopbackAddress ||
                                    addr.isLinkLocalAddress || addr.isSiteLocalAddress ||
                                    (addr.address.size == 4 && !CommonsUrlPolicy.isPublicAddress(addr))
                            }) {
                            throw UnknownHostException("Non-public address rejected")
                        }
                        val publicAnswers = answers.filter(CommonsUrlPolicy::isPublicAddress)
                            .sortedBy { if (it.address.size == 4) 0 else 1 }
                        if (publicAnswers.isEmpty()) {
                            throw UnknownHostException("Non-public address rejected")
                        }
                        return publicAnswers
                    }
                })
                .addNetworkInterceptor { chain ->
                    val peer = chain.connection()?.socket()?.inetAddress
                    if (peer == null || !CommonsUrlPolicy.isPublicAddress(peer)) {
                        throw IOException("Non-public peer address rejected")
                    }
                    chain.proceed(chain.request())
                }
            return builder.build()
        }

        private fun installSystemTlsWithoutClientCredentials(builder: OkHttpClient.Builder) {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            val manager = factory.trustManagers.filterIsInstance<X509TrustManager>().single()
            val context = SSLContext.getInstance("TLS")
            context.init(emptyArray<KeyManager>(), arrayOf<TrustManager>(manager), null)
            builder.sslSocketFactory(context.socketFactory, manager)
        }

        fun encodeQueryParam(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

        fun sanitizePublicHttpsUrl(value: String?): String? {
            if (value == null || value.length > 4096 || !isWellFormedUnicode(value)) return null
            val canonical = ResultNormalizer.canonicalUrl(value) ?: return null
            val uri = try { URI(canonical) } catch (_: Exception) { return null }
            if (!uri.scheme.equals("https", ignoreCase = true)) return null
            if (VerificationOriginPolicy.origin(canonical) == null) return null
            return canonical.takeIf { it.length <= 4096 }
        }

        fun sanitizePlainText(value: String?, maxLength: Int): String? =
            value?.takeIf(::isWellFormedUnicode)
                ?.let { it.take(16_384).dropLastWhile { ch -> ch.isHighSurrogate() } }
                ?.let { CommonsText.plain(it, maxLength).text }

        fun parseTimestampEpochMillis(raw: String?): Long? {
            val value = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= 64 } ?: return null
            val parsed = try {
                Instant.parse(value).toEpochMilli()
            } catch (_: Exception) {
                try {
                    OffsetDateTime.parse(value).toInstant().toEpochMilli()
                } catch (_: Exception) {
                    try {
                        ZonedDateTime.parse(value).toInstant().toEpochMilli()
                    } catch (_: Exception) {
                        try {
                            LocalDateTime.parse(value, SPACE_DATE_TIME).toInstant(ZoneOffset.UTC).toEpochMilli()
                        } catch (_: Exception) {
                            try {
                                LocalDateTime.parse(value).toInstant(ZoneOffset.UTC).toEpochMilli()
                            } catch (_: Exception) {
                                try {
                                    LocalDate.parse(value).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
                                } catch (_: Exception) {
                                    null
                                }
                            }
                        }
                    }
                }
            }
            return parsed?.takeIf { it >= 0L }
        }

        fun parseDurationMillis(node: Json?): Long? = when (node) {
            is Json.Num -> secondsToMillis(node.raw)
            is Json.Str -> parseDurationString(node.value)
            is Json.Arr -> node.values.firstNotNullOfOrNull { parseDurationMillis(it) }
            else -> null
        }

        fun parseDurationString(raw: String): Long? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > 32) return null
            if (trimmed.startsWith("PT", ignoreCase = true)) {
                return try {
                    val ms = Duration.parse(trimmed.uppercase(Locale.ROOT)).toMillis()
                    ms.takeIf { it in 1L..MAX_DURATION_MS }
                } catch (_: Exception) {
                    null
                }
            }
            if (':' in trimmed) {
                val parts = trimmed.split(':')
                if (parts.size !in 2..3) return null
                return try {
                    val seconds = when (parts.size) {
                        2 -> {
                            val m = parts[0].toLong()
                            val s = BigDecimal(parts[1])
                            if (m < 0 || s.signum() < 0) return null
                            BigDecimal(m).multiply(BigDecimal(60)).add(s)
                        }
                        else -> {
                            val h = parts[0].toLong()
                            val m = parts[1].toLong()
                            val s = BigDecimal(parts[2])
                            if (h < 0 || m !in 0..59 || s.signum() < 0) return null
                            BigDecimal(h).multiply(BigDecimal(3600))
                                .add(BigDecimal(m).multiply(BigDecimal(60)))
                                .add(s)
                        }
                    }
                    bigDecimalSecondsToMillis(seconds)
                } catch (_: Exception) {
                    null
                }
            }
            return secondsToMillis(trimmed)
        }

        private fun secondsToMillis(raw: String): Long? = try {
            bigDecimalSecondsToMillis(BigDecimal(raw))
        } catch (_: Exception) {
            null
        }

        private fun bigDecimalSecondsToMillis(seconds: BigDecimal): Long? {
            if (seconds.signum() <= 0 || seconds > MAX_DURATION_SECONDS) return null
            return seconds.multiply(BigDecimal(1000))
                .setScale(0, RoundingMode.HALF_UP)
                .longValueExact()
                .takeIf { it in 1L..MAX_DURATION_MS }
        }

        private val MAX_DURATION_SECONDS = BigDecimal("31536000")
        private const val MAX_DURATION_MS = 31_536_000_000L
        private val SPACE_DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT)

        private fun plusMillis(base: Long, increment: Long): Long =
            if (base > Long.MAX_VALUE - increment) Long.MAX_VALUE else base + increment

        private fun CommonsFailure.toDiscoveryFailure(): DiscoveryFailure = DiscoveryFailure(
            code = when (code) {
                CommonsError.RESPONSE_TOO_LARGE -> DiscoveryError.RESPONSE_TOO_LARGE
                CommonsError.CANCELLED -> DiscoveryError.CANCELLED
                CommonsError.DEADLINE_EXCEEDED -> DiscoveryError.DEADLINE_EXCEEDED
                CommonsError.RATE_LIMITED -> DiscoveryError.RATE_LIMITED
                CommonsError.BUSY -> DiscoveryError.BUSY
                CommonsError.INVALID_RESPONSE -> DiscoveryError.INVALID_RESULT
                else -> DiscoveryError.PROVIDER_FAILURE
            },
            retryable = code in setOf(CommonsError.RATE_LIMITED, CommonsError.BUSY, CommonsError.SERVICE_ERROR),
            retryAtEpochMillis = retryAtEpochMillis,
        )
    }
}

private object SharedProviderTimer : DiscoveryTimer {
    private val delegate by lazy { JvmDiscoveryTimer() }
    override fun schedule(delayMillis: Long, action: () -> Unit): CancellationHandle =
        delegate.schedule(delayMillis, action)
}
