package com.easysavevideo.app.diagnostics

/**
 * Redacts user-entered URLs, search keywords, task names, local storage paths,
 * and media filenames before diagnostic messages reach log sinks.
 */
internal object SensitiveLogSanitizer {
    private val httpUrlPattern = Regex("""https?://[^\s"'<>]+""")
    private val localUriPattern = Regex("""(?:file|content)://[^\s"'<>]+""")
    private val sensitiveFieldPattern = Regex(
        """(?i)\b(url|site|host|query|keyword|q|search|task|taskId|file|filename|title|name|path)\s*([:=])\s*([^\s,;)\]}]+)"""
    )
    private val storagePathPattern = Regex("""/(?:storage|sdcard|data/user|data/data|Android/data)/[^\s"'<>]+""")
    private val mediaFilePattern = Regex("""(?i)[^\s/"'<>]+\.(?:mp4|m3u8|ts|mkv|webm|mov|avi|flv|m4s|mp3|m4a)\b""")

    fun redact(raw: String): String {
        if (raw.isEmpty()) return raw
        var sanitized = httpUrlPattern.replace(raw, "<url>")
        sanitized = localUriPattern.replace(sanitized, "<uri>")
        sanitized = sensitiveFieldPattern.replace(sanitized, "$1$2<redacted>")
        sanitized = storagePathPattern.replace(sanitized, "<path>")
        sanitized = mediaFilePattern.replace(sanitized, "<media>")
        return sanitized
    }
}
