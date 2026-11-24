package com.easysavevideo.app.discovery

import java.net.URLEncoder

/** Pure policy constructing an explicit browser web-search fallback URL without automatic requests. */
object DiscoveryWebFallbackPolicy {
    private const val MAX_QUERY_LENGTH = 512

    fun searchUrl(query: String): String? {
        val trimmed = query.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_QUERY_LENGTH) return null
        if (trimmed.any { it.isISOControl() } || !DiscoveryPresentationPolicy.validQuery(trimmed)) return null
        val encoded = URLEncoder.encode(trimmed, Charsets.UTF_8.name())
        return "https://duckduckgo.com/?q=$encoded&ia=videos"
    }
}
