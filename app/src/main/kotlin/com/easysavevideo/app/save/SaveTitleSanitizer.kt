package com.easysavevideo.app.save

import com.easysavevideo.library.LibraryNames
import java.text.Normalizer

internal object SaveTitleSanitizer {
    private const val MAX_TITLE_UTF8_BYTES = 180
    private const val MAX_EXPORT_FILE_BYTES = 120
    private val INVALID_FILENAME_CHARS = Regex("[/\\\\:*?\"<>|\\u0000-\\u001F\\u007F]")
    private val MULTI_SPACE = Regex("\\s+")

    fun sanitizeDisplayTitle(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var text = Normalizer.normalize(raw, Normalizer.Form.NFC)
        text = INVALID_FILENAME_CHARS.replace(text, " ")
        text = MULTI_SPACE.replace(text, " ").trim().trimStart('.').trimEnd('.', ' ')
        if (text.isBlank() || text == "." || text == "..") return null
        if (text.endsWith(".mp4", ignoreCase = true) && text.length > 4) {
            text = text.dropLast(4).trimEnd('.', ' ')
        }
        if (text.isBlank() || text == "." || text == "..") return null
        text = clampUtf8Bytes(text, MAX_TITLE_UTF8_BYTES).trimEnd('.', ' ')
        if (text.isBlank() || text == "." || text == "..") return null
        return try {
            LibraryNames.validate(text)
        } catch (_: Exception) {
            null
        }
    }

    fun formatTaskFileName(title: String?): String? {
        val clean = sanitizeDisplayTitle(title) ?: return null
        return "$clean.mp4"
    }

    fun sanitizeExportFileName(title: String?, fallback: String): String {
        val clean = sanitizeDisplayTitle(title) ?: return fallback
        val clamped = clampUtf8Bytes(clean, MAX_EXPORT_FILE_BYTES - 4).trimEnd('.', ' ')
        return if (clamped.isBlank() || clamped == "." || clamped == "..") fallback else "$clamped.mp4"
    }

    fun numberedTitle(base: String, suffix: String, maxBytes: Int = 255): String? {
        val maxBaseBytes = (maxBytes - suffix.toByteArray(Charsets.UTF_8).size).coerceAtLeast(1)
        val prefix = clampUtf8Bytes(base, maxBaseBytes).trimEnd()
        val candidate = "$prefix$suffix".trim()
        return try {
            LibraryNames.validate(candidate)
        } catch (_: Exception) {
            null
        }
    }

    private fun clampUtf8Bytes(text: String, maxBytes: Int): String {
        if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
        val sb = StringBuilder(text.length)
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val ch = String(Character.toChars(cp))
            val len = ch.toByteArray(Charsets.UTF_8).size
            if (bytes + len > maxBytes) break
            sb.append(ch)
            bytes += len
            i += Character.charCount(cp)
        }
        return sb.toString().trim()
    }
}
