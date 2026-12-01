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
import com.easysavevideo.verification.local.OpenWebSmallSiteExplorer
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
    private val openWebExplorer: OpenWebSmallSiteExplorer = OpenWebSmallSiteExplorer.disabledForOfflineTest(),
    private val ownsOpenWebExplorer: Boolean = false,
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
        openWebExplorer = OpenWebSmallSiteExplorer(allowLoopbackForDebug = BuildConfig.DEBUG),
        ownsOpenWebExplorer = true,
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
    private var isOpenWebSearch = false
    private var directWebContinuation: SiteCrawlContinuation? = null
    private var deferredFriendContinuation: SiteCrawlContinuation? = null
    private var openWebSeedWave: Int = 0
    private var openWebBlacklistDirty: Boolean = false
    private var openWebRefillExhausted: Boolean = false
    private val openWebVisitedRootDomains = LinkedHashSet<String>()
    @Volatile var searxngSearchUrls: () -> List<String> = { emptyList() }
    @Volatile var incognitoMode: Boolean = false
    @Volatile private var downloadedPageUrls: Set<String> = emptySet()
    private val cachedItems = linkedMapOf<String, SiteVideoItem>()
    private val displayedItems = linkedMapOf<String, SiteVideoItem>()
    private var currentStateSnapshot = buildInitialState()
    private val blacklistSubscription = blacklistStore.addListener { onBlacklistUpdated() }

    private fun buildInitialState(): Mode2SiteState = Mode2SiteState(
        statusMessageKey = Mode2StatusKind.IDLE,
        savedCheckpointCount = checkpointStore.count(),
    )

    var state by mutableStateOf(currentStateSnapshot)
        private set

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
            val remaining = when {
                isOpenWebSearch -> sortOpenWebItems(displayedItems.values)
                currentStateSnapshot.activeKeyword.isNotBlank() -> sortKeywordItems(displayedItems.values)
                else -> sortCrawlItems(displayedItems.values)
            }
            val updated = currentStateSnapshot.copy(items = remaining)
            currentStateSnapshot = updated.copy(pageIndex = updated.clampedPageIndex)
            next = currentStateSnapshot
        }
        publishState(next)
    }

    fun setCrawlFriendLinks(enabled: Boolean) {
        var autoStartFriends = false
        val next = synchronized(lock) {
            if (closed || currentStateSnapshot.crawlFriendLinks == enabled) return
            val activeCont = if (isOpenWebSearch) {
                when (currentStateSnapshot.contentFilter) {
                    Mode2ContentFilter.DIRECT_SITE -> directWebContinuation
                    Mode2ContentFilter.FRIEND_LINKS -> if (enabled) deferredFriendContinuation else null
                }
            } else {
                lastContinuation
            }
            val allowCont = !currentStateSnapshot.searching && (
                if (isOpenWebSearch) canContinueOpenWebLocked(currentStateSnapshot.contentFilter, enabled)
                else activeCont != null
                )
            currentStateSnapshot = currentStateSnapshot.copy(
                crawlFriendLinks = enabled,
                canContinueScan = if (currentStateSnapshot.searching) false else allowCont,
                remainingQueueCount = if (allowCont) (activeCont?.remainingQueueCount ?: 0) else 0,
            )
            if (enabled && isOpenWebSearch &&
                !currentStateSnapshot.searching &&
                currentStateSnapshot.friendLinkCount < currentStateSnapshot.pageSize.coerceAtLeast(1) &&
                deferredFriendContinuation != null
            ) {
                autoStartFriends = true
            }
            currentStateSnapshot
        }
        publishState(next)
        if (autoStartFriends) {
            startDeferredFriendLinksScan()
        }
    }

    fun setContentFilter(filter: Mode2ContentFilter) {
        var autoStartFriends = false
        val next = synchronized(lock) {
            if (closed || currentStateSnapshot.contentFilter == filter) return
            if (isOpenWebSearch &&
                filter == Mode2ContentFilter.FRIEND_LINKS &&
                currentStateSnapshot.crawlFriendLinks &&
                !currentStateSnapshot.searching &&
                currentStateSnapshot.friendLinkCount == 0 &&
                deferredFriendContinuation != null
            ) {
                autoStartFriends = true
            }
            val activeCont = if (isOpenWebSearch) {
                when (filter) {
                    Mode2ContentFilter.DIRECT_SITE -> directWebContinuation
                    Mode2ContentFilter.FRIEND_LINKS -> if (currentStateSnapshot.crawlFriendLinks) deferredFriendContinuation else null
                }
            } else {
                lastContinuation
            }
            val allowCont = !currentStateSnapshot.searching && !autoStartFriends && (
                if (isOpenWebSearch) canContinueOpenWebLocked(filter, currentStateSnapshot.crawlFriendLinks)
                else activeCont != null
                )
            currentStateSnapshot = currentStateSnapshot.copy(
                contentFilter = filter,
                pageIndex = 0,
                canContinueScan = if (currentStateSnapshot.searching) false else allowCont,
                remainingQueueCount = if (allowCont) (activeCont?.remainingQueueCount ?: 0) else 0,
            )
            currentStateSnapshot
        }
        publishState(next)
        if (autoStartFriends) {
            startDeferredFriendLinksScan()
        }
    }

    fun startSiteCrawl(rawUrl: String, resumeFromCheckpoint: Boolean = true): Boolean {
        val entryUrl = normalizeEntryUrl(rawUrl)
        if (entryUrl == null) {
            val next = synchronized(lock) {
                if (closed) return false
                cancelActiveLocked()
                resetOpenWebStateLocked()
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

        val normalizedHost = SiteBlacklistPolicy.normalizeHost(entryUrl)
        val cpKey = buildCheckpointKey(entryUrl, "")
        val incognito = incognitoMode
        if (!incognito && !resumeFromCheckpoint) {
            checkpointStore.remove(cpKey)
        }
        val savedCheckpoint = if (!incognito && resumeFromCheckpoint) checkpointStore.get(cpKey) else null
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
            resetOpenWebStateLocked()
            lastContinuation = null
            lastCrawledRootUrl = normalizeSiteRootOrNull(entryUrl) ?: entryUrl
            currentEntryUrl = entryUrl
            crawlFriends = currentStateSnapshot.crawlFriendLinks
            budgetNow = crawlBudget
            val finalDownloaded = downloadedPageUrls
            val restoredItems = savedCheckpoint?.items.orEmpty().filterNot {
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
                savedCheckpointCount = checkpointStore.count(),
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
                if (!DownloadedPageUrlNormalizer.matches(item.pageUrl, downloadedPageUrls)) {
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
            var summary = if (resumeCont != null) {
                crawler.continueCrawl(
                    continuation = resumeCont,
                    blockedDomains = { emptySet() },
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
                    blockedDomains = { emptySet() },
                    budget = budgetNow,
                    excludedPageUrls = { downloadedPageUrls },
                    cancelled = { cancelFlag.get() || closed },
                    onProgress = onProgressCb,
                    onItemFound = onItemCb,
                )
            }
            var extraZeroSlices = 0
            while (!closed && !cancelFlag.get() &&
                synchronized(lock) { displayedItems.isEmpty() } &&
                summary.items.isEmpty() &&
                summary.hasMorePages &&
                summary.continuation != null &&
                extraZeroSlices < 3
            ) {
                extraZeroSlices++
                summary = crawler.continueCrawl(
                    continuation = checkNotNull(summary.continuation),
                    blockedDomains = { emptySet() },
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
        val routeOpenWebFriends: Boolean
        val routeOpenWebDirect: Boolean
        synchronized(lock) {
            if (closed || currentStateSnapshot.searching) return false
            routeOpenWebFriends = isOpenWebSearch && currentStateSnapshot.contentFilter == Mode2ContentFilter.FRIEND_LINKS
            routeOpenWebDirect = isOpenWebSearch && currentStateSnapshot.contentFilter == Mode2ContentFilter.DIRECT_SITE
        }
        if (routeOpenWebFriends) return startDeferredFriendLinksScan()
        if (routeOpenWebDirect) return continueOpenWebDirectScan()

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
                blockedDomains = { emptySet() },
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
                    if (DownloadedPageUrlNormalizer.matches(item.pageUrl, downloadedPageUrls)) {
                        return@continueCrawl
                    }
                    val updatedState = synchronized(lock) {
                        if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                        putCachedItemLocked(item)
                        if (isKeyword && !QueryRelevanceMatcher.titleContainsQuery(item.title, initialSnapshot.activeKeyword)) {
                            return@synchronized null
                        }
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

    fun searchKeyword(keyword: String, rawUrl: String, resumeFromCheckpoint: Boolean = true): Boolean {
        val trimmed = keyword.trim()
        val terms = if (trimmed.length in 1..512 && trimmed.none { it.isISOControl() }) {
            QueryRelevanceMatcher.parseQueryTerms(trimmed)
        } else null
        if (terms == null) {
            val next = synchronized(lock) {
                if (closed) return false
                cancelActiveLocked()
                resetOpenWebStateLocked()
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
            return startOpenWebKeywordSearch(trimmed, terms, resumeFromCheckpoint)
        }

        val entryUrl = normalizeEntryUrl(rawUrl)
        if (entryUrl == null) {
            val next = synchronized(lock) {
                if (closed) return false
                cancelActiveLocked()
                resetOpenWebStateLocked()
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

        val normalizedHost = SiteBlacklistPolicy.normalizeHost(entryUrl)
        val targetRoot = normalizeSiteRootOrNull(entryUrl) ?: entryUrl
        val cpKey = buildCheckpointKey(entryUrl, terms.normQuery)
        val incognito = incognitoMode
        if (!incognito && !resumeFromCheckpoint) {
            checkpointStore.remove(cpKey)
        }
        val savedCheckpoint = if (!incognito && resumeFromCheckpoint) checkpointStore.get(cpKey) else null

        val gen: Long
        val cancelFlag: AtomicBoolean
        val crawlFriends: Boolean
        val budgetNow: SiteCrawlBudget
        val resumeCont: SiteCrawlContinuation?
        synchronized(lock) {
            if (closed) return false
            cancelActiveLocked()
            resetOpenWebStateLocked()
            lastContinuation = null
            currentEntryUrl = entryUrl
            lastCrawledRootUrl = targetRoot
            scrubDownloadedLocked(downloadedPageUrls)
            val cacheMatches = matchCachedItemsLocked(terms, downloadedPageUrls, targetOriginHost = normalizedHost)
            displayedItems.clear()
            cacheMatches.forEach { displayedItems[it.id] = it }
            budgetNow = crawlBudget

            crawlFriends = currentStateSnapshot.crawlFriendLinks
            val savedItems = savedCheckpoint?.items.orEmpty().map { it.copy(keywordMatched = true) }.filterNot {
                DownloadedPageUrlNormalizer.matches(it.pageUrl, downloadedPageUrls) ||
                    !QueryRelevanceMatcher.titleContainsQuery(it.title, trimmed)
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
                savedCheckpointCount = checkpointStore.count(),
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
                    if (!DownloadedPageUrlNormalizer.matches(item.pageUrl, downloadedPageUrls)) {
                        val updatedState = synchronized(lock) {
                            if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                            putCachedItemLocked(item)
                            if (!QueryRelevanceMatcher.titleContainsQuery(item.title, trimmed)) {
                                return@synchronized null
                            }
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
                var summary = if (resumeCont != null) {
                    crawler.continueCrawl(
                        continuation = resumeCont,
                        blockedDomains = { emptySet() },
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
                        blockedDomains = { emptySet() },
                        keyword = trimmed,
                        budget = budgetNow,
                        excludedPageUrls = { downloadedPageUrls },
                        cancelled = { cancelFlag.get() || closed },
                        onProgress = onProgressCb,
                        onItemFound = onItemCb,
                    )
                }
                var extraZeroKeywordSlices = 0
                while (!closed && !cancelFlag.get() &&
                    synchronized(lock) { displayedItems.isEmpty() } &&
                    summary.items.none { QueryRelevanceMatcher.titleContainsQuery(it.title, trimmed) } &&
                    summary.hasMorePages &&
                    summary.continuation != null &&
                    extraZeroKeywordSlices < 4
                ) {
                    extraZeroKeywordSlices++
                    summary = crawler.continueCrawl(
                        continuation = checkNotNull(summary.continuation),
                        blockedDomains = { emptySet() },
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
            resetOpenWebStateLocked()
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

    fun hasSavedCheckpointFor(rawUrl: String, keyword: String = ""): Boolean {
        if (closed) return false
        if (rawUrl.trim().isEmpty()) {
            return keyword.isNotBlank() && checkpointStore.get(buildCheckpointKey(null, keyword)) != null
        }
        val entryUrl = normalizeEntryUrl(rawUrl) ?: return false
        if (checkpointStore.get(buildCheckpointKey(entryUrl, keyword)) != null) return true
        return keyword.isNotBlank() && checkpointStore.get(buildCheckpointKey(entryUrl, "")) != null
    }

    fun clearCurrentScanRecord(rawUrl: String? = null, keyword: String = ""): Boolean {
        clearThumbnails()
        val next = synchronized(lock) {
            if (closed) return false
            cancelActiveLocked()
            val normalizedInputUrl = rawUrl?.let(::normalizeEntryUrl)
            val inputHost = normalizedInputUrl?.let { SiteBlacklistPolicy.normalizeHost(it) }
            val keysToRemove = linkedSetOf<String>()
            currentStateSnapshot.currentCheckpointKey?.let(keysToRemove::add)
            if (normalizedInputUrl != null) {
                val inputKey = buildCheckpointKey(normalizedInputUrl, keyword)
                if (currentStateSnapshot.currentCheckpointKey == null ||
                    inputKey == currentStateSnapshot.currentCheckpointKey ||
                    keyword.isBlank()
                ) {
                    keysToRemove += inputKey
                }
            } else if (rawUrl.isNullOrBlank() && keyword.isNotBlank()) {
                keysToRemove += buildCheckpointKey(null, keyword)
            }
            var removed = false
            for (key in keysToRemove) {
                if (checkpointStore.remove(key)) removed = true
            }
            if (!removed && currentStateSnapshot.currentCheckpointKey == null &&
                normalizedInputUrl != null && keyword.isNotBlank()
            ) {
                if (checkpointStore.remove(buildCheckpointKey(normalizedInputUrl, ""))) {
                    removed = true
                }
            }
            val hadProgress = removed || currentStateSnapshot.hasCurrentCheckpoint || currentStateSnapshot.pagesScanned > 0
            val targetHost = if (isOpenWebSearch) null else (currentStateSnapshot.activeSiteHost ?: inputHost)
            resetOpenWebStateLocked()
            lastContinuation = null
            currentEntryUrl = null
            lastCrawledRootUrl = null
            displayedItems.clear()
            if (targetHost != null) {
                cachedItems.entries.removeAll { (_, item) ->
                    SiteBlacklistPolicy.normalizeHost(item.originHost).equals(targetHost, ignoreCase = true) ||
                        SiteBlacklistPolicy.normalizeHost(item.host).equals(targetHost, ignoreCase = true)
                }
            } else {
                cachedItems.clear()
            }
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
            resetOpenWebStateLocked()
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

    private fun startOpenWebKeywordSearch(
        trimmedKeyword: String,
        terms: com.easysavevideo.discovery.QueryTerms,
        resumeFromCheckpoint: Boolean,
    ): Boolean {
        val cpKey = buildCheckpointKey(null, terms.normQuery)
        val incognito = incognitoMode
        if (!incognito && !resumeFromCheckpoint) {
            checkpointStore.remove(cpKey)
        }
        val savedCheckpoint = if (!incognito && resumeFromCheckpoint) checkpointStore.get(cpKey) else null
        clearThumbnails()

        val gen: Long
        val cancelFlag: AtomicBoolean
        val crawlFriends: Boolean
        val budgetNow: SiteCrawlBudget
        val targetPageSize: Int
        val restoredDirectCountBeforeSearch: Int
        val resumeDirectCont: SiteCrawlContinuation?
        val resumeFriendCont: SiteCrawlContinuation?
        val hadSavedCheckpoint: Boolean
        val initialSnapshot: Mode2SiteState
        synchronized(lock) {
            if (closed) return false
            cancelActiveLocked()
            lastContinuation = null
            currentEntryUrl = null
            lastCrawledRootUrl = null
            isOpenWebSearch = true
            directWebContinuation = null
            deferredFriendContinuation = null
            openWebSeedWave = 0
            openWebBlacklistDirty = false
            openWebRefillExhausted = false
            openWebVisitedRootDomains.clear()
            scrubDownloadedLocked(downloadedPageUrls)
            displayedItems.clear()
            budgetNow = crawlBudget
            crawlFriends = currentStateSnapshot.crawlFriendLinks
            targetPageSize = currentStateSnapshot.pageSize.coerceAtLeast(1)
            hadSavedCheckpoint = savedCheckpoint != null
            val currentBlocked = blacklistStore.blockedDomains

            val rawSavedItems = savedCheckpoint?.items.orEmpty().filterNot { item ->
                blacklistStore.isBlockedUrl(item.pageUrl) ||
                    blacklistStore.isBlockedUrl(item.host) ||
                    DownloadedPageUrlNormalizer.matches(item.pageUrl, downloadedPageUrls) ||
                    crawler.isOpenWebNoiseUrlOrTitle(item.pageUrl, item.title, verifiedVideoPage = !item.fromFriendLink && item.verified) ||
                    (!item.fromFriendLink && !QueryRelevanceMatcher.titleContainsQuery(item.title, trimmedKeyword))
            }
            // Do not carry over friend-only items or continuations from a stale checkpoint that had zero direct keyword hits.
            val usableSavedCheckpoint = rawSavedItems.any { !it.fromFriendLink } || savedCheckpoint?.continuation != null
            val savedItems = if (usableSavedCheckpoint) rawSavedItems else emptyList()
            savedItems.forEach {
                putCachedItemLocked(it)
                displayedItems[it.id] = it
            }
            recordVisitedOpenWebDomainsLocked(savedItems.map { it.host })
            val parsedDirectCont = if (usableSavedCheckpoint) {
                savedCheckpoint?.continuation?.let {
                    SiteCrawlContinuation.fromSnapshot(it, overrideCrawlFriendLinks = crawlFriends)?.withoutBlocked(currentBlocked)
                }
            } else null
            val parsedFriendCont = if (usableSavedCheckpoint) {
                savedCheckpoint?.friendContinuation?.let {
                    SiteCrawlContinuation.fromSnapshot(it, overrideCrawlFriendLinks = true)?.withoutBlocked(currentBlocked)
                }
            } else null
            val restoredDirectCount = displayedItems.values.count { !it.fromFriendLink }
            val restoredFriendCount = displayedItems.values.count { it.fromFriendLink }
            restoredDirectCountBeforeSearch = restoredDirectCount
            val friendPageAlreadySatisfied = !crawlFriends || restoredFriendCount >= targetPageSize

            if (savedCheckpoint != null && parsedDirectCont == null && restoredDirectCount >= targetPageSize && friendPageAlreadySatisfied) {
                directWebContinuation = null
                deferredFriendContinuation = parsedFriendCont
                openWebSeedWave = 1
                val sorted = sortOpenWebItems(displayedItems.values)
                val activeCont = when (currentStateSnapshot.contentFilter) {
                    Mode2ContentFilter.DIRECT_SITE -> null
                    Mode2ContentFilter.FRIEND_LINKS -> if (crawlFriends) parsedFriendCont else null
                }
                currentStateSnapshot = currentStateSnapshot.copy(
                    searching = false,
                    pagesScanned = savedCheckpoint.pagesScanned,
                    pageBudget = maxOf(savedCheckpoint.pageBudget, savedCheckpoint.pagesScanned),
                    activeSiteHost = null,
                    activeKeyword = trimmedKeyword,
                    items = sorted,
                    statusMessageKey = Mode2StatusKind.COMPLETED,
                    errorHost = null,
                    pageIndex = 0,
                    canContinueScan = canContinueOpenWebLocked(currentStateSnapshot.contentFilter, crawlFriends),
                    scanRound = savedCheckpoint.scanRound.coerceAtLeast(1),
                    remainingQueueCount = activeCont?.remainingQueueCount ?: 0,
                    currentCheckpointKey = cpKey,
                    hasCurrentCheckpoint = true,
                    savedCheckpointCount = checkpointStore.count(),
                    restoredEntryUrl = null,
                    challengeUrl = null,
                    challengeHost = null,
                )
                publishState(currentStateSnapshot)
                return true
            }

            resumeDirectCont = parsedDirectCont
            resumeFriendCont = parsedFriendCont
            gen = ++generation
            cancelFlag = AtomicBoolean(false)
            currentCancelFlag = cancelFlag
            val baseScanned = if (savedCheckpoint != null && (resumeDirectCont != null || resumeFriendCont != null)) {
                savedCheckpoint.pagesScanned
            } else {
                0
            }
            val nextRound = if (savedCheckpoint != null && (resumeDirectCont != null || resumeFriendCont != null)) {
                savedCheckpoint.scanRound.coerceAtLeast(1) + 1
            } else {
                1
            }
            val preItems = sortOpenWebItems(displayedItems.values)
            initialSnapshot = currentStateSnapshot.copy(
                contentFilter = Mode2ContentFilter.DIRECT_SITE,
                searching = true,
                pagesScanned = baseScanned,
                pageBudget = baseScanned + budgetNow.effectiveMaxPages,
                activeSiteHost = null,
                activeKeyword = trimmedKeyword,
                items = preItems,
                statusMessageKey = Mode2StatusKind.SEARCHING_SITE,
                errorHost = null,
                pageIndex = 0,
                canContinueScan = false,
                scanRound = nextRound,
                remainingQueueCount = 0,
                currentCheckpointKey = cpKey,
                hasCurrentCheckpoint = hadSavedCheckpoint,
                savedCheckpointCount = checkpointStore.count(),
                restoredEntryUrl = null,
                challengeUrl = null,
                challengeHost = null,
            )
            currentStateSnapshot = initialSnapshot
        }
        publishState(initialSnapshot)

        submitTask {
            val onDirectItemCb: (CrawledSiteVideo) -> Unit = { rawItem ->
                val item = rawItem.toSiteVideoItem().copy(fromFriendLink = false, keywordMatched = true)
                if (!blacklistStore.isBlockedUrl(item.pageUrl) &&
                    !blacklistStore.isBlockedUrl(item.host) &&
                    !DownloadedPageUrlNormalizer.matches(item.pageUrl, downloadedPageUrls) &&
                    !crawler.isOpenWebNoiseUrlOrTitle(item.pageUrl, item.title, verifiedVideoPage = item.verified) &&
                    QueryRelevanceMatcher.titleContainsQuery(item.title, trimmedKeyword)
                ) {
                    val updatedState = synchronized(lock) {
                        if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                        putCachedItemLocked(item)
                        displayedItems[item.id] = item
                        val updated = currentStateSnapshot.copy(items = sortOpenWebItems(displayedItems.values))
                        currentStateSnapshot = updated.copy(pageIndex = updated.clampedPageIndex)
                        currentStateSnapshot
                    }
                    if (updatedState != null) publishState(updatedState)
                }
            }

            val directGoal = (targetPageSize - restoredDirectCountBeforeSearch).coerceAtLeast(1)
            val directResult = if (hadSavedCheckpoint &&
                restoredDirectCountBeforeSearch >= targetPageSize &&
                resumeDirectCont == null &&
                resumeFriendCont != null &&
                resumeFriendCont.remainingQueueCount >= targetPageSize
            ) {
                synchronized(lock) { if (openWebSeedWave == 0) openWebSeedWave = 1 }
                com.easysavevideo.verification.local.OpenWebSmallSiteSearchResult(
                    summary = com.easysavevideo.verification.local.SiteCrawlSummary(
                        outcome = SiteCrawlOutcome.COMPLETED,
                        pagesScanned = initialSnapshot.pagesScanned,
                        pageBudget = initialSnapshot.pageBudget,
                        items = emptyList(),
                    ),
                    deferredFriendContinuation = resumeFriendCont,
                )
            } else {
                fulfillOpenWebDirectGoal(
                    gen = gen,
                    cancelFlag = cancelFlag,
                    keyword = trimmedKeyword,
                    crawlFriends = crawlFriends,
                    budgetSlice = budgetNow,
                    initialDirectCont = resumeDirectCont,
                    initialFriendCont = resumeFriendCont,
                    baseScannedBefore = initialSnapshot.pagesScanned,
                    targetNewDirectItems = directGoal,
                    startFromBlacklistReset = false,
                    onDirectItemCb = onDirectItemCb,
                )
            }

            var finalSummary = directResult.summary
            var nextDirectContAfterStage2 = directResult.summary.continuation
            var nextFriendCont = directResult.deferredFriendContinuation
            var bufferedFriendPageItems: List<CrawledSiteVideo> = emptyList()

            // Stage 2: When crawlFriendLinks is enabled, crawl all internal video pages of keyword-related websites
            // without keyword matching, filter strictly, and keep discovering/crawling across waves until a full page (pageSize) is ready.
            val stage2Spec = synchronized(lock) {
                if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                directResult.summary.items.forEach { rawDirect ->
                    val mapped = rawDirect.toSiteVideoItem().copy(fromFriendLink = false, keywordMatched = true)
                    if (!blacklistStore.isBlockedUrl(mapped.pageUrl) &&
                        !blacklistStore.isBlockedUrl(mapped.host) &&
                        !DownloadedPageUrlNormalizer.matches(mapped.pageUrl, downloadedPageUrls) &&
                        !crawler.isOpenWebNoiseUrlOrTitle(mapped.pageUrl, mapped.title, verifiedVideoPage = mapped.verified) &&
                        QueryRelevanceMatcher.titleContainsQuery(mapped.title, trimmedKeyword)
                    ) {
                        putCachedItemLocked(mapped)
                        displayedItems[mapped.id] = mapped
                    }
                }
                val wantFriends = currentStateSnapshot.crawlFriendLinks
                val desiredPage = currentStateSnapshot.pageSize.coerceAtLeast(1)
                val existingFriends = displayedItems.values.count { it.fromFriendLink }
                val needed = (desiredPage - existingFriends).coerceAtLeast(0)
                if (!wantFriends || needed <= 0 || (nextFriendCont == null && openWebRefillExhausted)) {
                    return@synchronized null
                }
                val knownUrls = displayedItems.values.mapNotNullTo(LinkedHashSet()) {
                    DownloadedPageUrlNormalizer.normalize(it.pageUrl)
                }
                val knownSeries = displayedItems.values.mapTo(HashSet()) {
                    crawler.computeSeriesGroupingKey(it.host, it.pageUrl, it.title)
                }
                currentStateSnapshot = currentStateSnapshot.copy(
                    items = sortOpenWebItems(displayedItems.values),
                    statusMessageKey = Mode2StatusKind.CRAWLING_SITE,
                    pagesScanned = directResult.summary.pagesScanned,
                    pageBudget = directResult.summary.pagesScanned + maxOf(48, needed * 3),
                )
                Triple(needed, knownUrls, knownSeries) to currentStateSnapshot
            }

            if (stage2Spec != null) {
                publishState(stage2Spec.second)
                val (neededCount, knownUrls, knownSeries) = stage2Spec.first
                val stage2Collected = ArrayList<CrawledSiteVideo>(neededCount)
                val stage2KnownUrls = LinkedHashSet(knownUrls)
                val stage2KnownSeries = HashSet(knownSeries)
                val stage2AttemptedSeeds = LinkedHashSet<String>()
                var stage2DeltaScanned = 0
                var stage2EmptyWaves = 0
                val baseAfterStage1 = directResult.summary.pagesScanned
                val maxFriendScanPages = maxOf(120, neededCount * 6)
                val stage2DeadlineNano = System.nanoTime() + 35_000_000_000L

                while (!cancelFlag.get() && !closed &&
                    stage2Collected.size < neededCount &&
                    System.nanoTime() < stage2DeadlineNano
                ) {
                    val activeFriendCont = nextFriendCont
                    if (activeFriendCont != null) {
                        val stillNeeded = (neededCount - stage2Collected.size).coerceAtLeast(1)
                        val startFriendScanned = activeFriendCont.totalPagesScannedSoFar.coerceAtLeast(0)
                        val curBase = baseAfterStage1 + stage2DeltaScanned
                        val friendSummary = crawler.crawlOpenWebRelatedVideosPage(
                            continuation = activeFriendCont,
                            targetItemCount = stillNeeded,
                            maxPagesToScan = maxFriendScanPages,
                            roundTimeoutMs = 25_000L,
                            blockedDomains = blacklistStore::blockedDomains,
                            excludedPageUrls = { downloadedPageUrls + stage2KnownUrls },
                            existingSeriesKeys = stage2KnownSeries,
                            cancelled = { cancelFlag.get() || closed },
                            onProgress = { progress ->
                                val delta = (progress.pagesScanned - startFriendScanned).coerceAtLeast(0)
                                val pState = synchronized(lock) {
                                    if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                                    currentStateSnapshot = currentStateSnapshot.copy(
                                        pagesScanned = curBase + delta,
                                        pageBudget = maxOf(curBase + delta, curBase + maxFriendScanPages),
                                        activeSiteHost = progress.activeHost ?: currentStateSnapshot.activeSiteHost,
                                    )
                                    currentStateSnapshot
                                }
                                if (pState != null) publishState(pState)
                            },
                        )
                        val delta = (friendSummary.pagesScanned - startFriendScanned).coerceAtLeast(0)
                        stage2DeltaScanned += delta
                        friendSummary.items.forEach { fi ->
                            stage2Collected += fi
                            DownloadedPageUrlNormalizer.normalize(fi.pageUrl)?.let(stage2KnownUrls::add)
                            stage2KnownSeries += crawler.computeSeriesGroupingKey(fi.host, fi.pageUrl, fi.title)
                        }
                        nextFriendCont = if (friendSummary.hasMorePages && delta > 0) friendSummary.continuation else null
                        if (stage2Collected.size >= neededCount || nextFriendCont != null) {
                            if (stage2Collected.size >= neededCount) break
                            continue
                        }
                    }

                    // Friend queue exhausted before filling a full page -> discover more related video sites from next SERP wave!
                    val wavePair = synchronized(lock) {
                        if (closed || gen != generation || openWebRefillExhausted ||
                            openWebSeedWave >= MAX_OPEN_WEB_SEED_WAVES || stage2EmptyWaves >= 2
                        ) {
                            null
                        } else {
                            openWebSeedWave to LinkedHashSet(openWebVisitedRootDomains)
                        }
                    } ?: break
                    val configuredSearxng = runCatching { searxngSearchUrls() }.getOrDefault(emptyList())
                    val moreSeeds = openWebExplorer.collectSeeds(
                        keyword = trimmedKeyword,
                        blockedDomains = blacklistStore::blockedDomains,
                        excludedPageUrls = { downloadedPageUrls + stage2KnownUrls + stage2AttemptedSeeds },
                        searxngSearchUrls = configuredSearxng,
                        serpWaveOffset = wavePair.first,
                        preferredNewSiteExclusions = wavePair.second,
                        cancelled = { cancelFlag.get() || closed },
                    )
                    synchronized(lock) {
                        openWebSeedWave = (wavePair.first + 1).coerceAtMost(MAX_OPEN_WEB_SEED_WAVES)
                        recordVisitedOpenWebDomainsLocked(moreSeeds.map { it.url })
                    }
                    if (moreSeeds.isEmpty()) {
                        stage2EmptyWaves++
                        continue
                    }
                    stage2EmptyWaves = 0
                    moreSeeds.forEach { s -> stage2AttemptedSeeds += (DownloadedPageUrlNormalizer.normalize(s.url) ?: s.url) }
                    val curBase = baseAfterStage1 + stage2DeltaScanned
                    val extraCrawl = crawler.crawlOpenWebSmallSites(
                        seeds = moreSeeds,
                        keyword = trimmedKeyword,
                        crawlFriendLinks = true,
                        blockedDomains = blacklistStore::blockedDomains,
                        budget = budgetNow,
                        excludedPageUrls = { downloadedPageUrls + stage2KnownUrls },
                        cancelled = { cancelFlag.get() || closed },
                        onProgress = { progress ->
                            val pState = synchronized(lock) {
                                if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                                currentStateSnapshot = currentStateSnapshot.copy(
                                    pagesScanned = curBase + progress.pagesScanned,
                                    pageBudget = maxOf(curBase + progress.pagesScanned, curBase + progress.pageBudget),
                                    activeSiteHost = progress.activeHost ?: currentStateSnapshot.activeSiteHost,
                                )
                                currentStateSnapshot
                            }
                            if (pState != null) publishState(pState)
                        },
                        onItemFound = onDirectItemCb,
                    )
                    stage2DeltaScanned += extraCrawl.summary.pagesScanned
                    extraCrawl.summary.items.forEach { di ->
                        DownloadedPageUrlNormalizer.normalize(di.pageUrl)?.let(stage2KnownUrls::add)
                    }
                    if (extraCrawl.summary.continuation != null) {
                        nextDirectContAfterStage2 = SiteCrawlContinuation.mergeFriendContinuations(
                            nextDirectContAfterStage2,
                            extraCrawl.summary.continuation,
                        ) ?: extraCrawl.summary.continuation
                    }
                    nextFriendCont = extraCrawl.deferredFriendContinuation
                }

                finalSummary = directResult.summary.copy(
                    pagesScanned = baseAfterStage1 + stage2DeltaScanned,
                    pageBudget = maxOf(baseAfterStage1 + stage2DeltaScanned, directResult.summary.pageBudget),
                )
                if (!cancelFlag.get() || stage2Collected.size >= neededCount) {
                    bufferedFriendPageItems = stage2Collected
                }
            }

            val terminal = finalizeOpenWebLocked(
                gen = gen,
                cancelFlag = cancelFlag,
                summary = finalSummary,
                extraFriendItems = bufferedFriendPageItems,
                updatedDirectCont = nextDirectContAfterStage2,
                updatedFriendCont = nextFriendCont,
                isFriendLinksRound = false,
                advanceToLatestFriendPage = false,
                checkpointKey = cpKey,
            )
            if (terminal != null) publishState(terminal)
        }
        return true
    }

    private fun continueOpenWebDirectScan(): Boolean {
        val cont: SiteCrawlContinuation?
        val existingFriendCont: SiteCrawlContinuation?
        val gen: Long
        val cancelFlag: AtomicBoolean
        val crawlFriends: Boolean
        val budgetNow: SiteCrawlBudget
        val activeKeyword: String
        val activeCpKey: String
        val baseScannedBefore: Int
        val wasBlacklistDirty: Boolean
        val targetBatchCount: Int
        val advanceToNextDirectPage: Boolean
        val initialSnapshot: Mode2SiteState
        synchronized(lock) {
            if (closed || currentStateSnapshot.searching || !isOpenWebSearch) return false
            if (!canContinueOpenWebLocked(Mode2ContentFilter.DIRECT_SITE, currentStateSnapshot.crawlFriendLinks)) {
                return false
            }
            cont = directWebContinuation
            directWebContinuation = null
            existingFriendCont = deferredFriendContinuation
            wasBlacklistDirty = openWebBlacklistDirty
            cancelActiveLocked()
            gen = ++generation
            cancelFlag = AtomicBoolean(false)
            currentCancelFlag = cancelFlag
            crawlFriends = currentStateSnapshot.crawlFriendLinks
            budgetNow = crawlBudget
            activeKeyword = currentStateSnapshot.activeKeyword
            baseScannedBefore = currentStateSnapshot.pagesScanned
            val pageSizeNow = currentStateSnapshot.pageSize.coerceAtLeast(1)
            val existingDirectCount = displayedItems.values.count { !it.fromFriendLink }
            val remInPage = existingDirectCount % pageSizeNow
            targetBatchCount = if (remInPage == 0) pageSizeNow else (pageSizeNow - remInPage)
            advanceToNextDirectPage = existingDirectCount > 0 && remInPage == 0
            activeCpKey = currentStateSnapshot.currentCheckpointKey ?: buildCheckpointKey(null, activeKeyword)
            initialSnapshot = currentStateSnapshot.copy(
                searching = true,
                pageBudget = baseScannedBefore + maxOf(budgetNow.effectiveMaxPages, targetBatchCount * 3),
                canContinueScan = false,
                scanRound = currentStateSnapshot.scanRound.coerceAtLeast(1) + 1,
                remainingQueueCount = 0,
                statusMessageKey = Mode2StatusKind.SEARCHING_SITE,
                errorHost = null,
                currentCheckpointKey = activeCpKey,
                challengeUrl = null,
                challengeHost = null,
            )
            currentStateSnapshot = initialSnapshot
        }
        publishState(initialSnapshot)

        submitTask {
            val onDirectFound: (CrawledSiteVideo) -> Unit = { rawItem ->
                val item = rawItem.toSiteVideoItem().copy(fromFriendLink = false, keywordMatched = true)
                if (!blacklistStore.isBlockedUrl(item.pageUrl) &&
                    !blacklistStore.isBlockedUrl(item.host) &&
                    !DownloadedPageUrlNormalizer.matches(item.pageUrl, downloadedPageUrls) &&
                    !crawler.isOpenWebNoiseUrlOrTitle(item.pageUrl, item.title, verifiedVideoPage = item.verified) &&
                    QueryRelevanceMatcher.titleContainsQuery(item.title, activeKeyword)
                ) {
                    val updatedState = synchronized(lock) {
                        if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                        putCachedItemLocked(item)
                        displayedItems[item.id] = item
                        val updated = currentStateSnapshot.copy(items = sortOpenWebItems(displayedItems.values))
                        currentStateSnapshot = updated.copy(pageIndex = updated.clampedPageIndex)
                        currentStateSnapshot
                    }
                    if (updatedState != null) publishState(updatedState)
                }
            }
            val result = fulfillOpenWebDirectGoal(
                gen = gen,
                cancelFlag = cancelFlag,
                keyword = activeKeyword,
                crawlFriends = crawlFriends,
                budgetSlice = budgetNow,
                initialDirectCont = cont,
                initialFriendCont = existingFriendCont,
                baseScannedBefore = baseScannedBefore,
                targetNewDirectItems = targetBatchCount,
                startFromBlacklistReset = wasBlacklistDirty,
                onDirectItemCb = onDirectFound,
            )
            val terminal = finalizeOpenWebLocked(
                gen = gen,
                cancelFlag = cancelFlag,
                summary = result.summary,
                extraFriendItems = emptyList(),
                updatedDirectCont = result.summary.continuation,
                updatedFriendCont = result.deferredFriendContinuation,
                isFriendLinksRound = false,
                advanceToLatestFriendPage = advanceToNextDirectPage && result.summary.items.isNotEmpty(),
                checkpointKey = activeCpKey,
            )
            if (terminal != null) publishState(terminal)
        }
        return true
    }

    /**
     * User-request-centric open-web search & crawl loop:
     * Continuously drains queued candidates AND paginates subsequent SERP waves (rotating -site: exclusions
     * and prioritizing dynamically observed blacklisted domains) until [targetNewDirectItems] valid videos
     * have been returned to the user, or all waves/queues are genuinely exhausted, or the user stops the scan.
     */
    private fun fulfillOpenWebDirectGoal(
        gen: Long,
        cancelFlag: AtomicBoolean,
        keyword: String,
        crawlFriends: Boolean,
        budgetSlice: SiteCrawlBudget,
        initialDirectCont: SiteCrawlContinuation?,
        initialFriendCont: SiteCrawlContinuation?,
        baseScannedBefore: Int,
        targetNewDirectItems: Int,
        startFromBlacklistReset: Boolean,
        onDirectItemCb: (CrawledSiteVideo) -> Unit,
    ): com.easysavevideo.verification.local.OpenWebSmallSiteSearchResult {
        val acceptedDirectById = LinkedHashMap<String, CrawledSiteVideo>()
        val attemptedSeedUrls = LinkedHashSet<String>()
        var runningDirectCont = initialDirectCont
        var runningFriendCont = initialFriendCont
        var cumulativeDeltaScanned = 0
        var lastOutcome = SiteCrawlOutcome.COMPLETED
        var consecutiveEmptyWaves = 0
        var usedBlacklistReset = false
        val maxScanPagesCeiling = maxOf(160, targetNewDirectItems * 9)
        val deadlineNano = System.nanoTime() + 75_000_000_000L

        if (runningDirectCont != null) {
            synchronized(lock) { if (openWebSeedWave == 0) openWebSeedWave = 1 }
        }

        fun recordIfValidDirect(rawItem: CrawledSiteVideo) {
            val mapped = rawItem.toSiteVideoItem().copy(fromFriendLink = false, keywordMatched = true)
            if (!blacklistStore.isBlockedUrl(mapped.pageUrl) &&
                !blacklistStore.isBlockedUrl(mapped.host) &&
                !DownloadedPageUrlNormalizer.matches(mapped.pageUrl, downloadedPageUrls) &&
                !crawler.isOpenWebNoiseUrlOrTitle(mapped.pageUrl, mapped.title, verifiedVideoPage = mapped.verified) &&
                QueryRelevanceMatcher.titleContainsQuery(mapped.title, keyword)
            ) {
                acceptedDirectById[rawItem.id] = rawItem
                onDirectItemCb(rawItem)
            }
        }

        while (!closed &&
            !cancelFlag.get() &&
            acceptedDirectById.size < targetNewDirectItems &&
            cumulativeDeltaScanned < maxScanPagesCeiling &&
            System.nanoTime() < deadlineNano
        ) {
            val stepBaseScanned = baseScannedBefore + cumulativeDeltaScanned
            if (runningDirectCont != null) {
                val contSnapshot = runningDirectCont
                val startContScanned = contSnapshot.totalPagesScannedSoFar.coerceAtLeast(0)
                val stepResult = crawler.continueOpenWebSmallSites(
                    continuation = contSnapshot,
                    existingDeferredFriends = runningFriendCont,
                    crawlFriendLinks = crawlFriends,
                    blockedDomains = blacklistStore::blockedDomains,
                    budget = budgetSlice,
                    excludedPageUrls = { downloadedPageUrls },
                    cancelled = { cancelFlag.get() || closed },
                    onProgress = { progress ->
                        val delta = (progress.pagesScanned - startContScanned).coerceAtLeast(0)
                        val pState = synchronized(lock) {
                            if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                            val curScanned = stepBaseScanned + delta
                            currentStateSnapshot = currentStateSnapshot.copy(
                                pagesScanned = curScanned,
                                pageBudget = maxOf(curScanned, stepBaseScanned + budgetSlice.effectiveMaxPages),
                                activeSiteHost = progress.activeHost ?: currentStateSnapshot.activeSiteHost,
                            )
                            currentStateSnapshot
                        }
                        if (pState != null) publishState(pState)
                    },
                    onItemFound = ::recordIfValidDirect,
                )
                stepResult.summary.items.forEach(::recordIfValidDirect)
                val delta = (stepResult.summary.pagesScanned - startContScanned).coerceAtLeast(0)
                cumulativeDeltaScanned += delta
                lastOutcome = stepResult.summary.outcome
                runningFriendCont = SiteCrawlContinuation.mergeFriendContinuations(
                    runningFriendCont,
                    stepResult.deferredFriendContinuation,
                )
                runningDirectCont = if (delta == 0 && stepResult.summary.items.isEmpty()) {
                    null
                } else {
                    stepResult.summary.continuation
                }
                continue
            }

            // Local seed queue is empty, and user's target page count is still not satisfied -> search next SERP wave!
            val waveContext = synchronized(lock) {
                if (closed || gen != generation) return@synchronized null
                val candidateWave = if (startFromBlacklistReset && !usedBlacklistReset) {
                    usedBlacklistReset = true
                    0
                } else {
                    openWebSeedWave
                }
                if (candidateWave >= MAX_OPEN_WEB_SEED_WAVES || consecutiveEmptyWaves >= 2) {
                    return@synchronized null
                }
                val visited = LinkedHashSet(openWebVisitedRootDomains)
                val knownUrls = displayedItems.values
                    .mapNotNullTo(LinkedHashSet()) { DownloadedPageUrlNormalizer.normalize(it.pageUrl) }
                Triple(candidateWave, visited, knownUrls)
            }
            if (waveContext == null) {
                synchronized(lock) {
                    if (acceptedDirectById.isEmpty() && runningFriendCont == null) {
                        openWebRefillExhausted = true
                    }
                }
                break
            }
            val (waveToQuery, visitedSnapshot, knownUrlsSnapshot) = waveContext

            val configuredSearxng = runCatching { searxngSearchUrls() }.getOrDefault(emptyList())
            val seeds = openWebExplorer.collectSeeds(
                keyword = keyword,
                blockedDomains = blacklistStore::blockedDomains,
                excludedPageUrls = { downloadedPageUrls + knownUrlsSnapshot + attemptedSeedUrls },
                searxngSearchUrls = configuredSearxng,
                serpWaveOffset = waveToQuery,
                preferredNewSiteExclusions = visitedSnapshot,
                cancelled = { cancelFlag.get() || closed },
            )
            val nextWaveAfter = synchronized(lock) {
                openWebBlacklistDirty = false
                val updatedWave = if (startFromBlacklistReset && waveToQuery == 0) {
                    maxOf(1, openWebSeedWave)
                } else {
                    (waveToQuery + 1).coerceAtMost(MAX_OPEN_WEB_SEED_WAVES)
                }
                openWebSeedWave = updatedWave
                recordVisitedOpenWebDomainsLocked(seeds.map { it.url })
                updatedWave
            }
            if (seeds.isEmpty()) {
                consecutiveEmptyWaves++
                if (nextWaveAfter >= MAX_OPEN_WEB_SEED_WAVES || consecutiveEmptyWaves >= 2) {
                    synchronized(lock) {
                        if (acceptedDirectById.isEmpty() && runningFriendCont == null) {
                            openWebRefillExhausted = true
                        }
                    }
                    break
                }
                continue
            }

            consecutiveEmptyWaves = 0
            seeds.forEach { s ->
                attemptedSeedUrls += (DownloadedPageUrlNormalizer.normalize(s.url) ?: s.url)
            }
            val crawled = crawler.crawlOpenWebSmallSites(
                seeds = seeds,
                keyword = keyword,
                crawlFriendLinks = crawlFriends,
                blockedDomains = blacklistStore::blockedDomains,
                budget = budgetSlice,
                excludedPageUrls = { downloadedPageUrls + knownUrlsSnapshot },
                cancelled = { cancelFlag.get() || closed },
                onProgress = { progress ->
                    val pState = synchronized(lock) {
                        if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                        val curScanned = stepBaseScanned + progress.pagesScanned
                        currentStateSnapshot = currentStateSnapshot.copy(
                            pagesScanned = curScanned,
                            pageBudget = maxOf(curScanned, stepBaseScanned + progress.pageBudget),
                            activeSiteHost = progress.activeHost ?: currentStateSnapshot.activeSiteHost,
                        )
                        currentStateSnapshot
                    }
                    if (pState != null) publishState(pState)
                },
                onItemFound = ::recordIfValidDirect,
            )
            crawled.summary.items.forEach(::recordIfValidDirect)
            cumulativeDeltaScanned += crawled.summary.pagesScanned
            lastOutcome = crawled.summary.outcome
            runningDirectCont = crawled.summary.continuation
            runningFriendCont = SiteCrawlContinuation.mergeFriendContinuations(
                runningFriendCont,
                crawled.deferredFriendContinuation,
            )
        }

        val totalScanned = baseScannedBefore + cumulativeDeltaScanned
        val finalDirectItems = acceptedDirectById.values.toList()
        val resolvedOutcome = when {
            cancelFlag.get() -> SiteCrawlOutcome.STOPPED
            finalDirectItems.isNotEmpty() -> SiteCrawlOutcome.COMPLETED
            lastOutcome == SiteCrawlOutcome.COMPLETED -> SiteCrawlOutcome.NO_MATCHES
            else -> lastOutcome
        }
        return com.easysavevideo.verification.local.OpenWebSmallSiteSearchResult(
            summary = com.easysavevideo.verification.local.SiteCrawlSummary(
                outcome = resolvedOutcome,
                pagesScanned = totalScanned,
                pageBudget = maxOf(totalScanned, baseScannedBefore + budgetSlice.effectiveMaxPages),
                items = finalDirectItems,
                hasMorePages = runningDirectCont != null,
                continuation = runningDirectCont,
                remainingQueueCount = runningDirectCont?.remainingQueueCount ?: 0,
            ),
            deferredFriendContinuation = runningFriendCont,
        )
    }

    private fun startDeferredFriendLinksScan(): Boolean {
        val friendCont: SiteCrawlContinuation?
        val savedDirectContInitial: SiteCrawlContinuation?
        val gen: Long
        val cancelFlag: AtomicBoolean
        val targetBatchCount: Int
        val maxPagesForBatch: Int
        val activeKeyword: String
        val activeCpKey: String
        val basePagesScanned: Int
        val existingFriendCountBefore: Int
        val wasBlacklistDirty: Boolean
        val waveBefore: Int
        val visitedDomainsSnapshot: Set<String>
        val budgetSnapshot: SiteCrawlBudget
        val knownPageUrlsSnapshot: Set<String>
        val knownSeriesKeysSnapshot: Set<String>
        val initialSnapshot: Mode2SiteState
        synchronized(lock) {
            if (closed || currentStateSnapshot.searching || !isOpenWebSearch || !currentStateSnapshot.crawlFriendLinks) {
                return false
            }
            if (!canContinueOpenWebLocked(Mode2ContentFilter.FRIEND_LINKS, currentStateSnapshot.crawlFriendLinks)) {
                return false
            }
            friendCont = deferredFriendContinuation
            deferredFriendContinuation = null
            savedDirectContInitial = directWebContinuation
            wasBlacklistDirty = openWebBlacklistDirty
            waveBefore = openWebSeedWave
            visitedDomainsSnapshot = LinkedHashSet(openWebVisitedRootDomains)
            budgetSnapshot = crawlBudget
            cancelActiveLocked()
            gen = ++generation
            cancelFlag = AtomicBoolean(false)
            currentCancelFlag = cancelFlag
            val pageSizeNow = currentStateSnapshot.pageSize.coerceAtLeast(1)
            existingFriendCountBefore = displayedItems.values.count { it.fromFriendLink }
            val remInPage = existingFriendCountBefore % pageSizeNow
            targetBatchCount = if (remInPage == 0) pageSizeNow else (pageSizeNow - remInPage)
            maxPagesForBatch = maxOf(120, targetBatchCount * 6)
            activeKeyword = currentStateSnapshot.activeKeyword
            activeCpKey = currentStateSnapshot.currentCheckpointKey ?: buildCheckpointKey(null, activeKeyword)
            basePagesScanned = currentStateSnapshot.pagesScanned
            knownPageUrlsSnapshot = displayedItems.values
                .mapNotNullTo(LinkedHashSet()) { DownloadedPageUrlNormalizer.normalize(it.pageUrl) }
            knownSeriesKeysSnapshot = displayedItems.values
                .mapTo(HashSet()) { crawler.computeSeriesGroupingKey(it.host, it.pageUrl, it.title) }
            initialSnapshot = currentStateSnapshot.copy(
                searching = true,
                pageBudget = basePagesScanned + maxPagesForBatch,
                canContinueScan = false,
                scanRound = currentStateSnapshot.scanRound.coerceAtLeast(1) + 1,
                remainingQueueCount = 0,
                statusMessageKey = Mode2StatusKind.CRAWLING_SITE,
                errorHost = null,
                currentCheckpointKey = activeCpKey,
                challengeUrl = null,
                challengeHost = null,
            )
            currentStateSnapshot = initialSnapshot
        }
        publishState(initialSnapshot)

        submitTask {
            val collectedFriendItems = ArrayList<CrawledSiteVideo>(targetBatchCount)
            var nextDirectCont = savedDirectContInitial
            var nextFriendCont: SiteCrawlContinuation? = null
            var totalDeltaScanned = 0
            var terminalOutcome = SiteCrawlOutcome.COMPLETED

            if (friendCont != null) {
                val startFriendScanned = friendCont.totalPagesScannedSoFar.coerceAtLeast(0)
                val summary = crawler.crawlOpenWebRelatedVideosPage(
                    continuation = friendCont,
                    targetItemCount = targetBatchCount,
                    maxPagesToScan = maxPagesForBatch,
                    blockedDomains = blacklistStore::blockedDomains,
                    excludedPageUrls = { downloadedPageUrls + knownPageUrlsSnapshot },
                    existingSeriesKeys = knownSeriesKeysSnapshot,
                    cancelled = { cancelFlag.get() || closed },
                    onProgress = { progress ->
                        val delta = (progress.pagesScanned - startFriendScanned).coerceAtLeast(0)
                        val progressState = synchronized(lock) {
                            if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                            currentStateSnapshot = currentStateSnapshot.copy(
                                pagesScanned = basePagesScanned + delta,
                                pageBudget = maxOf(basePagesScanned + delta, basePagesScanned + maxPagesForBatch),
                                activeSiteHost = progress.activeHost ?: currentStateSnapshot.activeSiteHost,
                            )
                            currentStateSnapshot
                        }
                        if (progressState != null) publishState(progressState)
                    },
                )
                totalDeltaScanned += (summary.pagesScanned - startFriendScanned).coerceAtLeast(0)
                terminalOutcome = summary.outcome
                collectedFriendItems.addAll(summary.items)
                nextFriendCont = if (summary.hasMorePages) summary.continuation else null
            }

            // When queued friend URLs were exhausted or wiped by blacklisting, keep discovering fresh non-blocked websites across waves until page is filled!
            val friendAttemptedSeeds = LinkedHashSet<String>()
            var consecutiveEmptyFriendWaves = 0
            var usedFriendBlacklistReset = false
            while (!cancelFlag.get() && !closed &&
                collectedFriendItems.size < targetBatchCount &&
                nextFriendCont == null &&
                consecutiveEmptyFriendWaves < 2 &&
                totalDeltaScanned < maxPagesForBatch * 2
            ) {
                val waveOffset: Int
                val currentVisited: Set<String>
                val canQueryMore = synchronized(lock) {
                    val w = if (wasBlacklistDirty && !usedFriendBlacklistReset) {
                        usedFriendBlacklistReset = true
                        0
                    } else {
                        openWebSeedWave
                    }
                    waveOffset = w
                    currentVisited = LinkedHashSet(openWebVisitedRootDomains)
                    w < MAX_OPEN_WEB_SEED_WAVES
                }
                if (!canQueryMore) break

                val configuredSearxng = runCatching { searxngSearchUrls() }.getOrDefault(emptyList())
                val seeds = openWebExplorer.collectSeeds(
                    keyword = activeKeyword,
                    blockedDomains = blacklistStore::blockedDomains,
                    excludedPageUrls = { downloadedPageUrls + knownPageUrlsSnapshot + friendAttemptedSeeds },
                    searxngSearchUrls = configuredSearxng,
                    serpWaveOffset = waveOffset,
                    preferredNewSiteExclusions = currentVisited.ifEmpty { visitedDomainsSnapshot },
                    cancelled = { cancelFlag.get() || closed },
                )
                val nextWave = synchronized(lock) {
                    openWebBlacklistDirty = false
                    val nw = if (wasBlacklistDirty && waveOffset == 0) {
                        maxOf(1, waveBefore)
                    } else {
                        (waveOffset + 1).coerceAtMost(MAX_OPEN_WEB_SEED_WAVES)
                    }
                    openWebSeedWave = nw
                    recordVisitedOpenWebDomainsLocked(seeds.map { it.url })
                    nw
                }
                if (seeds.isEmpty()) {
                    consecutiveEmptyFriendWaves++
                    if (nextWave >= MAX_OPEN_WEB_SEED_WAVES || consecutiveEmptyFriendWaves >= 2) {
                        synchronized(lock) { openWebRefillExhausted = true }
                        if (collectedFriendItems.isEmpty()) terminalOutcome = SiteCrawlOutcome.NO_MATCHES
                        break
                    }
                    continue
                }
                consecutiveEmptyFriendWaves = 0
                seeds.forEach { s -> friendAttemptedSeeds += (DownloadedPageUrlNormalizer.normalize(s.url) ?: s.url) }
                val baseAfterFirst = basePagesScanned + totalDeltaScanned
                val stage1Refill = crawler.crawlOpenWebSmallSites(
                    seeds = seeds,
                    keyword = activeKeyword,
                    crawlFriendLinks = true,
                    blockedDomains = blacklistStore::blockedDomains,
                    budget = budgetSnapshot,
                    excludedPageUrls = { downloadedPageUrls + knownPageUrlsSnapshot },
                    cancelled = { cancelFlag.get() || closed },
                    onProgress = { progress ->
                        val pState = synchronized(lock) {
                            if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                            currentStateSnapshot = currentStateSnapshot.copy(
                                pagesScanned = baseAfterFirst + progress.pagesScanned,
                                pageBudget = maxOf(baseAfterFirst + progress.pagesScanned, baseAfterFirst + maxPagesForBatch),
                                activeSiteHost = progress.activeHost ?: currentStateSnapshot.activeSiteHost,
                            )
                            currentStateSnapshot
                        }
                        if (pState != null) publishState(pState)
                    },
                    onItemFound = { rawDirect ->
                        val mapped = rawDirect.toSiteVideoItem().copy(fromFriendLink = false, keywordMatched = true)
                        if (!blacklistStore.isBlockedUrl(mapped.pageUrl) &&
                            !blacklistStore.isBlockedUrl(mapped.host) &&
                            !DownloadedPageUrlNormalizer.matches(mapped.pageUrl, downloadedPageUrls) &&
                            !crawler.isOpenWebNoiseUrlOrTitle(mapped.pageUrl, mapped.title, verifiedVideoPage = mapped.verified) &&
                            QueryRelevanceMatcher.titleContainsQuery(mapped.title, activeKeyword)
                        ) {
                            val updatedState = synchronized(lock) {
                                if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                                putCachedItemLocked(mapped)
                                displayedItems[mapped.id] = mapped
                                val updated = currentStateSnapshot.copy(items = sortOpenWebItems(displayedItems.values))
                                currentStateSnapshot = updated.copy(pageIndex = updated.clampedPageIndex)
                                currentStateSnapshot
                            }
                            if (updatedState != null) publishState(updatedState)
                        }
                    },
                )
                totalDeltaScanned += stage1Refill.summary.pagesScanned
                if (stage1Refill.summary.continuation != null) {
                    nextDirectCont = SiteCrawlContinuation.mergeFriendContinuations(nextDirectCont, stage1Refill.summary.continuation)
                        ?: stage1Refill.summary.continuation
                }
                val freshFriendCont = stage1Refill.deferredFriendContinuation
                if (!cancelFlag.get() && !closed && freshFriendCont != null) {
                    val stillNeeded = (targetBatchCount - collectedFriendItems.size).coerceAtLeast(1)
                    val baseAfterStage1 = basePagesScanned + totalDeltaScanned
                    val startFreshScanned = freshFriendCont.totalPagesScannedSoFar.coerceAtLeast(0)
                    val extraKnownUrls = LinkedHashSet(knownPageUrlsSnapshot).apply {
                        collectedFriendItems.forEach { u -> DownloadedPageUrlNormalizer.normalize(u.pageUrl)?.let(::add) }
                        stage1Refill.summary.items.forEach { u -> DownloadedPageUrlNormalizer.normalize(u.pageUrl)?.let(::add) }
                    }
                    val extraSeriesKeys = HashSet(knownSeriesKeysSnapshot).apply {
                        collectedFriendItems.forEach { add(crawler.computeSeriesGroupingKey(it.host, it.pageUrl, it.title)) }
                        stage1Refill.summary.items.forEach { add(crawler.computeSeriesGroupingKey(it.host, it.pageUrl, it.title)) }
                    }
                    val refillMaxPages = maxOf(120, stillNeeded * 6)
                    val refillSummary = crawler.crawlOpenWebRelatedVideosPage(
                        continuation = freshFriendCont,
                        targetItemCount = stillNeeded,
                        maxPagesToScan = refillMaxPages,
                        blockedDomains = blacklistStore::blockedDomains,
                        excludedPageUrls = { downloadedPageUrls + extraKnownUrls },
                        existingSeriesKeys = extraSeriesKeys,
                        cancelled = { cancelFlag.get() || closed },
                        onProgress = { progress ->
                            val delta = (progress.pagesScanned - startFreshScanned).coerceAtLeast(0)
                            val pState = synchronized(lock) {
                                if (closed || gen != generation || cancelFlag.get()) return@synchronized null
                                currentStateSnapshot = currentStateSnapshot.copy(
                                    pagesScanned = baseAfterStage1 + delta,
                                    pageBudget = maxOf(baseAfterStage1 + delta, baseAfterStage1 + refillMaxPages),
                                    activeSiteHost = progress.activeHost ?: currentStateSnapshot.activeSiteHost,
                                )
                                currentStateSnapshot
                            }
                            if (pState != null) publishState(pState)
                        },
                    )
                    totalDeltaScanned += (refillSummary.pagesScanned - startFreshScanned).coerceAtLeast(0)
                    terminalOutcome = refillSummary.outcome
                    collectedFriendItems.addAll(refillSummary.items)
                    nextFriendCont = if (refillSummary.hasMorePages) refillSummary.continuation else null
                }
            }

            val combinedSummary = com.easysavevideo.verification.local.SiteCrawlSummary(
                outcome = if (collectedFriendItems.isNotEmpty()) SiteCrawlOutcome.COMPLETED else terminalOutcome,
                pagesScanned = basePagesScanned + totalDeltaScanned,
                pageBudget = maxOf(basePagesScanned + totalDeltaScanned, basePagesScanned + maxPagesForBatch),
                items = if (!cancelFlag.get() || collectedFriendItems.size >= targetBatchCount) collectedFriendItems else emptyList(),
            )
            val terminal = finalizeOpenWebLocked(
                gen = gen,
                cancelFlag = cancelFlag,
                summary = combinedSummary,
                extraFriendItems = emptyList(),
                updatedDirectCont = nextDirectCont,
                updatedFriendCont = nextFriendCont,
                isFriendLinksRound = true,
                advanceToLatestFriendPage = existingFriendCountBefore > 0 && combinedSummary.items.isNotEmpty(),
                checkpointKey = activeCpKey,
            )
            if (terminal != null) publishState(terminal)
        }
        return true
    }

    private fun finalizeOpenWebLocked(
        gen: Long,
        cancelFlag: AtomicBoolean,
        summary: com.easysavevideo.verification.local.SiteCrawlSummary,
        extraFriendItems: List<CrawledSiteVideo>,
        updatedDirectCont: SiteCrawlContinuation?,
        updatedFriendCont: SiteCrawlContinuation?,
        isFriendLinksRound: Boolean,
        advanceToLatestFriendPage: Boolean,
        checkpointKey: String?,
    ): Mode2SiteState? = synchronized(lock) {
        if (closed || gen != generation) return@synchronized null
        val finalDownloaded = downloadedPageUrls
        val activeKeyword = currentStateSnapshot.activeKeyword
        val directPageUrls = displayedItems.values
            .filter { !it.fromFriendLink }
            .mapNotNullTo(LinkedHashSet()) { DownloadedPageUrlNormalizer.normalize(it.pageUrl) }

        fun commitRawItem(rawItem: CrawledSiteVideo, asFriendLink: Boolean) {
            val mapped = if (asFriendLink) {
                val kwHit = activeKeyword.isNotBlank() && QueryRelevanceMatcher.titleContainsQuery(rawItem.title, activeKeyword)
                rawItem.toSiteVideoItem().copy(fromFriendLink = true, keywordMatched = kwHit)
            } else {
                rawItem.toSiteVideoItem().copy(fromFriendLink = false, keywordMatched = true)
            }
            if (!blacklistStore.isBlockedUrl(mapped.pageUrl) &&
                !blacklistStore.isBlockedUrl(mapped.host) &&
                !DownloadedPageUrlNormalizer.matches(mapped.pageUrl, finalDownloaded) &&
                !crawler.isOpenWebNoiseUrlOrTitle(mapped.pageUrl, mapped.title, verifiedVideoPage = !asFriendLink && mapped.verified)
            ) {
                if (asFriendLink) {
                    if (!DownloadedPageUrlNormalizer.matches(mapped.pageUrl, directPageUrls)) {
                        putCachedItemLocked(mapped)
                        displayedItems[mapped.id] = mapped
                    }
                } else if (QueryRelevanceMatcher.titleContainsQuery(mapped.title, activeKeyword)) {
                    putCachedItemLocked(mapped)
                    displayedItems[mapped.id] = mapped
                    DownloadedPageUrlNormalizer.normalize(mapped.pageUrl)?.let(directPageUrls::add)
                }
            }
        }

        summary.items.forEach { rawItem -> commitRawItem(rawItem, asFriendLink = isFriendLinksRound) }
        extraFriendItems.forEach { rawFriend -> commitRawItem(rawFriend, asFriendLink = true) }

        scrubDownloadedLocked(finalDownloaded)
        scrubOpenWebBlacklistLocked()

        val finalBlocked = blacklistStore.blockedDomains
        directWebContinuation = updatedDirectCont?.withoutBlocked(finalBlocked)
        deferredFriendContinuation = updatedFriendCont?.withoutBlocked(finalBlocked)
        recordVisitedOpenWebDomainsLocked(displayedItems.values.map { it.host })

        val finalItems = sortOpenWebItems(displayedItems.values)
        val activeContForView = when (currentStateSnapshot.contentFilter) {
            Mode2ContentFilter.DIRECT_SITE -> directWebContinuation
            Mode2ContentFilter.FRIEND_LINKS -> if (currentStateSnapshot.crawlFriendLinks) deferredFriendContinuation else null
        }
        val allowContinue = !cancelFlag.get() &&
            canContinueOpenWebLocked(currentStateSnapshot.contentFilter, currentStateSnapshot.crawlFriendLinks)
        val remainingQueue = if (allowContinue) (activeContForView?.remainingQueueCount ?: 0) else 0
        val status = if (cancelFlag.get()) {
            currentStateSnapshot.statusMessageKey
        } else if (finalItems.isNotEmpty()) {
            Mode2StatusKind.COMPLETED
        } else {
            mapCrawlOutcome(summary.outcome, false, false)
        }

        val resolvedKey = checkpointKey ?: currentStateSnapshot.currentCheckpointKey
        val shouldPersistCheckpoint = !incognitoMode && resolvedKey != null &&
            (finalItems.isNotEmpty() || directWebContinuation != null || deferredFriendContinuation != null)
        if (shouldPersistCheckpoint) {
            checkpointStore.put(
                Mode2ScanCheckpoint(
                    key = checkNotNull(resolvedKey),
                    entryUrl = null,
                    siteHost = null,
                    keyword = currentStateSnapshot.activeKeyword,
                    crawlFriendLinks = currentStateSnapshot.crawlFriendLinks,
                    scanRound = currentStateSnapshot.scanRound.coerceAtLeast(1),
                    pagesScanned = summary.pagesScanned,
                    pageBudget = summary.pageBudget,
                    updatedAtMillis = System.currentTimeMillis(),
                    items = finalItems,
                    continuation = directWebContinuation?.toSnapshot(),
                    friendContinuation = deferredFriendContinuation?.toSnapshot(),
                ),
            )
        }
        val updated = currentStateSnapshot.copy(
            searching = false,
            pagesScanned = summary.pagesScanned,
            pageBudget = summary.pageBudget,
            items = finalItems,
            statusMessageKey = status,
            errorHost = null,
            canContinueScan = allowContinue,
            remainingQueueCount = remainingQueue,
            currentCheckpointKey = if (shouldPersistCheckpoint) resolvedKey else currentStateSnapshot.currentCheckpointKey,
            hasCurrentCheckpoint = shouldPersistCheckpoint || currentStateSnapshot.hasCurrentCheckpoint,
            savedCheckpointCount = checkpointStore.count(),
            challengeUrl = null,
            challengeHost = null,
        )
        val targetPageIdx = if (advanceToLatestFriendPage &&
            updated.totalPages > 0
        ) {
            updated.totalPages - 1
        } else {
            updated.clampedPageIndex
        }
        currentStateSnapshot = updated.copy(pageIndex = targetPageIdx)
        currentStateSnapshot
    }

    private fun resetOpenWebStateLocked() {
        isOpenWebSearch = false
        directWebContinuation = null
        deferredFriendContinuation = null
        openWebSeedWave = 0
        openWebBlacklistDirty = false
        openWebRefillExhausted = false
        openWebVisitedRootDomains.clear()
    }

    private fun canContinueOpenWebLocked(filter: Mode2ContentFilter, crawlFriends: Boolean): Boolean {
        if (!isOpenWebSearch || currentStateSnapshot.activeKeyword.isBlank()) return false
        val canRefillWaves = openWebBlacklistDirty ||
            (!openWebRefillExhausted && openWebSeedWave in 1 until MAX_OPEN_WEB_SEED_WAVES)
        return when (filter) {
            Mode2ContentFilter.DIRECT_SITE -> directWebContinuation != null || canRefillWaves
            Mode2ContentFilter.FRIEND_LINKS -> crawlFriends && (deferredFriendContinuation != null || canRefillWaves)
        }
    }

    private fun recordVisitedOpenWebDomainsLocked(hostsOrUrls: Iterable<String>) {
        for (raw in hostsOrUrls) {
            val root = SiteBlacklistPolicy.extractRootDomain(raw) ?: SiteBlacklistPolicy.normalizeHost(raw) ?: continue
            if (openWebVisitedRootDomains.size < 64) {
                openWebVisitedRootDomains.add(root)
            }
        }
    }

    private fun scrubOpenWebBlacklistLocked(): Boolean {
        if (!isOpenWebSearch) return false
        val removedCached = cachedItems.entries.removeAll { (_, item) ->
            blacklistStore.isBlockedUrl(item.pageUrl) || blacklistStore.isBlockedUrl(item.host)
        }
        val removedDisplayed = displayedItems.entries.removeAll { (_, item) ->
            blacklistStore.isBlockedUrl(item.pageUrl) || blacklistStore.isBlockedUrl(item.host)
        }
        return removedCached || removedDisplayed
    }

    private fun onBlacklistUpdated() {
        val checkpointScrubbed = checkpointStore.scrubOpenWebBlacklisted(blacklistStore::isBlockedUrl)
        val next = synchronized(lock) {
            if (closed) return@synchronized null
            if (!isOpenWebSearch) {
                val cpCount = checkpointStore.count()
                if (!checkpointScrubbed && currentStateSnapshot.savedCheckpointCount == cpCount) {
                    return@synchronized null
                }
                currentStateSnapshot = currentStateSnapshot.copy(savedCheckpointCount = cpCount)
                return@synchronized currentStateSnapshot
            }
            val itemsChanged = scrubOpenWebBlacklistLocked()
            val blockedNow = blacklistStore.blockedDomains
            val prevDirectQueue = directWebContinuation?.remainingQueueCount ?: 0
            val prevFriendQueue = deferredFriendContinuation?.remainingQueueCount ?: 0
            directWebContinuation = directWebContinuation?.withoutBlocked(blockedNow)
            deferredFriendContinuation = deferredFriendContinuation?.withoutBlocked(blockedNow)
            openWebBlacklistDirty = true
            openWebRefillExhausted = false
            val newDirectQueue = directWebContinuation?.remainingQueueCount ?: 0
            val newFriendQueue = deferredFriendContinuation?.remainingQueueCount ?: 0
            val queueChanged = prevDirectQueue != newDirectQueue || prevFriendQueue != newFriendQueue
            val cpCount = checkpointStore.count()
            val activeCont = when (currentStateSnapshot.contentFilter) {
                Mode2ContentFilter.DIRECT_SITE -> directWebContinuation
                Mode2ContentFilter.FRIEND_LINKS -> if (currentStateSnapshot.crawlFriendLinks) deferredFriendContinuation else null
            }
            val allowCont = !currentStateSnapshot.searching &&
                canContinueOpenWebLocked(currentStateSnapshot.contentFilter, currentStateSnapshot.crawlFriendLinks)
            val continueChanged = currentStateSnapshot.canContinueScan != allowCont
            if (!itemsChanged && !queueChanged && !checkpointScrubbed && !continueChanged &&
                currentStateSnapshot.savedCheckpointCount == cpCount
            ) {
                return@synchronized null
            }
            val currentKey = currentStateSnapshot.currentCheckpointKey
            val updated = currentStateSnapshot.copy(
                items = sortOpenWebItems(displayedItems.values),
                canContinueScan = if (currentStateSnapshot.searching) false else allowCont,
                remainingQueueCount = if (allowCont) (activeCont?.remainingQueueCount ?: 0) else 0,
                hasCurrentCheckpoint = currentKey != null && checkpointStore.get(currentKey) != null,
                savedCheckpointCount = cpCount,
            )
            currentStateSnapshot = updated.copy(pageIndex = updated.clampedPageIndex)
            currentStateSnapshot
        }
        if (next != null) publishState(next)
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
        val finalDownloaded = downloadedPageUrls
        val activeKeyword = currentStateSnapshot.activeKeyword
        summary.items.forEach { rawItem ->
            val mapped = rawItem.toSiteVideoItem().let { item ->
                if (isKeyword) item.copy(keywordMatched = true) else item
            }
            if (!DownloadedPageUrlNormalizer.matches(mapped.pageUrl, finalDownloaded)) {
                putCachedItemLocked(mapped)
                if (!isKeyword || QueryRelevanceMatcher.titleContainsQuery(mapped.title, activeKeyword)) {
                    displayedItems[mapped.id] = mapped
                }
            }
        }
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
        val shouldPersistCheckpoint = !incognitoMode && resolvedKey != null &&
            (finalItems.isNotEmpty() || allowContinue)
        val resolvedChallengeHost = summary.challengeBlockedHost
            ?: if (summary.outcome == SiteCrawlOutcome.CHALLENGE_BLOCKED) summary.errorHost else null
        val resolvedChallengeUrl = if (resolvedChallengeHost != null) {
            entryUrlForCheckpoint ?: currentEntryUrl ?: lastCrawledRootUrl ?: "https://$resolvedChallengeHost/"
        } else {
            null
        }
        if (shouldPersistCheckpoint) {
            checkpointStore.put(
                Mode2ScanCheckpoint(
                    key = checkNotNull(resolvedKey),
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
        blacklistSubscription.close()
        clearThumbnails()
        synchronized(lock) {
            if (closed) return
            closed = true
            cancelActiveLocked()
            resetOpenWebStateLocked()
            cachedItems.clear()
            displayedItems.clear()
        }
        executor.shutdownNow()
        if (ownsThumbnailExecutor) {
            thumbnailExecutor?.shutdownNow()
        }
        if (ownsOpenWebExplorer) {
            openWebExplorer.close()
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
            DownloadedPageUrlNormalizer.matches(it.pageUrl, normalizedDownloadedUrls)
        }
        .mapNotNull { item ->
            if (!QueryRelevanceMatcher.titleContainsQuery(item.title, terms.normQuery)) return@mapNotNull null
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

    private fun sortOpenWebItems(items: Collection<SiteVideoItem>): List<SiteVideoItem> {
        fun interleaveByHost(subset: List<SiteVideoItem>): List<SiteVideoItem> {
            if (subset.size <= 1) return subset
            val sorted = subset.sortedWith(
                compareByDescending<SiteVideoItem> { it.verified }
                    .thenByDescending { it.relevanceScore },
            )
            val buckets = LinkedHashMap<String, MutableList<SiteVideoItem>>()
            for (item in sorted) {
                buckets.getOrPut(item.host.lowercase(Locale.ROOT)) { ArrayList(4) }.add(item)
            }
            val out = ArrayList<SiteVideoItem>(subset.size)
            var round = 0
            var addedInRound = true
            while (addedInRound) {
                addedInRound = false
                for (bucket in buckets.values) {
                    if (round < bucket.size) {
                        out += bucket[round]
                        addedInRound = true
                    }
                }
                round++
            }
            return out
        }
        val direct = interleaveByHost(items.filter { !it.fromFriendLink })
        val friends = interleaveByHost(items.filter { it.fromFriendLink })
        return direct + friends
    }

    private fun mapCrawlOutcome(
        outcome: SiteCrawlOutcome,
        hasItems: Boolean,
        wasCancelled: Boolean,
    ): Mode2StatusKind = when {
        wasCancelled || outcome == SiteCrawlOutcome.STOPPED -> Mode2StatusKind.STOPPED
        hasItems -> Mode2StatusKind.COMPLETED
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
        private const val MAX_OPEN_WEB_SEED_WAVES = 10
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
    val friendContinuation: SiteCrawlContinuationSnapshot? = null,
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
        fun trimSnapshot(cont: SiteCrawlContinuationSnapshot): SiteCrawlContinuationSnapshot = cont.copy(
            remainingTasks = cont.remainingTasks.take(MAX_TASKS_PER_CHECKPOINT),
            scheduledUrls = if (cont.scheduledUrls.size > MAX_SCHEDULED_URLS_PER_CHECKPOINT) {
                cont.scheduledUrls.takeLast(MAX_SCHEDULED_URLS_PER_CHECKPOINT)
            } else cont.scheduledUrls,
        )
        val trimmedCont = checkpoint.continuation?.let(::trimSnapshot)
        val trimmedFriendCont = checkpoint.friendContinuation?.let(::trimSnapshot)
        val normalized = checkpoint.copy(
            updatedAtMillis = checkpoint.updatedAtMillis.coerceAtLeast(nowMillis()),
            items = trimmedItems,
            continuation = trimmedCont,
            friendContinuation = trimmedFriendCont,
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

    fun clearAll() = synchronized(lock) {
        entries.clear()
        backing.writeString(KEY_CHECKPOINTS, null)
    }

    fun scrubOpenWebBlacklisted(isBlocked: (String) -> Boolean): Boolean = synchronized(lock) {
        if (entries.isEmpty()) return false
        var modified = false
        fun scrubSnapshot(cont: SiteCrawlContinuationSnapshot?): SiteCrawlContinuationSnapshot? {
            if (cont == null) return null
            val kept = cont.remainingTasks.filterNot { isBlocked(it.url) }
            if (kept.size == cont.remainingTasks.size) return cont
            return if (kept.isEmpty()) null else cont.copy(remainingTasks = kept)
        }
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!entry.key.startsWith("kw|*|")) continue
            val cp = entry.value
            val keptItems = cp.items.filterNot { isBlocked(it.pageUrl) || isBlocked(it.host) }
            val keptCont = scrubSnapshot(cp.continuation)
            val keptFriendCont = scrubSnapshot(cp.friendContinuation)
            if (keptItems.size != cp.items.size || keptCont !== cp.continuation || keptFriendCont !== cp.friendContinuation) {
                modified = true
                if (keptItems.isEmpty() && keptCont == null && keptFriendCont == null) {
                    iterator.remove()
                } else {
                    entry.setValue(
                        cp.copy(
                            items = keptItems,
                            continuation = keptCont,
                            friendContinuation = keptFriendCont,
                        ),
                    )
                }
            }
        }
        if (modified) persistLocked()
        modified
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
                fun decodeContinuationBlock(tagPrefix: String): SiteCrawlContinuationSnapshot? {
                    if (i >= lines.size || !lines[i].startsWith("$tagPrefix\t")) return null
                    val cnParts = lines[i++].split('\t')
                    if (cnParts.size != 8) return null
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
                    return if (tasks.isEmpty()) null else SiteCrawlContinuationSnapshot(
                        remainingTasks = tasks,
                        scheduledUrls = cScheduled,
                        primaryOriginKeys = cPrimary,
                        crawlFriendLinks = cFriend,
                        keyword = cKeyword,
                        refusedOrigins = cRefused,
                        totalPagesScannedSoFar = cScanned,
                    )
                }
                val continuation = if (hasCont) decodeContinuationBlock("CN") else null
                val friendContinuation = decodeContinuationBlock("FC")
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
                    friendContinuation = friendContinuation,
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
            fun appendContinuationBlock(tagPrefix: String, block: SiteCrawlContinuationSnapshot) {
                sb.append(tagPrefix).append('\t')
                    .append(if (block.crawlFriendLinks) "1" else "0").append('\t')
                    .append(enc(block.keyword)).append('\t')
                    .append(block.totalPagesScannedSoFar).append('\t')
                    .append(encodeList(block.scheduledUrls)).append('\t')
                    .append(encodeList(block.primaryOriginKeys)).append('\t')
                    .append(encodeList(block.refusedOrigins)).append('\t')
                    .append(block.remainingTasks.size).append('\n')
                for (task in block.remainingTasks) {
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
            if (cont != null) {
                appendContinuationBlock("CN", cont)
            }
            if (cp.friendContinuation != null) {
                appendContinuationBlock("FC", cp.friendContinuation)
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
