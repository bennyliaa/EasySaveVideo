package com.easysavevideo.providers.general

import com.easysavevideo.commons.CommonsFailure
import com.easysavevideo.commons.Json
import com.easysavevideo.commons.StrictJson
import com.easysavevideo.commons.isWellFormedUnicode
import com.easysavevideo.commons.longOrNull
import com.easysavevideo.commons.objectValue
import com.easysavevideo.commons.stringOrNull
import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.discovery.ChineseScriptConverter
import com.easysavevideo.discovery.DiscoveryCancellation
import com.easysavevideo.discovery.DiscoveryError
import com.easysavevideo.discovery.DiscoveryFailure
import com.easysavevideo.discovery.DiscoveryOperation
import com.easysavevideo.discovery.DownloadedPageUrlNormalizer
import com.easysavevideo.discovery.ProviderDescriptor
import com.easysavevideo.discovery.ProviderPage
import com.easysavevideo.discovery.ProviderProgressScope
import com.easysavevideo.discovery.QueryRelevanceMatcher
import com.easysavevideo.discovery.RawVideoResult
import com.easysavevideo.discovery.ResultNormalizer
import com.easysavevideo.discovery.SearchProfile
import com.easysavevideo.discovery.SearchRequest
import com.easysavevideo.discovery.SiteBlacklistPolicy
import com.easysavevideo.discovery.ValidationLevel
import com.easysavevideo.discovery.VideoSearchProvider
import com.easysavevideo.providers.ProviderHttpTransport
import com.easysavevideo.providers.PublicProviderHttpClient
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * General public web video search provider backed exclusively by general web/video search
 * engines (Bing Video Search, Yahoo Video Search, DuckDuckGo Video Search, Sogou Video Search,
 * and Baidu Mobile Video Search).
 * Contains zero site-specific vertical scrapers and zero hardcoded target website lists;
 * site exclusions are derived strictly from the user's dynamic blacklist.
 */
class BingVideoSearchProvider(
    baseUrl: String = DEFAULT_BASE_URL,
    client: OkHttpClient? = null,
    private val clock: EpochClock = EpochClock(System::currentTimeMillis),
    private val transportOverride: ProviderHttpTransport? = null,
    private val blacklistedDomains: () -> Set<String> = { emptySet() },
    private val excludedPageUrls: () -> Set<String> = { emptySet() },
) : VideoSearchProvider {
    private val sharedOkHttp: OkHttpClient? = client ?: if (transportOverride == null) {
        runCatching { PublicProviderHttpClient.createSharedBaseOkHttpClient() }.getOrNull()
    } else {
        null
    }
    private val http = PublicProviderHttpClient(baseUrl, sharedOkHttp, clock, transportOverride)
    private val liveBingBaseUrl: String = if (baseUrl == DEFAULT_BASE_URL) CN_BING_BASE_URL else baseUrl
    private val globalBingBaseUrl: String = if (baseUrl == DEFAULT_BASE_URL) DEFAULT_BASE_URL else liveBingBaseUrl
    private val bingCnSlot1Http: PublicProviderHttpClient? = supplementalClient(liveBingBaseUrl, sharedOkHttp)
    private val bingCnSlot2Http: PublicProviderHttpClient? = supplementalClient(liveBingBaseUrl, sharedOkHttp)
    private val bingCnSlot3Http: PublicProviderHttpClient? = supplementalClient(liveBingBaseUrl, sharedOkHttp)
    private val bingCnSlot4Http: PublicProviderHttpClient? = supplementalClient(liveBingBaseUrl, sharedOkHttp)
    private val bingGlobalSlot1Http: PublicProviderHttpClient? = supplementalClient(globalBingBaseUrl, sharedOkHttp)
    private val bingGlobalSlot2Http: PublicProviderHttpClient? = supplementalClient(globalBingBaseUrl, sharedOkHttp)
    private val bingGlobalSlot3Http: PublicProviderHttpClient? = supplementalClient(globalBingBaseUrl, sharedOkHttp)
    private val bingGlobalSlot4Http: PublicProviderHttpClient? = supplementalClient(globalBingBaseUrl, sharedOkHttp)
    private val bingNegCnHttp: PublicProviderHttpClient? = supplementalClient(liveBingBaseUrl, sharedOkHttp)
    private val bingNegGlobalHttp: PublicProviderHttpClient? = supplementalClient(globalBingBaseUrl, sharedOkHttp)
    private val yahooSlot1Http: PublicProviderHttpClient? = supplementalClient(YAHOO_VIDEO_BASE_URL, sharedOkHttp)
    private val yahooSlot2Http: PublicProviderHttpClient? = supplementalClient(YAHOO_VIDEO_BASE_URL, sharedOkHttp)
    private val yahooSlot3Http: PublicProviderHttpClient? = supplementalClient(YAHOO_VIDEO_BASE_URL, sharedOkHttp)
    private val yahooHkSlot1Http: PublicProviderHttpClient? = supplementalClient(YAHOO_HK_VIDEO_BASE_URL, sharedOkHttp)
    private val yahooHkSlot2Http: PublicProviderHttpClient? = supplementalClient(YAHOO_HK_VIDEO_BASE_URL, sharedOkHttp)
    private val yahooHkSlot3Http: PublicProviderHttpClient? = supplementalClient(YAHOO_HK_VIDEO_BASE_URL, sharedOkHttp)
    private val yahooTwHttp: PublicProviderHttpClient? = supplementalClient(YAHOO_TW_VIDEO_BASE_URL, sharedOkHttp)
    private val ddgHtmlHttp: PublicProviderHttpClient? = supplementalClient(DUCKDUCKGO_BASE_URL, sharedOkHttp)
    private val ddgApiHttp: PublicProviderHttpClient? = supplementalClient(DUCKDUCKGO_BASE_URL, sharedOkHttp)
    private val sogouHttp: PublicProviderHttpClient? = supplementalClient(SOGOU_BASE_URL, sharedOkHttp)
    private val sogouJsonHttp: PublicProviderHttpClient? = supplementalClient(SOGOU_BASE_URL, sharedOkHttp)
    private val sogouSlot2Http: PublicProviderHttpClient? = supplementalClient(SOGOU_BASE_URL, sharedOkHttp)
    private val sogouJson2Http: PublicProviderHttpClient? = supplementalClient(SOGOU_BASE_URL, sharedOkHttp)
    private val baiduSlot1Http: PublicProviderHttpClient? = supplementalClient(BAIDU_DESKTOP_BASE_URL, sharedOkHttp)
    private val baiduSlot2Http: PublicProviderHttpClient? = supplementalClient(BAIDU_DESKTOP_BASE_URL, sharedOkHttp)
    private val observedBaiduBlockedCounts = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
    private val observedGeneralBlockedCounts = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
    private val observedYahooBlockedCounts = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
    private val observedDdgBlockedCounts = java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>()
    private val ddgVqdCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val yahooUnreachableUntilMs = AtomicLong(0L)
    private val ddgUnreachableUntilMs = AtomicLong(0L)

    private fun supplementalClient(url: String, shared: OkHttpClient?): PublicProviderHttpClient? =
        if (transportOverride == null) {
            runCatching { PublicProviderHttpClient(url, shared, clock, null) }.getOrNull()
        } else {
            null
        }

    override val descriptor = ProviderDescriptor(
        id = PROVIDER_ID,
        version = VERSION,
        progressScope = ProviderProgressScope.SESSION,
    )

    override fun refusal(profile: SearchProfile): DiscoveryError? = when {
        profile.query.isBlank() || profile.query.length > 512 ||
            profile.query.any { it.isISOControl() } || !isWellFormedUnicode(profile.query) -> DiscoveryError.INVALID_QUERY
        else -> null
    }

    override fun search(request: SearchRequest, operation: DiscoveryOperation): ProviderPage {
        refusal(request.profile)?.let { throw DiscoveryFailure(it) }
        if (request.profile.filters.sourceNamespaces.isNotEmpty() &&
            request.profile.filters.sourceNamespaces.none { it.equals(PROVIDER_ID, ignoreCase = true) }
        ) {
            return ProviderPage(exhausted = true)
        }
        if (request.progress?.exhausted == true) return ProviderPage(exhausted = true)
        val query = request.profile.query.trim()
        val safeSearch = request.profile.filters.safeSearch
        val locale = request.profile.locale
        val headers = requestHeaders(locale)
        val blocked = runCatching { blacklistedDomains() }.getOrDefault(emptySet())
        val excluded = runCatching { excludedPageUrls() }.getOrDefault(emptySet())

        // Scripted test transport path: preserve exact 1-for-1 request semantics.
        if (transportOverride != null) {
            val first = parseCursor(request.progress?.cursor)
            return fetchSingleBingOffset(
                query = query,
                first = first,
                safeSearch = safeSearch,
                locale = locale,
                headers = headers,
                blocked = blocked,
                excluded = excluded,
                hasProgress = request.progress != null,
                operation = operation,
            )
        }

        if (!QueryRelevanceMatcher.hasSearchableTerm(query)) {
            return ProviderPage(exhausted = true)
        }
        val upstreamQuery = cleanUpstreamQuery(query)
        val maxReturn = minOf(MAX_RETURNED_ITEMS, request.maxResultCount.coerceIn(1, 100))
        val targetYield = request.desiredResultCount.coerceIn(1, maxReturn)

        var batchNum = parseBatchCursor(request.progress?.cursor)
        var totalBytes = 0L
        var lastError: DiscoveryFailure? = null
        val accumulatedRaw = ArrayList<RawVideoResult>()
        val seenCanonicalUrls = LinkedHashSet<String>(request.knownPageUrls)
        var batchesCompleted = 0

        while (batchNum <= MAX_GENERAL_BATCH) {
            if (operation.cancellation.isCancelled || Thread.currentThread().isInterrupted) {
                throw DiscoveryFailure(DiscoveryError.CANCELLED)
            }
            val nowStart = clock.nowMillis()
            val totalRemaining = operation.context.deadlineEpochMillis - nowStart
            if (totalRemaining <= 3_200L) {
                if (accumulatedRaw.isNotEmpty() || batchesCompleted > 0) {
                    return ProviderPage(
                        results = interleaveByHost(accumulatedRaw, maxReturn),
                        nextCursor = formatBatchCursor(batchNum),
                        exhausted = false,
                        responseBytes = totalBytes,
                    )
                }
                if (totalRemaining <= 0L) throw DiscoveryFailure(DiscoveryError.DEADLINE_EXCEEDED)
            }

            val (branches, allPlannedExhausted) = buildGeneralBatchBranches(
                batchNum = batchNum,
                query = upstreamQuery,
                safeSearch = safeSearch,
                locale = locale,
                headers = headers,
                blocked = blocked,
                excluded = excluded,
            )
            if (branches.isEmpty()) {
                return ProviderPage(
                    results = interleaveByHost(accumulatedRaw, maxReturn),
                    nextCursor = null,
                    exhausted = true,
                    responseBytes = totalBytes,
                )
            }

            val availableForBatch = (totalRemaining - 3_200L).coerceAtLeast(1_200L)
            val hardDeadline = nowStart + minOf(BATCH_BUDGET_MS, availableForBatch)
            val subCancels = branches.map { DiscoveryCancellation() }
            val pagesByOrder = arrayOfNulls<ProviderPage>(branches.size)
            val errorsByOrder = arrayOfNulls<DiscoveryFailure>(branches.size)
            val doneLatch = CountDownLatch(branches.size)
            val parentHandle = operation.cancellation.onCancel {
                subCancels.forEach(DiscoveryCancellation::cancel)
            }

            try {
                for (idx in branches.indices) {
                    val spec = branches[idx]
                    val subCancel = subCancels[idx]
                    val branchDeadline = minOf(hardDeadline, nowStart + spec.budgetMs)
                    val subOp = DiscoveryOperation(
                        operation.context.copy(
                            deadlineEpochMillis = branchDeadline,
                            cancelToken = subCancel,
                        ),
                        subCancel,
                    )
                    try {
                        GENERAL_SEARCH_EXECUTOR.execute {
                            try {
                                pagesByOrder[idx] = spec.run(subOp)
                            } catch (failure: DiscoveryFailure) {
                                errorsByOrder[idx] = failure
                            } catch (_: Throwable) {
                                errorsByOrder[idx] = DiscoveryFailure(DiscoveryError.PROVIDER_FAILURE, retryable = true)
                            } finally {
                                doneLatch.countDown()
                            }
                        }
                    } catch (_: Throwable) {
                        errorsByOrder[idx] = DiscoveryFailure(DiscoveryError.PROVIDER_FAILURE, retryable = true)
                        doneLatch.countDown()
                    }
                }

                while (true) {
                    if (operation.cancellation.isCancelled || Thread.currentThread().isInterrupted) {
                        throw DiscoveryFailure(DiscoveryError.CANCELLED)
                    }
                    val rem = hardDeadline - clock.nowMillis()
                    if (rem <= 0L) break
                    if (doneLatch.await(minOf(200L, rem), TimeUnit.MILLISECONDS)) break
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw DiscoveryFailure(DiscoveryError.CANCELLED)
            } finally {
                parentHandle.cancel()
                subCancels.forEach(DiscoveryCancellation::cancel)
                runCatching { doneLatch.await(400L, TimeUnit.MILLISECONDS) }
            }

            if (operation.cancellation.isCancelled || Thread.currentThread().isInterrupted) {
                throw DiscoveryFailure(DiscoveryError.CANCELLED)
            }

            batchesCompleted++
            var anyBranchSucceeded = false
            var anyBranchNotExhausted = !allPlannedExhausted
            var yahooAttempted = 0
            var yahooFailed = 0
            var ddgAttempted = 0
            var ddgFailed = 0
            for (idx in branches.indices) {
                val grp = branches[idx].engineGroup
                if (grp == "yahoo") yahooAttempted++
                if (grp == "ddg") ddgAttempted++
                val page = pagesByOrder[idx]
                if (page != null) {
                    anyBranchSucceeded = true
                    if (!page.exhausted) anyBranchNotExhausted = true
                    totalBytes = (totalBytes + page.responseBytes).coerceAtMost(PublicProviderHttpClient.MAX_BODY_BYTES)
                    for (item in page.results) {
                        if (SiteBlacklistPolicy.isBlocked(item.pageUrl, blocked)) continue
                        if (DownloadedPageUrlNormalizer.matches(item.pageUrl, excluded)) continue
                        if (!QueryRelevanceMatcher.titleContainsQuery(item.title, query)) continue
                        val canonical = ResultNormalizer.canonicalUrl(item.pageUrl) ?: item.pageUrl
                        if (seenCanonicalUrls.add(canonical)) {
                            accumulatedRaw += item
                        }
                    }
                } else {
                    if (grp == "yahoo") yahooFailed++
                    if (grp == "ddg") ddgFailed++
                    val err = errorsByOrder[idx]
                    if (err != null && lastError == null) lastError = err
                }
            }
            val nowAfterBatch = clock.nowMillis()
            if (yahooAttempted > 0 && yahooFailed == yahooAttempted) {
                yahooUnreachableUntilMs.set(nowAfterBatch + UNREACHABLE_ENGINE_COOLDOWN_MS)
            }
            if (ddgAttempted > 0 && ddgFailed == ddgAttempted) {
                ddgUnreachableUntilMs.set(nowAfterBatch + UNREACHABLE_ENGINE_COOLDOWN_MS)
            }

            val hasMoreBatches = batchNum < MAX_GENERAL_BATCH && anyBranchNotExhausted
            val nextCursor = if (hasMoreBatches) formatBatchCursor(batchNum + 1) else null

            // Return as soon as we have collected enough new valid items to satisfy the user's page baseline!
            if (accumulatedRaw.size >= targetYield) {
                return ProviderPage(
                    results = interleaveByHost(accumulatedRaw, maxReturn),
                    nextCursor = nextCursor,
                    exhausted = nextCursor == null,
                    responseBytes = totalBytes,
                )
            }

            if (nextCursor == null) {
                if (accumulatedRaw.isEmpty() && !anyBranchSucceeded && lastError != null) throw lastError
                return ProviderPage(
                    results = interleaveByHost(accumulatedRaw, maxReturn),
                    nextCursor = null,
                    exhausted = true,
                    responseBytes = totalBytes,
                )
            }

            // Always commit and advance nextCursor after each single <=3.4s batch so the 15s runtime
            // deadline can never truncate cursor progress; VideoDiscoveryCoordinator re-pumps in 0ms.
            return ProviderPage(
                results = interleaveByHost(accumulatedRaw, maxReturn),
                nextCursor = nextCursor,
                exhausted = false,
                responseBytes = totalBytes,
            )
        }

        if (accumulatedRaw.isNotEmpty()) {
            return ProviderPage(
                results = interleaveByHost(accumulatedRaw, maxReturn),
                nextCursor = null,
                exhausted = true,
                responseBytes = totalBytes,
            )
        }
        if (lastError != null) throw lastError
        return ProviderPage(exhausted = true, responseBytes = totalBytes)
    }

    private data class BranchSpec(
        val budgetMs: Long,
        val engineGroup: String = "other",
        val run: (DiscoveryOperation) -> ProviderPage,
    )

    private fun topObservedBlockedDomains(
        counts: java.util.concurrent.ConcurrentHashMap<String, AtomicInteger> = observedGeneralBlockedCounts,
    ): List<String> =
        counts.entries
            .sortedByDescending { it.value.get() }
            .map { it.key }

    private fun buildGeneralBatchBranches(
        batchNum: Int,
        query: String,
        safeSearch: Boolean,
        locale: String,
        headers: Map<String, String>,
        blocked: Set<String>,
        excluded: Set<String>,
    ): Pair<List<BranchSpec>, Boolean> {
        val out = ArrayList<BranchSpec>(18)
        val nowMs = clock.nowMillis()
        val prioritizedGeneralBlocked = topObservedBlockedDomains()
        val cnPool = ArrayDeque(listOfNotNull(bingCnSlot1Http ?: http, bingCnSlot2Http, bingCnSlot3Http, bingCnSlot4Http))
        val globalPool = ArrayDeque(listOfNotNull(bingGlobalSlot1Http, bingGlobalSlot2Http, bingGlobalSlot3Http, bingGlobalSlot4Http))
        val slotsPerBatch = 5
        val (bingBatch, bingExhausted) = buildBingFacetSpecs(
            rawQuery = query,
            blocked = blocked,
            pageNum = batchNum,
            slotsPerPage = slotsPerBatch,
        )
        for (idx in bingBatch.indices) {
            val spec = bingBatch[idx]
            val preferGlobal = spec.marketCc in setOf("tw", "hk", "us", "gb", "au", "ca", "in", "sg") ||
                (spec.marketCc == null && idx % 2 == 1)
            val slotClient = if (preferGlobal) {
                globalPool.removeFirstOrNull() ?: cnPool.removeFirstOrNull()
            } else {
                cnPool.removeFirstOrNull() ?: globalPool.removeFirstOrNull()
            } ?: break
            val facetLocale = when (spec.marketCc) {
                "tw" -> "zh-TW"
                "hk" -> "zh-HK"
                "cn" -> "zh-CN"
                "us" -> "en-US"
                "gb" -> "en-GB"
                "au" -> "en-AU"
                "ca" -> "en-CA"
                "in" -> "en-IN"
                "sg" -> "en-SG"
                else -> locale
            }
            val facetHeaders = if (facetLocale == locale) headers else requestHeaders(facetLocale)
            val markEx = bingExhausted && idx == bingBatch.lastIndex
            out += BranchSpec(BING_FACET_BUDGET_MS, "bing") { subOp ->
                fetchBingFacet(
                    client = slotClient,
                    spec = spec,
                    safeSearch = safeSearch,
                    locale = facetLocale,
                    headers = facetHeaders,
                    blocked = blocked,
                    excluded = excluded,
                    exhaustedAfterPage = markEx,
                    operation = subOp,
                )
            }
        }

        val negBingSlots = listOfNotNull(bingNegCnHttp, bingNegGlobalHttp)
        var bingNegExhausted = true
        if (negBingSlots.isNotEmpty() && blocked.isNotEmpty() && !query.contains("-site:", ignoreCase = true)) {
            val (negSpecs, nEx) = buildBingNegativeSpecs(
                rawQuery = query,
                blocked = blocked,
                batchIndex = batchNum - 1,
                slotsPerBatch = negBingSlots.size,
                prioritizedBlocked = prioritizedGeneralBlocked,
            )
            bingNegExhausted = nEx
            for (idx in negSpecs.indices) {
                val nSpec = negSpecs[idx]
                val nClient = if (nSpec.marketCc != null) {
                    bingNegGlobalHttp ?: bingNegCnHttp
                } else {
                    bingNegCnHttp ?: bingNegGlobalHttp
                } ?: break
                val nLocale = when (nSpec.marketCc) {
                    "tw" -> "zh-TW"
                    "hk" -> "zh-HK"
                    "us" -> "en-US"
                    "gb" -> "en-GB"
                    else -> locale
                }
                val nHeaders = if (nLocale == locale) headers else requestHeaders(nLocale)
                val markEx = nEx && idx == negSpecs.lastIndex
                out += BranchSpec(BING_FACET_BUDGET_MS, "bing") { subOp ->
                    fetchBingFacet(
                        client = nClient,
                        spec = nSpec,
                        safeSearch = safeSearch,
                        locale = nLocale,
                        headers = nHeaders,
                        blocked = blocked,
                        excluded = excluded,
                        exhaustedAfterPage = markEx,
                        operation = subOp,
                    )
                }
            }
        }

        val usYahooPool = ArrayDeque(listOfNotNull(yahooSlot1Http, yahooSlot2Http, yahooSlot3Http))
        val hkYahooPool = ArrayDeque(listOfNotNull(yahooHkSlot1Http, yahooHkSlot2Http, yahooHkSlot3Http))
        val twYahooPool = ArrayDeque(listOfNotNull(yahooTwHttp))
        val totalYahooSlots = if (query.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }) {
            minOf(3, hkYahooPool.size + usYahooPool.size)
        } else {
            minOf(3, usYahooPool.size + hkYahooPool.size)
        }
        var yahooExhausted = true
        if (totalYahooSlots > 0 && nowMs >= yahooUnreachableUntilMs.get() &&
            !SiteBlacklistPolicy.isBlocked("https://video.search.yahoo.com/", blocked)
        ) {
            val prioritizedYahoo = topObservedBlockedDomains(observedYahooBlockedCounts)
            val (yahooSpecs, yEx) = buildYahooGeneralSpecs(
                rawQuery = query,
                blocked = blocked,
                batchIndex = batchNum - 1,
                slotsPerBatch = totalYahooSlots,
                prioritizedBlocked = prioritizedYahoo,
            )
            yahooExhausted = yEx
            for (idx in yahooSpecs.indices) {
                val ySpec = yahooSpecs[idx]
                val yClient = when (ySpec.region) {
                    "hk-trad", "hk" -> hkYahooPool.removeFirstOrNull() ?: usYahooPool.removeFirstOrNull() ?: twYahooPool.removeFirstOrNull()
                    "tw" -> twYahooPool.removeFirstOrNull() ?: hkYahooPool.removeFirstOrNull() ?: usYahooPool.removeFirstOrNull()
                    else -> usYahooPool.removeFirstOrNull() ?: hkYahooPool.removeFirstOrNull() ?: twYahooPool.removeFirstOrNull()
                } ?: break
                val markEx = yEx && idx == yahooSpecs.lastIndex
                out += BranchSpec(YAHOO_BUDGET_MS, "yahoo") { subOp ->
                    fetchYahooGeneral(yClient, ySpec, safeSearch, locale, blocked, excluded, markEx, subOp)
                }
            }
        }

        var ddgExhausted = true
        if (ddgHtmlHttp != null && ddgApiHttp != null && nowMs >= ddgUnreachableUntilMs.get() &&
            !SiteBlacklistPolicy.isBlocked("https://duckduckgo.com/", blocked)
        ) {
            val prioritizedDdg = topObservedBlockedDomains(observedDdgBlockedCounts)
            val (ddgSpecs, dEx) = buildDuckDuckGoGeneralSpecs(
                rawQuery = query,
                blocked = blocked,
                batchIndex = batchNum - 1,
                slotsPerBatch = 1,
                prioritizedBlocked = prioritizedDdg,
            )
            ddgExhausted = dEx
            val dSpec = ddgSpecs.firstOrNull()
            if (dSpec != null) {
                out += BranchSpec(DDG_BUDGET_MS, "ddg") { subOp ->
                    fetchDuckDuckGoGeneral(ddgHtmlHttp, ddgApiHttp, dSpec, safeSearch, locale, blocked, excluded, dEx, subOp)
                }
            }
        }

        var sogouExhausted = true
        if (sogouHttp != null && !SiteBlacklistPolicy.isBlocked("https://v.sogou.com/", blocked) && batchNum <= MAX_SOGOU_PAGE) {
            val (sogouQueries, sEx) = buildSogouFacetQueries(query, batchNum)
            sogouExhausted = sEx || batchNum >= MAX_SOGOU_PAGE
            val sq1 = sogouQueries.getOrNull(0)
            if (sq1 != null) {
                val markEx1 = sogouExhausted && (sogouSlot2Http == null || sogouQueries.size == 1)
                out += BranchSpec(SOGOU_BUDGET_MS, "sogou") { subOp ->
                    fetchSogouGeneral(sogouHttp, sogouJsonHttp, sq1.first, sq1.second, safeSearch, locale, blocked, excluded, markEx1, subOp)
                }
            }
            val sq2 = sogouQueries.getOrNull(1)
            if (sogouSlot2Http != null && sq2 != null) {
                out += BranchSpec(SOGOU_BUDGET_MS, "sogou") { subOp ->
                    fetchSogouGeneral(sogouSlot2Http, sogouJson2Http, sq2.first, sq2.second, safeSearch, locale, blocked, excluded, sogouExhausted, subOp)
                }
            }
        }

        val baiduSlots = listOfNotNull(baiduSlot1Http, baiduSlot2Http)
        var baiduExhausted = true
        if (baiduSlots.isNotEmpty() && !SiteBlacklistPolicy.isBlocked("https://www.baidu.com/", blocked) &&
            !SiteBlacklistPolicy.isBlocked("https://m.baidu.com/", blocked)
        ) {
            val baiduPrioritized = LinkedHashSet<String>().apply {
                addAll(topObservedBlockedDomains(observedBaiduBlockedCounts))
                addAll(prioritizedGeneralBlocked)
            }
            val (baiduSpecs, bEx) = buildBaiduGeneralSpecs(
                rawQuery = query,
                blocked = blocked,
                batchIndex = batchNum - 1,
                slotsPerBatch = baiduSlots.size,
                prioritizedBlocked = baiduPrioritized,
            )
            baiduExhausted = bEx
            for (idx in baiduSpecs.indices) {
                val bClient = baiduSlots.getOrNull(idx) ?: break
                val bSpec = baiduSpecs[idx]
                val markEx = bEx && idx == baiduSpecs.lastIndex
                out += BranchSpec(BAIDU_BRANCH_BUDGET_MS, "baidu") { subOp ->
                    fetchBaiduGeneral(bClient, bSpec, locale, blocked, excluded, markEx, subOp)
                }
            }
        }

        return out to (bingExhausted && bingNegExhausted && yahooExhausted && ddgExhausted && sogouExhausted && baiduExhausted)
    }

    private fun fetchYahooGeneral(
        client: PublicProviderHttpClient,
        spec: YahooGeneralSpec,
        safeSearch: Boolean,
        locale: String,
        blocked: Set<String>,
        excluded: Set<String>,
        exhaustedAfterBatch: Boolean,
        operation: DiscoveryOperation,
    ): ProviderPage {
        val params = mutableListOf(
            "p" to spec.query,
            "vm" to if (safeSearch) "r" else "p",
        )
        if (spec.startOffset > 1) {
            params += "b" to spec.startOffset.toString()
        }
        val uri = URI("${client.normalizedBaseUrl}/search/video?${encodeParams(params)}")
        val yahooLocale = when (spec.region) {
            "tw", "hk-trad" -> "zh-TW"
            "hk" -> "zh-HK"
            else -> if (spec.query.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }) locale else "en-US"
        }
        val yahooHeaders = requestHeaders(yahooLocale)
        val page = client.executeHtmlGet(
            uri = uri,
            headers = yahooHeaders,
            operation = operation,
            allowedRedirectHosts = ALLOWED_YAHOO_REDIRECT_HOSTS,
        ) { bytes, resolvedUri, check ->
            YahooVideoResponseParser.parse(
                bytes = bytes,
                baseUrl = resolvedUri.toASCIIString(),
                blocked = blocked,
                excluded = excluded,
                observedBlockedCounts = observedYahooBlockedCounts,
                check = check,
            )
        }
        return page.copy(nextCursor = null, exhausted = exhaustedAfterBatch)
    }

    private fun fetchDuckDuckGoGeneral(
        htmlClient: PublicProviderHttpClient,
        apiClient: PublicProviderHttpClient,
        spec: DuckDuckGoGeneralSpec,
        safeSearch: Boolean,
        locale: String,
        blocked: Set<String>,
        excluded: Set<String>,
        exhaustedAfterBatch: Boolean,
        operation: DiscoveryOperation,
    ): ProviderPage {
        val hasHan = spec.query.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
        val ddgHeaders = requestHeaders(if (hasHan) locale else "en-US")
        val cachedVqd = ddgVqdCache[spec.query]
        var vqd = cachedVqd
        var vqdBytes = 0L
        if (vqd.isNullOrEmpty()) {
            val htmlQs = encodeParams(
                listOf(
                    "q" to spec.query,
                    "iax" to "videos",
                    "ia" to "videos",
                ),
            )
            val htmlUri = URI("${htmlClient.normalizedBaseUrl}/?$htmlQs")
            var extractedVqd: String? = null
            val htmlPage = htmlClient.executeHtmlGet(
                uri = htmlUri,
                headers = ddgHeaders,
                operation = operation,
                allowedRedirectHosts = ALLOWED_DDG_REDIRECT_HOSTS,
            ) { bytes, _, check ->
                check()
                extractedVqd = DuckDuckGoVideoResponseParser.extractVqdToken(bytes)
                ProviderPage(responseBytes = bytes.size.toLong())
            }
            vqdBytes = htmlPage.responseBytes
            vqd = extractedVqd
            if (!vqd.isNullOrEmpty()) {
                if (ddgVqdCache.size > 64) ddgVqdCache.clear()
                ddgVqdCache[spec.query] = vqd
            }
        }
        if (vqd.isNullOrEmpty()) {
            return ProviderPage(exhausted = true, responseBytes = vqdBytes)
        }
        val params = mutableListOf(
            "l" to spec.regionLocale,
            "o" to "json",
            "q" to spec.query,
            "vqd" to vqd,
            "f" to ",,,",
            "p" to if (safeSearch) "1" else "-1",
        )
        if (spec.offset > 0) {
            params += "s" to spec.offset.toString()
        }
        val apiUri = URI("${apiClient.normalizedBaseUrl}/v.js?${encodeParams(params)}")
        val apiHeaders = jsonHeaders(if (hasHan) locale else "en-US").toMutableMap().apply {
            put("Referer", "https://duckduckgo.com/")
        }
        val page = apiClient.executeJsonOrTextGet(
            uri = apiUri,
            headers = apiHeaders,
            operation = operation,
            allowedRedirectHosts = ALLOWED_DDG_REDIRECT_HOSTS,
        ) { bytes, check ->
            DuckDuckGoVideoResponseParser.parse(
                bytes = bytes,
                blocked = blocked,
                excluded = excluded,
                observedBlockedCounts = observedDdgBlockedCounts,
                check = check,
            )
        }
        return page.copy(
            nextCursor = null,
            exhausted = exhaustedAfterBatch,
            responseBytes = (vqdBytes + page.responseBytes).coerceAtMost(PublicProviderHttpClient.MAX_BODY_BYTES),
        )
    }

    private fun fetchBingFacet(
        client: PublicProviderHttpClient,
        spec: BingFacetSpec,
        safeSearch: Boolean,
        locale: String,
        headers: Map<String, String>,
        blocked: Set<String>,
        excluded: Set<String>,
        exhaustedAfterPage: Boolean,
        operation: DiscoveryOperation,
    ): ProviderPage {
        val sfx = ((spec.first - 1) / 35 + 1).coerceAtLeast(1)
        val params = mutableListOf(
            "q" to spec.facetQuery,
            "async" to "content",
            "first" to spec.first.toString(),
            "count" to "35",
            "SFX" to sfx.toString(),
            "adlt" to if (safeSearch) "strict" else "off",
        )
        val hasNegSite = spec.facetQuery.contains("-site:", ignoreCase = true)
        if (spec.marketCc != null && spec.marketLang != null) {
            if (!(hasNegSite && spec.marketLang.equals("zh-Hans", ignoreCase = true))) {
                params += "cc" to spec.marketCc
                params += "setlang" to spec.marketLang
            }
        } else if (!hasNegSite) {
            appendMarketParams(params, locale)
        }
        if (!spec.qft.isNullOrEmpty()) {
            params += "qft" to spec.qft
        }
        val asyncUri = URI("${client.normalizedBaseUrl}/videos/asyncv2?${encodeParams(params)}")
        val asyncPage = client.executeHtmlGet(
            uri = asyncUri,
            headers = headers,
            operation = operation,
            allowedRedirectHosts = ALLOWED_REDIRECT_HOSTS,
        ) { bytes, resolvedUri, check ->
            BingVideoResponseParser.parse(
                bytes,
                resolvedUri.toASCIIString(),
                spec.first,
                safeSearch,
                blocked,
                excluded,
                observedGeneralBlockedCounts,
                check,
            )
        }
        if (asyncPage.results.isNotEmpty() || !spec.qft.isNullOrEmpty() || spec.first > 1 || hasNegSite) {
            return asyncPage.copy(nextCursor = null, exhausted = exhaustedAfterPage)
        }
        val searchUri = buildSearchUri(spec.facetQuery, 1, safeSearch, locale, client, spec.marketCc, spec.marketLang)
        val searchPage = client.executeHtmlGet(
            uri = searchUri,
            headers = headers,
            operation = operation,
            allowedRedirectHosts = ALLOWED_REDIRECT_HOSTS,
        ) { bytes, resolvedUri, check ->
            BingVideoResponseParser.parse(
                bytes,
                resolvedUri.toASCIIString(),
                1,
                safeSearch,
                blocked,
                excluded,
                observedGeneralBlockedCounts,
                check,
            )
        }
        return searchPage.copy(nextCursor = null, exhausted = exhaustedAfterPage)
    }

    private fun fetchSingleBingOffset(
        client: PublicProviderHttpClient = http,
        query: String,
        first: Int,
        safeSearch: Boolean,
        locale: String,
        headers: Map<String, String>,
        blocked: Set<String>,
        excluded: Set<String>,
        hasProgress: Boolean,
        operation: DiscoveryOperation,
    ): ProviderPage {
        val asyncUri = buildAsyncUri(query, first, safeSearch, locale)
        val asyncPage = client.executeHtmlGet(
            uri = asyncUri,
            headers = headers,
            operation = operation,
            allowedRedirectHosts = ALLOWED_REDIRECT_HOSTS,
        ) { bytes, resolvedUri, check ->
            BingVideoResponseParser.parse(
                bytes,
                resolvedUri.toASCIIString(),
                first,
                safeSearch,
                blocked,
                excluded,
                observedGeneralBlockedCounts,
                check,
            )
        }
        if (asyncPage.results.isNotEmpty() || asyncPage.nextCursor != null || first > 1 || hasProgress) {
            return asyncPage
        }
        val searchUri = buildSearchUri(query, first, safeSearch, locale)
        return client.executeHtmlGet(
            uri = searchUri,
            headers = headers,
            operation = operation,
            allowedRedirectHosts = ALLOWED_REDIRECT_HOSTS,
        ) { bytes, resolvedUri, check ->
            BingVideoResponseParser.parse(
                bytes,
                resolvedUri.toASCIIString(),
                first,
                safeSearch,
                blocked,
                excluded,
                observedGeneralBlockedCounts,
                check,
            )
        }
    }

    private fun fetchSogouGeneral(
        htmlClient: PublicProviderHttpClient,
        jsonFallbackClient: PublicProviderHttpClient?,
        query: String,
        pageNum: Int,
        safeSearch: Boolean,
        locale: String,
        blocked: Set<String>,
        excluded: Set<String>,
        exhaustedAfterBatch: Boolean,
        operation: DiscoveryOperation,
    ): ProviderPage {
        val htmlQs = encodeParams(
            listOf(
                "query" to query,
                "typemask" to "6",
                "page" to pageNum.toString(),
                "ie" to "utf8",
            ),
        )
        val htmlUri = URI("${htmlClient.normalizedBaseUrl}/v?$htmlQs")
        val htmlPage = runCatching {
            htmlClient.executeHtmlGet(
                uri = htmlUri,
                headers = requestHeaders(locale),
                operation = operation,
                allowedRedirectHosts = setOf("v.sogou.com", "www.sogou.com"),
            ) { bytes, _, check ->
                SogouVideoResponseParser.parseInitialStateHtml(bytes, pageNum, safeSearch, blocked, excluded, check)
            }
        }.getOrNull()
        if (htmlPage != null) {
            return htmlPage.copy(nextCursor = null, exhausted = exhaustedAfterBatch)
        }
        val fallbackClient = jsonFallbackClient ?: htmlClient
        val qs = encodeParams(
            listOf(
                "page" to pageNum.toString(),
                "pagesize" to "40",
                "query" to query,
            ),
        )
        val uri = URI("${fallbackClient.normalizedBaseUrl}/api/video/shortVideoV2?$qs")
        val jsonPage = fallbackClient.executeJsonOrTextGet(uri, jsonHeaders(locale), operation) { bytes, check ->
            SogouVideoResponseParser.parse(bytes, safeSearch, blocked, excluded, check)
        }
        return jsonPage.copy(nextCursor = null, exhausted = exhaustedAfterBatch)
    }

    private fun fetchBaiduGeneral(
        client: PublicProviderHttpClient,
        spec: BaiduGeneralSpec,
        locale: String,
        blocked: Set<String>,
        excluded: Set<String>,
        exhaustedAfterBatch: Boolean,
        operation: DiscoveryOperation,
    ): ProviderPage {
        val qs = encodeParams(
            listOf(
                "pd" to "video",
                "word" to spec.wordQuery,
                "tn" to "vsearch",
                "lid" to "1",
                "pn" to spec.pn.toString(),
                "async" to "1",
            ),
        )
        val uri = URI("${client.normalizedBaseUrl}/sf/vsearch?$qs")
        val desktopHeaders = requestHeaders(locale).toMutableMap().apply {
            put("Referer", "https://www.baidu.com/")
        }
        val page = client.executeHtmlGet(
            uri = uri,
            headers = desktopHeaders,
            operation = operation,
            allowedRedirectHosts = setOf("www.baidu.com", "m.baidu.com"),
        ) { bytes, resolvedUri, check ->
            BaiduMobileVideoResponseParser.parse(bytes, resolvedUri.toASCIIString(), blocked, excluded, observedBaiduBlockedCounts, check)
        }
        return page.copy(nextCursor = null, exhausted = exhaustedAfterBatch)
    }

    private fun parseCursor(cursor: String?): Int {
        if (cursor == null) return 1
        return parseCursorOrNull(cursor) ?: throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
    }

    private fun parseCursorOrNull(cursor: String?): Int? {
        if (cursor == null || !cursor.startsWith(CURSOR_PREFIX)) return null
        val first = cursor.removePrefix(CURSOR_PREFIX).toIntOrNull() ?: return null
        if (first !in 1..MAX_FIRST || (first - 1) % PAGE_COUNT != 0) return null
        return first
    }

    private fun parseBatchCursor(cursor: String?): Int {
        if (cursor == null) return 1
        if (cursor.startsWith(BATCH_CURSOR_PREFIX)) {
            val batch = cursor.removePrefix(BATCH_CURSOR_PREFIX).toIntOrNull()
            if (batch != null && batch in 1..MAX_GENERAL_BATCH) return batch
            throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        }
        if (cursor.startsWith(LEGACY_STAGE_CURSOR_PREFIX)) {
            val parts = cursor.removePrefix(LEGACY_STAGE_CURSOR_PREFIX).split(':')
            if (parts.size == 2) {
                val pg = parts[1].toIntOrNull()
                if (pg != null && pg in 1..MAX_GENERAL_BATCH) return pg
            }
            throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        }
        val legacyFirst = parseCursorOrNull(cursor) ?: throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        return ((legacyFirst - 1) / PAGE_COUNT + 1).coerceIn(1, MAX_GENERAL_BATCH)
    }

    private fun formatBatchCursor(batchNum: Int): String = "$BATCH_CURSOR_PREFIX$batchNum"

    private fun buildAsyncUri(
        query: String,
        first: Int,
        safeSearch: Boolean,
        locale: String,
        client: PublicProviderHttpClient = http,
    ): URI {
        val sfx = (first - 1) / PAGE_COUNT + 1
        val params = mutableListOf(
            "q" to query,
            "async" to "content",
            "first" to first.toString(),
            "count" to PAGE_COUNT.toString(),
            "SFX" to sfx.toString(),
            "adlt" to if (safeSearch) "strict" else "off",
        )
        appendMarketParams(params, locale)
        val qs = encodeParams(params)
        return URI("${client.normalizedBaseUrl}/videos/asyncv2?$qs")
    }

    private fun buildSearchUri(
        query: String,
        first: Int,
        safeSearch: Boolean,
        locale: String,
        client: PublicProviderHttpClient = http,
        marketCc: String? = null,
        marketLang: String? = null,
    ): URI {
        val params = mutableListOf(
            "q" to query,
            "first" to first.toString(),
            "adlt" to if (safeSearch) "strict" else "off",
        )
        if (marketCc != null && marketLang != null) {
            params += "cc" to marketCc
            params += "setlang" to marketLang
        } else {
            appendMarketParams(params, locale)
        }
        val qs = encodeParams(params)
        return URI("${client.normalizedBaseUrl}/videos/search?$qs")
    }

    private fun appendMarketParams(params: MutableList<Pair<String, String>>, locale: String) {
        val normalized = locale.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty() || normalized == "zh" || normalized.startsWith("zh-cn") || normalized.startsWith("zh-hans")) {
            params += "cc" to "cn"
            params += "setlang" to "zh-Hans"
        } else if (normalized.startsWith("zh-tw") || normalized.startsWith("zh-hk") || normalized.startsWith("zh-hant")) {
            params += "setlang" to "zh-Hant"
        }
    }

    private fun encodeParams(params: List<Pair<String, String>>): String = params.joinToString("&") { (k, v) ->
        "${PublicProviderHttpClient.encodeQueryParam(k)}=${PublicProviderHttpClient.encodeQueryParam(v)}"
    }

    private fun requestHeaders(locale: String): Map<String, String> {
        val cleanLocale = locale.takeIf {
            it.length <= 32 && it.matches(Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*"))
        }
        val acceptLang = if (cleanLocale.isNullOrBlank()) "zh-CN,zh;q=0.9,en;q=0.8" else "$cleanLocale,en;q=0.8"
        return mapOf(
            "User-Agent" to DESKTOP_USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Encoding" to "gzip, identity",
            "Accept-Language" to acceptLang,
        )
    }

    private fun jsonHeaders(locale: String): Map<String, String> {
        val cleanLocale = locale.takeIf {
            it.length <= 32 && it.matches(Regex("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*"))
        }
        val acceptLang = if (cleanLocale.isNullOrBlank()) "zh-CN,zh;q=0.9,en;q=0.8" else "$cleanLocale,en;q=0.8"
        return mapOf(
            "User-Agent" to DESKTOP_USER_AGENT,
            "Accept" to "application/json, text/plain, */*",
            "Accept-Encoding" to "gzip, identity",
            "Accept-Language" to acceptLang,
        )
    }

    override fun toString(): String = "BingVideoSearchProvider([redacted])"

    companion object {
        const val DEFAULT_BASE_URL = "https://www.bing.com"
        const val CN_BING_BASE_URL = "https://cn.bing.com"
        const val YAHOO_VIDEO_BASE_URL = "https://video.search.yahoo.com"
        const val YAHOO_TW_VIDEO_BASE_URL = "https://tw.video.search.yahoo.com"
        const val YAHOO_HK_VIDEO_BASE_URL = "https://hk.video.search.yahoo.com"
        const val DUCKDUCKGO_BASE_URL = "https://duckduckgo.com"
        const val SOGOU_BASE_URL = "https://v.sogou.com"
        const val BAIDU_MOBILE_BASE_URL = "https://m.baidu.com"
        const val BAIDU_DESKTOP_BASE_URL = "https://www.baidu.com"
        const val PROVIDER_ID = "bing-videos"
        const val VERSION = "bing-videos-v23"
        const val PAGE_COUNT = 25
        const val MAX_FIRST = 576
        const val VALIDATION_CONFIDENCE = 85
        private const val MAX_RETURNED_ITEMS = 80
        private const val MAX_GENERAL_BATCH = 24
        private const val MAX_SOGOU_PAGE = 12
        private const val BATCH_BUDGET_MS = 4_500L
        private const val BING_FACET_BUDGET_MS = 4_100L
        private const val YAHOO_BUDGET_MS = 2_800L
        private const val DDG_BUDGET_MS = 2_800L
        private const val SOGOU_BUDGET_MS = 4_100L
        private const val BAIDU_BRANCH_BUDGET_MS = 3_000L
        private const val UNREACHABLE_ENGINE_COOLDOWN_MS = 45_000L
        private const val CURSOR_PREFIX = "p:"
        private const val BATCH_CURSOR_PREFIX = "gs:"
        private const val LEGACY_STAGE_CURSOR_PREFIX = "ms:"
        private val SEARCH_THREAD_SEQ = AtomicInteger(0)
        private val GENERAL_SEARCH_EXECUTOR = Executors.newCachedThreadPool { r ->
            Thread(r, "esv-general-search-${SEARCH_THREAD_SEQ.incrementAndGet()}").apply { isDaemon = true }
        }
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 12; Pixel 6) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private val ALLOWED_REDIRECT_HOSTS = setOf(
            "www.bing.com",
            "cn.bing.com",
            "global.bing.com",
            "www2.bing.com",
            "www4.bing.com",
        )
        private val ALLOWED_YAHOO_REDIRECT_HOSTS = setOf(
            "video.search.yahoo.com",
            "search.yahoo.com",
            "hk.video.search.yahoo.com",
            "tw.video.search.yahoo.com",
            "sg.video.search.yahoo.com",
            "uk.video.search.yahoo.com",
            "ca.video.search.yahoo.com",
        )
        private val ALLOWED_DDG_REDIRECT_HOSTS = setOf(
            "duckduckgo.com",
            "www.duckduckgo.com",
            "links.duckduckgo.com",
        )

        internal fun recordBlockedDomainObservation(
            url: String,
            blocked: Set<String>,
            counts: java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>?,
        ) {
            if (counts == null || blocked.isEmpty()) return
            val host = runCatching { URI(url).host?.lowercase(Locale.ROOT)?.removePrefix("www.") }.getOrNull() ?: return
            val matchedRule = blocked.firstOrNull { rule ->
                val clean = rule.trim().lowercase(Locale.ROOT).removePrefix("www.").trim('.')
                clean.isNotEmpty() && (host == clean || host.endsWith(".$clean"))
            } ?: return
            if (counts.size > 256 && !counts.containsKey(matchedRule)) return
            counts.computeIfAbsent(matchedRule) { AtomicInteger(0) }.incrementAndGet()
        }

        internal fun upgradeToHttpsIfNeeded(raw: String): String {
            val trimmed = raw.trim()
            return when {
                trimmed.startsWith("//") -> "https:$trimmed"
                trimmed.startsWith("http://", ignoreCase = true) -> "https://${trimmed.substring(7)}"
                else -> trimmed
            }
        }

        internal fun interleaveByHost(items: List<RawVideoResult>, maxItems: Int): List<RawVideoResult> {
            if (items.size <= 1) return items.take(maxItems)
            val buckets = LinkedHashMap<String, ArrayDeque<RawVideoResult>>()
            for (item in items) {
                val key = hostKey(item) ?: item.pageUrl
                buckets.getOrPut(key) { ArrayDeque() }.addLast(item)
            }
            val out = ArrayList<RawVideoResult>(minOf(items.size, maxItems))
            while (out.size < maxItems && buckets.isNotEmpty()) {
                val iter = buckets.entries.iterator()
                while (iter.hasNext() && out.size < maxItems) {
                    val queue = iter.next().value
                    if (queue.isNotEmpty()) {
                        out += queue.removeFirst()
                    }
                    if (queue.isEmpty()) {
                        iter.remove()
                    }
                }
            }
            return out
        }

        private fun hostKey(item: RawVideoResult): String? =
            (item.sourceName ?: runCatching { URI(item.pageUrl).host }.getOrNull())
                ?.trim()
                ?.lowercase(Locale.ROOT)
                ?.removePrefix("www.")
                ?.takeIf { it.isNotEmpty() }

        internal fun cleanUpstreamQuery(raw: String): String {
            val cleaned = raw
                .replace(UPSTREAM_DECORATOR_CHARS_REGEX, " ")
                .replace(LEADING_HASHTAG_REGEX, "$1")
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
            return cleaned.ifEmpty { raw.trim() }
        }

        internal data class BingFacetSpec(
            val facetQuery: String,
            val first: Int = 1,
            val qft: String? = null,
            val marketCc: String? = null,
            val marketLang: String? = null,
        )

        internal data class BaiduGeneralSpec(
            val wordQuery: String,
            val pn: Int,
        )

        internal data class YahooGeneralSpec(
            val query: String,
            val startOffset: Int = 1,
            val region: String = "us",
        )

        internal data class DuckDuckGoGeneralSpec(
            val query: String,
            val offset: Int = 0,
            val regionLocale: String = "us-en",
        )

        /**
         * Builds pure general-search Bing facets using script variants, multi-region markets,
         * pagination offsets, site-agnostic video filters (duration/resolution/recency), and
         * general media terms. Zero hardcoded website domains!
         */
        internal fun buildBingFacetSpecs(
            rawQuery: String,
            @Suppress("UNUSED_PARAMETER") blocked: Set<String> = emptySet(),
            pageNum: Int,
            slotsPerPage: Int = 4,
        ): Pair<List<BingFacetSpec>, Boolean> {
            val base = rawQuery.trim()
            if (base.isEmpty() || pageNum < 1 || slotsPerPage < 1) return emptyList<BingFacetSpec>() to true
            val hasHan = base.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
            val pool = LinkedHashSet<BingFacetSpec>(72)
            fun addSpec(
                q: String,
                suffix: String? = null,
                first: Int = 1,
                qft: String? = null,
                cc: String? = null,
                lang: String? = null,
            ) {
                val candidate = if (suffix == null || q.contains(suffix, ignoreCase = true)) {
                    q.trim()
                } else {
                    "${q.trim()} $suffix"
                }
                if (candidate.isNotEmpty() && candidate.length <= 512) {
                    pool += BingFacetSpec(candidate, first, qft, cc, lang)
                }
            }
            if (hasHan) {
                val simp = ChineseScriptConverter.toSimplified(base)
                val trad = ChineseScriptConverter.toTraditional(base)
                // Balanced interleaving across general media, news, film/trailer/box-office, events, and civic/academic facets:
                // Batch 1 (0..4)
                addSpec(base, cc = "cn", lang = "zh-Hans")
                addSpec(trad, cc = "tw", lang = "zh-Hant")
                addSpec(trad, "線上看", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "新闻", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "專訪", cc = "tw", lang = "zh-Hant")
                // Batch 2 (5..9)
                addSpec(simp, "预告", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "专访", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "線上看", first = 36, cc = "tw", lang = "zh-Hant")
                addSpec(trad, "新聞", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "在线观看", cc = "cn", lang = "zh-Hans")
                // Batch 3 (10..14)
                addSpec(simp, "票房", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "線上看", cc = "hk", lang = "zh-Hant")
                addSpec(simp, "发布会", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "影評", cc = "tw", lang = "zh-Hant")
                addSpec(base, qft = "+filterui:resolution-720p", cc = "cn", lang = "zh-Hans")
                // Batch 4 (15..19)
                addSpec(simp, "上映", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "預告", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "采访", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "首映", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "記者會", cc = "tw", lang = "zh-Hant")
                // Batch 5 (20..24)
                addSpec(trad, "票房", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "实拍", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "展覽", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "时评", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "访谈", cc = "cn", lang = "zh-Hans")
                // Batch 6 (25..29)
                addSpec(trad, "劇場版", cc = "tw", lang = "zh-Hant")
                addSpec(trad, "活動", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "联动", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "攻略", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "对话", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "评论", cc = "cn", lang = "zh-Hans")
                // Batch 6 (25..29)
                addSpec(base, qft = "+filterui:resolution-1080p", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "代表", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "主席", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "院士", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "董事长", cc = "cn", lang = "zh-Hans")
                // Batch 7 (30..34)
                addSpec(simp, "书记", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "台湾", cc = "cn", lang = "zh-Hans")
                addSpec(trad, cc = "hk", lang = "zh-Hant")
                addSpec(base, first = 36, cc = "cn", lang = "zh-Hans")
                addSpec(trad, first = 36, cc = "tw", lang = "zh-Hant")
                // Batch 8+ (35..)
                addSpec(simp, "电影", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "電影", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "剧场版", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "花絮", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "特辑", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "主题曲", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "主題曲", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "定档", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "展览", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "活动", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "教授", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "专家", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "论坛", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "大会", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "演讲", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "热点", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "人物", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "看点", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "質詢", cc = "tw", lang = "zh-Hant")
                addSpec(trad, "採訪", cc = "tw", lang = "zh-Hant")
                addSpec(trad, "評論", cc = "tw", lang = "zh-Hant")
                addSpec(trad, "影片", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "视频", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "演講", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "讲座", cc = "cn", lang = "zh-Hans")
                addSpec(base, qft = "+filterui:duration-short", cc = "cn", lang = "zh-Hans")
                addSpec(base, qft = "+filterui:duration-medium", cc = "cn", lang = "zh-Hans")
                addSpec(base, qft = "+filterui:duration-long", cc = "cn", lang = "zh-Hans")
                addSpec(trad, qft = "+filterui:resolution-720p", cc = "tw", lang = "zh-Hant")
                addSpec(trad, qft = "+filterui:duration-short", cc = "tw", lang = "zh-Hant")
                addSpec(trad, "直播", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "直播", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "研讨会", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "座谈", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "致辞", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "发言", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "回应", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "回應", cc = "tw", lang = "zh-Hant")
                addSpec(trad, "節目", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "节目", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "報導", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "报道", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "現場", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "现场", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "觀點", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "观点", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "專題", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "专题", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "焦點", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "焦点", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "討論", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "讨论", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "解析", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "解析", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "学者", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "院长", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "老师", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "嘉宾", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "科技", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "财经", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "文化", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "体育", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "教育", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "国际", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "台灣", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "短视频", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "短片", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "纪录", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "紀錄", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "片段", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "完整版", cc = "cn", lang = "zh-Hans")
                addSpec(trad, "完整版", cc = "tw", lang = "zh-Hant")
                addSpec(simp, "合集", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "解说", cc = "cn", lang = "zh-Hans")
                addSpec(simp, "高清", cc = "cn", lang = "zh-Hans")
                addSpec(base, first = 71, cc = "cn", lang = "zh-Hans")
                addSpec(trad, first = 71, cc = "tw", lang = "zh-Hant")
                addSpec(base, qft = "+filterui:videoage-lt525600", cc = "cn", lang = "zh-Hans")
                addSpec(trad, qft = "+filterui:videoage-lt525600", cc = "tw", lang = "zh-Hant")
                addSpec(trad, "專訪", first = 36, cc = "tw", lang = "zh-Hant")
                addSpec(trad, "新聞", first = 36, cc = "tw", lang = "zh-Hant")
                addSpec(trad, "記者會", first = 36, cc = "tw", lang = "zh-Hant")
                addSpec(simp, "新闻", first = 36, cc = "cn", lang = "zh-Hans")
                addSpec(simp, "视频", first = 36, cc = "cn", lang = "zh-Hans")
                addSpec(base, first = 106, cc = "cn", lang = "zh-Hans")
                addSpec(trad, first = 106, cc = "tw", lang = "zh-Hant")
            } else {
                val latinMarkets = listOf(
                    "us" to "en-US",
                    "gb" to "en-GB",
                    "au" to "en-AU",
                    "ca" to "en-CA",
                    "in" to "en-IN",
                    "sg" to "en-SG",
                )
                addSpec(base, cc = "us", lang = "en-US")
                addSpec(base, cc = "gb", lang = "en-GB")
                addSpec(base, first = 36, cc = "us", lang = "en-US")
                addSpec(base, first = 36, cc = "gb", lang = "en-GB")
                addSpec(base, cc = "au", lang = "en-AU")
                addSpec(base, cc = "ca", lang = "en-CA")
                addSpec(base, first = 71, cc = "us", lang = "en-US")
                addSpec(base, first = 106, cc = "us", lang = "en-US")
                addSpec(base, qft = "+filterui:duration-short", cc = "us", lang = "en-US")
                addSpec(base, qft = "+filterui:resolution-720p", cc = "us", lang = "en-US")
                for ((idx, suffix) in LATIN_GENERAL_VIDEO_FACETS.withIndex()) {
                    val (mktCc, mktLang) = latinMarkets[idx % latinMarkets.size]
                    addSpec(base, suffix, cc = mktCc, lang = mktLang)
                }
                addSpec(base, qft = "+filterui:duration-medium", cc = "us", lang = "en-US")
                addSpec(base, qft = "+filterui:duration-long", cc = "us", lang = "en-US")
                addSpec(base, qft = "+filterui:videoage-lt525600", cc = "us", lang = "en-US")
                addSpec(base)
                for ((idx, suffix) in LATIN_GENERAL_VIDEO_FACETS.take(12).withIndex()) {
                    val (mktCc, mktLang) = latinMarkets[(idx + 1) % latinMarkets.size]
                    addSpec(base, suffix, first = 36, cc = mktCc, lang = mktLang)
                }
            }
            val ordered = pool.toList()
            val startIdx = (pageNum - 1) * slotsPerPage
            if (startIdx >= ordered.size) return emptyList<BingFacetSpec>() to true
            val endIdx = minOf(ordered.size, startIdx + slotsPerPage)
            return ordered.subList(startIdx, endIdx) to (endIdx >= ordered.size)
        }

        internal fun buildBingFacetQueries(
            rawQuery: String,
            pageNum: Int,
            slotsPerPage: Int = 4,
            blocked: Set<String> = emptySet(),
        ): Pair<List<String>, Boolean> {
            val (specs, ex) = buildBingFacetSpecs(rawQuery, blocked, pageNum, slotsPerPage)
            return specs.map { spec ->
                buildString {
                    append(spec.facetQuery)
                    if (spec.first > 1) append(" @${spec.first}")
                    if (spec.qft != null) append(" [${spec.qft}]")
                }
            } to ex
        }

        /**
         * Builds supplemental Bing `/videos/asyncv2` specs carrying dynamic `-site:<domain>`
         * chunks derived strictly from the user's blacklist (`blocked`) + observed high-frequency
         * blocked domains (`prioritizedBlocked`). Never assigns `setlang=zh-Hans` because Bing's
         * `zh-Hans` video endpoint drops `-site:` queries to zero results, whereas omitting
         * `setlang` or using `zh-Hant` / `en-US` preserves full `-site:` operator filtering.
         */
        internal fun buildBingNegativeSpecs(
            rawQuery: String,
            blocked: Set<String>,
            batchIndex: Int,
            slotsPerBatch: Int = 2,
            prioritizedBlocked: Collection<String> = emptyList(),
        ): Pair<List<BingFacetSpec>, Boolean> {
            val base = rawQuery.trim()
            if (base.isEmpty() || blocked.isEmpty() || batchIndex < 0 || slotsPerBatch < 1 ||
                base.contains("-site:", ignoreCase = true)
            ) {
                return emptyList<BingFacetSpec>() to true
            }
            val allNegTokens = buildDynamicBlacklistExclusions(
                blocked = blocked,
                prioritized = prioritizedBlocked,
                engineInternalHosts = setOf("bing.com", "cn.bing.com", "www.bing.com", "global.bing.com"),
            )
            if (allNegTokens.isEmpty()) return emptyList<BingFacetSpec>() to true
            val pinnedCount = if (prioritizedBlocked.isNotEmpty()) 7 else 0
            val negChunks = buildPinnedNegativeChunks(allNegTokens, chunkSize = 10, pinnedCount = pinnedCount)
            fun withChunk(q: String, chunkIdx: Int): String {
                val neg = negChunks[chunkIdx % negChunks.size]
                return if (neg.isEmpty()) q else "$q $neg"
            }
            val hasHan = base.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
            val pool = LinkedHashSet<BingFacetSpec>(48)
            fun addNeg(q: String, chunkIdx: Int, cc: String? = null, lang: String? = null) {
                val full = withChunk(q.trim(), chunkIdx)
                if (full.isNotEmpty() && full.length <= 512) {
                    pool += BingFacetSpec(full, first = 1, qft = null, marketCc = cc, marketLang = lang)
                }
            }
            if (hasHan) {
                val simp = ChineseScriptConverter.toSimplified(base)
                val trad = ChineseScriptConverter.toTraditional(base)
                for (chunkIdx in negChunks.indices) {
                    addNeg(simp, chunkIdx, cc = null, lang = null)
                    addNeg(trad, chunkIdx, cc = "tw", lang = "zh-Hant")
                }
                val hanFacets = listOf(
                    trad to "線上看" to ("tw" to "zh-Hant"),
                    simp to "在线观看" to (null to null),
                    trad to "劇場版" to ("tw" to "zh-Hant"),
                    simp to "预告" to (null to null),
                    trad to "直播" to ("hk" to "zh-Hant"),
                    simp to "直播" to (null to null),
                    trad to "專訪" to ("tw" to "zh-Hant"),
                    simp to "新闻" to (null to null),
                    trad to "電影" to ("tw" to "zh-Hant"),
                    simp to "解说" to (null to null),
                    trad to "動畫" to ("tw" to "zh-Hant"),
                    simp to "完整版" to (null to null),
                )
                for ((idx, entry) in hanFacets.withIndex()) {
                    val (qBase, suffix) = entry.first
                    val (cc, lang) = entry.second
                    val fq = if (qBase.contains(suffix, ignoreCase = true)) qBase else "$qBase $suffix"
                    addNeg(fq, idx, cc = cc, lang = lang)
                }
            } else {
                for (chunkIdx in negChunks.indices) {
                    addNeg(base, chunkIdx, cc = null, lang = null)
                    addNeg(base, chunkIdx, cc = "us", lang = "en-US")
                }
                for ((idx, facet) in LATIN_GENERAL_VIDEO_FACETS.take(12).withIndex()) {
                    val fq = if (base.contains(facet, ignoreCase = true)) base else "$base $facet"
                    val (cc, lang) = if (idx % 2 == 0) (null to null) else ("gb" to "en-GB")
                    addNeg(fq, idx, cc = cc, lang = lang)
                }
            }
            val ordered = pool.toList()
            val startIdx = batchIndex * slotsPerBatch
            if (startIdx >= ordered.size) return emptyList<BingFacetSpec>() to true
            val endIdx = minOf(ordered.size, startIdx + slotsPerBatch)
            return ordered.subList(startIdx, endIdx) to (endIdx >= ordered.size)
        }

        /**
         * Derives dynamic `-site:<domain>` general search exclusions purely from the user's
         * configured blacklist (`blocked`), preserving exact subdomain specificity (never
         * collapsing `haokan.baidu.com` to `baidu.com` or `news.qq.com` to `qq.com`).
         * Returns empty list when the user's blacklist is empty.
         */
        internal fun buildDynamicBlacklistExclusions(
            blocked: Set<String>,
            prioritized: Collection<String> = emptyList(),
            maxTokens: Int = Int.MAX_VALUE,
            engineInternalHosts: Set<String> = setOf("baidu.com", "m.baidu.com"),
        ): List<String> {
            if (blocked.isEmpty() || maxTokens <= 0) return emptyList()
            val out = LinkedHashSet<String>()
            fun addDomain(raw: String) {
                if (out.size >= maxTokens) return
                val clean = raw.trim().lowercase(Locale.ROOT).removePrefix("www.").trim('.')
                if (clean.isEmpty() || '.' !in clean || clean in engineInternalHosts) return
                out += "-site:$clean"
            }
            for (p in prioritized) {
                if (p in blocked) addDomain(p)
            }
            for (raw in blocked) {
                addDomain(raw)
            }
            return out.toList()
        }

        internal fun buildPinnedNegativeChunks(
            allNegTokens: List<String>,
            chunkSize: Int,
            pinnedCount: Int,
        ): List<String> {
            if (allNegTokens.isEmpty()) return listOf("")
            if (allNegTokens.size <= chunkSize || pinnedCount <= 0) {
                return allNegTokens.chunked(chunkSize).map { it.joinToString(" ") }
            }
            val pinned = allNegTokens.take(pinnedCount.coerceAtMost(chunkSize - 1))
            val remainder = allNegTokens.drop(pinned.size)
            val rotatingWidth = (chunkSize - pinned.size).coerceAtLeast(1)
            return remainder.chunked(rotatingWidth).map { slice ->
                (pinned + slice).joinToString(" ")
            }
        }

        internal fun buildYahooGeneralSpecs(
            rawQuery: String,
            blocked: Set<String>,
            batchIndex: Int,
            slotsPerBatch: Int = 2,
            prioritizedBlocked: Collection<String> = emptyList(),
        ): Pair<List<YahooGeneralSpec>, Boolean> {
            val base = rawQuery.trim()
            if (base.isEmpty() || batchIndex < 0 || slotsPerBatch < 1) return emptyList<YahooGeneralSpec>() to true
            val hasHan = base.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
            val allNegTokens = if (!base.contains("-site:", ignoreCase = true)) {
                buildDynamicBlacklistExclusions(
                    blocked = blocked,
                    prioritized = prioritizedBlocked,
                    engineInternalHosts = setOf("yahoo.com", "search.yahoo.com", "video.search.yahoo.com"),
                )
            } else {
                emptyList()
            }
            val pinnedCount = if (prioritizedBlocked.isNotEmpty()) 8 else 0
            val negChunks = buildPinnedNegativeChunks(allNegTokens, chunkSize = 11, pinnedCount = pinnedCount)
            fun withChunk(q: String, chunkIdx: Int): String {
                val neg = negChunks[chunkIdx % negChunks.size]
                return if (neg.isEmpty()) q else "$q $neg"
            }
            val pool = LinkedHashSet<YahooGeneralSpec>(64)
            if (hasHan) {
                val simp = ChineseScriptConverter.toSimplified(base)
                val trad = ChineseScriptConverter.toTraditional(base)
                if (prioritizedBlocked.isEmpty() && allNegTokens.size > 11) {
                    // Un-suppressed probe discovers the true top Yahoo-flooding blocked domains
                    // (even those inside chunk 0) so Batch 2 pins all of them simultaneously.
                    pool += YahooGeneralSpec(trad, startOffset = 1, region = "hk-trad")
                }
                val initialChunks = minOf(negChunks.size, 3)
                for (chunkIdx in 0 until initialChunks) {
                    pool += YahooGeneralSpec(withChunk(trad, chunkIdx), startOffset = 1, region = "hk-trad")
                    if (chunkIdx < 2) {
                        pool += YahooGeneralSpec(withChunk(simp, chunkIdx), startOffset = 1, region = "hk")
                    }
                }
                val twFacets = listOf("專訪", "新聞", "記者會", "影片", "直播", "質詢", "評論", "演講", "報導", "現場")
                for ((idx, facet) in twFacets.withIndex()) {
                    val tq = if (trad.contains(facet)) trad else "$trad $facet"
                    pool += YahooGeneralSpec(withChunk(tq, idx), startOffset = 1, region = "hk-trad")
                    val simpFacet = BAIDU_GENERAL_MEDIA_TERMS[idx % BAIDU_GENERAL_MEDIA_TERMS.size]
                    val sq = if (simp.contains(simpFacet)) simp else "$simp $simpFacet"
                    pool += YahooGeneralSpec(withChunk(sq, idx), startOffset = 1, region = "hk")
                }
                for (chunkIdx in initialChunks until negChunks.size) {
                    pool += YahooGeneralSpec(withChunk(trad, chunkIdx), startOffset = 1, region = "hk-trad")
                    pool += YahooGeneralSpec(withChunk(simp, chunkIdx), startOffset = 1, region = "hk")
                }
                for (chunkIdx in 0 until minOf(negChunks.size, 3)) {
                    pool += YahooGeneralSpec(withChunk(trad, chunkIdx), startOffset = 61, region = "hk-trad")
                    pool += YahooGeneralSpec(withChunk(simp, chunkIdx), startOffset = 61, region = "hk")
                }
            } else {
                if (prioritizedBlocked.isEmpty() && allNegTokens.size > 11) {
                    pool += YahooGeneralSpec(base, startOffset = 1, region = "us")
                }
                val initialChunks = minOf(negChunks.size, 3)
                for (chunkIdx in 0 until initialChunks) {
                    pool += YahooGeneralSpec(withChunk(base, chunkIdx), startOffset = 1, region = "us")
                }
                for (chunkIdx in 0 until initialChunks) {
                    pool += YahooGeneralSpec(withChunk(base, chunkIdx), startOffset = 61, region = "us")
                }
                for ((idx, facet) in LATIN_GENERAL_VIDEO_FACETS.take(12).withIndex()) {
                    val q = if (base.contains(facet, ignoreCase = true)) base else "$base $facet"
                    pool += YahooGeneralSpec(withChunk(q, idx), startOffset = 1, region = "us")
                    if (idx < 6) {
                        pool += YahooGeneralSpec(withChunk(q, idx + 1), startOffset = 61, region = "us")
                    }
                }
                for (chunkIdx in initialChunks until negChunks.size) {
                    pool += YahooGeneralSpec(withChunk(base, chunkIdx), startOffset = 1, region = "us")
                }
                for (chunkIdx in 0 until minOf(negChunks.size, 3)) {
                    pool += YahooGeneralSpec(withChunk(base, chunkIdx), startOffset = 121, region = "us")
                }
            }
            val ordered = pool.toList()
            val startIdx = batchIndex * slotsPerBatch
            if (startIdx >= ordered.size) return emptyList<YahooGeneralSpec>() to true
            val endIdx = minOf(ordered.size, startIdx + slotsPerBatch)
            return ordered.subList(startIdx, endIdx) to (endIdx >= ordered.size)
        }

        internal fun buildDuckDuckGoGeneralSpecs(
            rawQuery: String,
            blocked: Set<String>,
            batchIndex: Int,
            slotsPerBatch: Int = 1,
            prioritizedBlocked: Collection<String> = emptyList(),
        ): Pair<List<DuckDuckGoGeneralSpec>, Boolean> {
            val base = rawQuery.trim()
            if (base.isEmpty() || batchIndex < 0 || slotsPerBatch < 1) return emptyList<DuckDuckGoGeneralSpec>() to true
            val hasHan = base.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
            val allNegTokens = if (!base.contains("-site:", ignoreCase = true)) {
                buildDynamicBlacklistExclusions(
                    blocked = blocked,
                    prioritized = prioritizedBlocked,
                    engineInternalHosts = setOf("duckduckgo.com"),
                )
            } else {
                emptyList()
            }
            val pinnedCount = if (prioritizedBlocked.isNotEmpty()) 9 else 0
            val negChunks = buildPinnedNegativeChunks(allNegTokens, chunkSize = 14, pinnedCount = pinnedCount)
            fun withChunk(q: String, chunkIdx: Int): String {
                val neg = negChunks[chunkIdx % negChunks.size]
                return if (neg.isEmpty()) q else "$q $neg"
            }
            val pool = LinkedHashSet<DuckDuckGoGeneralSpec>(48)
            if (hasHan) {
                val simp = ChineseScriptConverter.toSimplified(base)
                val trad = ChineseScriptConverter.toTraditional(base)
                if (prioritizedBlocked.isEmpty() && allNegTokens.size > 14) {
                    pool += DuckDuckGoGeneralSpec(withChunk(trad, 0), offset = 0, regionLocale = "tw-tzh")
                    pool += DuckDuckGoGeneralSpec(trad, offset = 0, regionLocale = "tw-tzh")
                }
                for (chunkIdx in negChunks.indices) {
                    pool += DuckDuckGoGeneralSpec(withChunk(trad, chunkIdx), offset = 0, regionLocale = "tw-tzh")
                    pool += DuckDuckGoGeneralSpec(withChunk(simp, chunkIdx), offset = 0, regionLocale = "wt-wt")
                }
                for (chunkIdx in 0 until minOf(negChunks.size, 3)) {
                    pool += DuckDuckGoGeneralSpec(withChunk(trad, chunkIdx), offset = 60, regionLocale = "tw-tzh")
                }
                for ((idx, facet) in BAIDU_GENERAL_MEDIA_TERMS.take(8).withIndex()) {
                    val tf = ChineseScriptConverter.toTraditional(facet)
                    val tq = if (trad.contains(tf)) trad else "$trad $tf"
                    pool += DuckDuckGoGeneralSpec(withChunk(tq, idx), offset = 0, regionLocale = "tw-tzh")
                }
            } else {
                for (chunkIdx in negChunks.indices) {
                    pool += DuckDuckGoGeneralSpec(withChunk(base, chunkIdx), offset = 0, regionLocale = "us-en")
                }
                for (chunkIdx in negChunks.indices) {
                    pool += DuckDuckGoGeneralSpec(withChunk(base, chunkIdx), offset = 60, regionLocale = "us-en")
                }
                for ((idx, facet) in LATIN_GENERAL_VIDEO_FACETS.take(10).withIndex()) {
                    val q = if (base.contains(facet, ignoreCase = true)) base else "$base $facet"
                    pool += DuckDuckGoGeneralSpec(withChunk(q, idx), offset = 0, regionLocale = "us-en")
                }
            }
            val ordered = pool.toList()
            val startIdx = batchIndex * slotsPerBatch
            if (startIdx >= ordered.size) return emptyList<DuckDuckGoGeneralSpec>() to true
            val endIdx = minOf(ordered.size, startIdx + slotsPerBatch)
            return ordered.subList(startIdx, endIdx) to (endIdx >= ordered.size)
        }

        /**
         * Builds pure general-search Baidu video queries across pagination offsets (`pn = 0, 10, 20...`),
         * general media terms, and rotated slices of the user's dynamic blacklist exclusions so even a
         * 30+ or 50+ domain blacklist gets full coverage without exceeding query operator limits.
         * Zero hardcoded websites!
         */
        internal fun buildBaiduGeneralSpecs(
            rawQuery: String,
            blocked: Set<String>,
            batchIndex: Int,
            slotsPerBatch: Int = 2,
            prioritizedBlocked: Collection<String> = emptyList(),
        ): Pair<List<BaiduGeneralSpec>, Boolean> {
            val base = rawQuery.trim()
            if (base.isEmpty() || batchIndex < 0 || slotsPerBatch < 1) return emptyList<BaiduGeneralSpec>() to true
            val simp = ChineseScriptConverter.toSimplified(base)
            val trad = ChineseScriptConverter.toTraditional(base)
            val allNegTokens = if (!base.contains("-site:", ignoreCase = true)) {
                buildDynamicBlacklistExclusions(blocked, prioritizedBlocked)
            } else {
                emptyList()
            }
            val negChunks: List<String> = buildPinnedNegativeChunks(
                allNegTokens = allNegTokens,
                chunkSize = 4,
                pinnedCount = if (prioritizedBlocked.isNotEmpty()) 2 else 0,
            )
            fun withChunk(q: String, chunkIdx: Int): String {
                val neg = negChunks[chunkIdx % negChunks.size]
                return if (neg.isEmpty()) q else "$q $neg"
            }

            val pool = LinkedHashSet<BaiduGeneralSpec>(48)
            if (allNegTokens.isNotEmpty()) {
                // First slot probes plain query (yielding non-blocked hits AND discovering active blocked domains)
                pool += BaiduGeneralSpec(simp, 0)
            }
            for (chunkIdx in negChunks.indices) {
                pool += BaiduGeneralSpec(withChunk(simp, chunkIdx), 0)
                pool += BaiduGeneralSpec(withChunk(simp, chunkIdx), 10)
                pool += BaiduGeneralSpec(withChunk(simp, chunkIdx), 20)
            }
            if (trad != simp) {
                pool += BaiduGeneralSpec(withChunk(trad, 0), 0)
            }
            for ((idx, topic) in BAIDU_GENERAL_MEDIA_TERMS.withIndex()) {
                val q = if (simp.contains(topic, ignoreCase = true)) simp else "$simp $topic"
                pool += BaiduGeneralSpec(withChunk(q, idx), 0)
                pool += BaiduGeneralSpec(withChunk(q, idx + 1), 10)
            }
            if (allNegTokens.isNotEmpty()) {
                pool += BaiduGeneralSpec(simp, 10)
            }
            val ordered = pool.toList()
            val startIdx = batchIndex * slotsPerBatch
            if (startIdx >= ordered.size) return emptyList<BaiduGeneralSpec>() to true
            val endIdx = minOf(ordered.size, startIdx + slotsPerBatch)
            return ordered.subList(startIdx, endIdx) to (endIdx >= ordered.size)
        }

        internal fun buildSogouFacetQueries(rawQuery: String, batchNum: Int): Pair<List<Pair<String, Int>>, Boolean> {
            val base = rawQuery.trim()
            if (base.isEmpty() || batchNum < 1) return emptyList<Pair<String, Int>>() to true
            val hasHan = base.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
            val pool = LinkedHashSet<Pair<String, Int>>(24)
            if (hasHan) {
                val simp = ChineseScriptConverter.toSimplified(base)
                val trad = ChineseScriptConverter.toTraditional(base)
                pool += simp to 1
                if (trad != simp) pool += trad to 1
                for (suffix in listOf(
                    "片段", "精彩", "动漫", "动画", "名场面", "预告",
                    "电影", "新闻", "专访", "现场", "实拍", "合集",
                    "盘点", "解说", "搞笑", "直播", "故事", "高清",
                    "结局", "主题曲", "剪辑", "比赛", "经典", "对决",
                )) {
                    val q = if (simp.contains(suffix)) simp else "$simp $suffix"
                    pool += q to 1
                }
            } else {
                pool += base to 1
                pool += base to 2
                for (suffix in listOf("video", "clip", "news", "live", "trailer", "highlights", "short", "movie")) {
                    val q = if (base.contains(suffix, ignoreCase = true)) base else "$base $suffix"
                    pool += q to 1
                }
            }
            val ordered = pool.toList()
            val start = (batchNum - 1) * 2
            if (start >= ordered.size) return emptyList<Pair<String, Int>>() to true
            val end = minOf(ordered.size, start + 2)
            return ordered.subList(start, end) to (end >= ordered.size)
        }

        private val MULTI_PART_TLDS = setOf("com", "net", "org", "gov", "edu", "co")

        private val BAIDU_GENERAL_MEDIA_TERMS = listOf(
            "直播", "新闻", "实拍", "专访", "视频", "现场", "报道", "纪录", "合集", "片段",
        )

        private val LATIN_GENERAL_VIDEO_FACETS = listOf(
            "video", "clip", "news",
            "live", "documentary", "cute", "funny",
            "compilation", "short", "official", "wildlife",
            "channel", "moment", "watch", "hd",
            "review", "story", "highlights", "footage",
            "interview", "show", "episode", "world",
        )
        private val UPSTREAM_DECORATOR_CHARS_REGEX = Regex("[\"'“”‘’《》【】「」『』()（）\\[\\],，。！？；;：:]+")
        private val LEADING_HASHTAG_REGEX = Regex("(^|\\s)#+(?=\\S)")
        private val MULTI_SPACE_REGEX = Regex("\\s+")
    }
}

internal object BingVideoResponseParser {
    const val MAX_ITEMS = 60

    fun parse(
        bytes: ByteArray,
        baseUrl: String,
        first: Int,
        safeSearch: Boolean,
        blocked: Set<String> = emptySet(),
        excluded: Set<String> = emptySet(),
        observedBlockedCounts: java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>? = null,
        check: () -> Unit,
    ): ProviderPage {
        val html = bytes.toString(Charsets.UTF_8)
        check()
        val doc = Jsoup.parse(html, baseUrl)
        val seenRawUrls = LinkedHashSet<String>()
        val byUrl = LinkedHashMap<String, RawVideoResult>()

        fun mergeCard(existing: RawVideoResult, incoming: RawVideoResult): RawVideoResult = existing.copy(
            title = existing.title ?: incoming.title,
            thumbnailUrl = existing.thumbnailUrl ?: incoming.thumbnailUrl,
            durationMs = existing.durationMs ?: incoming.durationMs,
            sourceVideoId = existing.sourceVideoId ?: incoming.sourceVideoId,
        )

        fun collectFrom(selector: String, attrName: String, requireMediaSignal: Boolean = false) {
            val elements = doc.select(selector)
            for (el in elements) {
                check()
                parseCardJson(el, el.attr(attrName), safeSearch, check)?.let { item ->
                    if (requireMediaSignal && item.thumbnailUrl == null && item.durationMs == null) return@let
                    seenRawUrls += item.pageUrl
                    if (SiteBlacklistPolicy.isBlocked(item.pageUrl, blocked)) {
                        BingVideoSearchProvider.recordBlockedDomainObservation(item.pageUrl, blocked, observedBlockedCounts)
                    } else if (!DownloadedPageUrlNormalizer.matches(item.pageUrl, excluded)) {
                        val prev = byUrl[item.pageUrl]
                        if (prev != null) {
                            byUrl[item.pageUrl] = mergeCard(prev, item)
                        } else if (byUrl.size < MAX_ITEMS) {
                            byUrl[item.pageUrl] = item
                        }
                    }
                }
            }
        }

        collectFrom("[vrhm]", "vrhm")
        collectFrom("[mmeta]", "mmeta")
        if (byUrl.size < MAX_ITEMS) {
            collectFrom("[m]", "m", requireMediaSignal = true)
        }

        val results = ArrayList(byUrl.values)

        val nextFirst = first + BingVideoSearchProvider.PAGE_COUNT
        val nextCursor = if (seenRawUrls.size >= 5 && nextFirst <= BingVideoSearchProvider.MAX_FIRST) {
            "p:$nextFirst"
        } else {
            null
        }
        return ProviderPage(
            results = results,
            nextCursor = nextCursor,
            exhausted = nextCursor == null,
            responseBytes = bytes.size.toLong(),
        )
    }

    private fun parseCardJson(
        element: Element,
        rawJson: String,
        safeSearch: Boolean,
        check: () -> Unit,
    ): RawVideoResult? {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty() || !trimmed.startsWith("{") || trimmed.length > 32_768) return null
        val fields = try {
            StrictJson.read(trimmed.toByteArray(Charsets.UTF_8), check).objectValue()
        } catch (_: CommonsFailure) {
            return null
        } catch (_: Exception) {
            return null
        }
        if (safeSearch && (fields["IsAdultThumb"] as? Json.Bool)?.value == true) return null

        val pageUrl = listOfNotNull(fields["murl"]?.stringOrNull(), fields["pgurl"]?.stringOrNull())
            .mapNotNull(PublicProviderHttpClient::sanitizePublicHttpsUrl)
            .firstOrNull { !isInternalBingHost(it) }
            ?: return null

        val rawTitle = fields["vt"]?.stringOrNull()?.takeIf { it.isNotBlank() }
            ?: element.selectFirst(".mc_vtvc_title")?.attr("title")?.takeIf { it.isNotBlank() }
            ?: element.selectFirst(".mc_vtvc_title")?.text()?.takeIf { it.isNotBlank() }
            ?: element.selectFirst("img[alt]")?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: element.attr("aria-label")
                .substringBefore(" · ")
                .substringBefore("来源:")
                .takeIf { it.isNotBlank() }
            ?: element.selectFirst("a[aria-label]")?.attr("aria-label")
                ?.substringBefore(" · ")
                ?.substringBefore("来源:")
                ?.takeIf { it.isNotBlank() }
        val title = PublicProviderHttpClient.sanitizePlainText(rawTitle, 256)
        val durationMs = fields["du"]?.stringOrNull()?.let { PublicProviderHttpClient.parseDurationString(it) }
            ?: element.selectFirst(".mc_bc_rc.items, .mc_bc_w, .b_duration")
                ?.text()
                ?.trim()
                ?.let { PublicProviderHttpClient.parseDurationString(it) }
        val thumbnailUrl = resolveThumbnailUrl(fields, element)
        val sourceName = resolveHostLabel(pageUrl)
        val sourceVideoId = (fields["md5"]?.stringOrNull() ?: fields["mid"]?.stringOrNull())
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 256 && isWellFormedUnicode(it) }

        return RawVideoResult(
            pageUrl = pageUrl,
            videoConfirmed = true,
            title = title,
            sourceName = sourceName,
            sourceNamespace = BingVideoSearchProvider.PROVIDER_ID,
            sourceVideoId = sourceVideoId,
            thumbnailUrl = thumbnailUrl,
            durationMs = durationMs,
            validationLevel = ValidationLevel.STATIC_METADATA,
            validationConfidence = BingVideoSearchProvider.VALIDATION_CONFIDENCE,
        )
    }

    private fun resolveThumbnailUrl(fields: Map<String, Json>, element: Element): String? {
        fun normalizeBingThumbHost(raw: String?): String? {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val rewritten = if (trimmed.startsWith("https://th.bing.com/", ignoreCase = true)) {
                "https://tse1.mm.bing.net/${trimmed.substring("https://th.bing.com/".length)}"
            } else {
                trimmed
            }
            return PublicProviderHttpClient.sanitizePublicHttpsUrl(rewritten)
        }
        fun isMotionMp4Thumb(url: String): Boolean =
            url.contains("/OMB.", ignoreCase = true) || url.contains("id=OMB.", ignoreCase = true)

        normalizeBingThumbHost(fields["turl"]?.stringOrNull())
            ?.takeUnless(::isMotionMp4Thumb)
            ?.let { return it }
        normalizeBingThumbHost(fields["smturl"]?.stringOrNull())
            ?.takeUnless(::isMotionMp4Thumb)
            ?.let { return it }
        val thid = fields["thid"]?.stringOrNull()?.trim()
            ?.takeIf {
                it.isNotEmpty() && it.length <= 256 &&
                    !it.startsWith("OMB.", ignoreCase = true) &&
                    it.none { c -> c.isWhitespace() || c.isISOControl() } &&
                    isWellFormedUnicode(it)
            }
        if (thid != null) {
            PublicProviderHttpClient.sanitizePublicHttpsUrl(
                "https://tse1.mm.bing.net/th?id=${PublicProviderHttpClient.encodeQueryParam(thid)}&pid=Api",
            )?.let { return it }
        }
        val img = element.selectFirst("img") ?: element.parent()?.selectFirst("img") ?: return null
        for (attr in listOf("data-src", "src")) {
            normalizeBingThumbHost(img.attr(attr))
                ?.takeUnless(::isMotionMp4Thumb)
                ?.let { return it }
        }
        return null
    }

    internal fun resolveHostLabel(url: String): String? {
        val host = try { URI(url).host?.lowercase(Locale.ROOT) } catch (_: Exception) { null } ?: return null
        val normalized = host.removePrefix("www.")
        return PublicProviderHttpClient.sanitizePlainText(normalized, 128)
    }

    internal fun isInternalBingHost(url: String): Boolean {
        val host = try { URI(url).host?.lowercase(Locale.ROOT) } catch (_: Exception) { null } ?: return true
        return host == "bing.com" || host.endsWith(".bing.com") || host == "bingj.com" || host.endsWith(".bingj.com")
    }
}

internal object SogouVideoResponseParser {
    private const val CONFIDENCE = 82

    fun parse(
        bytes: ByteArray,
        @Suppress("UNUSED_PARAMETER") safeSearch: Boolean,
        blocked: Set<String>,
        excluded: Set<String> = emptySet(),
        check: () -> Unit,
    ): ProviderPage {
        val root = try {
            StrictJson.read(bytes, check).objectValue()
        } catch (_: Exception) {
            return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())
        }
        val data = (root["data"] as? Json.Obj)?.fields
            ?: return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())
        val rows = (data["list"] as? Json.Arr)?.values
            ?: return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())

        val results = collectSogouRows(rows, blocked, excluded, check)
        return ProviderPage(
            results = results,
            nextCursor = null,
            exhausted = rows.size < 10,
            responseBytes = bytes.size.toLong(),
        )
    }

    fun parseInitialStateHtml(
        bytes: ByteArray,
        pageNum: Int,
        @Suppress("UNUSED_PARAMETER") safeSearch: Boolean,
        blocked: Set<String>,
        excluded: Set<String> = emptySet(),
        check: () -> Unit,
    ): ProviderPage {
        val html = bytes.toString(Charsets.UTF_8)
        check()
        val markerIdx = html.indexOf("__INITIAL_STATE__")
        if (markerIdx < 0) return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())
        val eqIdx = html.indexOf('=', markerIdx + "__INITIAL_STATE__".length)
        val endScriptIdx = if (eqIdx > 0) html.indexOf("</script>", eqIdx + 1) else -1
        if (eqIdx < 0 || endScriptIdx <= eqIdx + 1) {
            return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())
        }
        val rawState = html.substring(eqIdx + 1, endScriptIdx)
            .substringBefore(";(function")
            .trim()
            .trimEnd(';')
            .trim()
        if (rawState.isEmpty() || !rawState.startsWith("{")) {
            return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())
        }
        val root = try {
            StrictJson.read(rawState.toByteArray(Charsets.UTF_8), check).objectValue()
        } catch (_: Exception) {
            return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())
        }
        val resultObj = (root["result"] as? Json.Obj)?.fields
            ?: return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())
        val shortVideoObj = (resultObj["shortVideo"] as? Json.Obj)?.fields
        val longVideoObj = (resultObj["longVideo"] as? Json.Obj)?.fields
        val shortRows = (shortVideoObj?.get("list") as? Json.Arr)?.values.orEmpty()
        val longRows = ((longVideoObj?.get("results") as? Json.Arr)?.values
            ?: (longVideoObj?.get("list") as? Json.Arr)?.values).orEmpty()
        val combinedRows = if (longRows.isEmpty()) shortRows else shortRows + longRows
        if (combinedRows.isEmpty()) {
            return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())
        }
        val totalPages = maxOf(
            shortVideoObj?.get("pages")?.longOrNull() ?: 1L,
            longVideoObj?.get("pages")?.longOrNull() ?: 1L,
        )
        val results = collectSogouRows(combinedRows, blocked, excluded, check)
        return ProviderPage(
            results = results,
            nextCursor = null,
            exhausted = pageNum.toLong() >= totalPages || combinedRows.size < 5,
            responseBytes = bytes.size.toLong(),
        )
    }

    private fun collectSogouRows(
        rows: List<Json>,
        blocked: Set<String>,
        excluded: Set<String>,
        check: () -> Unit,
    ): List<RawVideoResult> {
        val seenUrls = LinkedHashSet<String>()
        val results = ArrayList<RawVideoResult>()
        for (node in rows) {
            check()
            if (results.size >= BingVideoResponseParser.MAX_ITEMS) break
            val fields = (node as? Json.Obj)?.fields ?: continue
            val rawJump = fields["url"]?.stringOrNull() ?: continue
            val pageUrl = resolveSogouTargetUrl(rawJump) ?: continue
            if (isInternalSogouOrSearchHost(pageUrl)) continue
            if (SiteBlacklistPolicy.isBlocked(pageUrl, blocked)) continue
            if (DownloadedPageUrlNormalizer.matches(pageUrl, excluded)) continue
            if (!seenUrls.add(pageUrl)) continue

            val title = PublicProviderHttpClient.sanitizePlainText(
                fields["titleEsc"]?.stringOrNull()?.takeIf { it.isNotBlank() }
                    ?: fields["title"]?.stringOrNull()?.let { Jsoup.parse(it).text() }?.takeIf { it.isNotBlank() },
                256,
            )
            val durationMs = fields["duration"]?.stringOrNull()?.let { PublicProviderHttpClient.parseDurationString(it) }
            val thumbnailUrl = (fields["picurl"]?.stringOrNull() ?: fields["v_picurl"]?.stringOrNull())
                ?.let(BingVideoSearchProvider::upgradeToHttpsIfNeeded)
                ?.let(PublicProviderHttpClient::sanitizePublicHttpsUrl)
            val publishedAt = PublicProviderHttpClient.parseTimestampEpochMillis(fields["dateTime"]?.stringOrNull())
            val sourceName = BingVideoResponseParser.resolveHostLabel(pageUrl)
            val sourceVideoId = (extractQueryParam(pageUrl, "vid") ?: extractQueryParam(rawJump, "docid"))
                ?.takeIf { it.isNotEmpty() && it.length <= 256 && isWellFormedUnicode(it) }

            results += RawVideoResult(
                pageUrl = pageUrl,
                videoConfirmed = true,
                title = title,
                sourceName = sourceName,
                sourceNamespace = BingVideoSearchProvider.PROVIDER_ID,
                sourceVideoId = sourceVideoId,
                thumbnailUrl = thumbnailUrl,
                durationMs = durationMs,
                publishedAtEpochMillis = publishedAt,
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = CONFIDENCE,
            )
        }
        return results
    }

    internal fun resolveSogouTargetUrl(rawJump: String): String? {
        if (rawJump.startsWith("https://", ignoreCase = true) || rawJump.startsWith("http://", ignoreCase = true)) {
            return PublicProviderHttpClient.sanitizePublicHttpsUrl(
                stripFromSogouParam(BingVideoSearchProvider.upgradeToHttpsIfNeeded(rawJump)),
            )
        }
        val linkToken = extractQueryParam(rawJump, "link") ?: return null
        val decoded = decodeBase32Utf8(linkToken) ?: return null
        val rawUrl = decoded.split('\t', '\r', '\n', ' ')
            .firstOrNull {
                it.startsWith("https://", ignoreCase = true) ||
                    it.startsWith("http://", ignoreCase = true) ||
                    it.startsWith("http%3A", ignoreCase = true) ||
                    it.startsWith("https%3A", ignoreCase = true)
            }
            ?.let { token ->
                val unescaped = if (token.startsWith("http%3A", ignoreCase = true) || token.startsWith("https%3A", ignoreCase = true)) {
                    runCatching { URLDecoder.decode(token, Charsets.UTF_8.name()) }.getOrNull()
                } else {
                    token
                }
                unescaped?.let(BingVideoSearchProvider::upgradeToHttpsIfNeeded)
            }
            ?: return null
        return PublicProviderHttpClient.sanitizePublicHttpsUrl(stripFromSogouParam(rawUrl))
    }

    private fun stripFromSogouParam(url: String): String =
        url.replace("&fromvsogou=1", "").replace("?fromvsogou=1&", "?").removeSuffix("?fromvsogou=1")

    private fun extractQueryParam(urlOrPath: String, paramName: String): String? {
        val qIdx = urlOrPath.indexOf('?')
        if (qIdx < 0 || qIdx + 1 >= urlOrPath.length) return null
        val query = urlOrPath.substring(qIdx + 1).substringBefore('#')
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val key = pair.substring(0, eq)
            if (key == paramName) {
                val rawVal = pair.substring(eq + 1)
                return runCatching { URLDecoder.decode(rawVal, Charsets.UTF_8.name()) }.getOrDefault(rawVal)
                    .trim()
                    .takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    internal fun decodeBase32Utf8(encoded: String): String? {
        val clean = encoded.trim().trimEnd('=')
        if (clean.isEmpty() || clean.length > 4096) return null
        val out = ByteArrayOutputStream((clean.length * 5) / 8 + 1)
        var buffer = 0
        var bitsLeft = 0
        for (ch in clean) {
            val value = when (ch) {
                in 'A'..'Z' -> ch - 'A'
                in 'a'..'z' -> ch - 'a'
                in '2'..'7' -> ch - '2' + 26
                else -> return null
            }
            buffer = (buffer shl 5) or value
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out.write((buffer shr bitsLeft) and 0xFF)
            }
        }
        val text = out.toByteArray().toString(Charsets.UTF_8)
        return text.takeIf { isWellFormedUnicode(it) }
    }

    private fun isInternalSogouOrSearchHost(url: String): Boolean {
        val host = try { URI(url).host?.lowercase(Locale.ROOT) } catch (_: Exception) { null } ?: return true
        return host == "sogou.com" || host.endsWith(".sogou.com") || BingVideoResponseParser.isInternalBingHost(url)
    }
}

internal object BaiduMobileVideoResponseParser {
    private const val CONFIDENCE = 83

    fun parse(
        bytes: ByteArray,
        baseUrl: String,
        blocked: Set<String>,
        excluded: Set<String> = emptySet(),
        observedBlockedCounts: java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>? = null,
        check: () -> Unit,
    ): ProviderPage {
        val rawHtml = bytes.toString(Charsets.UTF_8)
        check()
        val html = stripTagBlocks(stripTagBlocks(rawHtml, "script"), "style")
        check()
        val parseableHtml = if (html.contains("<body", ignoreCase = true)) html else "<body>$html</body>"
        val doc = Jsoup.parse(parseableHtml, baseUrl)
        val anchors = doc.select("a[data-loc], a[href*=\"extra=\"]")

        val seenRawUrls = LinkedHashSet<String>()
        val seenUrls = LinkedHashSet<String>()
        val results = ArrayList<RawVideoResult>()

        // Desktop Baidu `/sf/vsearch?pd=video&async=1` cards (`<!-- https://... -->` + `<div class="video_list">`)
        for (card in doc.select("div.video_list")) {
            check()
            if (results.size >= 30) break
            val commentUrl = extractPrecedingCommentUrl(card) ?: continue
            val resolved = PublicProviderHttpClient.sanitizePublicHttpsUrl(
                encodeNonAsciiUrlChars(BingVideoSearchProvider.upgradeToHttpsIfNeeded(commentUrl)),
            ) ?: continue
            if (isInternalBaiduSearchHost(resolved)) continue
            seenRawUrls += resolved
            if (SiteBlacklistPolicy.isBlocked(resolved, blocked)) {
                BingVideoSearchProvider.recordBlockedDomainObservation(resolved, blocked, observedBlockedCounts)
                continue
            }
            if (DownloadedPageUrlNormalizer.matches(resolved, excluded)) continue
            if (!seenUrls.add(resolved)) continue
            val titleText = card.selectFirst("a.video-title, [class*=video-title], h3, a.c-link")?.text()?.takeIf { it.isNotBlank() }
            val title = PublicProviderHttpClient.sanitizePlainText(titleText, 256)
            val durationMs = card.selectFirst("span.video_play_timer, [class*=play_timer], [class*=video-time]")
                ?.text()
                ?.trim()
                ?.let(PublicProviderHttpClient::parseDurationString)
            val imgEl = card.selectFirst("img[src], img[data-src]")
            val rawThumb = imgEl?.attr("src")?.takeIf { it.startsWith("http", ignoreCase = true) || it.startsWith("//") }
                ?: imgEl?.attr("data-src")?.takeIf { it.startsWith("http", ignoreCase = true) || it.startsWith("//") }
            val thumb = rawThumb?.let(BingVideoSearchProvider::upgradeToHttpsIfNeeded)
                ?.let(PublicProviderHttpClient::sanitizePublicHttpsUrl)
            results += RawVideoResult(
                pageUrl = resolved,
                videoConfirmed = true,
                title = title,
                sourceName = BingVideoResponseParser.resolveHostLabel(resolved),
                sourceNamespace = BingVideoSearchProvider.PROVIDER_ID,
                thumbnailUrl = thumb,
                durationMs = durationMs,
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = CONFIDENCE,
            )
        }

        for (anchor in anchors) {
            check()
            if (results.size >= 30) break
            val resolved = resolveTargetUrl(anchor) ?: continue
            if (isInternalBaiduSearchHost(resolved)) continue
            seenRawUrls += resolved
            if (SiteBlacklistPolicy.isBlocked(resolved, blocked)) {
                BingVideoSearchProvider.recordBlockedDomainObservation(resolved, blocked, observedBlockedCounts)
                continue
            }
            if (DownloadedPageUrlNormalizer.matches(resolved, excluded)) continue
            if (!seenUrls.add(resolved)) continue

            val titleText = anchor.selectFirst("span.c-text-line-text, .c-title, h3, [class*=title]")?.text()?.takeIf { it.isNotBlank() }
                ?: anchor.attr("aria-label").takeIf { it.isNotBlank() }
            val title = PublicProviderHttpClient.sanitizePlainText(titleText, 256)

            val durationFromDom = anchor.selectFirst("span.video-left-text, span[class*=video-time], .c-img-s-text")
                ?.text()
                ?.trim()
                ?.let(PublicProviderHttpClient::parseDurationString)
            val durationMs = durationFromDom ?: extractExtraDurationMs(anchor)

            val imgEl = anchor.selectFirst("img.c-img-img[src], img[src], img[data-src]")
            val rawThumb = imgEl?.attr("src")?.takeIf { it.startsWith("http", ignoreCase = true) || it.startsWith("//") }
                ?: imgEl?.attr("data-src")?.takeIf { it.startsWith("http", ignoreCase = true) || it.startsWith("//") }
            val thumb = rawThumb?.let(BingVideoSearchProvider::upgradeToHttpsIfNeeded)
                ?.let(PublicProviderHttpClient::sanitizePublicHttpsUrl)
            val sourceName = BingVideoResponseParser.resolveHostLabel(resolved)

            results += RawVideoResult(
                pageUrl = resolved,
                videoConfirmed = true,
                title = title,
                sourceName = sourceName,
                sourceNamespace = BingVideoSearchProvider.PROVIDER_ID,
                thumbnailUrl = thumb,
                durationMs = durationMs,
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = CONFIDENCE,
            )
        }

        return ProviderPage(
            results = results,
            nextCursor = null,
            exhausted = seenRawUrls.size < 4,
            responseBytes = bytes.size.toLong(),
        )
    }

    private fun resolveTargetUrl(anchor: Element): String? {
        val extraObj = parseExtraJson(anchor)
        val fromExtra = listOfNotNull(
            extraObj?.get("log_loc")?.stringOrNull(),
            extraObj?.get("loc")?.stringOrNull(),
        ).mapNotNull { raw ->
            val decoded = encodeNonAsciiUrlChars(BingVideoSearchProvider.upgradeToHttpsIfNeeded(decodePercentIfEncodedUrl(raw)))
            PublicProviderHttpClient.sanitizePublicHttpsUrl(decoded)
        }.firstOrNull()
        if (fromExtra != null) return fromExtra

        val dataLoc = anchor.attr("data-loc").trim().takeIf { it.isNotEmpty() } ?: return null
        val decodedLoc = encodeNonAsciiUrlChars(BingVideoSearchProvider.upgradeToHttpsIfNeeded(decodePercentIfEncodedUrl(dataLoc)))
        return PublicProviderHttpClient.sanitizePublicHttpsUrl(decodedLoc)
    }

    private fun extractPrecedingCommentUrl(card: Element): String? {
        var sib: org.jsoup.nodes.Node? = card.previousSibling()
        var steps = 0
        while (sib != null && steps < 4) {
            if (sib is org.jsoup.nodes.Comment) {
                val text = sib.data.trim()
                if (text.startsWith("https://", ignoreCase = true) || text.startsWith("http://", ignoreCase = true)) {
                    return text.substringBefore(' ').trim()
                }
            } else if (sib is Element) {
                break
            }
            sib = sib.previousSibling()
            steps++
        }
        return null
    }

    internal fun stripTagBlocks(html: String, tagName: String): String {
        val openPat = "<$tagName"
        val closePat = "</$tagName>"
        var cursor = 0
        var match = html.indexOf(openPat, cursor, ignoreCase = true)
        if (match < 0) return html
        val out = StringBuilder(html.length / 2)
        while (match >= 0) {
            out.append(html, cursor, match)
            val closeIdx = html.indexOf(closePat, match + openPat.length, ignoreCase = true)
            if (closeIdx < 0) {
                cursor = html.length
                break
            }
            cursor = closeIdx + closePat.length
            match = html.indexOf(openPat, cursor, ignoreCase = true)
        }
        if (cursor < html.length) {
            out.append(html, cursor, html.length)
        }
        return out.toString()
    }

    private fun encodeNonAsciiUrlChars(raw: String): String {
        if (raw.all { it.code in 0x21..0x7E }) return raw
        val hex = "0123456789ABCDEF"
        val sb = StringBuilder(raw.length + 16)
        for (ch in raw) {
            if (ch.code in 0x21..0x7E) {
                sb.append(ch)
            } else {
                for (b in ch.toString().toByteArray(Charsets.UTF_8)) {
                    val u = b.toInt() and 0xFF
                    sb.append('%')
                    sb.append(hex[u ushr 4])
                    sb.append(hex[u and 0x0F])
                }
            }
        }
        return sb.toString()
    }

    private fun extractExtraDurationMs(anchor: Element): Long? {
        val extraObj = parseExtraJson(anchor) ?: return null
        val sec = extraObj["duration"]?.longOrNull()
            ?: extraObj["duration"]?.stringOrNull()?.toLongOrNull()
            ?: return null
        return if (sec in 1..31_536_000L) sec * 1_000L else null
    }

    private fun parseExtraJson(anchor: Element): Map<String, Json>? {
        val href = anchor.attr("href")
        if (href.isNotEmpty()) {
            val qIdx = href.indexOf('?')
            if (qIdx >= 0 && qIdx + 1 < href.length) {
                val query = href.substring(qIdx + 1).substringBefore('#')
                for (pair in query.split('&')) {
                    val eq = pair.indexOf('=')
                    if (eq <= 0) continue
                    if (pair.substring(0, eq) == "extra") {
                        val decoded = runCatching {
                            URLDecoder.decode(pair.substring(eq + 1), Charsets.UTF_8.name())
                        }.getOrNull() ?: continue
                        val parsed = runCatching {
                            StrictJson.read(decoded.toByteArray(Charsets.UTF_8)) {}.objectValue()
                        }.getOrNull()
                        if (parsed != null) return parsed
                    }
                }
            }
        }
        return null
    }

    private fun decodePercentIfEncodedUrl(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("http%3A", ignoreCase = true) || trimmed.startsWith("https%3A", ignoreCase = true)) {
            runCatching { URLDecoder.decode(trimmed, Charsets.UTF_8.name()) }.getOrDefault(trimmed)
        } else {
            trimmed
        }
    }

    private fun isInternalBaiduSearchHost(url: String): Boolean {
        val host = try { URI(url).host?.lowercase(Locale.ROOT) } catch (_: Exception) { null } ?: return true
        if (host == "haokan.baidu.com") return false
        return host == "baidu.com" || host == "www.baidu.com" || host == "m.baidu.com" ||
            host == "wappass.baidu.com" || host.endsWith(".bdstatic.com")
    }
}

internal object YahooVideoResponseParser {
    private const val CONFIDENCE = 84
    private val VIDEO_URL_PATH_REGEX = Regex(
        "(?i)/(?:video|videos|watch|v|play|tv|ftv|ebcnews|mnews|movie|movies|clip|clips|live|programmes)(?:/|\\?|$)|/vi-[A-Za-z0-9]+",
    )

    fun parse(
        bytes: ByteArray,
        baseUrl: String,
        blocked: Set<String> = emptySet(),
        excluded: Set<String> = emptySet(),
        observedBlockedCounts: java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>? = null,
        check: () -> Unit,
    ): ProviderPage {
        val rawHtml = bytes.toString(Charsets.UTF_8)
        check()
        val html = BaiduMobileVideoResponseParser.stripTagBlocks(
            BaiduMobileVideoResponseParser.stripTagBlocks(rawHtml, "script"),
            "style",
        )
        check()
        val doc = Jsoup.parse(html, baseUrl)
        val anchors = doc.select("li[id^=resitem-] a[data-referenceurl], a.video-tile[data-referenceurl], a[data-referenceurl]")
        val seenRawUrls = LinkedHashSet<String>()
        val seenUrls = LinkedHashSet<String>()
        val results = ArrayList<RawVideoResult>()

        for (anchor in anchors) {
            check()
            if (results.size >= BingVideoResponseParser.MAX_ITEMS) break
            val rawRef = anchor.attr("data-referenceurl").trim().takeIf { it.isNotEmpty() } ?: continue
            val pageUrl = PublicProviderHttpClient.sanitizePublicHttpsUrl(
                BingVideoSearchProvider.upgradeToHttpsIfNeeded(rawRef),
            ) ?: continue
            if (isInternalYahooSearchHost(pageUrl)) continue
            seenRawUrls += pageUrl
            if (SiteBlacklistPolicy.isBlocked(pageUrl, blocked)) {
                BingVideoSearchProvider.recordBlockedDomainObservation(pageUrl, blocked, observedBlockedCounts)
                continue
            }
            if (DownloadedPageUrlNormalizer.matches(pageUrl, excluded)) continue

            val durationText = anchor.selectFirst("p.time, span.v-time, .v-time, [class*=time]")
                ?.text()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            val durationMs = durationText?.let(PublicProviderHttpClient::parseDurationString)
            val origEmbedUrl = anchor.attr("data-origurl").trim()
            val hasEmbedSignal = (origEmbedUrl.startsWith("https://", ignoreCase = true) ||
                origEmbedUrl.startsWith("http://", ignoreCase = true)) &&
                (origEmbedUrl.contains("embed", ignoreCase = true) || origEmbedUrl.contains("player", ignoreCase = true))
            val rawTitle = anchor.selectFirst(".tile-title, h3, [class*=title]")?.text()?.takeIf { it.isNotBlank() }
                ?: anchor.selectFirst("img[alt]")?.attr("alt")?.takeIf { it.isNotBlank() }
                ?: anchor.attr("title").takeIf { it.isNotBlank() }
            val title = PublicProviderHttpClient.sanitizePlainText(rawTitle, 256)
            val titleHasHan = title?.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN } == true
            val noSupportText = anchor.attr("data-nosupporttext")
            val dataYga = anchor.attr("data-yga")
            val hasExplicitVideoPathOrHint = VIDEO_URL_PATH_REGEX.containsMatchIn(pageUrl) ||
                noSupportText.contains("影片") || noSupportText.contains("视频") ||
                (titleHasHan && (anchor.hasClass("video-tile") || dataYga.contains("bingMediaVideo")))
            // Require explicit video evidence (duration badge, true embed/player URL, video path, or CJK bingMediaVideo tile).
            if (durationMs == null && !hasEmbedSignal && !hasExplicitVideoPathOrHint) continue
            if (!seenUrls.add(pageUrl)) continue
            val rawDesc = anchor.selectFirst(".tile-description, [class*=description]")?.text()?.takeIf { it.isNotBlank() }
            val description = PublicProviderHttpClient.sanitizePlainText(rawDesc, 512)
            val imgEl = anchor.selectFirst("img[src], img[data-src]")
            val rawThumb = imgEl?.attr("src")?.takeIf { it.startsWith("http", ignoreCase = true) || it.startsWith("//") }
                ?: imgEl?.attr("data-src")?.takeIf { it.startsWith("http", ignoreCase = true) || it.startsWith("//") }
            val thumb = rawThumb?.let(BingVideoSearchProvider::upgradeToHttpsIfNeeded)
                ?.let(::normalizeYahooOrBingThumb)
            val sourceName = BingVideoResponseParser.resolveHostLabel(pageUrl)

            results += RawVideoResult(
                pageUrl = pageUrl,
                videoConfirmed = true,
                title = title,
                sourceName = sourceName,
                sourceNamespace = BingVideoSearchProvider.PROVIDER_ID,
                thumbnailUrl = thumb,
                durationMs = durationMs,
                description = description,
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = CONFIDENCE,
            )
        }

        return ProviderPage(
            results = results,
            nextCursor = null,
            exhausted = seenRawUrls.size < 5,
            responseBytes = bytes.size.toLong(),
        )
    }

    internal fun normalizeYahooOrBingThumb(raw: String): String? {
        val trimmed = raw.trim().takeIf { it.isNotEmpty() } ?: return null
        val rewritten = if (trimmed.startsWith("https://th.bing.com/", ignoreCase = true)) {
            "https://tse1.mm.bing.net/${trimmed.substring("https://th.bing.com/".length)}"
        } else {
            trimmed
        }
        return PublicProviderHttpClient.sanitizePublicHttpsUrl(rewritten)
    }

    private fun isInternalYahooSearchHost(url: String): Boolean {
        val host = try { URI(url).host?.lowercase(Locale.ROOT) } catch (_: Exception) { null } ?: return true
        return host == "search.yahoo.com" || host.endsWith(".search.yahoo.com") ||
            host == "geo.yahoo.com" || BingVideoResponseParser.isInternalBingHost(url)
    }
}

internal object DuckDuckGoVideoResponseParser {
    private const val CONFIDENCE = 84
    private val VQD_REGEX = Regex("vqd=['\"]?([0-9]{1,8}-[0-9A-Za-z_-]{8,128})['\"]?")

    fun extractVqdToken(bytes: ByteArray): String? {
        val text = bytes.toString(Charsets.UTF_8)
        return VQD_REGEX.find(text)?.groupValues?.getOrNull(1)?.takeIf { it.isNotEmpty() }
    }

    fun parse(
        bytes: ByteArray,
        blocked: Set<String> = emptySet(),
        excluded: Set<String> = emptySet(),
        observedBlockedCounts: java.util.concurrent.ConcurrentHashMap<String, AtomicInteger>? = null,
        check: () -> Unit,
    ): ProviderPage {
        val root = try {
            StrictJson.read(bytes, check).objectValue()
        } catch (_: Exception) {
            return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())
        }
        val rows = (root["results"] as? Json.Arr)?.values
            ?: return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())
        val seenUrls = LinkedHashSet<String>()
        val results = ArrayList<RawVideoResult>()

        for (node in rows) {
            check()
            if (results.size >= BingVideoResponseParser.MAX_ITEMS) break
            val fields = (node as? Json.Obj)?.fields ?: continue
            val rawContent = fields["content"]?.stringOrNull() ?: continue
            val pageUrl = PublicProviderHttpClient.sanitizePublicHttpsUrl(
                BingVideoSearchProvider.upgradeToHttpsIfNeeded(rawContent),
            ) ?: continue
            if (isInternalDdgOrSearchHost(pageUrl)) continue
            if (SiteBlacklistPolicy.isBlocked(pageUrl, blocked)) {
                BingVideoSearchProvider.recordBlockedDomainObservation(pageUrl, blocked, observedBlockedCounts)
                continue
            }
            if (DownloadedPageUrlNormalizer.matches(pageUrl, excluded)) continue

            val durationMs = fields["duration"]?.stringOrNull()?.let(PublicProviderHttpClient::parseDurationString)
            val embedUrl = fields["embed_url"]?.stringOrNull()?.trim().orEmpty()
            val hasTrueEmbed = embedUrl.isNotEmpty() &&
                !embedUrl.equals(rawContent.trim(), ignoreCase = true) &&
                (embedUrl.contains("embed", ignoreCase = true) || embedUrl.contains("player", ignoreCase = true))
            // Require positive duration or genuine video embed URL so static non-video pages are rejected.
            if (durationMs == null && !hasTrueEmbed) continue
            if (!seenUrls.add(pageUrl)) continue

            val title = PublicProviderHttpClient.sanitizePlainText(fields["title"]?.stringOrNull(), 256)
            val description = PublicProviderHttpClient.sanitizePlainText(fields["description"]?.stringOrNull(), 512)
            val imagesObj = (fields["images"] as? Json.Obj)?.fields
            val rawThumb = listOfNotNull(
                imagesObj?.get("medium")?.stringOrNull(),
                imagesObj?.get("large")?.stringOrNull(),
                imagesObj?.get("small")?.stringOrNull(),
            ).firstOrNull { it.isNotBlank() }
            val thumb = rawThumb?.let(BingVideoSearchProvider::upgradeToHttpsIfNeeded)
                ?.let(YahooVideoResponseParser::normalizeYahooOrBingThumb)
            val publishedAt = PublicProviderHttpClient.parseTimestampEpochMillis(fields["published"]?.stringOrNull())
            val sourceName = BingVideoResponseParser.resolveHostLabel(pageUrl)

            results += RawVideoResult(
                pageUrl = pageUrl,
                videoConfirmed = true,
                title = title,
                sourceName = sourceName,
                sourceNamespace = BingVideoSearchProvider.PROVIDER_ID,
                thumbnailUrl = thumb,
                durationMs = durationMs,
                description = description,
                publishedAtEpochMillis = publishedAt,
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = CONFIDENCE,
            )
        }

        val hasNext = !fieldsHasBlankNext(root["next"])
        return ProviderPage(
            results = results,
            nextCursor = null,
            exhausted = !hasNext && rows.size < 5,
            responseBytes = bytes.size.toLong(),
        )
    }

    private fun fieldsHasBlankNext(nextJson: Json?): Boolean =
        nextJson?.stringOrNull()?.trim().isNullOrEmpty()

    private fun isInternalDdgOrSearchHost(url: String): Boolean {
        val host = try { URI(url).host?.lowercase(Locale.ROOT) } catch (_: Exception) { null } ?: return true
        return host == "duckduckgo.com" || host.endsWith(".duckduckgo.com") ||
            BingVideoResponseParser.isInternalBingHost(url)
    }
}
