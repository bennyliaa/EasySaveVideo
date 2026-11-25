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
import com.easysavevideo.verification.local.SiteCrawlOutcome
import java.net.URI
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
    NO_HIDDEN_SITES,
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
    val hiddenSiteCount: Int = 0,
    val items: List<SiteVideoItem> = emptyList(),
    val statusMessageKey: Mode2StatusKind? = null,
    val errorHost: String? = null,
    val pageIndex: Int = 0,
    val pageSize: Int = DEFAULT_PAGE_SIZE,
    val canContinueScan: Boolean = false,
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
        const val DEFAULT_PAGE_SIZE = 12
    }
}

/**
 * Coordinates Mode 2 on-device site crawling, friend-link following, hidden site persistence,
 * and keyword search (cached matches + HTML <form> site search + bounded link crawl).
 */
class Mode2SiteDiscoveryController internal constructor(
    private val blacklistStore: SiteBlacklistStore,
    private val hiddenSourceStore: HiddenSiteSourceStore,
    private val crawler: BoundedSiteVideoCrawler,
    private val dispatchToMain: (() -> Unit) -> Unit,
    private val executor: ExecutorService,
    private val ownsCrawler: Boolean,
    private val thumbnailFetcher: ((String, DiscoveryCancellation) -> ImageBitmap?)? = null,
    private val thumbnailExecutor: ExecutorService? = null,
    private val ownsThumbnailExecutor: Boolean = false,
) : AutoCloseable {
    constructor(
        context: Context,
        blacklistStore: SiteBlacklistStore,
        hiddenSourceStore: HiddenSiteSourceStore,
    ) : this(
        blacklistStore = blacklistStore,
        hiddenSourceStore = hiddenSourceStore,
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
    private var crawlBudget = SiteCrawlBudget()
    private var lastContinuation: SiteCrawlContinuation? = null
    @Volatile private var downloadedPageUrls: Set<String> = emptySet()
    private val cachedItems = linkedMapOf<String, SiteVideoItem>()
    private val displayedItems = linkedMapOf<String, SiteVideoItem>()
    private var currentStateSnapshot = Mode2SiteState(
        hiddenSiteCount = hiddenSourceStore.sites(blacklistStore.blockedDomains).size,
        statusMessageKey = Mode2StatusKind.IDLE,
    )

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
                    hiddenSiteCount = hiddenSourceStore.sites(blacklistStore.blockedDomains).size,
                    statusMessageKey = Mode2StatusKind.INVALID_URL,
                    errorHost = null,
                    pageIndex = 0,
                    canContinueScan = false,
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
                    hiddenSiteCount = hiddenSourceStore.sites(blocked).size,
                    statusMessageKey = Mode2StatusKind.SITE_BLACKLISTED,
                    errorHost = normalizedHost,
                    pageIndex = 0,
                    canContinueScan = false,
                )
                currentStateSnapshot
            }
            publishState(next)
            return false
        }

        val hiddenSource = hiddenSourceStore.addOrTouchSite(entryUrl)
        clearThumbnails()
        val gen: Long
        val cancelFlag: AtomicBoolean
        val crawlFriends: Boolean
        val budgetNow: SiteCrawlBudget
        val initialSnapshot: Mode2SiteState
        synchronized(lock) {
            if (closed) return false
            cancelActiveLocked()
            lastContinuation = null
            gen = ++generation
            cancelFlag = AtomicBoolean(false)
            currentCancelFlag = cancelFlag
            lastCrawledRootUrl = hiddenSource?.siteRootUrl ?: entryUrl
            displayedItems.clear()
            crawlFriends = currentStateSnapshot.crawlFriendLinks
            budgetNow = crawlBudget
            initialSnapshot = currentStateSnapshot.copy(
                searching = true,
                pagesScanned = 0,
                pageBudget = budgetNow.effectiveMaxPages,
                activeSiteHost = normalizedHost,
                activeKeyword = "",
                hiddenSiteCount = hiddenSourceStore.sites(blacklistStore.blockedDomains).size,
                items = emptyList(),
                statusMessageKey = Mode2StatusKind.CRAWLING_SITE,
                errorHost = null,
                pageIndex = 0,
                canContinueScan = false,
            )
            currentStateSnapshot = initialSnapshot
        }
        publishState(initialSnapshot)

        submitTask {
            val summary = crawler.crawlSite(
                entryUrl = entryUrl,
                crawlFriendLinks = crawlFriends,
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
                    val item = rawItem.toSiteVideoItem()
                    val blockedNow = blacklistStore.blockedDomains
                    if (SiteBlacklistPolicy.isBlocked(item.pageUrl, blockedNow) ||
                        SiteBlacklistPolicy.isBlocked(item.host, blockedNow) ||
                        DownloadedPageUrlNormalizer.matches(item.pageUrl, downloadedPageUrls)) {
                        return@crawlSite
                    }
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
                },
            )

            val terminalState = synchronized(lock) {
                if (closed || gen != generation) return@synchronized null
                val finalBlocked = blacklistStore.blockedDomains
                val finalDownloaded = downloadedPageUrls
                summary.items.forEach { rawItem ->
                    val mapped = rawItem.toSiteVideoItem()
                    if (!SiteBlacklistPolicy.isBlocked(mapped.pageUrl, finalBlocked) &&
                        !SiteBlacklistPolicy.isBlocked(mapped.host, finalBlocked) &&
                        !DownloadedPageUrlNormalizer.matches(mapped.pageUrl, finalDownloaded)) {
                        putCachedItemLocked(mapped)
                        displayedItems[mapped.id] = mapped
                    }
                }
                scrubDisplayedAndCachedLocked(finalBlocked)
                scrubDownloadedLocked(finalDownloaded)
                val finalItems = sortCrawlItems(displayedItems.values)
                val status = mapCrawlOutcome(summary.outcome, finalItems.isNotEmpty(), cancelFlag.get())
                val allowContinue = !cancelFlag.get() && summary.hasMorePages && summary.continuation != null
                lastContinuation = if (allowContinue) summary.continuation else null
                val updated = currentStateSnapshot.copy(
                    searching = false,
                    pagesScanned = summary.pagesScanned,
                    pageBudget = summary.pageBudget,
                    hiddenSiteCount = hiddenSourceStore.sites(finalBlocked).size,
                    items = finalItems,
                    statusMessageKey = status,
                    errorHost = summary.errorHost,
                    canContinueScan = allowContinue,
                )
                currentStateSnapshot = updated.copy(pageIndex = updated.clampedPageIndex)
                currentStateSnapshot
            }
            if (terminalState != null) publishState(terminalState)
        }
        return true
    }

    fun continueScan(): Boolean {
        val cont: SiteCrawlContinuation
        val gen: Long
        val cancelFlag: AtomicBoolean
        val budgetNow: SiteCrawlBudget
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
            val isKeyword = currentStateSnapshot.activeKeyword.isNotBlank()
            initialSnapshot = currentStateSnapshot.copy(
                searching = true,
                pageBudget = currentStateSnapshot.pagesScanned + budgetNow.effectiveMaxPages,
                canContinueScan = false,
                statusMessageKey = if (isKeyword) Mode2StatusKind.SEARCHING_SITE else Mode2StatusKind.CRAWLING_SITE,
                errorHost = null,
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

            val terminalState = synchronized(lock) {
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
                val status = mapCrawlOutcome(summary.outcome, finalItems.isNotEmpty(), cancelFlag.get())
                val allowContinue = !cancelFlag.get() && summary.hasMorePages && summary.continuation != null
                lastContinuation = if (allowContinue) summary.continuation else null
                val updated = currentStateSnapshot.copy(
                    searching = false,
                    pagesScanned = summary.pagesScanned,
                    pageBudget = summary.pageBudget,
                    hiddenSiteCount = hiddenSourceStore.sites(finalBlocked).size,
                    items = finalItems,
                    statusMessageKey = status,
                    errorHost = if (finalItems.isEmpty()) summary.errorHost else null,
                    canContinueScan = allowContinue,
                )
                currentStateSnapshot = updated.copy(pageIndex = updated.clampedPageIndex)
                currentStateSnapshot
            }
            if (terminalState != null) publishState(terminalState)
        }
        return true
    }

    fun searchKeyword(keyword: String): Boolean {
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
                    hiddenSiteCount = hiddenSourceStore.sites(blacklistStore.blockedDomains).size,
                    statusMessageKey = Mode2StatusKind.INVALID_KEYWORD,
                    errorHost = null,
                    pageIndex = 0,
                    canContinueScan = false,
                )
                currentStateSnapshot
            }
            publishState(next)
            return false
        }

        val blocked = blacklistStore.blockedDomains
        val hiddenSites = hiddenSourceStore.sites(blocked)
        val orderedRoots = buildList {
            val preferredRoot = synchronized(lock) { lastCrawledRootUrl }
            val activeRoot = preferredRoot?.let { root ->
                hiddenSites.firstOrNull { it.siteRootUrl == root }
            }
            if (activeRoot != null) add(activeRoot.siteRootUrl)
            hiddenSites.forEach { site ->
                if (site.siteRootUrl !in this) add(site.siteRootUrl)
            }
        }

        val gen: Long
        val cancelFlag: AtomicBoolean
        val crawlFriends: Boolean
        val budgetNow: SiteCrawlBudget
        val initialSnapshot: Mode2SiteState
        synchronized(lock) {
            if (closed) return false
            cancelActiveLocked()
            lastContinuation = null
            scrubDisplayedAndCachedLocked(blocked)
            scrubDownloadedLocked(downloadedPageUrls)
            val cacheMatches = matchCachedItemsLocked(terms, blocked, downloadedPageUrls)
            displayedItems.clear()
            cacheMatches.forEach { displayedItems[it.id] = it }
            budgetNow = crawlBudget

            if (orderedRoots.isEmpty()) {
                val status = if (cacheMatches.isNotEmpty()) Mode2StatusKind.COMPLETED else Mode2StatusKind.NO_HIDDEN_SITES
                currentStateSnapshot = currentStateSnapshot.copy(
                    searching = false,
                    pagesScanned = 0,
                    pageBudget = budgetNow.effectiveMaxPages,
                    activeKeyword = trimmed,
                    hiddenSiteCount = 0,
                    items = cacheMatches,
                    statusMessageKey = status,
                    errorHost = null,
                    pageIndex = 0,
                    canContinueScan = false,
                )
                initialSnapshot = currentStateSnapshot
            } else {
                gen = ++generation
                cancelFlag = AtomicBoolean(false)
                currentCancelFlag = cancelFlag
                crawlFriends = currentStateSnapshot.crawlFriendLinks
                currentStateSnapshot = currentStateSnapshot.copy(
                    searching = true,
                    pagesScanned = 0,
                    pageBudget = budgetNow.effectiveMaxPages,
                    activeKeyword = trimmed,
                    hiddenSiteCount = hiddenSites.size,
                    items = cacheMatches,
                    statusMessageKey = Mode2StatusKind.SEARCHING_SITE,
                    errorHost = null,
                    pageIndex = 0,
                    canContinueScan = false,
                )
                val snapshot = currentStateSnapshot
                publishState(snapshot)

                submitTask {
                    val summary = crawler.searchSitesWithKeyword(
                        siteRootUrls = orderedRoots,
                        keyword = trimmed,
                        crawlFriendLinks = crawlFriends,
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
                            val item = rawItem.toSiteVideoItem()
                            val blockedNow = blacklistStore.blockedDomains
                            if (SiteBlacklistPolicy.isBlocked(item.pageUrl, blockedNow) ||
                                SiteBlacklistPolicy.isBlocked(item.host, blockedNow) ||
                                DownloadedPageUrlNormalizer.matches(item.pageUrl, downloadedPageUrls)) {
                                return@searchSitesWithKeyword
                            }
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
                        },
                    )

                    val terminalState = synchronized(lock) {
                        if (closed || gen != generation) return@synchronized null
                        val finalBlocked = blacklistStore.blockedDomains
                        val finalDownloaded = downloadedPageUrls
                        summary.items.forEach { rawItem ->
                            val mapped = rawItem.toSiteVideoItem().copy(keywordMatched = true)
                            if (!SiteBlacklistPolicy.isBlocked(mapped.pageUrl, finalBlocked) &&
                                !SiteBlacklistPolicy.isBlocked(mapped.host, finalBlocked) &&
                                !DownloadedPageUrlNormalizer.matches(mapped.pageUrl, finalDownloaded)) {
                                putCachedItemLocked(mapped)
                                displayedItems[mapped.id] = mapped
                            }
                        }
                        scrubDisplayedAndCachedLocked(finalBlocked)
                        scrubDownloadedLocked(finalDownloaded)
                        val finalItems = sortKeywordItems(displayedItems.values)
                        val status = mapCrawlOutcome(summary.outcome, finalItems.isNotEmpty(), cancelFlag.get())
                        val allowContinue = !cancelFlag.get() && summary.hasMorePages && summary.continuation != null
                        lastContinuation = if (allowContinue) summary.continuation else null
                        val updated = currentStateSnapshot.copy(
                            searching = false,
                            pagesScanned = summary.pagesScanned,
                            pageBudget = summary.pageBudget,
                            hiddenSiteCount = hiddenSourceStore.sites(finalBlocked).size,
                            items = finalItems,
                            statusMessageKey = status,
                            errorHost = if (finalItems.isEmpty()) summary.errorHost else null,
                            canContinueScan = allowContinue,
                        )
                        currentStateSnapshot = updated.copy(pageIndex = updated.clampedPageIndex)
                        currentStateSnapshot
                    }
                    if (terminalState != null) publishState(terminalState)
                }
                return true
            }
        }
        publishState(initialSnapshot)
        return true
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
            cancelActiveLocked()
            lastContinuation = null
            currentStateSnapshot = currentStateSnapshot.copy(
                searching = false,
                canContinueScan = false,
                statusMessageKey = if (wasSearching) Mode2StatusKind.STOPPED else currentStateSnapshot.statusMessageKey,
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
            cancelActiveLocked()
            lastContinuation = null
            val status = if (currentStateSnapshot.items.isNotEmpty()) Mode2StatusKind.COMPLETED else Mode2StatusKind.STOPPED
            currentStateSnapshot = currentStateSnapshot.copy(
                searching = false,
                canContinueScan = false,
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
            }
            keepIds = HashSet<String>(cachedItems.size + displayedItems.size).apply {
                addAll(cachedItems.keys)
                addAll(displayedItems.keys)
            }
            val activeBlocked = blockedDomains.isNotEmpty() && currentStateSnapshot.activeSiteHost?.let {
                SiteBlacklistPolicy.isBlocked(it, blockedDomains)
            } == true
            if (activeBlocked && currentStateSnapshot.searching) {
                cancelActiveLocked()
            }
            val remaining = if (currentStateSnapshot.activeKeyword.isNotBlank()) {
                sortKeywordItems(displayedItems.values)
            } else {
                sortCrawlItems(displayedItems.values)
            }
            currentStateSnapshot = currentStateSnapshot.copy(
                searching = if (activeBlocked) false else currentStateSnapshot.searching,
                activeSiteHost = if (activeBlocked) null else currentStateSnapshot.activeSiteHost,
                hiddenSiteCount = hiddenSourceStore.sites(blockedDomains).size,
                items = remaining,
                statusMessageKey = if (activeBlocked) Mode2StatusKind.SITE_BLACKLISTED else currentStateSnapshot.statusMessageKey,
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
                hiddenSiteCount = hiddenSourceStore.sites(blacklistStore.blockedDomains).size,
                items = emptyList(),
                statusMessageKey = Mode2StatusKind.IDLE,
                errorHost = null,
                pageIndex = 0,
                canContinueScan = false,
            )
            currentStateSnapshot
        }
        publishState(next)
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
    ): List<SiteVideoItem> = cachedItems.values
        .asSequence()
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
        private const val MAX_CACHED_ITEMS = 500
        private const val MAX_THUMBNAIL_CACHE = 24
        private const val MAX_THUMBNAIL_ATTEMPTS = 120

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
