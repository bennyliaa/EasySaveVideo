package com.easysavevideo.verification.local

import com.easysavevideo.discovery.RawVideoResult
import com.easysavevideo.discovery.ValidationLevel
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.Locale
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/** B's static multi-tier parsing component. No network, scripts, downloaded rules or matching memory. */
class LocalHtmlEvidenceParser {
    data class PageEvidence(val raw: RawVideoResult, val sourceCandidate: String) {
        override fun toString() = "PageEvidence([redacted])"
    }

    fun parse(bytes: ByteArray, pageUrl: String): PageEvidence? {
        if (bytes.size !in 1..MAX_HTML_BYTES) return null
        if (safeUri(pageUrl) == null) return null
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) {
            return null
        }
        val document = Jsoup.parse(text, pageUrl)
        return parseDocument(document, pageUrl)
    }

    internal fun parseDocument(document: Document, pageUrl: String): PageEvidence? {
        val base = safeUri(pageUrl) ?: return null
        extractJsonLd(document, base, pageUrl)?.let { return it }
        extractMetaPlayer(document, base, pageUrl)?.let { return it }
        return extractDomVideo(document, base, pageUrl)
    }

    internal fun isStandaloneChallenge(document: Document): Boolean {
        val title = document.title().trim().lowercase(Locale.ROOT)
        if ("just a moment" in title || "attention required" in title) return true
        if (document.selectFirst("#challenge-form, #cf-challenge-running, .cf-challenge-running, #anubis_challenge") != null) {
            return true
        }
        val bodyText = document.body()?.text()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return bodyText.length < 2000 &&
            ("verify you are human" in bodyText || document.selectFirst(".cf-turnstile, #challenge-stage") != null)
    }

    private fun extractJsonLd(document: Document, base: URI, pageUrl: String): PageEvidence? {
        val scripts = document.select("script[type]")
        var inspected = 0
        for (script in scripts) {
            val mediaType = script.attr("type").substringBefore(';').trim().lowercase(Locale.ROOT)
            if (mediaType != "application/ld+json") continue
            if (++inspected > MAX_JSON_LD_BLOCKS) break
            val raw = script.data().trim()
            if (raw.isEmpty() || raw.length > LocalStrictJson.MAX_SCRIPT_CHARS) continue
            val root = LocalStrictJson.parseOrNull(raw) ?: continue
            val videoObj = findVideoObject(root, depth = 0) ?: continue
            val encodingFormat = (videoObj["encodingFormat"] as? LocalJson.Str)?.value?.trim()?.lowercase(Locale.ROOT)
            if (encodingFormat != null && encodingFormat.startsWith("audio/")) continue
            val rawContentUrls = stringOrStringList(videoObj["contentUrl"])
            if (rawContentUrls.isNotEmpty() && rawContentUrls.any(::isExplicitUnsafeUrl)) continue
            val contentUrl = firstSafeMediaUrl(rawContentUrls, base, requireVideoExt = false)
            val embedUrl = firstSafeMediaUrl(stringOrStringList(videoObj["embedUrl"]), base, requireVideoExt = false)
            val sourceCandidate = contentUrl ?: embedUrl ?: continue
            val meta = collectMeta(document)
            val title = cleanText((videoObj["name"] as? LocalJson.Str)?.value, MAX_TITLE_LEN)
                ?: extractTitle(document, meta)
            val description = cleanText((videoObj["description"] as? LocalJson.Str)?.value, MAX_DESC_LEN)
                ?: extractDescription(document, meta)
            val thumbnailUrl = extractJsonLdThumbnail(videoObj["thumbnailUrl"], base)
                ?: extractMetaThumbnail(meta, base)
            val durationMs = (videoObj["duration"] as? LocalJson.Str)?.value?.let(::parseIsoDurationMs)
                ?: extractMetaDurationMs(meta)
            val publishedAtEpochMillis = ((videoObj["uploadDate"] as? LocalJson.Str)?.value
                ?: (videoObj["datePublished"] as? LocalJson.Str)?.value)
                ?.let(::parseIsoDateTimeMillis)
            return PageEvidence(
                raw = RawVideoResult(
                    pageUrl = pageUrl,
                    videoConfirmed = true,
                    title = title,
                    thumbnailUrl = thumbnailUrl,
                    durationMs = durationMs,
                    description = description,
                    publishedAtEpochMillis = publishedAtEpochMillis,
                    validationLevel = ValidationLevel.STATIC_METADATA,
                    validationConfidence = CONFIDENCE_JSON_LD,
                ),
                sourceCandidate = sourceCandidate,
            )
        }
        return null
    }

    private fun findVideoObject(node: LocalJson, depth: Int): Map<String, LocalJson>? {
        if (depth > 6) return null
        return when (node) {
            is LocalJson.Arr -> {
                for (item in node.values.take(MAX_JSON_LD_ITEMS)) {
                    findVideoObject(item, depth + 1)?.let { return it }
                }
                null
            }
            is LocalJson.Obj -> {
                if (isVideoObjectType(node.fields["@type"])) return node.fields
                val graph = node.fields["@graph"]
                if (graph != null) {
                    findVideoObject(graph, depth + 1)?.let { return it }
                }
                null
            }
            else -> null
        }
    }

    private fun isVideoObjectType(typeNode: LocalJson?): Boolean = when (typeNode) {
        is LocalJson.Str -> matchesVideoObjectName(typeNode.value)
        is LocalJson.Arr -> typeNode.values.take(16).any { it is LocalJson.Str && matchesVideoObjectName(it.value) }
        else -> false
    }

    private fun matchesVideoObjectName(raw: String): Boolean {
        val normalized = raw.trim().lowercase(Locale.ROOT)
        return normalized == "videoobject" || normalized.endsWith("/videoobject") || normalized.endsWith(":videoobject")
    }

    private fun extractJsonLdThumbnail(node: LocalJson?, base: URI): String? = when (node) {
        is LocalJson.Str -> safeThumbnailUri(node.value, base)
        is LocalJson.Arr -> node.values.take(16).firstNotNullOfOrNull { extractJsonLdThumbnail(it, base) }
        is LocalJson.Obj -> {
            val url = (node.fields["url"] as? LocalJson.Str)?.value
                ?: (node.fields["contentUrl"] as? LocalJson.Str)?.value
            url?.let { safeThumbnailUri(it, base) }
        }
        else -> null
    }

    private fun extractMetaPlayer(document: Document, base: URI, pageUrl: String): PageEvidence? {
        val meta = collectMeta(document)
        val ogVideoType = meta["og:video:type"]?.firstOrNull()?.lowercase(Locale.ROOT)
        val streamType = meta["twitter:player:stream:content_type"]?.firstOrNull()?.lowercase(Locale.ROOT)
        if (ogVideoType != null && ogVideoType.startsWith("audio/")) return null

        val candidates = mutableListOf<String>()
        meta["og:video:secure_url"]?.let(candidates::addAll)
        meta["og:video:url"]?.let(candidates::addAll)
        meta["og:video"]?.let(candidates::addAll)
        meta["twitter:player"]?.let(candidates::addAll)
        val ogType = meta["og:type"]?.firstOrNull()?.lowercase(Locale.ROOT)
        if (ogType != null && ogType.startsWith("video") && streamType?.startsWith("audio/") != true) {
            meta["twitter:player:stream"]?.let(candidates::addAll)
        }
        val sourceCandidate = firstSafeMediaUrl(candidates, base, requireVideoExt = false) ?: return null
        val title = extractTitle(document, meta)
        val thumbnailUrl = extractMetaThumbnail(meta, base)
        val description = extractDescription(document, meta)
        val durationMs = extractMetaDurationMs(meta)
        val publishedAtEpochMillis = (meta["video:release_date"]?.firstOrNull()
            ?: meta["article:published_time"]?.firstOrNull())?.let(::parseIsoDateTimeMillis)
        return PageEvidence(
            raw = RawVideoResult(
                pageUrl = pageUrl,
                videoConfirmed = true,
                title = title,
                thumbnailUrl = thumbnailUrl,
                durationMs = durationMs,
                description = description,
                publishedAtEpochMillis = publishedAtEpochMillis,
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = CONFIDENCE_META_PLAYER,
            ),
            sourceCandidate = sourceCandidate,
        )
    }

    private fun extractDomVideo(document: Document, base: URI, pageUrl: String): PageEvidence? {
        val videos = document.select("video")
        if (videos.isEmpty()) return null
        var bestScore = Int.MIN_VALUE
        var bestVideo: Element? = null
        var bestSources: List<String> = emptyList()

        for (video in videos.take(MAX_VIDEOS)) {
            if (!isEligibleVideo(video)) continue
            val sources = extractVideoSources(video, base)
            if (sources.isEmpty()) continue
            val explicit = video.attr("data-esv-primary") == "true"
            val inMain = video.parents().any { it.tagName() == "main" }
            val hasControls = video.hasAttr("controls")
            val score = (if (explicit) 8 else 0) + (if (inMain) 4 else 0) + (if (hasControls) 2 else 0)
            if (score > bestScore) {
                bestScore = score
                bestVideo = video
                bestSources = sources
            }
        }
        val chosen = bestVideo ?: return null
        val meta = collectMeta(document)
        val title = extractTitle(document, meta)
        val thumbnailUrl = safeThumbnailUri(chosen.attr("poster"), base) ?: extractMetaThumbnail(meta, base)
        val durationMs = chosen.attr("data-duration-ms").trim().toLongOrNull()?.takeIf { it in 1L..MAX_DURATION_MS }
        val description = extractDescription(document, meta)
        return PageEvidence(
            raw = RawVideoResult(
                pageUrl = pageUrl,
                videoConfirmed = true,
                title = title,
                thumbnailUrl = thumbnailUrl,
                durationMs = durationMs,
                description = description,
                validationLevel = ValidationLevel.STATIC_DOM,
                validationConfidence = CONFIDENCE_DOM_VIDEO,
            ),
            sourceCandidate = bestSources.first(),
        )
    }

    private fun isEligibleVideo(video: Element): Boolean {
        val explicit = video.attr("data-esv-primary") == "true"
        if (video.attr("width").trim() == "0" || video.attr("height").trim() == "0") return false
        val chain = listOf(video) + video.parents()
        for (node in chain) {
            if (node.hasAttr("hidden") || node.attr("aria-hidden").equals("true", ignoreCase = true)) return false
            val style = node.attr("style").lowercase(Locale.ROOT).filterNot(Char::isWhitespace)
            if ("display:none" in style || "visibility:hidden" in style) return false
            val markers = (node.id() + " " + node.className()).lowercase(Locale.ROOT).split(nonAlnumRegex)
            if (markers.any(adTokens::contains)) return false
        }
        if (video.parents().any {
                it.tagName() in setOf("svg", "aside", "template", "noscript") ||
                    (!explicit && it.tagName() == "article")
            }) {
            return false
        }
        return true
    }

    private fun extractVideoSources(video: Element, base: URI): List<String> {
        val resolved = linkedSetOf<String>()
        val directSrc = video.attr("src").trim()
        if (directSrc.isNotEmpty() && !isExplicitUnsafeUrl(directSrc) && !hasAudioExtension(directSrc)) {
            resolveSafeUri(directSrc, base)?.let(resolved::add)
        }
        for (source in video.select("source").take(16)) {
            val type = source.attr("type").trim().lowercase(Locale.ROOT)
            if (isAudioOnlyType(type)) continue
            val src = source.attr("src").trim()
            if (src.isEmpty() || isExplicitUnsafeUrl(src)) continue
            if (!type.startsWith("video/") && hasAudioExtension(src)) continue
            resolveSafeUri(src, base)?.let(resolved::add)
        }
        return resolved.toList()
    }

    private fun isAudioOnlyType(type: String): Boolean {
        if (type.isEmpty()) return false
        val mime = type.substringBefore(';').trim()
        if (mime.startsWith("audio/")) return true
        val codecsMarker = "codecs="
        val idx = type.indexOf(codecsMarker)
        if (idx >= 0) {
            val codecStr = type.substring(idx + codecsMarker.length).substringBefore(';').trim(' ', '"', '\'')
            val codecs = codecStr.split(',').map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
            if (codecs.isNotEmpty() && codecs.none { c -> videoCodecs.any { c == it || c.startsWith("$it.") } }) {
                return true
            }
        }
        return false
    }

    private fun hasAudioExtension(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return audioExtensions.any(path::endsWith)
    }

    private fun collectMeta(document: Document): Map<String, List<String>> {
        val map = linkedMapOf<String, MutableList<String>>()
        for (el in document.select("meta").take(256)) {
            val content = el.attr("content").trim()
            if (content.isEmpty()) continue
            val prop = el.attr("property").trim().lowercase(Locale.ROOT)
            val name = el.attr("name").trim().lowercase(Locale.ROOT)
            if (prop.isNotEmpty()) map.getOrPut(prop) { mutableListOf() }.add(content)
            if (name.isNotEmpty() && name != prop) map.getOrPut(name) { mutableListOf() }.add(content)
        }
        return map
    }

    private fun extractTitle(document: Document, meta: Map<String, List<String>>): String? {
        meta["og:title"]?.firstNotNullOfOrNull { cleanText(it, MAX_TITLE_LEN) }?.let { return it }
        meta["twitter:title"]?.firstNotNullOfOrNull { cleanText(it, MAX_TITLE_LEN) }?.let { return it }
        document.selectFirst("main h1")?.text()?.let { cleanText(it, MAX_TITLE_LEN) }?.let { return it }
        document.selectFirst("h1")?.text()?.let { cleanText(it, MAX_TITLE_LEN) }?.let { return it }
        return cleanText(document.title(), MAX_TITLE_LEN)
    }

    private fun extractDescription(document: Document, meta: Map<String, List<String>>): String? {
        meta["description"]?.firstNotNullOfOrNull { cleanText(it, MAX_DESC_LEN) }?.let { return it }
        meta["og:description"]?.firstNotNullOfOrNull { cleanText(it, MAX_DESC_LEN) }?.let { return it }
        meta["twitter:description"]?.firstNotNullOfOrNull { cleanText(it, MAX_DESC_LEN) }?.let { return it }
        return null
    }

    private fun extractMetaThumbnail(meta: Map<String, List<String>>, base: URI): String? {
        val keys = listOf("og:image:secure_url", "og:image:url", "og:image", "twitter:image", "twitter:image:src")
        for (key in keys) {
            meta[key]?.forEach { raw -> safeThumbnailUri(raw, base)?.let { return it } }
        }
        return null
    }

    private fun extractMetaDurationMs(meta: Map<String, List<String>>): Long? {
        val raw = meta["video:duration"]?.firstOrNull() ?: meta["og:video:duration"]?.firstOrNull() ?: return null
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 16) return null
        val seconds = trimmed.toDoubleOrNull() ?: return null
        if (!seconds.isFinite() || seconds <= 0.0 || seconds > MAX_DURATION_MS / 1000.0) return null
        return (seconds * 1000.0).toLong().takeIf { it in 1L..MAX_DURATION_MS }
    }

    private fun stringOrStringList(node: LocalJson?): List<String> = when (node) {
        is LocalJson.Str -> listOf(node.value)
        is LocalJson.Arr -> node.values.take(16).mapNotNull { (it as? LocalJson.Str)?.value }
        else -> emptyList()
    }

    private fun firstSafeMediaUrl(candidates: List<String>, base: URI, requireVideoExt: Boolean): String? {
        for (raw in candidates) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || isExplicitUnsafeUrl(trimmed) || hasAudioExtension(trimmed)) continue
            if (requireVideoExt && trimmed.isBlank()) continue
            resolveSafeUri(trimmed, base)?.let { return it }
        }
        return null
    }

    private fun isExplicitUnsafeUrl(raw: String): Boolean {
        val lower = raw.trim().lowercase(Locale.ROOT)
        if (lower.startsWith("javascript:") || lower.startsWith("data:") || lower.startsWith("file:") ||
            lower.startsWith("content:") || lower.startsWith("blob:") || lower.startsWith("vbscript:")) {
            return true
        }
        return false
    }

    private fun resolveSafeUri(raw: String, base: URI): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 4096) return null
        val resolved = try { base.resolve(trimmed).toString() } catch (_: Exception) { return null }
        return if (safeUri(resolved) != null) resolved else null
    }

    private fun safeThumbnailUri(raw: String?, base: URI): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= 4096 } ?: return null
        if (isExplicitUnsafeUrl(trimmed)) return null
        val resolved = try { base.resolve(trimmed).toString() } catch (_: Exception) { return null }
        if (safeUri(resolved) == null) return null
        if (!isPageAddressCompatible(resolved)) return null
        return resolved
    }

    private fun isPageAddressCompatible(value: String): Boolean {
        if (value.length > 4096 || !isWellFormedUnicode(value)) return false
        if (value.any { it.isWhitespace() || it.code < 32 || it == '\\' }) return false
        val authority = value.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isBlank() || '@' in authority) return false
        val host = if (authority.startsWith('[')) authority.substringBefore(']') + "]" else authority.substringBefore(':')
        val port = authority.removePrefix(host)
        if (!(host.matches(hostNameRegex) || host.matches(ipv6HostRegex))) return false
        if (".." in host || host.startsWith('.') || host.endsWith('.')) return false
        if (port.isNotEmpty() && (!port.matches(portRegex) || port.drop(1).toIntOrNull()?.let { it in 1..65535 } != true)) return false
        return invalidPercentRegex.find(value) == null
    }

    private fun safeUri(text: String): URI? = try {
        if (text.length > 4096 || !isWellFormedUnicode(text) ||
            text.any { it.isISOControl() || it.isWhitespace() || it == '\\' }) null
        else URI(text).takeIf {
            it.scheme in setOf("https", "http") && !it.host.isNullOrBlank() &&
                it.rawUserInfo == null && it.rawFragment == null
        }
    } catch (_: Exception) {
        null
    }

    private fun cleanText(raw: String?, maxLength: Int): String? {
        if (raw == null || !isWellFormedUnicode(raw)) return null
        val out = StringBuilder()
        var space = false
        for (char in raw) {
            when {
                char.isWhitespace() || char.isISOControl() || Character.getType(char) == Character.FORMAT.toInt() -> space = true
                else -> {
                    if (space && out.isNotEmpty()) out.append(' ')
                    space = false
                    out.append(char)
                    if (out.length >= maxLength) break
                }
            }
        }
        return out.toString().take(maxLength).dropLastWhile { it.isHighSurrogate() }.trim().takeIf { it.isNotEmpty() }
    }

    private fun parseIsoDurationMs(raw: String): Long? {
        val text = raw.trim().uppercase(Locale.ROOT)
        if (text.length !in 3..32 || !text.startsWith('P')) return null
        var idx = 1
        var seenComponent = false
        var inTime = false
        var totalMs = 0.0
        while (idx < text.length) {
            if (text[idx] == 'T') {
                if (inTime) return null
                inTime = true
                idx++
                continue
            }
            val numStart = idx
            var sawDot = false
            while (idx < text.length && (text[idx] in '0'..'9' || text[idx] == '.')) {
                if (text[idx] == '.') {
                    if (sawDot) return null
                    sawDot = true
                }
                idx++
            }
            if (idx == numStart || idx >= text.length) return null
            val numStr = text.substring(numStart, idx)
            if (numStr == "." || numStr.startsWith('.') || numStr.endsWith('.')) return null
            val num = numStr.toDoubleOrNull() ?: return null
            if (!num.isFinite() || num < 0.0) return null
            val unit = text[idx++]
            if (sawDot && unit != 'S') return null
            seenComponent = true
            val unitMs = when {
                !inTime && unit == 'D' -> 86_400_000.0
                inTime && unit == 'H' -> 3_600_000.0
                inTime && unit == 'M' -> 60_000.0
                inTime && unit == 'S' -> 1_000.0
                else -> return null
            }
            totalMs += num * unitMs
            if (!totalMs.isFinite() || totalMs > MAX_DURATION_MS.toDouble()) return null
        }
        if (!seenComponent) return null
        return totalMs.toLong().takeIf { it in 1L..MAX_DURATION_MS }
    }

    private fun parseIsoDateTimeMillis(raw: String): Long? {
        val trimmed = raw.trim()
        if (trimmed.length !in 8..64 || !isWellFormedUnicode(trimmed) || trimmed.any { it.isISOControl() }) return null
        val instant = try {
            Instant.parse(trimmed)
        } catch (_: Exception) {
            try {
                OffsetDateTime.parse(trimmed).toInstant()
            } catch (_: Exception) {
                try {
                    val normalized = if (trimmed.length >= 19 && trimmed[10] == ' ') {
                        trimmed.substring(0, 10) + 'T' + trimmed.substring(11)
                    } else trimmed
                    LocalDateTime.parse(normalized).toInstant(ZoneOffset.UTC)
                } catch (_: Exception) {
                    try {
                        LocalDate.parse(trimmed).atStartOfDay(ZoneOffset.UTC).toInstant()
                    } catch (_: Exception) {
                        return null
                    }
                }
            }
        }
        return instant.toEpochMilli().takeIf { it >= 0L }
    }

    private fun isWellFormedUnicode(value: String): Boolean {
        var index = 0
        while (index < value.length) {
            val char = value[index++]
            if (char.isHighSurrogate()) {
                if (index == value.length || !value[index++].isLowSurrogate()) return false
            } else if (char.isLowSurrogate()) {
                return false
            }
        }
        return true
    }

    private companion object {
        const val MAX_HTML_BYTES = 524_288
        const val MAX_JSON_LD_BLOCKS = 16
        const val MAX_JSON_LD_ITEMS = 64
        const val MAX_VIDEOS = 64
        const val MAX_TITLE_LEN = 512
        const val MAX_DESC_LEN = 4096
        const val MAX_DURATION_MS = 365L * 86_400_000L
        const val CONFIDENCE_JSON_LD = 90
        const val CONFIDENCE_META_PLAYER = 85
        const val CONFIDENCE_DOM_VIDEO = 80

        val adTokens = setOf("ad", "ads", "advert", "advertisement", "sponsored")
        val videoCodecs = setOf("vp8", "vp9", "vp09", "av01", "av1", "h264", "avc1", "avc3", "hev1", "hvc1", "theora", "mpeg", "mp4v")
        val audioExtensions = setOf(".mp3", ".m4a", ".aac", ".wav", ".flac", ".oga", ".opus")
        val nonAlnumRegex = Regex("[^a-z0-9]+")
        val hostNameRegex = Regex("[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?")
        val ipv6HostRegex = Regex("\\[[0-9A-Fa-f:.]+\\]")
        val portRegex = Regex(":\\d{1,5}")
        val invalidPercentRegex = Regex("%(?![0-9A-Fa-f]{2})")
    }
}
