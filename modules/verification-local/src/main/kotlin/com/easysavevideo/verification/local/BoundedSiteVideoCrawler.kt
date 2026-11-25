package com.easysavevideo.verification.local

import com.easysavevideo.discovery.DownloadedPageUrlNormalizer
import com.easysavevideo.discovery.QueryRelevanceMatcher
import com.easysavevideo.discovery.QueryTerms
import com.easysavevideo.discovery.SiteBlacklistPolicy
import com.easysavevideo.discovery.VerificationOriginPolicy
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.security.MessageDigest
import java.util.Locale
import java.util.PriorityQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

data class CrawledSiteVideo(
    val id: String,
    val pageUrl: String,
    val title: String?,
    val host: String,
    val originHost: String,
    val thumbnailUrl: String?,
    val durationMs: Long?,
    val description: String?,
    val verified: Boolean,
    val fromFriendLink: Boolean,
    val keywordMatched: Boolean,
    val relevanceScore: Int,
) {
    override fun toString(): String = "CrawledSiteVideo([redacted])"
}

enum class SiteCrawlOutcome {
    COMPLETED,
    NO_MATCHES,
    BLACKLISTED,
    ROBOTS_DENIED,
    CHALLENGE_BLOCKED,
    STOPPED,
    FAILED,
}

data class SiteCrawlProgress(
    val pagesScanned: Int,
    val pageBudget: Int,
    val activeHost: String?,
)

data class SiteCrawlBudget(
    val maxPages: Int = BoundedSiteVideoCrawler.MAX_PAGES,
    val maxMainSitePages: Int = BoundedSiteVideoCrawler.MAX_MAIN_SITE_PAGES,
    val roundTimeoutMs: Long = BoundedSiteVideoCrawler.ROUND_TIMEOUT_MS,
) {
    val effectiveMaxPages: Int get() = maxPages.coerceIn(8, 100)
    val effectiveMaxMainSitePages: Int get() = minOf(maxMainSitePages.coerceIn(4, 80), effectiveMaxPages)
    val effectiveRoundTimeoutMs: Long get() = roundTimeoutMs.coerceIn(10_000L, 120_000L)
}

internal enum class CrawlTaskKind { ENTRY, SEARCH_RESULTS, SITE_PAGE, FRIEND_ENTRY, FRIEND_PAGE }

internal data class BoundedCrawlTask(
    val url: String,
    val kind: CrawlTaskKind,
    val originKey: String,
    val priority: Int,
    val sequence: Long,
    val fromFriendLink: Boolean,
    val originHost: String,
    val anchorHint: String? = null,
    val thumbnailHint: String? = null,
)

class SiteCrawlContinuation internal constructor(
    internal val remainingTasks: List<BoundedCrawlTask>,
    internal val scheduledUrls: Set<String>,
    internal val primaryOriginKeys: Set<String>,
    internal val crawlFriendLinks: Boolean,
    internal val keyword: String,
    internal val preParsedTerms: QueryTerms?,
    internal val refusedOrigins: Set<String>,
    internal val totalPagesScannedSoFar: Int,
)

data class SiteCrawlSummary(
    val outcome: SiteCrawlOutcome,
    val pagesScanned: Int,
    val pageBudget: Int,
    val items: List<CrawledSiteVideo>,
    val errorHost: String? = null,
    val hasMorePages: Boolean = false,
    val continuation: SiteCrawlContinuation? = null,
) {
    override fun toString(): String = "SiteCrawlSummary(outcome=$outcome,pages=$pagesScanned/$pageBudget,items=${items.size},more=$hasMorePages)"
}

data class SiteSearchForm(
    val actionUrl: String,
    val queryParam: String,
    val extraParams: Map<String, String> = emptyMap(),
)

/**
 * Bounded on-device site & friend-link crawler reusing Phase 2's static 6-tier HTML parser,
 * charset sniffing, robots cache, and standalone challenge refusal without any CAPTCHA bypass.
 */
class BoundedSiteVideoCrawler private constructor(
    private val fixtureLoopbackOnly: Boolean,
    private val allowLoopbackForDebug: Boolean,
    private val monotonicMillis: () -> Long,
    private val scriptedCallFactory: ((Request) -> Call)?,
) : AutoCloseable {
    constructor(allowLoopbackForDebug: Boolean = false) :
        this(false, allowLoopbackForDebug, { System.nanoTime() / 1_000_000 }, null)

    internal constructor(
        fixtureLoopbackOnly: Boolean = false,
        allowLoopbackForDebug: Boolean = false,
        monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    ) : this(fixtureLoopbackOnly, allowLoopbackForDebug, monotonicMillis, null)

    private val closed = AtomicBoolean(false)
    private val parser = LocalHtmlEvidenceParser()
    private val robotsCache = if (scriptedCallFactory == null && !fixtureLoopbackOnly) LocalRobotsCache.shared else LocalRobotsCache()
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()
    private val workerPool = Executors.newFixedThreadPool(CONCURRENCY) { runnable ->
        Thread(runnable, "esv-mode2-crawler").apply { isDaemon = true }
    }

    private class OriginTrackState {
        val lock = Any()
        var refused = false
        var robotsDenied = false
        var challengeBlocked = false
        var requestFailed = false
    }

    private sealed interface FetchOutcome {
        data class Html(
            val finalUrl: String,
            val document: Document,
        ) : FetchOutcome
        data class Stopped(val reason: FailureReason) : FetchOutcome
    }

    private enum class FailureReason {
        BLACKLISTED,
        ROBOTS_DENIED,
        CHALLENGE_BLOCKED,
        RATE_LIMITED,
        CANCELLED,
        TIMEOUT,
        FAILED,
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeCalls.forEach { call -> try { call.cancel() } catch (_: Exception) { } }
        activeCalls.clear()
        workerPool.shutdownNow()
    }

    fun crawlSite(
        entryUrl: String,
        crawlFriendLinks: Boolean,
        blockedDomains: () -> Set<String>,
        keyword: String = "",
        budget: SiteCrawlBudget = SiteCrawlBudget(),
        excludedPageUrls: () -> Set<String> = { emptySet() },
        cancelled: () -> Boolean = { false },
        onProgress: (SiteCrawlProgress) -> Unit = {},
        onItemFound: (CrawledSiteVideo) -> Unit = {},
    ): SiteCrawlSummary {
        val effectiveBudget = budget.effectiveMaxPages
        if (closed.get() || cancelled()) {
            return SiteCrawlSummary(SiteCrawlOutcome.STOPPED, 0, effectiveBudget, emptyList())
        }
        val normalizedEntry = normalizeTargetHttpUrl(entryUrl) ?: return SiteCrawlSummary(
            SiteCrawlOutcome.FAILED, 0, effectiveBudget, emptyList(), SiteBlacklistPolicy.normalizeHost(entryUrl),
        )
        val initialBlocked = blockedDomains()
        if (SiteBlacklistPolicy.isBlocked(normalizedEntry.toString(), initialBlocked)) {
            return SiteCrawlSummary(
                SiteCrawlOutcome.BLACKLISTED, 0, effectiveBudget, emptyList(),
                SiteBlacklistPolicy.normalizeHost(normalizedEntry.toString()),
            )
        }
        val mainOrigin = originKey(normalizedEntry)
        val mainHost = SiteBlacklistPolicy.normalizeHost(normalizedEntry.toString()) ?: normalizedEntry.host.lowercase(Locale.ROOT)
        val rootUrl = normalizedEntry.newBuilder().encodedPath("/").query(null).fragment(null).build().toString()
        val seeds = buildList {
            add(
                BoundedCrawlTask(
                    url = normalizedEntry.toString(),
                    kind = CrawlTaskKind.ENTRY,
                    originKey = mainOrigin,
                    priority = 10_000,
                    sequence = 0L,
                    fromFriendLink = false,
                    originHost = mainHost,
                ),
            )
            if (normalizedEntry.toString() != rootUrl) {
                add(
                    BoundedCrawlTask(
                        url = rootUrl,
                        kind = CrawlTaskKind.ENTRY,
                        originKey = mainOrigin,
                        priority = 9_500,
                        sequence = 1L,
                        fromFriendLink = false,
                        originHost = mainHost,
                    ),
                )
            }
        }
        return runBoundedCrawl(
            seeds = seeds,
            primaryOriginKeys = setOf(mainOrigin),
            crawlFriendLinks = crawlFriendLinks,
            keyword = keyword,
            budget = budget,
            excludedPageUrls = excludedPageUrls,
            blockedDomains = blockedDomains,
            cancelled = cancelled,
            onProgress = onProgress,
            onItemFound = onItemFound,
        )
    }

    fun continueCrawl(
        continuation: SiteCrawlContinuation,
        blockedDomains: () -> Set<String>,
        budget: SiteCrawlBudget = SiteCrawlBudget(),
        excludedPageUrls: () -> Set<String> = { emptySet() },
        cancelled: () -> Boolean = { false },
        onProgress: (SiteCrawlProgress) -> Unit = {},
        onItemFound: (CrawledSiteVideo) -> Unit = {},
    ): SiteCrawlSummary {
        val baseScanned = continuation.totalPagesScannedSoFar
        val roundBudget = budget.effectiveMaxPages
        if (closed.get() || cancelled()) {
            return SiteCrawlSummary(
                outcome = SiteCrawlOutcome.STOPPED,
                pagesScanned = baseScanned,
                pageBudget = baseScanned + roundBudget,
                items = emptyList(),
            )
        }
        if (continuation.remainingTasks.isEmpty()) {
            return SiteCrawlSummary(
                outcome = SiteCrawlOutcome.NO_MATCHES,
                pagesScanned = baseScanned,
                pageBudget = baseScanned,
                items = emptyList(),
            )
        }
        return runBoundedCrawl(
            seeds = emptyList(),
            primaryOriginKeys = continuation.primaryOriginKeys,
            crawlFriendLinks = continuation.crawlFriendLinks,
            keyword = continuation.keyword,
            preParsedTerms = continuation.preParsedTerms,
            budget = budget,
            excludedPageUrls = excludedPageUrls,
            initialContinuation = continuation,
            blockedDomains = blockedDomains,
            cancelled = cancelled,
            onProgress = onProgress,
            onItemFound = onItemFound,
        )
    }

    fun searchSitesWithKeyword(
        siteRootUrls: List<String>,
        keyword: String,
        crawlFriendLinks: Boolean,
        blockedDomains: () -> Set<String>,
        budget: SiteCrawlBudget = SiteCrawlBudget(),
        excludedPageUrls: () -> Set<String> = { emptySet() },
        cancelled: () -> Boolean = { false },
        onProgress: (SiteCrawlProgress) -> Unit = {},
        onItemFound: (CrawledSiteVideo) -> Unit = {},
    ): SiteCrawlSummary {
        val effectiveBudget = budget.effectiveMaxPages
        if (closed.get() || cancelled()) {
            return SiteCrawlSummary(SiteCrawlOutcome.STOPPED, 0, effectiveBudget, emptyList())
        }
        val terms = QueryRelevanceMatcher.parseQueryTerms(keyword)
            ?: return SiteCrawlSummary(SiteCrawlOutcome.NO_MATCHES, 0, effectiveBudget, emptyList())
        val blocked = blockedDomains()
        val seeds = mutableListOf<BoundedCrawlTask>()
        val primaryOrigins = linkedSetOf<String>()
        var seq = 0L
        for (rawRoot in siteRootUrls.distinct()) {
            val httpUrl = normalizeTargetHttpUrl(rawRoot) ?: continue
            if (SiteBlacklistPolicy.isBlocked(httpUrl.toString(), blocked)) continue
            val origin = originKey(httpUrl)
            if (!primaryOrigins.add(origin)) continue
            val host = SiteBlacklistPolicy.normalizeHost(httpUrl.toString()) ?: httpUrl.host.lowercase(Locale.ROOT)
            seeds += BoundedCrawlTask(
                url = httpUrl.toString(),
                kind = CrawlTaskKind.ENTRY,
                originKey = origin,
                priority = 10_000 - seeds.size * 50,
                sequence = seq++,
                fromFriendLink = false,
                originHost = host,
            )
            if (primaryOrigins.size >= MAX_KEYWORD_SITES) break
        }
        if (seeds.isEmpty()) {
            return SiteCrawlSummary(SiteCrawlOutcome.NO_MATCHES, 0, effectiveBudget, emptyList())
        }
        return runBoundedCrawl(
            seeds = seeds,
            primaryOriginKeys = primaryOrigins,
            crawlFriendLinks = crawlFriendLinks,
            keyword = terms.normQuery,
            preParsedTerms = terms,
            budget = budget,
            excludedPageUrls = excludedPageUrls,
            blockedDomains = blockedDomains,
            cancelled = cancelled,
            onProgress = onProgress,
            onItemFound = onItemFound,
        )
    }

    /** Extracts GET search forms with recognizable search query parameters (excludes login/POST forms). */
    fun extractSearchForms(
        document: Document,
        pageUrl: String,
        blockedDomains: Set<String> = emptySet(),
    ): List<SiteSearchForm> {
        val baseUri = try { URI(pageUrl) } catch (_: Exception) { return emptyList() }
        val baseOrigin = normalizeTargetHttpUrl(pageUrl)?.let(::originKey) ?: return emptyList()
        val forms = mutableListOf<SiteSearchForm>()
        for (form in document.select("form").take(16)) {
            val method = form.attr("method").trim().lowercase(Locale.ROOT)
            if (method.isNotEmpty() && method != "get") continue
            if (form.selectFirst("input[type=password]") != null) continue

            val rawAction = form.attr("action").trim()
            val resolvedAction = if (rawAction.isEmpty()) {
                pageUrl
            } else {
                try {
                    baseUri.resolve(rawAction).toString()
                } catch (_: Exception) {
                    continue
                }
            }
            val actionHttp = normalizeTargetHttpUrl(resolvedAction) ?: continue
            if (originKey(actionHttp) != baseOrigin) continue
            if (SiteBlacklistPolicy.isBlocked(actionHttp.toString(), blockedDomains)) continue

            val extraParams = linkedMapOf<String, String>()
            var chosenQueryParam: String? = null
            var chosenRank = Int.MIN_VALUE

            val formCue = (
                form.attr("role") + " " + form.id() + " " + form.className() + " " + rawAction
                ).lowercase(Locale.ROOT)
            val formLooksSearch = "search" in formCue || "query" in formCue || "/so" in formCue || "find" in formCue

            for (input in form.select("input").take(32)) {
                if (input.hasAttr("disabled")) continue
                val name = input.attr("name").trim()
                if (name.isEmpty() || name.length > 64) continue
                val type = input.attr("type").trim().lowercase(Locale.ROOT)
                if (type == "hidden") {
                    if (extraParams.size < 8) {
                        val value = input.attr("value")
                        if (value.length <= 256) extraParams[name] = value
                    }
                    continue
                }
                if (type !in setOf("", "text", "search")) continue

                val lowerName = name.lowercase(Locale.ROOT)
                val paramIndex = SEARCH_PARAM_PRIORITY.indexOf(lowerName)
                val inputCue = (
                    input.attr("placeholder") + " " + input.attr("aria-label") + " " +
                        input.id() + " " + input.className()
                    ).lowercase(Locale.ROOT)
                val inputLooksSearch = type == "search" ||
                    "search" in inputCue || "keyword" in inputCue || "query" in inputCue ||
                    "搜" in inputCue || "关键词" in inputCue

                val rank = when {
                    paramIndex >= 0 -> 100 - paramIndex + if (type == "search") 20 else 0
                    inputLooksSearch -> 50
                    formLooksSearch -> 25
                    else -> Int.MIN_VALUE
                }
                if (rank > chosenRank) {
                    chosenRank = rank
                    chosenQueryParam = name
                }
            }
            if (chosenQueryParam != null) {
                forms += SiteSearchForm(
                    actionUrl = actionHttp.newBuilder().fragment(null).build().toString(),
                    queryParam = chosenQueryParam,
                    extraParams = extraParams,
                )
            }
        }
        return forms
    }

    private fun buildSearchUrl(form: SiteSearchForm, keyword: String): String? {
        val base = try { form.actionUrl.toHttpUrl() } catch (_: Exception) { return null }
        val builder = base.newBuilder()
        form.extraParams.forEach { (k, v) -> builder.setQueryParameter(k, v) }
        builder.setQueryParameter(form.queryParam, keyword)
        return builder.build().toString()
    }

    private fun runBoundedCrawl(
        seeds: List<BoundedCrawlTask>,
        primaryOriginKeys: Set<String>,
        crawlFriendLinks: Boolean,
        keyword: String,
        preParsedTerms: QueryTerms? = if (keyword.isNotBlank()) QueryRelevanceMatcher.parseQueryTerms(keyword) else null,
        budget: SiteCrawlBudget = SiteCrawlBudget(),
        excludedPageUrls: () -> Set<String> = { emptySet() },
        initialContinuation: SiteCrawlContinuation? = null,
        blockedDomains: () -> Set<String>,
        cancelled: () -> Boolean,
        onProgress: (SiteCrawlProgress) -> Unit,
        onItemFound: (CrawledSiteVideo) -> Unit,
    ): SiteCrawlSummary {
        val roundMaxPages = budget.effectiveMaxPages
        val roundMaxMainSitePages = budget.effectiveMaxMainSitePages
        val deadlineMs = monotonicMillis() + budget.effectiveRoundTimeoutMs
        val baseScanned = initialContinuation?.totalPagesScannedSoFar ?: 0
        val totalBudget = baseScanned + roundMaxPages
        val lock = Object()
        val queue = PriorityQueue<BoundedCrawlTask>(compareByDescending<BoundedCrawlTask> { it.priority }.thenBy { it.sequence })
        val scheduledUrls = hashSetOf<String>()
        var nextSequence = seeds.size.toLong()
        var inFlight = 0
        var totalReserved = 0
        val perMainOriginReserved = hashMapOf<String, Int>()
        val friendOriginOrder = linkedSetOf<String>()
        val perFriendOriginReserved = hashMapOf<String, Int>()
        val pagesScanned = AtomicInteger(0)
        val itemsById = linkedMapOf<String, CrawledSiteVideo>()
        val originStates = ConcurrentHashMap<String, OriginTrackState>()
        val refusedOrigins = ConcurrentHashMap.newKeySet<String>()
        val sessionCalls = ConcurrentHashMap.newKeySet<Call>()

        fun stateFor(origin: String): OriginTrackState = originStates.computeIfAbsent(origin) { OriginTrackState() }
        fun shouldStop(): Boolean = closed.get() || cancelled() || monotonicMillis() >= deadlineMs

        synchronized(lock) {
            if (initialContinuation != null) {
                scheduledUrls.addAll(initialContinuation.scheduledUrls)
                refusedOrigins.addAll(initialContinuation.refusedOrigins)
                initialContinuation.remainingTasks.forEach { task ->
                    queue.add(task)
                    nextSequence = maxOf(nextSequence, task.sequence + 1L)
                }
            }
            seeds.forEach { seed ->
                if (scheduledUrls.add(seed.url)) queue.add(seed)
            }
        }

        fun tryEnqueue(task: BoundedCrawlTask) {
            synchronized(lock) {
                if (shouldStop()) return
                if (SiteBlacklistPolicy.isBlocked(task.url, blockedDomains())) return
                if (task.originKey in refusedOrigins) return
                if (!scheduledUrls.add(task.url)) return
                queue.add(task)
                lock.notifyAll()
            }
        }

        fun tryReserveTask(): BoundedCrawlTask? = synchronized(lock) {
            while (!shouldStop()) {
                if (totalReserved >= roundMaxPages) return@synchronized null
                var picked: BoundedCrawlTask? = null
                while (queue.isNotEmpty()) {
                    val candidate = queue.poll()
                    val blocked = blockedDomains()
                    if (SiteBlacklistPolicy.isBlocked(candidate.url, blocked) || candidate.originKey in refusedOrigins) {
                        continue
                    }
                    if (!candidate.fromFriendLink) {
                        val mainCount = perMainOriginReserved[candidate.originKey] ?: 0
                        if (mainCount >= roundMaxMainSitePages) continue
                        perMainOriginReserved[candidate.originKey] = mainCount + 1
                        totalReserved++
                        picked = candidate
                        break
                    } else {
                        if (!crawlFriendLinks) continue
                        val knownFriend = candidate.originKey in friendOriginOrder
                        if (!knownFriend && friendOriginOrder.size >= MAX_FRIEND_SITES) continue
                        val friendCount = perFriendOriginReserved[candidate.originKey] ?: 0
                        if (friendCount >= MAX_FRIEND_SITE_PAGES) continue
                        friendOriginOrder += candidate.originKey
                        perFriendOriginReserved[candidate.originKey] = friendCount + 1
                        totalReserved++
                        picked = candidate
                        break
                    }
                }
                if (picked != null) {
                    inFlight++
                    return@synchronized picked
                }
                if (inFlight == 0) return@synchronized null
                val waitMs = minOf(50L, (deadlineMs - monotonicMillis()).coerceAtLeast(1L))
                try {
                    lock.wait(waitMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@synchronized null
                }
            }
            null
        }

        fun runWorker() {
            while (!shouldStop()) {
                val task = tryReserveTask() ?: break
                val taskHost = SiteBlacklistPolicy.normalizeHost(task.url) ?: task.originHost
                try {
                    val outcome = fetchHtml(
                        targetUrl = task.url,
                        deadlineMs = deadlineMs,
                        blockedDomains = blockedDomains,
                        refusedOrigins = refusedOrigins,
                        sessionCalls = sessionCalls,
                        cancelled = cancelled,
                    )
                    val scanned = pagesScanned.incrementAndGet()
                    safeInvoke { onProgress(SiteCrawlProgress(baseScanned + scanned, totalBudget, taskHost)) }

                    when (outcome) {
                        is FetchOutcome.Stopped -> {
                            val track = stateFor(task.originKey)
                            synchronized(track.lock) {
                                when (outcome.reason) {
                                    FailureReason.ROBOTS_DENIED -> track.robotsDenied = true
                                    FailureReason.CHALLENGE_BLOCKED -> {
                                        track.challengeBlocked = true
                                        refusedOrigins += task.originKey
                                    }
                                    FailureReason.RATE_LIMITED -> {
                                        track.requestFailed = true
                                        refusedOrigins += task.originKey
                                    }
                                    FailureReason.BLACKLISTED, FailureReason.CANCELLED -> Unit
                                    FailureReason.TIMEOUT, FailureReason.FAILED -> track.requestFailed = true
                                }
                            }
                        }
                        is FetchOutcome.Html -> {
                            val finalUrl = outcome.finalUrl
                            if (SiteBlacklistPolicy.isBlocked(finalUrl, blockedDomains())) continue
                            val doc = outcome.document
                            if (parser.isStandaloneChallenge(doc)) {
                                refusedOrigins += task.originKey
                                val track = stateFor(task.originKey)
                                synchronized(track.lock) { track.challengeBlocked = true }
                                continue
                            }

                            val videoItem = classifyVideoPage(
                                document = doc,
                                finalUrl = finalUrl,
                                originHost = task.originHost,
                                fromFriendLink = task.fromFriendLink,
                                anchorHint = task.anchorHint,
                                thumbnailHint = task.thumbnailHint,
                                terms = preParsedTerms,
                            )
                            if (videoItem != null &&
                                !SiteBlacklistPolicy.isBlocked(videoItem.pageUrl, blockedDomains()) &&
                                !DownloadedPageUrlNormalizer.matches(videoItem.pageUrl, excludedPageUrls())
                            ) {
                                val isNew = synchronized(lock) {
                                    val prev = itemsById[videoItem.id]
                                    if (prev == null || (!prev.verified && videoItem.verified) || videoItem.relevanceScore > prev.relevanceScore) {
                                        itemsById[videoItem.id] = videoItem
                                        true
                                    } else false
                                }
                                if (isNew) {
                                    safeInvoke { onItemFound(videoItem) }
                                }
                            }

                            val currentSeqStart: Long
                            synchronized(lock) {
                                currentSeqStart = nextSequence
                                nextSequence += 256L
                            }
                            var localSeq = currentSeqStart

                            // If keyword search & entry page, discover GET <form> search endpoints.
                            if (preParsedTerms != null && task.kind == CrawlTaskKind.ENTRY && !task.fromFriendLink) {
                                val forms = extractSearchForms(doc, finalUrl, blockedDomains())
                                for (form in forms.take(2)) {
                                    val searchUrl = buildSearchUrl(form, keyword) ?: continue
                                    val searchHttp = normalizeTargetHttpUrl(searchUrl) ?: continue
                                    tryEnqueue(
                                        BoundedCrawlTask(
                                            url = searchHttp.toString(),
                                            kind = CrawlTaskKind.SEARCH_RESULTS,
                                            originKey = originKey(searchHttp),
                                            priority = 9_200,
                                            sequence = localSeq++,
                                            fromFriendLink = false,
                                            originHost = task.originHost,
                                        ),
                                    )
                                }
                            }

                            // Extract same-origin video / navigation links.
                            if (task.kind != CrawlTaskKind.FRIEND_PAGE || videoItem == null) {
                                val sameSiteLinks = extractSameSiteLinks(
                                    document = doc,
                                    basePageUrl = finalUrl,
                                    expectedOriginKey = task.originKey,
                                    terms = preParsedTerms,
                                    fromSearchForm = task.kind == CrawlTaskKind.SEARCH_RESULTS,
                                    blockedDomains = blockedDomains(),
                                    limit = if (task.fromFriendLink) 4 else 24,
                                )
                                for (link in sameSiteLinks) {
                                    val basePriority = when {
                                        task.kind == CrawlTaskKind.SEARCH_RESULTS -> 8_000
                                        task.fromFriendLink -> 1_500
                                        else -> 4_000
                                    }
                                    tryEnqueue(
                                        BoundedCrawlTask(
                                            url = link.url,
                                            kind = if (task.fromFriendLink) CrawlTaskKind.FRIEND_PAGE else CrawlTaskKind.SITE_PAGE,
                                            originKey = task.originKey,
                                            priority = basePriority + link.score,
                                            sequence = localSeq++,
                                            fromFriendLink = task.fromFriendLink,
                                            originHost = task.originHost,
                                            anchorHint = link.anchorHint,
                                            thumbnailHint = link.thumbnailHint,
                                        ),
                                    )
                                }
                            }

                            // Extract friend links (1 hop from main site only, never recursively from friend sites).
                            if (crawlFriendLinks && !task.fromFriendLink && task.kind == CrawlTaskKind.ENTRY) {
                                val friendLinks = SiteFriendLinkExtractor.extract(
                                    document = doc,
                                    basePageUrl = finalUrl,
                                    blockedDomains = blockedDomains(),
                                    maxLinks = MAX_FRIEND_SITES * 2,
                                )
                                for ((idx, friend) in friendLinks.withIndex()) {
                                    val friendHttp = normalizeTargetHttpUrl(friend.rootUrl) ?: continue
                                    val fOrigin = originKey(friendHttp)
                                    if (fOrigin in primaryOriginKeys) continue
                                    val anchorBoost = if (preParsedTerms != null && friend.anchorText != null) {
                                        QueryRelevanceMatcher.scoreTitle(friend.anchorText, preParsedTerms)
                                    } else 0
                                    tryEnqueue(
                                        BoundedCrawlTask(
                                            url = friendHttp.toString(),
                                            kind = CrawlTaskKind.FRIEND_ENTRY,
                                            originKey = fOrigin,
                                            priority = 2_500 + anchorBoost - idx,
                                            sequence = localSeq++,
                                            fromFriendLink = true,
                                            originHost = task.originHost,
                                            anchorHint = friend.anchorText,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                } finally {
                    synchronized(lock) {
                        inFlight--
                        lock.notifyAll()
                    }
                }
            }
        }

        val futures = (0 until CONCURRENCY).map {
            workerPool.submit { runWorker() }
        }
        while (futures.any { !it.isDone }) {
            if (shouldStop()) {
                synchronized(lock) { lock.notifyAll() }
                sessionCalls.forEach { call -> try { call.cancel() } catch (_: Exception) { } }
                break
            }
            try {
                Thread.sleep(25L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                sessionCalls.forEach { call -> try { call.cancel() } catch (_: Exception) { } }
                break
            }
        }
        futures.forEach { future ->
            try {
                val remainingMs = (deadlineMs - monotonicMillis()).coerceAtLeast(50L) + 500L
                if (shouldStop()) future.cancel(true)
                else future.get(remainingMs, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                future.cancel(true)
            }
        }

        val finalBlocked = blockedDomains()
        val finalExcluded = excludedPageUrls()
        val finalItems = synchronized(lock) {
            itemsById.values
                .filterNot {
                    SiteBlacklistPolicy.isBlocked(it.pageUrl, finalBlocked) ||
                        SiteBlacklistPolicy.isBlocked(it.host, finalBlocked) ||
                        DownloadedPageUrlNormalizer.matches(it.pageUrl, finalExcluded)
                }
                .sortedWith(
                    compareByDescending<CrawledSiteVideo> { it.relevanceScore }
                        .thenByDescending { it.verified }
                        .thenBy { it.fromFriendLink },
                )
        }
        val totalScanned = baseScanned + pagesScanned.get()
        val nextContinuation = if (!cancelled() && !closed.get()) {
            synchronized(lock) {
                val remaining = buildList {
                    while (queue.isNotEmpty()) {
                        val candidate = queue.poll()
                        if (SiteBlacklistPolicy.isBlocked(candidate.url, finalBlocked) ||
                            candidate.originKey in refusedOrigins ||
                            (candidate.fromFriendLink && !crawlFriendLinks)
                        ) {
                            continue
                        }
                        add(candidate)
                        if (size >= MAX_CONTINUATION_FRONTIER) break
                    }
                }
                if (remaining.isEmpty()) null else SiteCrawlContinuation(
                    remainingTasks = remaining,
                    scheduledUrls = scheduledUrls.toSet(),
                    primaryOriginKeys = primaryOriginKeys,
                    crawlFriendLinks = crawlFriendLinks,
                    keyword = keyword,
                    preParsedTerms = preParsedTerms,
                    refusedOrigins = refusedOrigins.toSet(),
                    totalPagesScannedSoFar = totalScanned,
                )
            }
        } else null

        val primaryStates = primaryOriginKeys.mapNotNull { originStates[it] }
        val primaryRobotsDenied = primaryStates.isNotEmpty() && primaryStates.all { synchronized(it.lock) { it.robotsDenied } }
        val primaryChallengeBlocked = primaryStates.any { synchronized(it.lock) { it.challengeBlocked } }
        val primaryFailed = primaryStates.isNotEmpty() && primaryStates.all { synchronized(it.lock) { it.requestFailed } }
        val primaryErrorHost = primaryOriginKeys.firstOrNull()?.let { key ->
            (seeds.firstOrNull { it.originKey == key } ?: initialContinuation?.remainingTasks?.firstOrNull { it.originKey == key })
                ?.let { SiteBlacklistPolicy.normalizeHost(it.url) }
        }

        val outcome = when {
            cancelled() || closed.get() -> SiteCrawlOutcome.STOPPED
            finalItems.isNotEmpty() -> SiteCrawlOutcome.COMPLETED
            primaryChallengeBlocked -> SiteCrawlOutcome.CHALLENGE_BLOCKED
            primaryRobotsDenied -> SiteCrawlOutcome.ROBOTS_DENIED
            primaryFailed -> SiteCrawlOutcome.FAILED
            else -> SiteCrawlOutcome.NO_MATCHES
        }
        return SiteCrawlSummary(
            outcome = outcome,
            pagesScanned = totalScanned,
            pageBudget = totalBudget,
            items = finalItems,
            errorHost = if (outcome in setOf(SiteCrawlOutcome.ROBOTS_DENIED, SiteCrawlOutcome.CHALLENGE_BLOCKED, SiteCrawlOutcome.FAILED)) primaryErrorHost else null,
            hasMorePages = nextContinuation != null,
            continuation = nextContinuation,
        )
    }

    private fun classifyVideoPage(
        document: Document,
        finalUrl: String,
        originHost: String,
        fromFriendLink: Boolean,
        anchorHint: String?,
        thumbnailHint: String? = null,
        terms: QueryTerms?,
    ): CrawledSiteVideo? {
        val pageHost = SiteBlacklistPolicy.normalizeHost(finalUrl) ?: return null
        val evidence = parser.parseDocument(document, finalUrl)
        val raw = evidence?.raw
        if (raw != null && raw.videoConfirmed) {
            val effectiveTitle = resolveTitle(raw.title, document, finalUrl, anchorHint)
            val description = raw.description
            val scoreAndHit = scoreForKeyword(effectiveTitle, description, finalUrl, terms)
            if (terms != null && !scoreAndHit.first) return null
            val relevance = scoreAndHit.second + 20 + if (!fromFriendLink) 5 else 0
            val resolvedThumb = raw.thumbnailUrl?.takeIf { it.isNotBlank() }
                ?: extractOgThumbnail(document, finalUrl)
                ?: thumbnailHint
            return CrawledSiteVideo(
                id = stableVideoId(finalUrl),
                pageUrl = finalUrl,
                title = effectiveTitle,
                host = pageHost,
                originHost = originHost,
                thumbnailUrl = resolvedThumb,
                durationMs = raw.durationMs,
                description = description,
                verified = true,
                fromFriendLink = fromFriendLink,
                keywordMatched = scoreAndHit.first,
                relevanceScore = relevance,
            )
        }

        if (!isProbableJsVideoPage(document, finalUrl)) return null
        val title = resolveTitle(null, document, finalUrl, anchorHint)
        val description = extractMetaDescription(document)
        val thumbnailUrl = extractOgThumbnail(document, finalUrl) ?: thumbnailHint
        val durationMs = extractOgDurationMs(document)
        val scoreAndHit = scoreForKeyword(title, description, finalUrl, terms)
        if (terms != null && !scoreAndHit.first) return null
        val relevance = scoreAndHit.second + if (!fromFriendLink) 5 else 0
        return CrawledSiteVideo(
            id = stableVideoId(finalUrl),
            pageUrl = finalUrl,
            title = title,
            host = pageHost,
            originHost = originHost,
            thumbnailUrl = thumbnailUrl,
            durationMs = durationMs,
            description = description,
            verified = false,
            fromFriendLink = fromFriendLink,
            keywordMatched = scoreAndHit.first,
            relevanceScore = relevance,
        )
    }

    private fun isProbableJsVideoPage(document: Document, finalUrl: String): Boolean {
        val uri = try { URI(finalUrl) } catch (_: Exception) { return false }
        val path = uri.rawPath.orEmpty().lowercase(Locale.ROOT)
        val query = uri.rawQuery.orEmpty().lowercase(Locale.ROOT)
        val segments = path.split('/').filter { it.isNotEmpty() }

        if (segments.any { it in LISTING_OR_NON_VIDEO_SEGMENTS }) return false

        val hasVideoQueryId = query.split('&').any { param ->
            val k = param.substringBefore('=')
            val v = param.substringAfter('=', "")
            k in VIDEO_QUERY_KEYS && v.isNotEmpty()
        }
        val isRoot = path.isEmpty() || path == "/" || path in HOME_INDEX_PATHS
        if (isRoot && !hasVideoQueryId) return false

        val hasWatchPath = (segments.size >= 2 && segments.any { it in WATCH_PATH_SEGMENTS }) ||
            (segments.size == 1 && hasVideoQueryId && segments.first() in WATCH_PATH_SEGMENTS) ||
            hasVideoQueryId
        val hasPlayerContainer = document.selectFirst(PLAYER_CONTAINER_SELECTOR) != null
        val ogType = document.selectFirst("meta[property=og:type]")?.attr("content")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val hasOgVideo = ogType.startsWith("video")
        val hasOgThumb = document.selectFirst("meta[property=og:image], meta[property=og:image:secure_url], meta[name=twitter:image]") != null
        val hasTitle = !extractDocumentTitle(document).isNullOrBlank()

        // Guard against directory/index pages masquerading as watch pages.
        val watchLinksCount = document.select("a[href]").take(60).count { a ->
            val href = a.attr("href").lowercase(Locale.ROOT)
            WATCH_URL_HINTS.any { it in href }
        }
        val looksLikeListing = watchLinksCount >= 6 && !hasPlayerContainer

        if (looksLikeListing) return false
        if (hasWatchPath && (hasPlayerContainer || hasOgVideo || (hasOgThumb && hasTitle))) return true
        if (hasPlayerContainer && hasTitle && !isRoot) return true
        return false
    }

    private fun resolveTitle(
        parsedTitle: String?,
        document: Document,
        finalUrl: String,
        anchorHint: String?,
    ): String? {
        val docTitle = parsedTitle ?: extractDocumentTitle(document)
        val cleanDoc = docTitle?.trim()?.takeIf { it.isNotEmpty() }?.take(512)
        if (cleanDoc != null && !isGenericTitle(cleanDoc, finalUrl)) return cleanDoc
        return anchorHint?.trim()?.takeIf { it.isNotEmpty() }?.take(512) ?: cleanDoc
    }

    private fun isGenericTitle(title: String, pageUrl: String): Boolean {
        val norm = QueryRelevanceMatcher.normalizeText(title)
        if (norm in GENERIC_TITLES) return true
        val host = SiteBlacklistPolicy.normalizeHost(pageUrl)
        return host != null && (norm == host || norm == "www.$host")
    }

    private fun extractDocumentTitle(document: Document): String? {
        val og = document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
        if (!og.isNullOrEmpty()) return og
        val tw = document.selectFirst("meta[name=twitter:title]")?.attr("content")?.trim()
        if (!tw.isNullOrEmpty()) return tw
        val h1 = document.selectFirst("main h1, h1")?.text()?.trim()
        if (!h1.isNullOrEmpty()) return h1
        return document.title().trim().takeIf { it.isNotEmpty() }
    }

    private fun extractMetaDescription(document: Document): String? {
        val meta = document.selectFirst("meta[name=description], meta[property=og:description], meta[name=twitter:description]")
            ?.attr("content")?.trim()
        return meta?.takeIf { it.isNotEmpty() }?.take(1024)
    }

    private fun extractOgThumbnail(document: Document, baseUrl: String): String? {
        val baseUri = try { URI(baseUrl) } catch (_: Exception) { return null }
        val metaCandidates = listOf(
            document.selectFirst("meta[property=og:image:secure_url]")?.attr("content"),
            document.selectFirst("meta[property=og:image:url]")?.attr("content"),
            document.selectFirst("meta[property=og:image]")?.attr("content"),
            document.selectFirst("meta[name=twitter:image]")?.attr("content"),
            document.selectFirst("meta[name=twitter:image:src]")?.attr("content"),
            document.selectFirst("link[rel=image_src]")?.attr("href"),
            document.selectFirst("video[poster]")?.attr("poster"),
        )
        for (raw in metaCandidates) {
            resolveValidThumbnailUrl(raw, baseUri)?.let { return it }
        }
        for (script in document.select("script[type=application/ld+json]").take(8)) {
            val match = JSON_LD_THUMB_REGEX.find(script.data()) ?: continue
            resolveValidThumbnailUrl(match.groupValues[1], baseUri)?.let { return it }
        }
        for (img in document.select("main img, article img, [class*=player] img, [class*=video] img, body img").take(24)) {
            if (img.parents().any { it.tagName().lowercase(Locale.ROOT) in CHROME_CONTAINER_TAGS }) continue
            val candidate = THUMB_IMG_ATTRS.firstNotNullOfOrNull { attr ->
                resolveValidThumbnailUrl(img.attr(attr), baseUri, img)
            }
            if (candidate != null) return candidate
        }
        return null
    }

    private fun extractAnchorThumbnailHint(anchor: Element, baseUri: URI): String? {
        val directImgs = anchor.select("img").take(4)
        for (img in directImgs) {
            THUMB_IMG_ATTRS.firstNotNullOfOrNull { attr ->
                resolveValidThumbnailUrl(img.attr(attr), baseUri, img)
            }?.let { return it }
        }
        val parent = anchor.parent()
        if (parent != null && parent.select("a[href]").size <= 3) {
            for (img in parent.select("img").take(4)) {
                THUMB_IMG_ATTRS.firstNotNullOfOrNull { attr ->
                    resolveValidThumbnailUrl(img.attr(attr), baseUri, img)
                }?.let { return it }
            }
        }
        return null
    }

    private fun resolveValidThumbnailUrl(raw: String?, baseUri: URI, img: Element? = null): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= 2048 } ?: return null
        val lowerRaw = trimmed.lowercase(Locale.ROOT)
        if (lowerRaw.startsWith("data:") || lowerRaw.startsWith("javascript:") ||
            lowerRaw.startsWith("blob:") || lowerRaw.startsWith("about:")) {
            return null
        }
        if (img != null) {
            val w = img.attr("width").trim().removeSuffix("px").toIntOrNull()
            val h = img.attr("height").trim().removeSuffix("px").toIntOrNull()
            if ((w != null && w in 1..40) || (h != null && h in 1..40)) return null
        }
        val resolved = try { baseUri.resolve(trimmed).toString().substringBefore('#') } catch (_: Exception) { return null }
        val http = normalizeTargetHttpUrl(resolved) ?: return null
        val pathLower = http.encodedPath.lowercase(Locale.ROOT)
        if (pathLower.endsWith(".svg") || pathLower.endsWith(".ico")) return null
        val cue = buildString {
            append(pathLower)
            if (img != null) {
                append(' ')
                append(img.className().lowercase(Locale.ROOT))
                append(' ')
                append(img.id().lowercase(Locale.ROOT))
            }
        }
        if (EXCLUDED_THUMB_TOKENS.any { it in cue }) return null
        return http.toString()
    }

    private fun extractOgDurationMs(document: Document): Long? {
        val raw = document.selectFirst("meta[property=video:duration], meta[property=og:video:duration]")
            ?.attr("content")?.trim() ?: return null
        val seconds = raw.toDoubleOrNull() ?: return null
        if (!seconds.isFinite() || seconds <= 0.0 || seconds > 365.0 * 86_400.0) return null
        return (seconds * 1000.0).toLong().takeIf { it > 0L }
    }

    private fun scoreForKeyword(
        title: String?,
        description: String?,
        pageUrl: String,
        terms: QueryTerms?,
    ): Pair<Boolean, Int> {
        if (terms == null) return false to 0
        val hits = QueryRelevanceMatcher.countKeywordHits(title, description, pageUrl, terms)
        val score = QueryRelevanceMatcher.scoreTitleAndDescription(title, description, terms) +
            QueryRelevanceMatcher.scoreUrlSlug(pageUrl, terms)
        return (hits > 0 && score > 0) to score
    }

    private data class ScoredLink(
        val url: String,
        val score: Int,
        val anchorHint: String?,
        val thumbnailHint: String? = null,
    )

    private fun extractSameSiteLinks(
        document: Document,
        basePageUrl: String,
        expectedOriginKey: String,
        terms: QueryTerms?,
        fromSearchForm: Boolean,
        blockedDomains: Set<String>,
        limit: Int,
    ): List<ScoredLink> {
        val baseUri = try { URI(basePageUrl) } catch (_: Exception) { return emptyList() }
        val seen = linkedMapOf<String, ScoredLink>()
        for (anchor in document.select("a[href]").take(256)) {
            val rawHref = anchor.attr("href").trim()
            if (rawHref.isEmpty() || rawHref.startsWith("#")) continue
            val resolved = try { baseUri.resolve(rawHref).toString().substringBefore('#') } catch (_: Exception) { continue }
            val http = normalizeTargetHttpUrl(resolved) ?: continue
            if (originKey(http) != expectedOriginKey) continue
            val normalizedUrl = http.newBuilder().fragment(null).build().toString()
            if (normalizedUrl == basePageUrl) continue
            if (SiteBlacklistPolicy.isBlocked(normalizedUrl, blockedDomains)) continue

            val path = http.encodedPath.lowercase(Locale.ROOT)
            if (EXCLUDED_ASSET_EXTENSIONS.any { path.endsWith(it) }) continue
            val segments = path.split('/').filter { it.isNotEmpty() }
            if (segments.any { it in LINK_SKIP_SEGMENTS }) continue

            val anchorText = anchor.text().trim().replace(Regex("\\s+"), " ").take(120)
            val titleAttr = anchor.attr("title").trim().replace(Regex("\\s+"), " ").take(120)
            val hint = anchorText.ifEmpty { titleAttr.ifEmpty { null } }
            val thumbHint = extractAnchorThumbnailHint(anchor, baseUri)
            val hasWatchPattern = WATCH_URL_HINTS.any { it in path } ||
                http.queryParameterNames.any { it.lowercase(Locale.ROOT) in VIDEO_QUERY_KEYS }

            var score = 0
            if (hasWatchPattern) score += 250
            if (terms != null) {
                val kwScore = QueryRelevanceMatcher.scoreTitle(hint, terms) +
                    QueryRelevanceMatcher.scoreUrlSlug(normalizedUrl, terms)
                val kwHits = QueryRelevanceMatcher.countKeywordHits(hint, null, normalizedUrl, terms)
                if (kwHits > 0) score += 500 + kwScore
                else if (fromSearchForm && !hasWatchPattern) continue
            }
            if (!fromSearchForm && !hasWatchPattern && segments.size > 2) continue

            val existing = seen[normalizedUrl]
            if (existing == null) {
                seen[normalizedUrl] = ScoredLink(normalizedUrl, score, hint, thumbHint)
            } else if (score > existing.score) {
                seen[normalizedUrl] = ScoredLink(
                    normalizedUrl,
                    score,
                    hint ?: existing.anchorHint,
                    thumbHint ?: existing.thumbnailHint,
                )
            } else if (existing.thumbnailHint == null && thumbHint != null) {
                seen[normalizedUrl] = existing.copy(thumbnailHint = thumbHint)
            }
        }
        return seen.values.sortedByDescending { it.score }.take(limit)
    }

    private fun fetchHtml(
        targetUrl: String,
        deadlineMs: Long,
        blockedDomains: () -> Set<String>,
        refusedOrigins: MutableSet<String>,
        sessionCalls: MutableSet<Call>,
        cancelled: () -> Boolean,
    ): FetchOutcome {
        var current = normalizeTargetHttpUrl(targetUrl) ?: return FetchOutcome.Stopped(FailureReason.FAILED)
        var hop = 0
        while (true) {
            if (closed.get() || cancelled()) return FetchOutcome.Stopped(FailureReason.CANCELLED)
            if (monotonicMillis() >= deadlineMs) return FetchOutcome.Stopped(FailureReason.TIMEOUT)
            if (SiteBlacklistPolicy.isBlocked(current.toString(), blockedDomains())) {
                return FetchOutcome.Stopped(FailureReason.BLACKLISTED)
            }
            val currentOrigin = originKey(current)
            if (currentOrigin in refusedOrigins) return FetchOutcome.Stopped(FailureReason.CHALLENGE_BLOCKED)
            if (!isTargetNetworkAdmitted(current.host)) return FetchOutcome.Stopped(FailureReason.FAILED)

            val robotsDecision = checkRobots(current, currentOrigin, deadlineMs, refusedOrigins, sessionCalls, cancelled)
            if (robotsDecision != null) return FetchOutcome.Stopped(robotsDecision)

            val pageExchange = executeHttpGet(current, robots = false, deadlineMs = deadlineMs, sessionCalls = sessionCalls, cancelled = cancelled)
            when (pageExchange) {
                is ExchangeResult.Redirect -> {
                    if (hop >= MAX_REDIRECTS) return FetchOutcome.Stopped(FailureReason.FAILED)
                    val next = current.resolve(pageExchange.location)
                        ?.let { normalizeTargetHttpUrl(it.toString()) }
                        ?: return FetchOutcome.Stopped(FailureReason.FAILED)
                    if (SiteBlacklistPolicy.isBlocked(next.toString(), blockedDomains())) {
                        return FetchOutcome.Stopped(FailureReason.BLACKLISTED)
                    }
                    hop++
                    current = next
                    continue
                }
                is ExchangeResult.Failure -> return FetchOutcome.Stopped(pageExchange.reason)
                is ExchangeResult.RobotsAllowAll -> return FetchOutcome.Stopped(FailureReason.FAILED)
                is ExchangeResult.Body -> {
                    val decoded = parser.decodeHtmlBytes(pageExchange.bytes, pageExchange.charset)
                    val doc = Jsoup.parse(decoded, current.toString())
                    return FetchOutcome.Html(current.toString(), doc)
                }
            }
        }
    }

    private fun checkRobots(
        target: HttpUrl,
        origin: String,
        deadlineMs: Long,
        refusedOrigins: MutableSet<String>,
        sessionCalls: MutableSet<Call>,
        cancelled: () -> Boolean,
    ): FailureReason? {
        val path = target.encodedPath + (target.encodedQuery?.let { "?$it" } ?: "")
        val now = monotonicMillis()
        when (val cached = robotsCache.get(origin, now)) {
            is LocalRobotsCache.Entry.AllowAll -> return null
            is LocalRobotsCache.Entry.Policy -> {
                return when (LocalRobotsPolicy.evaluate(cached.bytes, path)) {
                    LocalRobotsPolicy.Decision.ALLOW -> null
                    LocalRobotsPolicy.Decision.DENY -> FailureReason.ROBOTS_DENIED
                    LocalRobotsPolicy.Decision.UNKNOWN -> FailureReason.ROBOTS_DENIED
                }
            }
            null -> Unit
        }
        val robotsUrl = target.newBuilder().encodedPath("/robots.txt").query(null).fragment(null).build()
        return when (val result = executeHttpGet(robotsUrl, robots = true, deadlineMs = deadlineMs, sessionCalls = sessionCalls, cancelled = cancelled)) {
            is ExchangeResult.RobotsAllowAll -> {
                robotsCache.putAllowAll(origin, monotonicMillis())
                null
            }
            is ExchangeResult.Body -> {
                val decision = LocalRobotsPolicy.evaluate(result.bytes, path)
                if (decision == LocalRobotsPolicy.Decision.ALLOW || decision == LocalRobotsPolicy.Decision.DENY) {
                    robotsCache.putPolicy(origin, result.bytes, monotonicMillis())
                }
                if (decision == LocalRobotsPolicy.Decision.ALLOW) null else FailureReason.ROBOTS_DENIED
            }
            is ExchangeResult.Redirect -> FailureReason.ROBOTS_DENIED
            is ExchangeResult.Failure -> {
                if (result.reason == FailureReason.CHALLENGE_BLOCKED || result.reason == FailureReason.RATE_LIMITED) {
                    refusedOrigins += origin
                }
                if (result.reason in setOf(FailureReason.CANCELLED, FailureReason.TIMEOUT, FailureReason.CHALLENGE_BLOCKED, FailureReason.RATE_LIMITED)) {
                    result.reason
                } else {
                    FailureReason.ROBOTS_DENIED
                }
            }
        }
    }

    private sealed interface ExchangeResult {
        data class Body(val bytes: ByteArray, val charset: Charset?) : ExchangeResult
        data class Redirect(val location: String) : ExchangeResult
        data object RobotsAllowAll : ExchangeResult
        data class Failure(val reason: FailureReason) : ExchangeResult
    }

    private fun executeHttpGet(
        target: HttpUrl,
        robots: Boolean,
        deadlineMs: Long,
        sessionCalls: MutableSet<Call>,
        cancelled: () -> Boolean,
    ): ExchangeResult {
        if (closed.get() || cancelled()) return ExchangeResult.Failure(FailureReason.CANCELLED)
        val remaining = deadlineMs - monotonicMillis()
        if (remaining <= 0L) return ExchangeResult.Failure(FailureReason.TIMEOUT)

        val timeoutMs = minOf(PER_REQUEST_TIMEOUT_MS, remaining).coerceAtLeast(1L)
        val wireRequest = Request.Builder()
            .url(target)
            .tag(LocalSingleExchange::class.java, LocalSingleExchange())
            .header("Accept", if (robots) "text/plain" else "text/html,application/xhtml+xml")
            .header("Accept-Encoding", "gzip, identity")
            .header("User-Agent", LocalRobotsPolicy.USER_AGENT)
            .get()
            .build()

        var client: OkHttpClient? = null
        val call = if (scriptedCallFactory != null) {
            scriptedCallFactory.invoke(wireRequest)
        } else {
            val dns = CrawlerDns(target.host, fixtureLoopbackOnly, allowLoopbackForDebug) {
                if (closed.get() || cancelled() || monotonicMillis() >= deadlineMs) {
                    throw IOException("ESV_CRAWL_STOPPED")
                }
            }
            try {
                dns.lookup(target.host)
            } catch (_: Exception) {
                return ExchangeResult.Failure(FailureReason.FAILED)
            }
            val builtClient = OkHttpClient.Builder()
                .dns(dns)
                .proxy(Proxy.NO_PROXY)
                .cookieJar(CookieJar.NO_COOKIES)
                .authenticator(Authenticator.NONE)
                .proxyAuthenticator(Authenticator.NONE)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .addNetworkInterceptor { chain ->
                    if (closed.get() || cancelled() || monotonicMillis() >= deadlineMs) throw IOException("ESV_CRAWL_STOPPED")
                    val wire = chain.request()
                    val once = wire.tag(LocalSingleExchange::class.java)
                    if (once == null || !once.started.compareAndSet(false, true) ||
                        wire.url.scheme != target.scheme || wire.url.host != target.host || wire.url.port != target.port ||
                        wire.header("Authorization") != null || wire.header("Proxy-Authorization") != null ||
                        wire.header("Cookie") != null) {
                        throw IOException("ESV_EXCHANGE_DENIED")
                    }
                    chain.proceed(wire)
                }
                .build()
            client = builtClient
            builtClient.newCall(wireRequest)
        }

        activeCalls += call
        sessionCalls += call
        var response: Response? = null
        try {
            call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
            val received = call.execute()
            response = received
            if (closed.get() || cancelled()) return ExchangeResult.Failure(FailureReason.CANCELLED)
            if (monotonicMillis() >= deadlineMs) return ExchangeResult.Failure(FailureReason.TIMEOUT)

            val headerBytes = received.headers.toString().toByteArray(Charsets.UTF_8).size
            if (headerBytes > MAX_HEADER_BYTES || received.request.url != target ||
                listOf("Content-Type", "Content-Length", "Content-Encoding", "Transfer-Encoding")
                    .any { received.headers.values(it).size > 1 }) {
                return ExchangeResult.Failure(FailureReason.FAILED)
            }

            if (received.code == 429) return ExchangeResult.Failure(FailureReason.RATE_LIMITED)
            if (received.code in setOf(401, 403, 407) ||
                received.header("WWW-Authenticate") != null ||
                received.header("Proxy-Authenticate") != null ||
                received.header("cf-mitigated")?.equals("challenge", ignoreCase = true) == true) {
                return ExchangeResult.Failure(FailureReason.CHALLENGE_BLOCKED)
            }
            if (received.code in REDIRECT_CODES) {
                val locations = received.headers("Location")
                if (locations.size != 1) return ExchangeResult.Failure(FailureReason.FAILED)
                val loc = locations.single().trim()
                if (loc.isEmpty() || loc.length > 4096 || loc.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) {
                    return ExchangeResult.Failure(FailureReason.FAILED)
                }
                return ExchangeResult.Redirect(loc)
            }
            if (received.code in 300..399) return ExchangeResult.Failure(FailureReason.FAILED)
            if (robots && received.code == 404) return ExchangeResult.RobotsAllowAll
            if (received.code != 200) return ExchangeResult.Failure(FailureReason.FAILED)

            val type = received.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            val expectedTypes = if (robots) setOf("text/plain") else setOf("text/html", "application/xhtml+xml")
            if (type !in expectedTypes) return ExchangeResult.Failure(FailureReason.FAILED)

            val encoding = received.header("Content-Encoding")?.trim()?.lowercase(Locale.ROOT)
            if (encoding != null && encoding != "identity" && encoding != "gzip") {
                return ExchangeResult.Failure(FailureReason.FAILED)
            }
            val responseCharset = if (robots) {
                if (received.body?.contentType()?.charset(Charsets.UTF_8) != Charsets.UTF_8) {
                    return ExchangeResult.Failure(FailureReason.FAILED)
                }
                Charsets.UTF_8
            } else {
                received.header("Content-Type")?.let(parser::extractCharsetFromHeader)
            }

            val body = received.body ?: return ExchangeResult.Failure(FailureReason.FAILED)
            val bodyCap = if (robots) LocalRobotsPolicy.MAX_BYTES.toLong() else MAX_PAGE_BYTES
            val length = body.contentLength()
            val declaredLength = received.header("Content-Length")
            val transfer = received.header("Transfer-Encoding")
            if (transfer != null && (declaredLength != null || !transfer.equals("chunked", ignoreCase = true))) {
                return ExchangeResult.Failure(FailureReason.FAILED)
            }
            if (length < -1 || (declaredLength != null && declaredLength.toLongOrNull()?.takeIf { it >= 0 } == null) ||
                (declaredLength?.toLongOrNull()?.let { length >= 0 && it != length } == true) ||
                (robots && length > bodyCap)) {
                return ExchangeResult.Failure(FailureReason.FAILED)
            }

            val bytes = if (encoding == "gzip") {
                readBoundedGzip(body.byteStream(), length, bodyCap, allowTruncate = !robots, deadlineMs = deadlineMs, cancelled = cancelled)
            } else {
                readBoundedIdentity(body.byteStream(), length, bodyCap, allowTruncate = !robots, deadlineMs = deadlineMs, cancelled = cancelled)
            } ?: return ExchangeResult.Failure(FailureReason.FAILED)

            return ExchangeResult.Body(bytes, responseCharset)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return ExchangeResult.Failure(FailureReason.CANCELLED)
        } catch (_: Exception) {
            val reason = when {
                closed.get() || cancelled() -> FailureReason.CANCELLED
                monotonicMillis() >= deadlineMs -> FailureReason.TIMEOUT
                else -> FailureReason.FAILED
            }
            return ExchangeResult.Failure(reason)
        } finally {
            try { call.cancel() } catch (_: Exception) { }
            try { response?.close() } catch (_: Exception) { }
            activeCalls.remove(call)
            sessionCalls.remove(call)
            client?.let {
                try { it.connectionPool.evictAll() } catch (_: Exception) { }
                try { it.dispatcher.executorService.shutdown() } catch (_: Exception) { }
            }
        }
    }

    private fun readBoundedIdentity(
        stream: InputStream,
        length: Long,
        bodyCap: Long,
        allowTruncate: Boolean,
        deadlineMs: Long,
        cancelled: () -> Boolean,
    ): ByteArray? {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(4096)
        var truncated = false
        while (true) {
            if (closed.get() || cancelled() || monotonicMillis() >= deadlineMs) return null
            val room = bodyCap - buffer.size()
            if (room == 0L) {
                if (length == bodyCap) break
                if (!allowTruncate) return null
                truncated = true
                break
            }
            val n = stream.read(chunk, 0, minOf(chunk.size.toLong(), room).toInt())
            if (n > 0) buffer.write(chunk, 0, n)
            if (n < 0) break
            if (n == 0) return null
            if (length >= 0 && buffer.size().toLong() == length) break
        }
        if (!truncated && length >= 0 && buffer.size().toLong() != length) return null
        return buffer.toByteArray()
    }

    private fun readBoundedGzip(
        stream: InputStream,
        length: Long,
        bodyCap: Long,
        allowTruncate: Boolean,
        deadlineMs: Long,
        cancelled: () -> Boolean,
    ): ByteArray? {
        var wireLimitHit = false
        val wire = object : InputStream() {
            var wireBytesRead = 0L
            override fun read(): Int {
                if (closed.get() || cancelled() || monotonicMillis() >= deadlineMs) throw IOException("ESV_CRAWL_STOPPED")
                if (wireBytesRead >= bodyCap) {
                    if (!allowTruncate) {
                        val probe = stream.read()
                        if (probe >= 0) throw IOException("ESV_OVERFLOW")
                        return -1
                    }
                    wireLimitHit = true
                    return -1
                }
                val v = stream.read()
                if (v >= 0) wireBytesRead++
                return v
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (closed.get() || cancelled() || monotonicMillis() >= deadlineMs) throw IOException("ESV_CRAWL_STOPPED")
                if (wireBytesRead >= bodyCap) {
                    if (!allowTruncate) {
                        val probe = stream.read()
                        if (probe >= 0) throw IOException("ESV_OVERFLOW")
                        return -1
                    }
                    wireLimitHit = true
                    return -1
                }
                val allowance = if (allowTruncate) {
                    minOf(len.toLong(), bodyCap - wireBytesRead).toInt()
                } else {
                    minOf(len.toLong(), bodyCap - wireBytesRead + 1).toInt()
                }
                val n = stream.read(b, off, allowance)
                if (n < 0) return -1
                if (n == 0 || n > allowance) throw IOException("ESV_OVERFLOW")
                if (!allowTruncate && wireBytesRead + n > bodyCap) throw IOException("ESV_OVERFLOW")
                wireBytesRead += n
                return n
            }
            override fun close() {}
        }
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(4096)
        var truncated = false
        try {
            GZIPInputStream(wire, 4096).use { gzip ->
                while (true) {
                    if (closed.get() || cancelled() || monotonicMillis() >= deadlineMs) return null
                    val room = bodyCap - buffer.size()
                    if (room == 0L) {
                        val probe = gzip.read(chunk, 0, 1)
                        if (probe >= 0) {
                            if (!allowTruncate) return null
                            truncated = true
                        }
                        break
                    }
                    val n = gzip.read(chunk, 0, minOf(chunk.size.toLong(), room).toInt())
                    if (n < 0) break
                    if (n == 0) return null
                    buffer.write(chunk, 0, n)
                }
            }
            if (!truncated && !wireLimitHit && wire.read() >= 0) return null
        } catch (_: ZipException) {
            return if (allowTruncate && wireLimitHit && buffer.size() > 0) buffer.toByteArray() else null
        } catch (_: EOFException) {
            return if (allowTruncate && (wireLimitHit || buffer.size().toLong() >= bodyCap) && buffer.size() > 0) {
                buffer.toByteArray()
            } else null
        } catch (_: IOException) {
            return null
        }
        if (!truncated && !wireLimitHit && length >= 0 && wire.wireBytesRead != length) return null
        return buffer.toByteArray()
    }

    private fun isTargetNetworkAdmitted(host: String): Boolean {
        if (scriptedCallFactory != null) return true
        val lower = host.lowercase(Locale.ROOT)
        if (fixtureLoopbackOnly && lower != "127.0.0.1") return false
        if (!host.contains(':') && !host.matches(NUMERIC_HOST_REGEX)) {
            if (!allowLoopbackForDebug && (lower == "localhost" || lower.endsWith(".localhost") || lower.endsWith(".local"))) {
                return false
            }
            return true
        }
        val addr = try { InetAddress.getByName(host) } catch (_: Exception) { return false }
        return when {
            fixtureLoopbackOnly -> addr.isLoopbackAddress && host == "127.0.0.1"
            allowLoopbackForDebug -> addr.isLoopbackAddress || VerificationOriginPolicy.publicAddress(addr.address)
            else -> VerificationOriginPolicy.publicAddress(addr.address)
        }
    }

    private fun normalizeTargetHttpUrl(raw: String): HttpUrl? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 4096 || trimmed.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) {
            return null
        }
        val candidate = if ("://" !in trimmed && ':' !in trimmed) "https://$trimmed" else trimmed
        val parsed = try { candidate.toHttpUrl() } catch (_: Exception) { return null }
        if (parsed.scheme !in setOf("http", "https")) return null
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
        if (parsed.host.isBlank()) return null
        return parsed.newBuilder().fragment(null).build()
    }

    private fun originKey(url: HttpUrl): String {
        val normalizedHost = SiteBlacklistPolicy.normalizeHost(url.toString()) ?: url.host.lowercase(Locale.ROOT)
        return "${url.scheme}://$normalizedHost:${url.port}"
    }

    private fun stableVideoId(pageUrl: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest("mode2-video-v1|$pageUrl".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun safeInvoke(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
        }
    }

    private class CrawlerDns(
        private val expectedHost: String,
        private val fixtureLoopbackOnly: Boolean,
        private val allowLoopbackForDebug: Boolean,
        private val checkActive: () -> Unit,
    ) : Dns {
        private var pinned: List<InetAddress>? = null
        private var attempted = false

        @Synchronized
        override fun lookup(hostname: String): List<InetAddress> {
            checkActive()
            if (hostname != expectedHost) throw UnknownHostException("ESV_ADDRESS_DENIED")
            pinned?.let { return it }
            if (attempted) throw UnknownHostException("ESV_ADDRESS_DENIED")
            attempted = true
            val addresses = InetAddress.getAllByName(hostname).toList()
            checkActive()
            if (addresses.isEmpty() || addresses.size > 64 || addresses.any { addr ->
                when {
                    fixtureLoopbackOnly -> !addr.isLoopbackAddress
                    allowLoopbackForDebug -> !addr.isLoopbackAddress && !VerificationOriginPolicy.publicAddress(addr.address)
                    else -> !VerificationOriginPolicy.publicAddress(addr.address)
                }
            }) {
                throw UnknownHostException("ESV_ADDRESS_DENIED")
            }
            return listOf(addresses.first()).also { pinned = it }
        }
    }

    companion object {
        const val MAX_PAGES = 24
        const val MAX_MAIN_SITE_PAGES = 16
        const val MAX_FRIEND_SITES = 4
        const val MAX_FRIEND_SITE_PAGES = 3
        const val MAX_PAGE_BYTES = 524_288L
        const val PER_REQUEST_TIMEOUT_MS = 6_000L
        const val ROUND_TIMEOUT_MS = 25_000L
        const val CONCURRENCY = 3

        private const val MAX_CONTINUATION_FRONTIER = 256
        private const val MAX_KEYWORD_SITES = 5
        private const val MAX_REDIRECTS = 2
        private const val MAX_HEADER_BYTES = 16_384
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val NUMERIC_HOST_REGEX = Regex("[0-9.]+")

        private val SEARCH_PARAM_PRIORITY = listOf(
            "q", "s", "wd", "keyword", "key", "query", "search", "k", "kw", "searchword", "word", "term",
        )

        private val WATCH_PATH_SEGMENTS = setOf(
            "watch", "video", "videos", "play", "vodplay", "player", "v", "clip", "clips", "embed",
        )

        private val WATCH_URL_HINTS = listOf(
            "/watch", "/video/", "/play/", "/vodplay/", "/player/", "/clip/", "/v/",
        )

        private val VIDEO_QUERY_KEYS = setOf("v", "id", "vid", "video", "clip", "watch", "play")

        private val LISTING_OR_NON_VIDEO_SEGMENTS = setOf(
            "search", "tag", "tags", "category", "categories", "channel", "channels",
            "list", "catalog", "directory", "login", "signin", "sign-in", "register",
            "signup", "about", "privacy", "terms", "contact", "faq", "help", "friends", "links",
        )

        private val HOME_INDEX_PATHS = setOf(
            "/", "/index", "/index.html", "/index.htm", "/index.php", "/home",
        )

        private val EXCLUDED_ASSET_EXTENSIONS = setOf(
            ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".ico",
            ".css", ".js", ".mjs", ".pdf", ".zip", ".apk", ".ipa", ".xml", ".json",
        )

        private val LINK_SKIP_SEGMENTS = setOf(
            "login", "signin", "sign-in", "register", "signup", "logout",
            "privacy", "terms", "tos", "dmca", "contact", "about", "faq", "help",
        )

        private const val PLAYER_CONTAINER_SELECTOR =
            "#player, .player, .video-player, #video-player, .dplayer, .artplayer, .jwplayer, .plyr, .video-js, video-js, xg-player, [data-player], video"

        private val GENERIC_TITLES = setOf(
            "video", "watch", "player", "video player", "play", "untitled", "loading", "视频", "播放", "播放器",
        )

        private val JSON_LD_THUMB_REGEX = Regex(""""thumbnailUrl"\s*:\s*(?:\[\s*)?"([^"]{4,2048})"""")

        private val THUMB_IMG_ATTRS = listOf(
            "data-src", "data-original", "data-lazy-src", "data-thumb", "data-poster", "src",
        )

        private val CHROME_CONTAINER_TAGS = setOf("header", "nav", "footer")

        private val EXCLUDED_THUMB_TOKENS = setOf(
            "favicon", "logo", "avatar", "icon", "sprite", "loading", "spinner", "placeholder", "blank", "1x1", "pixel",
        )

        @JvmSynthetic
        internal fun withScriptedCalls(
            newCall: (Request) -> Call,
            monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
        ): BoundedSiteVideoCrawler = BoundedSiteVideoCrawler(false, false, monotonicMillis, newCall)
    }
}
