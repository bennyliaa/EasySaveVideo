package com.easysavevideo.searxng

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

/** Shared bounded header inspection and identity/gzip body reader with zip-bomb protection. */
internal object SearxngResponseReader {
    private val headerNameRegex = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,128}")
    private val trackedHeaders = setOf("content-type", "content-length", "content-encoding", "retry-after")

    fun headers(response: SearxngHttpResponse): Map<String, String> {
        if (response.headers.size > 100) invalidResponse()
        var bytes = 0
        var fields = 0
        val result = linkedMapOf<String, String>()
        for ((name, values) in response.headers) {
            if (!name.matches(headerNameRegex) || values.size > 100) invalidResponse()
            for (value in values) {
                if (++fields > 100 || value.length > 32768) invalidResponse()
                bytes += name.length + value.toByteArray(Charsets.UTF_8).size
                if (bytes > 32768 || value.any { it != '\t' && it.code !in 32..126 }) invalidResponse()
            }
            val key = name.lowercase(Locale.ROOT)
            if (key in setOf("www-authenticate", "proxy-authenticate") ||
                key == "cf-mitigated" && values.any { it.equals("challenge", ignoreCase = true) }) {
                throw SearxngFailure(SearxngError.SERVICE_DENIED)
            }
            if (key in trackedHeaders) {
                if (key in result || values.size != 1) invalidResponse()
                result[key] = values.single()
            }
        }
        return result
    }

    fun readBody(
        response: SearxngHttpResponse,
        headers: Map<String, String>,
        expectedContentType: String,
        maximum: Long,
        check: () -> Unit,
    ): ByteArray {
        val type = headers["content-type"]?.lowercase(Locale.ROOT)?.split(';')?.map { it.trim() }
        if (type?.firstOrNull() != expectedContentType ||
            type.drop(1).any { it !in setOf("charset=utf-8", "charset=\"utf-8\"") }) {
            invalidResponse()
        }
        val encoding = headers["content-encoding"]?.trim()?.lowercase(Locale.ROOT)
        if (encoding != null && encoding != "identity" && encoding != "gzip") invalidResponse()
        val declared = headers["content-length"]?.let { value ->
            if (value.isEmpty() || value.any { it !in '0'..'9' }) invalidResponse()
            value.toLongOrNull() ?: throw SearxngFailure(SearxngError.RESPONSE_TOO_LARGE)
        }
        if (declared != null && declared > maximum) throw SearxngFailure(SearxngError.RESPONSE_TOO_LARGE)
        return if (encoding == "gzip") {
            readGzip(response.body, declared, maximum, check)
        } else {
            readIdentity(response.body, declared, maximum, check)
        }
    }

    private fun readIdentity(stream: InputStream, declared: Long?, maximum: Long, check: () -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            check()
            val allowance = minOf(buffer.size.toLong(), maximum - bytes.size() + 1).toInt()
            val count = stream.read(buffer, 0, allowance)
            check()
            if (count < 0) break
            if (count == 0 || count > allowance) invalidResponse()
            if (bytes.size().toLong() + count > maximum) throw SearxngFailure(SearxngError.RESPONSE_TOO_LARGE)
            bytes.write(buffer, 0, count)
        }
        if (declared != null && declared != bytes.size().toLong()) invalidResponse()
        return bytes.toByteArray()
    }

    private fun readGzip(rawStream: InputStream, declared: Long?, maximum: Long, check: () -> Unit): ByteArray {
        val wire = BoundedWireInputStream(rawStream, maximum, check)
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        try {
            GZIPInputStream(wire, 8192).use { gzip ->
                while (true) {
                    check()
                    val allowance = minOf(buffer.size.toLong(), maximum - out.size() + 1).toInt()
                    val count = gzip.read(buffer, 0, allowance)
                    check()
                    if (count < 0) break
                    if (count == 0 || count > allowance) invalidResponse()
                    if (out.size().toLong() + count > maximum) throw SearxngFailure(SearxngError.RESPONSE_TOO_LARGE)
                    out.write(buffer, 0, count)
                }
            }
            // Confirm no unconsumed trailing bytes sit past the gzip stream before checking Content-Length.
            if (wire.read() >= 0) invalidResponse()
        } catch (failure: SearxngFailure) {
            throw failure
        } catch (badZip: ZipException) {
            check()
            invalidResponse()
        } catch (eof: EOFException) {
            check()
            invalidResponse()
        }
        if (declared != null && declared != wire.bytesRead) invalidResponse()
        return out.toByteArray()
    }

    private class BoundedWireInputStream(
        private val delegate: InputStream,
        private val maximum: Long,
        private val check: () -> Unit,
    ) : InputStream() {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            check()
            if (bytesRead >= maximum) {
                val probe = delegate.read()
                check()
                if (probe >= 0) throw SearxngFailure(SearxngError.RESPONSE_TOO_LARGE)
                return -1
            }
            val value = delegate.read()
            check()
            if (value >= 0) bytesRead++
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            check()
            val allowance = minOf(len.toLong(), maximum - bytesRead + 1).toInt()
            val count = delegate.read(b, off, allowance)
            check()
            if (count < 0) return -1
            if (count == 0 || count > allowance) invalidResponse()
            if (bytesRead + count > maximum) throw SearxngFailure(SearxngError.RESPONSE_TOO_LARGE)
            bytesRead += count
            return count
        }

        // Response body closure runs on the provider's cleanup thread so stalled socket closes never block workers.
        override fun close() {}
    }
}
