package com.easysavevideo.discovery

import com.easysavevideo.core.model.RepeatPolicy
import java.text.Normalizer
import java.util.Locale

data class PoolEntry(val result: VideoSearchResult, val discoveredAtEpochMillis: Long, val order: Long)
data class PageSnapshot(
    val stamp: SessionStamp,
    val revision: Long,
    val pageIndex: Int,
    val orderedResultIds: List<String>,
    val pageSize: Int,
) { override fun toString(): String = "PageSnapshot(revision=$revision, pageIndex=$pageIndex, count=${orderedResultIds.size})" }
data class PoolState(
    val entries: List<PoolEntry> = emptyList(),
    val pages: List<PageSnapshot> = emptyList(),
    val viewRevision: Long = 0,
    val nextOrder: Long = 0,
)
data class PoolAdmission(val state: PoolState, val added: List<VideoSearchResult>)

/** Pure bounded transitions. A materialized page is immutable until an explicit view revision change. */
class ResultPool(private val capacity: Int = 500) {
    init { require(capacity in 1..500) }
    fun admit(state: PoolState, results: List<VideoSearchResult>, nowMillis: Long): PoolAdmission {
        val entries = state.entries.toMutableList()
        val protected = state.pages.flatMap { it.orderedResultIds }.toSet()
        val added = mutableListOf<VideoSearchResult>()
        var order = state.nextOrder
        for (candidate in results) {
            val incoming = candidate.copy(rights = candidate.rights.detached())
            try { RightsCodec.validate(incoming.rights) } catch (_: IllegalArgumentException) { throw DiscoveryFailure(DiscoveryError.INVALID_RESULT) }
            // Compute the transitive alias group, not just the first matching entry.
            val aliases = incoming.identityAliases.toMutableSet()
            val matches = mutableListOf<PoolEntry>()
            var expanded: Boolean
            do {
                expanded = false
                entries.filter { it !in matches && it.result.identityAliases.any(aliases::contains) }.forEach {
                    matches += it; aliases += it.result.identityAliases; expanded = true
                }
            } while (expanded)
            if (matches.isNotEmpty()) {
                val retained = matches.filter { it.result.resultId in protected }.ifEmpty { listOf(matches.minBy { it.order }) }
                val merged = matches.fold(incoming) { value, entry -> merge(entry.result, value) }
                matches.filter { it !in retained }.forEach { removed ->
                    entries.remove(removed); added.removeAll { it.resultId == removed.result.resultId }
                }
                retained.forEach { entry ->
                    val index = entries.indexOf(entry)
                    entries[index] = entry.copy(result = merge(entry.result, merged))
                }
                continue
            }
            if (entries.size >= capacity) {
                val evict = entries.indexOfFirst { it.result.resultId !in protected }
                if (evict < 0) throw DiscoveryFailure(DiscoveryError.CAPACITY_REACHED)
                val removed = entries.removeAt(evict).result.resultId
                added.removeAll { it.resultId == removed }
            }
            entries += PoolEntry(incoming, nowMillis, order++)
            added += incoming
        }
        return PoolAdmission(state.copy(entries = entries.toList(), nextOrder = order), added.toList())
    }

    /** Preserve callers that supply their history lookup positionally. */
    fun available(state: PoolState, policy: RepeatPolicy, seen: (String) -> SeenRecord?): List<PoolEntry> =
        available(state, policy, ResultSort.RELEVANCE, "", seen)

    fun available(state: PoolState, policy: RepeatPolicy, sortOrder: ResultSort,
                  seen: (String) -> SeenRecord?): List<PoolEntry> =
        available(state, policy, sortOrder, "", seen)

    fun available(state: PoolState, policy: RepeatPolicy, sortOrder: ResultSort = ResultSort.RELEVANCE,
                  query: String = "", seen: (String) -> SeenRecord?): List<PoolEntry> {
        val allocated = state.pages.flatMap { it.orderedResultIds }.toSet()
        val historyCache = state.entries.associate { entry -> entry.result.fingerprint to
            mergeSeenRecords("pool", entry.result.fingerprint, (entry.result.identityAliases + entry.result.fingerprint).mapNotNull(seen)) }
        fun history(result: VideoSearchResult): SeenRecord? = historyCache[result.fingerprint]
        val usedAliases = state.entries.filter { it.result.resultId in allocated }.flatMap { it.result.identityAliases }.toMutableSet()
        val eligible = state.entries.filter { it.result.resultId !in allocated && SeenHistoryPolicy.allows(policy, history(it.result)) }
        val sorted = if (sortOrder == ResultSort.RELEVANCE && query.isNotBlank()) {
            val terms = parseQueryTerms(query)
            if (terms == null) {
                eligible.sortedWith(compareBy<PoolEntry> { SeenHistoryPolicy.priority(policy, history(it.result)) }
                    .thenBy { it.order }.thenBy { it.result.resultId })
            } else {
                eligible.groupBy { SeenHistoryPolicy.priority(policy, history(it.result)) }
                    .toSortedMap()
                    .values
                    .flatMap { bucketEntries -> rankByRelevance(bucketEntries, terms) }
            }
        } else {
            val ordering = when (sortOrder) {
                ResultSort.RELEVANCE -> compareBy<PoolEntry> { it.order }
                ResultSort.NEWEST -> compareBy<PoolEntry> { it.result.publishedAtEpochMillis == null }
                    .thenByDescending { it.result.publishedAtEpochMillis }
                ResultSort.DURATION_SHORTEST -> compareBy<PoolEntry> { it.result.durationMs == null }
                    .thenBy { it.result.durationMs }
                ResultSort.DURATION_LONGEST -> compareBy<PoolEntry> { it.result.durationMs == null }
                    .thenByDescending { it.result.durationMs }
            }
            // History priority always wins over metadata ordering. Missing metadata follows known
            // values within each history bucket; arrival order and identity settle every tie.
            eligible.sortedWith(compareBy<PoolEntry> { SeenHistoryPolicy.priority(policy, history(it.result)) }
                .then(ordering).thenBy { it.order }.thenBy { it.result.resultId })
        }
        return sorted.filter { entry ->
            if (entry.result.identityAliases.any(usedAliases::contains)) false
            else { usedAliases += entry.result.identityAliases; true }
        }
    }

    fun materialize(state: PoolState, stamp: SessionStamp, pageIndex: Int, pageSize: Int,
                    policy: RepeatPolicy, seen: (String) -> SeenRecord?): Pair<PoolState, PageSnapshot?> =
        materialize(state, stamp, pageIndex, pageSize, policy, ResultSort.RELEVANCE, "", seen)

    fun materialize(state: PoolState, stamp: SessionStamp, pageIndex: Int, pageSize: Int,
                    policy: RepeatPolicy, sortOrder: ResultSort,
                    seen: (String) -> SeenRecord?): Pair<PoolState, PageSnapshot?> =
        materialize(state, stamp, pageIndex, pageSize, policy, sortOrder, "", seen)

    fun materialize(state: PoolState, stamp: SessionStamp, pageIndex: Int, pageSize: Int,
                    policy: RepeatPolicy, sortOrder: ResultSort = ResultSort.RELEVANCE,
                    query: String = "", seen: (String) -> SeenRecord?): Pair<PoolState, PageSnapshot?> {
        require(pageIndex >= 0); require(pageSize in 1..100)
        state.pages.firstOrNull { it.pageIndex == pageIndex }?.let { return state to it }
        require(pageIndex == state.pages.size) { "Pages must be materialized in order" }
        val ids = available(state, policy, sortOrder, query, seen).take(pageSize).map { it.result.resultId }
        if (ids.isEmpty()) return state to null
        val page = PageSnapshot(stamp, state.viewRevision, pageIndex, ids, pageSize)
        return state.copy(pages = state.pages + page) to page
    }

    /** Retain the entire current page as the anchor. New size applies to subsequent pages. */
    fun revise(state: PoolState, stamp: SessionStamp, currentPageIndex: Int, pageSize: Int): PoolState {
        require(pageSize in 1..100)
        val anchor = state.pages.firstOrNull { it.pageIndex == currentPageIndex }
        val revision = state.viewRevision + 1
        return state.copy(viewRevision = revision, pages = anchor?.let {
            listOf(it.copy(stamp = stamp, revision = revision, pageIndex = 0, pageSize = pageSize))
        } ?: emptyList())
    }

    private fun merge(old: VideoSearchResult, new: VideoSearchResult): VideoSearchResult {
        if ((old.identityAliases + new.identityAliases).size > 128 || (old.provenance + new.provenance).size > 32)
            throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        return old.copy(
        title = old.title ?: new.title,
        // A thumbnail may depict an earlier file revision. Do not retain it under a different
        // attribution observation, even when the logical result identity remains the same.
        thumbnailUrl = if (old.rights == new.rights) old.thumbnailUrl ?: new.thumbnailUrl else null,
        durationMs = old.durationMs ?: new.durationMs,
        description = listOfNotNull(old.description, new.description).maxByOrNull { it.length },
        publishedAtEpochMillis = old.publishedAtEpochMillis ?: new.publishedAtEpochMillis,
        sourceNamespace = old.sourceNamespace ?: new.sourceNamespace,
        sourceVideoId = old.sourceVideoId ?: new.sourceVideoId,
            provenance = old.provenance + new.provenance,
            identityAliases = old.identityAliases + new.identityAliases,
            rights = try { RightsAttribution.merge(old.rights, new.rights) } catch (_: IllegalArgumentException) {
                throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
            },
            validationLevel = maxOf(old.validationLevel, new.validationLevel),
            validationConfidence = maxOf(old.validationConfidence, new.validationConfidence),
        )
    }

    private data class QueryTerms(
        val normQuery: String,
        val wordTokens: List<String>,
        val cjkPhrases: List<String>,
        val cjkBigrams: List<String>,
        val cjkUnigrams: List<String>,
    )

    private data class ScoredEntry(val entry: PoolEntry, val score: Int, val bucket: Int)

    private fun rankByRelevance(entries: List<PoolEntry>, terms: QueryTerms): List<PoolEntry> {
        val remaining = entries.map { entry ->
            val score = scoreResult(entry.result, terms)
            ScoredEntry(entry, score, score / RELEVANCE_BUCKET_WIDTH)
        }.sortedWith(
            compareByDescending<ScoredEntry> { it.bucket }
                .thenByDescending { it.score }
                .thenBy { it.entry.order }
                .thenBy { it.entry.result.resultId }
        ).toMutableList()

        val ordered = ArrayList<PoolEntry>(remaining.size)
        var lastNamespace: String? = null
        while (remaining.isNotEmpty()) {
            val topBucket = remaining.first().bucket
            val index = if (lastNamespace == null) 0 else {
                var candidateIndex = 0
                for (i in remaining.indices) {
                    val candidate = remaining[i]
                    if (candidate.bucket != topBucket) break
                    val ns = candidate.entry.result.sourceNamespace?.lowercase(Locale.ROOT)
                    if (ns != lastNamespace) {
                        candidateIndex = i
                        break
                    }
                }
                candidateIndex
            }
            val chosen = remaining.removeAt(index)
            ordered += chosen.entry
            lastNamespace = chosen.entry.result.sourceNamespace?.lowercase(Locale.ROOT)
        }
        return ordered
    }

    private fun scoreResult(result: VideoSearchResult, terms: QueryTerms): Int {
        var score = 0
        val title = result.title?.let(::normalizeText)
        if (!title.isNullOrEmpty()) {
            if (title == terms.normQuery) score += 500
            else if (title.contains(terms.normQuery)) score += 300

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
        }

        val desc = result.description?.let(::normalizeText)
        if (!desc.isNullOrEmpty()) {
            if (desc.contains(terms.normQuery)) score += 45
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
        }

        score += (result.provenance.size - 1).coerceIn(0, 4) * 12
        if (result.thumbnailUrl != null) score += 8
        if (result.durationMs != null) score += 8
        score += when (result.validationLevel) {
            ValidationLevel.UNVERIFIED -> 0
            ValidationLevel.SOURCE_REPORTED -> 4
            ValidationLevel.STATIC_METADATA -> 12
            ValidationLevel.STATIC_DOM -> 16
            ValidationLevel.DYNAMIC_XHR -> 19
        }
        return score
    }

    private fun parseQueryTerms(query: String): QueryTerms? {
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

    private fun normalizeText(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .replace(WHITESPACE_REGEX, " ")
        .trim()

    private fun containsWholeWord(text: String, token: String): Boolean {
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

    private fun isCjkCodePoint(cp: Int): Boolean {
        val script = Character.UnicodeScript.of(cp)
        return script == Character.UnicodeScript.HAN ||
            script == Character.UnicodeScript.HIRAGANA ||
            script == Character.UnicodeScript.KATAKANA ||
            script == Character.UnicodeScript.HANGUL
    }

    private companion object {
        const val RELEVANCE_BUCKET_WIDTH = 40
        val WHITESPACE_REGEX = Regex("\\s+")
    }
}
