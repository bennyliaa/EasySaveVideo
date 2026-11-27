package com.easysavevideo.providers.general

import com.easysavevideo.commons.CommonsFailure
import com.easysavevideo.commons.Json
import com.easysavevideo.commons.StrictJson
import com.easysavevideo.commons.isWellFormedUnicode
import com.easysavevideo.commons.longOrNull
import com.easysavevideo.commons.objectValue
import com.easysavevideo.commons.stringOrNull
import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.discovery.DiscoveryCancellation
import com.easysavevideo.discovery.DiscoveryError
import com.easysavevideo.discovery.DiscoveryFailure
import com.easysavevideo.discovery.DiscoveryOperation
import com.easysavevideo.discovery.ProviderDescriptor
import com.easysavevideo.discovery.ProviderPage
import com.easysavevideo.discovery.ProviderProgressScope
import com.easysavevideo.discovery.RawVideoResult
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

/**
 * General public web video search provider backed by Bing Video search pages plus an
 * anonymous JSON short-video supplement (`v.sogou.com`) when mainstream domains are
 * heavily filtered by the user's blacklist or regional Bing nodes time out.
 * Enforces HTTPS public-IP validation, SafeSearch, zero cookies/logging, and clean parsing.
 */
class BingVideoSearchProvider(
    baseUrl: String = DEFAULT_BASE_URL,
    client: OkHttpClient? = null,
    private val clock: EpochClock = EpochClock(System::currentTimeMillis),
    private val transportOverride: ProviderHttpTransport? = null,
    private val blacklistedDomains: () -> Set<String> = { emptySet() },
) : VideoSearchProvider {
    private val http = PublicProviderHttpClient(baseUrl, client, clock, transportOverride)
    private val sogouHttp: PublicProviderHttpClient? = supplementalClient(SOGOU_BASE_URL, client)
    private val huyaHttp: PublicProviderHttpClient? = supplementalClient(HUYA_BASE_URL, client)
    private val acfunHttp: PublicProviderHttpClient? = supplementalClient(ACFUN_BASE_URL, client)
    private val cctvHttp: PublicProviderHttpClient? = supplementalClient(CCTV_BASE_URL, client)
    private val baiduHttp: PublicProviderHttpClient? = supplementalClient(BAIDU_MOBILE_BASE_URL, client)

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
                hasProgress = request.progress != null,
                operation = operation,
            )
        }

        var (stage, pageNum) = parseStageCursor(request.progress?.cursor)
        var totalBytes = 0L
        var lastError: DiscoveryFailure? = null

        while (pageNum <= MAX_SUPPLEMENT_PAGE) {
            if (operation.cancellation.isCancelled || Thread.currentThread().isInterrupted) {
                throw DiscoveryFailure(DiscoveryError.CANCELLED)
            }
            val nowStart = clock.nowMillis()
            val totalRemaining = operation.context.deadlineEpochMillis - nowStart
            if (totalRemaining <= 1_500L) {
                throw DiscoveryFailure(DiscoveryError.DEADLINE_EXCEEDED)
            }

            val branches = buildStageBranches(
                stage = stage,
                pageNum = pageNum,
                query = query,
                safeSearch = safeSearch,
                locale = locale,
                headers = headers,
                blocked = blocked,
                hasProgress = request.progress != null || stage > 0 || pageNum > 1,
            )
            val nextPos = advanceStagePosition(stage, pageNum)

            // If every host in this stage is already blacklisted, skip in 0ms to the next stage!
            if (branches.isEmpty()) {
                if (nextPos == null) {
                    return ProviderPage(exhausted = true, responseBytes = totalBytes)
                }
                stage = nextPos.first
                pageNum = nextPos.second
                continue
            }

            val stageBudgetMs = when (stage) {
                0 -> FAST_STAGE_BUDGET_MS
                1 -> BAIDU_STEP_BUDGET_MS
                else -> BING_STEP_BUDGET_MS
            }
            val hardDeadline = nowStart + minOf(stageBudgetMs, (totalRemaining - 1_800L).coerceAtLeast(1_500L))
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
                        SUPPLEMENT_EXECUTOR.execute {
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
            }

            if (operation.cancellation.isCancelled || Thread.currentThread().isInterrupted) {
                throw DiscoveryFailure(DiscoveryError.CANCELLED)
            }

            val rawCollected = ArrayList<RawVideoResult>()
            val seenUrls = LinkedHashSet<String>()
            var anyBranchSucceeded = false
            for (idx in branches.indices) {
                val page = pagesByOrder[idx]
                if (page != null) {
                    anyBranchSucceeded = true
                    totalBytes = (totalBytes + page.responseBytes).coerceAtMost(PublicProviderHttpClient.MAX_BODY_BYTES)
                    for (item in page.results) {
                        if (seenUrls.add(item.pageUrl)) rawCollected += item
                    }
                } else {
                    val err = errorsByOrder[idx]
                    if (err != null && lastError == null) lastError = err
                }
            }

            val diversified = interleaveByHost(rawCollected, MAX_RETURNED_ITEMS)
            val nextCursor = nextPos?.let { (ns, np) -> formatStageCursor(ns, np) }

            // If this stage yielded results, return immediately so UI renders this batch right away!
            if (diversified.isNotEmpty()) {
                return ProviderPage(
                    results = diversified,
                    nextCursor = nextCursor,
                    exhausted = nextCursor == null,
                    responseBytes = totalBytes,
                )
            }

            // If no results survived blacklist in this stage and we still have time (> 4.5s) and another stage,
            // advance immediately within this call; otherwise return nextCursor so the coordinator steps forward.
            if (nextPos == null) {
                if (!anyBranchSucceeded && lastError != null) throw lastError
                return ProviderPage(exhausted = true, responseBytes = totalBytes)
            }
            if (operation.context.deadlineEpochMillis - clock.nowMillis() >= 4_800L) {
                stage = nextPos.first
                pageNum = nextPos.second
                continue
            }
            return ProviderPage(
                results = emptyList(),
                nextCursor = nextCursor,
                exhausted = false,
                responseBytes = totalBytes,
            )
        }

        if (lastError != null) throw lastError
        return ProviderPage(exhausted = true, responseBytes = totalBytes)
    }

    private data class BranchSpec(
        val budgetMs: Long,
        val run: (DiscoveryOperation) -> ProviderPage,
    )

    private fun buildStageBranches(
        stage: Int,
        pageNum: Int,
        query: String,
        safeSearch: Boolean,
        locale: String,
        headers: Map<String, String>,
        blocked: Set<String>,
        hasProgress: Boolean,
    ): List<BranchSpec> {
        val out = ArrayList<BranchSpec>(3)
        when (stage) {
            0 -> {
                if (cctvHttp != null && !SiteBlacklistPolicy.isBlocked("https://tv.cctv.com/", blocked)) {
                    out += BranchSpec(JSON_SUPPLEMENT_BUDGET_MS) { subOp ->
                        fetchCctvSupplement(cctvHttp, query, pageNum, locale, blocked, subOp)
                    }
                }
                if (huyaHttp != null && !SiteBlacklistPolicy.isBlocked("https://v.huya.com/", blocked)) {
                    out += BranchSpec(JSON_SUPPLEMENT_BUDGET_MS) { subOp ->
                        fetchHuyaSupplement(huyaHttp, query, pageNum, locale, blocked, subOp)
                    }
                }
                if (acfunHttp != null && !SiteBlacklistPolicy.isBlocked("https://www.acfun.cn/", blocked)) {
                    out += BranchSpec(JSON_SUPPLEMENT_BUDGET_MS) { subOp ->
                        fetchAcFunSupplement(acfunHttp, query, pageNum, locale, blocked, subOp)
                    }
                }
            }
            1 -> {
                if (sogouHttp != null && !SiteBlacklistPolicy.isBlocked("https://newsa.html5.qq.com/", blocked)) {
                    out += BranchSpec(JSON_SUPPLEMENT_BUDGET_MS) { subOp ->
                        fetchSogouSupplement(sogouHttp, query, pageNum, safeSearch, locale, blocked, subOp)
                    }
                }
                if (baiduHttp != null && (
                        !SiteBlacklistPolicy.isBlocked("https://haokan.baidu.com/", blocked) ||
                            !SiteBlacklistPolicy.isBlocked("https://v.youku.com/", blocked)
                        )
                ) {
                    out += BranchSpec(BAIDU_STEP_BUDGET_MS) { subOp ->
                        fetchBaiduSupplement(baiduHttp, query, pageNum, locale, blocked, subOp)
                    }
                }
            }
            else -> {
                val bingFirst = ((pageNum - 1) * PAGE_COUNT + 1).coerceIn(1, MAX_FIRST)
                out += BranchSpec(BING_STEP_BUDGET_MS) { subOp ->
                    fetchSingleBingOffset(
                        query = query,
                        first = bingFirst,
                        safeSearch = safeSearch,
                        locale = locale,
                        headers = headers,
                        blocked = blocked,
                        hasProgress = hasProgress,
                        operation = subOp,
                    )
                }
            }
        }
        return out
    }

    private fun fetchSingleBingOffset(
        query: String,
        first: Int,
        safeSearch: Boolean,
        locale: String,
        headers: Map<String, String>,
        blocked: Set<String>,
        hasProgress: Boolean,
        operation: DiscoveryOperation,
    ): ProviderPage {
        val asyncUri = buildAsyncUri(query, first, safeSearch, locale)
        val asyncPage = http.executeHtmlGet(
            uri = asyncUri,
            headers = headers,
            operation = operation,
            allowedRedirectHosts = ALLOWED_REDIRECT_HOSTS,
        ) { bytes, resolvedUri, check ->
            BingVideoResponseParser.parse(bytes, resolvedUri.toASCIIString(), first, safeSearch, blocked, check)
        }
        if (asyncPage.results.isNotEmpty() || asyncPage.nextCursor != null || first > 1 || hasProgress) {
            return asyncPage
        }
        val searchUri = buildSearchUri(query, first, safeSearch, locale)
        return http.executeHtmlGet(
            uri = searchUri,
            headers = headers,
            operation = operation,
            allowedRedirectHosts = ALLOWED_REDIRECT_HOSTS,
        ) { bytes, resolvedUri, check ->
            BingVideoResponseParser.parse(bytes, resolvedUri.toASCIIString(), first, safeSearch, blocked, check)
        }
    }

    private fun fetchSogouSupplement(
        client: PublicProviderHttpClient,
        query: String,
        pageNum: Int,
        safeSearch: Boolean,
        locale: String,
        blocked: Set<String>,
        operation: DiscoveryOperation,
    ): ProviderPage {
        val qs = encodeParams(
            listOf(
                "page" to pageNum.toString(),
                "pagesize" to "40",
                "query" to query,
            ),
        )
        val uri = URI("${client.normalizedBaseUrl}/api/video/shortVideoV2?$qs")
        return client.executeJsonOrTextGet(uri, jsonHeaders(locale), operation) { bytes, check ->
            SogouVideoResponseParser.parse(bytes, safeSearch, blocked, check)
        }
    }

    private fun fetchHuyaSupplement(
        client: PublicProviderHttpClient,
        query: String,
        pageNum: Int,
        locale: String,
        blocked: Set<String>,
        operation: DiscoveryOperation,
    ): ProviderPage {
        val start = ((pageNum - 1) * 20).coerceAtLeast(0)
        val qs = encodeParams(
            listOf(
                "m" to "Search",
                "do" to "getSearchContent",
                "q" to query,
                "uid" to "0",
                "v" to "4",
                "typ" to "-5",
                "livestate" to "0",
                "rows" to "20",
                "start" to start.toString(),
            ),
        )
        val uri = URI("${client.normalizedBaseUrl}/?$qs")
        return client.executeJsonOrTextGet(uri, jsonHeaders(locale), operation) { bytes, check ->
            HuyaVideoResponseParser.parse(bytes, blocked, check)
        }
    }

    private fun fetchCctvSupplement(
        client: PublicProviderHttpClient,
        query: String,
        pageNum: Int,
        locale: String,
        blocked: Set<String>,
        operation: DiscoveryOperation,
    ): ProviderPage {
        val qs = encodeParams(
            listOf(
                "page" to pageNum.toString(),
                "qtext" to query,
                "sort" to "relevance",
                "pageSize" to "20",
                "type" to "video",
                "vtime" to "-1",
                "datepid" to "1",
                "pageflag" to "0",
                "qtext_str" to query,
            ),
        )
        val uri = URI("${client.normalizedBaseUrl}/ifsearch.php?$qs")
        return client.executeJsonOrTextGet(uri, jsonHeaders(locale), operation) { bytes, check ->
            CctvVideoResponseParser.parse(bytes, blocked, check)
        }
    }

    private fun fetchAcFunSupplement(
        client: PublicProviderHttpClient,
        query: String,
        pageNum: Int,
        locale: String,
        blocked: Set<String>,
        operation: DiscoveryOperation,
    ): ProviderPage {
        val qs = encodeParams(
            listOf(
                "keyword" to query,
                "pCursor" to pageNum.toString(),
                "sortType" to "0",
            ),
        )
        val uri = URI("${client.normalizedBaseUrl}/rest/pc-direct/search/video?$qs")
        return client.executeJsonOrTextGet(uri, jsonHeaders(locale), operation) { bytes, check ->
            AcFunVideoResponseParser.parse(bytes, blocked, check)
        }
    }

    private fun fetchBaiduSupplement(
        client: PublicProviderHttpClient,
        query: String,
        pageNum: Int,
        locale: String,
        blocked: Set<String>,
        operation: DiscoveryOperation,
    ): ProviderPage {
        val pn = ((pageNum - 1) * 10).coerceAtLeast(0)
        val qs = encodeParams(
            listOf(
                "pd" to "video",
                "word" to query,
                "tn" to "vsearch",
                "lid" to "1",
                "ms" to "1",
                "atn" to "index",
                "pn" to pn.toString(),
            ),
        )
        val uri = URI("${client.normalizedBaseUrl}/sf/vsearch?$qs")
        val mobileHeaders = requestHeaders(locale).toMutableMap().apply {
            put("User-Agent", MOBILE_USER_AGENT)
        }
        return client.executeHtmlGet(
            uri = uri,
            headers = mobileHeaders,
            operation = operation,
            allowedRedirectHosts = setOf("m.baidu.com", "www.baidu.com"),
        ) { bytes, resolvedUri, check ->
            BaiduMobileVideoResponseParser.parse(bytes, resolvedUri.toASCIIString(), blocked, check)
        }
    }

    private fun <T> withSubDeadline(
        parent: DiscoveryOperation,
        proposedDeadlineMillis: Long,
        block: (DiscoveryOperation) -> T,
    ): T {
        val effectiveDeadline = minOf(parent.context.deadlineEpochMillis, proposedDeadlineMillis)
        if (effectiveDeadline == parent.context.deadlineEpochMillis) return block(parent)
        val subCancel = DiscoveryCancellation()
        val handle = parent.cancellation.onCancel { subCancel.cancel() }
        return try {
            val subContext = parent.context.copy(
                deadlineEpochMillis = effectiveDeadline,
                cancelToken = subCancel,
            )
            block(DiscoveryOperation(subContext, subCancel))
        } finally {
            handle.cancel()
        }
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

    private fun parseStageCursor(cursor: String?): Pair<Int, Int> {
        if (cursor == null) return 0 to 1
        if (cursor.startsWith(STAGE_CURSOR_PREFIX)) {
            val parts = cursor.removePrefix(STAGE_CURSOR_PREFIX).split(':')
            if (parts.size == 2) {
                val st = parts[0].toIntOrNull()
                val pg = parts[1].toIntOrNull()
                if (st != null && pg != null && st in 0..MAX_STAGE_INDEX && pg in 1..MAX_SUPPLEMENT_PAGE) {
                    return st to pg
                }
            }
            throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        }
        val legacyFirst = parseCursorOrNull(cursor) ?: throw DiscoveryFailure(DiscoveryError.INVALID_RESULT)
        val pageNum = ((legacyFirst - 1) / PAGE_COUNT + 1).coerceIn(1, MAX_SUPPLEMENT_PAGE)
        return 0 to pageNum
    }

    private fun advanceStagePosition(stage: Int, pageNum: Int): Pair<Int, Int>? = when {
        stage < MAX_STAGE_INDEX -> (stage + 1) to pageNum
        pageNum < MAX_SUPPLEMENT_PAGE -> 0 to (pageNum + 1)
        else -> null
    }

    private fun formatStageCursor(stage: Int, pageNum: Int): String = "$STAGE_CURSOR_PREFIX$stage:$pageNum"

    private fun buildAsyncUri(query: String, first: Int, safeSearch: Boolean, locale: String): URI {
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
        return URI("${http.normalizedBaseUrl}/videos/asyncv2?$qs")
    }

    private fun buildSearchUri(query: String, first: Int, safeSearch: Boolean, locale: String): URI {
        val params = mutableListOf(
            "q" to query,
            "first" to first.toString(),
            "adlt" to if (safeSearch) "strict" else "off",
        )
        appendMarketParams(params, locale)
        val qs = encodeParams(params)
        return URI("${http.normalizedBaseUrl}/videos/search?$qs")
    }

    private fun appendMarketParams(params: MutableList<Pair<String, String>>, locale: String) {
        val normalized = locale.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty() || normalized.startsWith("zh")) {
            params += "cc" to "cn"
            params += "setlang" to "zh-Hans"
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
        const val SOGOU_BASE_URL = "https://v.sogou.com"
        const val HUYA_BASE_URL = "https://search.huya.com"
        const val ACFUN_BASE_URL = "https://www.acfun.cn"
        const val CCTV_BASE_URL = "https://search.cctv.com"
        const val BAIDU_MOBILE_BASE_URL = "https://m.baidu.com"
        const val PROVIDER_ID = "bing-videos"
        const val VERSION = "bing-videos-v1"
        const val PAGE_COUNT = 25
        const val MAX_FIRST = 226
        const val VALIDATION_CONFIDENCE = 85
        private const val MIN_DISTINCT_HOSTS = 3
        private const val MAX_RETURNED_ITEMS = 45
        private const val MAX_STAGE_INDEX = 2
        private const val MAX_SUPPLEMENT_PAGE = 5
        private const val FAST_STAGE_BUDGET_MS = 5_500L
        private const val BING_STEP_BUDGET_MS = 7_500L
        private const val BAIDU_STEP_BUDGET_MS = 8_800L
        private const val JSON_SUPPLEMENT_BUDGET_MS = 5_200L
        private const val CURSOR_PREFIX = "p:"
        private const val STAGE_CURSOR_PREFIX = "ms:"
        private val SUPPLEMENT_THREAD_SEQ = AtomicInteger(0)
        private val SUPPLEMENT_EXECUTOR = Executors.newCachedThreadPool { r ->
            Thread(r, "esv-web-video-${SUPPLEMENT_THREAD_SEQ.incrementAndGet()}").apply { isDaemon = true }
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

        internal fun distinctHostCount(items: List<RawVideoResult>): Int =
            items.mapNotNullTo(HashSet()) { hostKey(it) }.size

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
        check: () -> Unit,
    ): ProviderPage {
        val html = bytes.toString(Charsets.UTF_8)
        check()
        val doc = Jsoup.parse(html, baseUrl)
        val seenRawUrls = LinkedHashSet<String>()
        val results = ArrayList<RawVideoResult>()

        fun collectFrom(selector: String, attrName: String) {
            val elements = doc.select(selector)
            for (el in elements) {
                check()
                if (results.size >= MAX_ITEMS) break
                parseCardJson(el, el.attr(attrName), safeSearch, check)?.let { item ->
                    if (seenRawUrls.add(item.pageUrl) && !SiteBlacklistPolicy.isBlocked(item.pageUrl, blocked)) {
                        results += item
                    }
                }
            }
        }

        collectFrom("[vrhm]", "vrhm")
        if (results.size < MAX_ITEMS) {
            collectFrom("[mmeta]", "mmeta")
        }
        if (seenRawUrls.isEmpty()) {
            collectFrom("[m]", "m")
        }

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

        val targetRaw = fields["murl"]?.stringOrNull() ?: fields["pgurl"]?.stringOrNull() ?: return null
        val pageUrl = PublicProviderHttpClient.sanitizePublicHttpsUrl(targetRaw) ?: return null
        if (isInternalBingHost(pageUrl)) return null

        val rawTitle = fields["vt"]?.stringOrNull()?.takeIf { it.isNotBlank() }
            ?: element.selectFirst(".mc_vtvc_title")?.attr("title")?.takeIf { it.isNotBlank() }
            ?: element.selectFirst(".mc_vtvc_title")?.text()?.takeIf { it.isNotBlank() }
            ?: element.selectFirst("img[alt]")?.attr("alt")?.takeIf { it.isNotBlank() }
            ?: element.attr("aria-label").takeIf { it.isNotBlank() }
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
        PublicProviderHttpClient.sanitizePublicHttpsUrl(fields["smturl"]?.stringOrNull())?.let { return it }
        PublicProviderHttpClient.sanitizePublicHttpsUrl(fields["turl"]?.stringOrNull())?.let { return it }
        val thid = fields["thid"]?.stringOrNull()?.trim()
            ?.takeIf { it.isNotEmpty() && it.length <= 256 && it.none { c -> c.isWhitespace() || c.isISOControl() } && isWellFormedUnicode(it) }
        if (thid != null) {
            PublicProviderHttpClient.sanitizePublicHttpsUrl(
                "https://tse1.mm.bing.net/th?id=${PublicProviderHttpClient.encodeQueryParam(thid)}&pid=Api",
            )?.let { return it }
        }
        val img = element.selectFirst("img") ?: element.parent()?.selectFirst("img") ?: return null
        for (attr in listOf("data-src", "src")) {
            PublicProviderHttpClient.sanitizePublicHttpsUrl(img.attr(attr))?.let { return it }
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
            if (!seenUrls.add(pageUrl)) continue

            val title = PublicProviderHttpClient.sanitizePlainText(
                fields["titleEsc"]?.stringOrNull()?.takeIf { it.isNotBlank() }
                    ?: fields["title"]?.stringOrNull()?.takeIf { it.isNotBlank() },
                256,
            )
            val durationMs = fields["duration"]?.stringOrNull()?.let { PublicProviderHttpClient.parseDurationString(it) }
            val thumbnailUrl = PublicProviderHttpClient.sanitizePublicHttpsUrl(fields["picurl"]?.stringOrNull())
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
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = CONFIDENCE,
            )
        }
        return ProviderPage(
            results = results,
            nextCursor = null,
            exhausted = true,
            responseBytes = bytes.size.toLong(),
        )
    }

    internal fun resolveSogouTargetUrl(rawJump: String): String? {
        if (rawJump.startsWith("https://", ignoreCase = true)) {
            return PublicProviderHttpClient.sanitizePublicHttpsUrl(stripFromSogouParam(rawJump))
        }
        val linkToken = extractQueryParam(rawJump, "link") ?: return null
        val decoded = decodeBase32Utf8(linkToken) ?: return null
        val rawUrl = decoded.split('\t', '\r', '\n', ' ')
            .firstOrNull { it.startsWith("https://", ignoreCase = true) || it.startsWith("http%3A", ignoreCase = true) || it.startsWith("https%3A", ignoreCase = true) }
            ?.let { token ->
                if (token.startsWith("https%3A", ignoreCase = true)) {
                    runCatching { URLDecoder.decode(token, Charsets.UTF_8.name()) }.getOrNull()
                } else {
                    token
                }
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

internal object HuyaVideoResponseParser {
    private const val CONFIDENCE = 82

    fun parse(
        bytes: ByteArray,
        blocked: Set<String>,
        check: () -> Unit,
    ): ProviderPage {
        val root = try {
            StrictJson.read(bytes, check).objectValue()
        } catch (_: Exception) {
            return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())
        }
        val response = (root["response"] as? Json.Obj)?.fields
            ?: return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())
        val bucket = (response["122"] as? Json.Obj)?.fields
            ?: return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())
        val docs = (bucket["docs"] as? Json.Arr)?.values
            ?: return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())

        val seenUrls = LinkedHashSet<String>()
        val results = ArrayList<RawVideoResult>()
        for (node in docs) {
            check()
            if (results.size >= 25) break
            val fields = (node as? Json.Obj)?.fields ?: continue
            val vid = fields["vid"]?.longOrNull()?.takeIf { it > 0L }?.toString()
                ?: fields["vid"]?.stringOrNull()?.trim()?.takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
                ?: continue
            val rawUrl = fields["url"]?.stringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?.let(::upgradeToHttpsIfNeeded)
                ?: "https://v.huya.com/play/$vid.html"
            val pageUrl = PublicProviderHttpClient.sanitizePublicHttpsUrl(rawUrl) ?: continue
            if (SiteBlacklistPolicy.isBlocked(pageUrl, blocked)) continue
            if (!seenUrls.add(pageUrl)) continue

            val rawTitle = fields["title"]?.stringOrNull()?.let { Jsoup.parse(it).text() }
            val title = PublicProviderHttpClient.sanitizePlainText(rawTitle, 256)
            val thumb = fields["cover"]?.stringOrNull()
                ?.let(::upgradeToHttpsIfNeeded)
                ?.replace("m_lfit,h_460", "m_lfit,w_320,h_180")
                ?.replace("quality,q_80", "quality,q_75")
                ?.let(PublicProviderHttpClient::sanitizePublicHttpsUrl)
            val sourceName = BingVideoResponseParser.resolveHostLabel(pageUrl)

            results += RawVideoResult(
                pageUrl = pageUrl,
                videoConfirmed = true,
                title = title,
                sourceName = sourceName,
                sourceNamespace = BingVideoSearchProvider.PROVIDER_ID,
                sourceVideoId = vid,
                thumbnailUrl = thumb,
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = CONFIDENCE,
            )
        }
        return ProviderPage(
            results = results,
            nextCursor = null,
            exhausted = docs.size < 15,
            responseBytes = bytes.size.toLong(),
        )
    }

    internal fun upgradeToHttpsIfNeeded(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("http://", ignoreCase = true) -> "https://${trimmed.substring(7)}"
            else -> trimmed
        }
    }
}

internal object AcFunVideoResponseParser {
    private const val CONFIDENCE = 83

    fun parse(
        bytes: ByteArray,
        blocked: Set<String>,
        check: () -> Unit,
    ): ProviderPage {
        val root = try {
            StrictJson.read(bytes, check).objectValue()
        } catch (_: Exception) {
            return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())
        }
        val rows = (root["videoList"] as? Json.Arr)?.values
            ?: return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())

        val seenUrls = LinkedHashSet<String>()
        val results = ArrayList<RawVideoResult>()
        for (node in rows) {
            check()
            if (results.size >= 12) break
            val fields = (node as? Json.Obj)?.fields ?: continue
            val contentId = fields["contentId"]?.longOrNull()?.takeIf { it > 0L }?.toString()
                ?: fields["id"]?.longOrNull()?.takeIf { it > 0L }?.toString()
                ?: fields["contentId"]?.stringOrNull()?.trim()?.takeIf { it.all(Char::isDigit) && it.isNotEmpty() }
                ?: continue
            val rawCover = fields["coverUrl"]?.stringOrNull()
            if (rawCover != null && rawCover.substringBefore('?').endsWith(".gif", ignoreCase = true)) {
                continue
            }
            val pageUrl = PublicProviderHttpClient.sanitizePublicHttpsUrl("https://www.acfun.cn/v/ac$contentId")
                ?: continue
            if (SiteBlacklistPolicy.isBlocked(pageUrl, blocked)) continue
            if (!seenUrls.add(pageUrl)) continue

            val rawTitle = fields["title"]?.stringOrNull()?.takeIf { it.isNotBlank() }
                ?: fields["emTitle"]?.stringOrNull()?.let { Jsoup.parse(it).text() }
            val title = PublicProviderHttpClient.sanitizePlainText(rawTitle, 256)
            val durationMs = fields["playDuration"]?.stringOrNull()
                ?.let(PublicProviderHttpClient::parseDurationString)
            val thumb = rawCover
                ?.let(HuyaVideoResponseParser::upgradeToHttpsIfNeeded)
                ?.let(PublicProviderHttpClient::sanitizePublicHttpsUrl)
            val sourceName = BingVideoResponseParser.resolveHostLabel(pageUrl)

            results += RawVideoResult(
                pageUrl = pageUrl,
                videoConfirmed = true,
                title = title,
                sourceName = sourceName,
                sourceNamespace = BingVideoSearchProvider.PROVIDER_ID,
                sourceVideoId = "ac$contentId",
                thumbnailUrl = thumb,
                durationMs = durationMs,
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = CONFIDENCE,
            )
        }
        return ProviderPage(
            results = results,
            nextCursor = null,
            exhausted = rows.size < 15,
            responseBytes = bytes.size.toLong(),
        )
    }
}

internal object CctvVideoResponseParser {
    private const val CONFIDENCE = 84

    fun parse(
        bytes: ByteArray,
        blocked: Set<String>,
        check: () -> Unit,
    ): ProviderPage {
        val root = try {
            StrictJson.read(bytes, check).objectValue()
        } catch (_: Exception) {
            return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())
        }
        val rows = (root["list"] as? Json.Arr)?.values
            ?: return ProviderPage(exhausted = true, responseBytes = bytes.size.toLong())

        val seenUrls = LinkedHashSet<String>()
        val results = ArrayList<RawVideoResult>()
        for (node in rows) {
            check()
            if (results.size >= 15) break
            val fields = (node as? Json.Obj)?.fields ?: continue
            val rawUrl = fields["urllink"]?.stringOrNull()?.let(HuyaVideoResponseParser::upgradeToHttpsIfNeeded)
                ?: continue
            val pageUrl = PublicProviderHttpClient.sanitizePublicHttpsUrl(rawUrl) ?: continue
            if (SiteBlacklistPolicy.isBlocked(pageUrl, blocked)) continue
            if (!seenUrls.add(pageUrl)) continue

            val rawTitle = fields["all_title"]?.stringOrNull()?.takeIf { it.isNotBlank() }
                ?: fields["title"]?.stringOrNull()?.let { Jsoup.parse(it).text() }
            val title = PublicProviderHttpClient.sanitizePlainText(rawTitle, 256)
            val durationSec = fields["durations"]?.longOrNull()
                ?: fields["durations"]?.stringOrNull()?.trim()?.toLongOrNull()
            val durationMs = durationSec?.takeIf { it in 1..31_536_000L }?.times(1_000L)
            val thumb = fields["imglink"]?.stringOrNull()
                ?.let(HuyaVideoResponseParser::upgradeToHttpsIfNeeded)
                ?.let(PublicProviderHttpClient::sanitizePublicHttpsUrl)
            val sourceName = BingVideoResponseParser.resolveHostLabel(pageUrl)
            val vid = fields["id"]?.stringOrNull()?.trim()?.takeIf { it.isNotEmpty() && it.length <= 128 && isWellFormedUnicode(it) }

            results += RawVideoResult(
                pageUrl = pageUrl,
                videoConfirmed = true,
                title = title,
                sourceName = sourceName,
                sourceNamespace = BingVideoSearchProvider.PROVIDER_ID,
                sourceVideoId = vid,
                thumbnailUrl = thumb,
                durationMs = durationMs,
                validationLevel = ValidationLevel.STATIC_METADATA,
                validationConfidence = CONFIDENCE,
            )
        }
        return ProviderPage(
            results = results,
            nextCursor = null,
            exhausted = rows.size < 10,
            responseBytes = bytes.size.toLong(),
        )
    }
}

internal object BaiduMobileVideoResponseParser {
    private const val CONFIDENCE = 83

    fun parse(
        bytes: ByteArray,
        baseUrl: String,
        blocked: Set<String>,
        check: () -> Unit,
    ): ProviderPage {
        val html = bytes.toString(Charsets.UTF_8)
        check()
        val doc = Jsoup.parse(html, baseUrl)
        val anchors = doc.select("a[data-loc], a[href*=\"extra=\"]")

        val seenRawUrls = LinkedHashSet<String>()
        val seenUrls = LinkedHashSet<String>()
        val results = ArrayList<RawVideoResult>()

        for (anchor in anchors) {
            check()
            if (results.size >= 30) break
            val resolved = resolveTargetUrl(anchor) ?: continue
            if (isInternalBaiduSearchHost(resolved)) continue
            seenRawUrls += resolved
            if (SiteBlacklistPolicy.isBlocked(resolved, blocked)) continue
            if (!seenUrls.add(resolved)) continue

            val titleText = anchor.selectFirst("span.c-text-line-text, .c-title, h3")?.text()?.takeIf { it.isNotBlank() }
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
            val thumb = rawThumb?.let(HuyaVideoResponseParser::upgradeToHttpsIfNeeded)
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
            val decoded = decodePercentIfEncodedUrl(raw)
            PublicProviderHttpClient.sanitizePublicHttpsUrl(HuyaVideoResponseParser.upgradeToHttpsIfNeeded(decoded))
        }.firstOrNull()
        if (fromExtra != null) return fromExtra

        val dataLoc = anchor.attr("data-loc").trim().takeIf { it.isNotEmpty() } ?: return null
        val decodedLoc = decodePercentIfEncodedUrl(dataLoc)
        return PublicProviderHttpClient.sanitizePublicHttpsUrl(HuyaVideoResponseParser.upgradeToHttpsIfNeeded(decodedLoc))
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
