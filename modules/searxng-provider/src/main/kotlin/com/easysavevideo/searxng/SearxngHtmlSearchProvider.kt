package com.easysavevideo.searxng

import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.discovery.*
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Explicit HTML/general candidate protocol. No JSON fallback, result fetch, script or media authority. */
class SearxngHtmlSearchProvider(
    private val endpoint: SearxngEndpoint,
    private val transport: SearxngTransport,
    private val limits: SearxngLimits = SearxngLimits(maxPages = 10),
    private val clock: EpochClock = EpochClock(System::currentTimeMillis),
    private val timer: DiscoveryTimer = HtmlTimer,
    private val emitConfirmedVideoResults: Boolean = false,
    private val blacklistedDomains: () -> Set<String> = { emptySet() },
    private val excludedPageUrls: () -> Set<String> = { emptySet() },
) : VideoSearchProvider {
    init { require(endpoint.format == SearxngResultFormat.HTML_WEB) }
    override val descriptor = ProviderDescriptor(endpoint.id, endpoint.version, progressScope = ProviderProgressScope.SESSION)
    override val searchBudget: SourceSearchBudget? =
        if (emitConfirmedVideoResults) null else SourceSearchBudget(2, limits.maxResponseBytes)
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
        try { return exchange(request, operation) }
        catch (failure: SearxngFailure) { throw failure.discoveryFailure() }
    }

    private fun exchange(request: SearchRequest, operation: DiscoveryOperation): ProviderPage {
        val deadline = minOf(operation.context.deadlineEpochMillis, plus(clock.nowMillis(), limits.deadlineMillis))
        val timedOut = AtomicBoolean(false)
        fun check() {
            if (timedOut.get() || clock.nowMillis() >= deadline) throw SearxngFailure(SearxngError.DEADLINE_EXCEEDED)
            if (operation.cancellation.isCancelled || Thread.currentThread().isInterrupted) throw SearxngFailure(SearxngError.CANCELLED)
        }
        check()
        if (emitConfirmedVideoResults) {
            var acquired = false
            for (spin in 0..8) {
                check()
                if (inFlight.compareAndSet(false, true)) {
                    acquired = true
                    break
                }
                if (spin < 8 && deadline - clock.nowMillis() > 500L) {
                    try { Thread.sleep(25L) } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw SearxngFailure(SearxngError.CANCELLED)
                    }
                }
            }
            if (!acquired) throw SearxngFailure(SearxngError.BUSY)
        } else {
            if (!inFlight.compareAndSet(false, true)) throw SearxngFailure(SearxngError.BUSY)
        }
        val resources = Resources(maxCalls = if (emitConfirmedVideoResults) 16 else 2) { inFlight.set(false) }
        var cancellation: CancellationHandle? = null
        var timeout: CancellationHandle? = null
        try {
            cancellation = operation.cancellation.onCancel { resources.start() }
            timeout = timer.schedule((deadline - clock.nowMillis()).coerceAtLeast(0)) { timedOut.set(true); resources.start() }
            val maximum = minOf(limits.maxResponseBytes, operation.context.resourceBudget.maxBytes ?: Long.MAX_VALUE)
            if (maximum < 2) throw SearxngFailure(SearxngError.RESPONSE_TOO_LARGE)
            val notBefore = retryNotBefore.get()
            if (clock.nowMillis() < notBefore) throw SearxngFailure(SearxngError.RATE_LIMITED, notBefore)
            val profileLanguage = request.profile.locale.takeIf {
                it.length <= 32 && it.matches(Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*"))
            }?.lowercase(Locale.ROOT) ?: "en"
            val hasHan = request.profile.query.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
            val language = if (emitConfirmedVideoResults && !hasHan) "all" else profileLanguage
            val safeSearch = request.profile.filters.safeSearch
            val key = SearxngCursor.key(endpoint, request.profile.query, language, request.profile.queryKey, limits, safeSearch)
            val page = request.progress?.cursor?.let {
                SearxngCursor.decode(it, key, clock.nowMillis(), limits.maxPages, ::check)
            } ?: 1
            val parameters = linkedMapOf("q" to request.profile.query, "format" to "html", "categories" to "videos",
                "pageno" to page.toString(), "language" to language, "safesearch" to if (safeSearch) "1" else "0")
            // Append only locally selected parameters; retain the configured deployment path verbatim.
            val uri = URI(endpoint.searchUrl + "?" + parameters.entries.joinToString("&") {
                URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
            })
            // Robots lives at the origin root, even when the selected search endpoint is prefixed.
            val robotsUri = URI("https", endpoint.uri.rawAuthority, "/robots.txt", null, null)
            val robots = read(robotsUri, SearxngRequestKind.ROBOTS, minOf(32_768L, maximum - 1), deadline, resources, ::check)
            SearxngRobotsPolicy.requireAllowed(robots, endpoint, uri, ::check)
            check()
            val body = read(uri, SearxngRequestKind.HTML_SEARCH, maximum - robots.size, deadline, resources, ::check)
            val parsed = SearxngHtmlResponseParser.parse(body, endpoint, page, limits.maxCandidates, ::check)
            check()
            val exhausted = !parsed.hasNext || page >= limits.maxPages
            val expires = if (exhausted) null else plus(clock.nowMillis(), SearxngCursor.TTL_MILLIS)
            if (emitConfirmedVideoResults) {
                val blocked = runCatching { blacklistedDomains() }.getOrDefault(emptySet())
                val excluded = runCatching { excludedPageUrls() }.getOrDefault(emptySet())
                val rawQuery = request.profile.query.trim()
                val maxReturn = minOf(limits.maxCandidates, request.maxResultCount.coerceIn(1, 100))
                val directResults = parsed.candidates.mapNotNull { candidate ->
                    val upgraded = when {
                        candidate.pageUrl.startsWith("http://", ignoreCase = true) -> "https://${candidate.pageUrl.substring(7)}"
                        else -> candidate.pageUrl
                    }
                    val safeUrl = SearxngUrlPolicy.httpsCandidate(upgraded) ?: return@mapNotNull null
                    if (blocked.isNotEmpty() && SiteBlacklistPolicy.isBlocked(safeUrl, blocked)) return@mapNotNull null
                    if (excluded.isNotEmpty() && DownloadedPageUrlNormalizer.matches(safeUrl, excluded)) return@mapNotNull null
                    val meta = candidate.sourceReported
                    if (!QueryRelevanceMatcher.titleContainsQuery(meta?.title, rawQuery)) return@mapNotNull null
                    RawVideoResult(
                        pageUrl = safeUrl,
                        videoConfirmed = true,
                        title = meta?.title,
                        sourceName = meta?.sourceName?.removePrefix("www.")?.ifEmpty { meta.sourceName },
                        sourceNamespace = endpoint.id,
                        thumbnailUrl = meta?.reportedThumbnailUrl,
                        durationMs = meta?.reportedDurationMs,
                        description = meta?.description,
                        publishedAtEpochMillis = meta?.reportedPublishedAtEpochMillis,
                        validationLevel = ValidationLevel.STATIC_METADATA,
                        validationConfidence = 80,
                    )
                }.take(maxReturn)
                return ProviderPage(
                    results = directResults,
                    nextCursor = expires?.let { SearxngCursor.encode(page + 1, key, it) },
                    cursorExpiresAtEpochMillis = expires,
                    exhausted = exhausted,
                    responseBytes = robots.size.toLong() + body.size,
                )
            }
            return ProviderPage(candidates = parsed.candidates,
                nextCursor = expires?.let { SearxngCursor.encode(page + 1, key, it) },
                cursorExpiresAtEpochMillis = expires, exhausted = exhausted,
                responseBytes = robots.size.toLong() + body.size)
        } catch (failure: SearxngFailure) {
            if (failure.code == SearxngError.CANCELLED) check()
            throw failure
        } catch (_: Exception) { check(); throw SearxngFailure(SearxngError.SERVICE_ERROR)
        } finally {
            timeout?.cancel(); cancellation?.cancel()
            resources.start(); resources.workerFinished()
        }
    }

    private fun read(uri: URI, kind: SearxngRequestKind, maximum: Long, deadline: Long,
        resources: Resources, check: () -> Unit): ByteArray {
        check()
        val request = SearxngHttpRequest(endpoint, uri, mapOf("Host" to endpoint.uri.host, "Connection" to "close",
            "User-Agent" to SearxngIdentity.USER_AGENT, "Accept" to kind.accept, "Accept-Encoding" to "gzip, identity"),
            deadline, minOf(5000L, deadline - clock.nowMillis()).coerceAtLeast(1).toInt(), maximum, kind)
        var response: SearxngHttpResponse? = null
        val maxRetries = if (emitConfirmedVideoResults) 8 else 0
        for (busyRetry in 0..maxRetries) {
            check()
            val call = transport.create(request)
            resources.register(call)
            check()
            try {
                response = call.execute()
                break
            } catch (busy: SearxngFailure) {
                if (emitConfirmedVideoResults && busy.code == SearxngError.BUSY && busyRetry < maxRetries && deadline - clock.nowMillis() > 500L) {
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
        resources.register(activeResponse)
        SearxngUrlPolicy.requireRequest(endpoint, activeResponse.url, kind)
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
        return SearxngResponseReader.readBody(activeResponse, headers, kind.accept, maximum, check)
    }

    /** Both calls and late responses retain physical ownership until worker and cleanup finish. */
    private class Resources(private val maxCalls: Int = 2, private val release: () -> Unit) {
        private val lock = Any()
        private val calls = arrayListOf<SearxngHttpCall>()
        private val responses = arrayListOf<SearxngHttpResponse>()
        private var closing = false
        private val workerDone = AtomicBoolean(false)
        private val cleanupDone = AtomicBoolean(false)
        private val released = AtomicBoolean(false)
        fun register(call: SearxngHttpCall) {
            val late = synchronized(lock) { if (closing) true else { check(calls.size < maxCalls); calls.add(call); false } }
            if (late) { call.cancel(); throw SearxngFailure(SearxngError.CANCELLED) }
        }
        fun register(response: SearxngHttpResponse) {
            val late = synchronized(lock) { if (closing) true else { check(responses.size < 2); responses.add(response); false } }
            if (late) { response.close(); throw SearxngFailure(SearxngError.CANCELLED) }
        }
        fun start() {
            val owned = synchronized(lock) {
                if (closing) return
                closing = true
                calls.toList() to responses.toList()
            }
            Thread({
                try {
                    owned.first.forEach { try { it.cancel() } catch (_: Exception) { } catch (_: LinkageError) { } }
                    owned.second.forEach { try { it.close() } catch (_: Exception) { } catch (_: LinkageError) { } }
                } finally { cleanupDone.set(true); releaseIfDone() }
            }, "esv-searxng-html-cleanup").apply { isDaemon = true; start() }
        }
        fun workerFinished() { workerDone.set(true); releaseIfDone() }
        private fun releaseIfDone() {
            if (workerDone.get() && cleanupDone.get() && released.compareAndSet(false, true)) release()
        }
    }

    private object HtmlTimer : DiscoveryTimer {
        private val delegate by lazy { JvmDiscoveryTimer() }
        override fun schedule(delayMillis: Long, action: () -> Unit) = delegate.schedule(delayMillis, action)
    }
}
