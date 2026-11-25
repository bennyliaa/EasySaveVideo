package com.easysavevideo.app.save

import com.easysavevideo.app.browser.CueConfidence
import com.easysavevideo.app.browser.DocumentMediaCueStore
import com.easysavevideo.app.browser.ObservedMediaCue
import com.easysavevideo.core.model.CancellationToken
import com.easysavevideo.core.model.TaskMethod
import com.easysavevideo.save.network.HttpsRequestPolicy
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okio.Buffer
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class ProbeHttpResponse(
    val statusCode: Int,
    val contentType: String?,
    val contentLengthBytes: Long?,
    val contentRangeTotalBytes: Long?,
    val bodyPrefix: ByteArray,
)

internal fun interface ProbeHttpTransport {
    fun execute(
        method: String,
        uri: URI,
        headers: Map<String, String>,
        maxBodyBytes: Int,
        timeoutMillis: Int,
        cancellationToken: CancellationToken,
    ): ProbeHttpResponse
}

internal data class VerifiedMediaCue(
    val cue: ObservedMediaCue,
    val contentLengthBytes: Long? = null,
) {
    override fun toString() = "VerifiedMediaCue([redacted])"
}

/**
 * Bounded click-time verifier for suffixless or low-confidence browser cues.
 * Runs at most [MAX_PROBES] public-HTTPS probes with <= [PER_PROBE_TIMEOUT_MILLIS] ms per probe,
 * falling back from HEAD (405/501 or ambiguous Content-Type) to a 4 KiB Range GET to inspect
 * `#EXTM3U` or ISO BMFF `ftyp` magic bytes. Never sends Cookie or Authorization headers.
 */
internal class MediaCueVerifier(
    private val transport: ProbeHttpTransport = OkHttpProbeTransport(),
) {
    fun verify(
        suspects: List<ObservedMediaCue>,
        pageUrl: String,
        isCurrent: () -> Boolean,
        cancellationToken: CancellationToken,
    ): List<VerifiedMediaCue> {
        if (suspects.isEmpty() || cancellationToken.isCancelled || !isCurrent()) return emptyList()

        val deduplicated = LinkedHashMap<String, ObservedMediaCue>()
        val prioritized = suspects.sortedBy { it.confidence.ordinal }
        for (cue in prioritized) {
            val clean = cue.url.substringBefore('#')
            if (DocumentMediaCueStore.isRejectedAssetOrSegmentUrl(clean)) continue
            if (DocumentMediaCueStore.isPublicHttpsUrl(clean) == null) continue
            deduplicated.putIfAbsent(clean, cue.copy(url = clean))
            if (deduplicated.size >= MAX_PROBES) break
        }
        if (deduplicated.isEmpty()) return emptyList()

        val fallbackReferer = DocumentMediaCueStore.sanitizePublicHttpsReferer(pageUrl)
        val verified = ArrayList<VerifiedMediaCue>(deduplicated.size)
        for (cue in deduplicated.values) {
            if (cancellationToken.isCancelled || !isCurrent()) break
            probeSingle(cue, fallbackReferer, isCurrent, cancellationToken)?.let(verified::add)
        }
        return verified
    }

    private fun probeSingle(
        cue: ObservedMediaCue,
        fallbackReferer: String?,
        isCurrent: () -> Boolean,
        cancellationToken: CancellationToken,
    ): VerifiedMediaCue? {
        val uri = try {
            HttpsRequestPolicy.validate(URI(cue.url))
        } catch (_: Exception) {
            return null
        }

        val referer = DocumentMediaCueStore.sanitizePublicHttpsReferer(cue.referer) ?: fallbackReferer
        val origin = DocumentMediaCueStore.sanitizePublicHttpsOrigin(cue.origin)
        val baseHeaders = linkedMapOf<String, String>(
            "Accept-Encoding" to "identity",
            "Accept" to PROBE_ACCEPT,
            "Connection" to "close",
        )
        if (referer != null) baseHeaders["Referer"] = referer
        if (origin != null) baseHeaders["Origin"] = origin

        val headResponse = try {
            transport.execute("HEAD", uri, baseHeaders, 0, PER_PROBE_TIMEOUT_MILLIS.toInt(), cancellationToken)
        } catch (_: Exception) {
            return null
        }
        if (cancellationToken.isCancelled || !isCurrent()) return null

        var contentLength = resolveLength(headResponse)
        val headDecision = classifyFromHeaders(headResponse.statusCode, headResponse.contentType)
        when (headDecision) {
            HeaderDecision.REJECT -> return null
            HeaderDecision.CONFIRMED_HLS -> {
                return VerifiedMediaCue(
                    cue = cue.copy(
                        method = TaskMethod.STREAM,
                        mimeHint = HLS_MIME,
                        confidence = CueConfidence.CONFIRMED_EXT,
                        referer = referer,
                        origin = origin,
                    ),
                    contentLengthBytes = contentLength,
                )
            }
            HeaderDecision.CONFIRMED_MP4 -> {
                return VerifiedMediaCue(
                    cue = cue.copy(
                        method = TaskMethod.DIRECT,
                        mimeHint = MP4_MIME,
                        confidence = CueConfidence.CONFIRMED_EXT,
                        referer = referer,
                        origin = origin,
                    ),
                    contentLengthBytes = contentLength,
                )
            }
            HeaderDecision.NEED_BODY_PROBE -> Unit
        }

        val rangeHeaders = LinkedHashMap(baseHeaders).apply {
            put("Range", "bytes=0-${MAX_PROBE_BYTES - 1}")
        }
        val getResponse = try {
            transport.execute("GET", uri, rangeHeaders, MAX_PROBE_BYTES, PER_PROBE_TIMEOUT_MILLIS.toInt(), cancellationToken)
        } catch (_: Exception) {
            return null
        }
        if (cancellationToken.isCancelled || !isCurrent()) return null
        if (getResponse.statusCode !in setOf(200, 206)) return null

        contentLength = resolveLength(getResponse) ?: contentLength
        val normalizedMime = normalizeMime(getResponse.contentType)
        if (normalizedMime in REJECTED_MIMES || isRejectedMimePrefix(normalizedMime)) return null

        val prefix = getResponse.bodyPrefix
        if (looksLikeTextDocument(prefix)) return null

        if (isExtM3uPrefix(prefix)) {
            val isMaster = cue.masterHint || hasMasterPlaylistMarker(prefix)
            return VerifiedMediaCue(
                cue = cue.copy(
                    method = TaskMethod.STREAM,
                    mimeHint = HLS_MIME,
                    confidence = CueConfidence.CONFIRMED_EXT,
                    referer = referer,
                    origin = origin,
                    masterHint = isMaster,
                ),
                contentLengthBytes = contentLength,
            )
        }

        if (isIsoBmffFtypPrefix(prefix)) {
            return VerifiedMediaCue(
                cue = cue.copy(
                    method = TaskMethod.DIRECT,
                    mimeHint = MP4_MIME,
                    confidence = CueConfidence.CONFIRMED_EXT,
                    referer = referer,
                    origin = origin,
                ),
                contentLengthBytes = contentLength,
            )
        }

        if (normalizedMime in MP4_MIMES && prefix.isNotEmpty()) {
            return VerifiedMediaCue(
                cue = cue.copy(
                    method = TaskMethod.DIRECT,
                    mimeHint = MP4_MIME,
                    confidence = CueConfidence.CONFIRMED_EXT,
                    referer = referer,
                    origin = origin,
                ),
                contentLengthBytes = contentLength,
            )
        }

        return null
    }

    private enum class HeaderDecision {
        CONFIRMED_HLS,
        CONFIRMED_MP4,
        NEED_BODY_PROBE,
        REJECT,
    }

    private fun classifyFromHeaders(statusCode: Int, rawContentType: String?): HeaderDecision = when (statusCode) {
        405, 501 -> HeaderDecision.NEED_BODY_PROBE
        200, 206 -> {
            val mime = normalizeMime(rawContentType)
            when {
                mime in HLS_MIMES -> HeaderDecision.CONFIRMED_HLS
                mime in MP4_MIMES -> HeaderDecision.CONFIRMED_MP4
                mime in REJECTED_MIMES || isRejectedMimePrefix(mime) -> HeaderDecision.REJECT
                else -> HeaderDecision.NEED_BODY_PROBE
            }
        }
        else -> HeaderDecision.REJECT
    }

    private fun resolveLength(response: ProbeHttpResponse): Long? =
        response.contentRangeTotalBytes?.takeIf { it > 0L }
            ?: response.contentLengthBytes?.takeIf { it > 0L }

    private fun normalizeMime(raw: String?): String =
        raw.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)

    private fun isRejectedMimePrefix(mime: String): Boolean =
        mime.startsWith("image/") ||
            mime.startsWith("font/") ||
            (mime.startsWith("audio/") && mime !in HLS_MIMES)

    private fun looksLikeTextDocument(bytes: ByteArray): Boolean {
        if (bytes.isEmpty()) return false
        var idx = 0
        while (idx < bytes.size && idx < 32 && (bytes[idx] == ' '.code.toByte() || bytes[idx] == '\t'.code.toByte() ||
                bytes[idx] == '\r'.code.toByte() || bytes[idx] == '\n'.code.toByte())) {
            idx++
        }
        if (idx >= bytes.size) return false
        val head = bytes.copyOfRange(idx, minOf(bytes.size, idx + 32)).toString(Charsets.US_ASCII).lowercase(Locale.ROOT)
        return head.startsWith("<!doctype") ||
            head.startsWith("<html") ||
            head.startsWith("<head") ||
            head.startsWith("<body") ||
            head.startsWith("<script") ||
            head.startsWith("<?xml") ||
            head.startsWith("{")
    }

    internal fun isExtM3uPrefix(bytes: ByteArray): Boolean {
        if (bytes.size < EXT_M3U_BYTES.size) return false
        for (i in EXT_M3U_BYTES.indices) {
            if (bytes[i] != EXT_M3U_BYTES[i]) return false
        }
        if (bytes.size == EXT_M3U_BYTES.size) return true
        val next = bytes[EXT_M3U_BYTES.size]
        return next == '\n'.code.toByte() ||
            (next == '\r'.code.toByte() && bytes.size > EXT_M3U_BYTES.size + 1 && bytes[EXT_M3U_BYTES.size + 1] == '\n'.code.toByte())
    }

    internal fun hasMasterPlaylistMarker(bytes: ByteArray): Boolean {
        val text = bytes.toString(Charsets.UTF_8)
        return text.contains("#EXT-X-STREAM-INF") || text.contains("#EXT-X-MEDIA:")
    }

    internal fun isIsoBmffFtypPrefix(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        if (bytes[4] != 'f'.code.toByte() || bytes[5] != 't'.code.toByte() ||
            bytes[6] != 'y'.code.toByte() || bytes[7] != 'p'.code.toByte()) return false
        val boxSize = ((bytes[0].toLong() and 0xFFL) shl 24) or
            ((bytes[1].toLong() and 0xFFL) shl 16) or
            ((bytes[2].toLong() and 0xFFL) shl 8) or
            (bytes[3].toLong() and 0xFFL)
        if (boxSize < 12L || boxSize > 1024L) return false
        // Reject raw QuickTime ('qt  ') while movAdmissionEnabled stays false.
        val isQuickTime = bytes[8] == 'q'.code.toByte() && bytes[9] == 't'.code.toByte() &&
            bytes[10] == ' '.code.toByte() && bytes[11] == ' '.code.toByte()
        return !isQuickTime
    }

    companion object {
        const val MAX_PROBES = 3
        const val PER_PROBE_TIMEOUT_MILLIS = 2_000L
        const val MAX_PROBE_BYTES = 4_096

        private const val HLS_MIME = "application/vnd.apple.mpegurl"
        private const val MP4_MIME = "video/mp4"
        private const val PROBE_ACCEPT = "application/vnd.apple.mpegurl, application/x-mpegurl, video/mp4, video/*;q=0.8, */*;q=0.5"
        private val EXT_M3U_BYTES = "#EXTM3U".toByteArray(Charsets.US_ASCII)

        private val HLS_MIMES = setOf(
            "application/vnd.apple.mpegurl",
            "application/x-mpegurl",
            "audio/mpegurl",
            "audio/x-mpegurl",
        )
        private val MP4_MIMES = setOf(
            "video/mp4",
            "application/mp4",
        )
        private val REJECTED_MIMES = setOf(
            "text/html",
            "application/xhtml+xml",
            "application/json",
            "text/javascript",
            "application/javascript",
            "text/css",
            "application/pdf",
            "application/dash+xml",
            "video/mp2t",
            "video/webm",
            "video/quicktime",
        )

        internal fun parseContentRangeTotal(header: String?): Long? {
            val trimmed = header?.trim() ?: return null
            val slash = trimmed.lastIndexOf('/')
            if (slash < 0 || slash == trimmed.lastIndex) return null
            val totalPart = trimmed.substring(slash + 1)
            return totalPart.toLongOrNull()?.takeIf { it > 0L }
        }
    }
}

internal class OkHttpProbeTransport : ProbeHttpTransport {
    override fun execute(
        method: String,
        uri: URI,
        headers: Map<String, String>,
        maxBodyBytes: Int,
        timeoutMillis: Int,
        cancellationToken: CancellationToken,
    ): ProbeHttpResponse {
        HttpsRequestPolicy.validate(uri)
        val clampedTimeout = timeoutMillis.coerceIn(1, MediaCueVerifier.PER_PROBE_TIMEOUT_MILLIS.toInt()).toLong()
        val client = baseProbeClient.newBuilder()
            .connectTimeout(clampedTimeout, TimeUnit.MILLISECONDS)
            .readTimeout(clampedTimeout, TimeUnit.MILLISECONDS)
            .writeTimeout(clampedTimeout, TimeUnit.MILLISECONDS)
            .callTimeout(clampedTimeout, TimeUnit.MILLISECONDS)
            .build()

        val reqBuilder = Request.Builder().url(uri.toURL())
        if (method == "HEAD") reqBuilder.head() else reqBuilder.get()
        headers.forEach { (name, value) ->
            if (!name.equals("Cookie", true) && !name.equals("Authorization", true)) {
                reqBuilder.header(name, value)
            }
        }
        val call: Call = client.newCall(reqBuilder.build())
        if (cancellationToken.isCancelled) {
            call.cancel()
            throw IOException("Cancelled")
        }
        val finished = AtomicBoolean(false)
        val cancelWatcher = Thread({
            while (!finished.get() && !call.isCanceled()) {
                if (cancellationToken.isCancelled) {
                    call.cancel()
                    return@Thread
                }
                try {
                    Thread.sleep(25)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "esv-cue-probe-cancel").apply { isDaemon = true; start() }

        try {
            call.execute().use { response ->
                val contentType = response.header("Content-Type")
                val contentLength = response.header("Content-Length")?.toLongOrNull()?.takeIf { it >= 0L }
                val contentRangeTotal = MediaCueVerifier.parseContentRangeTotal(response.header("Content-Range"))
                val prefix = if (method == "HEAD" || maxBodyBytes <= 0 || response.code !in setOf(200, 206)) {
                    ByteArray(0)
                } else {
                    val body = response.body
                    if (body == null) ByteArray(0) else {
                        val source = body.source()
                        val buf = Buffer()
                        while (buf.size < maxBodyBytes) {
                            if (cancellationToken.isCancelled) {
                                call.cancel()
                                throw IOException("Cancelled")
                            }
                            val read = source.read(buf, maxBodyBytes - buf.size)
                            if (read < 0) break
                        }
                        buf.readByteArray()
                    }
                }
                return ProbeHttpResponse(
                    statusCode = response.code,
                    contentType = contentType,
                    contentLengthBytes = contentLength,
                    contentRangeTotalBytes = contentRangeTotal,
                    bodyPrefix = prefix,
                )
            }
        } finally {
            finished.set(true)
            cancelWatcher.interrupt()
        }
    }

    companion object {
        private val baseProbeClient: OkHttpClient by lazy {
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
                .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> {
                        val answers = Dns.SYSTEM.lookup(hostname)
                        if (answers.isEmpty()) throw IOException("No public address")
                        answers.forEach(HttpsRequestPolicy::requirePublic)
                        return answers
                    }
                })
                .addNetworkInterceptor { chain ->
                    val peer = chain.connection()?.socket()?.inetAddress
                        ?: throw IOException("Missing peer address")
                    HttpsRequestPolicy.requirePublic(peer)
                    chain.proceed(chain.request())
                }
                .build()
        }
    }
}
