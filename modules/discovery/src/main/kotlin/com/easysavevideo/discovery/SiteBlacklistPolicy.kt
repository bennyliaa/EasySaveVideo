package com.easysavevideo.discovery

import java.net.IDN
import java.net.URI
import java.util.Locale

/** Domain-level host normalization and suffix matching for user-controlled site blacklists. */
object SiteBlacklistPolicy {
    const val MAX_DOMAINS: Int = 500

    private val HOST_LABEL_REGEX = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
    private val IPV6_BRACKETED_REGEX = Regex("\\[[0-9a-f:.]{2,64}\\]")
    private val NON_HTTP_SCHEME_PREFIXES = listOf(
        "javascript:", "data:", "file:", "blob:", "about:", "mailto:", "vbscript:", "content:", "tel:", "intent:",
    )

    /**
     * Extracts and normalizes a domain/host from a URL or bare host:
     * - Lowercases via Locale.ROOT and converts IDN to ASCII punycode
     * - Strips only a single leading `www.` when at least one dot remains
     * - Preserves full domain depth (e.g. `vids.stary.pc.pl`) without collapsing to a public suffix
     * - Rejects empty, malformed, credential-bearing, non-HTTP(S), or single-label TLD inputs
     */
    fun normalizeHost(rawUrlOrHost: String): String? {
        val trimmed = rawUrlOrHost.trim()
        if (trimmed.isEmpty() || trimmed.length > 4096 || !isWellFormedUnicode(trimmed)) return null
        if (trimmed.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null

        val candidateUriText = when {
            "://" in trimmed -> {
                val scheme = trimmed.substringBefore("://").lowercase(Locale.ROOT)
                if (scheme != "http" && scheme != "https") return null
                trimmed
            }
            trimmed.startsWith("//") -> "https:$trimmed"
            else -> {
                val lower = trimmed.lowercase(Locale.ROOT)
                if (NON_HTTP_SCHEME_PREFIXES.any { lower.startsWith(it) }) return null
                if ('@' in trimmed) return null
                "https://$trimmed"
            }
        }

        val uri = try {
            URI(candidateUriText)
        } catch (_: Exception) {
            return null
        }
        if (uri.rawUserInfo != null) return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        val rawHost = uri.host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT) ?: return null
        if (rawHost.isEmpty() || rawHost.length > 253 || rawHost.startsWith('.') || ".." in rawHost) return null

        if (rawHost.startsWith("[") || rawHost.endsWith("]")) {
            return rawHost.takeIf { IPV6_BRACKETED_REGEX.matches(it) && ':' in it }
        }

        val ascii = try {
            IDN.toASCII(rawHost, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT).trimEnd('.')
        } catch (_: Exception) {
            return null
        }
        if (ascii.isEmpty() || ascii.length > 253 || ascii.startsWith('.') || ".." in ascii) return null
        val labels = ascii.split('.')
        if (labels.any { !HOST_LABEL_REGEX.matches(it) }) return null

        val normalized = if (ascii.startsWith("www.") && ascii.indexOf('.', startIndex = 4) > 0) {
            ascii.removePrefix("www.")
        } else {
            ascii
        }
        return normalized.takeIf { '.' in it || it == "localhost" }
    }

    /** Returns true if [rawUrlOrHost]'s normalized host matches or is a subdomain of any entry in [blockedDomains]. */
    fun isBlocked(rawUrlOrHost: String, blockedDomains: Set<String>): Boolean {
        if (blockedDomains.isEmpty()) return false
        val host = normalizeHost(rawUrlOrHost) ?: return false
        return blockedDomains.any { rawEntry ->
            val domain = if (isFastNormalizedHost(rawEntry)) rawEntry else normalizeHost(rawEntry) ?: return@any false
            host == domain || host.endsWith(".$domain")
        }
    }

    private fun isFastNormalizedHost(value: String): Boolean {
        if (value.isEmpty() || value.length > 253 || value.startsWith("www.")) return false
        if (value != "localhost" && '.' !in value) return false
        if (value.startsWith('.') || value.endsWith('.') || ".." in value) return false
        return value.all { ch -> ch in 'a'..'z' || ch in '0'..'9' || ch == '.' || ch == '-' }
    }

    private fun isWellFormedUnicode(value: String): Boolean {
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
}
