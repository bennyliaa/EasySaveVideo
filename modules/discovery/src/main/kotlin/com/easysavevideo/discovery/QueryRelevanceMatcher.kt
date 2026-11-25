package com.easysavevideo.discovery

import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.text.Normalizer
import java.util.Locale

data class QueryTerms(
    val normQuery: String,
    val wordTokens: List<String>,
    val cjkPhrases: List<String>,
    val cjkBigrams: List<String>,
    val cjkUnigrams: List<String>,
)

/** Shared NFKC + CJK bigram/unigram + whole-word query relevance matcher across all discovery stages. */
object QueryRelevanceMatcher {
    private val WHITESPACE_REGEX = Regex("\\s+")
    private val SLUG_SEPARATOR_REGEX = Regex("[/_\\-.+]+")
    private val COMPACT_STRIP_REGEX = Regex("[^\\p{L}\\p{Nd}]")
    private val TRAILING_MEDIA_OR_PAGE_EXT_REGEX = Regex(
        "\\.(?:html?|php|aspx?|jsp|mp4|m3u8|webm|mov)$",
        RegexOption.IGNORE_CASE,
    )

    fun parseQueryTerms(query: String): QueryTerms? {
        val norm = normalizeText(query)
        if (norm.isEmpty()) return null
        val words = linkedSetOf<String>()
        val cjkPhrases = linkedSetOf<String>()
        val cjkBigrams = linkedSetOf<String>()
        val cjkUnigrams = linkedSetOf<String>()
        var i = 0
        while (i < norm.length) {
            val cp = norm.codePointAt(i)
            val charCount = Character.charCount(cp)
            if (isCjkCodePoint(cp)) {
                val start = i
                i += charCount
                while (i < norm.length) {
                    val next = norm.codePointAt(i)
                    if (!isCjkCodePoint(next)) break
                    i += Character.charCount(next)
                }
                val run = norm.substring(start, i)
                val chars = run.codePointCount(0, run.length)
                if (chars >= 2 && cjkPhrases.size < 12) cjkPhrases += run
                var pos = 0
                var prevChar: String? = null
                while (pos < run.length) {
                    val nextCount = Character.charCount(run.codePointAt(pos))
                    val cur = run.substring(pos, pos + nextCount)
                    if (cjkUnigrams.size < 24) cjkUnigrams += cur
                    if (prevChar != null && cjkBigrams.size < 32) cjkBigrams += prevChar + cur
                    prevChar = cur
                    pos += nextCount
                }
            } else if (Character.isLetterOrDigit(cp)) {
                val start = i
                i += charCount
                while (i < norm.length) {
                    val next = norm.codePointAt(i)
                    if (isCjkCodePoint(next) || !Character.isLetterOrDigit(next)) break
                    i += Character.charCount(next)
                }
                if (words.size < 24) words += norm.substring(start, i)
            } else {
                i += charCount
            }
        }
        if (words.isEmpty() && cjkUnigrams.isEmpty()) return null
        return QueryTerms(norm, words.toList(), cjkPhrases.toList(), cjkBigrams.toList(), cjkUnigrams.toList())
    }

    fun normalizeText(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .replace(WHITESPACE_REGEX, " ")
        .trim()

    fun compactText(value: String): String = normalizeText(value).replace(COMPACT_STRIP_REGEX, "")

    private fun matchesCompactQuery(fieldRaw: String, terms: QueryTerms): Boolean {
        val compactQuery = compactText(terms.normQuery)
        val allowCompact = compactQuery.length >= 3 ||
            (terms.cjkUnigrams.size >= 2 && compactQuery.length >= 2)
        if (!allowCompact) return false
        return compactText(fieldRaw).contains(compactQuery)
    }

    fun scoreTitleAndDescription(titleRaw: String?, descriptionRaw: String?, terms: QueryTerms): Int =
        scoreTitle(titleRaw, terms) + scoreDescription(descriptionRaw, terms)

    fun scoreTitle(titleRaw: String?, terms: QueryTerms): Int {
        val title = titleRaw?.let(::normalizeText)
        if (title.isNullOrEmpty()) return 0
        var score = 0
        if (title == terms.normQuery) score += 500
        else if (title.contains(terms.normQuery)) score += 300
        else if (matchesCompactQuery(title, terms)) score += 220

        var matchedWords = 0
        for (token in terms.wordTokens) {
            if (containsWholeWord(title, token)) {
                score += 150
                matchedWords++
            } else if (title.contains(token)) {
                score += 100
                matchedWords++
            }
        }
        if (terms.wordTokens.isNotEmpty() && matchedWords == terms.wordTokens.size) {
            score += 100
        }

        for (phrase in terms.cjkPhrases) {
            if (phrase != terms.normQuery && title.contains(phrase)) score += 140
        }
        for (bigram in terms.cjkBigrams) {
            if (title.contains(bigram)) score += 80
        }
        var matchedCjk = 0
        for (unigram in terms.cjkUnigrams) {
            if (title.contains(unigram)) {
                score += 30
                matchedCjk++
            }
        }
        if (terms.cjkUnigrams.isNotEmpty() && matchedCjk == terms.cjkUnigrams.size) {
            score += 80
        }
        return score
    }

    fun scoreDescription(descriptionRaw: String?, terms: QueryTerms): Int {
        val desc = descriptionRaw?.let(::normalizeText)
        if (desc.isNullOrEmpty()) return 0
        var score = 0
        if (desc.contains(terms.normQuery)) score += 45
        else if (matchesCompactQuery(desc, terms)) score += 30
        var descWordScore = 0
        for (token in terms.wordTokens) {
            if (descWordScore >= 45) break
            if (containsWholeWord(desc, token)) descWordScore += 20
            else if (desc.contains(token)) descWordScore += 12
        }
        score += minOf(descWordScore, 45)

        var descBigramScore = 0
        for (bigram in terms.cjkBigrams) {
            if (descBigramScore >= 36) break
            if (desc.contains(bigram)) descBigramScore += 12
        }
        score += minOf(descBigramScore, 36)

        var descUnigramScore = 0
        for (unigram in terms.cjkUnigrams) {
            if (descUnigramScore >= 16) break
            if (desc.contains(unigram)) descUnigramScore += 4
        }
        score += minOf(descUnigramScore, 16)
        return score
    }

    fun extractUrlSlugText(pageUrl: String): String {
        val canonical = ResultNormalizer.canonicalUrl(pageUrl) ?: pageUrl
        val rawPath = try {
            URI(canonical).rawPath.orEmpty()
        } catch (_: Exception) {
            val afterScheme = canonical.substringAfter("://", "")
            val slash = afterScheme.indexOf('/')
            if (slash >= 0) afterScheme.substring(slash).substringBefore('?').substringBefore('#') else ""
        }
        if (rawPath.isEmpty() || rawPath == "/") return ""
        val decoded = safePercentDecodeUtf8(rawPath.replace('+', ' '))
        val trimmedExt = TRAILING_MEDIA_OR_PAGE_EXT_REGEX.replace(decoded, "")
        return normalizeText(trimmedExt.replace(SLUG_SEPARATOR_REGEX, " "))
    }

    fun scoreUrlSlug(pageUrl: String, terms: QueryTerms): Int {
        val slug = extractUrlSlugText(pageUrl)
        if (slug.isEmpty()) return 0
        var score = 0
        if (slug.contains(terms.normQuery)) score += 24
        else if (matchesCompactQuery(slug, terms)) score += 18
        var wordScore = 0
        for (token in terms.wordTokens) {
            if (wordScore >= 30) break
            if (containsWholeWord(slug, token)) wordScore += 10
            else if (slug.contains(token)) wordScore += 6
        }
        score += minOf(wordScore, 30)

        var bigramScore = 0
        for (bigram in terms.cjkBigrams) {
            if (bigramScore >= 24) break
            if (slug.contains(bigram)) bigramScore += 6
        }
        score += minOf(bigramScore, 24)

        var unigramScore = 0
        for (unigram in terms.cjkUnigrams) {
            if (unigramScore >= 10) break
            if (slug.contains(unigram)) unigramScore += 2
        }
        score += minOf(unigramScore, 10)
        return score
    }

    /** Counts distinct query keyword hits across title, description, and readable URL path slug. */
    fun countKeywordHits(titleRaw: String?, descriptionRaw: String?, pageUrl: String, terms: QueryTerms): Int =
        countKeywordHitsWithContext(titleRaw, descriptionRaw, pageUrl, emptyList(), terms)

    /** Counts distinct query keyword hits across title, description, URL slug, and optional page/card context texts. */
    fun countKeywordHitsWithContext(
        titleRaw: String?,
        descriptionRaw: String?,
        pageUrl: String,
        extraTexts: List<String?>,
        terms: QueryTerms,
    ): Int {
        val fields = buildList {
            titleRaw?.let(::normalizeText)?.takeIf { it.isNotEmpty() }?.let(::add)
            descriptionRaw?.let(::normalizeText)?.takeIf { it.isNotEmpty() }?.let(::add)
            extractUrlSlugText(pageUrl).takeIf { it.isNotEmpty() }?.let(::add)
            extraTexts.forEach { raw ->
                raw?.let(::normalizeText)?.takeIf { it.isNotEmpty() }?.let(::add)
            }
        }
        if (fields.isEmpty()) return 0
        var hits = 0
        for (token in terms.wordTokens) {
            val matched = if (token.length <= 2 && token.all { it.code < 128 }) {
                fields.any { containsWholeWord(it, token) }
            } else {
                fields.any { it.contains(token) }
            }
            if (matched) hits++
        }
        if (terms.cjkBigrams.isNotEmpty()) {
            for (bigram in terms.cjkBigrams) {
                if (fields.any { it.contains(bigram) }) hits++
            }
        } else {
            for (unigram in terms.cjkUnigrams) {
                if (fields.any { it.contains(unigram) }) hits++
            }
        }
        if (fields.any { matchesCompactQuery(it, terms) }) hits++
        return hits
    }

    fun containsWholeWord(text: String, token: String): Boolean {
        var from = 0
        while (from <= text.length - token.length) {
            val idx = text.indexOf(token, from)
            if (idx < 0) return false
            val leftOk = idx == 0 || !isAsciiOrLetterDigitBefore(text, idx)
            val rightIdx = idx + token.length
            val rightOk = rightIdx == text.length || !Character.isLetterOrDigit(text.codePointAt(rightIdx))
            if (leftOk && rightOk) return true
            from = idx + 1
        }
        return false
    }

    private fun isAsciiOrLetterDigitBefore(text: String, index: Int): Boolean =
        Character.isLetterOrDigit(text.codePointBefore(index))

    fun isCjkCodePoint(cp: Int): Boolean {
        val script = Character.UnicodeScript.of(cp)
        return script == Character.UnicodeScript.HAN ||
            script == Character.UnicodeScript.HIRAGANA ||
            script == Character.UnicodeScript.KATAKANA ||
            script == Character.UnicodeScript.HANGUL
    }

    private fun safePercentDecodeUtf8(raw: String): String {
        if ('%' !in raw) return raw
        val bytes = ByteArray(raw.length)
        var outLen = 0
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '%' && i + 2 < raw.length) {
                val hi = raw[i + 1].digitToIntOrNull(16)
                val lo = raw[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    bytes[outLen++] = ((hi shl 4) or lo).toByte()
                    i += 3
                    continue
                }
            }
            if (ch.code < 0x80) {
                bytes[outLen++] = ch.code.toByte()
            } else {
                val utf8 = ch.toString().toByteArray(Charsets.UTF_8)
                for (b in utf8) bytes[outLen++] = b
            }
            i++
        }
        return Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
            .decode(ByteBuffer.wrap(bytes, 0, outLen))
            .toString()
    }
}
