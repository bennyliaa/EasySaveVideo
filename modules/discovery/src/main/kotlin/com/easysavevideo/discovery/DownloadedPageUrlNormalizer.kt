package com.easysavevideo.discovery

import java.net.URI
import java.util.Locale

/** Canonical HTTP/HTTPS page URL normalizer for duplicate-download filtering across discovery and save storage. */
object DownloadedPageUrlNormalizer {
    private const val MAX_URL_LENGTH = 2048

    fun normalize(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.length > MAX_URL_LENGTH || trimmed.any { it.isISOControl() }) return null
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return null
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)?.takeIf { it == "http" || it == "https" } ?: return null
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.')?.takeIf { it.isNotEmpty() } ?: return null
        val portPart = when {
            uri.port <= 0 -> ""
            scheme == "http" && uri.port == 80 -> ""
            scheme == "https" && uri.port == 443 -> ""
            else -> ":${uri.port}"
        }
        val rawPath = uri.rawPath.orEmpty()
        val path = when {
            rawPath.isEmpty() -> "/"
            rawPath.length > 1 -> rawPath.trimEnd('/').ifEmpty { "/" }
            else -> "/"
        }
        val query = uri.rawQuery?.let { "?$it" } ?: ""
        return "$scheme://$host$portPart$path$query"
    }

    fun matches(candidateUrl: String?, normalizedDownloadedUrls: Set<String>): Boolean {
        if (normalizedDownloadedUrls.isEmpty()) return false
        val normalized = normalize(candidateUrl) ?: return false
        return normalized in normalizedDownloadedUrls
    }
}
