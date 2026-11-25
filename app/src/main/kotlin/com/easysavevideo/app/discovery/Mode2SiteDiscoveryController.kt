package com.easysavevideo.app.discovery

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import com.easysavevideo.app.BuildConfig
import com.easysavevideo.app.browser.BrowserInputPolicy
import com.easysavevideo.app.discovery.thumbnail.AndroidDiscoveryThumbnailFrame
import com.easysavevideo.app.discovery.thumbnail.AndroidDiscoveryThumbnails
import com.easysavevideo.discovery.DiscoveryCancellation
import com.easysavevideo.discovery.DownloadedPageUrlNormalizer
import com.easysavevideo.discovery.QueryRelevanceMatcher
import com.easysavevideo.discovery.SiteBlacklistPolicy
import com.easysavevideo.discovery.thumbnail.DiscoveryThumbnailRead
import com.easysavevideo.verification.local.BoundedSiteVideoCrawler
import com.easysavevideo.verification.local.CrawledSiteVideo
import com.easysavevideo.verification.local.SiteCrawlBudget
import com.easysavevideo.verification.local.SiteCrawlContinuation
import com.easysavevideo.verification.local.SiteCrawlContinuationSnapshot
import com.easysavevideo.verification.local.SiteCrawlOutcome
import com.easysavevideo.verification.local.SiteCrawlTaskSnapshot
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class SiteVideoItem(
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
    override fun toString(): String = "SiteVideoItem([redacted])"
}

enum class Mode2StatusKind {
    IDLE,
    CRAWLING_SITE,
    SEARCHING_SITE,
    COMPLETED,
    NO_MATCHES,
    MISSING_SITE_URL,
    INVALID_URL,
    INVALID_KEYWORD,
    SITE_BLACKLISTED,
    ROBOTS_DENIED,
    CHALLENGE_BLOCKED,
    STOPPED,
    FAILED,
}

enum class Mode2ContentFilter {
    DIRECT_SITE,
    FRIEND_LINKS,
}

data class Mode2SiteState(
    val crawlFriendLinks: Boolean = true,
    val contentFilter: Mode2ContentFilter = Mode2ContentFilter.DIRECT_SITE,
    val searching: Boolean = false,
    val pagesScanned: Int = 0,
    val pageBudget: Int = BoundedSiteVideoCrawler.MAX_PAGES,
    val activeSiteHost: String? = null,
    val activeKeyword: String = "",
    val items: List<SiteVideoItem> = emptyList(),
    val statusMessageKey: Mode2StatusKind? = null,
    val errorHost: String? = null,
    val pageIndex: Int = 0,
    val pageSize: Int = DEFAULT_PAGE_SIZE,
    val canContinueScan: Boolean = false,
    val scanRound: Int = 0,
    val remainingQueueCount: Int = 0,
    val currentCheckpointKey: String? = null,
    val hasCurrentCheckpoint: Boolean = false,
    val savedCheckpointCount: Int = 0,
    val restoredEntryUrl: String? = null,
    val challengeUrl: String? = null,
    val challengeHost: String? = null,
) {
    val directSiteCount: Int
        get() = items.count { !it.fromFriendLink }

    val friendLinkCount: Int
        get() = items.count { it.fromFriendLink }

    val visibleItems: List<SiteVideoItem>
        get() = when (contentFilter) {
            Mode2ContentFilter.DIRECT_SITE -> items.filter { !it.fromFriendLink }
            Mode2ContentFilter.FRIEND_LINKS -> items.filter { it.fromFriendLink }
        }

    val totalPages: Int
        get() = if (visibleItems.isEmpty()) 0 else ((visibleItems.size - 1) / pageSize.coerceAtLeast(1)) + 1

    val clampedPageIndex: Int
        get() = if (totalPages == 0) 0 else pageIndex.coerceIn(0, totalPages - 1)

    val pagedVisibleItems: List<SiteVideoItem>
        get() {
            if (visibleItems.isEmpty()) return emptyList()
            val size = pageSize.coerceAtLeast(1)
            return visibleItems.drop(clampedPageIndex * size).take(size)
        }

    override fun toString(): String = "Mode2SiteState([redacted])"

    companion object {
        const val DEFAULT_PAGE_SIZE = 20
    }
}

/**
 * Coordinates Mode 2 on-device site crawling, friend-link following, hidden site persistence,
 * and keyword search (cached matches + HTML <form> site search + bounded link crawl).
 */
class Mode2SiteDiscoveryController internal constructor(
    private val blacklistStore: SiteBlacklistStore,
    private val crawler: BoundedSiteVideoCrawler,
    private val dispatchToMain: (() -> Unit) -> Unit,
    private val executor: ExecutorService,
    private val ownsCrawler: Boolean,
    private val thumbnailFetcher: ((String, DiscoveryCancellation) -> ImageBitmap?)? = null,
    private val thumbnailExecutor: ExecutorService? = null,
    private val ownsThumbnailExecutor: Boolean = false,
    private val checkpointStore: Mode2ScanCheckpointStore = Mode2ScanCheckpointStore.inMemoryForTest(),
) : AutoCloseable {
    constructor(
        context: Context,
        blacklistStore: SiteBlacklistStore,
    ) : this(
        blacklistStore = blacklistStore,
        crawler = BoundedSiteVideoCrawler(allowLoopbackForDebug = BuildConfig.DEBUG),
        dispatchToMain = mainThreadDispatcher(),
        executor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "esv-mode2-controller").apply { isDaemon = true }
        },
        ownsCrawler = true,
        thumbnailFetcher = publicThumbnailFetcher(context),
        thumbnailExecutor = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "esv-mode2-thumb").apply { isDaemon = true }
        },
        ownsThumbnailExecutor = true,
        checkpointStore = Mode2ScanCheckpointStore(context),
    )

    private val lock = Any()
    private val thumbnailLock = Any()
    private var thumbnailEpoch = 0L
    private val attemptedThumbnailIds = mutableSetOf<String>()
    private val activeThumbnailCancels = mutableSetOf<DiscoveryCancellation>()
    private val lruThumbnailIds = ArrayDeque<String>()
    private val loadedThumbnails = mutableStateMapOf<String, ImageBitmap>()
    private var closed = false
    private var generation = 0L
    private var currentCancelFlag = AtomicBoolean(false)
    private var lastCrawledRootUrl: String? = null
    private var currentEntryUrl: String? = null
    private var crawlBudget = SiteCrawlBudget()
    private var lastContinuation: SiteCrawlContinuation? = null
    @Volatile private var downloadedPageUrls: Set<String> = emptySet()
    private val cachedItems = linkedMapOf<String, SiteVideoItem>()
    private val displayedItems = linkedMapOf<String, SiteVideoItem>()
    private var currentStateSnapshot = buildInitialState()

    private fun buildInitialState(): Mode2SiteState {
        val blocked = blacklistStore.blockedDomains
        val latest = checkpointStore.mostRecent()?.takeIf { cp ->
            val hostOk = cp.siteHost.isNullOrBlank() || !SiteBlacklistPolicy.isBlocked(cp.siteHost, blocked)
            val entryOk = cp.entryUrl.isNullOrBlank() || !SiteBlacklistPolicy.isBlocked(cp.entryUrl, blocked)
            hostOk && entryOk
        }
        val cpCount = checkpointStore.count()
        if (latest == null) {
            return Mode2SiteState(
                statusMessageKey = Mode2StatusKind.IDLE,
                savedCheckpointCount = cpCount,
            )
        }
        val restoredItems = latest.items.filterNot {
            SiteBlacklistPolicy.isBlocked(it.pageUrl, blocked) || SiteBlacklistPolicy.isBlocked(it.host, blocked)
        }
        val restoredCont = latest.continuation?.let { SiteCrawlContinuation.fromSnapshot(it) }
        if (restoredItems.isEmpty() && restoredCont == null) {
            return Mode2SiteState(
                statusMessageKey = Mode2StatusKind.IDLE,
                savedCheckpointCount = cpCount,
            )
        }
        restoredItems.forEach { item ->
            cachedItems[item.id] = item
            displayedItems[item.id] = item
        }
        lastContinuation = restoredCont
        lastCrawledRootUrl = latest.entryUrl?.let(::normalizeSiteRootOrNull) ?: lastCrawledRootUrl
        currentEntryUrl = latest.entryUrl
        val isKeyword = latest.keyword.isNotBlank()
        val sortedItems = if (isKeyword) sortKeywordItems(displayedItems.values) else sortCrawlItems(displayedItems.values)
        return Mode2SiteState(
            crawlFriendLinks = latest.crawlFriendLinks,
            searching = false,
            pagesScanned = latest.pagesScanned,
            pageBudget = maxOf(latest.pageBudget, latest.pagesScanned),
            activeSiteHost = latest.siteHost,
            activeKeyword = latest.keyword,
            items = sortedItems,
            statusMessageKey = if (sortedItems.isNotEmpty()) Mode2StatusKind.COMPLETED else Mode2StatusKind.IDLE,
            canContinueScan = restoredCont != null,
            scanRound = latest.scanRound,
            remainingQueueCount = restoredCont?.remainingQueueCount ?: 0,
            currentCheckpointKey = latest.key,
            hasCurrentCheckpoint = true,
            savedCheckpointCount = cpCount,
            restoredEntryUrl = latest.entryUrl,
        )
    }

    var state by mutableStateOf(currentStateSnapshot)
        private set

    private val blacklistSubscription: AutoCloseable = blacklistStore.addListener { blocked ->
        removeBlacklisted(blocked)
    }

    fun updateCrawlBudget(maxPages: Int, maxMainSitePages: Int, roundTimeoutSeconds: Int) {
        val budget = SiteCrawlBudget(
            maxPages = maxPages,
            maxMainSitePages = maxMainSitePages,
            roundTimeoutMs = roundTimeoutSeconds.toLong() * 1_000L,
        )
        val next = synchronized(lock) {
            if (closed) return
            crawlBudget = budget
            if (!currentStateSnapshot.searching && currentStateSnapshot.pagesScanned == 0 &&
                currentStateSnapshot.pageBudget != budget.effectiveMaxPages
            ) {
                currentStateSnapshot = currentStateSnapshot.copy(pageBudget = budget.effectiveMaxPages)
                currentStateSnapshot
            } else {
                null
            }
        }
        if (next != null) publishState(next)
    }

    fun updatePageSize(pageSize: Int) {
        val bounded = pageSize.coerceIn(6, 50)
        val next = synchronized(lock) {
            if (closed || currentStateSnapshot.pageSize == bounded) return
            val updated = currentStateSnapshot.copy(pageSize = bounded)
            val adjusted = updated.copy(pageIndex = updated.clampedPageIndex)
            currentStateSnapshot = adjusted
            adjusted
        }
        publishState(next)
    }

    fun goToPage(index: Int) {
        val next = synchronized(lock) {
            if (closed) return
            val total = currentStateSnapshot.totalPages
            val target = if (total == 0) 0 else index.coerceIn(0, total - 1)
            if (currentStateSnapshot.pageIndex == target && currentStateSnapshot.clampedPageIndex == target) return
            currentStateSnapshot = currentStateSnapshot.copy(pageIndex = target)
            currentStateSnapshot
        }
        publishState(next)
    }

    fun updateDownloadedPageUrls(urls: Set<String>) {
        val normalized = urls.mapNotNullTo(LinkedHashSet()) { DownloadedPageUrlNormalizer.normalize(it) }
        val next: Mode2SiteState
        synchronized(lock) {
            if (closed || downloadedPageUrls == normalized) return
            downloadedPageUrls = normalized
            if (normalized.isNotEmpty()) {
                scrubDownloadedLocked(normalized)
            }
            val remaining = if (currentStateSnapshot.activeKeyword.isNotBlank()) {
                sortKeywordItems(displayedItems.values)
            } else {
                sortCrawlItems(displayedItems.values)
            }
            val updated = currentStateSnapshot.copy(items = remaining)
            currentStateSnapshot = updated.copy(pageIndex = updated.clampedPageIndex)
            next = currentStateSnapshot
        }
        publishState(next)
    }

    fun setCrawlFriendLinks(enabled: Boolean) {
        val next = synchronized(lock) {
            if (closed || currentStateSnapshot.crawlFriendLinks == enabled) return
            currentStateSnapshot = currentStateSnapshot.copy(crawlFriendLinks = enabled)
            currentStateSnapshot
        }
        publishState(next)
    }

    fun setContentFilter(filter: Mode2ContentFilter) {
        val next = synchronized(lock) {
            if (closed || currentStateSnapshot.contentFilter == filter) return
            currentStateSnapshot = currentStateSnapshot.copy(contentFilter = filter, pageIndex = 0)
            currentStateSnapshot
        }
        publishState(next)
    }

    fun startSiteCrawl(rawUrl: String): Boolean {
        val entryUrl = normalizeEntryUrl(rawUrl)
        if (entryUrl == null) {
            val next = synchronized(lock) {
                if (closed) return false
                cancelActiveLocked()
                lastContinuation = null
                currentStateSnapshot = currentStateSnapshot.copy(
                    searching = false,
                    pagesScanned = 0,
                    activeKeyword = "",
                    statusMessageKey = Mode2StatusKind.INVALID_URL,
                    errorHost = null,
                    pageIndex = 0,
                    canContinueScan = false,
                    scanRound = 0,
                    remainingQueueCount = 0,
                    currentCheckpointKey = null,
                    hasCurrentCheckpoint = false,
                    restoredEntryUrl = null,
                    challengeUrl = null,
                    challengeHost = null,
                )
                currentStateSnapshot
            }
            publishState(next)
            return false
        }

        val blocked = blacklistStore.blockedDomains
        val normalizedHost = SiteBlacklistPolicy.normalizeHost(entryUrl)
        if (SiteBlacklistPolicy.isBlocked(entryUrl, blocked)) {
            val next = synchronized(lock) {
                if (closed) return false
                cancelActiveLocked()
                lastContinuation = null
                currentStateSnapshot = currentStateSnapshot.copy(
                    searching = false,
                    pagesScanned = 0,
                    activeKeyword = "",
                    statusMessageKey = Mode2StatusKind.SITE_BLACKLISTED,
                    errorHost = normalizedHost,
                    pageIndex = 0,
                    canContinueScan = false,
                    scanRound = 0,
                    remainingQueueCount = 0,
                    currentCheckpointKey = null,
                    hasCurrentCheckpoint = false,
                    restoredEntryUrl = null,
                    challengeUrl = null,
                    challengeHost = null,
                )
                currentStateSnapshot
            }
            publishState(next)
            return false
        }

        val cpKey = buildCheckpointKey(entryUrl, "")
        val savedCheckpoint = checkpointStore.get(cpKey)
        clearThumbnails()
        val gen: Long
        val cancelFlag: AtomicBoolean
        val crawlFriends: Boolean
        val budgetNow: SiteCrawlBudget
        val resumeCont: SiteCrawlContinuation?
        val initialSnapshot: Mode2SiteState
        synchronized(lock) {
            if (closed) return false
            cancelActiveLocked()
            lastContinuation = null
            lastCrawledRootUrl = normalizeSiteRootOrNull(entryUrl) ?: entryUrl
            currentEntryUrl = entryUrl
            crawlFriends = currentStateSnapshot.crawlFriendLinks
            budgetNow = crawlBudget
            val finalDownloaded = downloadedPageUrls
            val restoredItems = savedCheckpoint?.items.orEmpty().filterNot {
                SiteBlacklistPolicy.isBlocked(it.pageUrl, blocked) ||
                    SiteBlacklistPolicy.isBlocked(it.host, blocked) ||
                    DownloadedPageUrlNormalizer.matches(it.pageUrl, finalDownloaded)
            }
            val parsedCont = savedCheckpoint?.continuation?.let {
                SiteCrawlContinuation.fromSnapshot(it, overrideCrawlFriendLinks = crawlFriends)
            }
            displayedItems.clear()
            if (savedCheckpoint != null && parsedCont == null && restoredItems.isNotEmpty()) {
                restoredItems.forEach {
                    putCachedItemLocked(it)
                    displayedItems[it.id] = it
                }
                val sorted = sortCrawlItems(displayedItems.values)
                currentStateSnapshot = currentStateSnapshot.copy(
                    searching = false,
                    pagesScanned = savedCheckpoint.pagesScanned,
                    pageBudget = maxOf(savedCheckpoint.pageBudget, savedCheckpoint.pagesScanned),
                    activeSiteHost = normalizedHost,
                    activeKeyword = "",
                    items = sorted,
                    statusMessageKey = Mode2StatusKind.COMPLETED,
                    errorHost = null,
                    pageIndex = 0,
                    canContinueScan = false,
                    scanRound = savedCheckpoint.scanRound.coerceAtLeast(1),
                    remainingQueueCount = 0,
                    currentCheckpointKey = cpKey,
                    hasCurrentCheckpoint = true,
                    savedCheckpointCount = checkpointStore.count(),
                    restoredEntryUrl = entryUrl,
                    challengeUrl = null,
                    challengeHost = null,
                )
                publishState(currentStateSnapshot)
                return true
            }
            resumeCont = if (savedCheckpoint != null && parsedCont != null) parsedCont else null
            if (resumeCont != null) {
                restoredItems.forEach {
                    putCachedItemLocked(it)
                    displayedItems[it.id] = it
                }
            }
            gen = ++generation
            cancelFlag = AtomicBoolean(false)
            currentCancelFlag = cancelFlag
            val baseScanned = if (resumeCont != null) savedCheckpoint!!.pagesScanned else 0
            val nextRound = if (resumeCont != null) savedCheckpoint!!.scanRound.coerceAtLeast(1) + 1 else 1
            val preItems = if (resumeCont != null) sortCrawlItems(displayedItems.values) else emptyList()
            initialSnapshot = currentStateSnapshot.copy(
                searching = true,
                pagesScanned = baseScanned,
                pageBudget = baseScanned + budgetNow.effectiveMaxPages,
                activeSiteHost = normalizedHost,
                activeKeyword = "",
                items = preItems,
                statusMessageKey = Mode2StatusKind.CRAWLING_SITE,
                errorHost = null,
                pageIndex = 0,
                canContinueScan = false,
                scanRound = nextRound,
                remainingQueueCount = 0,
                currentCheckpointKey = cpKey,
                hasCurrentCheckpoint = savedCheckpoint != null,
                restoredEntryUrl = entryUrl,
                challengeUrl = null,
                challengeHost = null,
            )
            currentStateSnapshot = initialSnapshot
        }
        publishState(initialSnapshot)

        submitTask {
            val onProgressCb: (com.easysavevideo.verification.local.SiteCrawlProgress) -> Unit = { progress ->
                val progressState = synchronized(lock) {
                    if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                    currentStateSnapshot = currentStateSnapshot.copy(
                        pagesScanned = progress.pagesScanned,
                        pageBudget = progress.pageBudget,
                        activeSiteHost = progress.activeHost ?: currentStateSnapshot.activeSiteHost,
                    )
                    currentStateSnapshot
                }
                if (progressState != null) publishState(progressState)
            }
            val onItemCb: (CrawledSiteVideo) -> Unit = { rawItem ->
                val item = rawItem.toSiteVideoItem()
                val blockedNow = blacklistStore.blockedDomains
                if (!SiteBlacklistPolicy.isBlocked(item.pageUrl, blockedNow) &&
                    !SiteBlacklistPolicy.isBlocked(item.host, blockedNow) &&
                    !DownloadedPageUrlNormalizer.matches(item.pageUrl, downloadedPageUrls)) {
                    val updatedState = synchronized(lock) {
                        if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                        putCachedItemLocked(item)
                        displayedItems[item.id] = item
                        val updated = currentStateSnapshot.copy(
                            items = sortCrawlItems(displayedItems.values),
                        )
                        currentStateSnapshot = updated.copy(pageIndex = updated.clampedPageIndex)
                        currentStateSnapshot
                    }
                    if (updatedState != null) publishState(updatedState)
                }
            }
            val summary = if (resumeCont != null) {
                crawler.continueCrawl(
                    continuation = resumeCont,
                    blockedDomains = { blacklistStore.blockedDomains },
                    budget = budgetNow,
                    excludedPageUrls = { downloadedPageUrls },
                    cancelled = { cancelFlag.get() || closed },
                    onProgress = onProgressCb,
                    onItemFound = onItemCb,
                )
            } else {
                crawler.crawlSite(
                    entryUrl = entryUrl,
                    crawlFriendLinks = crawlFriends,
                    blockedDomains = { blacklistStore.blockedDomains },
                    budget = budgetNow,
                    excludedPageUrls = { downloadedPageUrls },
                    cancelled = { cancelFlag.get() || closed },
                    onProgress = onProgressCb,
                    onItemFound = onItemCb,
                )
            }

            val terminalState = finalizeCrawlLocked(
                gen = gen,
                cancelFlag = cancelFlag,
                summary = summary,
                isKeyword = false,
                entryUrlForCheckpoint = entryUrl,
                checkpointKey = cpKey,
            )
            if (terminalState != null) publishState(terminalState)
        }
        return true
    }

    fun continueScan(): Boolean {
        val cont: SiteCrawlContinuation
        val gen: Long
        val cancelFlag: AtomicBoolean
        val budgetNow: SiteCrawlBudget
        val activeEntryUrl: String?
        val activeCpKey: String?
        val initialSnapshot: Mode2SiteState
        synchronized(lock) {
            if (closed || currentStateSnapshot.searching) return false
            val candidateCont = lastContinuation ?: return false
            cont = candidateCont
            lastContinuation = null
            cancelActiveLocked()
            gen = ++generation
            cancelFlag = AtomicBoolean(false)
            currentCancelFlag = cancelFlag
            budgetNow = crawlBudget
            activeEntryUrl = currentEntryUrl ?: currentStateSnapshot.restoredEntryUrl ?: lastCrawledRootUrl
            val isKeyword = currentStateSnapshot.activeKeyword.isNotBlank()
            activeCpKey = currentStateSnapshot.currentCheckpointKey
                ?: buildCheckpointKey(activeEntryUrl, currentStateSnapshot.activeKeyword)
            initialSnapshot = currentStateSnapshot.copy(
                searching = true,
                pageBudget = currentStateSnapshot.pagesScanned + budgetNow.effectiveMaxPages,
                canContinueScan = false,
                scanRound = currentStateSnapshot.scanRound.coerceAtLeast(1) + 1,
                remainingQueueCount = 0,
                statusMessageKey = if (isKeyword) Mode2StatusKind.SEARCHING_SITE else Mode2StatusKind.CRAWLING_SITE,
                errorHost = null,
                currentCheckpointKey = activeCpKey,
                challengeUrl = null,
                challengeHost = null,
            )
            currentStateSnapshot = initialSnapshot
        }
        publishState(initialSnapshot)
        val isKeyword = initialSnapshot.activeKeyword.isNotBlank()

        submitTask {
            val summary = crawler.continueCrawl(
                continuation = cont,
                blockedDomains = { blacklistStore.blockedDomains },
                budget = budgetNow,
                excludedPageUrls = { downloadedPageUrls },
                cancelled = { cancelFlag.get() || closed },
                onProgress = { progress ->
                    val progressState = synchronized(lock) {
                        if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                        currentStateSnapshot = currentStateSnapshot.copy(
                            pagesScanned = progress.pagesScanned,
                            pageBudget = progress.pageBudget,
                            activeSiteHost = progress.activeHost ?: currentStateSnapshot.activeSiteHost,
                        )
                        currentStateSnapshot
                    }
                    if (progressState != null) publishState(progressState)
                },
                onItemFound = { rawItem ->
                    val item = rawItem.toSiteVideoItem().let { mapped ->
                        if (isKeyword) mapped.copy(keywordMatched = true) else mapped
                    }
                    val blockedNow = blacklistStore.blockedDomains
                    if (SiteBlacklistPolicy.isBlocked(item.pageUrl, blockedNow) ||
                        SiteBlacklistPolicy.isBlocked(item.host, blockedNow) ||
                        DownloadedPageUrlNormalizer.matches(item.pageUrl, downloadedPageUrls)) {
                        return@continueCrawl
                    }
                    val updatedState = synchronized(lock) {
                        if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                        putCachedItemLocked(item)
                        displayedItems[item.id] = item
                        val sorted = if (isKeyword) sortKeywordItems(displayedItems.values) else sortCrawlItems(displayedItems.values)
                        val updated = currentStateSnapshot.copy(items = sorted)
                        currentStateSnapshot = updated.copy(pageIndex = updated.clampedPageIndex)
                        currentStateSnapshot
                    }
                    if (updatedState != null) publishState(updatedState)
                },
            )

            val terminalState = finalizeCrawlLocked(
                gen = gen,
                cancelFlag = cancelFlag,
                summary = summary,
                isKeyword = isKeyword,
                entryUrlForCheckpoint = activeEntryUrl,
                checkpointKey = activeCpKey,
            )
            if (terminalState != null) publishState(terminalState)
        }
        return true
    }

    fun searchKeyword(keyword: String, rawUrl: String): Boolean {
        val trimmed = keyword.trim()
        val terms = if (trimmed.length in 1..512 && trimmed.none { it.isISOControl() }) {
            QueryRelevanceMatcher.parseQueryTerms(trimmed)
        } else null
        if (terms == null) {
            val next = synchronized(lock) {
                if (closed) return false
                cancelActiveLocked()
                lastContinuation = null
                currentStateSnapshot = currentStateSnapshot.copy(
                    searching = false,
                    pagesScanned = 0,
                    activeKeyword = trimmed.take(512),
                    statusMessageKey = Mode2StatusKind.INVALID_KEYWORD,
                    errorHost = null,
                    pageIndex = 0,
                    canContinueScan = false,
                    scanRound = 0,
                    remainingQueueCount = 0,
                    currentCheckpointKey = null,
                    hasCurrentCheckpoint = false,
                    restoredEntryUrl = null,
                    challengeUrl = null,
                    challengeHost = null,
                )
                currentStateSnapshot
            }
            publishState(next)
            return false
        }

        if (rawUrl.trim().isEmpty()) {
            val next = synchronized(lock) {
                if (closed) return false
                cancelActiveLocked()
                lastContinuation = null
                displayedItems.clear()
                currentStateSnapshot = currentStateSnapshot.copy(
                    searching = false,
                    pagesScanned = 0,
                    pageBudget = crawlBudget.effectiveMaxPages,
                    activeKeyword = trimmed,
                    items = emptyList(),
                    statusMessageKey = Mode2StatusKind.MISSING_SITE_URL,
                    errorHost = null,
                    pageIndex = 0,
                    canContinueScan = false,
                    scanRound = 0,
                    remainingQueueCount = 0,
                    currentCheckpointKey = null,
                    hasCurrentCheckpoint = false,
                    restoredEntryUrl = null,
                    challengeUrl = null,
                    challengeHost = null,
                )
                currentStateSnapshot
            }
            publishState(next)
            return false
        }

        val entryUrl = normalizeEntryUrl(rawUrl)
        if (entryUrl == null) {
            val next = synchronized(lock) {
                if (closed) return false
                cancelActiveLocked()
                lastContinuation = null
                displayedItems.clear()
                currentStateSnapshot = currentStateSnapshot.copy(
                    searching = false,
                    pagesScanned = 0,
                    pageBudget = crawlBudget.effectiveMaxPages,
                    activeKeyword = trimmed,
                    items = emptyList(),
                    statusMessageKey = Mode2StatusKind.INVALID_URL,
                    errorHost = null,
                    pageIndex = 0,
                    canContinueScan = false,
                    scanRound = 0,
                    remainingQueueCount = 0,
                    currentCheckpointKey = null,
                    hasCurrentCheckpoint = false,
                    restoredEntryUrl = null,
                    challengeUrl = null,
                    challengeHost = null,
                )
                currentStateSnapshot
            }
            publishState(next)
            return false
        }

        val blocked = blacklistStore.blockedDomains
        val normalizedHost = SiteBlacklistPolicy.normalizeHost(entryUrl)
        if (SiteBlacklistPolicy.isBlocked(entryUrl, blocked)) {
            val next = synchronized(lock) {
                if (closed) return false
                cancelActiveLocked()
                lastContinuation = null
                displayedItems.clear()
                currentStateSnapshot = currentStateSnapshot.copy(
                    searching = false,
                    pagesScanned = 0,
                    pageBudget = crawlBudget.effectiveMaxPages,
                    activeSiteHost = null,
                    activeKeyword = trimmed,
                    items = emptyList(),
                    statusMessageKey = Mode2StatusKind.SITE_BLACKLISTED,
                    errorHost = normalizedHost,
                    pageIndex = 0,
                    canContinueScan = false,
                    scanRound = 0,
                    remainingQueueCount = 0,
                    currentCheckpointKey = null,
                    hasCurrentCheckpoint = false,
                    restoredEntryUrl = null,
                    challengeUrl = null,
                    challengeHost = null,
                )
                currentStateSnapshot
            }
            publishState(next)
            return false
        }

        val targetRoot = normalizeSiteRootOrNull(entryUrl) ?: entryUrl
        val cpKey = buildCheckpointKey(entryUrl, terms.normQuery)
        val savedCheckpoint = checkpointStore.get(cpKey)

        val gen: Long
        val cancelFlag: AtomicBoolean
        val crawlFriends: Boolean
        val budgetNow: SiteCrawlBudget
        val resumeCont: SiteCrawlContinuation?
        synchronized(lock) {
            if (closed) return false
            cancelActiveLocked()
            lastContinuation = null
            currentEntryUrl = entryUrl
            lastCrawledRootUrl = targetRoot
            scrubDisplayedAndCachedLocked(blocked)
            scrubDownloadedLocked(downloadedPageUrls)
            val cacheMatches = matchCachedItemsLocked(terms, blocked, downloadedPageUrls, targetOriginHost = normalizedHost)
            displayedItems.clear()
            cacheMatches.forEach { displayedItems[it.id] = it }
            budgetNow = crawlBudget

            crawlFriends = currentStateSnapshot.crawlFriendLinks
            val savedItems = savedCheckpoint?.items.orEmpty().map { it.copy(keywordMatched = true) }.filterNot {
                SiteBlacklistPolicy.isBlocked(it.pageUrl, blocked) ||
                    SiteBlacklistPolicy.isBlocked(it.host, blocked) ||
                    DownloadedPageUrlNormalizer.matches(it.pageUrl, downloadedPageUrls)
            }
            savedItems.forEach {
                putCachedItemLocked(it)
                displayedItems[it.id] = it
            }
            val parsedCont = savedCheckpoint?.continuation?.let {
                SiteCrawlContinuation.fromSnapshot(it, overrideCrawlFriendLinks = crawlFriends)
            }
            if (savedCheckpoint != null && parsedCont == null && displayedItems.isNotEmpty()) {
                val sorted = sortKeywordItems(displayedItems.values)
                currentStateSnapshot = currentStateSnapshot.copy(
                    searching = false,
                    pagesScanned = savedCheckpoint.pagesScanned,
                    pageBudget = maxOf(savedCheckpoint.pageBudget, savedCheckpoint.pagesScanned),
                    activeSiteHost = savedCheckpoint.siteHost ?: normalizedHost,
                    activeKeyword = trimmed,
                    items = sorted,
                    statusMessageKey = Mode2StatusKind.COMPLETED,
                    errorHost = null,
                    pageIndex = 0,
                    canContinueScan = false,
                    scanRound = savedCheckpoint.scanRound.coerceAtLeast(1),
                    remainingQueueCount = 0,
                    currentCheckpointKey = cpKey,
                    hasCurrentCheckpoint = true,
                    savedCheckpointCount = checkpointStore.count(),
                    restoredEntryUrl = entryUrl,
                    challengeUrl = null,
                    challengeHost = null,
                )
                publishState(currentStateSnapshot)
                return true
            }
            resumeCont = if (savedCheckpoint != null && parsedCont != null) parsedCont else null
            gen = ++generation
            cancelFlag = AtomicBoolean(false)
            currentCancelFlag = cancelFlag
            val baseScanned = if (resumeCont != null) savedCheckpoint!!.pagesScanned else 0
            val nextRound = if (resumeCont != null) savedCheckpoint!!.scanRound.coerceAtLeast(1) + 1 else 1
            val preItems = sortKeywordItems(displayedItems.values)
            currentStateSnapshot = currentStateSnapshot.copy(
                searching = true,
                pagesScanned = baseScanned,
                pageBudget = baseScanned + budgetNow.effectiveMaxPages,
                activeSiteHost = normalizedHost,
                activeKeyword = trimmed,
                items = preItems,
                statusMessageKey = Mode2StatusKind.SEARCHING_SITE,
                errorHost = null,
                pageIndex = 0,
                canContinueScan = false,
                scanRound = nextRound,
                remainingQueueCount = 0,
                currentCheckpointKey = cpKey,
                hasCurrentCheckpoint = savedCheckpoint != null,
                restoredEntryUrl = entryUrl,
                challengeUrl = null,
                challengeHost = null,
            )
            val snapshot = currentStateSnapshot
            publishState(snapshot)

            submitTask {
                val onProgressCb: (com.easysavevideo.verification.local.SiteCrawlProgress) -> Unit = { progress ->
                    val progressState = synchronized(lock) {
                        if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                        currentStateSnapshot = currentStateSnapshot.copy(
                            pagesScanned = progress.pagesScanned,
                            pageBudget = progress.pageBudget,
                            activeSiteHost = progress.activeHost ?: currentStateSnapshot.activeSiteHost,
                        )
                        currentStateSnapshot
                    }
                    if (progressState != null) publishState(progressState)
                }
                val onItemCb: (CrawledSiteVideo) -> Unit = { rawItem ->
                    val item = rawItem.toSiteVideoItem()
                    val blockedNow = blacklistStore.blockedDomains
                    if (!SiteBlacklistPolicy.isBlocked(item.pageUrl, blockedNow) &&
                        !SiteBlacklistPolicy.isBlocked(item.host, blockedNow) &&
                        !DownloadedPageUrlNormalizer.matches(item.pageUrl, downloadedPageUrls)) {
                        val updatedState = synchronized(lock) {
                            if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                            putCachedItemLocked(item)
                            displayedItems[item.id] = item.copy(keywordMatched = true)
                            val updated = currentStateSnapshot.copy(
                                items = sortKeywordItems(displayedItems.values),
                            )
                            currentStateSnapshot = updated.copy(pageIndex = updated.clampedPageIndex)
                            currentStateSnapshot
                        }
                        if (updatedState != null) publishState(updatedState)
                    }
                }
                val summary = if (resumeCont != null) {
                    crawler.continueCrawl(
                        continuation = resumeCont,
                        blockedDomains = { blacklistStore.blockedDomains },
                        budget = budgetNow,
                        excludedPageUrls = { downloadedPageUrls },
                        cancelled = { cancelFlag.get() || closed },
                        onProgress = onProgressCb,
                        onItemFound = onItemCb,
                    )
                } else {
                    crawler.crawlSite(
                        entryUrl = entryUrl,
                        crawlFriendLinks = crawlFriends,
                        blockedDomains = { blacklistStore.blockedDomains },
                        keyword = trimmed,
                        budget = budgetNow,
                        excludedPageUrls = { downloadedPageUrls },
                        cancelled = { cancelFlag.get() || closed },
                        onProgress = onProgressCb,
                        onItemFound = onItemCb,
                    )
                }

                val terminalState = finalizeCrawlLocked(
                    gen = gen,
                    cancelFlag = cancelFlag,
                    summary = summary,
                    isKeyword = true,
                    entryUrlForCheckpoint = entryUrl,
                    checkpointKey = cpKey,
                )
                if (terminalState != null) publishState(terminalState)
            }
            return true
        }
    }

    fun thumbnailFor(item: SiteVideoItem): ImageBitmap? {
        loadedThumbnails[item.id]?.let { return it }
        val fetcher = thumbnailFetcher ?: return null
        if (closed) return null
        val url = item.thumbnailUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val blocked = blacklistStore.blockedDomains
        if (SiteBlacklistPolicy.isBlocked(item.pageUrl, blocked) ||
            SiteBlacklistPolicy.isBlocked(item.host, blocked) ||
            SiteBlacklistPolicy.isBlocked(url, blocked)) {
            return null
        }
        val cancellation: DiscoveryCancellation
        val epoch: Long
        synchronized(thumbnailLock) {
            if (closed || item.id in attemptedThumbnailIds || attemptedThumbnailIds.size >= MAX_THUMBNAIL_ATTEMPTS) {
                return null
            }
            attemptedThumbnailIds += item.id
            epoch = thumbnailEpoch
            cancellation = DiscoveryCancellation()
            activeThumbnailCancels += cancellation
        }
        val pool = thumbnailExecutor ?: executor
        try {
            pool.execute {
                try {
                    if (closed || cancellation.isCancelled) return@execute
                    val image = fetcher(url, cancellation) ?: return@execute
                    if (closed || cancellation.isCancelled) return@execute
                    dispatchToMain {
                        val valid = synchronized(thumbnailLock) {
                            !closed && epoch == thumbnailEpoch && !cancellation.isCancelled
                        }
                        if (!valid) return@dispatchToMain
                        val stillBlocked = blacklistStore.blockedDomains
                        if (SiteBlacklistPolicy.isBlocked(item.pageUrl, stillBlocked) ||
                            SiteBlacklistPolicy.isBlocked(item.host, stillBlocked) ||
                            SiteBlacklistPolicy.isBlocked(url, stillBlocked)) {
                            return@dispatchToMain
                        }
                        if (item.id !in loadedThumbnails) {
                            while (lruThumbnailIds.size >= MAX_THUMBNAIL_CACHE) {
                                val evicted = lruThumbnailIds.removeFirstOrNull() ?: break
                                loadedThumbnails.remove(evicted)
                            }
                            lruThumbnailIds.addLast(item.id)
                        }
                        loadedThumbnails[item.id] = image
                    }
                } catch (_: Exception) {
                } finally {
                    synchronized(thumbnailLock) {
                        activeThumbnailCancels.remove(cancellation)
                    }
                }
            }
        } catch (_: Exception) {
            synchronized(thumbnailLock) {
                activeThumbnailCancels.remove(cancellation)
            }
        }
        return null
    }

    fun stop() {
        cancelInFlightThumbnails()
        val next = synchronized(lock) {
            if (closed) return
            val wasSearching = currentStateSnapshot.searching
            if (!wasSearching) return
            signalCancelActiveLocked()
            currentStateSnapshot = currentStateSnapshot.copy(
                searching = false,
                canContinueScan = false,
                remainingQueueCount = 0,
                statusMessageKey = Mode2StatusKind.STOPPED,
            )
            currentStateSnapshot
        }
        publishState(next)
    }

    fun pause() {
        cancelInFlightThumbnails()
        val next = synchronized(lock) {
            if (closed) return
            val wasSearching = currentStateSnapshot.searching
            if (!wasSearching) return
            signalCancelActiveLocked()
            val status = if (currentStateSnapshot.items.isNotEmpty()) Mode2StatusKind.COMPLETED else Mode2StatusKind.STOPPED
            currentStateSnapshot = currentStateSnapshot.copy(
                searching = false,
                canContinueScan = false,
                remainingQueueCount = 0,
                statusMessageKey = status,
            )
            currentStateSnapshot
        }
        publishState(next)
    }

    fun removeBlacklisted(blockedDomains: Set<String>) {
        val next: Mode2SiteState
        val keepIds: Set<String>
        synchronized(lock) {
            if (closed) return
            if (blockedDomains.isNotEmpty()) {
                scrubDisplayedAndCachedLocked(blockedDomains)
                checkpointStore.removeBlockedHosts(blockedDomains)
            }
            keepIds = HashSet<String>(cachedItems.size + displayedItems.size).apply {
                addAll(cachedItems.keys)
                addAll(displayedItems.keys)
            }
            val activeBlocked = blockedDomains.isNotEmpty() && currentStateSnapshot.activeSiteHost?.let {
                SiteBlacklistPolicy.isBlocked(it, blockedDomains)
            } == true
            if (activeBlocked) {
                if (currentStateSnapshot.searching) cancelActiveLocked()
                lastContinuation = null
            }
            val remaining = if (currentStateSnapshot.activeKeyword.isNotBlank()) {
                sortKeywordItems(displayedItems.values)
            } else {
                sortCrawlItems(displayedItems.values)
            }
            currentStateSnapshot = currentStateSnapshot.copy(
                searching = if (activeBlocked) false else currentStateSnapshot.searching,
                activeSiteHost = if (activeBlocked) null else currentStateSnapshot.activeSiteHost,
                items = remaining,
                statusMessageKey = if (activeBlocked) Mode2StatusKind.SITE_BLACKLISTED else currentStateSnapshot.statusMessageKey,
                canContinueScan = if (activeBlocked) false else currentStateSnapshot.canContinueScan,
                remainingQueueCount = if (activeBlocked) 0 else currentStateSnapshot.remainingQueueCount,
                scanRound = if (activeBlocked) 0 else currentStateSnapshot.scanRound,
                currentCheckpointKey = if (activeBlocked) null else currentStateSnapshot.currentCheckpointKey,
                hasCurrentCheckpoint = if (activeBlocked) false else currentStateSnapshot.hasCurrentCheckpoint,
                savedCheckpointCount = checkpointStore.count(),
                restoredEntryUrl = if (activeBlocked) null else currentStateSnapshot.restoredEntryUrl,
                challengeUrl = if (activeBlocked) null else currentStateSnapshot.challengeUrl,
                challengeHost = if (activeBlocked) null else currentStateSnapshot.challengeHost,
            )
            next = currentStateSnapshot
        }
        if (blockedDomains.isNotEmpty()) {
            synchronized(thumbnailLock) {
                attemptedThumbnailIds.retainAll(keepIds)
            }
            dispatchToMain {
                val dropKeys = loadedThumbnails.keys.filter { it !in keepIds }
                dropKeys.forEach { loadedThumbnails.remove(it) }
                lruThumbnailIds.removeAll { it !in keepIds }
            }
        }
        publishState(next)
    }

    fun clearRestoredEntryUrl() {
        val next = synchronized(lock) {
            if (closed || currentStateSnapshot.restoredEntryUrl == null) return
            currentStateSnapshot = currentStateSnapshot.copy(restoredEntryUrl = null)
            currentStateSnapshot
        }
        publishState(next)
    }

    fun clearResults() {
        clearThumbnails()
        val next = synchronized(lock) {
            if (closed) return
            cancelActiveLocked()
            lastContinuation = null
            cachedItems.clear()
            displayedItems.clear()
            currentStateSnapshot = currentStateSnapshot.copy(
                searching = false,
                pagesScanned = 0,
                pageBudget = crawlBudget.effectiveMaxPages,
                activeSiteHost = null,
                activeKeyword = "",
                items = emptyList(),
                statusMessageKey = Mode2StatusKind.IDLE,
                errorHost = null,
                pageIndex = 0,
                canContinueScan = false,
                scanRound = 0,
                remainingQueueCount = 0,
                currentCheckpointKey = null,
                hasCurrentCheckpoint = false,
                restoredEntryUrl = null,
                challengeUrl = null,
                challengeHost = null,
            )
            currentStateSnapshot
        }
        publishState(next)
    }

    fun clearCurrentScanRecord(): Boolean {
        clearThumbnails()
        val next = synchronized(lock) {
            if (closed) return false
            cancelActiveLocked()
            val key = currentStateSnapshot.currentCheckpointKey
            val removed = key != null && checkpointStore.remove(key)
            val hadProgress = removed || currentStateSnapshot.hasCurrentCheckpoint || currentStateSnapshot.pagesScanned > 0
            lastContinuation = null
            displayedItems.clear()
            currentStateSnapshot = currentStateSnapshot.copy(
                searching = false,
                pagesScanned = 0,
                pageBudget = crawlBudget.effectiveMaxPages,
                activeSiteHost = null,
                activeKeyword = "",
                items = emptyList(),
                statusMessageKey = Mode2StatusKind.IDLE,
                errorHost = null,
                pageIndex = 0,
                canContinueScan = false,
                scanRound = 0,
                remainingQueueCount = 0,
                currentCheckpointKey = null,
                hasCurrentCheckpoint = false,
                savedCheckpointCount = checkpointStore.count(),
                restoredEntryUrl = null,
                challengeUrl = null,
                challengeHost = null,
            )
            if (!hadProgress) return false
            currentStateSnapshot
        }
        publishState(next)
        return true
    }

    fun clearAllScanRecords() {
        clearThumbnails()
        val next = synchronized(lock) {
            if (closed) return
            cancelActiveLocked()
            checkpointStore.clearAll()
            lastContinuation = null
            cachedItems.clear()
            displayedItems.clear()
            currentStateSnapshot = currentStateSnapshot.copy(
                searching = false,
                pagesScanned = 0,
                pageBudget = crawlBudget.effectiveMaxPages,
                activeSiteHost = null,
                activeKeyword = "",
                items = emptyList(),
                statusMessageKey = Mode2StatusKind.IDLE,
                errorHost = null,
                pageIndex = 0,
                canContinueScan = false,
                scanRound = 0,
                remainingQueueCount = 0,
                currentCheckpointKey = null,
                hasCurrentCheckpoint = false,
                savedCheckpointCount = 0,
                restoredEntryUrl = null,
                challengeUrl = null,
                challengeHost = null,
            )
            currentStateSnapshot
        }
        publishState(next)
    }

    private fun finalizeCrawlLocked(
        gen: Long,
        cancelFlag: AtomicBoolean,
        summary: com.easysavevideo.verification.local.SiteCrawlSummary,
        isKeyword: Boolean,
        entryUrlForCheckpoint: String?,
        checkpointKey: String?,
    ): Mode2SiteState? = synchronized(lock) {
        if (closed || gen != generation) return@synchronized null
        val finalBlocked = blacklistStore.blockedDomains
        val finalDownloaded = downloadedPageUrls
        summary.items.forEach { rawItem ->
            val mapped = rawItem.toSiteVideoItem().let { item ->
                if (isKeyword) item.copy(keywordMatched = true) else item
            }
            if (!SiteBlacklistPolicy.isBlocked(mapped.pageUrl, finalBlocked) &&
                !SiteBlacklistPolicy.isBlocked(mapped.host, finalBlocked) &&
                !DownloadedPageUrlNormalizer.matches(mapped.pageUrl, finalDownloaded)) {
                putCachedItemLocked(mapped)
                displayedItems[mapped.id] = mapped
            }
        }
        scrubDisplayedAndCachedLocked(finalBlocked)
        scrubDownloadedLocked(finalDownloaded)
        val finalItems = if (isKeyword) sortKeywordItems(displayedItems.values) else sortCrawlItems(displayedItems.values)
        val status = if (cancelFlag.get()) {
            currentStateSnapshot.statusMessageKey
        } else {
            mapCrawlOutcome(summary.outcome, finalItems.isNotEmpty(), false)
        }
        val allowContinue = summary.hasMorePages && summary.continuation != null
        val remainingQueue = if (allowContinue) summary.remainingQueueCount else 0
        lastContinuation = if (allowContinue) summary.continuation else null
        val resolvedKey = checkpointKey ?: currentStateSnapshot.currentCheckpointKey
        val shouldPersistCheckpoint = resolvedKey != null &&
            (finalItems.isNotEmpty() || allowContinue) &&
            summary.outcome != SiteCrawlOutcome.BLACKLISTED
        val resolvedChallengeHost = summary.challengeBlockedHost
            ?: if (summary.outcome == SiteCrawlOutcome.CHALLENGE_BLOCKED) summary.errorHost else null
        val resolvedChallengeUrl = if (resolvedChallengeHost != null) {
            entryUrlForCheckpoint ?: currentEntryUrl ?: lastCrawledRootUrl ?: "https://$resolvedChallengeHost/"
        } else {
            null
        }
        if (shouldPersistCheckpoint && resolvedKey != null) {
            checkpointStore.put(
                Mode2ScanCheckpoint(
                    key = resolvedKey,
                    entryUrl = entryUrlForCheckpoint ?: currentEntryUrl ?: lastCrawledRootUrl,
                    siteHost = currentStateSnapshot.activeSiteHost,
                    keyword = currentStateSnapshot.activeKeyword,
                    crawlFriendLinks = currentStateSnapshot.crawlFriendLinks,
                    scanRound = currentStateSnapshot.scanRound.coerceAtLeast(1),
                    pagesScanned = summary.pagesScanned,
                    pageBudget = summary.pageBudget,
                    updatedAtMillis = System.currentTimeMillis(),
                    items = finalItems,
                    continuation = summary.continuation?.toSnapshot(),
                ),
            )
        }
        val updated = currentStateSnapshot.copy(
            searching = false,
            pagesScanned = summary.pagesScanned,
            pageBudget = summary.pageBudget,
            items = finalItems,
            statusMessageKey = status,
            errorHost = if (isKeyword && finalItems.isNotEmpty()) null else summary.errorHost,
            canContinueScan = allowContinue,
            remainingQueueCount = remainingQueue,
            currentCheckpointKey = if (shouldPersistCheckpoint) resolvedKey else currentStateSnapshot.currentCheckpointKey,
            hasCurrentCheckpoint = shouldPersistCheckpoint || currentStateSnapshot.hasCurrentCheckpoint,
            savedCheckpointCount = checkpointStore.count(),
            challengeUrl = resolvedChallengeUrl,
            challengeHost = resolvedChallengeHost,
        )
        currentStateSnapshot = updated.copy(pageIndex = updated.clampedPageIndex)
        currentStateSnapshot
    }

    private fun buildCheckpointKey(entryUrlOrRoot: String?, keyword: String): String {
        val normalizedUrl = entryUrlOrRoot?.let(::normalizeEntryUrl)
        val host = normalizedUrl?.let { SiteBlacklistPolicy.normalizeHost(it) } ?: ""
        val path = normalizedUrl?.let {
            try { URI(it).rawPath.orEmpty().trimEnd('/').ifEmpty { "/" } } catch (_: Exception) { "/" }
        } ?: "/"
        val trimmedKeyword = keyword.trim()
        return if (trimmedKeyword.isEmpty()) {
            "site|$host$path"
        } else {
            val normKw = QueryRelevanceMatcher.parseQueryTerms(trimmedKeyword)?.normQuery
                ?: trimmedKeyword.lowercase(Locale.ROOT)
            "kw|${host.ifEmpty { "*" }}|$normKw"
        }
    }

    private fun normalizeSiteRootOrNull(rawUrl: String): String? {
        val normalized = normalizeEntryUrl(rawUrl) ?: return null
        val uri = try { URI(normalized) } catch (_: Exception) { return null }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val portPart = when {
            uri.port <= 0 -> ""
            scheme == "https" && uri.port == 443 -> ""
            scheme == "http" && uri.port == 80 -> ""
            else -> ":${uri.port}"
        }
        return "$scheme://$host$portPart/"
    }

    override fun close() {
        clearThumbnails()
        synchronized(lock) {
            if (closed) return
            closed = true
            cancelActiveLocked()
            cachedItems.clear()
            displayedItems.clear()
        }
        try {
            blacklistSubscription.close()
        } catch (_: Exception) {
        }
        executor.shutdownNow()
        if (ownsThumbnailExecutor) {
            thumbnailExecutor?.shutdownNow()
        }
        if (ownsCrawler) {
            crawler.close()
        }
    }

    private fun cancelInFlightThumbnails() {
        val cancels = synchronized(thumbnailLock) {
            val copy = activeThumbnailCancels.toList()
            activeThumbnailCancels.clear()
            copy
        }
        cancels.forEach { try { it.cancel() } catch (_: Exception) { } }
    }

    private fun clearThumbnails() {
        val cancels = synchronized(thumbnailLock) {
            thumbnailEpoch++
            attemptedThumbnailIds.clear()
            val copy = activeThumbnailCancels.toList()
            activeThumbnailCancels.clear()
            copy
        }
        cancels.forEach { try { it.cancel() } catch (_: Exception) { } }
        dispatchToMain {
            loadedThumbnails.clear()
            lruThumbnailIds.clear()
        }
    }

    private fun signalCancelActiveLocked() {
        currentCancelFlag.set(true)
    }

    private fun cancelActiveLocked() {
        generation++
        currentCancelFlag.set(true)
    }

    private fun submitTask(block: () -> Unit) {
        if (closed) return
        try {
            executor.execute {
                if (!closed) {
                    try {
                        block()
                    } catch (_: Exception) {
                        val fallback = synchronized(lock) {
                            if (closed) return@synchronized null
                            currentStateSnapshot = currentStateSnapshot.copy(
                                searching = false,
                                statusMessageKey = if (currentStateSnapshot.items.isNotEmpty()) {
                                    Mode2StatusKind.COMPLETED
                                } else {
                                    Mode2StatusKind.FAILED
                                },
                            )
                            currentStateSnapshot
                        }
                        if (fallback != null) publishState(fallback)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun publishState(snapshot: Mode2SiteState) {
        dispatchToMain {
            if (!closed) {
                state = snapshot
            }
        }
    }

    private fun putCachedItemLocked(item: SiteVideoItem) {
        if (item.id !in cachedItems && cachedItems.size >= MAX_CACHED_ITEMS) {
            val eldest = cachedItems.entries.iterator()
            if (eldest.hasNext()) {
                eldest.next()
                eldest.remove()
            }
        }
        val prev = cachedItems[item.id]
        if (prev == null || (!prev.verified && item.verified)) {
            cachedItems[item.id] = item
        }
    }

    private fun scrubDisplayedAndCachedLocked(blockedDomains: Set<String>) {
        if (blockedDomains.isEmpty()) return
        cachedItems.entries.removeAll { (_, item) ->
            SiteBlacklistPolicy.isBlocked(item.pageUrl, blockedDomains) ||
                SiteBlacklistPolicy.isBlocked(item.host, blockedDomains)
        }
        displayedItems.entries.removeAll { (_, item) ->
            SiteBlacklistPolicy.isBlocked(item.pageUrl, blockedDomains) ||
                SiteBlacklistPolicy.isBlocked(item.host, blockedDomains)
        }
    }

    private fun scrubDownloadedLocked(normalizedDownloadedUrls: Set<String>) {
        if (normalizedDownloadedUrls.isEmpty()) return
        cachedItems.entries.removeAll { (_, item) ->
            DownloadedPageUrlNormalizer.matches(item.pageUrl, normalizedDownloadedUrls)
        }
        displayedItems.entries.removeAll { (_, item) ->
            DownloadedPageUrlNormalizer.matches(item.pageUrl, normalizedDownloadedUrls)
        }
    }

    private fun matchCachedItemsLocked(
        terms: com.easysavevideo.discovery.QueryTerms,
        blockedDomains: Set<String>,
        normalizedDownloadedUrls: Set<String> = downloadedPageUrls,
        targetOriginHost: String? = null,
    ): List<SiteVideoItem> = cachedItems.values
        .asSequence()
        .filter { item ->
            targetOriginHost == null ||
                SiteBlacklistPolicy.normalizeHost(item.originHost).equals(targetOriginHost, ignoreCase = true) ||
                SiteBlacklistPolicy.normalizeHost(item.host).equals(targetOriginHost, ignoreCase = true)
        }
        .filterNot {
            SiteBlacklistPolicy.isBlocked(it.pageUrl, blockedDomains) ||
                SiteBlacklistPolicy.isBlocked(it.host, blockedDomains) ||
                DownloadedPageUrlNormalizer.matches(it.pageUrl, normalizedDownloadedUrls)
        }
        .mapNotNull { item ->
            val hits = QueryRelevanceMatcher.countKeywordHits(item.title, item.description, item.pageUrl, terms)
            if (hits <= 0) return@mapNotNull null
            val score = QueryRelevanceMatcher.scoreTitleAndDescription(item.title, item.description, terms) +
                QueryRelevanceMatcher.scoreUrlSlug(item.pageUrl, terms) +
                (if (item.verified) 20 else 0) +
                (if (!item.fromFriendLink) 5 else 0)
            if (score <= 0) return@mapNotNull null
            item.copy(keywordMatched = true, relevanceScore = score)
        }
        .sortedWith(
            compareByDescending<SiteVideoItem> { it.relevanceScore }
                .thenByDescending { it.verified }
                .thenBy { it.fromFriendLink },
        )
        .toList()

    private fun sortCrawlItems(items: Collection<SiteVideoItem>): List<SiteVideoItem> =
        items.sortedWith(
            compareBy<SiteVideoItem> { it.fromFriendLink }
                .thenByDescending { it.verified },
        )

    private fun sortKeywordItems(items: Collection<SiteVideoItem>): List<SiteVideoItem> =
        items.sortedWith(
            compareByDescending<SiteVideoItem> { it.relevanceScore }
                .thenByDescending { it.verified }
                .thenBy { it.fromFriendLink },
        )

    private fun mapCrawlOutcome(
        outcome: SiteCrawlOutcome,
        hasItems: Boolean,
        wasCancelled: Boolean,
    ): Mode2StatusKind = when {
        wasCancelled || outcome == SiteCrawlOutcome.STOPPED -> Mode2StatusKind.STOPPED
        hasItems -> Mode2StatusKind.COMPLETED
        outcome == SiteCrawlOutcome.BLACKLISTED -> Mode2StatusKind.SITE_BLACKLISTED
        outcome == SiteCrawlOutcome.ROBOTS_DENIED -> Mode2StatusKind.ROBOTS_DENIED
        outcome == SiteCrawlOutcome.CHALLENGE_BLOCKED -> Mode2StatusKind.CHALLENGE_BLOCKED
        outcome == SiteCrawlOutcome.FAILED -> Mode2StatusKind.FAILED
        else -> Mode2StatusKind.NO_MATCHES
    }

    private fun CrawledSiteVideo.toSiteVideoItem(): SiteVideoItem = SiteVideoItem(
        id = id,
        pageUrl = pageUrl,
        title = title,
        host = host,
        originHost = originHost,
        thumbnailUrl = thumbnailUrl,
        durationMs = durationMs,
        description = description,
        verified = verified,
        fromFriendLink = fromFriendLink,
        keywordMatched = keywordMatched,
        relevanceScore = relevanceScore,
    )

    private fun normalizeEntryUrl(rawUrl: String): String? {
        val pageAddr = BrowserInputPolicy.address(rawUrl, allowBareHost = true) ?: return null
        val uri = try { URI(pageAddr.value) } catch (_: Exception) { return null }
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (SiteBlacklistPolicy.normalizeHost(host) == null) return null
        val portPart = when {
            uri.port <= 0 -> ""
            scheme == "https" && uri.port == 443 -> ""
            scheme == "http" && uri.port == 80 -> ""
            else -> ":${uri.port}"
        }
        val path = uri.rawPath.orEmpty().ifEmpty { "/" }
        val query = uri.rawQuery?.let { "?$it" } ?: ""
        return "$scheme://$host$portPart$path$query"
    }

    companion object {
        private const val MAX_CACHED_ITEMS = 1000
        private const val MAX_THUMBNAIL_CACHE = 48
        private const val MAX_THUMBNAIL_ATTEMPTS = 400

        private fun publicThumbnailFetcher(context: Context): (String, DiscoveryCancellation) -> ImageBitmap? {
            val appContext = context.applicationContext
            return { url, cancellation -> fetchPublicThumbnail(appContext, url, cancellation) }
        }

        private fun fetchPublicThumbnail(
            context: Context,
            url: String,
            cancellation: DiscoveryCancellation,
        ): ImageBitmap? {
            val read = AndroidDiscoveryThumbnails.readPublic(context, url, cancellation)
            val frame = (read as? DiscoveryThumbnailRead.Released)?.frame as? AndroidDiscoveryThumbnailFrame
                ?: return null
            return try {
                frame.displayImage()
            } finally {
                frame.close()
            }
        }

        private fun mainThreadDispatcher(): (() -> Unit) -> Unit {
            val handler = Handler(Looper.getMainLooper())
            return { action ->
                if (Looper.myLooper() == Looper.getMainLooper()) action()
                else handler.post(action)
            }
        }
    }
}

data class Mode2ScanCheckpoint(
    val key: String,
    val entryUrl: String?,
    val siteHost: String?,
    val keyword: String,
    val crawlFriendLinks: Boolean,
    val scanRound: Int,
    val pagesScanned: Int,
    val pageBudget: Int,
    val updatedAtMillis: Long,
    val items: List<SiteVideoItem>,
    val continuation: SiteCrawlContinuationSnapshot?,
) {
    override fun toString(): String = "Mode2ScanCheckpoint([redacted])"
}

/**
 * Local durable store of Mode 2 scan checkpoints keyed by `(site, keyword)` so re-entering the same site
 * or reopening the app resumes from the previous frontier until the user clears scan records.
 */
internal class Mode2ScanCheckpointStore internal constructor(
    private val backing: StringPrefBacking,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    constructor(context: Context) : this(
        SharedPreferencesStringBacking(
            (context.applicationContext ?: context).getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        ),
    )

    private val lock = Any()
    private val entries = linkedMapOf<String, Mode2ScanCheckpoint>()

    init {
        loadFromBacking()
    }

    fun get(key: String): Mode2ScanCheckpoint? = synchronized(lock) { entries[key] }

    fun mostRecent(): Mode2ScanCheckpoint? = synchronized(lock) {
        entries.values.maxByOrNull { it.updatedAtMillis }
    }

    fun count(): Int = synchronized(lock) { entries.size }

    fun put(checkpoint: Mode2ScanCheckpoint) {
        val trimmedItems = checkpoint.items.take(MAX_ITEMS_PER_CHECKPOINT)
        val trimmedCont = checkpoint.continuation?.let { cont ->
            cont.copy(
                remainingTasks = cont.remainingTasks.take(MAX_TASKS_PER_CHECKPOINT),
                scheduledUrls = if (cont.scheduledUrls.size > MAX_SCHEDULED_URLS_PER_CHECKPOINT) {
                    cont.scheduledUrls.takeLast(MAX_SCHEDULED_URLS_PER_CHECKPOINT)
                } else cont.scheduledUrls,
            )
        }
        val normalized = checkpoint.copy(
            updatedAtMillis = checkpoint.updatedAtMillis.coerceAtLeast(nowMillis()),
            items = trimmedItems,
            continuation = trimmedCont,
        )
        synchronized(lock) {
            if (normalized.key !in entries && entries.size >= MAX_CHECKPOINTS) {
                val oldest = entries.entries.minByOrNull { it.value.updatedAtMillis }?.key
                if (oldest != null) entries.remove(oldest)
            }
            entries[normalized.key] = normalized
            persistLocked()
        }
    }

    fun remove(key: String): Boolean = synchronized(lock) {
        val removed = entries.remove(key) != null
        if (removed) persistLocked()
        removed
    }

    fun removeBlockedHosts(blockedDomains: Set<String>) {
        if (blockedDomains.isEmpty()) return
        synchronized(lock) {
            var changed = false
            val it = entries.entries.iterator()
            while (it.hasNext()) {
                val cp = it.next().value
                val hostBlocked = !cp.siteHost.isNullOrBlank() && SiteBlacklistPolicy.isBlocked(cp.siteHost, blockedDomains)
                val entryBlocked = !cp.entryUrl.isNullOrBlank() && SiteBlacklistPolicy.isBlocked(cp.entryUrl, blockedDomains)
                if (hostBlocked || entryBlocked) {
                    it.remove()
                    changed = true
                }
            }
            if (changed) persistLocked()
        }
    }

    fun clearAll() = synchronized(lock) {
        entries.clear()
        backing.writeString(KEY_CHECKPOINTS, null)
    }

    private fun loadFromBacking() {
        val raw = backing.readString(KEY_CHECKPOINTS) ?: return
        synchronized(lock) {
            entries.clear()
            val lines = raw.split('\n')
            var i = 0
            while (i < lines.size && entries.size < MAX_CHECKPOINTS) {
                val line = lines[i++]
                if (!line.startsWith("CP\t")) continue
                val parts = line.split('\t')
                if (parts.size != 12) continue
                val key = dec(parts[1]) ?: continue
                val entryUrl = dec(parts[2])
                val siteHost = dec(parts[3])
                val keyword = dec(parts[4]) ?: ""
                val crawlFriends = parts[5] == "1"
                val scanRound = parts[6].toIntOrNull()?.coerceAtLeast(1) ?: 1
                val pagesScanned = parts[7].toIntOrNull()?.coerceAtLeast(0) ?: 0
                val pageBudget = parts[8].toIntOrNull()?.coerceAtLeast(0) ?: 0
                val updatedAt = parts[9].toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                val itemCount = parts[10].toIntOrNull()?.coerceIn(0, MAX_ITEMS_PER_CHECKPOINT) ?: 0
                val hasCont = parts[11] == "1"

                val items = ArrayList<SiteVideoItem>(itemCount)
                repeat(itemCount) {
                    if (i < lines.size && lines[i].startsWith("IT\t")) {
                        decodeItem(lines[i++])?.let(items::add)
                    }
                }
                var continuation: SiteCrawlContinuationSnapshot? = null
                if (hasCont && i < lines.size && lines[i].startsWith("CN\t")) {
                    val cnParts = lines[i++].split('\t')
                    if (cnParts.size == 8) {
                        val cFriend = cnParts[1] == "1"
                        val cKeyword = dec(cnParts[2]) ?: ""
                        val cScanned = cnParts[3].toIntOrNull()?.coerceAtLeast(0) ?: 0
                        val cScheduled = decodeList(cnParts[4], MAX_SCHEDULED_URLS_PER_CHECKPOINT)
                        val cPrimary = decodeList(cnParts[5], 16)
                        val cRefused = decodeList(cnParts[6], 64)
                        val taskCount = cnParts[7].toIntOrNull()?.coerceIn(0, MAX_TASKS_PER_CHECKPOINT) ?: 0
                        val tasks = ArrayList<SiteCrawlTaskSnapshot>(taskCount)
                        repeat(taskCount) {
                            if (i < lines.size && lines[i].startsWith("TK\t")) {
                                decodeTask(lines[i++])?.let(tasks::add)
                            }
                        }
                        if (tasks.isNotEmpty()) {
                            continuation = SiteCrawlContinuationSnapshot(
                                remainingTasks = tasks,
                                scheduledUrls = cScheduled,
                                primaryOriginKeys = cPrimary,
                                crawlFriendLinks = cFriend,
                                keyword = cKeyword,
                                refusedOrigins = cRefused,
                                totalPagesScannedSoFar = cScanned,
                            )
                        }
                    }
                }
                entries[key] = Mode2ScanCheckpoint(
                    key = key,
                    entryUrl = entryUrl,
                    siteHost = siteHost,
                    keyword = keyword,
                    crawlFriendLinks = crawlFriends,
                    scanRound = scanRound,
                    pagesScanned = pagesScanned,
                    pageBudget = pageBudget,
                    updatedAtMillis = updatedAt,
                    items = items,
                    continuation = continuation,
                )
            }
        }
    }

    private fun persistLocked() {
        if (entries.isEmpty()) {
            backing.writeString(KEY_CHECKPOINTS, null)
            return
        }
        val sb = StringBuilder()
        val ordered = entries.values.sortedByDescending { it.updatedAtMillis }.take(MAX_CHECKPOINTS)
        for (cp in ordered) {
            val cont = cp.continuation
            sb.append("CP\t")
                .append(enc(cp.key)).append('\t')
                .append(enc(cp.entryUrl)).append('\t')
                .append(enc(cp.siteHost)).append('\t')
                .append(enc(cp.keyword)).append('\t')
                .append(if (cp.crawlFriendLinks) "1" else "0").append('\t')
                .append(cp.scanRound).append('\t')
                .append(cp.pagesScanned).append('\t')
                .append(cp.pageBudget).append('\t')
                .append(cp.updatedAtMillis).append('\t')
                .append(cp.items.size).append('\t')
                .append(if (cont != null) "1" else "0").append('\n')
            for (item in cp.items) {
                sb.append("IT\t")
                    .append(enc(item.id)).append('\t')
                    .append(enc(item.pageUrl)).append('\t')
                    .append(enc(item.title)).append('\t')
                    .append(enc(item.host)).append('\t')
                    .append(enc(item.originHost)).append('\t')
                    .append(enc(item.thumbnailUrl)).append('\t')
                    .append(item.durationMs?.toString() ?: "~").append('\t')
                    .append(enc(item.description)).append('\t')
                    .append(if (item.verified) "1" else "0").append('\t')
                    .append(if (item.fromFriendLink) "1" else "0").append('\t')
                    .append(if (item.keywordMatched) "1" else "0").append('\t')
                    .append(item.relevanceScore).append('\n')
            }
            if (cont != null) {
                sb.append("CN\t")
                    .append(if (cont.crawlFriendLinks) "1" else "0").append('\t')
                    .append(enc(cont.keyword)).append('\t')
                    .append(cont.totalPagesScannedSoFar).append('\t')
                    .append(encodeList(cont.scheduledUrls)).append('\t')
                    .append(encodeList(cont.primaryOriginKeys)).append('\t')
                    .append(encodeList(cont.refusedOrigins)).append('\t')
                    .append(cont.remainingTasks.size).append('\n')
                for (task in cont.remainingTasks) {
                    sb.append("TK\t")
                        .append(enc(task.url)).append('\t')
                        .append(enc(task.kind)).append('\t')
                        .append(enc(task.originKey)).append('\t')
                        .append(task.priority).append('\t')
                        .append(task.sequence).append('\t')
                        .append(if (task.fromFriendLink) "1" else "0").append('\t')
                        .append(enc(task.originHost)).append('\t')
                        .append(enc(task.anchorHint)).append('\t')
                        .append(enc(task.thumbnailHint)).append('\n')
                }
            }
        }
        backing.writeString(KEY_CHECKPOINTS, sb.toString())
    }

    private fun decodeItem(line: String): SiteVideoItem? {
        val parts = line.split('\t')
        if (parts.size != 13) return null
        val id = dec(parts[1]) ?: return null
        val pageUrl = dec(parts[2]) ?: return null
        val title = dec(parts[3])
        val host = dec(parts[4]) ?: return null
        val originHost = dec(parts[5]) ?: return null
        val thumbnailUrl = dec(parts[6])
        val durationMs = if (parts[7] == "~") null else parts[7].toLongOrNull()
        val description = dec(parts[8])
        val verified = parts[9] == "1"
        val fromFriend = parts[10] == "1"
        val kwMatched = parts[11] == "1"
        val relevance = parts[12].toIntOrNull() ?: 0
        return SiteVideoItem(
            id = id,
            pageUrl = pageUrl,
            title = title,
            host = host,
            originHost = originHost,
            thumbnailUrl = thumbnailUrl,
            durationMs = durationMs,
            description = description,
            verified = verified,
            fromFriendLink = fromFriend,
            keywordMatched = kwMatched,
            relevanceScore = relevance,
        )
    }

    private fun decodeTask(line: String): SiteCrawlTaskSnapshot? {
        val parts = line.split('\t')
        if (parts.size != 10) return null
        val url = dec(parts[1]) ?: return null
        val kind = dec(parts[2]) ?: return null
        val originKey = dec(parts[3]) ?: return null
        val priority = parts[4].toIntOrNull() ?: return null
        val sequence = parts[5].toLongOrNull() ?: return null
        val fromFriend = parts[6] == "1"
        val originHost = dec(parts[7]) ?: return null
        val anchorHint = dec(parts[8])
        val thumbnailHint = dec(parts[9])
        return SiteCrawlTaskSnapshot(
            url = url,
            kind = kind,
            originKey = originKey,
            priority = priority,
            sequence = sequence,
            fromFriendLink = fromFriend,
            originHost = originHost,
            anchorHint = anchorHint,
            thumbnailHint = thumbnailHint,
        )
    }

    private fun encodeList(values: List<String>): String =
        if (values.isEmpty()) "~" else values.joinToString(",") { enc(it) }

    private fun decodeList(raw: String, maxItems: Int): List<String> {
        if (raw == "~" || raw.isEmpty()) return emptyList()
        return raw.split(',').asSequence().mapNotNull(::dec).take(maxItems).toList()
    }

    private fun enc(value: String?): String =
        if (value == null) "~" else "=" + URLEncoder.encode(value, "UTF-8")

    private fun dec(token: String?): String? {
        if (token == null || token == "~") return null
        val payload = if (token.startsWith("=")) token.substring(1) else token
        return try { URLDecoder.decode(payload, "UTF-8") } catch (_: Exception) { null }
    }

    companion object {
        private const val PREFS_NAME = "esv_mode2_scan_checkpoints_v1"
        private const val KEY_CHECKPOINTS = "checkpoints"
        private const val MAX_CHECKPOINTS = 24
        private const val MAX_ITEMS_PER_CHECKPOINT = 300
        private const val MAX_TASKS_PER_CHECKPOINT = 512
        private const val MAX_SCHEDULED_URLS_PER_CHECKPOINT = 2000

        internal fun inMemoryForTest(nowMillis: () -> Long = System::currentTimeMillis): Mode2ScanCheckpointStore =
            Mode2ScanCheckpointStore(InMemoryStringBacking(), nowMillis)
    }
}
