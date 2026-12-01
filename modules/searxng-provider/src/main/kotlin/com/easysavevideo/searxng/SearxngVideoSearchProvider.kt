package com.easysavevideo.searxng

import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.discovery.*
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Original first-layer SearXNG JSON client. It queries only the configured endpoint, never fetches
 * thumbnails or result links, and provides no media, SaveEngine or video-confirmation authority.
 * One instance admits one physical request including all late workers and resource cleanup.
 */
class SearxngVideoSearchProvider(
    private val endpoint: SearxngEndpoint,
    private val transport: SearxngTransport,
    private val limits: SearxngLimits = SearxngLimits(),
    private val clock: EpochClock = EpochClock(System::currentTimeMillis),
    private val timer: DiscoveryTimer = SharedSearxngTimer,
    private val emitConfirmedVideoResults: Boolean = false,
    private val blacklistedDomains: () -> Set<String> = { emptySet() },
    private val excludedPageUrls: () -> Set<String> = { emptySet() },
) : VideoSearchProvider {
    init { require(endpoint.format == SearxngResultFormat.JSON_VIDEOS) }
    override val searchBudget: SourceSearchBudget? =
        if (emitConfirmedVideoResults) null else SourceSearchBudget(1, limits.maxResponseBytes)
    override val descriptor = ProviderDescriptor(endpoint.id, endpoint.version, progressScope = ProviderProgressScope.SESSION)
    private val inFlight = AtomicBoolean(false)
    private val retryNotBefore = AtomicLong(0)

    override fun refusal(profile: SearchProfile): DiscoveryError? = when {
        profile.query.isBlank() || profile.query.length > 512 || !isWellFormedUnicode(profile.query) ||
            profile.query.any { it.isISOControl() } -> DiscoveryError.INVALID_QUERY
        else -> null
    }

    override fun search(request: SearchRequest, operation: DiscoveryOperation): ProviderPage {
        refusal(request.profile)?.let { throw DiscoveryFailure(it) }
        if (request.profile.filters.sourceNamespaces.isNotEmpty() &&
            request.profile.filters.sourceNamespaces.none { it.equals(endpoint.id, ignoreCase = true) })
            return ProviderPage(exhausted = true)
        try {
            return if (emitConfirmedVideoResults) exchangeDirectVideos(request, operation) else exchange(request, operation)
        } catch (failure: SearxngFailure) { throw failure.discoveryFailure() }
    }

    private fun exchangeDirectVideos(request: SearchRequest, operation: DiscoveryOperation): ProviderPage {
        val rawQuery = request.profile.query.trim()
        if (!QueryRelevanceMatcher.hasSearchableTerm(rawQuery)) return ProviderPage(exhausted = true)
        val deadline = minOf(operation.context.deadlineEpochMillis, plus(clock.nowMillis(), limits.deadlineMillis))
        val timedOut = AtomicBoolean(false)
        fun check() {
            if (timedOut.get()) throw SearxngFailure(SearxngError.DEADLINE_EXCEEDED)
            if (operation.cancellation.isCancelled || Thread.currentThread().isInterrupted)
                throw SearxngFailure(SearxngError.CANCELLED)
            if (clock.nowMillis() >= deadline) throw SearxngFailure(SearxngError.DEADLINE_EXCEEDED)
        }
        check()
        var acquiredSlot = false
        for (spin in 0..8) {
            check()
            if (inFlight.compareAndSet(false, true)) {
                acquiredSlot = true
                break
            }
            if (spin < 8 && deadline - clock.nowMillis() > 500L) {
                try { Thread.sleep(25L) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw SearxngFailure(SearxngError.CANCELLED)
                }
            }
        }
        if (!acquiredSlot) throw SearxngFailure(SearxngError.BUSY)
        val activeCleanups = java.util.concurrent.CopyOnWriteArrayList<ExchangeCleanup>()
        val allFinished = AtomicBoolean(false)
        fun releaseIfAllDone() {
            if (allFinished.get() && activeCleanups.all { it.isDone }) inFlight.set(false)
        }
        var cancellation: CancellationHandle? = null
        var timeout: CancellationHandle? = null
        try {
            val maximum = minOf(limits.maxResponseBytes, operation.context.resourceBudget.maxBytes ?: Long.MAX_VALUE)
            if (maximum < 1) throw SearxngFailure(SearxngError.RESPONSE_TOO_LARGE)
            val language = request.profile.locale.takeIf {
                it.length <= 32 && it.matches(Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*"))
            }?.lowercase(Locale.ROOT) ?: "en"
            val safeSearch = request.profile.filters.safeSearch
            val blockedSnapshot = runCatching { blacklistedDomains() }.getOrDefault(emptySet())
            val disabledEnginesParam = deriveDisabledVideoEngines(blockedSnapshot)
            val facets = buildGeneralFacets(rawQuery, blockedSnapshot)
            val maxPagesPerFacet = minOf(limits.maxPages, 4)
            val key = SearxngCursor.key(endpoint, request.profile.query, language, request.profile.queryKey, limits, safeSearch)
            var (facetIdx, page) = request.progress?.cursor?.let {
                SearxngCursor.decodeDirect(it, key, clock.nowMillis(), facets.size, maxPagesPerFacet, ::check)
            } ?: (0 to 1)
            val cooldown = retryNotBefore.get()
            if (clock.nowMillis() < cooldown) throw SearxngFailure(SearxngError.RATE_LIMITED, cooldown)

            cancellation = operation.cancellation.onCancel { activeCleanups.forEach { it.start() } }
            timeout = timer.schedule((deadline - clock.nowMillis()).coerceAtLeast(0)) {
                timedOut.set(true); activeCleanups.forEach { it.start() }
            }

            val maxReturn = minOf(limits.maxCandidates, request.maxResultCount.coerceIn(1, 100))
            val targetYield = request.desiredResultCount.coerceIn(1, maxReturn)
            val seenCanonicalUrls = LinkedHashSet<String>(request.knownPageUrls)
            val seenMirrorSignatures = LinkedHashSet<String>()
            val newResults = ArrayList<RawVideoResult>(maxReturn)
            var totalBytes = 0L
            var exchangesCompleted = 0
            var lastFailure: SearxngFailure? = null

            while (facetIdx < facets.size && totalBytes < maximum && exchangesCompleted < 2) {
                if (exchangesCompleted > 0 && deadline - clock.nowMillis() < 9_500L) break
                check()
                val stepDeadline = (deadline - 3_200L)
                    .coerceAtLeast(clock.nowMillis() + 1_200L)
                    .coerceAtMost(deadline)
                val remainingBytes = (maximum - totalBytes).coerceAtLeast(1L)
                val facetSpec = facets[facetIdx]
                val parameters = linkedMapOf(
                    "q" to facetSpec.first,
                    "format" to "json",
                    "categories" to "videos",
                    "pageno" to page.toString(),
                    "language" to (facetSpec.second ?: language),
                    "safesearch" to if (safeSearch) "1" else "0",
                ).apply {
                    if (!disabledEnginesParam.isNullOrEmpty()) {
                        put("disabled_engines", disabledEnginesParam)
                    }
                }
                val uri = URI(endpoint.searchUrl + "?" + parameters.entries.joinToString("&") {
                    URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
                })
                val http = SearxngHttpRequest(
                    endpoint,
                    uri,
                    mapOf(
                        "Host" to endpoint.uri.host,
                        "Connection" to "close",
                        "User-Agent" to SearxngIdentity.USER_AGENT,
                        "Accept" to "application/json",
                        "Accept-Encoding" to "gzip, identity",
                    ),
                    stepDeadline,
                    minOf(4000L, stepDeadline - clock.nowMillis()).coerceAtLeast(1).toInt(),
                    remainingBytes,
                )
                check()
                var stepRawRows = 0
                var busyAborted = false
                try {
                    var response: SearxngHttpResponse? = null
                    var resources: ExchangeCleanup? = null
                    for (busyRetry in 0..8) {
                        check()
                        val call = transport.create(http)
                        val candidateResources = ExchangeCleanup(call) { releaseIfAllDone() }
                        activeCleanups += candidateResources
                        try {
                            val res = call.execute()
                            candidateResources.register(res)
                            response = res
                            resources = candidateResources
                            break
                        } catch (busy: SearxngFailure) {
                            candidateResources.start()
                            candidateResources.workerFinished()
                            if (busy.code == SearxngError.BUSY && busyRetry < 8 && deadline - clock.nowMillis() > 500L) {
                                try { Thread.sleep(35L) } catch (_: InterruptedException) {
                                    Thread.currentThread().interrupt()
                                    throw SearxngFailure(SearxngError.CANCELLED)
                                }
                                continue
                            }
                            throw busy
                        }
                    }
                    val activeResponse = response ?: throw SearxngFailure(SearxngError.BUSY)
                    val activeResources = resources!!
                    try {
                        SearxngUrlPolicy.requireApi(endpoint, activeResponse.url)
                        if (activeResponse.url != uri || activeResponse.status in 300..399) throw SearxngFailure(SearxngError.REDIRECT_REJECTED)
                        val headers = SearxngResponseReader.headers(activeResponse)
                        if (activeResponse.status == 429 || activeResponse.status == 503) {
                            val until = SearxngRetryAfter.retryAt(headers["retry-after"], clock.nowMillis())
                            retryNotBefore.accumulateAndGet(until) { old, new -> maxOf(old, new) }
                            throw SearxngFailure(SearxngError.RATE_LIMITED, retryNotBefore.get())
                        }
                        if (activeResponse.status == 401 || activeResponse.status == 403) throw SearxngFailure(SearxngError.SERVICE_DENIED)
                        check()
                        if (activeResponse.status != 200) throw SearxngFailure(SearxngError.SERVICE_ERROR)
                        val bodyBytes = SearxngResponseReader.readBody(activeResponse, headers, "application/json", remainingBytes, ::check)
                        totalBytes += bodyBytes.size.toLong()
                        val blocked = runCatching { blacklistedDomains() }.getOrDefault(emptySet())
                        val excluded = runCatching { excludedPageUrls() }.getOrDefault(emptySet())
                        val parsed = SearxngResponseParser.parseBatch(
                            bytes = bodyBytes,
                            maxCandidates = maxReturn,
                            requireHttpsUrl = true,
                            blockedDomains = blocked,
                            excludedUrls = excluded,
                            requireQueryInTitle = rawQuery,
                            check = ::check,
                        )
                        stepRawRows = parsed.rawRowCount
                        for (candidate in parsed.candidates) {
                            if (newResults.size >= maxReturn) break
                            val canonical = ResultNormalizer.canonicalUrl(candidate.pageUrl) ?: candidate.pageUrl
                            if (!seenCanonicalUrls.add(canonical)) continue
                            val meta = candidate.sourceReported
                            val normTitle = meta?.title?.trim()?.lowercase(Locale.ROOT)?.replace(Regex("\\s+"), " ")
                            if (normTitle != null && normTitle.length >= 16) {
                                val mirrorSig = "$normTitle|${meta.reportedDurationMs ?: -1L}"
                                if (!seenMirrorSignatures.add(mirrorSig)) continue
                            }
                            newResults += RawVideoResult(
                                pageUrl = candidate.pageUrl,
                                videoConfirmed = true,
                                title = meta?.title,
                                sourceName = meta?.sourceName,
                                sourceNamespace = endpoint.id,
                                thumbnailUrl = meta?.reportedThumbnailUrl,
                                durationMs = meta?.reportedDurationMs,
                                description = meta?.description,
                                publishedAtEpochMillis = meta?.reportedPublishedAtEpochMillis,
                                validationLevel = ValidationLevel.STATIC_METADATA,
                                validationConfidence = 80,
                            )
                        }
                        exchangesCompleted++
                    } finally {
                        activeResources.start()
                        activeResources.workerFinished()
                    }
                } catch (failure: SearxngFailure) {
                    if (failure.code == SearxngError.BUSY && newResults.isNotEmpty()) {
                        busyAborted = true
                    } else if (failure.code in setOf(SearxngError.CANCELLED, SearxngError.DEADLINE_EXCEEDED, SearxngError.RATE_LIMITED, SearxngError.SERVICE_DENIED)) {
                        if (newResults.isNotEmpty() && failure.code == SearxngError.DEADLINE_EXCEEDED) {
                            busyAborted = true
                        } else {
                            throw failure
                        }
                    } else {
                        lastFailure = failure
                        exchangesCompleted++
                    }
                }
                if (busyAborted) break

                // Advance (facetIdx, page)
                if (stepRawRows >= 5 && page < maxPagesPerFacet) {
                    page += 1
                } else {
                    facetIdx += 1
                    page = 1
                }
                if (newResults.size >= targetYield) break
            }

            if (newResults.isEmpty() && exchangesCompleted > 0 && lastFailure != null && facetIdx >= facets.size) {
                throw lastFailure
            }
            val exhausted = facetIdx >= facets.size
            val expires = if (exhausted) null else plus(clock.nowMillis(), SearxngCursor.TTL_MILLIS)
            return ProviderPage(
                results = interleaveDirectByHost(newResults, maxReturn),
                nextCursor = expires?.let { SearxngCursor.encodeDirect(facetIdx, page, key, it) },
                cursorExpiresAtEpochMillis = expires,
                exhausted = exhausted,
                responseBytes = totalBytes,
            )
        } catch (failure: SearxngFailure) { throw failure
        } catch (_: Exception) { check(); throw SearxngFailure(SearxngError.SERVICE_ERROR)
        } finally {
            timeout?.cancel(); cancellation?.cancel()
            allFinished.set(true)
            if (activeCleanups.isEmpty()) inFlight.set(false)
            else {
                activeCleanups.forEach { it.start(); it.workerFinished() }
                releaseIfAllDone()
            }
        }
    }

    private fun interleaveDirectByHost(items: List<RawVideoResult>, maxItems: Int): List<RawVideoResult> {
        if (items.size <= 2) return items.take(maxItems)
        val buckets = LinkedHashMap<String, ArrayDeque<RawVideoResult>>()
        for (item in items) {
            val key = item.sourceName?.trim()?.lowercase(Locale.ROOT)?.removePrefix("www.")?.takeIf { it.isNotEmpty() }
                ?: item.pageUrl
            buckets.getOrPut(key) { ArrayDeque() }.addLast(item)
        }
        val out = ArrayList<RawVideoResult>(minOf(items.size, maxItems))
        while (out.size < maxItems && buckets.isNotEmpty()) {
            val iter = buckets.entries.iterator()
            while (iter.hasNext() && out.size < maxItems) {
                val queue = iter.next().value
                if (queue.isNotEmpty()) out += queue.removeFirst()
                if (queue.isEmpty()) iter.remove()
            }
        }
        return out
    }

    private fun buildGeneralFacets(
        rawQuery: String,
        @Suppress("UNUSED_PARAMETER") blocked: Set<String> = emptySet(),
    ): List<Pair<String, String?>> {
        val base = rawQuery.trim()
        if (base.isEmpty()) return emptyList()
        val out = LinkedHashSet<Pair<String, String?>>(24)
        fun add(q: String, suffix: String? = null, langOverride: String? = null) {
            val candidate = if (suffix == null || q.contains(suffix, ignoreCase = true)) q.trim() else "${q.trim()} $suffix"
            if (candidate.isNotEmpty() && candidate.length <= 512) out += candidate to langOverride
        }
        val hasHan = base.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
        if (hasHan) {
            val simp = ChineseScriptConverter.toSimplified(base)
            val trad = ChineseScriptConverter.toTraditional(base)
            add(base, null, null)
            add(base, null, "all")
            if (trad != base) {
                add(trad, null, "zh-tw")
            }
            if (simp != base) add(simp, null, "zh-cn")
            add(trad, "專訪", "zh-tw")
            add(simp, "预告", "zh-cn")
            add(trad, "預告", "zh-tw")
            add(trad, "新聞", "zh-tw")
            add(simp, "新闻", "zh-cn")
            add(simp, "片段", "zh-cn")
            add(trad, "影片", "zh-tw")
            add(simp, "视频", "zh-cn")
            add(trad, "記者會", "zh-tw")
            add(trad, "質詢", "zh-tw")
            add(trad, "直播", "zh-tw")
            add(simp, "直播", "zh-cn")
            add(simp, "评论", "zh-cn")
            add(simp, "访谈", "zh-cn")
            add(trad, "報導", "zh-tw")
            add(simp, "报道", "zh-cn")
        } else {
            add(base, null, "all")
            add(base, null, "en")
            add(base, "video", "all")
            add(base, "documentary", "all")
            add(base, "wildlife", "all")
            add(base, "clip", "all")
            add(base, "news", "all")
            add(base, "live", "all")
            add(base, "footage", "all")
            add(base, "highlights", "all")
            add(base, "short", "all")
            add(base, "story", "all")
            add(base, "show", "all")
            add(base, "episode", "all")
            add(base, "hd", "all")
            add(base, "world", "all")
            add(base, null, null)
        }
        return out.toList()
    }

    /**
     * Syntactically derives SearXNG `disabled_engines` (`<label>__videos`) purely from whole-domain
     * rules in the user's dynamic blacklist so blacklisted upstream engines (e.g. `iqiyi.com` ->
     * `iqiyi__videos`) cannot bloat SearXNG JSON past the 2 MB response limit.
     * Subdomain-only rules (e.g. `news.qq.com`, `haokan.baidu.com`) are never collapsed to root labels.
     */
    internal fun deriveDisabledVideoEngines(blocked: Set<String>): String? {
        if (blocked.isEmpty()) return null
        val multiPartTlds = setOf("com", "net", "org", "gov", "edu", "co")
        val tokens = LinkedHashSet<String>()
        for (raw in blocked) {
            if (tokens.size >= 32) break
            val clean = raw.trim().lowercase(Locale.ROOT).removePrefix("www.").trim('.')
            val parts = clean.split('.')
            val isRootDomain = parts.size == 2 ||
                (parts.size == 3 && parts[1] in multiPartTlds && parts[2].length == 2)
            if (!isRootDomain) continue
            val label = parts[0]
            if (label.length in 1..32 && label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '_' }) {
                tokens += "${label}__videos"
            }
        }
        return tokens.takeIf { it.isNotEmpty() }?.joinToString(",")
    }

    private fun exchange(request: SearchRequest, operation: DiscoveryOperation): ProviderPage {
        val deadline = minOf(operation.context.deadlineEpochMillis, plus(clock.nowMillis(), limits.deadlineMillis))
        val timedOut = AtomicBoolean(false)
        fun check() {
            if (timedOut.get()) throw SearxngFailure(SearxngError.DEADLINE_EXCEEDED)
            if (operation.cancellation.isCancelled || Thread.currentThread().isInterrupted)
                throw SearxngFailure(SearxngError.CANCELLED)
            if (clock.nowMillis() >= deadline) throw SearxngFailure(SearxngError.DEADLINE_EXCEEDED)
        }
        check()
        if (!inFlight.compareAndSet(false, true)) throw SearxngFailure(SearxngError.BUSY)
        var cleanup: ExchangeCleanup? = null
        var cancellation: CancellationHandle? = null
        var timeout: CancellationHandle? = null
        try {
            val maximum = minOf(limits.maxResponseBytes, operation.context.resourceBudget.maxBytes ?: Long.MAX_VALUE)
            if (maximum < 1) throw SearxngFailure(SearxngError.RESPONSE_TOO_LARGE)
            val language = request.profile.locale.takeIf {
                it.length <= 32 && it.matches(Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*"))
            }?.lowercase(Locale.ROOT) ?: "en"
            val safeSearch = request.profile.filters.safeSearch
            val key = SearxngCursor.key(endpoint, request.profile.query, language, request.profile.queryKey, limits, safeSearch)
            val page = request.progress?.cursor?.let {
                SearxngCursor.decode(it, key, clock.nowMillis(), limits.maxPages, ::check)
            } ?: 1
            val cooldown = retryNotBefore.get()
            if (clock.nowMillis() < cooldown) throw SearxngFailure(SearxngError.RATE_LIMITED, cooldown)
            val parameters = linkedMapOf("q" to request.profile.query, "format" to "json", "categories" to "videos",
                "pageno" to page.toString(), "language" to language, "safesearch" to if (safeSearch) "1" else "0")
            // Append only locally selected parameters; retain the configured deployment path verbatim.
            val uri = URI(endpoint.searchUrl + "?" + parameters.entries.joinToString("&") {
                URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
            })
            val http = SearxngHttpRequest(endpoint, uri, mapOf("Host" to endpoint.uri.host, "Connection" to "close",
                "User-Agent" to SearxngIdentity.USER_AGENT, "Accept" to "application/json", "Accept-Encoding" to "gzip, identity"),
                deadline, minOf(5000L, deadline - clock.nowMillis()).coerceAtLeast(1).toInt(), maximum)
            check()
            val call = transport.create(http)
            val resources = ExchangeCleanup(call) { inFlight.set(false) }
            cleanup = resources
            cancellation = operation.cancellation.onCancel { resources.start() }
            timeout = timer.schedule((deadline - clock.nowMillis()).coerceAtLeast(0)) {
                timedOut.set(true); resources.start()
            }
            check()
            val response = call.execute()
            resources.register(response)
            SearxngUrlPolicy.requireApi(endpoint, response.url)
            if (response.url != uri || response.status in 300..399) throw SearxngFailure(SearxngError.REDIRECT_REJECTED)
            val headers = SearxngResponseReader.headers(response)
            // Persist slowdown before body/close and before a later timeout can obscure the headers.
            if (response.status == 429 || response.status == 503) {
                val until = SearxngRetryAfter.retryAt(headers["retry-after"], clock.nowMillis())
                retryNotBefore.accumulateAndGet(until) { old, new -> maxOf(old, new) }
                throw SearxngFailure(SearxngError.RATE_LIMITED, retryNotBefore.get())
            }
            if (response.status == 401 || response.status == 403) throw SearxngFailure(SearxngError.SERVICE_DENIED)
            check()
            if (response.status != 200) throw SearxngFailure(SearxngError.SERVICE_ERROR)
            val bodyBytes = SearxngResponseReader.readBody(response, headers, "application/json", maximum, ::check)
            val candidates = SearxngResponseParser.parse(bodyBytes, limits.maxCandidates, ::check)
            check()
            val exhausted = candidates.isEmpty() || page >= limits.maxPages
            val expires = if (exhausted) null else plus(clock.nowMillis(), SearxngCursor.TTL_MILLIS)
            return ProviderPage(candidates = candidates,
                nextCursor = expires?.let { SearxngCursor.encode(page + 1, key, it) },
                cursorExpiresAtEpochMillis = expires, exhausted = exhausted, responseBytes = bodyBytes.size.toLong())
        } catch (failure: SearxngFailure) { throw failure
        } catch (_: Exception) { check(); throw SearxngFailure(SearxngError.SERVICE_ERROR)
        } finally {
            timeout?.cancel(); cancellation?.cancel()
            cleanup?.let { it.start(); it.workerFinished() } ?: inFlight.set(false)
        }
    }

    /** A blocked cancel/close cannot block reporting an HTTP failure or free physical admission. */
    private class ExchangeCleanup(private val call: SearxngHttpCall, private val release: () -> Unit) {
        private val lock = Any()
        private var closing = false
        private var response: SearxngHttpResponse? = null
        private val workerDone = AtomicBoolean(false)
        private val cleanupDone = AtomicBoolean(false)
        private val released = AtomicBoolean(false)
        val isDone: Boolean get() = workerDone.get() && cleanupDone.get()
        fun register(value: SearxngHttpResponse) {
            val late = synchronized(lock) { if (closing) true else { response = value; false } }
            if (late) value.close() // The still-held worker owns any resource returned after cancellation.
        }
        fun start() {
            val value = synchronized(lock) {
                if (closing) return
                closing = true
                response.also { response = null }
            }
            Thread({
                try {
                    try { call.cancel() } finally { value?.close() }
                } catch (_: Exception) { } catch (_: LinkageError) { }
                finally { cleanupDone.set(true); releaseIfDone() }
            }, "esv-searxng-cleanup").apply { isDaemon = true; start() }
        }
        fun workerFinished() { workerDone.set(true); releaseIfDone() }
        private fun releaseIfDone() {
            if (workerDone.get() && cleanupDone.get() && released.compareAndSet(false, true)) release()
        }
    }
}

internal fun SearxngFailure.discoveryFailure(): DiscoveryFailure = DiscoveryFailure(when (code) {
    SearxngError.UNSUPPORTED_FILTER -> DiscoveryError.UNSUPPORTED_FILTER
    SearxngError.INVALID_REQUEST -> DiscoveryError.INVALID_QUERY
    SearxngError.CANCELLED -> DiscoveryError.CANCELLED
    SearxngError.DEADLINE_EXCEEDED -> DiscoveryError.DEADLINE_EXCEEDED
    SearxngError.RESPONSE_TOO_LARGE -> DiscoveryError.RESPONSE_TOO_LARGE
    SearxngError.TOO_MANY_CANDIDATES -> DiscoveryError.TOO_MANY_CANDIDATES
    SearxngError.RATE_LIMITED -> DiscoveryError.RATE_LIMITED
    SearxngError.BUSY -> DiscoveryError.BUSY
    else -> DiscoveryError.PROVIDER_FAILURE
}, code in setOf(SearxngError.RATE_LIMITED, SearxngError.BUSY, SearxngError.SERVICE_ERROR), retryAtEpochMillis)

private object SharedSearxngTimer : DiscoveryTimer {
    private val delegate by lazy { JvmDiscoveryTimer() }
    override fun schedule(delayMillis: Long, action: () -> Unit) = delegate.schedule(delayMillis, action)
}
