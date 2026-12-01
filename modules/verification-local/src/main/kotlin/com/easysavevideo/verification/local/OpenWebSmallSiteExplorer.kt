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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Comment
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException

data class OpenWebSeedCandidate(
    val url: String,
    val host: String,
    val titleHint: String?,
    val score: Int,
    val sourceEngine: String,
    val fromVideoEngine: Boolean = false,
) {
    override fun toString(): String = "OpenWebSeedCandidate([redacted])"
}

enum class OpenWebEngineKind {
    SO_MOBILE_WEB,
    BAIDU_MOBILE_WEB,
    BAIDU_MOBILE_VIDEO,
    BAIDU_DESKTOP_VIDEO,
    SOGOU_WEB,
    SOGOU_VIDEO,
    YAHOO_VIDEO,
    BING_VIDEOS_ASYNC,
    BING_WEB_HTML,
    SEARXNG_AUTO,
}

data class OpenWebEngineSpec(
    val engineId: String,
    val kind: OpenWebEngineKind,
    val url: String,
    val mobileUserAgent: Boolean = false,
    val referer: String? = null,
    val acceptHeader: String = "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8",
    val acceptLanguage: String = "zh-CN,zh;q=0.9,en;q=0.7",
    val timeoutMs: Long = DEFAULT_ENGINE_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_ENGINE_TIMEOUT_MS = 6_500L
    }
}

/**
 * Multi-engine general web & video page seed collector designed to surface diverse non-blacklisted
 * independent / small websites without hardcoding any target website domain list.
 *
 * Strictly refuses all CAPTCHA / anti-bot challenge responses (`wappass`, `antispider`, Cloudflare,
 * HTTP 401/403/429) without attempting any bypass.
 */
class OpenWebSmallSiteExplorer internal constructor(
    private val enabled: Boolean,
    private val allowLoopbackForDebug: Boolean,
    private val monotonicMillis: () -> Long,
    private val scriptedCallFactory: ((Request) -> Call)?,
    private val customSpecsBuilder: ((String, Set<String>, List<String>, Int) -> List<OpenWebEngineSpec>)?,
) : AutoCloseable {

    constructor(allowLoopbackForDebug: Boolean = false) : this(
        enabled = true,
        allowLoopbackForDebug = allowLoopbackForDebug,
        monotonicMillis = { System.nanoTime() / 1_000_000 },
        scriptedCallFactory = null,
        customSpecsBuilder = null,
    )

    private val closed = AtomicBoolean(false)
    private val parser = LocalHtmlEvidenceParser()
    private val activeCalls = ConcurrentHashMap.newKeySet<Call>()
    private val sharedConnectionPool = ConnectionPool(10, 30, TimeUnit.SECONDS)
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
    private val pool = Executors.newFixedThreadPool(SEED_CONCURRENCY) { r ->
        Thread(r, "esv-openweb-seed").apply { isDaemon = true }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activeCalls.forEach { call -> try { call.cancel() } catch (_: Exception) { } }
        activeCalls.clear()
        pool.shutdownNow()
        try { sharedConnectionPool.evictAll() } catch (_: Exception) { }
        try { baseHttpClient.dispatcher.executorService.shutdown() } catch (_: Exception) { }
    }

    fun collectSeeds(
        keyword: String,
        blockedDomains: () -> Set<String>,
        excludedPageUrls: () -> Set<String> = { emptySet() },
        searxngSearchUrls: List<String> = emptyList(),
        serpWaveOffset: Int = 0,
        preferredNewSiteExclusions: Set<String> = emptySet(),
        totalTimeoutMs: Long = TOTAL_SEED_COLLECTION_TIMEOUT_MS,
        cancelled: () -> Boolean = { false },
    ): List<OpenWebSeedCandidate> {
        if (!enabled || closed.get() || cancelled()) return emptyList()
        val trimmed = keyword.trim()
        val terms = QueryRelevanceMatcher.parseQueryTerms(trimmed) ?: return emptyList()
        val blockedSnapshot = blockedDomains()
        val clampedWave = serpWaveOffset.coerceIn(0, MAX_SERP_WAVE_OFFSET)
        val specs = customSpecsBuilder?.invoke(trimmed, blockedSnapshot, searxngSearchUrls, clampedWave)
            ?: buildDefaultEngineSpecs(
                keyword = trimmed,
                blockedDomains = blockedSnapshot,
                searxngSearchUrls = searxngSearchUrls,
                serpWaveOffset = clampedWave,
                preferredNewSiteExclusions = preferredNewSiteExclusions,
            )
        if (specs.isEmpty()) return emptyList()

        val searxngHosts = searxngSearchUrls.mapNotNullTo(HashSet()) { raw ->
            raw.toHttpUrlOrNull()?.let { SiteBlacklistPolicy.normalizeHost(it.toString()) ?: it.host.lowercase(Locale.ROOT) }
        }
        val deadlineMs = monotonicMillis() + totalTimeoutMs.coerceIn(1_500L, 15_000L)
        val rawCollected = ConcurrentHashMap<String, RawSeedHit>()
        val sessionCalls = ConcurrentHashMap.newKeySet<Call>()

        val futures = specs.map { spec ->
            pool.submit {
                if (closed.get() || cancelled() || monotonicMillis() >= deadlineMs) return@submit
                val bodyAndUrl = fetchEngineResponse(spec, deadlineMs, sessionCalls, cancelled) ?: return@submit
                val extracted = parseEngineHits(spec, bodyAndUrl.first, bodyAndUrl.second)
                val currentBlocked = blockedDomains()
                val currentExcluded = excludedPageUrls()
                for (hit in extracted) {
                    val normalizedUrl = normalizeCandidateUrl(hit.url) ?: continue
                    val host = SiteBlacklistPolicy.normalizeHost(normalizedUrl) ?: continue
                    if (isSearchEngineOwnOrInternalHost(host, searxngHosts)) continue
                    if (SiteBlacklistPolicy.isBlocked(normalizedUrl, currentBlocked) ||
                        SiteBlacklistPolicy.isBlocked(host, currentBlocked)
                    ) {
                        recordObservedBlockedHost(host, currentBlocked)
                        continue
                    }
                    if (DownloadedPageUrlNormalizer.matches(normalizedUrl, currentExcluded)) continue
                    val isVideo = spec.kind in VIDEO_ENGINE_KINDS || spec.engineId.contains("-vid-")
                    if (isGenericNonVideoNoiseUrl(normalizedUrl, host, fromVideoEngine = isVideo)) continue
                    // Drop fuzzy/decoy SERP hits whose non-empty title & URL contain zero query terms:
                    // Stage 1 direct results require keyword match, and unrelated fuzzy hits otherwise steal crawl budget.
                    if (spec.kind != OpenWebEngineKind.SEARXNG_AUTO) {
                        val hasTitle = !hit.titleHint.isNullOrBlank()
                        if ((!isVideo || hasTitle) &&
                            QueryRelevanceMatcher.countKeywordHits(hit.titleHint, null, normalizedUrl, terms) <= 0
                        ) {
                            continue
                        }
                    }

                    val score = scoreCandidate(normalizedUrl, hit.titleHint, terms) + if (isVideo) 90 else 0
                    val dedupKey = canonicalSeedKey(normalizedUrl) ?: normalizedUrl
                    rawCollected.compute(dedupKey) { _, prev ->
                        if (prev == null || score > prev.score || (prev.titleHint.isNullOrBlank() && !hit.titleHint.isNullOrBlank())) {
                            RawSeedHit(
                                url = normalizedUrl,
                                host = host,
                                titleHint = hit.titleHint ?: prev?.titleHint,
                                score = if (prev != null) maxOf(score, prev.score) else score,
                                sourceEngine = spec.engineId,
                                fromVideoEngine = isVideo || (prev?.fromVideoEngine == true),
                            )
                        } else {
                            if (isVideo && !prev.fromVideoEngine) prev.copy(fromVideoEngine = true) else prev
                        }
                    }
                }
            }
        }

        for (future in futures) {
            val remaining = (deadlineMs - monotonicMillis()).coerceAtLeast(20L)
            try {
                future.get(remaining, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                future.cancel(true)
            }
        }
        sessionCalls.forEach { call -> try { call.cancel() } catch (_: Exception) { } }

        if (rawCollected.isEmpty() || closed.get() || cancelled()) return emptyList()
        val finalBlocked = blockedDomains()
        val finalExcluded = excludedPageUrls()
        val filtered = rawCollected.values.filterNot {
            SiteBlacklistPolicy.isBlocked(it.url, finalBlocked) ||
                SiteBlacklistPolicy.isBlocked(it.host, finalBlocked) ||
                DownloadedPageUrlNormalizer.matches(it.url, finalExcluded)
        }
        return interleaveAcrossSmallDomains(filtered)
    }

    internal data class RawEngineHit(
        val url: String,
        val titleHint: String?,
    )

    private data class RawSeedHit(
        val url: String,
        val host: String,
        val titleHint: String?,
        val score: Int,
        val sourceEngine: String,
        val fromVideoEngine: Boolean = false,
    )

    internal fun buildDefaultEngineSpecs(
        keyword: String,
        blockedDomains: Set<String>,
        searxngSearchUrls: List<String>,
        serpWaveOffset: Int = 0,
        preferredNewSiteExclusions: Set<String> = emptySet(),
    ): List<OpenWebEngineSpec> {
        val wave = serpWaveOffset.coerceIn(0, MAX_SERP_WAVE_OFFSET)
        val hasCjk = keyword.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
        val simp = ChineseScriptConverter.toSimplified(keyword)
        val trad = ChineseScriptConverter.toTraditional(keyword)
        val negDomains = selectExclusionDomains(blockedDomains, preferredNewSiteExclusions, wave)
        val neg4Chunk0 = negDomains.take(4).joinToString(" ") { "-site:$it" }
        val neg4Chunk1 = (negDomains.take(2) + negDomains.drop(4).take(2)).distinct().joinToString(" ") { "-site:$it" }
        val neg6Chunk0 = negDomains.take(6).joinToString(" ") { "-site:$it" }
        val neg6Chunk1 = (negDomains.take(3) + negDomains.drop(6).take(3)).distinct().joinToString(" ") { "-site:$it" }
        val negTop4 = negDomains.take(4)
        val yahooNeg0 = negDomains.take(10).joinToString(" ") { "-site:$it" }
        val yahooNeg1 = (negTop4 + negDomains.drop(10).take(6)).distinct().joinToString(" ") { "-site:$it" }
        val yahooNeg2 = (negTop4 + negDomains.drop(16).take(6)).distinct().joinToString(" ") { "-site:$it" }
        val yahooNeg3 = (negTop4 + negDomains.drop(22).take(6)).distinct().joinToString(" ") { "-site:$it" }

        fun enc(q: String): String = URLEncoder.encode(q.trim(), Charsets.UTF_8.name())
        fun withNeg(base: String, neg: String): String = if (neg.isBlank()) base else "$base $neg"

        val specs = ArrayList<OpenWebEngineSpec>(24)

        // 1. 360 Mobile Web Search (mix general video + online watch intents).
        val soPnA = 1 + wave * 2
        val soPnB = 2 + wave * 2
        val soPnParamA = if (soPnA > 1) "&pn=$soPnA" else ""
        val soUrlSpecs = if (hasCjk) {
            listOf(
                "https://m.so.com/s?q=${enc("$simp 视频")}$soPnParamA",
                "https://m.so.com/s?q=${enc("$simp 在线观看")}$soPnParamA",
                "https://m.so.com/s?q=${enc("$simp 在线观看")}&pn=$soPnB",
            )
        } else {
            listOf(
                "https://m.so.com/s?q=${enc("$keyword video")}$soPnParamA",
                "https://m.so.com/s?q=${enc("$keyword watch online")}$soPnParamA",
                "https://m.so.com/s?q=${enc("$keyword watch online")}&pn=$soPnB",
            )
        }
        soUrlSpecs.forEachIndexed { idx, targetUrl ->
            specs += OpenWebEngineSpec(
                engineId = "so-m-$idx",
                kind = OpenWebEngineKind.SO_MOBILE_WEB,
                url = targetUrl,
                mobileUserAgent = true,
                referer = "https://m.so.com/",
            )
        }

        // 2. Baidu Mobile Web, Mobile Video & Desktop Video async=1.
        val baiduPn = wave * 10
        val baiduPnParam = if (baiduPn > 0) "&pn=$baiduPn" else ""
        val baiduWebQ0 = if (hasCjk) withNeg("$simp 视频", neg4Chunk0) else withNeg("$keyword video", neg4Chunk0)
        val baiduWebQ1 = if (hasCjk) withNeg("$simp 在线观看", neg4Chunk1.ifBlank { neg4Chunk0 }) else withNeg("$keyword watch online", neg4Chunk1.ifBlank { neg4Chunk0 })
        specs += OpenWebEngineSpec(
            engineId = "baidu-m-0",
            kind = OpenWebEngineKind.BAIDU_MOBILE_WEB,
            url = "https://m.baidu.com/s?word=${enc(baiduWebQ0)}$baiduPnParam",
            mobileUserAgent = true,
            referer = "https://m.baidu.com/",
        )
        specs += OpenWebEngineSpec(
            engineId = "baidu-m-1",
            kind = OpenWebEngineKind.BAIDU_MOBILE_WEB,
            url = "https://m.baidu.com/s?word=${enc(baiduWebQ1)}$baiduPnParam",
            mobileUserAgent = true,
            referer = "https://m.baidu.com/",
        )
        specs += OpenWebEngineSpec(
            engineId = "baidu-mvid-0",
            kind = OpenWebEngineKind.BAIDU_MOBILE_VIDEO,
            url = "https://m.baidu.com/sf/vsearch?pd=video&tn=vsearch&atn=${if (baiduPn > 0) "page&pn=$baiduPn" else "index"}&word=${enc(withNeg(simp, neg4Chunk0))}",
            mobileUserAgent = true,
            referer = "https://m.baidu.com/",
        )
        specs += OpenWebEngineSpec(
            engineId = "baidu-mvid-1",
            kind = OpenWebEngineKind.BAIDU_MOBILE_VIDEO,
            url = "https://m.baidu.com/sf/vsearch?pd=video&tn=vsearch&atn=index&word=${enc(withNeg(if (hasCjk) "$simp 视频" else "$keyword video", neg4Chunk1.ifBlank { neg4Chunk0 }))}",
            mobileUserAgent = true,
            referer = "https://m.baidu.com/",
        )
        specs += OpenWebEngineSpec(
            engineId = "baidu-vid-0",
            kind = OpenWebEngineKind.BAIDU_DESKTOP_VIDEO,
            url = "https://www.baidu.com/sf/vsearch?pd=video&tn=vsearch&lid=1&ie=utf-8&async=1$baiduPnParam&wd=${enc(withNeg(simp, neg4Chunk0))}",
            mobileUserAgent = false,
            referer = "https://www.baidu.com/",
        )

        // 3. Yahoo Video Search (US, HK, TW — supports 10 -site: exclusions per query and surfaces both general & VOD videos).
        val yahooStartIndexA = 1 + wave * 30
        val yahooStartIndexB = yahooStartIndexA + 60
        val yahooOffsetA = if (yahooStartIndexA > 1) "&b=$yahooStartIndexA" else ""
        val yahooOffsetB = "&b=$yahooStartIndexB"
        val cjkIntentVariant = when (wave % 3) {
            0 -> "$simp 视频"
            1 -> "$simp 在线观看"
            else -> "$trad 影片"
        }
        val enIntentVariant = when (wave % 3) {
            0 -> "$keyword video"
            1 -> "$keyword full video"
            else -> "$keyword watch"
        }
        val yahooQ0 = withNeg(if (hasCjk) simp else keyword, yahooNeg0)
        val yahooQ1 = withNeg(if (hasCjk) simp else "$keyword video", yahooNeg1.ifBlank { yahooNeg0 })
        val yahooQ2 = withNeg(if (hasCjk) trad else "$keyword watch", yahooNeg2.ifBlank { yahooNeg0 })
        val yahooQ3 = withNeg(if (hasCjk) cjkIntentVariant else enIntentVariant, yahooNeg3.ifBlank { yahooNeg0 })
        specs += OpenWebEngineSpec(
            engineId = "yahoo-v-us-0",
            kind = OpenWebEngineKind.YAHOO_VIDEO,
            url = "https://video.search.yahoo.com/search/video?p=${enc(yahooQ0)}&vm=p$yahooOffsetA",
            referer = "https://video.search.yahoo.com/",
            acceptLanguage = "en-US,en;q=0.9,zh-CN;q=0.7",
        )
        specs += OpenWebEngineSpec(
            engineId = "yahoo-v-hk-0",
            kind = OpenWebEngineKind.YAHOO_VIDEO,
            url = "https://hk.video.search.yahoo.com/search/video?p=${enc(yahooQ1)}&vm=p$yahooOffsetA",
            referer = "https://hk.video.search.yahoo.com/",
            acceptLanguage = "zh-HK,zh-TW;q=0.9,en-US;q=0.7",
        )
        specs += OpenWebEngineSpec(
            engineId = "yahoo-v-tw-0",
            kind = OpenWebEngineKind.YAHOO_VIDEO,
            url = "https://tw.video.search.yahoo.com/search/video?p=${enc(yahooQ2)}&vm=p$yahooOffsetA",
            referer = "https://tw.video.search.yahoo.com/",
            acceptLanguage = "zh-TW,zh-Hant;q=0.9,en-US;q=0.7",
        )
        specs += OpenWebEngineSpec(
            engineId = "yahoo-v-tw-watch",
            kind = OpenWebEngineKind.YAHOO_VIDEO,
            url = "https://tw.video.search.yahoo.com/search/video?p=${enc(yahooQ3)}&vm=p$yahooOffsetA",
            referer = "https://tw.video.search.yahoo.com/",
            acceptLanguage = "zh-TW,zh-Hant;q=0.9,en-US;q=0.7",
        )
        specs += OpenWebEngineSpec(
            engineId = "yahoo-v-hk-p2",
            kind = OpenWebEngineKind.YAHOO_VIDEO,
            url = "https://hk.video.search.yahoo.com/search/video?p=${enc(yahooQ1)}&vm=p$yahooOffsetB",
            referer = "https://hk.video.search.yahoo.com/",
            acceptLanguage = "zh-HK,zh-TW;q=0.9,en-US;q=0.7",
        )

        // 4. Sogou Web & Video Search.
        val sogouPageParam = if (wave > 0) "&page=${1 + wave}" else ""
        val sogouWebQ = if (hasCjk) withNeg("$simp 视频", neg4Chunk0) else withNeg("$keyword video", neg4Chunk0)
        specs += OpenWebEngineSpec(
            engineId = "sogou-web-0",
            kind = OpenWebEngineKind.SOGOU_WEB,
            url = "https://www.sogou.com/web?query=${enc(sogouWebQ)}$sogouPageParam",
            mobileUserAgent = false,
            referer = "https://www.sogou.com/",
        )
        specs += OpenWebEngineSpec(
            engineId = "sogou-vid-0",
            kind = OpenWebEngineKind.SOGOU_VIDEO,
            url = "https://v.sogou.com/v?query=${enc(if (hasCjk) simp else keyword)}$sogouPageParam",
            mobileUserAgent = false,
            referer = "https://v.sogou.com/",
        )

        // 5. Bing Video HTML Search (/videos/search returns full vrhm/pgurl cards without cookies).
        val bingFirst = 1 + wave * 35
        val bingWebFirstParam = if (wave > 0) "&first=${1 + wave * 30}" else ""
        val bingVideoNeg = negDomains.take(3).joinToString(" ") { "-site:$it" }
        val bingVideoSpecs = if (hasCjk) {
            listOf(
                "https://www.bing.com/videos/search?q=${enc(withNeg(simp, bingVideoNeg))}&first=$bingFirst&count=35",
                "https://www.bing.com/videos/search?q=${enc(if (wave % 2 == 0) "$simp 视频" else "$simp 在线观看")}&first=$bingFirst&count=35",
                "https://www.bing.com/videos/search?q=${enc(if (wave % 2 == 0) "$trad 影片" else "$trad 線上看")}&cc=tw&setlang=zh-Hant&first=$bingFirst&count=35",
            )
        } else {
            listOf(
                "https://www.bing.com/videos/search?q=${enc(withNeg(keyword, bingVideoNeg))}&cc=us&setlang=en-US&first=$bingFirst&count=35",
                "https://www.bing.com/videos/search?q=${enc("$keyword watch online")}&cc=us&setlang=en-US&first=$bingFirst&count=35",
            )
        }
        bingVideoSpecs.forEachIndexed { idx, targetUrl ->
            specs += OpenWebEngineSpec(
                engineId = "bing-v-html-$idx",
                kind = OpenWebEngineKind.BING_VIDEOS_ASYNC,
                url = targetUrl,
                referer = "https://www.bing.com/videos",
                acceptLanguage = "zh-TW,zh-Hant;q=0.9,en-US;q=0.8",
            )
        }
        val bingNegShort = negDomains.take(2).joinToString(" ") { "-site:$it" }
        val bingWebQ0 = if (hasCjk) withNeg("$simp 视频", bingNegShort) else withNeg("$keyword video", bingNegShort)
        val bingWebQ1 = if (hasCjk) withNeg("$trad 線上看", bingNegShort) else withNeg("$keyword watch online", bingNegShort)
        specs += OpenWebEngineSpec(
            engineId = "bing-web-0",
            kind = OpenWebEngineKind.BING_WEB_HTML,
            url = "https://www.bing.com/search?q=${enc(bingWebQ0)}&count=20$bingWebFirstParam",
            referer = "https://www.bing.com/",
            acceptLanguage = "en-US,en;q=0.9,zh-TW;q=0.8",
        )
        specs += OpenWebEngineSpec(
            engineId = "bing-web-1",
            kind = OpenWebEngineKind.BING_WEB_HTML,
            url = "https://www.bing.com/search?q=${enc(bingWebQ1)}&count=20$bingWebFirstParam",
            referer = "https://www.bing.com/",
            acceptLanguage = "zh-TW,zh-Hant;q=0.9,en-US;q=0.8",
        )

        // 5. User-configured SearXNG endpoints (general web + videos).
        searxngSearchUrls.distinct().take(2).forEachIndexed { idx, baseUrl ->
            val parsed = baseUrl.toHttpUrlOrNull() ?: return@forEachIndexed
            val genQuery = if (hasCjk) withNeg("$simp 在线观看", neg6Chunk0) else withNeg("$keyword watch online", neg6Chunk0)
            val pagenoStr = (1 + wave).toString()
            val genUrl = parsed.newBuilder()
                .setQueryParameter("q", genQuery)
                .setQueryParameter("categories", "general")
                .setQueryParameter("pageno", pagenoStr)
                .setQueryParameter("format", "json")
                .build()
                .toString()
            val vidUrl = parsed.newBuilder()
                .setQueryParameter("q", withNeg(simp, neg6Chunk0))
                .setQueryParameter("categories", "videos")
                .setQueryParameter("pageno", pagenoStr)
                .setQueryParameter("format", "json")
                .build()
                .toString()
            val htmlFallbackGenUrl = parsed.newBuilder()
                .setQueryParameter("q", genQuery)
                .setQueryParameter("categories", "general")
                .setQueryParameter("pageno", pagenoStr)
                .build()
                .toString()
            specs += OpenWebEngineSpec(
                engineId = "searxng-gen-$idx",
                kind = OpenWebEngineKind.SEARXNG_AUTO,
                url = genUrl,
                timeoutMs = 8_000L,
            )
            specs += OpenWebEngineSpec(
                engineId = "searxng-vid-$idx",
                kind = OpenWebEngineKind.SEARXNG_AUTO,
                url = vidUrl,
                timeoutMs = 8_000L,
            )
            specs += OpenWebEngineSpec(
                engineId = "searxng-html-$idx",
                kind = OpenWebEngineKind.SEARXNG_AUTO,
                url = htmlFallbackGenUrl,
                acceptHeader = "text/html,application/xhtml+xml,application/json;q=0.8",
                timeoutMs = 8_000L,
            )
        }

        return specs
    }

    private fun recordObservedBlockedHost(host: String, blockedDomains: Set<String>) {
        val h = host.lowercase(Locale.ROOT)
        for (rawBlocked in blockedDomains) {
            val normBlocked = SiteBlacklistPolicy.normalizeHost(rawBlocked) ?: continue
            if (h == normBlocked || h.endsWith(".$normBlocked")) {
                observedBlockedCounts.computeIfAbsent(normBlocked) { AtomicInteger(0) }.incrementAndGet()
            }
        }
    }

    private fun selectExclusionDomains(
        blockedDomains: Set<String>,
        preferredNewSiteExclusions: Set<String> = emptySet(),
        serpWaveOffset: Int = 0,
    ): List<String> {
        if (blockedDomains.isEmpty() && preferredNewSiteExclusions.isEmpty()) return emptyList()
        val normalizedBlocked = blockedDomains.mapNotNull { SiteBlacklistPolicy.normalizeHost(it) }.distinct()
        val preferredVisited = preferredNewSiteExclusions
            .mapNotNull { SiteBlacklistPolicy.extractRootDomain(it) ?: SiteBlacklistPolicy.normalizeHost(it) }
            .distinct()
            .take(4)
        // Domains dynamically observed flooding SERPs always stay pinned at the very front,
        // while the remaining blacklisted domains rotate across waves so every blocked domain gets -site: coverage!
        val dynamicallyObserved = normalizedBlocked
            .filter { (observedBlockedCounts[it]?.get() ?: 0) > 0 }
            .sortedByDescending { observedBlockedCounts[it]?.get() ?: 0 }
        val baseOrdered = normalizedBlocked.withIndex().sortedWith(
            compareByDescending<IndexedValue<String>> { SiteBlacklistPolicy.extractRootDomain(it.value) == it.value }
                .thenBy { it.index },
        ).map { it.value }
        val rotatedRest = if (baseOrdered.size > 1 && serpWaveOffset > 0) {
            val shift = (serpWaveOffset * 8) % baseOrdered.size
            baseOrdered.drop(shift) + baseOrdered.take(shift)
        } else {
            baseOrdered
        }
        val recentTail = normalizedBlocked.takeLast(2).asReversed()
        return (dynamicallyObserved.take(6) + rotatedRest.take(6) + recentTail + preferredVisited + dynamicallyObserved.drop(6) + rotatedRest.drop(6))
            .distinct()
            .take(48)
    }

    private fun parseEngineHits(
        spec: OpenWebEngineSpec,
        finalUrl: String,
        body: String,
    ): List<RawEngineHit> = when (spec.kind) {
        OpenWebEngineKind.SO_MOBILE_WEB -> parseSoMobileHits(body, finalUrl)
        OpenWebEngineKind.BAIDU_MOBILE_WEB -> parseBaiduMobileHits(body, finalUrl)
        OpenWebEngineKind.BAIDU_MOBILE_VIDEO -> parseBaiduMobileVideoHits(body, finalUrl)
        OpenWebEngineKind.BAIDU_DESKTOP_VIDEO -> parseBaiduDesktopVideoHits(body)
        OpenWebEngineKind.SOGOU_WEB -> parseSogouWebHits(body, finalUrl)
        OpenWebEngineKind.SOGOU_VIDEO -> parseSogouVideoHits(body, finalUrl)
        OpenWebEngineKind.YAHOO_VIDEO -> parseYahooVideoHits(body, finalUrl)
        OpenWebEngineKind.BING_VIDEOS_ASYNC -> parseBingVideoAsyncHits(body)
        OpenWebEngineKind.BING_WEB_HTML -> parseBingWebHtmlHits(body, finalUrl)
        OpenWebEngineKind.SEARXNG_AUTO -> parseSearxngAutoHits(body, finalUrl)
    }

    internal fun parseSoMobileHits(html: String, baseUrl: String): List<RawEngineHit> {
        val doc = Jsoup.parse(html, baseUrl)
        if (parser.isStandaloneChallenge(doc)) return emptyList()
        val out = ArrayList<RawEngineHit>(80)
        for (card in doc.select(".res-list, .g-card, .mohe-cont, .mh-box, article, .result")) {
            val cardTitle = card.selectFirst("h3, .res-title, .mh-title, [class*=title]")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val mdUrl = card.attr("data-mdurl").trim().ifEmpty { card.attr("data-url").trim() }
            if (mdUrl.startsWith("http://") || mdUrl.startsWith("https://")) {
                out += RawEngineHit(mdUrl, cardTitle)
            }
            for (a in card.select("a[href]").take(24)) {
                val rawAText = a.text().trim().takeIf { it.length >= 2 }
                val aTitle = when {
                    cardTitle != null && rawAText != null && !rawAText.contains(cardTitle) -> "$cardTitle - $rawAText"
                    rawAText != null -> rawAText
                    else -> cardTitle
                }
                val aMd = a.attr("data-mdurl").trim().ifEmpty { a.attr("data-url").trim() }
                if (aMd.startsWith("http://") || aMd.startsWith("https://")) {
                    out += RawEngineHit(aMd, aTitle)
                }
                val href = a.attr("href").trim()
                extractRedirectQueryTarget(href)?.let { target ->
                    out += RawEngineHit(target, aTitle)
                } ?: run {
                    if (href.startsWith("http://") || href.startsWith("https://")) {
                        out += RawEngineHit(href, aTitle)
                    }
                }
            }
        }
        if (out.isEmpty()) {
            for (a in doc.select("a[href], [data-mdurl], [data-url]").take(120)) {
                val title = a.text().trim().takeIf { it.length >= 2 }
                val md = a.attr("data-mdurl").trim().ifEmpty { a.attr("data-url").trim() }
                if (md.startsWith("http://") || md.startsWith("https://")) {
                    out += RawEngineHit(md, title)
                }
                val href = a.attr("href").trim()
                val target = extractRedirectQueryTarget(href) ?: href.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                if (target != null) out += RawEngineHit(target, title)
            }
        }
        return out
    }

    internal fun parseBaiduMobileHits(html: String, baseUrl: String): List<RawEngineHit> {
        if ("wappass.baidu.com" in html && html.length < 4096) return emptyList()
        val doc = Jsoup.parse(html, baseUrl)
        if (parser.isStandaloneChallenge(doc)) return emptyList()
        val out = ArrayList<RawEngineHit>(40)
        for (card in doc.select("div.c-result, div.result, article")) {
            val title = card.selectFirst("h3, .c-title, [role=heading]")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val dataLog = Parser.unescapeEntities(card.attr("data-log"), false)
            if (dataLog.isNotEmpty()) {
                BAIDU_MU_REGEX.find(dataLog)?.groupValues?.getOrNull(1)?.let { rawMu ->
                    val decoded = decodeSimpleEscapes(rawMu)
                    if (decoded.startsWith("http://") || decoded.startsWith("https://")) {
                        out += RawEngineHit(decoded, title)
                    }
                }
            }
            val muAttr = card.attr("mu").trim()
            if (muAttr.startsWith("http://") || muAttr.startsWith("https://")) {
                out += RawEngineHit(muAttr, title)
            }
        }
        return out
    }

    internal fun parseBaiduMobileVideoHits(html: String, baseUrl: String): List<RawEngineHit> {
        if ("wappass.baidu.com" in html && html.length < 4096) return emptyList()
        val parseable = if (html.contains("<body", ignoreCase = true)) html else "<body>$html</body>"
        val doc = Jsoup.parse(parseable, baseUrl)
        val out = ArrayList<RawEngineHit>(36)
        for (anchor in doc.select("a[data-loc], a[href*=extra=]")) {
            val title = anchor.selectFirst("span.c-text-line-text, .c-title, h3, [class*=title]")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: anchor.attr("aria-label").trim().takeIf { it.isNotEmpty() }
            val resolved = resolveBaiduMobileVideoUrl(anchor) ?: continue
            out += RawEngineHit(resolved, title)
        }
        return out
    }

    private fun resolveBaiduMobileVideoUrl(anchor: Element): String? {
        val href = anchor.attr("href").trim()
        val qIdx = href.indexOf('?')
        if (qIdx >= 0) {
            for (pair in href.substring(qIdx + 1).split('&')) {
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                if (pair.substring(0, eq).equals("extra", ignoreCase = true)) {
                    val decoded = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrNull()
                    if (!decoded.isNullOrBlank()) {
                        val obj = MiniJson.parseObject(decoded)
                        val loc = ((obj?.get("log_loc") as? String) ?: (obj?.get("loc") as? String))?.trim()
                        if (!loc.isNullOrEmpty()) {
                            val clean = if (loc.startsWith("http%", ignoreCase = true)) {
                                runCatching { URLDecoder.decode(loc, "UTF-8") }.getOrDefault(loc)
                            } else loc
                            if (clean.startsWith("http://") || clean.startsWith("https://")) return clean
                        }
                    }
                }
            }
        }
        val dataLoc = anchor.attr("data-loc").trim()
        if (dataLoc.isNotEmpty()) {
            val clean = if (dataLoc.startsWith("http%", ignoreCase = true)) {
                runCatching { URLDecoder.decode(dataLoc, "UTF-8") }.getOrDefault(dataLoc)
            } else dataLoc
            if (clean.startsWith("http://") || clean.startsWith("https://")) return clean
        }
        return null
    }

    internal fun parseBaiduDesktopVideoHits(html: String): List<RawEngineHit> {
        if ("wappass.baidu.com" in html && html.length < 4096) return emptyList()
        val parseable = if (html.contains("<body", ignoreCase = true)) html else "<body>$html</body>"
        val doc = Jsoup.parse(parseable, "https://www.baidu.com/")
        val out = ArrayList<RawEngineHit>(36)
        for (card in doc.select("div.video_list, div.result, div[class*=video-item]")) {
            val title = card.selectFirst("a.video-title, [class*=video-title], .video_small_intro a, h3, a[title]")
                ?.let { it.attr("title").trim().ifEmpty { it.text().trim() } }
                ?.takeIf { it.isNotEmpty() }
            extractPrecedingHtmlCommentUrl(card)?.let { commentUrl ->
                out += RawEngineHit(commentUrl, title)
            }
            val cardHtml = card.outerHtml()
            for (m in HTML_COMMENT_HTTP_URL_REGEX.findAll(cardHtml)) {
                out += RawEngineHit(m.groupValues[1].trim(), title)
            }
        }
        return out
    }

    private fun extractPrecedingHtmlCommentUrl(card: Element): String? {
        var sib = card.previousSibling()
        var steps = 0
        while (sib != null && steps < 4) {
            if (sib is Comment) {
                val text = sib.data.trim().substringBefore(' ').trim()
                if (text.startsWith("http://", ignoreCase = true) || text.startsWith("https://", ignoreCase = true)) {
                    return text
                }
            } else if (sib is Element) {
                break
            }
            sib = sib.previousSibling()
            steps++
        }
        return null
    }

    internal fun parseYahooVideoHits(html: String, baseUrl: String): List<RawEngineHit> {
        val doc = Jsoup.parse(html, baseUrl)
        val out = ArrayList<RawEngineHit>(48)
        for (anchor in doc.select("li[id^=resitem-] a[data-referenceurl], a.video-tile[data-referenceurl], a[data-referenceurl]")) {
            val rawRef = anchor.attr("data-referenceurl").trim()
            if (rawRef.isEmpty()) continue
            val ref = when {
                rawRef.startsWith("http://") || rawRef.startsWith("https://") -> rawRef
                rawRef.startsWith("//") -> "https:$rawRef"
                '.' in rawRef.substringBefore('/') && !rawRef.startsWith("/") -> "https://$rawRef"
                else -> continue
            }
            val anchorOwnText = anchor.text().trim()
                .takeIf { it.length >= 2 && !PURE_DURATION_OR_META_REGEX.matches(it) }
            val parentCardTitle = anchor.parents().firstOrNull { it.tagName() == "li" || it.hasClass("itm") || it.hasClass("v-card") }
                ?.selectFirst(".tile-title, h3, [class*=title], .v-meta h3")
                ?.text()?.trim()?.takeIf { it.isNotEmpty() }
            val title = anchor.selectFirst(".tile-title, h3, [class*=title]")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                ?: anchor.attr("aria-label").trim().takeIf { it.isNotEmpty() }
                ?: anchorOwnText
                ?: parentCardTitle
                ?: anchor.selectFirst("img[alt]")?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
                ?: anchor.attr("title").trim().takeIf { it.isNotEmpty() }
            out += RawEngineHit(ref, title)
        }
        return out
    }

    internal fun parseSogouWebHits(html: String, baseUrl: String): List<RawEngineHit> {
        if ("antispider" in baseUrl.lowercase(Locale.ROOT)) return emptyList()
        val doc = Jsoup.parse(html, baseUrl)
        if (parser.isStandaloneChallenge(doc)) return emptyList()
        val out = ArrayList<RawEngineHit>(32)
        for (card in doc.select(".vrwrap, .rb, .results > div")) {
            val title = card.selectFirst("h3, .vr-title")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            for (el in card.select("[data-mdurl], [data-url], h3 a[href], a[href]")) {
                val md = el.attr("data-mdurl").trim().ifEmpty { el.attr("data-url").trim() }
                if (md.startsWith("http://") || md.startsWith("https://")) {
                    out += RawEngineHit(md, title)
                }
                val href = el.attr("href").trim()
                val redirectTarget = extractRedirectQueryTarget(href)
                if (redirectTarget != null) {
                    out += RawEngineHit(redirectTarget, title)
                } else if ((href.startsWith("http://") || href.startsWith("https://")) && "sogou.com" !in href.lowercase(Locale.ROOT)) {
                    out += RawEngineHit(href, title)
                }
            }
        }
        return out
    }

    internal fun parseSogouVideoHits(html: String, baseUrl: String): List<RawEngineHit> {
        if ("antispider" in baseUrl.lowercase(Locale.ROOT)) return emptyList()
        val out = ArrayList<RawEngineHit>(32)
        val doc = Jsoup.parse(html, baseUrl)
        for (el in doc.select("[data-url], a[href]")) {
            val title = el.attr("title").trim().ifEmpty { el.text().trim() }.takeIf { it.length >= 2 }
            val dUrl = el.attr("data-url").trim()
            if ((dUrl.startsWith("http://") || dUrl.startsWith("https://")) && "sogou.com" !in dUrl.lowercase(Locale.ROOT)) {
                out += RawEngineHit(dUrl, title)
            }
            val href = el.attr("href").trim()
            extractRedirectQueryTarget(href)?.let { out += RawEngineHit(it, title) }
        }
        for (m in JSON_EXTERNAL_URL_FIELD_REGEX.findAll(html)) {
            val raw = decodeSimpleEscapes(m.groupValues[1])
            if ((raw.startsWith("http://") || raw.startsWith("https://")) && "sogou.com" !in raw.lowercase(Locale.ROOT)) {
                out += RawEngineHit(raw, null)
            }
        }
        return out
    }

    internal fun parseBingVideoAsyncHits(html: String): List<RawEngineHit> {
        val doc = Jsoup.parse(html, "https://cn.bing.com/")
        val out = ArrayList<RawEngineHit>(64)
        fun collectAttr(attrName: String) {
            for (el in doc.select("[$attrName]")) {
                val rawJson = Parser.unescapeEntities(el.attr(attrName).trim(), false)
                if (rawJson.isEmpty()) continue
                val parsed = MiniJson.parseObject(rawJson)
                val pgurl = (parsed?.get("pgurl") as? String)?.trim()
                    ?: BING_PGURL_FALLBACK_REGEX.find(rawJson)?.groupValues?.getOrNull(1)?.let(::decodeSimpleEscapes)
                    ?: continue
                if (!pgurl.startsWith("http://") && !pgurl.startsWith("https://")) continue
                val title = ((parsed?.get("vt") as? String) ?: (parsed?.get("tl") as? String))?.trim()
                    ?.ifEmpty { el.selectFirst(".tl, [title]")?.let { it.attr("title").trim().ifEmpty { it.text().trim() } }.orEmpty() }
                    ?.takeIf { it.isNotEmpty() }
                    ?: el.selectFirst(".tl, [title]")?.let { it.attr("title").trim().ifEmpty { it.text().trim() } }?.takeIf { it.isNotEmpty() }
                out += RawEngineHit(pgurl, title)
            }
        }
        collectAttr("vrhm")
        collectAttr("mmeta")
        collectAttr("m")
        return out
    }

    internal fun parseBingWebHtmlHits(html: String, baseUrl: String): List<RawEngineHit> {
        val doc = Jsoup.parse(html, baseUrl)
        if (parser.isStandaloneChallenge(doc)) return emptyList()
        val out = ArrayList<RawEngineHit>(32)
        for (item in doc.select("li.b_algo, .b_algo")) {
            val a = item.selectFirst("h2 a[href], a[href]") ?: continue
            val title = a.text().trim().takeIf { it.isNotEmpty() }
            val rawHref = a.attr("href").trim()
            val resolved = decodeBingTrackingUrl(rawHref) ?: rawHref
            if (resolved.startsWith("http://") || resolved.startsWith("https://")) {
                out += RawEngineHit(resolved, title)
            }
        }
        return out
    }

    @Suppress("UNCHECKED_CAST")
    internal fun parseSearxngAutoHits(body: String, baseUrl: String): List<RawEngineHit> {
        val trimmed = body.trimStart()
        if (trimmed.startsWith("{")) {
            val obj = MiniJson.parseObject(trimmed) ?: return emptyList()
            val rows = obj["results"] as? List<*> ?: return emptyList()
            val out = ArrayList<RawEngineHit>(rows.size)
            for (row in rows) {
                val map = row as? Map<String, Any?> ?: continue
                val url = (map["url"] as? String)?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                    ?: continue
                val title = (map["title"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                out += RawEngineHit(url, title)
            }
            return out
        }
        val doc = Jsoup.parse(body, baseUrl)
        val out = ArrayList<RawEngineHit>(32)
        for (article in doc.select("article.result, .result")) {
            val a = article.selectFirst("h3 a[href], a.url_header[href], a[href]") ?: continue
            val href = a.absUrl("href").ifEmpty { a.attr("href").trim() }
            if (href.startsWith("http://") || href.startsWith("https://")) {
                val title = article.selectFirst("h3, h4")?.text()?.trim()?.ifEmpty { a.text().trim() }?.takeIf { it.isNotEmpty() }
                out += RawEngineHit(href, title)
            }
        }
        return out
    }

    private fun extractRedirectQueryTarget(href: String): String? {
        if (href.isEmpty()) return null
        val qIdx = href.indexOf('?')
        val query = if (qIdx >= 0) href.substring(qIdx + 1) else return null
        for (param in query.split('&')) {
            val eq = param.indexOf('=')
            if (eq <= 0) continue
            val key = param.substring(0, eq).lowercase(Locale.ROOT)
            if (key !in REDIRECT_TARGET_QUERY_KEYS) continue
            val rawVal = param.substring(eq + 1).substringBefore('#')
            val decoded = runCatching { URLDecoder.decode(rawVal, "UTF-8").trim() }.getOrNull() ?: continue
            if (decoded.startsWith("http://") || decoded.startsWith("https://")) return decoded
        }
        return null
    }

    internal fun decodeBingTrackingUrl(href: String): String? {
        val http = href.toHttpUrlOrNull() ?: return null
        val host = http.host.lowercase(Locale.ROOT)
        if (!host.endsWith("bing.com") || !http.encodedPath.startsWith("/ck/")) return null
        val uParam = http.queryParameter("u")?.trim() ?: return null
        if (!uParam.startsWith("a1") || uParam.length <= 4) return null
        val payload = uParam.substring(2)
        val padded = when (payload.length % 4) {
            2 -> "$payload=="
            3 -> "$payload="
            else -> payload
        }
        val decoded = runCatching {
            String(Base64.getUrlDecoder().decode(padded), Charsets.UTF_8).trim()
        }.getOrNull() ?: return null
        return decoded.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    private fun decodeSimpleEscapes(raw: String): String =
        raw.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&").trim()

    private fun isSearchEngineOwnOrInternalHost(host: String, searxngHosts: Set<String>): Boolean {
        val h = host.lowercase(Locale.ROOT)
        if (h in searxngHosts) return true
        if (SEARCH_ENGINE_ROOT_DOMAINS.any { h == it || h.endsWith(".$it") }) return true
        if (h == "baidu.com" || h in BAIDU_NON_VIDEO_HOSTS) return true
        return false
    }

    internal fun isGenericNonVideoNoiseUrl(
        url: String,
        normalizedHost: String,
        fromVideoEngine: Boolean = false,
    ): Boolean {
        val http = url.toHttpUrlOrNull() ?: return true
        val pathLower = http.encodedPath.lowercase(Locale.ROOT)
        val queryLower = http.encodedQuery?.lowercase(Locale.ROOT).orEmpty()
        if (NON_VIDEO_FILE_EXTENSIONS.any { pathLower.endsWith(it) }) return true

        val fullHostLower = http.host.lowercase(Locale.ROOT)
        val hasVideoSubdomain = VIDEO_SUBDOMAIN_PREFIXES.any { fullHostLower.startsWith(it) }
        val hasExplicitPlayOrVod = hasVideoSubdomain ||
            EXPLICIT_VIDEO_PATH_OR_QUERY_MARKERS.any { it in pathLower || it in queryLower } ||
            PORTAL_VIDEO_ID_PATH_REGEX.containsMatchIn(pathLower)
        if (hasExplicitPlayOrVod) return false

        val segments = pathLower.split('/').filter { it.isNotEmpty() }
        if (segments.any { it in HARD_NON_VIDEO_PATH_SEGMENTS || SEARCH_OR_TOPIC_SEGMENT_REGEX.containsMatchIn(it) }) {
            return true
        }
        if (fromVideoEngine) {
            // Dedicated video search engines (Yahoo Video, Baidu Video, Bing Video, SearXNG Videos)
            // legitimately index embedded video pages under /article/, /news/, /YYYY/MM/, or news.* hosts;
            // let BoundedSiteVideoCrawler fetch and verify real <video> / stream evidence on the page.
            val hostLabels = fullHostLower.split('.').filter { it.isNotEmpty() }
            if (hostLabels.size >= 3 && HARD_NON_VIDEO_SUBDOMAIN_PREFIXES.any { fullHostLower.startsWith(it) }) {
                return true
            }
            return false
        }

        val hostLabels = fullHostLower.split('.').filter { it.isNotEmpty() }
        if (hostLabels.size >= 3 && NON_VIDEO_SUBDOMAIN_PREFIXES.any { fullHostLower.startsWith(it) }) {
            return true
        }
        if (DATE_BLOG_PATH_REGEX.containsMatchIn(pathLower)) return true
        if (segments.any { it in NON_VIDEO_PATH_SEGMENTS }) return true
        return false
    }

    private fun scoreCandidate(url: String, titleHint: String?, terms: QueryTerms): Int {
        val lower = url.lowercase(Locale.ROOT)
        var score = 100
        if (PLAYBACK_URL_MARKERS.any { it in lower } || EPISODE_NUMERIC_HTML_REGEX.containsMatchIn(lower)) {
            score += 240
        } else if (DETAIL_VOD_URL_MARKERS.any { it in lower }) {
            score += 150
        }
        if (!titleHint.isNullOrBlank()) {
            val kwScore = QueryRelevanceMatcher.scoreTitle(titleHint, terms)
            val kwHits = QueryRelevanceMatcher.countKeywordHits(titleHint, null, url, terms)
            if (kwHits > 0) score += 200 + minOf(200, kwScore)
            val lowerTitle = titleHint.lowercase(Locale.ROOT)
            if (VIDEO_TITLE_INTENT_TOKENS.any { it in lowerTitle }) score += 85
        } else {
            val slugHits = QueryRelevanceMatcher.countKeywordHits(null, null, url, terms)
            if (slugHits > 0) score += 120
        }
        return score
    }

    private fun interleaveAcrossSmallDomains(hits: Collection<RawSeedHit>): List<OpenWebSeedCandidate> {
        val byDomain = LinkedHashMap<String, MutableList<RawSeedHit>>()
        for (hit in hits.sortedByDescending { it.score }) {
            val bucket = byDomain.getOrPut(hit.host) { ArrayList(MAX_SEEDS_PER_DOMAIN) }
            if (bucket.size < MAX_SEEDS_PER_DOMAIN) {
                bucket += hit
            }
        }
        val orderedBuckets = byDomain.values.sortedByDescending { it.first().score }
        val interleaved = ArrayList<OpenWebSeedCandidate>(minOf(MAX_TOTAL_SEEDS, hits.size))
        for (round in 0 until MAX_SEEDS_PER_DOMAIN) {
            for (bucket in orderedBuckets) {
                if (round < bucket.size) {
                    val h = bucket[round]
                    interleaved += OpenWebSeedCandidate(
                        url = h.url,
                        host = h.host,
                        titleHint = h.titleHint,
                        score = h.score - round * 25,
                        sourceEngine = h.sourceEngine,
                        fromVideoEngine = h.fromVideoEngine,
                    )
                    if (interleaved.size >= MAX_TOTAL_SEEDS) return interleaved
                }
            }
        }
        return interleaved
    }

    private fun fetchEngineResponse(
        spec: OpenWebEngineSpec,
        deadlineMs: Long,
        sessionCalls: MutableSet<Call>,
        cancelled: () -> Boolean,
    ): Pair<String, String>? {
        var current = spec.url.toHttpUrlOrNull() ?: return null
        var hop = 0
        while (hop <= 1) {
            if (closed.get() || cancelled() || monotonicMillis() >= deadlineMs) return null
            if (!isNetworkAdmitted(current.host)) return null
            val remaining = (deadlineMs - monotonicMillis()).coerceAtLeast(1L)
            val timeoutMs = minOf(spec.timeoutMs, remaining).coerceAtLeast(1L)
            val ua = if (spec.mobileUserAgent) MOBILE_SEARCH_UA else DESKTOP_SEARCH_UA
            val reqBuilder = Request.Builder()
                .url(current)
                .header("User-Agent", ua)
                .header("Accept", spec.acceptHeader)
                .header("Accept-Language", spec.acceptLanguage)
                .header("Accept-Encoding", "gzip, identity")
                .get()
            spec.referer?.let { reqBuilder.header("Referer", it) }
            val wireRequest = reqBuilder.build()

            val call = if (scriptedCallFactory != null) {
                scriptedCallFactory.invoke(wireRequest)
            } else {
                val dns = SeedDns(current.host, allowLoopbackForDebug) {
                    if (closed.get() || cancelled() || monotonicMillis() >= deadlineMs) {
                        throw IOException("ESV_SEED_STOPPED")
                    }
                }
                val perCallClient = baseHttpClient.newBuilder()
                    .dns(dns)
                    .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                    .build()
                perCallClient.newCall(wireRequest)
            }

            activeCalls += call
            sessionCalls += call
            try {
                call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
                call.execute().use { resp ->
                    if (closed.get() || cancelled() || monotonicMillis() >= deadlineMs) return null
                    if (resp.code in setOf(401, 403, 407, 429, 503)) return null
                    if (resp.header("cf-mitigated")?.equals("challenge", ignoreCase = true) == true) return null
                    if (resp.code in REDIRECT_CODES) {
                        val loc = resp.header("Location")?.trim()?.takeIf { it.isNotEmpty() && it.length <= 2048 } ?: return null
                        val lowerLoc = loc.lowercase(Locale.ROOT)
                        if (CHALLENGE_REDIRECT_TOKENS.any { it in lowerLoc }) return null
                        val next = current.resolve(loc) ?: return null
                        if (next.scheme !in setOf("http", "https")) return null
                        current = next
                        hop++
                        return@use
                    }
                    if (resp.code != 200) return null
                    val body = resp.body ?: return null
                    val encoding = resp.header("Content-Encoding")?.trim()?.lowercase(Locale.ROOT)
                    val charset: Charset? = resp.header("Content-Type")?.let(parser::extractCharsetFromHeader)
                    val bytes = readBoundedBytes(body.byteStream(), encoding == "gzip", MAX_ENGINE_RESPONSE_BYTES, deadlineMs, cancelled)
                        ?: return null
                    val decoded = parser.decodeHtmlBytes(bytes, charset)
                    return current.toString() to decoded
                }
            } catch (_: Exception) {
                return null
            } finally {
                activeCalls.remove(call)
                sessionCalls.remove(call)
            }
        }
        return null
    }

    private fun readBoundedBytes(
        rawStream: InputStream,
        gzip: Boolean,
        capBytes: Int,
        deadlineMs: Long,
        cancelled: () -> Boolean,
    ): ByteArray? {
        val out = ByteArrayOutputStream(minOf(capBytes, 32_768))
        val buf = ByteArray(4096)
        try {
            val stream = if (gzip) GZIPInputStream(rawStream, 4096) else rawStream
            stream.use { input ->
                while (out.size() < capBytes) {
                    if (closed.get() || cancelled() || monotonicMillis() >= deadlineMs) break
                    val room = capBytes - out.size()
                    val n = input.read(buf, 0, minOf(buf.size, room))
                    if (n < 0) break
                    if (n == 0) break
                    out.write(buf, 0, n)
                }
            }
        } catch (_: EOFException) {
            // Allow truncated SERP prefix if meaningful HTML was already read.
        } catch (_: ZipException) {
            // Allow truncated gzip prefix if meaningful HTML was already read.
        } catch (_: IOException) {
            if (out.size() < 4096) return null
        }
        return out.toByteArray().takeIf { it.isNotEmpty() }
    }

    private fun isNetworkAdmitted(host: String): Boolean {
        if (scriptedCallFactory != null) return true
        val lower = host.lowercase(Locale.ROOT)
        if (!host.contains(':') && !host.matches(NUMERIC_IP_REGEX)) {
            if (!allowLoopbackForDebug && (lower == "localhost" || lower.endsWith(".localhost") || lower.endsWith(".local"))) {
                return false
            }
            return true
        }
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        return if (allowLoopbackForDebug) {
            addr.isLoopbackAddress || VerificationOriginPolicy.publicAddress(addr.address)
        } else {
            VerificationOriginPolicy.publicAddress(addr.address)
        }
    }

    private fun normalizeCandidateUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > 2048 || trimmed.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) {
            return null
        }
        val http = trimmed.toHttpUrlOrNull() ?: return null
        if (http.scheme !in setOf("http", "https")) return null
        if (http.username.isNotEmpty() || http.password.isNotEmpty() || http.host.isBlank()) return null
        val builder = http.newBuilder().fragment(null).query(null)
        for (i in 0 until http.querySize) {
            val name = http.queryParameterName(i)
            val lower = name.lowercase(Locale.ROOT)
            if (lower in TRACKING_PARAMS || lower.startsWith("utm_")) continue
            builder.addQueryParameter(name, http.queryParameterValue(i))
        }
        return builder.build().toString()
    }

    private fun canonicalSeedKey(url: String): String? {
        val http = url.toHttpUrlOrNull() ?: return null
        val host = SiteBlacklistPolicy.normalizeHost(url) ?: http.host.lowercase(Locale.ROOT)
        val path = http.encodedPath.let { if (it.length > 1) it.trimEnd('/') else it }
        val q = http.encodedQuery?.let { "?$it" }.orEmpty()
        return "${http.scheme}://$host:${http.port}$path$q"
    }

    private class SeedDns(
        private val expectedHost: String,
        private val allowLoopbackForDebug: Boolean,
        private val checkActive: () -> Unit,
    ) : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            checkActive()
            if (!hostname.equals(expectedHost, ignoreCase = true)) throw UnknownHostException("ESV_SEED_HOST_MISMATCH")
            val raw = InetAddress.getAllByName(hostname)
            if (raw.any { addr ->
                addr.isAnyLocalAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress ||
                    (!allowLoopbackForDebug && addr.isLoopbackAddress) ||
                    (addr.address.size == 4 && !addr.isLoopbackAddress && !VerificationOriginPolicy.publicAddress(addr.address))
            }) {
                throw UnknownHostException("ESV_SEED_PRIVATE_DENIED")
            }
            val valid = raw.filter { addr ->
                if (allowLoopbackForDebug && addr.isLoopbackAddress) true
                else VerificationOriginPolicy.publicAddress(addr.address)
            }.sortedBy { if (it.address.size == 4) 0 else 1 }
            if (valid.isEmpty()) throw UnknownHostException("ESV_SEED_NON_PUBLIC")
            return valid.take(4)
        }
    }

    companion object {
        private val observedBlockedCounts = ConcurrentHashMap<String, AtomicInteger>()
        private const val SEED_CONCURRENCY = 12
        private const val MAX_SEEDS_PER_DOMAIN = 5
        private const val MAX_TOTAL_SEEDS = 120
        private const val MAX_SERP_WAVE_OFFSET = 11
        private const val MAX_ENGINE_RESPONSE_BYTES = 1_572_864
        const val TOTAL_SEED_COLLECTION_TIMEOUT_MS = 9_500L
        private val PURE_DURATION_OR_META_REGEX = Regex("""^(?:\d{1,2}:)?\d{1,2}:\d{2}$""")

        private const val MOBILE_SEARCH_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        private const val DESKTOP_SEARCH_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val NUMERIC_IP_REGEX = Regex("[0-9.]+")
        private val BAIDU_MU_REGEX = Regex(""""mu"\s*:\s*"([^"\\]+(?:\\.[^"\\]*)*)"""")
        private val BING_PGURL_FALLBACK_REGEX = Regex(""""pgurl"\s*:\s*"(https?:[^"\\]+(?:\\.[^"\\]*)*)"""")
        private val HTML_COMMENT_HTTP_URL_REGEX = Regex("""<!--\s*(https?://[^\s<>"]+?)\s*-->""")
        private val JSON_EXTERNAL_URL_FIELD_REGEX = Regex(""""(?:url|play_url|page_url|target_url)"\s*:\s*"(https?:\\?/\\?/[^"\\\s]{8,512})"""")
        private val EPISODE_NUMERIC_HTML_REGEX = Regex("""/\d+[-_]\d+(?:[-_]\d+)?\.html?$""")

        private val CHALLENGE_REDIRECT_TOKENS = listOf(
            "wappass", "antispider", "captcha", "turnstile", "challenge", "/verify", "sec.sogou", "safe.so.com",
        )

        private val REDIRECT_TARGET_QUERY_KEYS = setOf("u", "url", "target", "ru", "mu")

        // Search engine SERP / redirector own hosts only (zero content site domains hardcoded).
        private val SEARCH_ENGINE_ROOT_DOMAINS = setOf(
            "so.com", "360.cn", "360tres.com", "qhimg.com", "qhres.com", "qhres2.com",
            "sogou.com", "sogoucdn.com",
            "bing.com", "bingj.com", "msn.cn", "microsoft.com",
            "search.yahoo.com", "geo.yahoo.com", "uservoice.com",
            "duckduckgo.com", "google.com", "google.com.hk", "googleusercontent.com",
            "bcebos.com", "bdstatic.com", "bdimg.com",
        )

        private val BAIDU_NON_VIDEO_HOSTS = setOf(
            "www.baidu.com", "m.baidu.com", "wap.baidu.com", "wappass.baidu.com",
            "baike.baidu.com", "zhidao.baidu.com", "tieba.baidu.com", "pan.baidu.com",
            "jingyan.baidu.com", "baijiahao.baidu.com", "mbd.baidu.com", "xueshu.baidu.com",
            "image.baidu.com", "map.baidu.com", "fanyi.baidu.com", "wenku.baidu.com", "baobao.baidu.com",
        )

        private val NON_VIDEO_FILE_EXTENSIONS = setOf(
            ".apk", ".ipa", ".exe", ".dmg", ".msi", ".deb", ".rpm",
            ".zip", ".rar", ".7z", ".tar", ".gz", ".bz2", ".torrent",
            ".pdf", ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx", ".txt", ".epub", ".mobi",
            ".jpg", ".jpeg", ".png", ".gif", ".webp", ".svg", ".ico", ".css", ".js", ".xml",
        )

        private val VIDEO_SUBDOMAIN_PREFIXES = listOf(
            "video.", "videos.", "v.", "vod.", "tv.", "play.", "player.",
        )

        private val PORTAL_VIDEO_ID_PATH_REGEX = Regex("""/(?:vide[a-z0-9]{8,}|b/\d+/\d+)""", RegexOption.IGNORE_CASE)

        private val EXPLICIT_VIDEO_PATH_OR_QUERY_MARKERS = listOf(
            "/vodplay", "/vod-play", "vod-play", "vod/play", "/videoplay", "/tvplay",
            "/vplay", "/xplay", "/oplay/", "/play/", "/play-", "/watch", "/video/", "/videos/",
            "/zvideo/", "/share/", "/mv/",
            "/voddetail", "/vod-detail", "vod-read", "vod/detail", "/anime/", "/bangumi/",
            "/movie/", "/movies/", "/episode", "/ep/",
        )

        private val HARD_NON_VIDEO_SUBDOMAIN_PREFIXES = listOf(
            "baike.", "wiki.", "docs.", "down.", "download.", "apk.", "soft.",
            "bbs.", "forum.", "mail.", "map.", "pan.", "shop.", "store.",
            "stock.", "invest.", "job.", "jobs.", "career.",
        )

        private val NON_VIDEO_SUBDOMAIN_PREFIXES = HARD_NON_VIDEO_SUBDOMAIN_PREFIXES + listOf(
            "travel.", "news.", "blog.", "guide.", "finance.", "edu.",
        )

        private val DATE_BLOG_PATH_REGEX = Regex("""/(?:19|20)\d{2}/(?:0?[1-9]|1[0-2])/(?:(?:0?[1-9]|[12]\d|3[01])/)?""")
        private val SEARCH_OR_TOPIC_SEGMENT_REGEX = Regex("""(?:^|[-_])(?:sou|search|zhuanti|heji|topic|topics)(?:[-_]|$)""")

        private val HARD_NON_VIDEO_PATH_SEGMENTS = setOf(
            "baike", "wiki", "wikipedia", "item", "lemma",
            "question", "questions", "answer", "answers", "ask", "faq",
            "games", "game", "shop", "store", "product", "products",
            "down", "download", "downloads", "soft", "software", "apk", "appdown",
            "book", "books", "novel", "novels", "chapter", "chapters",
            "forum", "forums", "thread", "threads", "bbs",
            "login", "signin", "register", "signup", "privacy", "terms", "about",
        )

        private val NON_VIDEO_PATH_SEGMENTS = HARD_NON_VIDEO_PATH_SEGMENTS + setOf(
            "article", "articles", "news", "blog", "blogs", "post", "posts", "story", "stories", "press",
            "guide", "guides", "travel", "tour", "tourism",
        )

        private val PLAYBACK_URL_MARKERS = listOf(
            "/vodplay", "/vod-play", "vod-play", "vod/play", "/videoplay", "/tvplay",
            "/vplay", "/xplay", "/oplay/", "/episode/", "/play/", "/play-", "/watch", "/v_show/", "/playvideo",
            "/video/", "/videos/", "/zvideo/", "/share/", "/mv/",
        )

        private val DETAIL_VOD_URL_MARKERS = listOf(
            "/voddetail", "/vod-detail", "vod-read", "vod/detail", "/vod/",
            "/detail/", "/movie/", "/movies/", "/anime/", "/bangumi/", "/tv/",
            "/video/", "/videos/", "/dy", "/juqing", "/dongman", "/zongyi",
        )

        private val VIDEO_TITLE_INTENT_TOKENS = listOf(
            "在线观看", "在线播放", "免费观看", "全集", "高清", "線上看", "剧场版",
            "完整版", "正片", "中字", "国语", "动漫", "电影", "电视剧",
            "watch", "episode", "full video", "online", "stream",
        )

        private val TRACKING_PARAMS = setOf(
            "spm_id_from", "spm", "vd_source", "fbclid", "gclid", "yclid", "from", "fr", "lang", "hl", "locale", "_ga", "_gl",
        )

        private val VIDEO_ENGINE_KINDS = setOf(
            OpenWebEngineKind.BAIDU_MOBILE_VIDEO,
            OpenWebEngineKind.BAIDU_DESKTOP_VIDEO,
            OpenWebEngineKind.SOGOU_VIDEO,
            OpenWebEngineKind.YAHOO_VIDEO,
            OpenWebEngineKind.BING_VIDEOS_ASYNC,
        )

        fun disabledForOfflineTest(): OpenWebSmallSiteExplorer = OpenWebSmallSiteExplorer(
            enabled = false,
            allowLoopbackForDebug = true,
            monotonicMillis = { System.nanoTime() / 1_000_000 },
            scriptedCallFactory = null,
            customSpecsBuilder = null,
        )

        fun forTestSpecs(
            allowLoopbackForDebug: Boolean = true,
            scriptedCallFactory: ((Request) -> Call)? = null,
            specsBuilder: (String, Set<String>, List<String>) -> List<OpenWebEngineSpec>,
        ): OpenWebSmallSiteExplorer = OpenWebSmallSiteExplorer(
            enabled = true,
            allowLoopbackForDebug = allowLoopbackForDebug,
            monotonicMillis = { System.nanoTime() / 1_000_000 },
            scriptedCallFactory = scriptedCallFactory,
            customSpecsBuilder = { kw, blk, sx, _ -> specsBuilder(kw, blk, sx) },
        )

        fun forTestWaveSpecs(
            allowLoopbackForDebug: Boolean = true,
            scriptedCallFactory: ((Request) -> Call)? = null,
            specsBuilder: (String, Set<String>, List<String>, Int) -> List<OpenWebEngineSpec>,
        ): OpenWebSmallSiteExplorer = OpenWebSmallSiteExplorer(
            enabled = true,
            allowLoopbackForDebug = allowLoopbackForDebug,
            monotonicMillis = { System.nanoTime() / 1_000_000 },
            scriptedCallFactory = scriptedCallFactory,
            customSpecsBuilder = specsBuilder,
        )
    }
}
