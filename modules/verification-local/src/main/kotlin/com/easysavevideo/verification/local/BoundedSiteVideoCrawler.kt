package com.easysavevideo.verification.local

import com.easysavevideo.discovery.ChineseScriptConverter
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
import org.jsoup.parser.Parser
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.URLEncoder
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

internal enum class CrawlTaskKind { ENTRY, SEARCH_RESULTS, SITE_PAGE, FRIEND_ENTRY, FRIEND_PAGE, OPEN_WEB_SEED, OPEN_WEB_EPISODE }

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
        val videoSeedHint: Boolean = false,
    )

data class SiteCrawlTaskSnapshot(
    val url: String,
    val kind: String,
    val originKey: String,
    val priority: Int,
    val sequence: Long,
    val fromFriendLink: Boolean,
    val originHost: String,
    val anchorHint: String? = null,
    val thumbnailHint: String? = null,
)

data class SiteCrawlContinuationSnapshot(
    val remainingTasks: List<SiteCrawlTaskSnapshot>,
    val scheduledUrls: List<String>,
    val primaryOriginKeys: List<String>,
    val crawlFriendLinks: Boolean,
    val keyword: String,
    val refusedOrigins: List<String>,
    val totalPagesScannedSoFar: Int,
)

class SiteCrawlContinuation internal constructor(
    internal val remainingTasks: List<BoundedCrawlTask>,
    internal val scheduledUrls: Set<String>,
    internal val primaryOriginKeys: Set<String>,
    internal val crawlFriendLinks: Boolean,
    internal val keyword: String,
    internal val preParsedTerms: QueryTerms?,
    internal val refusedOrigins: Set<String>,
    val totalPagesScannedSoFar: Int,
) {
    val remainingQueueCount: Int get() = remainingTasks.size

    fun withoutBlocked(blockedDomains: Set<String>): SiteCrawlContinuation? {
        if (blockedDomains.isEmpty()) return this
        val kept = remainingTasks.filterNot { SiteBlacklistPolicy.isBlocked(it.url, blockedDomains) }
        if (kept.isEmpty()) return null
        if (kept.size == remainingTasks.size) return this
        return SiteCrawlContinuation(
            remainingTasks = kept,
            scheduledUrls = scheduledUrls,
            primaryOriginKeys = primaryOriginKeys,
            crawlFriendLinks = crawlFriendLinks,
            keyword = keyword,
            preParsedTerms = preParsedTerms,
            refusedOrigins = refusedOrigins,
            totalPagesScannedSoFar = totalPagesScannedSoFar,
        )
    }

    fun toSnapshot(): SiteCrawlContinuationSnapshot = SiteCrawlContinuationSnapshot(
        remainingTasks = remainingTasks.map {
            SiteCrawlTaskSnapshot(
                url = it.url,
                kind = it.kind.name,
                originKey = it.originKey,
                priority = it.priority,
                sequence = it.sequence,
                fromFriendLink = it.fromFriendLink,
                originHost = it.originHost,
                anchorHint = it.anchorHint,
                thumbnailHint = it.thumbnailHint,
            )
        },
        scheduledUrls = scheduledUrls.toList(),
        primaryOriginKeys = primaryOriginKeys.toList(),
        crawlFriendLinks = crawlFriendLinks,
        keyword = keyword,
        refusedOrigins = refusedOrigins.toList(),
        totalPagesScannedSoFar = totalPagesScannedSoFar,
    )

    companion object {
        fun fromSnapshot(
            snapshot: SiteCrawlContinuationSnapshot,
            overrideCrawlFriendLinks: Boolean? = null,
        ): SiteCrawlContinuation? {
            val tasks = snapshot.remainingTasks.mapNotNull { t ->
                val url = t.url.trim().takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return@mapNotNull null
                val kind = try { CrawlTaskKind.valueOf(t.kind) } catch (_: Exception) { return@mapNotNull null }
                val origin = t.originKey.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                val host = t.originHost.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                BoundedCrawlTask(
                    url = url,
                    kind = kind,
                    originKey = origin,
                    priority = t.priority,
                    sequence = t.sequence,
                    fromFriendLink = t.fromFriendLink,
                    originHost = host,
                    anchorHint = t.anchorHint,
                    thumbnailHint = t.thumbnailHint,
                )
            }
            if (tasks.isEmpty()) return null
            val trimmedKeyword = snapshot.keyword.trim()
            val terms = if (trimmedKeyword.isNotBlank()) QueryRelevanceMatcher.parseQueryTerms(trimmedKeyword) else null
            return SiteCrawlContinuation(
                remainingTasks = tasks,
                scheduledUrls = snapshot.scheduledUrls.filterTo(LinkedHashSet()) { it.isNotBlank() },
                primaryOriginKeys = snapshot.primaryOriginKeys.filterTo(LinkedHashSet()) { it.isNotBlank() },
                crawlFriendLinks = overrideCrawlFriendLinks ?: snapshot.crawlFriendLinks,
                keyword = trimmedKeyword,
                preParsedTerms = terms,
                refusedOrigins = snapshot.refusedOrigins.filterTo(LinkedHashSet()) { it.isNotBlank() },
                totalPagesScannedSoFar = snapshot.totalPagesScannedSoFar.coerceAtLeast(0),
            )
        }

        fun mergeFriendContinuations(
            existing: SiteCrawlContinuation?,
            incoming: SiteCrawlContinuation?,
        ): SiteCrawlContinuation? {
            if (existing == null) return incoming
            if (incoming == null) return existing
            val scheduled = LinkedHashSet<String>(existing.scheduledUrls.size + incoming.scheduledUrls.size).apply {
                addAll(existing.scheduledUrls)
                addAll(incoming.scheduledUrls)
            }
            val refused = LinkedHashSet<String>(existing.refusedOrigins.size + incoming.refusedOrigins.size).apply {
                addAll(existing.refusedOrigins)
                addAll(incoming.refusedOrigins)
            }
            val byUrl = LinkedHashMap<String, BoundedCrawlTask>()
            for (t in existing.remainingTasks) byUrl.putIfAbsent(t.url, t)
            for (t in incoming.remainingTasks) byUrl.putIfAbsent(t.url, t)
            val tasks = byUrl.values
                .sortedWith(compareByDescending<BoundedCrawlTask> { it.priority }.thenBy { it.sequence })
                .take(512)
            if (tasks.isEmpty()) return null
            return SiteCrawlContinuation(
                remainingTasks = tasks,
                scheduledUrls = scheduled,
                primaryOriginKeys = emptySet(),
                crawlFriendLinks = true,
                keyword = "",
                preParsedTerms = null,
                refusedOrigins = refused,
                totalPagesScannedSoFar = maxOf(existing.totalPagesScannedSoFar, incoming.totalPagesScannedSoFar),
            )
        }
    }
}

data class OpenWebSmallSiteSearchResult(
    val summary: SiteCrawlSummary,
    val deferredFriendContinuation: SiteCrawlContinuation? = null,
)

data class SiteCrawlSummary(
    val outcome: SiteCrawlOutcome,
    val pagesScanned: Int,
    val pageBudget: Int,
    val items: List<CrawledSiteVideo>,
    val errorHost: String? = null,
    val hasMorePages: Boolean = false,
    val continuation: SiteCrawlContinuation? = null,
    val remainingQueueCount: Int = continuation?.remainingTasks?.size ?: 0,
    val challengeBlockedHost: String? = null,
) {
    override fun toString(): String =
        "SiteCrawlSummary(outcome=$outcome,pages=$pagesScanned/$pageBudget,items=${items.size},more=$hasMorePages,queued=$remainingQueueCount)"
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
    private val sharedConnectionPool = ConnectionPool(12, 30, TimeUnit.SECONDS)
    private val baseHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .cookieJar(CookieJar.NO_COOKIES)
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(true)
        .connectionPool(sharedConnectionPool)
        .build()
    private val workerPool = Executors.newFixedThreadPool(CONCURRENCY) { runnable ->
        Thread(runnable, "esv-mode2-crawler").apply { isDaemon = true }
    }
    private val openWebWorkerPool = Executors.newFixedThreadPool(OPEN_WEB_CONCURRENCY) { runnable ->
        Thread(runnable, "esv-openweb-crawler").apply { isDaemon = true }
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
        openWebWorkerPool.shutdownNow()
        try { sharedConnectionPool.evictAll() } catch (_: Exception) { }
        try { baseHttpClient.dispatcher.executorService.shutdown() } catch (_: Exception) { }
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
                hasMorePages = continuation.remainingTasks.isNotEmpty(),
                continuation = continuation,
                remainingQueueCount = continuation.remainingTasks.size,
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

    fun crawlOpenWebSmallSites(
        seeds: List<OpenWebSeedCandidate>,
        keyword: String,
        crawlFriendLinks: Boolean,
        blockedDomains: () -> Set<String>,
        budget: SiteCrawlBudget = SiteCrawlBudget(),
        excludedPageUrls: () -> Set<String> = { emptySet() },
        cancelled: () -> Boolean = { false },
        onProgress: (SiteCrawlProgress) -> Unit = {},
        onItemFound: (CrawledSiteVideo) -> Unit = {},
    ): OpenWebSmallSiteSearchResult {
        val effectiveBudget = budget.effectiveMaxPages
        if (closed.get() || cancelled()) {
            return OpenWebSmallSiteSearchResult(
                SiteCrawlSummary(SiteCrawlOutcome.STOPPED, 0, effectiveBudget, emptyList()),
            )
        }
        val terms = QueryRelevanceMatcher.parseQueryTerms(keyword)
            ?: return OpenWebSmallSiteSearchResult(
                SiteCrawlSummary(SiteCrawlOutcome.NO_MATCHES, 0, effectiveBudget, emptyList()),
            )
        val blocked = blockedDomains()
        val excluded = excludedPageUrls()
        var seq = 0L
        val tasks = ArrayList<BoundedCrawlTask>(seeds.size)
        for ((idx, seed) in seeds.withIndex()) {
            val http = normalizeTargetHttpUrl(seed.url) ?: continue
            val urlStr = stripTrackingQueryParams(http).toString()
            if (SiteBlacklistPolicy.isBlocked(urlStr, blocked) ||
                DownloadedPageUrlNormalizer.matches(urlStr, excluded)
            ) {
                continue
            }
            val host = SiteBlacklistPolicy.normalizeHost(urlStr) ?: seed.host
            tasks += BoundedCrawlTask(
                url = urlStr,
                kind = CrawlTaskKind.OPEN_WEB_SEED,
                originKey = originKey(http),
                priority = 10_000 - idx * 20 + minOf(400, seed.score / 2),
                sequence = seq++,
                fromFriendLink = false,
                originHost = host,
                anchorHint = seed.titleHint,
                videoSeedHint = seed.fromVideoEngine,
            )
        }
        if (tasks.isEmpty()) {
            return OpenWebSmallSiteSearchResult(
                SiteCrawlSummary(SiteCrawlOutcome.NO_MATCHES, 0, effectiveBudget, emptyList()),
            )
        }
        return runOpenWebCrawl(
            seeds = tasks,
            initialContinuation = null,
            existingDeferredFriends = null,
            crawlFriendLinks = crawlFriendLinks,
            keyword = terms.normQuery,
            terms = terms,
            budget = budget,
            excludedPageUrls = excludedPageUrls,
            blockedDomains = blockedDomains,
            cancelled = cancelled,
            onProgress = onProgress,
            onItemFound = onItemFound,
        )
    }

    fun continueOpenWebSmallSites(
        continuation: SiteCrawlContinuation,
        existingDeferredFriends: SiteCrawlContinuation? = null,
        crawlFriendLinks: Boolean,
        blockedDomains: () -> Set<String>,
        budget: SiteCrawlBudget = SiteCrawlBudget(),
        excludedPageUrls: () -> Set<String> = { emptySet() },
        cancelled: () -> Boolean = { false },
        onProgress: (SiteCrawlProgress) -> Unit = {},
        onItemFound: (CrawledSiteVideo) -> Unit = {},
    ): OpenWebSmallSiteSearchResult {
        val baseScanned = continuation.totalPagesScannedSoFar
        val roundBudget = budget.effectiveMaxPages
        if (closed.get() || cancelled()) {
            return OpenWebSmallSiteSearchResult(
                summary = SiteCrawlSummary(
                    outcome = SiteCrawlOutcome.STOPPED,
                    pagesScanned = baseScanned,
                    pageBudget = baseScanned + roundBudget,
                    items = emptyList(),
                    hasMorePages = continuation.remainingTasks.isNotEmpty(),
                    continuation = continuation,
                    remainingQueueCount = continuation.remainingTasks.size,
                ),
                deferredFriendContinuation = existingDeferredFriends,
            )
        }
        val terms = continuation.preParsedTerms
            ?: QueryRelevanceMatcher.parseQueryTerms(continuation.keyword)
        if (terms == null || continuation.remainingTasks.isEmpty()) {
            return OpenWebSmallSiteSearchResult(
                summary = SiteCrawlSummary(
                    outcome = SiteCrawlOutcome.NO_MATCHES,
                    pagesScanned = baseScanned,
                    pageBudget = baseScanned,
                    items = emptyList(),
                ),
                deferredFriendContinuation = existingDeferredFriends,
            )
        }
        return runOpenWebCrawl(
            seeds = emptyList(),
            initialContinuation = continuation,
            existingDeferredFriends = existingDeferredFriends,
            crawlFriendLinks = crawlFriendLinks,
            keyword = continuation.keyword,
            terms = terms,
            budget = budget,
            excludedPageUrls = excludedPageUrls,
            blockedDomains = blockedDomains,
            cancelled = cancelled,
            onProgress = onProgress,
            onItemFound = onItemFound,
        )
    }

    private fun runOpenWebCrawl(
        seeds: List<BoundedCrawlTask>,
        initialContinuation: SiteCrawlContinuation?,
        existingDeferredFriends: SiteCrawlContinuation?,
        crawlFriendLinks: Boolean,
        keyword: String,
        terms: QueryTerms,
        budget: SiteCrawlBudget,
        excludedPageUrls: () -> Set<String>,
        blockedDomains: () -> Set<String>,
        cancelled: () -> Boolean,
        onProgress: (SiteCrawlProgress) -> Unit,
        onItemFound: (CrawledSiteVideo) -> Unit,
    ): OpenWebSmallSiteSearchResult {
        val roundMaxPages = budget.effectiveMaxPages
        val episodeBurstAllowance = 6
        val deadlineMs = monotonicMillis() + budget.effectiveRoundTimeoutMs
        val baseScanned = initialContinuation?.totalPagesScannedSoFar ?: 0
        val totalBudget = baseScanned + roundMaxPages
        val lock = Object()
        val queue = PriorityQueue<BoundedCrawlTask>(
            compareByDescending<BoundedCrawlTask> { it.priority }.thenBy { it.sequence },
        )
        val nextRoundDirectTasks = ArrayList<BoundedCrawlTask>()
        val deferredFriendTasks = LinkedHashMap<String, BoundedCrawlTask>()
        val scheduledUrls = HashSet<String>()
        val scheduledDedupKeys = HashSet<String>()
        val emittedDirectUrls = HashSet<String>()
        var nextSequence = seeds.size.toLong() + 1L
        var friendSequence = 1L
        var inFlight = 0
        var totalReserved = 0
        var totalNetworkAttempts = 0
        val maxNetworkAttempts = roundMaxPages * 2 + episodeBurstAllowance
        val inFlightOrigins = HashSet<String>()
        val perOriginPagesReserved = HashMap<String, Int>()
        val perOriginDirectEmitted = HashMap<String, Int>()
        val pagesScanned = AtomicInteger(0)
        val itemsById = LinkedHashMap<String, CrawledSiteVideo>()
        val refusedOrigins = ConcurrentHashMap.newKeySet<String>()
        val sessionCalls = ConcurrentHashMap.newKeySet<Call>()

        fun shouldStop(): Boolean = closed.get() || cancelled() || monotonicMillis() >= deadlineMs

        synchronized(lock) {
            if (initialContinuation != null) {
                scheduledUrls.addAll(initialContinuation.scheduledUrls)
                initialContinuation.scheduledUrls.forEach { u ->
                    canonicalDedupKey(u)?.let { scheduledDedupKeys.add(it) }
                }
                refusedOrigins.addAll(initialContinuation.refusedOrigins)
                initialContinuation.remainingTasks.forEach { task ->
                    queue.add(task)
                    nextSequence = maxOf(nextSequence, task.sequence + 1L)
                }
            }
            seeds.forEach { seed ->
                val dedupKey = canonicalDedupKey(seed.url) ?: seed.url
                if (scheduledDedupKeys.add(dedupKey)) {
                    scheduledUrls.add(seed.url)
                    queue.add(seed)
                }
            }
        }

        fun enqueueDirectTask(task: BoundedCrawlTask) {
            synchronized(lock) {
                if (shouldStop()) return
                if (SiteBlacklistPolicy.isBlocked(task.url, blockedDomains())) return
                if (task.originKey in refusedOrigins) return
                val dedupKey = canonicalDedupKey(task.url) ?: task.url
                if (!scheduledDedupKeys.add(dedupKey)) return
                scheduledUrls.add(task.url)
                queue.add(task)
                lock.notifyAll()
            }
        }

        fun recordDeferredFriendTask(
            rawUrl: String,
            kind: CrawlTaskKind,
            originHost: String,
            priority: Int,
            anchorHint: String? = null,
            thumbnailHint: String? = null,
        ) {
            val http = normalizeTargetHttpUrl(rawUrl) ?: return
            val cleaned = stripTrackingQueryParams(http).toString()
            if (SiteBlacklistPolicy.isBlocked(cleaned, blockedDomains())) return
            val origKey = originKey(http)
            if (origKey in refusedOrigins) return
            val dedup = canonicalDedupKey(cleaned) ?: cleaned
            synchronized(lock) {
                if (cleaned in emittedDirectUrls || dedup in deferredFriendTasks) return
                if (deferredFriendTasks.size >= MAX_CONTINUATION_FRONTIER) return
                deferredFriendTasks[dedup] = BoundedCrawlTask(
                    url = cleaned,
                    kind = kind,
                    originKey = origKey,
                    priority = priority,
                    sequence = friendSequence++,
                    fromFriendLink = true,
                    originHost = originHost,
                    anchorHint = anchorHint,
                    thumbnailHint = thumbnailHint,
                )
            }
        }

        fun harvestRelatedAndFriendLinks(
            doc: Document,
            finalUrl: String,
            siteOriginKey: String,
            siteHost: String,
            basePriority: Int = 8_200,
        ) {
            val blocked = blockedDomains()
            // 1. Site root homepage (crawls all video channels/lists/cards on this keyword-related site).
            normalizeTargetHttpUrl(finalUrl)?.let { http ->
                val rootUrl = http.newBuilder().encodedPath("/").query(null).fragment(null).build().toString()
                if ((canonicalDedupKey(rootUrl) ?: rootUrl) != (canonicalDedupKey(finalUrl) ?: finalUrl)) {
                    recordDeferredFriendTask(
                        rawUrl = rootUrl,
                        kind = CrawlTaskKind.FRIEND_ENTRY,
                        originHost = siteHost,
                        priority = basePriority + 600,
                    )
                }
                desktopSiblingRootUrl(http)?.let { desktopRoot ->
                    recordDeferredFriendTask(
                        rawUrl = desktopRoot,
                        kind = CrawlTaskKind.FRIEND_ENTRY,
                        originHost = siteHost,
                        priority = basePriority + 560,
                    )
                }
            }
            // 2. Video, detail, and channel links on this same keyword-related website (no keyword match required).
            val sameLinks = extractSameSiteRelatedLinks(
                document = doc,
                basePageUrl = finalUrl,
                expectedOriginKey = siteOriginKey,
                blockedDomains = blocked,
                limit = 28,
            )
            var addedSameSite = 0
            for (link in sameLinks) {
                if (addedSameSite >= 18) break
                val kind = if (link.isPagination) CrawlTaskKind.FRIEND_ENTRY else CrawlTaskKind.FRIEND_PAGE
                recordDeferredFriendTask(
                    rawUrl = link.url,
                    kind = kind,
                    originHost = siteHost,
                    priority = basePriority + minOf(450, link.score) - addedSameSite * 12,
                    anchorHint = link.anchorHint,
                    thumbnailHint = link.thumbnailHint,
                )
                addedSameSite++
            }
            // 3. External partner / friend-link video sites declared on this page (lower priority than same-site videos).
            val extFriends = SiteFriendLinkExtractor.extract(
                document = doc,
                basePageUrl = finalUrl,
                blockedDomains = blocked,
                maxLinks = 6,
                explicitOnly = true,
            )
            for ((idx, friend) in extFriends.withIndex()) {
                recordDeferredFriendTask(
                    rawUrl = friend.rootUrl,
                    kind = CrawlTaskKind.FRIEND_ENTRY,
                    originHost = siteHost,
                    priority = 5_200 - idx * 30,
                    anchorHint = friend.anchorText,
                )
            }
        }

        fun tryReserveOpenWebTask(): BoundedCrawlTask? = synchronized(lock) {
            while (!shouldStop()) {
                var picked: BoundedCrawlTask? = null
                val skippedSameOriginInFlight = ArrayList<BoundedCrawlTask>(4)
                while (queue.isNotEmpty()) {
                    val candidate = queue.poll()
                    val blocked = blockedDomains()
                    if (SiteBlacklistPolicy.isBlocked(candidate.url, blocked) || candidate.originKey in refusedOrigins) {
                        continue
                    }
                    val isEpisodeHop = candidate.kind == CrawlTaskKind.OPEN_WEB_EPISODE
                    val maxAllowedTotal = if (isEpisodeHop) roundMaxPages + episodeBurstAllowance else roundMaxPages
                    if (totalReserved >= maxAllowedTotal || totalNetworkAttempts >= maxNetworkAttempts) {
                        nextRoundDirectTasks += candidate
                        continue
                    }
                    val originCount = perOriginPagesReserved[candidate.originKey] ?: 0
                    val maxOriginPages = if (isEpisodeHop) MAX_OPEN_WEB_PAGES_PER_ORIGIN_ROUND + 1 else MAX_OPEN_WEB_PAGES_PER_ORIGIN_ROUND
                    if (originCount >= maxOriginPages) {
                        nextRoundDirectTasks += candidate
                        continue
                    }
                    // Polite per-host concurrency: at most 1 active request per small-site origin at a time.
                    if (candidate.originKey in inFlightOrigins) {
                        skippedSameOriginInFlight += candidate
                        continue
                    }
                    perOriginPagesReserved[candidate.originKey] = originCount + 1
                    inFlightOrigins += candidate.originKey
                    totalReserved++
                    totalNetworkAttempts++
                    picked = candidate
                    break
                }
                skippedSameOriginInFlight.forEach(queue::add)
                if (picked != null) {
                    inFlight++
                    return@synchronized picked
                }
                if (inFlight == 0) return@synchronized null
                val waitMs = minOf(40L, (deadlineMs - monotonicMillis()).coerceAtLeast(1L))
                try {
                    lock.wait(waitMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@synchronized null
                }
            }
            null
        }

        fun runOpenWebWorker() {
            while (!shouldStop()) {
                val task = tryReserveOpenWebTask() ?: break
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
                    if (outcome is FetchOutcome.Stopped) {
                        synchronized(lock) {
                            totalReserved = (totalReserved - 1).coerceAtLeast(0)
                            if (outcome.reason == FailureReason.CANCELLED && !closed.get()) {
                                nextRoundDirectTasks += task
                            }
                        }
                        if (outcome.reason == FailureReason.CHALLENGE_BLOCKED || outcome.reason == FailureReason.RATE_LIMITED) {
                            refusedOrigins += task.originKey
                        }
                        continue
                    }
                    val htmlOutcome = outcome as FetchOutcome.Html
                    val finalUrl = htmlOutcome.finalUrl
                    if (SiteBlacklistPolicy.isBlocked(finalUrl, blockedDomains())) continue
                    val doc = htmlOutcome.document
                    if (parser.isStandaloneChallenge(doc)) {
                        refusedOrigins += task.originKey
                        continue
                    }
                    val pageHost = SiteBlacklistPolicy.normalizeHost(finalUrl) ?: taskHost
                    val scanned = pagesScanned.incrementAndGet()
                    safeInvoke { onProgress(SiteCrawlProgress(baseScanned + scanned, totalBudget, pageHost)) }

                    val currentSeqStart: Long
                    synchronized(lock) {
                        currentSeqStart = nextSequence
                        nextSequence += 64L
                    }
                    var localSeq = currentSeqStart

                    val episodeLinks = if (task.kind == CrawlTaskKind.OPEN_WEB_SEED) {
                        extractEpisodePlaybackLinks(
                            document = doc,
                            basePageUrl = finalUrl,
                            expectedOriginKey = task.originKey,
                            blockedDomains = blockedDomains(),
                            terms = terms,
                            maxLinks = 6,
                        )
                    } else {
                        emptyList()
                    }

                    val directEvidence = parser.parseDocument(doc, finalUrl)
                    val hasConfirmedMedia = directEvidence?.raw?.videoConfirmed == true
                    val hasPlayerSurface = hasConfirmedMedia || hasDirectPlayerContainerOrScript(doc)
                    val treatAsDetailDirectory = task.kind == CrawlTaskKind.OPEN_WEB_SEED &&
                        episodeLinks.isNotEmpty() &&
                        (!hasPlayerSurface || (!hasConfirmedMedia && isExplicitDetailOverviewUrl(finalUrl)))

                    if (treatAsDetailDirectory) {
                        val detailTitle = resolveTitle(null, doc, finalUrl, task.anchorHint)
                        val detailDesc = extractMetaDescription(doc)
                        val detailThumb = extractOgThumbnail(doc, finalUrl) ?: task.thumbnailHint
                        val detailCtx = extractPageKeywordContext(doc)
                        val detailHit = scoreForKeyword(detailTitle, detailDesc, finalUrl, task.anchorHint, detailCtx, terms)
                        val showLabel = cleanDetailShowTitle(detailTitle ?: task.anchorHint)
                        if (detailHit.first) {
                            for ((idx, ep) in episodeLinks.take(2).withIndex()) {
                                enqueueDirectTask(
                                    BoundedCrawlTask(
                                        url = ep.url,
                                        kind = CrawlTaskKind.OPEN_WEB_EPISODE,
                                        originKey = task.originKey,
                                        priority = 15_000 - idx * 40,
                                        sequence = localSeq++,
                                        fromFriendLink = false,
                                        originHost = pageHost,
                                        anchorHint = composeEpisodeHint(showLabel, ep.anchorHint),
                                        thumbnailHint = ep.thumbnailHint ?: detailThumb,
                                    ),
                                )
                            }
                            harvestRelatedAndFriendLinks(doc, finalUrl, task.originKey, pageHost, basePriority = 8_600)
                        } else {
                            // Still a confirmed video detail site returned by keyword search: queue its episode + site videos for Friend Links.
                            val firstEp = episodeLinks.first()
                            recordDeferredFriendTask(
                                rawUrl = firstEp.url,
                                kind = CrawlTaskKind.OPEN_WEB_EPISODE,
                                originHost = pageHost,
                                priority = 8_700,
                                anchorHint = composeEpisodeHint(showLabel, firstEp.anchorHint),
                                thumbnailHint = firstEp.thumbnailHint ?: detailThumb,
                            )
                            harvestRelatedAndFriendLinks(doc, finalUrl, task.originKey, pageHost, basePriority = 8_000)
                        }
                        continue
                    }

                    val classified = classifyOpenWebVideoPage(
                        document = doc,
                        finalUrl = finalUrl,
                        originHost = pageHost,
                        anchorHint = task.anchorHint,
                        thumbnailHint = task.thumbnailHint,
                        terms = terms,
                        keyword = keyword,
                        fromVerifiedDetailHop = task.kind == CrawlTaskKind.OPEN_WEB_EPISODE,
                        videoSeedHint = task.videoSeedHint,
                    )

                    if (classified != null &&
                        !SiteBlacklistPolicy.isBlocked(classified.pageUrl, blockedDomains()) &&
                        !DownloadedPageUrlNormalizer.matches(classified.pageUrl, excludedPageUrls()) &&
                        QueryRelevanceMatcher.titleContainsQuery(classified.title, keyword)
                    ) {
                        var emitNow = false
                        synchronized(lock) {
                            val emittedCount = perOriginDirectEmitted[task.originKey] ?: 0
                            if (emittedCount < MAX_OPEN_WEB_DIRECT_ITEMS_PER_ORIGIN_ROUND) {
                                val prev = itemsById[classified.id]
                                if (prev == null || (!prev.verified && classified.verified) || classified.relevanceScore > prev.relevanceScore) {
                                    itemsById[classified.id] = classified
                                    if (prev == null) {
                                        perOriginDirectEmitted[task.originKey] = emittedCount + 1
                                    }
                                    emittedDirectUrls += classified.pageUrl
                                    emitNow = true
                                }
                            }
                        }
                        if (emitNow) {
                            safeInvoke { onItemFound(classified) }
                        } else {
                            recordDeferredFriendTask(
                                rawUrl = classified.pageUrl,
                                kind = CrawlTaskKind.FRIEND_PAGE,
                                originHost = pageHost,
                                priority = 8_500,
                                anchorHint = classified.title,
                                thumbnailHint = classified.thumbnailUrl,
                            )
                        }
                        harvestRelatedAndFriendLinks(doc, finalUrl, task.originKey, pageHost, basePriority = 8_600)
                    } else if (task.kind == CrawlTaskKind.OPEN_WEB_SEED) {
                        // Seed landed on a small site's search/category/tag or non-keyword video page.
                        val candidateLinks = extractSameSiteLinks(
                            document = doc,
                            basePageUrl = finalUrl,
                            expectedOriginKey = task.originKey,
                            terms = terms,
                            fromSearchForm = true,
                            blockedDomains = blockedDomains(),
                            limit = 6,
                        ).filter { it.keywordHit && !it.isPagination }
                        for ((idx, link) in candidateLinks.take(2).withIndex()) {
                            enqueueDirectTask(
                                BoundedCrawlTask(
                                    url = link.url,
                                    kind = CrawlTaskKind.OPEN_WEB_SEED,
                                    originKey = task.originKey,
                                    priority = 12_000 - idx * 50,
                                    sequence = localSeq++,
                                    fromFriendLink = false,
                                    originHost = pageHost,
                                    anchorHint = link.anchorHint,
                                    thumbnailHint = link.thumbnailHint,
                                ),
                            )
                        }
                        val nonKwVideo = classifyVideoPage(
                            document = doc,
                            finalUrl = finalUrl,
                            originHost = pageHost,
                            fromFriendLink = true,
                            anchorHint = task.anchorHint,
                            thumbnailHint = task.thumbnailHint,
                            terms = null,
                        )?.takeUnless { isOpenWebNonVideoNoise(doc, finalUrl, it.title) }
                        if (nonKwVideo != null) {
                            recordDeferredFriendTask(
                                rawUrl = nonKwVideo.pageUrl,
                                kind = CrawlTaskKind.FRIEND_PAGE,
                                originHost = pageHost,
                                priority = 8_550,
                                anchorHint = nonKwVideo.title,
                                thumbnailHint = nonKwVideo.thumbnailUrl,
                            )
                            harvestRelatedAndFriendLinks(doc, finalUrl, task.originKey, pageHost, basePriority = 8_000)
                        } else if (hasDirectPlayerContainerOrScript(doc) || episodeLinks.isNotEmpty()) {
                            harvestRelatedAndFriendLinks(doc, finalUrl, task.originKey, pageHost, basePriority = 7_700)
                        }
                    }
                } finally {
                    synchronized(lock) {
                        inFlightOrigins.remove(task.originKey)
                        inFlight--
                        lock.notifyAll()
                    }
                }
            }
        }

        val futures = (0 until OPEN_WEB_CONCURRENCY).map {
            openWebWorkerPool.submit { runOpenWebWorker() }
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
                val remainingMs = if (shouldStop()) 150L else (deadlineMs - monotonicMillis()).coerceAtLeast(50L) + 500L
                future.get(remainingMs, TimeUnit.MILLISECONDS)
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
                    compareByDescending<CrawledSiteVideo> { it.verified }
                        .thenByDescending { it.relevanceScore },
                )
        }
        val totalScanned = baseScanned + pagesScanned.get()

        val nextDirectContinuation = if (!closed.get()) {
            synchronized(lock) {
                val combined = LinkedHashMap<String, BoundedCrawlTask>()
                fun addRem(t: BoundedCrawlTask) {
                    if (SiteBlacklistPolicy.isBlocked(t.url, finalBlocked) || t.originKey in refusedOrigins) return
                    val dk = canonicalDedupKey(t.url) ?: t.url
                    combined.putIfAbsent(dk, t)
                }
                while (queue.isNotEmpty()) addRem(queue.poll())
                nextRoundDirectTasks.forEach(::addRem)
                val remList = combined.values
                    .sortedWith(compareByDescending<BoundedCrawlTask> { it.priority }.thenBy { it.sequence })
                    .take(MAX_CONTINUATION_FRONTIER)
                if (remList.isEmpty()) null else SiteCrawlContinuation(
                    remainingTasks = remList,
                    scheduledUrls = scheduledUrls.toSet(),
                    primaryOriginKeys = emptySet(),
                    crawlFriendLinks = crawlFriendLinks,
                    keyword = keyword,
                    preParsedTerms = terms,
                    refusedOrigins = refusedOrigins.toSet(),
                    totalPagesScannedSoFar = totalScanned,
                )
            }
        } else null

        val builtFriendContinuation = if (!closed.get()) {
            // Also seed unvisited keyword-related video websites from SERP seeds so Friend Links crawls all related video sites.
            for ((idx, seed) in seeds.withIndex()) {
                if (seed.originKey in refusedOrigins || SiteBlacklistPolicy.isBlocked(seed.url, finalBlocked)) continue
                if (isNoiseSeedForRelatedCrawl(seed.url, seed.anchorHint)) continue
                val lowerSeedUrl = seed.url.lowercase(Locale.ROOT)
                val looksLikeVideoSeed = seed.videoSeedHint ||
                    isWatchUrlPathOrQuery(lowerSeedUrl) ||
                    EXPLICIT_PLAYBACK_URL_MARKERS.any { it in lowerSeedUrl } ||
                    EXPLICIT_DETAIL_URL_MARKERS.any { it in lowerSeedUrl }
                if (!looksLikeVideoSeed) continue
                normalizeTargetHttpUrl(seed.url)?.let { http ->
                    val rootUrl = http.newBuilder().encodedPath("/").query(null).fragment(null).build().toString()
                    recordDeferredFriendTask(
                        rawUrl = rootUrl,
                        kind = CrawlTaskKind.FRIEND_ENTRY,
                        originHost = seed.originHost,
                        priority = 7_500 - minOf(600, idx * 10),
                    )
                    desktopSiblingRootUrl(http)?.let { desktopRoot ->
                        recordDeferredFriendTask(
                            rawUrl = desktopRoot,
                            kind = CrawlTaskKind.FRIEND_ENTRY,
                            originHost = seed.originHost,
                            priority = 7_460 - minOf(600, idx * 10),
                        )
                    }
                }
                if (!isRootOrLocaleHomeUrl(seed.url)) {
                    recordDeferredFriendTask(
                        rawUrl = seed.url,
                        kind = CrawlTaskKind.FRIEND_PAGE,
                        originHost = seed.originHost,
                        priority = 7_300 - minOf(600, idx * 10),
                        anchorHint = seed.anchorHint,
                    )
                }
            }
            val newFriendCont = synchronized(lock) {
                val cleanFriendTasks = deferredFriendTasks.values
                    .filterNot {
                        it.url in emittedDirectUrls ||
                            SiteBlacklistPolicy.isBlocked(it.url, finalBlocked) ||
                            it.originKey in refusedOrigins
                    }
                    .sortedWith(compareByDescending<BoundedCrawlTask> { it.priority }.thenBy { it.sequence })
                    .take(MAX_CONTINUATION_FRONTIER)
                if (cleanFriendTasks.isEmpty()) null else SiteCrawlContinuation(
                    remainingTasks = cleanFriendTasks,
                    scheduledUrls = HashSet(emittedDirectUrls),
                    primaryOriginKeys = emptySet(),
                    crawlFriendLinks = true,
                    keyword = "",
                    preParsedTerms = null,
                    refusedOrigins = refusedOrigins.toSet(),
                    totalPagesScannedSoFar = 0,
                )
            }
            SiteCrawlContinuation.mergeFriendContinuations(
                existingDeferredFriends?.withoutBlocked(finalBlocked),
                newFriendCont,
            )
        } else existingDeferredFriends?.withoutBlocked(finalBlocked)

        val outcome = when {
            cancelled() || closed.get() -> SiteCrawlOutcome.STOPPED
            finalItems.isNotEmpty() -> SiteCrawlOutcome.COMPLETED
            else -> SiteCrawlOutcome.NO_MATCHES
        }
        return OpenWebSmallSiteSearchResult(
            summary = SiteCrawlSummary(
                outcome = outcome,
                pagesScanned = totalScanned,
                pageBudget = totalBudget,
                items = finalItems,
                hasMorePages = nextDirectContinuation != null,
                continuation = nextDirectContinuation,
                remainingQueueCount = nextDirectContinuation?.remainingTasks?.size ?: 0,
            ),
            deferredFriendContinuation = builtFriendContinuation,
        )
    }

    /**
     * Crawls all internal video pages across keyword-related websites (without requiring keyword matching),
     * filtering out non-video/blog/article/homepage noise and stopping once [targetItemCount] valid video pages
     * are accumulated (or the candidate frontier is exhausted).
     */
    fun crawlOpenWebRelatedVideosPage(
        continuation: SiteCrawlContinuation,
        targetItemCount: Int,
        maxPagesToScan: Int = maxOf(120, targetItemCount.coerceAtLeast(1) * 6),
        roundTimeoutMs: Long = 45_000L,
        blockedDomains: () -> Set<String>,
        excludedPageUrls: () -> Set<String> = { emptySet() },
        existingSeriesKeys: Set<String> = emptySet(),
        cancelled: () -> Boolean = { false },
        onProgress: (SiteCrawlProgress) -> Unit = {},
    ): SiteCrawlSummary {
        val effectiveTarget = targetItemCount.coerceIn(1, 60)
        val roundMaxPages = maxPagesToScan.coerceIn(effectiveTarget, 200)
        val baseScanned = continuation.totalPagesScannedSoFar
        if (closed.get() || cancelled()) {
            return SiteCrawlSummary(
                outcome = SiteCrawlOutcome.STOPPED,
                pagesScanned = baseScanned,
                pageBudget = baseScanned + roundMaxPages,
                items = emptyList(),
                hasMorePages = continuation.remainingTasks.isNotEmpty(),
                continuation = continuation,
                remainingQueueCount = continuation.remainingTasks.size,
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

        val deadlineMs = monotonicMillis() + roundTimeoutMs.coerceIn(10_000L, 75_000L)
        val totalBudget = baseScanned + roundMaxPages
        val lock = Object()
        val queue = PriorityQueue<BoundedCrawlTask>(
            compareByDescending<BoundedCrawlTask> { it.priority }.thenBy { it.sequence },
        )
        val deferredTasks = ArrayList<BoundedCrawlTask>()
        val cappedDomainOverflowTasks = ArrayList<BoundedCrawlTask>()
        val scheduledUrls = HashSet<String>(continuation.scheduledUrls)
        val scheduledDedupKeys = HashSet<String>().apply {
            continuation.scheduledUrls.forEach { u -> canonicalDedupKey(u)?.let(::add) }
        }
        var nextSequence = (continuation.remainingTasks.maxOfOrNull { it.sequence } ?: 0L) + 1L
        var inFlight = 0
        var totalReserved = 0
        var perDomainCapExpanded = false
        val inFlightPerDomain = HashMap<String, Int>()
        val perDomainQueued = HashMap<String, Int>()
        val perDomainReserved = HashMap<String, Int>()
        val perDomainCompleted = HashMap<String, Int>()
        val perDomainEmitted = HashMap<String, Int>()
        val pagesScanned = AtomicInteger(0)
        val itemsById = LinkedHashMap<String, CrawledSiteVideo>()
        val overflowEpisodeById = LinkedHashMap<String, CrawledSiteVideo>()
        val seenSeriesKeys = HashSet<String>(existingSeriesKeys)
        val overflowSeriesCount = HashMap<String, Int>()
        val refusedOrigins = ConcurrentHashMap.newKeySet<String>().apply { addAll(continuation.refusedOrigins) }
        val sessionCalls = ConcurrentHashMap.newKeySet<Call>()

        val initialBlocked = blockedDomains()
        synchronized(lock) {
            continuation.remainingTasks.forEach { task ->
                if (SiteBlacklistPolicy.isBlocked(task.url, initialBlocked)) return@forEach
                val dk = canonicalDedupKey(task.url) ?: task.url
                scheduledDedupKeys.add(dk)
                scheduledUrls.add(task.url)
                val domKey = domainGroupKey(task.url, task.originHost)
                val qCount = perDomainQueued[domKey] ?: 0
                perDomainQueued[domKey] = qCount + 1
                val spreadPenalty = if (qCount >= 2) (qCount - 1) * 90 else 0
                queue.add(if (spreadPenalty > 0) task.copy(priority = task.priority - spreadPenalty) else task)
            }
        }

        fun shouldStop(): Boolean = closed.get() || cancelled() || monotonicMillis() >= deadlineMs

        fun enqueueRelatedTask(task: BoundedCrawlTask) {
            synchronized(lock) {
                if (closed.get() || cancelled()) return
                if (SiteBlacklistPolicy.isBlocked(task.url, blockedDomains()) || task.originKey in refusedOrigins) return
                val dk = canonicalDedupKey(task.url) ?: task.url
                if (!scheduledDedupKeys.add(dk)) return
                scheduledUrls.add(task.url)
                val domKey = domainGroupKey(task.url, task.originHost)
                val qCount = perDomainQueued[domKey] ?: 0
                perDomainQueued[domKey] = qCount + 1
                val adjustedTask = if (task.kind == CrawlTaskKind.OPEN_WEB_EPISODE) {
                    task
                } else {
                    task.copy(priority = task.priority - minOf(4_500, qCount * 130))
                }
                if (itemsById.size >= effectiveTarget) {
                    deferredTasks += adjustedTask
                } else {
                    queue.add(adjustedTask)
                    lock.notifyAll()
                }
            }
        }

        fun tryReserveRelatedTask(): BoundedCrawlTask? = synchronized(lock) {
            while (!shouldStop()) {
                if (itemsById.size >= effectiveTarget) return@synchronized null
                var picked: BoundedCrawlTask? = null
                val skippedBusyDomain = ArrayList<BoundedCrawlTask>(4)
                while (queue.isNotEmpty()) {
                    val candidate = queue.poll()
                    val blocked = blockedDomains()
                    if (SiteBlacklistPolicy.isBlocked(candidate.url, blocked) || candidate.originKey in refusedOrigins) {
                        continue
                    }
                    if (candidate.kind != CrawlTaskKind.FRIEND_ENTRY && !perDomainCapExpanded) {
                        val candHost = SiteBlacklistPolicy.normalizeHost(candidate.url) ?: candidate.originHost
                        val preSeries = computeSeriesGroupingKey(candHost, candidate.url, candidate.anchorHint)
                        if (preSeries in seenSeriesKeys) {
                            cappedDomainOverflowTasks += candidate.copy(priority = candidate.priority - 4_000)
                            continue
                        }
                    }
                    val isEpisodeHop = candidate.kind == CrawlTaskKind.OPEN_WEB_EPISODE
                    val allowedMax = if (isEpisodeHop) roundMaxPages + 6 else roundMaxPages
                    if (totalReserved >= allowedMax) {
                        deferredTasks += candidate
                        continue
                    }
                    val domKey = domainGroupKey(candidate.url, candidate.originHost)
                    val domCompleted = perDomainCompleted[domKey] ?: 0
                    val domEmitted = perDomainEmitted[domKey] ?: 0
                    if (domCompleted >= 6 && domEmitted == 0) {
                        // Cut off unproductive non-video / pure-SPA domains after 6 zero-yield pages.
                        continue
                    }
                    val domReserved = perDomainReserved[domKey] ?: 0
                    val softDomainCap = if (perDomainCapExpanded) {
                        MAX_RELATED_SITE_PAGES_PER_ORIGIN * 2
                    } else {
                        MAX_RELATED_SITE_SOFT_DOMAIN_PAGES
                    }
                    val maxPerDomain = if (isEpisodeHop) softDomainCap + 4 else softDomainCap
                    if (domReserved >= maxPerDomain) {
                        cappedDomainOverflowTasks += candidate
                        continue
                    }
                    val activeOnDomain = inFlightPerDomain[domKey] ?: 0
                    val maxActiveOnDomain = if (perDomainCapExpanded) 4 else 2
                    if (activeOnDomain >= maxActiveOnDomain) {
                        skippedBusyDomain += candidate
                        continue
                    }
                    perDomainReserved[domKey] = domReserved + 1
                    inFlightPerDomain[domKey] = activeOnDomain + 1
                    totalReserved++
                    picked = candidate
                    break
                }
                skippedBusyDomain.forEach(queue::add)
                if (picked != null) {
                    inFlight++
                    return@synchronized picked
                }
                if (!perDomainCapExpanded &&
                    skippedBusyDomain.isEmpty() &&
                    queue.isEmpty() &&
                    itemsById.size < effectiveTarget &&
                    totalReserved < roundMaxPages &&
                    cappedDomainOverflowTasks.isNotEmpty()
                ) {
                    // Other domains have no runnable tasks; immediately unlock productive domains without waiting for slow in-flight hosts.
                    perDomainCapExpanded = true
                    cappedDomainOverflowTasks.forEach(queue::add)
                    cappedDomainOverflowTasks.clear()
                    continue
                }
                if (inFlight == 0) return@synchronized null
                val waitMs = minOf(40L, (deadlineMs - monotonicMillis()).coerceAtLeast(1L))
                try {
                    lock.wait(waitMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@synchronized null
                }
            }
            null
        }

        fun admitRelatedVideo(item: CrawledSiteVideo, domainKeyForQuota: String, originKeyForTask: String) {
            val blocked = blockedDomains()
            val excluded = excludedPageUrls()
            if (SiteBlacklistPolicy.isBlocked(item.pageUrl, blocked) ||
                SiteBlacklistPolicy.isBlocked(item.host, blocked) ||
                DownloadedPageUrlNormalizer.matches(item.pageUrl, excluded)
            ) {
                return
            }
            val seriesKey = computeSeriesGroupingKey(item.host, item.pageUrl, item.title)
            synchronized(lock) {
                if (item.id in itemsById || item.id in overflowEpisodeById) return
                if (itemsById.size >= effectiveTarget) {
                    deferredTasks += BoundedCrawlTask(
                        url = item.pageUrl,
                        kind = CrawlTaskKind.FRIEND_PAGE,
                        originKey = originKeyForTask,
                        priority = 15_500,
                        sequence = nextSequence++,
                        fromFriendLink = true,
                        originHost = item.originHost,
                        anchorHint = item.title,
                        thumbnailHint = item.thumbnailUrl,
                    )
                    return
                }
                if (seenSeriesKeys.add(seriesKey)) {
                    itemsById[item.id] = item
                    perDomainEmitted[domainKeyForQuota] = (perDomainEmitted[domainKeyForQuota] ?: 0) + 1
                    if (itemsById.size >= effectiveTarget) {
                        lock.notifyAll()
                    }
                } else {
                    val extra = overflowSeriesCount[seriesKey] ?: 0
                    if (extra < 1) {
                        overflowSeriesCount[seriesKey] = extra + 1
                        overflowEpisodeById[item.id] = item
                    }
                }
            }
        }

        fun runRelatedWorker() {
            while (!shouldStop()) {
                val task = tryReserveRelatedTask() ?: break
                val taskHost = SiteBlacklistPolicy.normalizeHost(task.url) ?: task.originHost
                val taskDomKey = domainGroupKey(task.url, task.originHost)
                try {
                    val outcome = fetchHtml(
                        targetUrl = task.url,
                        deadlineMs = deadlineMs,
                        blockedDomains = blockedDomains,
                        refusedOrigins = refusedOrigins,
                        sessionCalls = sessionCalls,
                        cancelled = cancelled,
                    )
                    if (outcome is FetchOutcome.Stopped) {
                        synchronized(lock) {
                            totalReserved = (totalReserved - 1).coerceAtLeast(0)
                            if (outcome.reason == FailureReason.CANCELLED && !closed.get()) {
                                deferredTasks += task
                            }
                        }
                        if (outcome.reason == FailureReason.CHALLENGE_BLOCKED || outcome.reason == FailureReason.RATE_LIMITED) {
                            refusedOrigins += task.originKey
                        }
                        continue
                    }
                    val htmlOutcome = outcome as FetchOutcome.Html
                    val finalUrl = htmlOutcome.finalUrl
                    if (SiteBlacklistPolicy.isBlocked(finalUrl, blockedDomains())) continue
                    val doc = htmlOutcome.document
                    if (parser.isStandaloneChallenge(doc)) {
                        refusedOrigins += task.originKey
                        continue
                    }
                    val pageHost = SiteBlacklistPolicy.normalizeHost(finalUrl) ?: taskHost
                    val effectiveOriginHost = task.originHost.ifBlank { pageHost }
                    val scanned = pagesScanned.incrementAndGet()
                    safeInvoke { onProgress(SiteCrawlProgress(baseScanned + scanned, totalBudget, pageHost)) }

                    val currentSeqStart: Long
                    val domainEmittedNow: Int
                    synchronized(lock) {
                        currentSeqStart = nextSequence
                        nextSequence += 96L
                        domainEmittedNow = perDomainEmitted[taskDomKey] ?: 0
                    }
                    var localSeq = currentSeqStart

                    // 1. If this is a show/movie detail directory page, hop 1 step into its episode playback page
                    //    AND harvest other recommended show links on the same site.
                    val detailEpisodes = if (task.kind != CrawlTaskKind.OPEN_WEB_EPISODE) {
                        extractEpisodePlaybackLinks(
                            document = doc,
                            basePageUrl = finalUrl,
                            expectedOriginKey = task.originKey,
                            blockedDomains = blockedDomains(),
                            terms = null,
                            maxLinks = 3,
                        )
                    } else {
                        emptyList()
                    }
                    val directEvidence = if (detailEpisodes.isNotEmpty()) parser.parseDocument(doc, finalUrl) else null
                    val isDetailOverview = detailEpisodes.isNotEmpty() &&
                        directEvidence?.raw?.videoConfirmed != true &&
                        (!hasDirectPlayerContainerOrScript(doc) || isExplicitDetailOverviewUrl(finalUrl))

                    if (isDetailOverview) {
                        val detailTitle = cleanDetailShowTitle(resolveTitle(null, doc, finalUrl, task.anchorHint))
                        val detailThumb = extractOgThumbnail(doc, finalUrl) ?: task.thumbnailHint
                        val topEp = detailEpisodes.first()
                        enqueueRelatedTask(
                            BoundedCrawlTask(
                                url = topEp.url,
                                kind = CrawlTaskKind.OPEN_WEB_EPISODE,
                                originKey = task.originKey,
                                priority = 14_500 - domainEmittedNow * 220,
                                sequence = localSeq++,
                                fromFriendLink = true,
                                originHost = effectiveOriginHost,
                                anchorHint = composeEpisodeHint(detailTitle, topEp.anchorHint),
                                thumbnailHint = topEp.thumbnailHint ?: detailThumb,
                            ),
                        )
                        val otherShowLinks = extractSameSiteRelatedLinks(
                            document = doc,
                            basePageUrl = finalUrl,
                            expectedOriginKey = task.originKey,
                            blockedDomains = blockedDomains(),
                            limit = 16,
                        )
                        for ((idx, link) in otherShowLinks.withIndex()) {
                            val kind = if (link.isPagination) CrawlTaskKind.FRIEND_ENTRY else CrawlTaskKind.FRIEND_PAGE
                            val childOrigin = normalizeTargetHttpUrl(link.url)?.let(::originKey) ?: task.originKey
                            enqueueRelatedTask(
                                BoundedCrawlTask(
                                    url = link.url,
                                    kind = kind,
                                    originKey = childOrigin,
                                    priority = 7_600 + minOf(350, link.score) - domainEmittedNow * 220 - idx * 15,
                                    sequence = localSeq++,
                                    fromFriendLink = true,
                                    originHost = effectiveOriginHost,
                                    anchorHint = link.anchorHint,
                                    thumbnailHint = link.thumbnailHint,
                                ),
                            )
                        }
                        continue
                    }

                    // 2. Classify as a real video playback/watch page (no keyword matching required).
                    val rawVideo = classifyVideoPage(
                        document = doc,
                        finalUrl = finalUrl,
                        originHost = effectiveOriginHost,
                        fromFriendLink = true,
                        anchorHint = task.anchorHint,
                        thumbnailHint = task.thumbnailHint,
                        terms = null,
                    )
                    val validVideo = rawVideo
                        ?.takeUnless { isOpenWebNonVideoNoise(doc, finalUrl, it.title) }
                        ?.let { item ->
                            val shouldMergeHint = !task.anchorHint.isNullOrBlank() && (
                                task.kind == CrawlTaskKind.OPEN_WEB_EPISODE ||
                                    item.title.isNullOrBlank() ||
                                    EPISODE_PLAY_LABEL_REGEX.matches(item.title.trim())
                                )
                            if (shouldMergeHint) {
                                item.copy(title = mergeShowHintAndPageTitle(task.anchorHint!!, item.title))
                            } else {
                                item
                            }
                        }
                    if (validVideo != null) {
                        admitRelatedVideo(validVideo, taskDomKey, task.originKey)
                    }

                    // 3. Follow internal video, detail, and category links on this website so all video pages can be crawled.
                    val linkLimit = if (task.kind == CrawlTaskKind.FRIEND_ENTRY || validVideo == null) 48 else 18
                    val sameSiteLinks = extractSameSiteRelatedLinks(
                        document = doc,
                        basePageUrl = finalUrl,
                        expectedOriginKey = task.originKey,
                        blockedDomains = blockedDomains(),
                        limit = linkLimit,
                    )

                    if (task.kind == CrawlTaskKind.FRIEND_ENTRY && validVideo == null) {
                        val spaItems = extractSpaOrRssEntryVideos(
                            document = doc,
                            finalUrl = finalUrl,
                            originKey = task.originKey,
                            originHost = effectiveOriginHost,
                            keyword = "",
                            terms = null,
                            hasSameSiteHtmlLinks = sameSiteLinks.isNotEmpty(),
                            deadlineMs = deadlineMs,
                            blockedDomains = blockedDomains,
                            refusedOrigins = refusedOrigins,
                            sessionCalls = sessionCalls,
                            cancelled = cancelled,
                        )
                        for (spa in spaItems) {
                            if (!isOpenWebNoiseUrlOrTitle(spa.pageUrl, spa.title)) {
                                admitRelatedVideo(
                                    spa.copy(fromFriendLink = true, originHost = effectiveOriginHost),
                                    taskDomKey,
                                    task.originKey,
                                )
                            }
                        }
                    }

                    for ((idx, link) in sameSiteLinks.withIndex()) {
                        val isListingHop = link.isPagination
                        val basePri = if (isListingHop) 5_400 else 8_200
                        val childOrigin = normalizeTargetHttpUrl(link.url)?.let(::originKey) ?: task.originKey
                        enqueueRelatedTask(
                            BoundedCrawlTask(
                                url = link.url,
                                kind = if (isListingHop) CrawlTaskKind.FRIEND_ENTRY else CrawlTaskKind.FRIEND_PAGE,
                                originKey = childOrigin,
                                priority = basePri + minOf(350, link.score) - domainEmittedNow * 220 - idx * 12,
                                sequence = localSeq++,
                                fromFriendLink = true,
                                originHost = effectiveOriginHost,
                                anchorHint = link.anchorHint,
                                thumbnailHint = link.thumbnailHint,
                            ),
                        )
                    }

                    // 4. One-hop partner video friend-links from primary related-site roots as low-priority backup.
                    if (task.kind == CrawlTaskKind.FRIEND_ENTRY && pageHost.equals(effectiveOriginHost, ignoreCase = true)) {
                        val extFriends = SiteFriendLinkExtractor.extract(
                            document = doc,
                            basePageUrl = finalUrl,
                            blockedDomains = blockedDomains(),
                            maxLinks = 6,
                            explicitOnly = true,
                        )
                        for ((idx, friend) in extFriends.withIndex()) {
                            val friendHttp = normalizeTargetHttpUrl(friend.rootUrl) ?: continue
                            enqueueRelatedTask(
                                BoundedCrawlTask(
                                    url = friendHttp.toString(),
                                    kind = CrawlTaskKind.FRIEND_ENTRY,
                                    originKey = originKey(friendHttp),
                                    priority = 4_200 - idx * 30,
                                    sequence = localSeq++,
                                    fromFriendLink = true,
                                    originHost = effectiveOriginHost,
                                    anchorHint = friend.anchorText,
                                ),
                            )
                        }
                    }
                } finally {
                    synchronized(lock) {
                        perDomainCompleted[taskDomKey] = (perDomainCompleted[taskDomKey] ?: 0) + 1
                        val rem = ((inFlightPerDomain[taskDomKey] ?: 1) - 1).coerceAtLeast(0)
                        if (rem == 0) inFlightPerDomain.remove(taskDomKey) else inFlightPerDomain[taskDomKey] = rem
                        inFlight--
                        lock.notifyAll()
                    }
                }
            }
        }

        val futures = (0 until OPEN_WEB_CONCURRENCY).map {
            openWebWorkerPool.submit { runRelatedWorker() }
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
                val remainingMs = if (shouldStop()) 150L else (deadlineMs - monotonicMillis()).coerceAtLeast(50L) + 500L
                future.get(remainingMs, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                future.cancel(true)
            }
        }

        val finalBlocked = blockedDomains()
        val finalExcluded = excludedPageUrls()
        val finalItems = synchronized(lock) {
            if (itemsById.size < effectiveTarget && overflowEpisodeById.isNotEmpty()) {
                for ((id, extraItem) in overflowEpisodeById) {
                    if (itemsById.size >= effectiveTarget) break
                    itemsById.putIfAbsent(id, extraItem)
                }
            }
            itemsById.values
                .filterNot {
                    SiteBlacklistPolicy.isBlocked(it.pageUrl, finalBlocked) ||
                        SiteBlacklistPolicy.isBlocked(it.host, finalBlocked) ||
                        DownloadedPageUrlNormalizer.matches(it.pageUrl, finalExcluded)
                }
                .take(effectiveTarget)
        }
        val totalScanned = baseScanned + pagesScanned.get()
        val nextContinuation = if (!closed.get()) {
            synchronized(lock) {
                val combined = LinkedHashMap<String, BoundedCrawlTask>()
                fun keepTask(t: BoundedCrawlTask) {
                    if (SiteBlacklistPolicy.isBlocked(t.url, finalBlocked) || t.originKey in refusedOrigins) return
                    val dk = canonicalDedupKey(t.url) ?: t.url
                    combined.putIfAbsent(dk, t)
                }
                while (queue.isNotEmpty()) keepTask(queue.poll())
                deferredTasks.forEach(::keepTask)
                cappedDomainOverflowTasks.forEach(::keepTask)
                val remaining = combined.values
                    .sortedWith(compareByDescending<BoundedCrawlTask> { it.priority }.thenBy { it.sequence })
                    .take(MAX_CONTINUATION_FRONTIER)
                if (remaining.isEmpty()) null else SiteCrawlContinuation(
                    remainingTasks = remaining,
                    scheduledUrls = scheduledUrls.toSet(),
                    primaryOriginKeys = emptySet(),
                    crawlFriendLinks = true,
                    keyword = "",
                    preParsedTerms = null,
                    refusedOrigins = refusedOrigins.toSet(),
                    totalPagesScannedSoFar = totalScanned,
                )
            }
        } else null

        val outcome = when {
            cancelled() || closed.get() -> SiteCrawlOutcome.STOPPED
            finalItems.isNotEmpty() -> SiteCrawlOutcome.COMPLETED
            else -> SiteCrawlOutcome.NO_MATCHES
        }
        return SiteCrawlSummary(
            outcome = outcome,
            pagesScanned = totalScanned,
            pageBudget = totalBudget,
            items = finalItems,
            hasMorePages = nextContinuation != null,
            continuation = nextContinuation,
            remainingQueueCount = nextContinuation?.remainingTasks?.size ?: 0,
        )
    }

    private fun extractSameSiteRelatedLinks(
        document: Document,
        basePageUrl: String,
        expectedOriginKey: String,
        blockedDomains: Set<String>,
        limit: Int,
    ): List<ScoredLink> {
        val baseUri = try { URI(basePageUrl) } catch (_: Exception) { return emptyList() }
        val baseDedupKey = canonicalDedupKey(basePageUrl) ?: basePageUrl
        val expectedDomGroup = domainGroupKey(basePageUrl, baseUri.host.orEmpty())
        val seen = linkedMapOf<String, ScoredLink>()
        for (anchor in document.select("a[href]").take(650)) {
            val rawHref = anchor.attr("href").trim()
            if (rawHref.isEmpty() || rawHref.startsWith("#") || rawHref.startsWith("javascript:", ignoreCase = true)) continue
            val resolved = try { baseUri.resolve(rawHref).toString().substringBefore('#') } catch (_: Exception) { continue }
            val rawHttp = normalizeTargetHttpUrl(resolved) ?: continue
            if (originKey(rawHttp) != expectedOriginKey &&
                domainGroupKey(rawHttp.toString(), rawHttp.host) != expectedDomGroup
            ) {
                continue
            }
            val http = stripTrackingQueryParams(rawHttp)
            val normalizedUrl = http.toString()
            val dedupKey = canonicalDedupKey(normalizedUrl) ?: normalizedUrl
            if (dedupKey == baseDedupKey) continue
            if (SiteBlacklistPolicy.isBlocked(normalizedUrl, blockedDomains)) continue

            val path = http.encodedPath.lowercase(Locale.ROOT)
            if (EXCLUDED_ASSET_EXTENSIONS.any { path.endsWith(it) } || EXCLUDED_MEDIA_EXTENSIONS.any { path.endsWith(it) }) continue
            if (isRootOrLocaleHomeUrl(normalizedUrl)) continue
            val segments = path.split('/').filter { it.isNotEmpty() }
            if (segments.any { it in LINK_SKIP_SEGMENTS || it in ARTICLE_OR_BLOG_SEGMENTS }) continue
            if (DATE_BLOG_PATH_REGEX.containsMatchIn(path) && segments.none { it in EXPLICIT_VIDEO_SEGMENTS }) continue

            val anchorText = anchor.text().trim().replace(WHITESPACE_COLLAPSE_REGEX, " ").take(120)
            val hint = extractAnchorHint(anchor)
            val thumbHint = extractAnchorThumbnailHint(anchor, baseUri)
            val queryLower = http.encodedQuery?.lowercase(Locale.ROOT).orEmpty()
            val hasExplicitPlay = EXPLICIT_PLAYBACK_URL_MARKERS.any { it in path || it in queryLower } ||
                EPISODE_PATH_TAIL_REGEX.containsMatchIn(path)
            val hasWatchOrDetail = hasExplicitPlay || isWatchUrlPathOrQuery(path) ||
                http.queryParameterNames.any { it.lowercase(Locale.ROOT) in VIDEO_QUERY_KEYS }
            val isVodCategoryOrPage = !hasWatchOrDetail && (
                VOD_CHANNEL_LIST_REGEX.containsMatchIn(path) ||
                    segments.any { it in VOD_CHANNEL_SEGMENTS } ||
                    isPaginationLink(anchor, path, http, anchorText)
                )

            if (!hasWatchOrDetail && !isVodCategoryOrPage && thumbHint == null) continue
            if (!hasWatchOrDetail && !isVodCategoryOrPage && segments.size > 3) continue

            var score = when {
                hasExplicitPlay -> 380
                hasWatchOrDetail -> 280
                isVodCategoryOrPage -> 150
                else -> 110
            }
            if (thumbHint != null) score += 140
            if (!hint.isNullOrBlank() && hint.length in 2..48) score += 40

            val existing = seen[dedupKey]
            if (existing == null || score > existing.score) {
                seen[dedupKey] = ScoredLink(
                    url = normalizedUrl,
                    score = score,
                    anchorHint = hint ?: existing?.anchorHint,
                    thumbnailHint = thumbHint ?: existing?.thumbnailHint,
                    isPagination = isVodCategoryOrPage,
                )
            } else if (existing.thumbnailHint == null && thumbHint != null) {
                seen[dedupKey] = existing.copy(thumbnailHint = thumbHint, anchorHint = existing.anchorHint ?: hint)
            }
        }
        if (seen.size < limit) {
            extractEmbeddedScriptWatchLinks(
                document = document,
                baseUri = baseUri,
                baseDedupKey = baseDedupKey,
                expectedOriginKey = expectedOriginKey,
                expectedDomainGroup = expectedDomGroup,
                terms = null,
                fromSearchForm = false,
                blockedDomains = blockedDomains,
                seen = seen,
                maxTotal = limit * 2,
            )
        }
        return seen.values.sortedByDescending { it.score }.take(limit)
    }

    fun computeSeriesGroupingKey(host: String, pageUrl: String, title: String?): String {
        val normHost = host.lowercase(Locale.ROOT)
        val lowerUrl = pageUrl.lowercase(Locale.ROOT)
        VOD_PLAY_SERIES_ID_REGEX.find(lowerUrl)?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }?.let { sid ->
            return "$normHost|sid:$sid"
        }
        val cleanTitle = title?.trim()?.replace(WHITESPACE_COLLAPSE_REGEX, " ").orEmpty()
        if (cleanTitle.isNotEmpty()) {
            val stripped = SERIES_EPISODE_SUFFIX_REGEX.replace(cleanTitle, "").trim(' ', '-', '_', '·', '|', ':')
            if (stripped.length >= 2 && stripped.length < cleanTitle.length) {
                return "$normHost|show:${QueryRelevanceMatcher.normalizeText(stripped)}"
            }
        }
        return canonicalDedupKey(pageUrl) ?: pageUrl
    }

    private fun desktopSiblingRootUrl(http: HttpUrl): String? {
        val lowerHost = http.host.lowercase(Locale.ROOT)
        if (lowerHost == "127.0.0.1" || lowerHost == "localhost" || lowerHost.matches(NUMERIC_HOST_REGEX)) return null
        val domGroup = domainGroupKey(http.toString(), lowerHost)
        if (lowerHost == domGroup || lowerHost == "www.$domGroup") return null
        if (MOBILE_OR_ALT_SUBDOMAIN_PREFIXES.none { lowerHost.startsWith(it) }) return null
        return "${http.scheme}://www.$domGroup/"
    }

    private fun domainGroupKey(url: String, fallbackHost: String): String {
        val http = normalizeTargetHttpUrl(url)
        val host = (http?.let { SiteBlacklistPolicy.normalizeHost(it.toString()) } ?: fallbackHost).lowercase(Locale.ROOT)
        if (host == "127.0.0.1" || host == "localhost" || host.matches(NUMERIC_HOST_REGEX)) {
            return if (http != null) "${host}:${http.port}" else host
        }
        val labels = host.split('.').filter { it.isNotEmpty() }
        if (labels.size <= 2) return host
        val tail2 = "${labels[labels.size - 2]}.${labels.last()}"
        return if (tail2 in MULTI_PART_PUBLIC_SUFFIXES && labels.size >= 3) {
            "${labels[labels.size - 3]}.$tail2"
        } else {
            tail2
        }
    }

    fun isOpenWebNoiseUrlOrTitle(
        pageUrl: String,
        title: String?,
        verifiedVideoPage: Boolean = false,
    ): Boolean {
        val http = normalizeTargetHttpUrl(pageUrl) ?: return true
        val pathLower = http.encodedPath.lowercase(Locale.ROOT)
        val queryLower = http.encodedQuery?.lowercase(Locale.ROOT).orEmpty()
        val fullHost = http.host.lowercase(Locale.ROOT)
        val hasVideoQueryId = http.queryParameterNames.any { name ->
            name.lowercase(Locale.ROOT) in VIDEO_QUERY_KEYS && !http.queryParameter(name).isNullOrBlank()
        }
        val hasVideoHostPrefix = EXPLICIT_VIDEO_HOST_PREFIXES.any { fullHost.startsWith(it) }
        val hasExplicitPlayUrl = hasVideoHostPrefix ||
            EXPLICIT_PLAYBACK_URL_MARKERS.any { it in pathLower || it in queryLower } ||
            EPISODE_PATH_TAIL_REGEX.containsMatchIn(pathLower) ||
            PORTAL_VIDEO_ID_PATH_REGEX.containsMatchIn(pathLower)

        if (isRootOrLocaleHomePath(pathLower) && !hasVideoQueryId && !hasExplicitPlayUrl) {
            return true
        }
        val segments = pathLower.split('/').filter { it.isNotEmpty() }
        if (segments.size == 1 && segments.first() in SINGLE_SEGMENT_CHANNEL_ROOTS && !hasVideoQueryId && !hasExplicitPlayUrl) {
            return true
        }
        if (!hasExplicitPlayUrl) {
            val hostLabels = fullHost.split('.').filter { it.isNotEmpty() }
            val subPrefixes = if (verifiedVideoPage) HARD_OPEN_WEB_NOISE_SUBDOMAIN_PREFIXES else OPEN_WEB_NOISE_SUBDOMAIN_PREFIXES
            if (hostLabels.size >= 3 && subPrefixes.any { fullHost.startsWith(it) }) {
                return true
            }
            val blockedSegments = if (verifiedVideoPage) HARD_OPEN_WEB_NON_VIDEO_PATH_SEGMENTS else OPEN_WEB_NON_VIDEO_PATH_SEGMENTS
            if (segments.any { it in blockedSegments || SEARCH_OR_TOPIC_SEGMENT_REGEX.containsMatchIn(it) }) {
                return true
            }
            if (!verifiedVideoPage && DATE_BLOG_PATH_REGEX.containsMatchIn(pathLower) && segments.none { it in EXPLICIT_VIDEO_SEGMENTS }) {
                return true
            }
        }
        val t = title?.trim().orEmpty()
        if (t.isNotEmpty() && LISTING_OR_STOCK_PACK_TITLE_REGEX.containsMatchIn(t)) {
            return true
        }
        if (!hasExplicitPlayUrl && t.isNotEmpty() && SEO_QA_NOISE_TITLE_REGEX.containsMatchIn(t)) {
            return true
        }
        return false
    }

    private fun isNoiseSeedForRelatedCrawl(seedUrl: String, titleHint: String?): Boolean {
        if (isRootOrLocaleHomeUrl(seedUrl)) {
            val http = normalizeTargetHttpUrl(seedUrl) ?: return true
            val fullHost = http.host.lowercase(Locale.ROOT)
            val hostLabels = fullHost.split('.').filter { it.isNotEmpty() }
            return hostLabels.size >= 3 && OPEN_WEB_NOISE_SUBDOMAIN_PREFIXES.any { fullHost.startsWith(it) }
        }
        return isOpenWebNoiseUrlOrTitle(seedUrl, titleHint)
    }

    private fun isRootOrLocaleHomeUrl(rawUrl: String): Boolean {
        val http = normalizeTargetHttpUrl(rawUrl) ?: return false
        val hasVideoQueryId = http.queryParameterNames.any { name ->
            name.lowercase(Locale.ROOT) in VIDEO_QUERY_KEYS && !http.queryParameter(name).isNullOrBlank()
        }
        if (hasVideoQueryId) return false
        return isRootOrLocaleHomePath(http.encodedPath.lowercase(Locale.ROOT))
    }

    private fun isRootOrLocaleHomePath(pathLower: String): Boolean =
        pathLower.isEmpty() || pathLower in HOME_INDEX_PATHS || LOCALE_ROOT_PATH_REGEX.matches(pathLower)

    private fun isOpenWebNonVideoNoise(
        document: Document,
        finalUrl: String,
        title: String?,
        verifiedVideoSeed: Boolean = false,
    ): Boolean {
        if (isOpenWebNoiseUrlOrTitle(finalUrl, title, verifiedVideoPage = verifiedVideoSeed)) return true
        val http = normalizeTargetHttpUrl(finalUrl) ?: return true
        val pathLower = http.encodedPath.lowercase(Locale.ROOT)
        val queryLower = http.encodedQuery?.lowercase(Locale.ROOT).orEmpty()
        val fullHost = http.host.lowercase(Locale.ROOT)
        val hasExplicitPlayUrl = EXPLICIT_VIDEO_HOST_PREFIXES.any { fullHost.startsWith(it) } ||
            EXPLICIT_PLAYBACK_URL_MARKERS.any { it in pathLower || it in queryLower } ||
            EPISODE_PATH_TAIL_REGEX.containsMatchIn(pathLower) ||
            PORTAL_VIDEO_ID_PATH_REGEX.containsMatchIn(pathLower)
        if (document.select("video").size >= 4 && !hasExplicitPlayUrl) {
            // Multi-video gallery / stock-video grid index page, not an individual video playback page.
            return true
        }
        if (hasExplicitPlayUrl) return false

        val segments = pathLower.split('/').filter { it.isNotEmpty() }
        val hasExplicitVideoSegment = segments.any { it in EXPLICIT_VIDEO_SEGMENTS } ||
            http.queryParameterNames.any { it.lowercase(Locale.ROOT) in VIDEO_QUERY_KEYS }
        val hasInlineVodConfig = document.select("script:not([src])").take(16).any { script ->
            val data = script.data()
            data.isNotBlank() && INLINE_PLAYER_CONFIG_REGEX.containsMatchIn(data)
        }
        val domVideos = document.select("video")
        if (domVideos.isNotEmpty() &&
            !hasExplicitVideoSegment &&
            !hasInlineVodConfig &&
            domVideos.all { it.hasAttr("loop") && it.hasAttr("muted") && !it.hasAttr("controls") }
        ) {
            return true
        }
        val ogType = document.selectFirst("meta[property=og:type]")?.attr("content")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if ((ogType == "website" || ogType == "blog") && !hasInlineVodConfig && !hasExplicitVideoSegment && !verifiedVideoSeed) {
            return true
        }
        val hasBlogCommentOrCms = document.selectFirst(
            "#commentform, form[action*=wp-comments-post], body.single-post, meta[name=generator][content*=WordPress]",
        ) != null
        val proseLength by lazy(LazyThreadSafetyMode.NONE) {
            document.select("article p, .entry-content p, .post-content p, .article-content p, .article-body p, main p")
                .take(25)
                .sumOf { it.text().length }
        }
        if (ogType == "article" && !hasInlineVodConfig) {
            if ((!hasExplicitVideoSegment && !verifiedVideoSeed) || hasBlogCommentOrCms || proseLength >= 500) return true
        }
        if (!hasExplicitVideoSegment && !hasInlineVodConfig) {
            if (hasBlogCommentOrCms || proseLength >= if (verifiedVideoSeed) 500 else 800) return true
        }
        return false
    }

    private fun classifyOpenWebVideoPage(
        document: Document,
        finalUrl: String,
        originHost: String,
        anchorHint: String?,
        thumbnailHint: String?,
        terms: QueryTerms,
        keyword: String,
        fromVerifiedDetailHop: Boolean,
        videoSeedHint: Boolean = false,
    ): CrawledSiteVideo? {
        val baseItem = classifyVideoPage(
            document = document,
            finalUrl = finalUrl,
            originHost = originHost,
            fromFriendLink = false,
            anchorHint = anchorHint,
            thumbnailHint = thumbnailHint,
            terms = terms,
        ) ?: return null

        if (isOpenWebNonVideoNoise(document, finalUrl, baseItem.title, verifiedVideoSeed = videoSeedHint && baseItem.verified)) {
            return null
        }

        if (QueryRelevanceMatcher.titleContainsQuery(baseItem.title, keyword)) {
            return baseItem.copy(keywordMatched = true)
        }
        if (anchorHint.isNullOrBlank() || !QueryRelevanceMatcher.titleContainsQuery(anchorHint, keyword)) {
            return null
        }
        val pageContextMatches = fromVerifiedDetailHop || run {
            val ctx = extractPageKeywordContext(document)
            val desc = baseItem.description ?: extractMetaDescription(document)
            QueryRelevanceMatcher.countKeywordHitsWithContext(baseItem.title, desc, finalUrl, listOfNotNull(ctx), terms) > 0
        }
        if (!pageContextMatches) return null
        val mergedTitle = mergeShowHintAndPageTitle(anchorHint, baseItem.title)
        return baseItem.copy(
            title = mergedTitle,
            keywordMatched = true,
            relevanceScore = baseItem.relevanceScore + 25,
        )
    }

    private fun hasDirectPlayerContainerOrScript(document: Document): Boolean {
        if (document.selectFirst(PLAYER_CONTAINER_SELECTOR) != null) return true
        return document.select("script:not([src])").take(16).any { script ->
            val data = script.data()
            data.isNotBlank() && INLINE_PLAYER_CONFIG_REGEX.containsMatchIn(data)
        }
    }

    private fun isExplicitDetailOverviewUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        if (EXPLICIT_PLAYBACK_URL_MARKERS.any { it in lower }) return false
        return EXPLICIT_DETAIL_URL_MARKERS.any { it in lower }
    }

    private fun cleanDetailShowTitle(rawTitle: String?): String? {
        val trimmed = rawTitle?.trim()?.replace(WHITESPACE_COLLAPSE_REGEX, " ")?.takeIf { it.isNotEmpty() } ?: return null
        val cleaned = DETAIL_TITLE_NOISE_SUFFIX_REGEX.replace(trimmed, "").trim(' ', '-', '_', '|', '—', '·')
        return (cleaned.takeIf { it.length >= 2 } ?: trimmed).take(120)
    }

    private fun isLikelySeoArticleOrQaNoise(document: Document, finalUrl: String, title: String?): Boolean {
        val lowerUrl = finalUrl.lowercase(Locale.ROOT)
        val hasVodOrWatchPath = isWatchUrlPathOrQuery(lowerUrl) || EXPLICIT_PLAYBACK_URL_MARKERS.any { it in lowerUrl }
        if (hasVodOrWatchPath) return false
        val t = title?.trim().orEmpty()
        if (t.isNotEmpty() && SEO_QA_NOISE_TITLE_REGEX.containsMatchIn(t)) return true
        val ogType = document.selectFirst("meta[property=og:type]")?.attr("content")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (ogType == "article" && !hasDirectPlayerContainerOrScript(document)) return true
        return false
    }

    private fun composeEpisodeHint(showTitle: String?, episodeAnchor: String?): String? {
        val show = showTitle?.trim()?.takeIf { it.isNotEmpty() }
        val ep = episodeAnchor?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            show != null && ep != null -> {
                if (ep.contains(show, ignoreCase = true)) ep.take(160) else "$show - $ep".take(160)
            }
            show != null -> show.take(160)
            else -> ep?.take(160)
        }
    }

    private fun mergeShowHintAndPageTitle(anchorHint: String, pageTitle: String?): String {
        val cleanHint = anchorHint.trim().replace(WHITESPACE_COLLAPSE_REGEX, " ").take(120)
        val cleanPage = pageTitle?.trim()?.replace(WHITESPACE_COLLAPSE_REGEX, " ")?.take(80)
        if (cleanPage.isNullOrEmpty() || cleanHint.contains(cleanPage, ignoreCase = true)) return cleanHint
        return "$cleanHint · $cleanPage".take(180)
    }

    private fun extractEpisodePlaybackLinks(
        document: Document,
        basePageUrl: String,
        expectedOriginKey: String,
        blockedDomains: Set<String>,
        terms: QueryTerms? = null,
        maxLinks: Int,
    ): List<ScoredLink> {
        val baseUri = try { URI(basePageUrl) } catch (_: Exception) { return emptyList() }
        val baseDedup = canonicalDedupKey(basePageUrl) ?: basePageUrl
        val detailIdToken = DETAIL_NUMERIC_ID_REGEX.find(basePageUrl.lowercase(Locale.ROOT))?.groupValues?.getOrNull(1)
        val playlistAnchors = document.select(PLAYLIST_CONTAINER_ANCHOR_SELECTOR).toSet()
        val candidates = LinkedHashMap<String, ScoredLink>()

        for (anchor in document.select("a[href]").take(500)) {
            val rawHref = anchor.attr("href").trim()
            if (rawHref.isEmpty() || rawHref.startsWith("#") || rawHref.startsWith("javascript:", ignoreCase = true)) continue
            val resolved = try { baseUri.resolve(rawHref).toString().substringBefore('#') } catch (_: Exception) { continue }
            val rawHttp = normalizeTargetHttpUrl(resolved) ?: continue
            if (originKey(rawHttp) != expectedOriginKey) continue
            val http = stripTrackingQueryParams(rawHttp)
            val normalizedUrl = http.toString()
            val dedup = canonicalDedupKey(normalizedUrl) ?: normalizedUrl
            if (dedup == baseDedup) continue
            if (SiteBlacklistPolicy.isBlocked(normalizedUrl, blockedDomains)) continue

            val pathLower = http.encodedPath.lowercase(Locale.ROOT)
            val queryLower = http.encodedQuery?.lowercase(Locale.ROOT).orEmpty()
            if (EXCLUDED_ASSET_EXTENSIONS.any { pathLower.endsWith(it) }) continue
            val segments = pathLower.split('/').filter { it.isNotEmpty() }
            if (segments.any { it in LINK_SKIP_SEGMENTS || it in LISTING_OR_NON_VIDEO_SEGMENTS }) continue
            if (EXPLICIT_DETAIL_URL_MARKERS.any { it in pathLower || it in queryLower } &&
                EXPLICIT_PLAYBACK_URL_MARKERS.none { it in pathLower || it in queryLower }
            ) {
                continue
            }

            val inPlaylistDom = anchor in playlistAnchors
            if (!inPlaylistDom && anchor.parents().take(5).any { p ->
                RECOMMEND_CONTAINER_TOKEN_REGEX.containsMatchIn(p.className() + " " + p.id())
            }) {
                continue
            }

            val anchorText = anchor.text().trim().replace(WHITESPACE_COLLAPSE_REGEX, " ").take(64)
            val titleAttr = anchor.attr("title").trim().replace(WHITESPACE_COLLAPSE_REGEX, " ").take(64)
            val label = anchorText.ifEmpty { titleAttr }
            val hasExplicitPlayUrl = EXPLICIT_PLAYBACK_URL_MARKERS.any { it in pathLower || it in queryLower } ||
                EPISODE_PATH_TAIL_REGEX.containsMatchIn(pathLower)
            val hasEpisodeLabel = label.isNotEmpty() && EPISODE_PLAY_LABEL_REGEX.matches(label)
            val sharesDetailId = detailIdToken != null && (detailIdToken in pathLower || detailIdToken in queryLower)
            val matchesShowTerms = terms != null &&
                QueryRelevanceMatcher.countKeywordHits(label, null, normalizedUrl, terms) > 0

            val belongsToCurrentShow = when {
                inPlaylistDom -> hasExplicitPlayUrl || hasEpisodeLabel || isWatchUrlPathOrQuery(pathLower)
                else -> hasExplicitPlayUrl && (hasEpisodeLabel || sharesDetailId || matchesShowTerms)
            }
            if (!belongsToCurrentShow) continue

            var score = 200
            if (hasExplicitPlayUrl) score += 300
            if (inPlaylistDom) score += 220
            if (hasEpisodeLabel) score += 180
            if (FIRST_EPISODE_OR_PLAY_NOW_REGEX.containsMatchIn(label) || FIRST_EPISODE_URL_REGEX.containsMatchIn(pathLower)) {
                score += 250
            }

            val thumbHint = extractAnchorThumbnailHint(anchor, baseUri)
            val prev = candidates[dedup]
            if (prev == null || score > prev.score) {
                candidates[dedup] = ScoredLink(
                    url = normalizedUrl,
                    score = score,
                    anchorHint = label.ifEmpty { extractAnchorHint(anchor) },
                    thumbnailHint = thumbHint ?: prev?.thumbnailHint,
                )
            }
        }
        return candidates.values.sortedByDescending { it.score }.take(maxLinks)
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
                    "搜" in inputCue || "关键词" in inputCue ||
                    "查找" in inputCue || "检索" in inputCue || "片名" in inputCue || "视频" in inputCue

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

    /**
     * Discovers up to 3 read-only same-origin GET search result URLs via HTML <form>,
     * JSON-LD SearchAction templates, read-only POST search forms, search page links,
     * and (only when nothing on the entry page already matches) a lightweight /search?q= probe.
     */
    private fun extractSearchCandidateUrls(
        document: Document,
        pageUrl: String,
        keyword: String,
        blockedDomains: Set<String>,
        includeGenericFallback: Boolean,
    ): List<String> {
        val baseUri = try { URI(pageUrl) } catch (_: Exception) { return emptyList() }
        val baseOrigin = normalizeTargetHttpUrl(pageUrl)?.let(::originKey) ?: return emptyList()
        val seen = linkedSetOf<String>()
        fun addCandidate(rawUrl: String?) {
            if (seen.size >= 3 || rawUrl.isNullOrBlank()) return
            val http = normalizeTargetHttpUrl(rawUrl) ?: return
            if (originKey(http) != baseOrigin) return
            if (SiteBlacklistPolicy.isBlocked(http.toString(), blockedDomains)) return
            seen += http.toString()
        }

        for (form in extractSearchForms(document, pageUrl, blockedDomains)) {
            addCandidate(buildSearchUrl(form, keyword))
            if (seen.size >= 3) return seen.toList()
        }

        val encodedKeyword = URLEncoder.encode(keyword, Charsets.UTF_8.name())
        for (script in document.select("script[type=application/ld+json]").take(8)) {
            if (seen.size >= 3) break
            val data = script.data()
            if ("SearchAction" !in data) continue
            for (match in JSON_LD_SEARCH_TARGET_REGEX.findAll(data)) {
                val template = match.groupValues[1].replace("\\/", "/")
                val filled = SEARCH_TEMPLATE_PLACEHOLDER_REGEX.replace(template, encodedKeyword)
                val resolved = try { baseUri.resolve(filled).toString() } catch (_: Exception) { continue }
                addCandidate(resolved)
            }
        }

        if (seen.isEmpty()) {
            for (form in document.select("form").take(12)) {
                if (seen.size >= 2) break
                val method = form.attr("method").trim().lowercase(Locale.ROOT)
                if (method != "post" || form.selectFirst("input[type=password]") != null) continue
                val rawAction = form.attr("action").trim()
                val actionLower = rawAction.lowercase(Locale.ROOT)
                if ("login" in actionLower || "signin" in actionLower || "register" in actionLower) continue
                val resolvedAction = if (rawAction.isEmpty()) pageUrl else {
                    try { baseUri.resolve(rawAction).toString() } catch (_: Exception) { continue }
                }
                val actionHttp = normalizeTargetHttpUrl(resolvedAction) ?: continue
                if (originKey(actionHttp) != baseOrigin) continue
                val queryInput = form.select("input[name]").firstOrNull { input ->
                    !input.hasAttr("disabled") &&
                        input.attr("type").trim().lowercase(Locale.ROOT) in setOf("", "text", "search") &&
                        input.attr("name").trim().lowercase(Locale.ROOT) in SEARCH_PARAM_PRIORITY
                } ?: continue
                val param = queryInput.attr("name").trim()
                if (param.isNotEmpty()) {
                    val getProbe = actionHttp.newBuilder().fragment(null).setQueryParameter(param, keyword).build().toString()
                    addCandidate(getProbe)
                }
            }
        }

        if (seen.isEmpty()) {
            for (anchor in document.select("a[href]").take(120)) {
                val rawHref = anchor.attr("href").trim()
                if (rawHref.isEmpty() || rawHref.startsWith("#")) continue
                val resolved = try { baseUri.resolve(rawHref).toString().substringBefore('#') } catch (_: Exception) { continue }
                val http = normalizeTargetHttpUrl(resolved) ?: continue
                if (originKey(http) != baseOrigin) continue
                val pathLower = http.encodedPath.lowercase(Locale.ROOT)
                if (SEARCH_LINK_PATH_REGEX.containsMatchIn(pathLower)) {
                    val param = if ("vod" in pathLower || pathLower.endsWith("/so") || "/so/" in pathLower) "wd" else "q"
                    val probe = http.newBuilder().setQueryParameter(param, keyword).build().toString()
                    addCandidate(probe)
                    break
                }
            }
        }

        if (seen.isEmpty() && includeGenericFallback) {
            val baseHttp = normalizeTargetHttpUrl(pageUrl)
            if (baseHttp != null) {
                val fallback = baseHttp.newBuilder().encodedPath("/search").query(null).fragment(null)
                    .setQueryParameter("q", keyword).build().toString()
                addCandidate(fallback)
            }
        }
        return seen.toList()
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
        val deferredTasks = mutableListOf<BoundedCrawlTask>()
        val scheduledUrls = hashSetOf<String>()
        val scheduledDedupKeys = hashSetOf<String>()
        var nextSequence = seeds.size.toLong()
        var inFlight = 0
        var totalReserved = 0
        var mainSiteCapExpanded = false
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
                initialContinuation.scheduledUrls.forEach { url ->
                    canonicalDedupKey(url)?.let { scheduledDedupKeys.add(it) }
                }
                refusedOrigins.addAll(initialContinuation.refusedOrigins)
                initialContinuation.remainingTasks.forEach { task ->
                    queue.add(task)
                    nextSequence = maxOf(nextSequence, task.sequence + 1L)
                }
            }
            seeds.forEach { seed ->
                val dedupKey = canonicalDedupKey(seed.url) ?: seed.url
                if (scheduledDedupKeys.add(dedupKey)) {
                    scheduledUrls.add(seed.url)
                    queue.add(seed)
                }
            }
        }

        fun tryEnqueue(task: BoundedCrawlTask) {
            synchronized(lock) {
                if (shouldStop()) return
                if (SiteBlacklistPolicy.isBlocked(task.url, blockedDomains())) return
                if (task.originKey in refusedOrigins) return
                val dedupKey = canonicalDedupKey(task.url) ?: task.url
                if (!scheduledDedupKeys.add(dedupKey)) return
                scheduledUrls.add(task.url)
                queue.add(task)
                lock.notifyAll()
            }
        }

        val pureFriendRound = primaryOriginKeys.isEmpty()

        fun tryReserveTask(): BoundedCrawlTask? = synchronized(lock) {
            while (!shouldStop()) {
                val effectiveMainSiteCap = if (!crawlFriendLinks || mainSiteCapExpanded) roundMaxPages else roundMaxMainSitePages
                val maxFriendSites = if (pureFriendRound) MAX_OPEN_WEB_FRIEND_SITES else MAX_FRIEND_SITES
                val maxFriendPagesPerSite = if (pureFriendRound) MAX_OPEN_WEB_FRIEND_SITE_PAGES else MAX_FRIEND_SITE_PAGES
                var picked: BoundedCrawlTask? = null
                while (queue.isNotEmpty()) {
                    val candidate = queue.poll()
                    val blocked = blockedDomains()
                    if (SiteBlacklistPolicy.isBlocked(candidate.url, blocked) || candidate.originKey in refusedOrigins) {
                        continue
                    }
                    val isEpisodeHop = candidate.kind == CrawlTaskKind.OPEN_WEB_EPISODE
                    val allowedBudget = if (isEpisodeHop) roundMaxPages + 4 else roundMaxPages
                    if (totalReserved >= allowedBudget) {
                        deferredTasks += candidate
                        continue
                    }
                    if (!candidate.fromFriendLink) {
                        val mainCount = perMainOriginReserved[candidate.originKey] ?: 0
                        if (mainCount >= effectiveMainSiteCap) {
                            deferredTasks += candidate
                            continue
                        }
                        perMainOriginReserved[candidate.originKey] = mainCount + 1
                        totalReserved++
                        picked = candidate
                        break
                    } else {
                        if (!crawlFriendLinks) continue
                        val knownFriend = candidate.originKey in friendOriginOrder
                        if (!knownFriend && friendOriginOrder.size >= maxFriendSites) {
                            deferredTasks += candidate
                            continue
                        }
                        val friendCount = perFriendOriginReserved[candidate.originKey] ?: 0
                        val perSiteCap = if (isEpisodeHop) maxFriendPagesPerSite + 1 else maxFriendPagesPerSite
                        if (friendCount >= perSiteCap) {
                            deferredTasks += candidate
                            continue
                        }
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
                if (inFlight == 0) {
                    if (crawlFriendLinks &&
                        !mainSiteCapExpanded &&
                        totalReserved < roundMaxPages &&
                        friendOriginOrder.isEmpty() &&
                        deferredTasks.any { !it.fromFriendLink } &&
                        deferredTasks.none { it.fromFriendLink }
                    ) {
                        // No friend-link targets exist anywhere in the frontier, so re-allocate unused round budget to main site.
                        mainSiteCapExpanded = true
                        deferredTasks.forEach { queue.add(it) }
                        deferredTasks.clear()
                        lock.notifyAll()
                        continue
                    }
                    return@synchronized null
                }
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
                    if (outcome is FetchOutcome.Stopped && outcome.reason == FailureReason.CANCELLED) {
                        if (!closed.get()) {
                            synchronized(lock) { deferredTasks += task }
                        }
                        continue
                    }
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

                            val currentSeqStart: Long
                            synchronized(lock) {
                                currentSeqStart = nextSequence
                                nextSequence += 256L
                            }
                            var localSeq = currentSeqStart

                            val friendDetailEpisodes = if (pureFriendRound && task.kind == CrawlTaskKind.FRIEND_PAGE) {
                                extractEpisodePlaybackLinks(
                                    document = doc,
                                    basePageUrl = finalUrl,
                                    expectedOriginKey = task.originKey,
                                    blockedDomains = blockedDomains(),
                                    maxLinks = 3,
                                )
                            } else {
                                emptyList()
                            }
                            val friendDirectEvidence = if (friendDetailEpisodes.isNotEmpty()) parser.parseDocument(doc, finalUrl) else null
                            val isFriendDetailOverview = friendDetailEpisodes.isNotEmpty() &&
                                friendDirectEvidence?.raw?.videoConfirmed != true &&
                                (!hasDirectPlayerContainerOrScript(doc) || isExplicitDetailOverviewUrl(finalUrl))

                            if (isFriendDetailOverview) {
                                val detailTitle = cleanDetailShowTitle(resolveTitle(null, doc, finalUrl, task.anchorHint))
                                val detailThumb = extractOgThumbnail(doc, finalUrl) ?: task.thumbnailHint
                                val topEp = friendDetailEpisodes.first()
                                tryEnqueue(
                                    BoundedCrawlTask(
                                        url = topEp.url,
                                        kind = CrawlTaskKind.OPEN_WEB_EPISODE,
                                        originKey = task.originKey,
                                        priority = 12_000,
                                        sequence = localSeq++,
                                        fromFriendLink = true,
                                        originHost = task.originHost,
                                        anchorHint = composeEpisodeHint(detailTitle, topEp.anchorHint),
                                        thumbnailHint = topEp.thumbnailHint ?: detailThumb,
                                    ),
                                )
                                continue
                            }

                            val rawVideoItem = classifyVideoPage(
                                document = doc,
                                finalUrl = finalUrl,
                                originHost = task.originHost,
                                fromFriendLink = task.fromFriendLink,
                                anchorHint = task.anchorHint,
                                thumbnailHint = task.thumbnailHint,
                                terms = preParsedTerms,
                            )
                            val videoItem = if (rawVideoItem != null &&
                                pureFriendRound &&
                                isOpenWebNonVideoNoise(doc, finalUrl, rawVideoItem.title)
                            ) {
                                null
                            } else if (rawVideoItem != null &&
                                task.kind == CrawlTaskKind.OPEN_WEB_EPISODE &&
                                !task.anchorHint.isNullOrBlank()
                            ) {
                                rawVideoItem.copy(title = mergeShowHintAndPageTitle(task.anchorHint, rawVideoItem.title))
                            } else {
                                rawVideoItem
                            }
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

                            // Extract same-origin video / navigation links first so keyword search knows if entry links match directly.
                            val sameSiteLinks = if ((task.kind != CrawlTaskKind.FRIEND_PAGE && task.kind != CrawlTaskKind.OPEN_WEB_EPISODE) || videoItem == null) {
                                val sameSiteLimit = when {
                                    task.fromFriendLink -> 8
                                    videoItem == null -> 80
                                    else -> 32
                                }
                                extractSameSiteLinks(
                                    document = doc,
                                    basePageUrl = finalUrl,
                                    expectedOriginKey = task.originKey,
                                    terms = preParsedTerms,
                                    fromSearchForm = task.kind == CrawlTaskKind.SEARCH_RESULTS,
                                    blockedDomains = blockedDomains(),
                                    limit = sameSiteLimit,
                                )
                            } else {
                                emptyList()
                            }

                            // SPA / PeerTube & RSS/Media-RSS entry fallback when root HTML is a client-rendered shell.
                            if (task.kind == CrawlTaskKind.ENTRY && !task.fromFriendLink && videoItem == null) {
                                val spaItems = extractSpaOrRssEntryVideos(
                                    document = doc,
                                    finalUrl = finalUrl,
                                    originKey = task.originKey,
                                    originHost = task.originHost,
                                    keyword = keyword,
                                    terms = preParsedTerms,
                                    hasSameSiteHtmlLinks = sameSiteLinks.isNotEmpty(),
                                    deadlineMs = deadlineMs,
                                    blockedDomains = blockedDomains,
                                    refusedOrigins = refusedOrigins,
                                    sessionCalls = sessionCalls,
                                    cancelled = cancelled,
                                )
                                for (spaItem in spaItems) {
                                    if (SiteBlacklistPolicy.isBlocked(spaItem.pageUrl, blockedDomains()) ||
                                        DownloadedPageUrlNormalizer.matches(spaItem.pageUrl, excludedPageUrls())
                                    ) {
                                        continue
                                    }
                                    val isNew = synchronized(lock) {
                                        val prev = itemsById[spaItem.id]
                                        if (prev == null || (!prev.verified && spaItem.verified) || spaItem.relevanceScore > prev.relevanceScore) {
                                            itemsById[spaItem.id] = spaItem
                                            true
                                        } else false
                                    }
                                    if (isNew) {
                                        safeInvoke { onItemFound(spaItem) }
                                    }
                                }
                            }

                            // If keyword search & entry page, discover GET <form>, JSON-LD SearchAction, POST->GET, or search-link endpoints.
                            if (preParsedTerms != null && task.kind == CrawlTaskKind.ENTRY && !task.fromFriendLink) {
                                val hasEntryKeywordMatch = sameSiteLinks.any { it.keywordHit }
                                val searchUrls = extractSearchCandidateUrls(
                                    document = doc,
                                    pageUrl = finalUrl,
                                    keyword = keyword,
                                    blockedDomains = blockedDomains(),
                                    includeGenericFallback = !hasEntryKeywordMatch,
                                )
                                for (searchUrl in searchUrls) {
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

                            for (link in sameSiteLinks) {
                                val basePriority = when {
                                    task.kind == CrawlTaskKind.SEARCH_RESULTS -> 8_000
                                    task.fromFriendLink -> 1_500
                                    else -> 4_000
                                }
                                val childKind = when {
                                    task.fromFriendLink -> CrawlTaskKind.FRIEND_PAGE
                                    task.kind == CrawlTaskKind.SEARCH_RESULTS && link.isPagination -> CrawlTaskKind.SEARCH_RESULTS
                                    else -> CrawlTaskKind.SITE_PAGE
                                }
                                tryEnqueue(
                                    BoundedCrawlTask(
                                        url = link.url,
                                        kind = childKind,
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

                            // Extract friend links (1 hop from main site or discovered small-site root, never recursively from partner sites).
                            val isSeedSmallSiteRoot = pureFriendRound &&
                                task.kind == CrawlTaskKind.FRIEND_ENTRY &&
                                SiteBlacklistPolicy.normalizeHost(finalUrl).equals(task.originHost, ignoreCase = true)
                            if (crawlFriendLinks && ((!task.fromFriendLink && task.kind == CrawlTaskKind.ENTRY) || isSeedSmallSiteRoot)) {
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
                val remainingMs = if (shouldStop()) 150L else (deadlineMs - monotonicMillis()).coerceAtLeast(50L) + 500L
                future.get(remainingMs, TimeUnit.MILLISECONDS)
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
        val nextContinuation = if (!closed.get()) {
            synchronized(lock) {
                val combined = linkedMapOf<String, BoundedCrawlTask>()
                fun collectCandidate(candidate: BoundedCrawlTask) {
                    if (SiteBlacklistPolicy.isBlocked(candidate.url, finalBlocked) ||
                        candidate.originKey in refusedOrigins ||
                        (candidate.fromFriendLink && !crawlFriendLinks)
                    ) {
                        return
                    }
                    val dedupKey = canonicalDedupKey(candidate.url) ?: candidate.url
                    combined.putIfAbsent(dedupKey, candidate)
                }
                while (queue.isNotEmpty()) {
                    collectCandidate(queue.poll())
                }
                deferredTasks.forEach(::collectCandidate)
                val remaining = combined.values
                    .sortedWith(compareByDescending<BoundedCrawlTask> { it.priority }.thenBy { it.sequence })
                    .take(MAX_CONTINUATION_FRONTIER)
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
            remainingQueueCount = nextContinuation?.remainingTasks?.size ?: 0,
            challengeBlockedHost = if (primaryChallengeBlocked) primaryErrorHost else null,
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
            val pageKeywordContext = if (terms != null) extractPageKeywordContext(document) else null
            val scoreAndHit = scoreForKeyword(effectiveTitle, description, finalUrl, anchorHint, pageKeywordContext, terms)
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
        val pageKeywordContext = if (terms != null) extractPageKeywordContext(document) else null
        val scoreAndHit = scoreForKeyword(title, description, finalUrl, anchorHint, pageKeywordContext, terms)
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
        val hasPaginationQuery = query.split('&').any { param ->
            val k = param.substringBefore('=')
            val v = param.substringAfter('=', "")
            k in PAGINATION_QUERY_KEYS && v.isNotEmpty()
        }
        val hasPaginationPath = PAGE_SEGMENT_REGEX.containsMatchIn(path)
        if ((hasPaginationQuery || hasPaginationPath) && !hasVideoQueryId) return false

        val isRoot = path.isEmpty() || path == "/" || path in HOME_INDEX_PATHS
        if (isRoot && !hasVideoQueryId) return false

        val hasWatchPattern = (segments.size >= 2 && segments.any { it in WATCH_PATH_SEGMENTS }) ||
            (segments.size == 1 && hasVideoQueryId && segments.first() in WATCH_PATH_SEGMENTS) ||
            WATCH_ID_PATH_REGEX.containsMatchIn(path) ||
            hasVideoQueryId
        val hasPlayerContainer = document.selectFirst(PLAYER_CONTAINER_SELECTOR) != null
        val ogType = document.selectFirst("meta[property=og:type]")?.attr("content")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val hasOgVideo = ogType.startsWith("video")
        val hasOgThumb = document.selectFirst("meta[property=og:image], meta[property=og:image:secure_url], meta[name=twitter:image]") != null
        val hasTitle = !extractDocumentTitle(document).isNullOrBlank()
        val hasInlinePlayerConfig = document.select("script:not([src])").take(12).any { script ->
            val data = script.data()
            data.isNotBlank() && INLINE_PLAYER_CONFIG_REGEX.containsMatchIn(data)
        }

        // Guard against directory/index pages masquerading as watch pages.
        val watchLinksCount = document.select("a[href]").take(60).count { a ->
            val href = a.attr("href").lowercase(Locale.ROOT)
            isWatchUrlPathOrQuery(href)
        }
        val looksLikeListing = watchLinksCount >= 6 && !hasPlayerContainer

        if (looksLikeListing) return false
        if (hasWatchPattern && (hasPlayerContainer || hasOgVideo || hasInlinePlayerConfig || (hasOgThumb && hasTitle))) return true
        if ((hasPlayerContainer || hasInlinePlayerConfig) && hasTitle && !isRoot) return true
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
        if (parent != null && parent.select("a[href]").size <= 4) {
            for (img in parent.select("img").take(4)) {
                THUMB_IMG_ATTRS.firstNotNullOfOrNull { attr ->
                    resolveValidThumbnailUrl(img.attr(attr), baseUri, img)
                }?.let { return it }
            }
        }
        val grandParent = parent?.parent()
        if (grandParent != null && grandParent.select("a[href]").size <= 4) {
            for (img in grandParent.select("img").take(4)) {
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

    private fun extractPageKeywordContext(document: Document): String? {
        val parts = linkedSetOf<String>()
        document.selectFirst("meta[name=keywords]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }?.let(parts::add)
        document.selectFirst("meta[property=video:tag]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }?.let(parts::add)
        document.selectFirst("meta[property=article:tag]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }?.let(parts::add)
        document.selectFirst("main h1, h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }?.let(parts::add)
        for (tag in document.select("[rel=tag], .tags a, .video-tags a, [class*=tag] a").take(12)) {
            tag.text().trim().takeIf { it.length in 1..48 }?.let(parts::add)
        }
        for (script in document.select("script[type=application/ld+json]").take(6)) {
            JSON_LD_KEYWORD_REGEX.findAll(script.data()).forEach { m ->
                m.groupValues[1].trim().takeIf { it.isNotEmpty() }?.let(parts::add)
            }
        }
        if (parts.isEmpty()) return null
        return parts.joinToString(" ").replace(WHITESPACE_COLLAPSE_REGEX, " ").trim().take(512).ifEmpty { null }
    }

    private fun extractAnchorHint(anchor: Element): String? {
        val anchorText = anchor.text().trim().replace(WHITESPACE_COLLAPSE_REGEX, " ").take(120)
        if (anchorText.isNotEmpty()) return anchorText
        val titleAttr = anchor.attr("title").trim().replace(WHITESPACE_COLLAPSE_REGEX, " ").take(120)
        if (titleAttr.isNotEmpty()) return titleAttr
        val ariaLabel = anchor.attr("aria-label").trim().replace(WHITESPACE_COLLAPSE_REGEX, " ").take(120)
        if (ariaLabel.isNotEmpty()) return ariaLabel
        val imgAlt = anchor.selectFirst("img[alt]")?.attr("alt")?.trim()?.replace(WHITESPACE_COLLAPSE_REGEX, " ")?.take(120).orEmpty()
        if (imgAlt.isNotEmpty()) return imgAlt
        val imgTitle = anchor.selectFirst("img[title]")?.attr("title")?.trim()?.replace(WHITESPACE_COLLAPSE_REGEX, " ")?.take(120).orEmpty()
        if (imgTitle.isNotEmpty()) return imgTitle
        val parent = anchor.parent()
        if (parent != null && parent.select("a[href]").size <= 3) {
            val heading = parent.selectFirst("h2, h3, h4, [class*=title], [class*=name]")?.text()?.trim()
                ?.replace(WHITESPACE_COLLAPSE_REGEX, " ")?.take(120).orEmpty()
            if (heading.isNotEmpty()) return heading
        }
        return null
    }

    private fun scoreForKeyword(
        title: String?,
        description: String?,
        pageUrl: String,
        anchorHint: String?,
        pageKeywordContext: String?,
        terms: QueryTerms?,
    ): Pair<Boolean, Int> {
        if (terms == null) return false to 0
        val extra = listOfNotNull(anchorHint, pageKeywordContext)
        val hits = QueryRelevanceMatcher.countKeywordHitsWithContext(title, description, pageUrl, extra, terms)
        val anchorScore = if (!anchorHint.isNullOrBlank()) minOf(120, QueryRelevanceMatcher.scoreTitle(anchorHint, terms) / 2) else 0
        val contextScore = if (!pageKeywordContext.isNullOrBlank()) minOf(80, QueryRelevanceMatcher.scoreDescription(pageKeywordContext, terms) * 2) else 0
        val score = QueryRelevanceMatcher.scoreTitleAndDescription(title, description, terms) +
            QueryRelevanceMatcher.scoreUrlSlug(pageUrl, terms) +
            anchorScore +
            contextScore
        return (hits > 0 && score > 0) to score
    }

    private data class ScoredLink(
        val url: String,
        val score: Int,
        val anchorHint: String?,
        val thumbnailHint: String? = null,
        val isPagination: Boolean = false,
        val keywordHit: Boolean = false,
    )

    private fun isWatchUrlPathOrQuery(lowerPathOrHref: String): Boolean =
        WATCH_URL_HINTS.any { it in lowerPathOrHref } || WATCH_ID_PATH_REGEX.containsMatchIn(lowerPathOrHref.substringBefore('?'))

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
        val baseDedupKey = canonicalDedupKey(basePageUrl) ?: basePageUrl
        val seen = linkedMapOf<String, ScoredLink>()
        for (anchor in document.select("a[href]").take(600)) {
            val rawHref = anchor.attr("href").trim()
            if (rawHref.isEmpty() || rawHref.startsWith("#")) continue
            val resolved = try { baseUri.resolve(rawHref).toString().substringBefore('#') } catch (_: Exception) { continue }
            val rawHttp = normalizeTargetHttpUrl(resolved) ?: continue
            if (originKey(rawHttp) != expectedOriginKey) continue
            val http = stripTrackingQueryParams(rawHttp)
            val normalizedUrl = http.toString()
            val dedupKey = canonicalDedupKey(normalizedUrl) ?: normalizedUrl
            if (dedupKey == baseDedupKey) continue
            if (SiteBlacklistPolicy.isBlocked(normalizedUrl, blockedDomains)) continue

            val path = http.encodedPath.lowercase(Locale.ROOT)
            if (EXCLUDED_ASSET_EXTENSIONS.any { path.endsWith(it) }) continue
            val segments = path.split('/').filter { it.isNotEmpty() }
            if (segments.any { it in LINK_SKIP_SEGMENTS }) continue

            val anchorText = anchor.text().trim().replace(WHITESPACE_COLLAPSE_REGEX, " ").take(120)
            val hint = extractAnchorHint(anchor)
            val thumbHint = extractAnchorThumbnailHint(anchor, baseUri)
            val hasWatchPattern = isWatchUrlPathOrQuery(path) ||
                http.queryParameterNames.any { it.lowercase(Locale.ROOT) in VIDEO_QUERY_KEYS }
            val isPagination = !hasWatchPattern && isPaginationLink(anchor, path, http, anchorText)

            var score = 0
            if (hasWatchPattern) score += 250
            if (thumbHint != null) score += 140
            if (isPagination) score += 120
            var kwHit = false
            if (terms != null) {
                val kwScore = QueryRelevanceMatcher.scoreTitle(hint, terms) +
                    QueryRelevanceMatcher.scoreUrlSlug(normalizedUrl, terms)
                val kwHits = QueryRelevanceMatcher.countKeywordHits(hint, null, normalizedUrl, terms)
                if (kwHits > 0) {
                    kwHit = true
                    score += 500 + kwScore
                } else if (fromSearchForm && !hasWatchPattern && !isPagination) {
                    continue
                }
            }
            if (!fromSearchForm && !kwHit && !hasWatchPattern && !isPagination && thumbHint == null && segments.size > 2) continue
            if (!fromSearchForm && !kwHit && !hasWatchPattern && !isPagination && segments.size > 4) continue

            val existing = seen[dedupKey]
            if (existing == null) {
                seen[dedupKey] = ScoredLink(normalizedUrl, score, hint, thumbHint, isPagination = isPagination, keywordHit = kwHit)
            } else if (score > existing.score) {
                seen[dedupKey] = ScoredLink(
                    normalizedUrl,
                    score,
                    hint ?: existing.anchorHint,
                    thumbHint ?: existing.thumbnailHint,
                    isPagination = existing.isPagination || isPagination,
                    keywordHit = existing.keywordHit || kwHit,
                )
            } else if (existing.thumbnailHint == null && thumbHint != null) {
                seen[dedupKey] = existing.copy(
                    thumbnailHint = thumbHint,
                    anchorHint = existing.anchorHint ?: hint,
                    isPagination = existing.isPagination || isPagination,
                    keywordHit = existing.keywordHit || kwHit,
                )
            }
        }
        if (seen.size < limit) {
            extractEmbeddedScriptWatchLinks(
                document = document,
                baseUri = baseUri,
                baseDedupKey = baseDedupKey,
                expectedOriginKey = expectedOriginKey,
                terms = terms,
                fromSearchForm = fromSearchForm,
                blockedDomains = blockedDomains,
                seen = seen,
                maxTotal = limit * 2,
            )
        }
        return seen.values.sortedByDescending { it.score }.take(limit)
    }

    private fun isPaginationLink(
        anchor: Element,
        path: String,
        http: HttpUrl,
        anchorText: String,
    ): Boolean {
        val relTokens = anchor.attr("rel").lowercase(Locale.ROOT).split(Regex("\\s+"))
        if ("next" in relTokens) return true
        if (PAGE_SEGMENT_REGEX.containsMatchIn(path)) return true
        val hasVideoParam = http.queryParameterNames.any { it.lowercase(Locale.ROOT) in VIDEO_QUERY_KEYS }
        if (!hasVideoParam) {
            for (i in 0 until http.querySize) {
                val key = http.queryParameterName(i).lowercase(Locale.ROOT)
                val value = http.queryParameterValue(i)?.trim().orEmpty()
                if (key in PAGINATION_QUERY_KEYS && value.toIntOrNull()?.let { it in 2..1000 } == true) {
                    return true
                }
            }
        }
        val lowerText = anchorText.lowercase(Locale.ROOT).trim()
        return lowerText.length in 1..24 && lowerText in PAGINATION_TEXT_TOKENS
    }

    private fun extractEmbeddedScriptWatchLinks(
        document: Document,
        baseUri: URI,
        baseDedupKey: String,
        expectedOriginKey: String,
        expectedDomainGroup: String? = null,
        terms: QueryTerms?,
        fromSearchForm: Boolean,
        blockedDomains: Set<String>,
        seen: LinkedHashMap<String, ScoredLink>,
        maxTotal: Int,
    ) {
        if (seen.size >= maxTotal) return
        var remainingChars = MAX_EMBEDDED_SCRIPT_SCAN_CHARS
        for (script in document.select(EMBEDDED_SCRIPT_SELECTOR).take(24)) {
            if (remainingChars <= 0 || seen.size >= maxTotal) break
            val rawData = script.data()
            if (rawData.isBlank()) continue
            val chunk = rawData.take(remainingChars)
            remainingChars -= chunk.length
            val normalizedText = if ("\\/" in chunk) chunk.replace("\\/", "/") else chunk

            for (match in EMBEDDED_URL_OR_PATH_REGEX.findAll(normalizedText)) {
                val rawUrl = match.groupValues[1].ifEmpty { match.groupValues[2] }
                if (rawUrl.isEmpty() || rawUrl.length > 512) continue
                val resolved = try { baseUri.resolve(rawUrl).toString().substringBefore('#') } catch (_: Exception) { continue }
                val rawHttp = normalizeTargetHttpUrl(resolved) ?: continue
                if (originKey(rawHttp) != expectedOriginKey &&
                    (expectedDomainGroup == null || domainGroupKey(rawHttp.toString(), rawHttp.host) != expectedDomainGroup)
                ) {
                    continue
                }
                val cleanedHttp = stripTrackingQueryParams(rawHttp)
                val normalizedUrl = cleanedHttp.toString()
                val dedupKey = canonicalDedupKey(normalizedUrl) ?: normalizedUrl
                if (dedupKey == baseDedupKey || dedupKey in seen) continue
                if (SiteBlacklistPolicy.isBlocked(normalizedUrl, blockedDomains)) continue

                val path = cleanedHttp.encodedPath.lowercase(Locale.ROOT)
                if (EXCLUDED_ASSET_EXTENSIONS.any { path.endsWith(it) } ||
                    EXCLUDED_MEDIA_EXTENSIONS.any { path.endsWith(it) }
                ) {
                    continue
                }
                val segments = path.split('/').filter { it.isNotEmpty() }
                if (segments.isEmpty() || segments.any { it in LINK_SKIP_SEGMENTS || it in SCRIPT_NOISE_SEGMENTS }) {
                    continue
                }
                val hasVideoParam = cleanedHttp.queryParameterNames.any { it.lowercase(Locale.ROOT) in VIDEO_QUERY_KEYS }
                val hasWatchPattern = isWatchUrlPathOrQuery(path) || hasVideoParam
                if (!hasWatchPattern) continue
                if (segments.size < 2 && !hasVideoParam && !WATCH_ID_PATH_REGEX.containsMatchIn(path)) continue

                val windowStart = (match.range.first - 140).coerceAtLeast(0)
                val windowEnd = (match.range.last + 220).coerceAtMost(normalizedText.length)
                val nearbySnippet = normalizedText.substring(windowStart, windowEnd)
                val scriptTitleHint = EMBEDDED_TITLE_REGEX.find(nearbySnippet)
                    ?.let { m -> m.groupValues[1].ifEmpty { m.groupValues[2] } }
                    ?.let(::decodeSimpleJsonEscapes)
                    ?.trim()
                    ?.takeIf { it.length in 2..120 && !it.startsWith("http", ignoreCase = true) }

                var score = 220
                var kwHit = false
                if (terms != null) {
                    val kwHits = QueryRelevanceMatcher.countKeywordHits(scriptTitleHint, null, normalizedUrl, terms)
                    if (kwHits > 0) {
                        kwHit = true
                        score += 450 + QueryRelevanceMatcher.scoreTitle(scriptTitleHint, terms) +
                            QueryRelevanceMatcher.scoreUrlSlug(normalizedUrl, terms)
                    } else if (fromSearchForm) {
                        continue
                    }
                }
                seen[dedupKey] = ScoredLink(
                    url = normalizedUrl,
                    score = score,
                    anchorHint = scriptTitleHint,
                    thumbnailHint = null,
                    keywordHit = kwHit,
                )
                if (seen.size >= maxTotal) break
            }
        }
    }

    private fun decodeSimpleJsonEscapes(raw: String): String {
        if ('\\' !in raw) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '\\' && i + 1 < raw.length) {
                val next = raw[i + 1]
                when (next) {
                    'u' -> if (i + 5 < raw.length) {
                        val hex = raw.substring(i + 2, i + 6).toIntOrNull(16)
                        if (hex != null) {
                            out.append(hex.toChar())
                            i += 6
                            continue
                        }
                    }
                    '"', '\\', '/' -> { out.append(next); i += 2; continue }
                    'n', 'r', 't' -> { out.append(' '); i += 2; continue }
                }
            }
            out.append(c)
            i++
        }
        return out.toString()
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

    private fun fetchTextBody(
        targetUrl: String,
        acceptHeader: String,
        expectedMimeTypes: Set<String>,
        deadlineMs: Long,
        blockedDomains: () -> Set<String>,
        refusedOrigins: MutableSet<String>,
        sessionCalls: MutableSet<Call>,
        cancelled: () -> Boolean,
    ): Pair<String, String>? {
        var current = normalizeTargetHttpUrl(targetUrl) ?: return null
        val startOrigin = originKey(current)
        var hop = 0
        while (true) {
            if (closed.get() || cancelled() || monotonicMillis() >= deadlineMs) return null
            if (SiteBlacklistPolicy.isBlocked(current.toString(), blockedDomains())) return null
            val currentOrigin = originKey(current)
            if (currentOrigin != startOrigin || currentOrigin in refusedOrigins) return null
            if (!isTargetNetworkAdmitted(current.host)) return null
            if (checkRobots(current, currentOrigin, deadlineMs, refusedOrigins, sessionCalls, cancelled) != null) return null

            val exchange = executeHttpGet(
                target = current,
                robots = false,
                deadlineMs = deadlineMs,
                sessionCalls = sessionCalls,
                cancelled = cancelled,
                expectedMimeTypes = expectedMimeTypes,
                acceptHeader = acceptHeader,
            )
            when (exchange) {
                is ExchangeResult.Redirect -> {
                    if (hop >= MAX_REDIRECTS) return null
                    val next = current.resolve(exchange.location)
                        ?.let { normalizeTargetHttpUrl(it.toString()) }
                        ?: return null
                    if (originKey(next) != startOrigin) return null
                    hop++
                    current = next
                }
                is ExchangeResult.Body -> {
                    val text = exchange.bytes.toString(exchange.charset ?: Charsets.UTF_8)
                    return current.toString() to text
                }
                else -> return null
            }
        }
    }

    private fun extractSpaOrRssEntryVideos(
        document: Document,
        finalUrl: String,
        originKey: String,
        originHost: String,
        keyword: String,
        terms: QueryTerms?,
        hasSameSiteHtmlLinks: Boolean,
        deadlineMs: Long,
        blockedDomains: () -> Set<String>,
        refusedOrigins: MutableSet<String>,
        sessionCalls: MutableSet<Call>,
        cancelled: () -> Boolean,
    ): List<CrawledSiteVideo> {
        val baseHttp = normalizeTargetHttpUrl(finalUrl) ?: return emptyList()
        val isPeerTube = document.selectFirst(
            "my-app, meta[property=og:platform][content=PeerTube], link[href*=/feeds/videos.xml]",
        ) != null
        val out = LinkedHashMap<String, CrawledSiteVideo>()

        if (isPeerTube) {
            val apiUrls = if (terms == null) {
                listOf(baseHttp.newBuilder().encodedPath("/api/v1/videos").encodedQuery("count=24&sort=-publishedAt&nsfw=false").fragment(null).build().toString())
            } else {
                val trimmed = keyword.trim()
                val trad = ChineseScriptConverter.toTraditional(trimmed)
                val simp = ChineseScriptConverter.toSimplified(trimmed)
                listOf(trimmed, trad, simp).distinct().take(2).map { q ->
                    val enc = URLEncoder.encode(q, Charsets.UTF_8.name())
                    baseHttp.newBuilder().encodedPath("/api/v1/search/videos").encodedQuery("search=$enc&count=24&nsfw=false").fragment(null).build().toString()
                }
            }
            for (apiUrl in apiUrls) {
                val fetched = fetchTextBody(
                    targetUrl = apiUrl,
                    acceptHeader = "application/json, text/plain",
                    expectedMimeTypes = setOf("application/json", "text/plain"),
                    deadlineMs = deadlineMs,
                    blockedDomains = blockedDomains,
                    refusedOrigins = refusedOrigins,
                    sessionCalls = sessionCalls,
                    cancelled = cancelled,
                ) ?: continue
                for (item in parsePeerTubeApiVideos(fetched.second, baseHttp, originHost, terms)) {
                    out.putIfAbsent(item.id, item)
                }
            }
            if (out.isNotEmpty()) return out.values.toList()
        }

        if (!hasSameSiteHtmlLinks) {
            val feedLink = document.select("link[rel=alternate][href]")
                .firstOrNull { el ->
                    val t = el.attr("type").lowercase(Locale.ROOT)
                    "rss" in t || "atom" in t || "xml" in t
                }
                ?.absUrl("href")
                ?.let(::normalizeTargetHttpUrl)
                ?.takeIf { originKey(it) == originKey }
                ?.toString()
            if (feedLink != null) {
                val fetched = fetchTextBody(
                    targetUrl = feedLink,
                    acceptHeader = "application/rss+xml, application/atom+xml, application/xml, text/xml",
                    expectedMimeTypes = setOf("application/rss+xml", "application/atom+xml", "application/xml", "text/xml", "text/plain"),
                    deadlineMs = deadlineMs,
                    blockedDomains = blockedDomains,
                    refusedOrigins = refusedOrigins,
                    sessionCalls = sessionCalls,
                    cancelled = cancelled,
                )
                if (fetched != null) {
                    for (item in parseMediaRssVideos(fetched.second, fetched.first, originKey, originHost, terms)) {
                        out.putIfAbsent(item.id, item)
                    }
                }
            }
        }
        return out.values.toList()
    }

    @Suppress("UNCHECKED_CAST")
    private fun parsePeerTubeApiVideos(
        jsonText: String,
        baseHttp: HttpUrl,
        originHost: String,
        terms: QueryTerms?,
    ): List<CrawledSiteVideo> {
        val root = MiniJson.parseObject(jsonText) ?: return emptyList()
        val rows = root["data"] as? List<*> ?: return emptyList()
        val baseOrigin = originKey(baseHttp)
        val results = ArrayList<CrawledSiteVideo>()
        for (node in rows) {
            if (results.size >= 24) break
            val fields = node as? Map<String, Any?> ?: continue
            if (fields["isLive"] == true || fields["nsfw"] == true) continue
            val rawUrl = (fields["url"] as? String)?.trim()
                ?: (fields["shortUUID"] as? String)?.trim()?.takeIf { it.isNotEmpty() }?.let { "${baseHttp.scheme}://${baseHttp.host}/w/$it" }
                ?: continue
            val normalizedPage = normalizeTargetHttpUrl(rawUrl)?.takeIf { originKey(it) == baseOrigin }?.toString() ?: continue
            val pageHost = SiteBlacklistPolicy.normalizeHost(normalizedPage) ?: continue
            val title = ((fields["name"] as? String) ?: (fields["title"] as? String))?.trim()?.takeIf { it.isNotEmpty() }?.take(240)
            val desc = ((fields["truncatedDescription"] as? String) ?: (fields["description"] as? String))?.trim()?.takeIf { it.isNotEmpty() }?.take(512)
            val durSec = (fields["duration"] as? Number)?.toLong()
            val durationMs = durSec?.takeIf { it in 1..31_536_000L }?.times(1_000L)
            val rawThumb = ((fields["thumbnailUrl"] as? String) ?: (fields["thumbnailPath"] as? String) ?: (fields["previewPath"] as? String))?.trim()
            val thumbUrl = rawThumb?.takeIf { it.isNotEmpty() }?.let { baseHttp.resolve(it)?.toString() }

            val scoreAndHit = scoreForKeyword(title, desc, normalizedPage, null, null, terms)
            if (terms != null && !scoreAndHit.first) continue
            val relevance = scoreAndHit.second + 25
            results += CrawledSiteVideo(
                id = stableVideoId(normalizedPage),
                pageUrl = normalizedPage,
                title = title,
                host = pageHost,
                originHost = originHost,
                thumbnailUrl = thumbUrl,
                durationMs = durationMs,
                description = desc,
                verified = true,
                fromFriendLink = false,
                keywordMatched = scoreAndHit.first,
                relevanceScore = relevance,
            )
        }
        return results
    }

    private fun parseMediaRssVideos(
        xmlText: String,
        feedUrl: String,
        expectedOriginKey: String,
        originHost: String,
        terms: QueryTerms?,
    ): List<CrawledSiteVideo> {
        val xmlDoc = runCatching { Jsoup.parse(xmlText, feedUrl, Parser.xmlParser()) }.getOrNull() ?: return emptyList()
        val entries = xmlDoc.select("item, entry")
        val results = ArrayList<CrawledSiteVideo>()
        for (item in entries) {
            if (results.size >= 24) break
            val hasVideoMedia = item.selectFirst("enclosure[type^=video/], media|content[medium=video], media|content[type^=video/], media|player[url]") != null
            if (!hasVideoMedia) continue
            val rawLink = item.selectFirst("link[href]")?.absUrl("href")?.takeIf { it.isNotBlank() }
                ?: item.selectFirst("link")?.text()?.trim()?.takeIf { it.isNotBlank() }
                ?: item.selectFirst("media|player[url]")?.attr("url")?.trim()?.takeIf { it.isNotBlank() }
                ?: continue
            val pageHttp = normalizeTargetHttpUrl(rawLink)?.takeIf { originKey(it) == expectedOriginKey } ?: continue
            val normalizedPage = pageHttp.toString()
            val pageHost = SiteBlacklistPolicy.normalizeHost(normalizedPage) ?: continue
            val title = item.selectFirst("title")?.text()?.trim()?.takeIf { it.isNotEmpty() }?.take(240)
            val desc = (item.selectFirst("media|description")?.text() ?: item.selectFirst("description, summary")?.text())
                ?.let { Jsoup.parse(it).text().trim() }
                ?.takeIf { it.isNotEmpty() }
                ?.take(512)
            val durSec = item.selectFirst("media|content[duration]")?.attr("duration")?.trim()?.toLongOrNull()
            val durationMs = durSec?.takeIf { it in 1..31_536_000L }?.times(1_000L)
            val thumbUrl = item.selectFirst("media|thumbnail[url]")?.absUrl("url")?.takeIf { it.isNotBlank() }

            val scoreAndHit = scoreForKeyword(title, desc, normalizedPage, null, null, terms)
            if (terms != null && !scoreAndHit.first) continue
            val relevance = scoreAndHit.second + 25
            results += CrawledSiteVideo(
                id = stableVideoId(normalizedPage),
                pageUrl = normalizedPage,
                title = title,
                host = pageHost,
                originHost = originHost,
                thumbnailUrl = thumbUrl,
                durationMs = durationMs,
                description = desc,
                verified = true,
                fromFriendLink = false,
                keywordMatched = scoreAndHit.first,
                relevanceScore = relevance,
            )
        }
        return results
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
        var robotsUrl = target.newBuilder().encodedPath("/robots.txt").query(null).fragment(null).build()
        var hop = 0
        while (hop <= 2) {
            when (val result = executeHttpGet(robotsUrl, robots = true, deadlineMs = deadlineMs, sessionCalls = sessionCalls, cancelled = cancelled)) {
                is ExchangeResult.RobotsAllowAll -> {
                    robotsCache.putAllowAll(origin, monotonicMillis())
                    return null
                }
                is ExchangeResult.Body -> {
                    val decision = LocalRobotsPolicy.evaluate(result.bytes, path)
                    if (decision == LocalRobotsPolicy.Decision.ALLOW || decision == LocalRobotsPolicy.Decision.DENY) {
                        robotsCache.putPolicy(origin, result.bytes, monotonicMillis())
                    }
                    return if (decision == LocalRobotsPolicy.Decision.ALLOW) null else FailureReason.ROBOTS_DENIED
                }
                is ExchangeResult.Redirect -> {
                    val next = robotsUrl.resolve(result.location)?.let { normalizeTargetHttpUrl(it.toString()) }
                    if (next == null || hop >= 2 || next.encodedPath == "/") {
                        robotsCache.putAllowAll(origin, monotonicMillis())
                        return null
                    }
                    robotsUrl = next
                    hop++
                }
                is ExchangeResult.Failure -> {
                    if (result.reason == FailureReason.CHALLENGE_BLOCKED || result.reason == FailureReason.RATE_LIMITED) {
                        refusedOrigins += origin
                    }
                    return if (result.reason in setOf(FailureReason.CANCELLED, FailureReason.TIMEOUT, FailureReason.CHALLENGE_BLOCKED, FailureReason.RATE_LIMITED)) {
                        result.reason
                    } else {
                        FailureReason.ROBOTS_DENIED
                    }
                }
            }
        }
        robotsCache.putAllowAll(origin, monotonicMillis())
        return null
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
        expectedMimeTypes: Set<String>? = null,
        acceptHeader: String? = null,
    ): ExchangeResult {
        if (closed.get() || cancelled()) return ExchangeResult.Failure(FailureReason.CANCELLED)
        val remaining = deadlineMs - monotonicMillis()
        if (remaining <= 0L) return ExchangeResult.Failure(FailureReason.TIMEOUT)

        val timeoutMs = minOf(PER_REQUEST_TIMEOUT_MS, remaining).coerceAtLeast(1L)
        val wireRequest = Request.Builder()
            .url(target)
            .tag(LocalSingleExchange::class.java, LocalSingleExchange())
            .header("Accept", acceptHeader ?: if (robots) "text/plain" else "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.7")
            .header("Accept-Encoding", "gzip, identity")
            .header("User-Agent", if (robots) LocalRobotsPolicy.USER_AGENT else CRAWLER_PAGE_USER_AGENT)
            .get()
            .build()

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
            val builtClient = baseHttpClient.newBuilder()
                .dns(dns)
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .addInterceptor { chain ->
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
            if (robots && received.code in 400..499) return ExchangeResult.RobotsAllowAll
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
            if (received.code != 200) return ExchangeResult.Failure(FailureReason.FAILED)

            val type = received.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
            if (robots && type in setOf("text/html", "application/xhtml+xml")) {
                // Soft-404 HTML rewrite on /robots.txt (RFC 9309 unavailable -> allow all).
                return ExchangeResult.RobotsAllowAll
            }
            val expectedTypes = expectedMimeTypes ?: if (robots) setOf("text/plain") else setOf("text/html", "application/xhtml+xml")
            if (type !in expectedTypes) return ExchangeResult.Failure(FailureReason.FAILED)

            val encoding = received.header("Content-Encoding")?.trim()?.lowercase(Locale.ROOT)
            if (encoding != null && encoding != "identity" && encoding != "gzip") {
                return ExchangeResult.Failure(FailureReason.FAILED)
            }
            val responseCharset = if (robots) {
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

    private fun stripTrackingQueryParams(http: HttpUrl): HttpUrl {
        if (http.querySize == 0) return http.newBuilder().fragment(null).build()
        val builder = http.newBuilder().fragment(null).query(null)
        for (i in 0 until http.querySize) {
            val name = http.queryParameterName(i)
            val lower = name.lowercase(Locale.ROOT)
            if (lower in TRACKING_QUERY_PARAMS || lower.startsWith("utm_")) continue
            builder.addQueryParameter(name, http.queryParameterValue(i))
        }
        return builder.build()
    }

    private fun canonicalDedupKey(rawUrl: String): String? {
        val http = normalizeTargetHttpUrl(rawUrl) ?: return null
        val cleaned = stripTrackingQueryParams(http)
        val normalizedHost = SiteBlacklistPolicy.normalizeHost(cleaned.toString()) ?: cleaned.host.lowercase(Locale.ROOT)
        val rawPath = cleaned.encodedPath
        val trimmedPath = if (rawPath.length > 1 && rawPath.endsWith('/')) rawPath.trimEnd('/') else rawPath
        val query = if (cleaned.querySize == 0) {
            ""
        } else {
            (0 until cleaned.querySize)
                .map { i -> cleaned.queryParameterName(i) to cleaned.queryParameterValue(i).orEmpty() }
                .sortedWith(compareBy({ it.first }, { it.second }))
                .joinToString("&", prefix = "?") { (k, v) -> "$k=$v" }
        }
        return "${cleaned.scheme}://$normalizedHost:${cleaned.port}$trimmedPath$query"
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
            if (addresses.isEmpty() || addresses.size > 64) {
                throw UnknownHostException("ESV_ADDRESS_DENIED")
            }
            if (fixtureLoopbackOnly) {
                if (addresses.any { !it.isLoopbackAddress }) throw UnknownHostException("ESV_ADDRESS_DENIED")
                return listOf(addresses.first()).also { pinned = it }
            }
            if (addresses.any { addr ->
                addr.isAnyLocalAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress ||
                    (!allowLoopbackForDebug && addr.isLoopbackAddress) ||
                    (addr.address.size == 4 && !addr.isLoopbackAddress && !VerificationOriginPolicy.publicAddress(addr.address))
            }) {
                throw UnknownHostException("ESV_ADDRESS_DENIED")
            }
            val valid = addresses.filter { addr ->
                if (allowLoopbackForDebug && addr.isLoopbackAddress) true
                else VerificationOriginPolicy.publicAddress(addr.address)
            }.sortedBy { if (it.address.size == 4) 0 else 1 }
            if (valid.isEmpty()) throw UnknownHostException("ESV_ADDRESS_DENIED")
            return valid.take(4).also { pinned = it }
        }
    }

    companion object {
        const val MAX_PAGES = 24
        private const val CRAWLER_PAGE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        const val MAX_MAIN_SITE_PAGES = 16
        const val MAX_FRIEND_SITES = 4
        const val MAX_FRIEND_SITE_PAGES = 3
        const val MAX_PAGE_BYTES = 524_288L
        const val PER_REQUEST_TIMEOUT_MS = 6_000L
        const val ROUND_TIMEOUT_MS = 25_000L
        const val CONCURRENCY = 3

        private const val OPEN_WEB_CONCURRENCY = 8
        private const val MAX_OPEN_WEB_PAGES_PER_ORIGIN_ROUND = 5
        private const val MAX_OPEN_WEB_DIRECT_ITEMS_PER_ORIGIN_ROUND = 5
        private const val MAX_OPEN_WEB_FRIEND_SITES = 20
        private const val MAX_OPEN_WEB_FRIEND_SITE_PAGES = 16
        private const val MAX_RELATED_SITE_SOFT_DOMAIN_PAGES = 22
        private const val MAX_RELATED_SITE_PAGES_PER_ORIGIN = 48
        private const val MAX_CONTINUATION_FRONTIER = 512
        private const val MAX_EMBEDDED_SCRIPT_SCAN_CHARS = 262_144
        private const val MAX_KEYWORD_SITES = 5
        private const val MAX_REDIRECTS = 2
        private const val MAX_HEADER_BYTES = 16_384
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val NUMERIC_HOST_REGEX = Regex("[0-9.]+")
        private val PAGE_SEGMENT_REGEX = Regex("""/(?:page|pages|p)/\d+(?:/|$)""")
        private val WHITESPACE_COLLAPSE_REGEX = Regex("""\s+""")
        private val EMBEDDED_URL_OR_PATH_REGEX = Regex("""(https?://[^\s"'<>\\`]+)|"(/[^"\s<>\\`]{4,240})"""")
        private val EMBEDDED_TITLE_REGEX = Regex(""""(?:title|name|vod_name)"\s*:\s*"([^"\\]{2,120}(?:\\.[^"\\]{0,60})*)"|'(?:title|name)'\s*:\s*'([^']{2,120})'""")
        private val JSON_LD_SEARCH_TARGET_REGEX = Regex(""""(?:urlTemplate|target)"\s*:\s*"([^"]{4,512})"""")
        private val SEARCH_TEMPLATE_PLACEHOLDER_REGEX = Regex("""\{(?:search_term_string|query|keyword|q)\}""", RegexOption.IGNORE_CASE)
        private val SEARCH_LINK_PATH_REGEX = Regex("""/(?:vodsearch|index\.php/vod/search|search|so)(?:/|$|\.html?|\.php)""")
        private val JSON_LD_KEYWORD_REGEX = Regex(""""(?:keywords|headline)"\s*:\s*"([^"\\]{2,200})"""")
        private val WATCH_ID_PATH_REGEX = Regex("""/(?:video|play|watch|vod|vodplay|voddetail|videoplay|tvplay|vplay|xplay|v|av|mv|clip|film|movie|anime|ep)[-_]?[a-z0-9]{2,}(?:\.html?)?$""")
        private val INLINE_PLAYER_CONFIG_REGEX = Regex(
            """(?:player_aaaa|player_data\s*=|MacPlayer|cms_player|zanpiancms_player|DPlayer|Artplayer|Aliplayer|ckplayer|videojs\(|xgplayer|jwplayer\(|new\s+Hls\(|\.m3u8\b|\.mpd\b)""",
            RegexOption.IGNORE_CASE,
        )
        private val EPISODE_PATH_TAIL_REGEX = Regex("""/(?:[a-z0-9_-]+/)?\d+[-_]\d+(?:[-_]\d+)?\.html?$""")
        private val DETAIL_NUMERIC_ID_REGEX = Regex("""(?:id[-_/=]|/)(\d{2,})(?:[-_./]|$)""")
        private val RECOMMEND_CONTAINER_TOKEN_REGEX = Regex("""(?:recommend|related|guess|rank|hot[-_]?list)""", RegexOption.IGNORE_CASE)
        private val FIRST_EPISODE_URL_REGEX = Regex("""(?:[-_/]1[-_]0?1\.html?$|[-_/]0?1\.html?$|[?&](?:ep|pid|nid)=0?1(?:&|$))""")
        private val EPISODE_PLAY_LABEL_REGEX = Regex(
            """^(?:第\s*\d+\s*[集话期季篇回部]|EP\.?\s*\d+|E\d{1,4}|0?\d{1,3}|立即播放|在线播放|免费播放|开始播放|在线观看|点击播放|正片|全集|完整版|HD[^\s]{0,8}|BD[^\s]{0,8}|TC[^\s]{0,8}|国语[^\s]{0,6}|粤语[^\s]{0,6}|中字[^\s]{0,6}|超清|高清|蓝光|线路\s*\d*|播放线路.*)$""",
            RegexOption.IGNORE_CASE,
        )
        private val FIRST_EPISODE_OR_PLAY_NOW_REGEX = Regex(
            """(?:^第\s*0?1\s*[集话期回]$|^EP\.?\s*0?1$|^0?1$|立即播放|在线播放|免费播放|开始播放|正片|HD|BD|超清|蓝光)""",
            RegexOption.IGNORE_CASE,
        )
        private val DETAIL_TITLE_NOISE_SUFFIX_REGEX = Regex(
            """(?:\s*[-_|—·]\s*(?:在线观看|免费观看|全集在线观看|高清完整版|详情介绍|剧情介绍|全集|动漫|电影|电视剧).*)?$""",
            RegexOption.IGNORE_CASE,
        )
        private val EXPLICIT_VIDEO_HOST_PREFIXES = listOf(
            "video.", "videos.", "vod.",
        )
        private val PORTAL_VIDEO_ID_PATH_REGEX = Regex("""/(?:vide[a-z0-9]{8,}|b/\d+/\d+)""", RegexOption.IGNORE_CASE)
        private val EXPLICIT_PLAYBACK_URL_MARKERS = listOf(
            "/vodplay", "/vod-play", "vod-play", "vod/play", "/videoplay", "/tvplay",
            "/vplay", "/xplay", "/bplay", "/kplay", "/mplay", "/dmplay", "/oplay/", "/episode/",
            "/play/", "/play-", "/watch", "/v_show/", "/playvideo", "playid=",
            "/video/", "/videos/", "/zvideo/", "/share/", "/mv/",
        )
        private val SEO_QA_NOISE_TITLE_REGEX = Regex(
            """(?:在哪看|在哪里看|哪个软件能看|哪个平台能看|怎么下载|观看顺序|申诉解绑|处理方案|起名精选|是什么意思|怎么回事|旅游指南|旅游攻略|游玩攻略|自由行攻略|景点攻略|攻略【|单机游戏下载|手游下载|软件下载|客户端下载|客戶端下載|下载\s*app|下載\s*app|app\s*下载|app\s*下載|WordPress\.org)""",
            RegexOption.IGNORE_CASE,
        )
        private val LISTING_OR_STOCK_PACK_TITLE_REGEX = Regex(
            """(?:[-_·|\s]第\s*\d+\s*页|视频大全$|视频素材|实拍视频下载|视频库|视频模板|AE视频模板|AE模板|背景视频素材)""",
            RegexOption.IGNORE_CASE,
        )
        private val SEARCH_OR_TOPIC_SEGMENT_REGEX = Regex("""(?:^|[-_])(?:sou|search|zhuanti|heji|topic|topics)(?:[-_]|$)""")
        private val SINGLE_SEGMENT_CHANNEL_ROOTS = setOf(
            "media", "video", "videos", "movie", "movies", "tv", "anime", "bangumi",
            "vod", "live", "shorts", "short", "channel", "channels", "shipin",
            "dongman", "dianying", "dianshiju", "zongyi", "juqingpian",
        )
        private val MULTI_PART_PUBLIC_SUFFIXES = setOf(
            "com.cn", "net.cn", "org.cn", "gov.cn", "com.tw", "com.hk", "co.jp", "co.uk", "com.au",
        )
        private val LOCALE_ROOT_PATH_REGEX = Regex("""^/(?:zh|en|ja|ko|fr|de|es|ru|pt|it|tw|hk|cn|zh-cn|zh-tw|zh-hk|en-us)/?$""")
        private val DATE_BLOG_PATH_REGEX = Regex("""/(?:19|20)\d{2}/(?:0?[1-9]|1[0-2])/(?:(?:0?[1-9]|[12]\d|3[01])/)?""")
        private val VOD_CHANNEL_LIST_REGEX = Regex("""/(?:vodtype|vodshow|vodlist|list|type|show|catalog)/[^/]+""")
        private val VOD_PLAY_SERIES_ID_REGEX = Regex(
            """(?:/(?:vodplay|play|videoplay|tvplay|vplay|xplay|oplay)/|vod-play-id-)([a-z0-9]+)[-_]\d+(?:[-_]\d+)?""",
            RegexOption.IGNORE_CASE,
        )
        private val SERIES_EPISODE_SUFFIX_REGEX = Regex(
            """(?:\s*[-_·|:]\s*)?(?:第\s*\d+\s*[集话期回篇]|EP\.?\s*\d+|Episode\s*\d+).*$""",
            RegexOption.IGNORE_CASE,
        )
        private val HARD_OPEN_WEB_NOISE_SUBDOMAIN_PREFIXES = listOf(
            "baike.", "wiki.", "docs.", "down.", "download.", "apk.", "soft.", "app.", "service.",
            "bbs.", "forum.", "mail.", "map.", "pan.", "shop.", "store.",
            "stock.", "invest.", "job.", "jobs.", "career.",
        )
        private val OPEN_WEB_NOISE_SUBDOMAIN_PREFIXES = HARD_OPEN_WEB_NOISE_SUBDOMAIN_PREFIXES + listOf(
            "travel.", "news.", "blog.", "guide.", "finance.", "edu.",
        )
        private val MOBILE_OR_ALT_SUBDOMAIN_PREFIXES = listOf(
            "m.", "wap.", "mobile.", "h5.", "v.", "play.", "vod.",
        )
        private val HARD_NON_VIDEO_CONTENT_SEGMENTS = setOf(
            "games", "game", "baike", "wiki", "lemma",
            "forum", "forums", "bbs", "thread", "threads", "shop", "store", "product", "products",
            "down", "download", "downloads", "soft", "software", "book", "books", "novel", "novels",
        )
        private val ARTICLE_OR_BLOG_SEGMENTS = HARD_NON_VIDEO_CONTENT_SEGMENTS + setOf(
            "article", "articles", "news", "blog", "blogs", "post", "posts", "story", "stories", "press",
            "guide", "guides", "travel", "tour", "tourism",
        )
        private val LIST_INDEX_ONLY_SEGMENTS = setOf(
            "vodtype", "vodshow", "vodlist", "list", "catalog", "directory", "category", "categories",
            "tag", "tags", "search", "so", "page", "pages", "archive", "archives", "author",
        )
        private val HARD_OPEN_WEB_NON_VIDEO_PATH_SEGMENTS = HARD_NON_VIDEO_CONTENT_SEGMENTS + LIST_INDEX_ONLY_SEGMENTS
        private val OPEN_WEB_NON_VIDEO_PATH_SEGMENTS = ARTICLE_OR_BLOG_SEGMENTS + LIST_INDEX_ONLY_SEGMENTS
        private val EXPLICIT_VIDEO_SEGMENTS = setOf(
            "watch", "video", "videos", "play", "vodplay", "videoplay", "tvplay", "vplay", "xplay",
            "player", "v", "w", "clip", "clips", "movie", "movies", "vod", "av", "shorts", "short",
            "reel", "episode", "ep", "anime", "bangumi", "film", "films", "tv", "mv", "playvideo",
            "juqingpian", "dongman", "dianshiju", "dianying", "zongyi",
        )
        private val VOD_CHANNEL_SEGMENTS = setOf(
            "vodtype", "vodshow", "vodlist", "list", "type", "show", "channel", "channels",
            "category", "categories", "movie", "movies", "tv", "anime", "bangumi", "album", "albums",
            "drama", "dramas", "dongman", "dianying", "dianshiju", "zongyi", "juqingpian",
        )
        private val EXPLICIT_DETAIL_URL_MARKERS = listOf(
            "/voddetail", "/vod-detail", "vod-detail", "vod-read", "vod/detail",
            "/detail/", "/subject/", "/info/", "/album/",
        )
        private const val PLAYLIST_CONTAINER_ANCHOR_SELECTOR =
            ".playlist a[href], [class*=play-list] a[href], [class*=playlist] a[href], [id*=playlist] a[href], " +
                "[class*=episode] a[href], [class*=episodes] a[href], .module-play-list a[href], .stui-content__playlist a[href], " +
                ".myui-content__list a[href], .vod-play-list a[href], .play_list a[href], [class*=play_btn] a[href], " +
                ".hl-plays-list a[href], .ewave-playlist-content a[href], [class*=anthology] a[href], " +
                ".module-info-main a[href*=/play], .module-info-main a[href*=vodplay]"
        private const val EMBEDDED_SCRIPT_SELECTOR =
            "script[type=application/ld+json], script#__NEXT_DATA__, script#__NUXT_DATA__, script:not([src])"

        private val SEARCH_PARAM_PRIORITY = listOf(
            "q", "s", "wd", "keyword", "key", "query", "search", "k", "kw", "searchword", "word", "term",
            "text", "title", "name", "str", "keys", "search_query", "search_term",
        )

        private val WATCH_PATH_SEGMENTS = setOf(
            "watch", "video", "videos", "alipay_video", "play", "vodplay", "videoplay", "tvplay", "xplay", "player", "v", "clip", "clips", "embed",
            "talks", "talk", "movie", "movies", "vod", "voddetail", "av", "shorts", "short",
            "reel", "episode", "detail", "view", "media", "show", "mv",
            "vplay", "anime", "bangumi", "film", "films", "tv", "ep", "playvideo",
            "juqingpian", "dongman", "dianshiju", "dianying", "zongyi",
        )

        private val WATCH_URL_HINTS = listOf(
            "/watch", "/video/", "/videos/", "/alipay_video/", "/play/", "/vodplay/", "/vod-play", "/vod-detail", "vod-read",
            "/videoplay/", "/tvplay/", "/xplay/", "/vplay/", "/play-", "/video-", "/watch-", "/view_video", "/viewkey", "/player/",
            "/clip/", "/v/", "/talks/", "/talk/", "/movie/", "/movies/", "/vod/", "/voddetail/",
            "/av/", "/shorts/", "/short/", "/reel/", "/episode/", "/detail/", "/view/",
            "/media/", "/show/", "/mv/", "/anime/", "/bangumi/", "/film/", "/films/",
            "/tv/", "/ep/", "/v_show/", "/playvideo", "/juqingpian/", "/dongman/",
        )

        private val VIDEO_QUERY_KEYS = setOf(
            "v", "id", "vid", "video", "clip", "watch", "play",
            "viewkey", "vod", "mid", "aid", "bvid", "cid", "ep", "episode", "playid",
        )

        private val PAGINATION_QUERY_KEYS = setOf("page", "p", "pg", "pn")

        private val PAGINATION_TEXT_TOKENS = setOf(
            "next", "next page", "more", "load more", "下一页", "下页", "加载更多", "查看更多",
        )

        private val TRACKING_QUERY_PARAMS = setOf(
            "spm_id_from", "spm", "vd_source", "fbclid", "gclid", "yclid", "mc_cid", "mc_eid", "_hsenc", "_hsmi",
            "_ga", "_gl", "lang", "hl", "locale",
        )

        private val SCRIPT_NOISE_SEGMENTS = setOf(
            "api", "static", "assets", "_next", "cdn-cgi", "graphql", "wp-json",
        )

        private val LISTING_OR_NON_VIDEO_SEGMENTS = setOf(
            "search", "tag", "tags", "category", "categories", "channel", "channels",
            "list", "catalog", "directory", "page", "pages", "archive", "archives",
            "topics", "playlists", "series",
            "login", "signin", "sign-in", "register", "signup",
            "about", "privacy", "terms", "contact", "faq", "help", "friends", "links",
        )

        private val HOME_INDEX_PATHS = setOf(
            "/", "/index", "/index.html", "/index.htm", "/index.php", "/home",
        )

        private val EXCLUDED_ASSET_EXTENSIONS = setOf(
            ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".ico",
            ".css", ".js", ".mjs", ".pdf", ".zip", ".apk", ".ipa", ".xml", ".json",
        )

        private val EXCLUDED_MEDIA_EXTENSIONS = setOf(
            ".mp4", ".m3u8", ".mpd", ".webm", ".mkv", ".flv", ".ts", ".mov", ".mp3",
        )

        private val LINK_SKIP_SEGMENTS = setOf(
            "login", "signin", "sign-in", "register", "signup", "logout",
            "privacy", "terms", "tos", "dmca", "contact", "about", "faq", "help",
        )

        private const val PLAYER_CONTAINER_SELECTOR =
            "#player, .player, .video-player, #video-player, .dplayer, .artplayer, .jwplayer, .plyr, .video-js, video-js, xg-player, " +
                "#playleft, #bofang_box, .MacPlayer, #zanpiancms_player, .stui-player__video, .myui-player__video, .module-player-box, #player-con, " +
                "[data-player], iframe[allowfullscreen], iframe[src*=player], iframe[src*=embed], iframe[src*=play], iframe[src*=m3u8], iframe[src*=jx], .play-box, video"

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

internal object MiniJson {
    private const val MAX_DEPTH = 24

    @Suppress("UNCHECKED_CAST")
    fun parseObject(raw: String): Map<String, Any?>? {
        if (raw.length > 2 * 1024 * 1024) return null
        val cursor = Cursor(raw)
        val value = runCatching { cursor.readValue(0) }.getOrNull()
        return value as? Map<String, Any?>
    }

    private class Cursor(private val s: String) {
        private var i = 0

        fun skipWs() {
            while (i < s.length && s[i] <= ' ') i++
        }

        fun readValue(depth: Int): Any? {
            require(depth <= MAX_DEPTH)
            skipWs()
            require(i < s.length)
            return when (s[i]) {
                '{' -> readObject(depth + 1)
                '[' -> readArray(depth + 1)
                '"' -> readString()
                't' -> { require(s.startsWith("true", i)); i += 4; true }
                'f' -> { require(s.startsWith("false", i)); i += 5; false }
                'n' -> { require(s.startsWith("null", i)); i += 4; null }
                else -> readNumber()
            }
        }

        private fun readObject(depth: Int): Map<String, Any?> {
            i++ // '{'
            skipWs()
            if (i < s.length && s[i] == '}') { i++; return emptyMap() }
            val map = LinkedHashMap<String, Any?>()
            while (true) {
                skipWs()
                require(i < s.length && s[i] == '"')
                val key = readString()
                skipWs()
                require(i < s.length && s[i] == ':')
                i++
                val v = readValue(depth)
                if (map.size < 512) map[key] = v
                skipWs()
                require(i < s.length)
                when (s[i]) {
                    ',' -> i++
                    '}' -> { i++; return map }
                    else -> throw IllegalArgumentException("JSON_OBJ")
                }
            }
        }

        private fun readArray(depth: Int): List<Any?> {
            i++ // '['
            skipWs()
            if (i < s.length && s[i] == ']') { i++; return emptyList() }
            val list = ArrayList<Any?>()
            while (true) {
                val v = readValue(depth)
                if (list.size < 512) list += v
                skipWs()
                require(i < s.length)
                when (s[i]) {
                    ',' -> i++
                    ']' -> { i++; return list }
                    else -> throw IllegalArgumentException("JSON_ARR")
                }
            }
        }

        private fun readString(): String {
            require(s[i] == '"')
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    require(i < s.length)
                    when (val esc = s[i++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            require(i + 4 <= s.length)
                            val hex = s.substring(i, i + 4).toInt(16)
                            sb.append(hex.toChar())
                            i += 4
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            throw IllegalArgumentException("JSON_STR")
        }

        private fun readNumber(): Number {
            val start = i
            if (i < s.length && s[i] == '-') i++
            while (i < s.length && (s[i] in '0'..'9' || s[i] == '.' || s[i] == 'e' || s[i] == 'E' || s[i] == '+' || s[i] == '-')) {
                i++
            }
            val raw = s.substring(start, i)
            require(raw.isNotEmpty())
            return raw.toLongOrNull() ?: raw.toDouble()
        }
    }
}
