package com.easysavevideo.app.save

import com.easysavevideo.core.model.TaskMethod
import java.util.Locale

internal enum class FullscreenSaveStatus {
    SAVING,
    FAILED,
    UNSUPPORTED_USE_RECORD,
    WIFI_REQUIRED,
}

internal data class FullscreenSaveToast(
    val id: Long,
    val status: FullscreenSaveStatus,
)

internal data class SaveCompletionToast(
    val id: Long,
    val displayName: String,
    val format: String,
    val succeeded: Boolean,
)

internal object SaveCompletionToastPolicy {
    fun fullscreenUnavailableStatus(reason: PageSaveDetection.Reason): FullscreenSaveStatus = when (reason) {
        PageSaveDetection.Reason.UNSUPPORTED,
        PageSaveDetection.Reason.NO_MEDIA -> FullscreenSaveStatus.UNSUPPORTED_USE_RECORD
        else -> FullscreenSaveStatus.FAILED
    }

    private val KNOWN_EXTENSIONS = setOf(
        "mp4", "mkv", "webm", "mov", "m4v", "ts", "m3u8", "flv", "avi", "3gp", "mpd",
    )

    private val MIME_FORMAT_MAP = mapOf(
        "video/mp4" to "MP4",
        "video/quicktime" to "MOV",
        "video/webm" to "WEBM",
        "video/x-matroska" to "MKV",
        "video/mp2t" to "TS",
        "video/x-flv" to "FLV",
        "video/3gpp" to "3GP",
        "application/vnd.apple.mpegurl" to "M3U8",
        "application/x-mpegurl" to "M3U8",
        "application/dash+xml" to "MPD",
    )

    /** Resolves bounded display name (without duplicate format suffix) and uppercase video format. */
    fun resolveNameAndFormat(
        displayName: String?,
        mediaUrl: String?,
        mimeType: String?,
        method: TaskMethod,
        fallbackName: String,
    ): Pair<String, String> {
        val rawName = displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: urlFileName(mediaUrl)
            ?: fallbackName
        val extFromName = extractExtension(rawName)
        val extFromUrl = urlFileName(mediaUrl)?.let(::extractExtension)
        val extFromMime = mimeType?.lowercase(Locale.ROOT)?.substringBefore(';')?.trim()?.let(MIME_FORMAT_MAP::get)
        val resolvedFormat = when {
            extFromName != null -> extFromName.uppercase(Locale.ROOT)
            extFromMime != null -> extFromMime
            extFromUrl != null && method == TaskMethod.DIRECT -> extFromUrl.uppercase(Locale.ROOT)
            else -> "MP4"
        }
        val stripped = if (extFromName != null && rawName.length > extFromName.length + 1) {
            rawName.dropLast(extFromName.length + 1).trimEnd('.', ' ', '_', '-').ifEmpty { rawName }
        } else {
            rawName
        }
        val safeName = SaveTitleSanitizer.sanitizeDisplayTitle(stripped)?.take(48)
            ?: stripped.take(48).ifBlank { fallbackName }
        return safeName to resolvedFormat
    }

    private fun extractExtension(name: String): String? {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot >= name.lastIndex) return null
        val candidate = name.substring(dot + 1).lowercase(Locale.ROOT)
        return candidate.takeIf { it in KNOWN_EXTENSIONS }
    }

    private fun urlFileName(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        val pathOnly = rawUrl.substringBefore('#').substringBefore('?').substringBefore(';')
        val lastSlash = pathOnly.lastIndexOf('/')
        val tail = if (lastSlash >= 0) pathOnly.substring(lastSlash + 1) else pathOnly
        return tail.trim().takeIf { it.isNotEmpty() }
    }
}
