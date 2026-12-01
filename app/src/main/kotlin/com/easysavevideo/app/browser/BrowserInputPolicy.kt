package com.easysavevideo.app.browser

import com.easysavevideo.core.model.PageAddress
import java.net.IDN
import java.net.URI

/** Shared by address entry, WebView navigation and origin-bound system requests. */
object BrowserInputPolicy {
    private val BARE_HOST_PORT_REGEX = Regex(
        """^(localhost|(?:[a-zA-Z0-9-]+\.)+[a-zA-Z0-9-]+|\d{1,3}(?:\.\d{1,3}){3}):([1-9]\d{0,4})(?:[/?#].*)?$""",
    )
    private val LOCAL_HTTP_HOST_REGEX = Regex(
        """^(?:localhost|127\.(?:\d{1,3}\.){2}\d{1,3}|10\.(?:\d{1,3}\.){2}\d{1,3}|192\.168\.\d{1,3}\.\d{1,3}|172\.(?:1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3})$""",
        RegexOption.IGNORE_CASE,
    )

    fun address(input: String, allowBareHost: Boolean = false): PageAddress? {
        val trimmed = input.trim()
        if (trimmed.isEmpty() || trimmed.length > 8192 || trimmed.any { it.isWhitespace() || it.code < 32 } || '\\' in trimmed) {
            return null
        }
        val rawWithScheme = if (allowBareHost && !trimmed.contains("://")) {
            val colonIdx = trimmed.indexOf(':')
            val firstPathOrQueryIdx = trimmed.indexOfAny(charArrayOf('/', '?', '#'))
            when {
                colonIdx < 0 -> "https://$trimmed"
                firstPathOrQueryIdx in 1 until colonIdx -> "https://$trimmed"
                else -> {
                    val m = BARE_HOST_PORT_REGEX.matchEntire(trimmed)
                    if (m != null) {
                        val hostOnly = m.groupValues[1]
                        val scheme = if (LOCAL_HTTP_HOST_REGEX.matches(hostOnly)) "http" else "https"
                        "$scheme://$trimmed"
                    } else {
                        trimmed
                    }
                }
            }
        } else {
            trimmed
        }
        val candidate = normalizeIdnAuthorityIfNeeded(rawWithScheme) ?: return null
        return runCatching {
            require(candidate.length in 1..8192 && candidate.none { it.isWhitespace() || it.code < 32 } && '\\' !in candidate)
            val uri = URI(candidate)
            require(uri.scheme.equals("https", true) || uri.scheme.equals("http", true))
            require(uri.rawUserInfo == null && uri.host != null && uri.host.isNotBlank())
            require(uri.port in -1..65535 && uri.port != 0)
            PageAddress(candidate)
        }.getOrNull()
    }

    private fun normalizeIdnAuthorityIfNeeded(raw: String): String? {
        val schemeSep = raw.indexOf("://")
        if (schemeSep <= 0) return raw
        val authStart = schemeSep + 3
        val rest = raw.substring(authStart)
        val pathIdx = rest.indexOfAny(charArrayOf('/', '?', '#'))
        val authority = if (pathIdx >= 0) rest.substring(0, pathIdx) else rest
        val suffix = if (pathIdx >= 0) rest.substring(pathIdx) else ""
        if (authority.all { it.code < 128 }) return raw
        if ('@' in authority || '[' in authority || ']' in authority) return null
        val portSep = authority.lastIndexOf(':')
        val hostPart = if (portSep > 0) authority.substring(0, portSep) else authority
        val portPart = if (portSep > 0) authority.substring(portSep) else ""
        if ('.' !in hostPart) return null
        val asciiHost = runCatching { IDN.toASCII(hostPart, IDN.ALLOW_UNASSIGNED) }.getOrNull()
            ?.takeIf { it.isNotBlank() && '.' in it } ?: return null
        return raw.substring(0, authStart) + asciiHost + portPart + suffix
    }
    fun origin(input: String?): String? = input?.let { address(it) }?.let {
        val uri = URI(it.value)
        val scheme = uri.scheme.lowercase()
        val rawHost = uri.host.lowercase()
        val host = if (rawHost.contains(':')) rawHost else IDN.toASCII(rawHost)
        val port = uri.port.takeUnless { p -> p == -1 || (scheme == "https" && p == 443) || (scheme == "http" && p == 80) }
        "$scheme://$host${port?.let { p -> ":$p" } ?: ""}"
    }
    fun safeAcceptTypes(types: Array<String>): Array<String> = types.flatMap { it.split(',') }
        .map { it.trim().lowercase() }
        .filter { it.matches(Regex("[a-z0-9][a-z0-9!#&^_.+-]*/(?:\\*|[a-z0-9][a-z0-9!#&^_.+-]*)")) }
        .distinct().take(16).toTypedArray()
}
