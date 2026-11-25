package com.easysavevideo.verification.local

import com.easysavevideo.discovery.RawVideoResult
import com.easysavevideo.discovery.ValidationLevel
import com.easysavevideo.discovery.VerificationOriginPolicy
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.Charset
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
        val text = decodeHtmlBytes(bytes, headerContentType = null)
        val document = Jsoup.parse(text, pageUrl)
        return parseDocument(document, pageUrl)
    }

    internal fun decodeHtmlBytes(bytes: ByteArray, responseCharset: Charset?): String {
        val charset = responseCharset ?: sniffMetaCharset(bytes) ?: Charsets.UTF_8
        return charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }

    internal fun decodeHtmlBytes(bytes: ByteArray, headerContentType: String?): String =
        decodeHtmlBytes(bytes, headerContentType?.let(::extractCharsetFromHeader))

    internal fun extractCharsetFromHeader(contentType: String): Charset? {
        val params = contentType.split(';')
        for (partRaw in params) {
            val part = partRaw.trim()
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            if (part.substring(0, eq).trim().equals("charset", ignoreCase = true)) {
                return supportedCharsetOrNull(part.substring(eq + 1))
            }
        }
        return null
    }

    internal fun parseDocument(document: Document, pageUrl: String): PageEvidence? {
        val base = safeUri(pageUrl) ?: return null
        val meta by lazy(LazyThreadSafetyMode.NONE) { collectMeta(document) }
        extractJsonLd(document, base, pageUrl, meta)?.let { return it }
        extractMetaPlayer(document, base, pageUrl, meta)?.let { return it }
        extractMicrodata(document, base, pageUrl, meta)?.let { return it }
        extractDomVideo(document, base, pageUrl, meta)?.let { return it }
        extractOembedOrIframe(document, base, pageUrl, meta)?.let { return it }
        return extractInlineConfig(document, base, pageUrl, meta)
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

    private fun sniffMetaCharset(bytes: ByteArray): Charset? {
        val prefixLen = minOf(bytes.size, MAX_CHARSET_SNIFF_BYTES)
        if (prefixLen == 0) return null
        val head = String(bytes, 0, prefixLen, Charsets.ISO_8859_1)
        var pos = 0
        var inspected = 0
        while (pos < head.length && inspected < MAX_META_SNIFF_TAGS) {
            val start = head.indexOf("<meta", pos, ignoreCase = true)
            if (start < 0) break
            val nextIdx = start + 5
            if (nextIdx < head.length && !head[nextIdx].isWhitespace() && head[nextIdx] != '>') {
                pos = nextIdx
                continue
            }
            inspected++
            val end = head.indexOf('>', start).takeIf { it > start && it - start <= MAX_META_TAG_CHARS }
            if (end == null) {
                pos = nextIdx
                continue
            }
            val attrs = parseSimpleHtmlAttributes(head.substring(nextIdx, end))
            attrs["charset"]?.let(::supportedCharsetOrNull)?.let { return it }
            val httpEquiv = attrs["http-equiv"]?.trim()?.lowercase(Locale.ROOT)
            val content = attrs["content"]
            if (httpEquiv == "content-type" && content != null) {
                extractCharsetFromHeader(content)?.let { return it }
            }
            pos = end + 1
        }
        return null
    }

    private fun parseSimpleHtmlAttributes(raw: String): Map<String, String> {
        val attrs = linkedMapOf<String, String>()
        var i = 0
        while (i < raw.length && attrs.size < 16) {
            while (i < raw.length && (raw[i].isWhitespace() || raw[i] == '/')) i++
            if (i >= raw.length) break
            val nameStart = i
            while (i < raw.length && !raw[i].isWhitespace() && raw[i] != '=' && raw[i] != '/') i++
            val name = raw.substring(nameStart, i).lowercase(Locale.ROOT)
            while (i < raw.length && raw[i].isWhitespace()) i++
            if (i >= raw.length || raw[i] != '=') {
                if (name.isNotEmpty()) attrs[name] = ""
                continue
            }
            i++
            while (i < raw.length && raw[i].isWhitespace()) i++
            if (i >= raw.length) break
            val value = when (val quote = raw[i]) {
                '"', '\'' -> {
                    i++
                    val valStart = i
                    while (i < raw.length && raw[i] != quote) i++
                    raw.substring(valStart, i).also { if (i < raw.length) i++ }
                }
                else -> {
                    val valStart = i
                    while (i < raw.length && !raw[i].isWhitespace()) i++
                    raw.substring(valStart, i)
                }
            }
            if (name.isNotEmpty()) attrs[name] = value
        }
        return attrs
    }

    private fun supportedCharsetOrNull(rawName: String): Charset? {
        val normalized = rawName.trim().trim('"', '\'', ';', ',').lowercase(Locale.ROOT)
        return when (normalized) {
            "utf-8", "utf8" -> Charsets.UTF_8
            "gb18030", "gbk", "gb2312", "gb_2312-80", "csgb2312", "x-gbk" -> gb18030Charset
            "iso-8859-1", "iso_8859-1", "iso8859-1", "latin1", "latin-1", "l1" -> Charsets.ISO_8859_1
            else -> null
        }
    }

    private fun extractJsonLd(
        document: Document,
        base: URI,
        pageUrl: String,
        meta: Map<String, List<String>>,
    ): PageEvidence? {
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

    private fun extractMetaPlayer(
        document: Document,
        base: URI,
        pageUrl: String,
        meta: Map<String, List<String>>,
    ): PageEvidence? {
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

    private fun extractMicrodata(
        document: Document,
        base: URI,
        pageUrl: String,
        meta: Map<String, List<String>>,
    ): PageEvidence? {
        val scopes = document.select("[itemscope][itemtype]")
        if (scopes.isEmpty()) return null
        var inspected = 0
        for (scope in scopes) {
            val itemTypes = scope.attr("itemtype").trim().lowercase(Locale.ROOT).split(whitespaceRegex)
            if (itemTypes.none { it.endsWith("://schema.org/videoobject") || it == "schema.org/videoobject" }) continue
            if (++inspected > MAX_MICRODATA_NODES) break
            if (!isEligibleElement(scope)) continue

            val contentUrls = mutableListOf<String>()
            val embedUrls = mutableListOf<String>()
            var encodingFormat: String? = null
            var name: String? = null
            var description: String? = null
            var thumbnail: String? = null
            var duration: String? = null
            var uploadDate: String? = null

            for (propEl in scope.select("[itemprop]").take(64)) {
                val ownerScope = propEl.parents().firstOrNull { it.hasAttr("itemscope") }
                if (ownerScope !== scope) continue
                val value = microdataPropValue(propEl) ?: continue
                for (propName in propEl.attr("itemprop").trim().lowercase(Locale.ROOT).split(whitespaceRegex)) {
                    when (propName) {
                        "contenturl" -> contentUrls += value
                        "embedurl" -> embedUrls += value
                        "encodingformat" -> if (encodingFormat == null) encodingFormat = value.lowercase(Locale.ROOT)
                        "name" -> if (name == null) name = cleanText(value, MAX_TITLE_LEN)
                        "description" -> if (description == null) description = cleanText(value, MAX_DESC_LEN)
                        "thumbnailurl", "thumbnail" -> if (thumbnail == null) thumbnail = safeThumbnailUri(value, base)
                        "duration" -> if (duration == null) duration = value
                        "uploaddate", "datepublished" -> if (uploadDate == null) uploadDate = value
                    }
                }
            }

            if (encodingFormat != null && encodingFormat.startsWith("audio/")) continue
            if (contentUrls.any(::isExplicitUnsafeUrl)) continue
            val contentCandidate = firstSafeNonAdMediaUrl(contentUrls, base)
            val embedCandidate = firstSafeNonAdMediaUrl(embedUrls, base)
            val sourceCandidate = contentCandidate ?: embedCandidate ?: continue
            return PageEvidence(
                raw = RawVideoResult(
                    pageUrl = pageUrl,
                    videoConfirmed = true,
                    title = name ?: extractTitle(document, meta),
                    thumbnailUrl = thumbnail ?: extractMetaThumbnail(meta, base),
                    durationMs = duration?.let(::parseIsoDurationMs) ?: extractMetaDurationMs(meta),
                    description = description ?: extractDescription(document, meta),
                    publishedAtEpochMillis = uploadDate?.let(::parseIsoDateTimeMillis),
                    validationLevel = ValidationLevel.STATIC_METADATA,
                    validationConfidence = CONFIDENCE_MICRODATA,
                ),
                sourceCandidate = sourceCandidate,
            )
        }
        return null
    }

    private fun microdataPropValue(el: Element): String? {
        val raw = when (el.tagName()) {
            "meta" -> el.attr("content")
            "audio", "embed", "iframe", "img", "source", "track", "video" -> el.attr("src")
            "a", "area", "link" -> el.attr("href")
            "object" -> el.attr("data")
            "data", "meter" -> el.attr("value").ifBlank { el.text() }
            "time" -> el.attr("datetime").ifBlank { el.text() }
            else -> el.text()
        }.trim()
        return raw.takeIf { it.isNotEmpty() }
    }

    private fun extractDomVideo(
        document: Document,
        base: URI,
        pageUrl: String,
        meta: Map<String, List<String>>,
    ): PageEvidence? {
        var bestScore = Int.MIN_VALUE
        var bestElement: Element? = null
        var bestSources: List<String> = emptyList()

        for (video in document.select("video").take(MAX_VIDEOS)) {
            if (!isEligibleElement(video)) continue
            val sources = extractVideoSources(video, base)
            if (sources.isEmpty()) continue
            val score = scoreDomMediaElement(video, base, isVideoTag = true)
            if (score > bestScore) {
                bestScore = score
                bestElement = video
                bestSources = sources
            }
        }

        if (bestElement == null) {
            val lazyContainers = document.select(LAZY_CONTAINER_SELECTOR)
            for (container in lazyContainers.take(MAX_VIDEOS)) {
                if (container.tagName() in nonPlayerContainerTags) continue
                if (!isEligibleElement(container)) continue
                val sources = extractLazyMediaAttributes(container, base, requireExtensionForDataSrc = true)
                if (sources.isEmpty()) continue
                val score = scoreDomMediaElement(container, base, isVideoTag = false)
                if (score > bestScore) {
                    bestScore = score
                    bestElement = container
                    bestSources = sources
                }
            }
        }

        val chosen = bestElement ?: return null
        val title = extractTitle(document, meta)
        val thumbnailUrl = safeThumbnailUri(chosen.attr("poster"), base)
            ?: safeThumbnailUri(chosen.attr("data-poster"), base)
            ?: extractMetaThumbnail(meta, base)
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

    private fun scoreDomMediaElement(element: Element, base: URI, isVideoTag: Boolean): Int {
        val explicit = element.attr("data-esv-primary") == "true"
        val inMain = element.parents().any { it.tagName() == "main" }
        val hasControls = element.hasAttr("controls")
        val notInArticle = element.parents().none { it.tagName() == "article" }
        val hasPoster = safeThumbnailUri(element.attr("poster"), base) != null
        return (if (explicit) 32 else 0) +
            (if (isVideoTag) 16 else 0) +
            (if (inMain) 8 else 0) +
            (if (hasControls) 4 else 0) +
            (if (notInArticle) 2 else 0) +
            (if (hasPoster) 1 else 0)
    }

    private fun isEligibleElement(element: Element): Boolean {
        val width = parsePixelDimension(element.attr("width"))
        val height = parsePixelDimension(element.attr("height"))
        if ((width != null && width <= 1) || (height != null && height <= 1)) return false
        val chain = listOf(element) + element.parents()
        for (node in chain) {
            if (node.hasAttr("hidden") || node.attr("aria-hidden").equals("true", ignoreCase = true)) return false
            val style = node.attr("style").lowercase(Locale.ROOT).filterNot(Char::isWhitespace)
            if ("display:none" in style || "visibility:hidden" in style) return false
            if (node === element && hasTinyStyleDimension(style)) return false
            val markers = (node.id() + " " + node.className()).lowercase(Locale.ROOT).split(nonAlnumRegex)
            if (markers.any(adTokens::contains)) return false
        }
        if (element.parents().any { it.tagName() in excludedParentTags }) {
            return false
        }
        return true
    }

    private fun parsePixelDimension(raw: String): Int? {
        val trimmed = raw.trim().lowercase(Locale.ROOT).removeSuffix("px").trim()
        if (trimmed.isEmpty() || trimmed.any { it !in '0'..'9' }) return null
        return trimmed.toIntOrNull()
    }

    private fun hasTinyStyleDimension(compactLowerStyle: String): Boolean {
        if (compactLowerStyle.isEmpty()) return false
        for (prop in listOf("width:", "height:")) {
            var idx = compactLowerStyle.indexOf(prop)
            while (idx >= 0) {
                val atBoundary = idx == 0 || compactLowerStyle[idx - 1] == ';'
                if (atBoundary) {
                    val valueStart = idx + prop.length
                    val valueEnd = compactLowerStyle.indexOf(';', valueStart).let { if (it < 0) compactLowerStyle.length else it }
                    val value = compactLowerStyle.substring(valueStart, valueEnd)
                    if (value == "0" || value == "0px" || value == "1px") return true
                }
                idx = compactLowerStyle.indexOf(prop, idx + prop.length)
            }
        }
        return false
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
            for (attrName in listOf("src", "data-src")) {
                val src = source.attr(attrName).trim()
                if (src.isEmpty() || isExplicitUnsafeUrl(src)) continue
                if (!type.startsWith("video/") && hasAudioExtension(src)) continue
                if (attrName == "data-src") {
                    resolvePublicHttpsMediaUri(src, base)?.let(resolved::add)
                } else {
                    resolveSafeUri(src, base)?.let(resolved::add)
                }
            }
        }
        resolved.addAll(extractLazyMediaAttributes(video, base, requireExtensionForDataSrc = false))
        return resolved.toList()
    }

    private fun extractLazyMediaAttributes(
        element: Element,
        base: URI,
        requireExtensionForDataSrc: Boolean,
    ): List<String> {
        val resolved = linkedSetOf<String>()
        for (attr in LAZY_MEDIA_ATTRS) {
            val raw = element.attr(attr).trim()
            if (raw.isEmpty()) continue
            val candidate = resolvePublicHttpsMediaUri(raw, base) ?: continue
            if (attr == "data-src" && requireExtensionForDataSrc && !hasVideoStreamExtensionOrQuery(candidate)) continue
            resolved.add(candidate)
        }
        return resolved.toList()
    }

    private fun resolvePublicHttpsMediaUri(raw: String, base: URI): String? {
        if (isExplicitUnsafeUrl(raw) || hasAudioExtension(raw)) return null
        val resolved = resolveSafeUri(raw, base) ?: return null
        if (VerificationOriginPolicy.origin(resolved) == null) return null
        if (isAdOrTrackerUrl(resolved) || hasNonVideoAssetExtension(resolved)) return null
        return resolved
    }

    private fun extractOembedOrIframe(
        document: Document,
        base: URI,
        pageUrl: String,
        meta: Map<String, List<String>>,
    ): PageEvidence? {
        for (link in document.select("link[rel][href]").take(64)) {
            val relTokens = link.attr("rel").trim().lowercase(Locale.ROOT).split(whitespaceRegex)
            if ("alternate" !in relTokens) continue
            val type = link.attr("type").substringBefore(';').trim().lowercase(Locale.ROOT)
            if (type !in oembedTypes) continue
            val href = link.attr("href").trim()
            if (href.isEmpty() || isExplicitUnsafeUrl(href)) continue
            val resolved = resolveSafeUri(href, base) ?: continue
            if (VerificationOriginPolicy.origin(resolved) == null || isAdOrTrackerUrl(resolved)) continue
            return PageEvidence(
                raw = RawVideoResult(
                    pageUrl = pageUrl,
                    videoConfirmed = true,
                    title = extractTitle(document, meta),
                    thumbnailUrl = extractMetaThumbnail(meta, base),
                    durationMs = extractMetaDurationMs(meta),
                    description = extractDescription(document, meta),
                    validationLevel = ValidationLevel.STATIC_METADATA,
                    validationConfidence = CONFIDENCE_EMBED,
                ),
                sourceCandidate = resolved,
            )
        }

        for (iframe in document.select("iframe[src]").take(32)) {
            if (!isEligibleElement(iframe)) continue
            val allowsFullscreen = iframe.hasAttr("allowfullscreen") ||
                "fullscreen" in iframe.attr("allow").lowercase(Locale.ROOT)
            if (!allowsFullscreen) continue
            val width = parsePixelDimension(iframe.attr("width"))
            val height = parsePixelDimension(iframe.attr("height"))
            if (width != null && height != null) {
                if (width < 120 || height < 90) continue
                if (width.toDouble() / height.toDouble() >= 4.0) continue
                if (height.toDouble() / width.toDouble() >= 3.0) continue
            }
            val rawSrc = iframe.attr("src").trim()
            if (rawSrc.isEmpty() || isExplicitUnsafeUrl(rawSrc) || hasAudioExtension(rawSrc)) continue
            val resolved = resolveSafeUri(rawSrc, base) ?: continue
            if (VerificationOriginPolicy.origin(resolved) == null) continue
            if (isAdOrTrackerUrl(resolved) || hasNonVideoAssetExtension(resolved)) continue
            if (!hasVideoEmbedSemantics(resolved)) continue
            return PageEvidence(
                raw = RawVideoResult(
                    pageUrl = pageUrl,
                    videoConfirmed = true,
                    title = cleanText(iframe.attr("title"), MAX_TITLE_LEN) ?: extractTitle(document, meta),
                    thumbnailUrl = extractMetaThumbnail(meta, base),
                    durationMs = extractMetaDurationMs(meta),
                    description = extractDescription(document, meta),
                    validationLevel = ValidationLevel.STATIC_METADATA,
                    validationConfidence = CONFIDENCE_EMBED,
                ),
                sourceCandidate = resolved,
            )
        }
        return null
    }

    private fun hasVideoEmbedSemantics(resolvedUrl: String): Boolean {
        val uri = safeUri(resolvedUrl) ?: return false
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        val path = uri.rawPath?.lowercase(Locale.ROOT).orEmpty()
        if (host.startsWith("player.") || host.startsWith("embed.") || host.startsWith("video.")) return true
        return "/embed" in path || "/player" in path || "/video" in path || "/watch" in path || "/v/" in path
    }

    private fun extractInlineConfig(
        document: Document,
        base: URI,
        pageUrl: String,
        meta: Map<String, List<String>>,
    ): PageEvidence? {
        var inspected = 0
        for (script in document.select("script")) {
            if (script.hasAttr("src")) continue
            val mediaType = script.attr("type").substringBefore(';').trim().lowercase(Locale.ROOT)
            if (mediaType.isNotEmpty() && mediaType !in inlineScriptTypes) continue
            if (++inspected > MAX_INLINE_SCRIPT_SCANS) break
            val raw = script.data()
            if (raw.isBlank()) continue
            val bounded = if (raw.length > LocalStrictJson.MAX_SCRIPT_CHARS) {
                raw.substring(0, LocalStrictJson.MAX_SCRIPT_CHARS)
            } else raw

            val ssrResult = extractSsrJsonEvidence(script, bounded, base)
            if (ssrResult != null) {
                return PageEvidence(
                    raw = RawVideoResult(
                        pageUrl = pageUrl,
                        videoConfirmed = true,
                        title = ssrResult.title ?: extractTitle(document, meta),
                        thumbnailUrl = ssrResult.thumbnailUrl ?: extractMetaThumbnail(meta, base),
                        durationMs = ssrResult.durationMs ?: extractMetaDurationMs(meta),
                        description = extractDescription(document, meta),
                        validationLevel = ValidationLevel.STATIC_METADATA,
                        validationConfidence = CONFIDENCE_INLINE_CONFIG,
                    ),
                    sourceCandidate = ssrResult.sourceUrl,
                )
            }

            val playerCandidate = scanInlinePlayerConfigUrl(bounded, base)
            if (playerCandidate != null) {
                return PageEvidence(
                    raw = RawVideoResult(
                        pageUrl = pageUrl,
                        videoConfirmed = true,
                        title = extractTitle(document, meta),
                        thumbnailUrl = extractMetaThumbnail(meta, base),
                        durationMs = extractMetaDurationMs(meta),
                        description = extractDescription(document, meta),
                        validationLevel = ValidationLevel.STATIC_METADATA,
                        validationConfidence = CONFIDENCE_INLINE_CONFIG,
                    ),
                    sourceCandidate = playerCandidate,
                )
            }
        }
        return null
    }

    private data class SsrMediaMatch(
        val sourceUrl: String,
        val title: String? = null,
        val thumbnailUrl: String? = null,
        val durationMs: Long? = null,
    )

    private fun extractSsrJsonEvidence(script: Element, bounded: String, base: URI): SsrMediaMatch? {
        val id = script.id()
        val trimmed = bounded.trim()
        if (id == "__NEXT_DATA__" && bounded.length == script.data().length && trimmed.startsWith("{")) {
            val root = LocalStrictJson.parseOrNull(trimmed) ?: return null
            return findMediaInJsonTree(root, base)
        }
        for (marker in listOf("__NEXT_DATA__", "__INITIAL_STATE__", "__NUXT__")) {
            val idx = bounded.indexOf(marker)
            if (idx < 0) continue
            val eqIdx = bounded.indexOf('=', idx + marker.length)
            if (eqIdx < 0 || eqIdx - idx > 64) continue
            val objStart = bounded.indexOf('{', eqIdx + 1)
            if (objStart < 0 || objStart - eqIdx > 32) continue
            val slice = sliceBalancedJsonObject(bounded, objStart) ?: continue
            val root = LocalStrictJson.parseOrNull(slice) ?: continue
            findMediaInJsonTree(root, base)?.let { return it }
        }
        return null
    }

    private fun sliceBalancedJsonObject(text: String, start: Int): String? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
            } else {
                when (c) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) return text.substring(start, i + 1)
                    }
                }
            }
        }
        return null
    }

    private fun findMediaInJsonTree(root: LocalJson, base: URI): SsrMediaMatch? {
        var visited = 0
        fun walk(node: LocalJson, depth: Int): SsrMediaMatch? {
            if (depth > 12 || ++visited > 4096) return null
            return when (node) {
                is LocalJson.Arr -> {
                    for (item in node.values.take(64)) {
                        walk(item, depth + 1)?.let { return it }
                    }
                    null
                }
                is LocalJson.Obj -> {
                    for ((key, value) in node.fields) {
                        val lowerKey = key.lowercase(Locale.ROOT)
                        if (value is LocalJson.Str && lowerKey in ssrVideoKeys) {
                            val candidate = validateInlineMediaUrl(value.value, base, requireMediaExt = lowerKey in genericUrlKeys)
                            if (candidate != null) {
                                val title = ((node.fields["title"] ?: node.fields["name"]) as? LocalJson.Str)
                                    ?.value?.let { cleanText(it, MAX_TITLE_LEN) }
                                val thumb = ((node.fields["thumbnailUrl"] ?: node.fields["poster"] ?: node.fields["cover"]) as? LocalJson.Str)
                                    ?.value?.let { safeThumbnailUri(it, base) }
                                val dur = (node.fields["duration"] as? LocalJson.Str)?.value?.let(::parseIsoDurationMs)
                                return SsrMediaMatch(candidate, title, thumb, dur)
                            }
                        }
                    }
                    for (value in node.fields.values) {
                        walk(value, depth + 1)?.let { return it }
                    }
                    null
                }
                else -> null
            }
        }
        return walk(root, 0)
    }

    /** Linear O(N) non-backtracking scanner for open-source player & SSR media URLs. */
    private fun scanInlinePlayerConfigUrl(script: String, base: URI): String? {
        val lower = script.lowercase(Locale.ROOT)
        if (playerConfigMarkers.none { it in lower }) return null

        var inspectedCandidates = 0
        var idx = 0
        while (idx < script.length && inspectedCandidates < MAX_URL_CANDIDATES_PER_SCRIPT) {
            val plainIdx = lower.indexOf("https://", idx)
            val escapedIdx = lower.indexOf("https:\\/\\/", idx)
            val matchIdx = when {
                plainIdx >= 0 && escapedIdx >= 0 -> minOf(plainIdx, escapedIdx)
                plainIdx >= 0 -> plainIdx
                else -> escapedIdx
            }
            if (matchIdx < 0) break
            inspectedCandidates++

            val quoteChar = if (matchIdx > 0 && script[matchIdx - 1] in setOf('"', '\'')) script[matchIdx - 1] else null
            var end = matchIdx + 8
            val maxEnd = minOf(script.length, matchIdx + 2048)
            while (end < maxEnd) {
                val c = script[end]
                if (quoteChar != null) {
                    if (c == quoteChar && script[end - 1] != '\\') break
                } else if (c.isWhitespace() || c in setOf(',', '}', ']', ')', '"', '\'')) {
                    break
                }
                end++
            }
            val rawUrl = script.substring(matchIdx, end).replace("\\/", "/")
            idx = maxOf(end, matchIdx + 8)

            val candidate = validateInlineMediaUrl(rawUrl, base, requireMediaExt = false) ?: continue
            val beforeWindow = lower.substring(maxOf(0, matchIdx - 64), matchIdx)
            val before = beforeWindow.substringAfterLast('{')
            val afterWindow = lower.substring(end, minOf(lower.length, end + 96))
            val after = afterWindow.substringBefore('}')
            val key = extractPrecedingKey(beforeWindow)
            if (key in rejectedInlineKeys) continue

            val hasMediaExt = hasVideoStreamExtensionOrQuery(candidate)
            val hasTypeHint = inlineStreamTypeHints.any { it in after || it in before }
            val hasGenericSourceKey = key in genericUrlKeys
            val hasUnambiguousVideoKey = key in unambiguousInlineVideoKeys
            if (hasMediaExt || hasUnambiguousVideoKey || (hasGenericSourceKey && hasTypeHint)) {
                return candidate
            }
        }
        return null
    }

    private fun extractPrecedingKey(beforeLower: String): String {
        var i = beforeLower.length - 1
        while (i >= 0 && (beforeLower[i].isWhitespace() || beforeLower[i] in setOf('"', '\''))) i--
        if (i < 0 || beforeLower[i] !in setOf(':', '=')) return ""
        i--
        while (i >= 0 && (beforeLower[i].isWhitespace() || beforeLower[i] in setOf('"', '\''))) i--
        val keyEnd = i + 1
        while (i >= 0 && (beforeLower[i].isLetterOrDigit() || beforeLower[i] == '_')) i--
        return if (keyEnd > i + 1) beforeLower.substring(i + 1, keyEnd) else ""
    }

    private fun validateInlineMediaUrl(raw: String, base: URI, requireMediaExt: Boolean): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 2048 || isExplicitUnsafeUrl(trimmed)) return null
        if ('\\' in trimmed || '<' in trimmed || '>' in trimmed || '{' in trimmed || '}' in trimmed) return null
        val resolved = resolveSafeUri(trimmed, base) ?: return null
        if (VerificationOriginPolicy.origin(resolved) == null) return null
        if (isAdOrTrackerUrl(resolved) || hasAudioExtension(resolved) || hasNonVideoAssetExtension(resolved)) return null
        if (requireMediaExt && !hasVideoStreamExtensionOrQuery(resolved)) return null
        return resolved
    }

    private fun hasVideoStreamExtensionOrQuery(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        val path = lower.substringBefore('?').substringBefore('#')
        if (videoStreamExtensions.any(path::endsWith)) return true
        val query = lower.substringAfter('?', "").substringBefore('#')
        return "format=hls" in query || "format=m3u8" in query || "format=mp4" in query ||
            "mime=video/" in query || "mime=application/vnd.apple.mpegurl" in query
    }

    private fun firstSafeNonAdMediaUrl(candidates: List<String>, base: URI): String? {
        for (raw in candidates) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || isExplicitUnsafeUrl(trimmed) || hasAudioExtension(trimmed)) continue
            val resolved = resolveSafeUri(trimmed, base) ?: continue
            if (!isAdOrTrackerUrl(resolved)) return resolved
        }
        return null
    }

    private fun isAdOrTrackerUrl(resolvedUrl: String): Boolean {
        val host = safeUri(resolvedUrl)?.host?.lowercase(Locale.ROOT) ?: return false
        return host.split('.').any(adHostTokens::contains)
    }

    private fun hasNonVideoAssetExtension(url: String): Boolean {
        val path = url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT)
        return nonVideoAssetExtensions.any(path::endsWith)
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
        const val MAX_CHARSET_SNIFF_BYTES = 2048
        const val MAX_META_SNIFF_TAGS = 32
        const val MAX_META_TAG_CHARS = 512
        const val MAX_JSON_LD_BLOCKS = 16
        const val MAX_JSON_LD_ITEMS = 64
        const val MAX_MICRODATA_NODES = 16
        const val MAX_VIDEOS = 64
        const val MAX_INLINE_SCRIPT_SCANS = 24
        const val MAX_URL_CANDIDATES_PER_SCRIPT = 64
        const val MAX_TITLE_LEN = 512
        const val MAX_DESC_LEN = 4096
        const val MAX_DURATION_MS = 365L * 86_400_000L
        const val CONFIDENCE_JSON_LD = 90
        const val CONFIDENCE_META_PLAYER = 85
        const val CONFIDENCE_MICRODATA = 82
        const val CONFIDENCE_DOM_VIDEO = 80
        const val CONFIDENCE_EMBED = 75
        const val CONFIDENCE_INLINE_CONFIG = 72

        const val LAZY_CONTAINER_SELECTOR =
            "[data-hls], [data-hls-url], [data-video-src], [data-video-url], [data-mp4], [data-stream], [data-src]"
        val LAZY_MEDIA_ATTRS = listOf(
            "data-hls", "data-hls-url", "data-mp4", "data-video-src", "data-video-url", "data-stream", "data-src",
        )
        val gb18030Charset: Charset? = try {
            Charset.forName("GB18030")
        } catch (_: Exception) {
            try { Charset.forName("GBK") } catch (_: Exception) { null }
        }

        val excludedParentTags = setOf("svg", "aside", "footer", "nav", "template", "noscript")
        val nonPlayerContainerTags = setOf("video", "source", "img", "picture", "script", "style", "link", "meta", "a", "svg")
        val oembedTypes = setOf("application/json+oembed", "text/xml+oembed")
        val inlineScriptTypes = setOf("application/json", "text/javascript", "application/javascript", "module")
        val ssrVideoKeys = setOf(
            "contenturl", "videourl", "hlsurl", "mp4url", "streamurl", "playurl", "mediaurl", "m3u8url", "file", "src", "url",
        )
        val genericUrlKeys = setOf("file", "src", "url")
        val unambiguousInlineVideoKeys = setOf(
            "hlsurl", "mp4url", "videourl", "contenturl", "streamurl", "playurl", "mediaurl", "m3u8url",
        )
        val rejectedInlineKeys = setOf("poster", "thumbnail", "thumbnailurl", "thumb", "image", "cover", "preload", "icon")
        val playerConfigMarkers = listOf(
            "jwplayer", "videojs", "dplayer", "plyr", "artplayer", "new hls", "hls.js",
            "__next_data__", "__initial_state__", "__nuxt__", "sources", "hlsurl", "mp4url", "videourl", "contenturl",
        )
        val inlineStreamTypeHints = listOf(
            "application/x-mpegurl", "application/vnd.apple.mpegurl", "video/mp4", "video/webm", "\"hls\"", "'hls'", "type:\"hls\"", "type:'hls'",
        )

        val adTokens = setOf("ad", "ads", "advert", "advertisement", "sponsored")
        val adHostTokens = setOf(
            "ad", "ads", "adserver", "adservice", "adsystem", "doubleclick",
            "googlesyndication", "googleadservices", "taboola", "outbrain", "moatads",
            "adnxs", "pubmatic", "criteo",
        )
        val videoCodecs = setOf("vp8", "vp9", "vp09", "av01", "av1", "h264", "avc1", "avc3", "hev1", "hvc1", "theora", "mpeg", "mp4v")
        val videoStreamExtensions = setOf(".m3u8", ".mp4", ".mov", ".webm", ".mpd")
        val audioExtensions = setOf(".mp3", ".m4a", ".aac", ".wav", ".flac", ".oga", ".opus")
        val nonVideoAssetExtensions = setOf(
            ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".ico",
            ".js", ".mjs", ".css", ".html", ".htm", ".xhtml", ".xml", ".json", ".txt",
            ".woff", ".woff2", ".ttf", ".otf", ".eot", ".pdf", ".zip",
        )
        val whitespaceRegex = Regex("\\s+")
        val nonAlnumRegex = Regex("[^a-z0-9]+")
        val hostNameRegex = Regex("[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?")
        val ipv6HostRegex = Regex("\\[[0-9A-Fa-f:.]+\\]")
        val portRegex = Regex(":\\d{1,5}")
        val invalidPercentRegex = Regex("%(?![0-9A-Fa-f]{2})")
    }
}
