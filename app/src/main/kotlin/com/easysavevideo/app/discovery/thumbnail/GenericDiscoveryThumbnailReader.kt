package com.easysavevideo.app.discovery.thumbnail

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import coil3.BitmapImage
import coil3.ImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.request.allowRgb565
import coil3.request.bitmapConfig
import coil3.size.Precision
import coil3.size.Scale
import com.easysavevideo.app.BuildConfig
import com.easysavevideo.commons.CommonsRetryAfter
import com.easysavevideo.commons.CommonsUrlPolicy
import com.easysavevideo.discovery.DiscoveryCancellation
import com.easysavevideo.discovery.VerificationOriginPolicy
import com.easysavevideo.discovery.thumbnail.DiscoveryThumbnailRead
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.IDN
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import okhttp3.Authenticator
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Pure JVM policy helpers for public discovery thumbnails (any public HTTPS host, zero ambient
 * state, bounded identity/gzip reads, and per-origin 429/503 cooldowns).
 */
internal object GenericThumbnailPolicy {
    const val MAX_URL_LENGTH = 4096
    const val MAX_IDENTITY_ENCODED = 4_194_304
    val mimeTypes = CommonsThumbnailPolicy.mimeTypes + setOf("image/jpg", "image/gif")
    private val FORBIDDEN_PATH_ENCODING = Regex("(?i)%(?:0[0-9a-f]|1[0-9a-f]|7f|2f|5c)")

    fun isWellFormedUnicode(value: String): Boolean {
        var i = 0
        while (i < value.length) {
            val ch = value[i++]
            if (ch.isHighSurrogate()) {
                if (i == value.length || !value[i++].isLowSurrogate()) return false
            } else if (ch.isLowSurrogate()) {
                return false
            }
        }
        return true
    }

    fun validatePublicHttpsUrl(value: String?): String? {
        if (value == null || value.length !in 1..MAX_URL_LENGTH || !isWellFormedUnicode(value)) return null
        if (value.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        if (VerificationOriginPolicy.origin(value) == null) return null
        val uri = try { URI(value) } catch (_: Exception) { return null }
        if (uri.scheme != "https" || uri.host.isNullOrEmpty() || uri.rawUserInfo != null ||
            uri.port != -1 || uri.rawFragment != null || uri.isOpaque) return null
        val asciiHost = try {
            IDN.toASCII(uri.host, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
        } catch (_: Exception) {
            return null
        }
        if (uri.host != asciiHost) return null
        val rawPath = uri.rawPath ?: return null
        if (rawPath.isEmpty() || !hasSafePath(uri)) return null
        return uri.toASCIIString().takeIf { it.length <= MAX_URL_LENGTH }
    }

    /** Rewrites known decommissioned public image CDN prefixes (e.g. legacy image.thepaper.cn -> imagecloud.thepaper.cn). */
    fun rewriteLegacyPublicCdnUrl(value: String): String = when {
        value.startsWith("https://image.thepaper.cn/depository/image/", ignoreCase = true) ->
            "https://imagecloud.thepaper.cn/thepaper/image/" + value.substring("https://image.thepaper.cn/depository/image/".length)
        value.startsWith("https://image.thepaper.cn/image/", ignoreCase = true) ->
            "https://imagecloud.thepaper.cn/thepaper/image/" + value.substring("https://image.thepaper.cn/image/".length)
        else -> value
    }

    /** Rejects dot-segments, backslashes, and encoded path delimiters in normalized HTTP URIs. */
    fun hasSafePath(uri: URI): Boolean {
        val rawPath = uri.rawPath ?: return false
        if (rawPath.contains('\\') || uri.normalize().rawPath != rawPath) return false
        val decodedPath = uri.path ?: return false
        if (decodedPath.split('/').any { it == "." || it == ".." || it.contains('\\') }) return false
        return !FORBIDDEN_PATH_ENCODING.containsMatchIn(rawPath)
    }

    fun hasSupportedImageMagic(bytes: ByteArray): Boolean = when {
        bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte() -> true
        bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte() -> true
        bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() &&
            bytes[11] == 'P'.code.toByte() -> true
        bytes.size >= 6 &&
            bytes[0] == 'G'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == '8'.code.toByte() &&
            (bytes[4] == '7'.code.toByte() || bytes[4] == '9'.code.toByte()) &&
            bytes[5] == 'a'.code.toByte() -> true
        else -> false
    }

    fun readResponseBytes(
        status: Int,
        priorResponsePresent: Boolean,
        requestUrlMatches: Boolean,
        contentTypeHeader: String?,
        contentEncodingHeaders: List<String>,
        contentLengthHeader: String?,
        bodyStream: InputStream?,
        cancelled: () -> Boolean,
    ): ByteArray {
        check(status == 200 && !priorResponsePresent && requestUrlMatches && !cancelled())
        val mime = contentTypeHeader?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
        val mimeMissingOrOctet = mime.isNullOrEmpty() ||
            mime == "application/octet-stream" ||
            mime == "binary/octet-stream"
        check(mime in mimeTypes || mimeMissingOrOctet)
        check(contentEncodingHeaders.size <= 1)
        val encoding = contentEncodingHeaders.singleOrNull()?.trim()?.lowercase(Locale.ROOT)
        val isGzip = when (encoding) {
            null, "", "identity" -> false
            "gzip" -> true
            else -> throw IllegalStateException("UNSUPPORTED_ENCODING")
        }
        val declared = contentLengthHeader?.let { raw ->
            check(raw.isNotEmpty() && raw.all { it in '0'..'9' })
            raw.toLongOrNull() ?: throw IllegalArgumentException("OVERFLOW_LENGTH")
        }
        val stream = checkNotNull(bodyStream)
        val bytes = if (isGzip) {
            readGzipBody(stream, declared, cancelled)
        } else {
            readIdentityBody(stream, declared, cancelled)
        }
        if (mimeMissingOrOctet) {
            check(hasSupportedImageMagic(bytes))
        }
        return bytes
    }

    private fun readIdentityBody(input: InputStream, declaredLength: Long?, cancelled: () -> Boolean): ByteArray {
        val cap = MAX_IDENTITY_ENCODED
        require(declaredLength == null || declaredLength in 0..cap.toLong())
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            check(!cancelled())
            val count = input.read(buffer, 0, minOf(buffer.size, cap - out.size() + 1))
            check(!cancelled())
            if (count < 0) break
            check(count > 0 && count <= cap - out.size())
            out.write(buffer, 0, count)
        }
        check(declaredLength == null || declaredLength == out.size().toLong())
        return out.toByteArray()
    }

    private fun readGzipBody(rawStream: InputStream, declaredLength: Long?, cancelled: () -> Boolean): ByteArray {
        val cap = CommonsThumbnailPolicy.MAX_ENCODED
        require(declaredLength == null || declaredLength in 0..cap.toLong())
        val wire = BoundedWireStream(rawStream, cap, cancelled)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        try {
            GZIPInputStream(wire, 8192).use { gzip ->
                while (true) {
                    check(!cancelled())
                    val allowance = minOf(buffer.size, cap - out.size() + 1)
                    val count = gzip.read(buffer, 0, allowance)
                    check(!cancelled())
                    if (count < 0) break
                    check(count > 0 && count <= cap - out.size())
                    out.write(buffer, 0, count)
                }
            }
            check(wire.read() < 0)
        } catch (badZip: ZipException) {
            throw IllegalStateException("INVALID_GZIP", badZip)
        } catch (eof: EOFException) {
            throw IllegalStateException("TRUNCATED_GZIP", eof)
        }
        check(declaredLength == null || declaredLength == wire.bytesRead.toLong())
        return out.toByteArray()
    }

    private class BoundedWireStream(
        private val delegate: InputStream,
        private val cap: Int,
        private val cancelled: () -> Boolean,
    ) : InputStream() {
        var bytesRead: Int = 0
            private set

        override fun read(): Int {
            check(!cancelled())
            if (bytesRead >= cap) {
                val probe = delegate.read()
                check(!cancelled())
                check(probe < 0)
                return -1
            }
            val value = delegate.read()
            check(!cancelled())
            if (value >= 0) bytesRead++
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            check(!cancelled())
            val allowance = minOf(len, cap - bytesRead + 1)
            val count = delegate.read(b, off, allowance)
            check(!cancelled())
            if (count < 0) return -1
            check(count > 0 && count <= cap - bytesRead)
            bytesRead += count
            return count
        }

        // Owned by outer OkHttp response.use {} close; do not double-close inside GZIPInputStream.
        override fun close() {}
    }
}

/** Bounded per-origin 429/503 cooldown registry surviving controller/page replacement. */
internal class OriginRetryCooldown(private val maxOrigins: Int = 64) {
    private val entries = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > maxOrigins
    }

    @Synchronized
    fun isCoolingDown(origin: String, nowMillis: Long): Boolean {
        val until = entries[origin] ?: return false
        if (nowMillis >= until) {
            entries.remove(origin)
            return false
        }
        return true
    }

    @Synchronized
    fun recordSlowdown(origin: String, retryAfterHeader: String?, nowMillis: Long) {
        val retryAt = CommonsRetryAfter.retryAt(retryAfterHeader, nowMillis)
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (nowMillis >= iterator.next().value) iterator.remove()
        }
        val previous = entries[origin] ?: 0L
        entries[origin] = maxOf(previous, retryAt)
    }
}

private object ValidatedPublicDnsCache {
    private const val TTL_MS = 5 * 60_000L
    private data class Entry(val addresses: List<InetAddress>, val expiresAtMs: Long)
    private val map = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    fun lookup(hostname: String, delegate: Dns): List<InetAddress> {
        val now = System.currentTimeMillis()
        map[hostname]?.takeIf { now < it.expiresAtMs }?.let { return it.addresses }
        val answers = delegate.lookup(hostname)
        if (answers.isEmpty() || answers.any { !CommonsUrlPolicy.isPublicAddress(it) }) {
            throw UnknownHostException("Non-public address rejected")
        }
        val sorted = answers.sortedBy { if (it.address.size == 4) 0 else 1 }
        if (map.size > 256) map.clear()
        map[hostname] = Entry(sorted, now + TTL_MS)
        return sorted
    }
}

internal fun anonymousPublicImageClient(dnsDelegate: Dns = Dns.SYSTEM): OkHttpClient = OkHttpClient.Builder()
    .cookieJar(CookieJar.NO_COOKIES)
    .authenticator(Authenticator.NONE)
    .proxyAuthenticator(Authenticator.NONE)
    .proxy(Proxy.NO_PROXY)
    .cache(null)
    .followRedirects(false)
    .followSslRedirects(false)
    .retryOnConnectionFailure(false)
    .dns(object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            if (VerificationOriginPolicy.origin("https://$hostname") == null) {
                throw UnknownHostException("Non-public hostname rejected")
            }
            if (dnsDelegate === Dns.SYSTEM) {
                return ValidatedPublicDnsCache.lookup(hostname, dnsDelegate)
            }
            val answers = dnsDelegate.lookup(hostname)
            if (answers.isEmpty() || answers.any { !CommonsUrlPolicy.isPublicAddress(it) }) {
                throw UnknownHostException("Non-public address rejected")
            }
            return answers.sortedBy { if (it.address.size == 4) 0 else 1 }
        }
    })
    .addNetworkInterceptor { chain ->
        val peer = chain.connection()?.socket()?.inetAddress
        if (peer == null || !CommonsUrlPolicy.isPublicAddress(peer)) {
            throw IOException("Non-public peer address rejected")
        }
        chain.proceed(chain.request())
    }
    .connectTimeout(5, TimeUnit.SECONDS)
    .readTimeout(8, TimeUnit.SECONDS)
    .callTimeout(8, TimeUnit.SECONDS)
    .build()

/** Process-scoped anonymous public thumbnail reader; zero cookies, redirects, disk cache, or logs. */
internal class GenericDiscoveryThumbnailReader(context: Context) {
    private val app = context.applicationContext
    private val http = anonymousPublicImageClient()
    private val loader = ImageLoader.Builder(app).memoryCache(null).diskCache(null).build()
    private val cooldowns = OriginRetryCooldown()

    fun read(url: String, cancellation: DiscoveryCancellation): DiscoveryThumbnailRead {
        val candidate = GenericThumbnailPolicy.rewriteLegacyPublicCdnUrl(url)
        val validated = GenericThumbnailPolicy.validatePublicHttpsUrl(candidate)
            ?: return DiscoveryThumbnailRead.Released(null)
        val origin = VerificationOriginPolicy.origin(validated)
            ?: return DiscoveryThumbnailRead.Released(null)
        if (cancellation.isCancelled || cooldowns.isCoolingDown(origin, System.currentTimeMillis())) {
            return DiscoveryThumbnailRead.Released(null)
        }
        val okRequest = Request.Builder().url(validated)
            .header("User-Agent", "EasySaveVideo/${BuildConfig.VERSION_NAME}")
            .header("Accept", "image/jpeg, image/png, image/webp")
            .header("Accept-Encoding", "gzip, identity")
            .build()
        val call = http.newCall(okRequest)
        val decoding = Job()
        val cancel = cancellation.onCancel { call.cancel(); decoding.cancel() }
        return try {
            if (cancellation.isCancelled) return DiscoveryThumbnailRead.Released(null)
            val bytes = call.execute().use { response ->
                if (response.code == 429 || response.code == 503) {
                    cooldowns.recordSlowdown(origin, response.header("Retry-After"), System.currentTimeMillis())
                }
                GenericThumbnailPolicy.readResponseBytes(
                    status = response.code,
                    priorResponsePresent = response.priorResponse != null,
                    requestUrlMatches = response.request.url == okRequest.url,
                    contentTypeHeader = response.header("Content-Type"),
                    contentEncodingHeaders = response.headers("Content-Encoding"),
                    contentLengthHeader = response.header("Content-Length"),
                    bodyStream = response.body?.byteStream(),
                    cancelled = { cancellation.isCancelled },
                )
            }
            check(!cancellation.isCancelled)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            check(CommonsThumbnailPolicy.sourceDimensions(bounds.outWidth, bounds.outHeight))
            check(!cancellation.isCancelled)
            val result = runBlocking(decoding) {
                loader.execute(ImageRequest.Builder(app).data(bytes)
                    .size(CommonsThumbnailPolicy.WIDTH, CommonsThumbnailPolicy.HEIGHT)
                    .scale(Scale.FIT).precision(Precision.EXACT)
                    .allowHardware(false).allowRgb565(false).bitmapConfig(Bitmap.Config.ARGB_8888).build())
            }
            val bitmap = ((result as? SuccessResult)?.image as? BitmapImage)?.bitmap
            if (cancellation.isCancelled || bitmap == null || !CommonsThumbnailPolicy.output(bitmap.width, bitmap.height,
                    bitmap.allocationByteCount.toLong(), bitmap.config != Bitmap.Config.HARDWARE))
                DiscoveryThumbnailRead.Released(null)
            else DiscoveryThumbnailRead.Released(AndroidDiscoveryThumbnailFrame(bitmap))
        } catch (_: Exception) {
            // Includes ordinary HTTP/TLS/decode/cancellation failure. Never log response or exception text.
            DiscoveryThumbnailRead.Released(null)
        } finally {
            cancel.cancel()
            decoding.cancel()
            runBlocking { decoding.join() }
        }
    }

    companion object {
        fun validatePublicHttpsUrl(value: String?): String? = GenericThumbnailPolicy.validatePublicHttpsUrl(value)
    }
}
