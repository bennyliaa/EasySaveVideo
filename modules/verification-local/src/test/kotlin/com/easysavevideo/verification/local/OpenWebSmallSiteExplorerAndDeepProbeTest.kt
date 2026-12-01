package com.easysavevideo.verification.local

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.Base64

class OpenWebSmallSiteExplorerAndDeepProbeTest {

    private class ScriptedCall(
        private val request: Request,
        private val responder: (Request) -> Response,
    ) : Call {
        private var executed = false
        private var cancelled = false
        private val callTimeout = Timeout()

        override fun request(): Request = request

        override fun execute(): Response {
            executed = true
            if (cancelled) throw IOException("Canceled")
            return responder(request)
        }

        override fun enqueue(responseCallback: Callback) = throw UnsupportedOperationException()
        override fun cancel() { cancelled = true }
        override fun isExecuted(): Boolean = executed
        override fun isCanceled(): Boolean = cancelled
        override fun timeout(): Timeout = callTimeout
        override fun clone(): Call = ScriptedCall(request, responder)
    }

    private fun htmlResponse(req: Request, html: String, status: Int = 200, location: String? = null): Response {
        val builder = Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(status)
            .message(if (status == 200) "OK" else "Status $status")
            .header("Content-Type", "text/html; charset=utf-8")
        if (location != null) builder.header("Location", location)
        val bytes = html.toByteArray(Charsets.UTF_8)
        builder.header("Content-Length", bytes.size.toString())
        return builder.body(bytes.toResponseBody("text/html; charset=utf-8".toMediaType())).build()
    }

    @Test
    fun explorerExtractsSmallSitesFiltersBlacklistNoiseRefusesCaptchaAndInterleavesDomains() {
        val bingTarget = "https://anime-small-c.example/voddetail/77.html"
        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(bingTarget.toByteArray(Charsets.UTF_8))

        val explorer = OpenWebSmallSiteExplorer.forTestSpecs(
            scriptedCallFactory = { req ->
                ScriptedCall(req) { r ->
                    val url = r.url.toString()
                    when {
                        "m.so.com/s" in url -> htmlResponse(
                            r,
                            """
                            <html><body>
                              <div class="res-list">
                                <h3>火影忍者在线观看 - 小站A</h3>
                                <a href="https://m.so.com/jump?u=https%3A%2F%2Fvod-small-a.example%2Fplay%2F101-1-1.html">播放1</a>
                                <a href="https://m.so.com/jump?u=https%3A%2F%2Fvod-small-a.example%2Fplay%2F101-1-2.html">播放2</a>
                                <a href="https://m.so.com/jump?u=https%3A%2F%2Fbilibili.com%2Fvideo%2FBV1xx">B站黑名单</a>
                                <a href="https://m.so.com/jump?u=https%3A%2F%2Fencyc.example%2Fbaike%2Fhuoying">百科图文</a>
                                <a href="https://m.so.com/jump?u=https%3A%2F%2Fdl.example%2Fapp%2Fplayer.apk">APK下载</a>
                              </div>
                            </body></html>
                            """.trimIndent(),
                        )
                        "m.baidu.com/s" in url -> htmlResponse(
                            r,
                            """
                            <html><body>
                              <div class="c-result" data-log='{"mu":"https://vod-small-b.example/vod-play-id-99-sid-1-pid-1.html"}'>
                                <h3>火影忍者 全集免费播放</h3>
                              </div>
                            </body></html>
                            """.trimIndent(),
                        )
                        "www.sogou.com/web" in url -> htmlResponse(
                            r,
                            "",
                            status = 302,
                            location = "https://www.sogou.com/antispider/?from=web",
                        )
                        "cn.bing.com/search" in url -> htmlResponse(
                            r,
                            """
                            <html><body>
                              <li class="b_algo">
                                <h2><a href="https://cn.bing.com/ck/a?u=a1$b64">火影忍者 線上看</a></h2>
                              </li>
                            </body></html>
                            """.trimIndent(),
                        )
                        else -> htmlResponse(r, "<html><body></body></html>")
                    }
                }
            },
            specsBuilder = { _, _, _ ->
                listOf(
                    OpenWebEngineSpec("so", OpenWebEngineKind.SO_MOBILE_WEB, "https://m.so.com/s?q=huoying", mobileUserAgent = true),
                    OpenWebEngineSpec("baidu", OpenWebEngineKind.BAIDU_MOBILE_WEB, "https://m.baidu.com/s?word=huoying", mobileUserAgent = true),
                    OpenWebEngineSpec("sogou", OpenWebEngineKind.SOGOU_WEB, "https://www.sogou.com/web?query=huoying"),
                    OpenWebEngineSpec("bing", OpenWebEngineKind.BING_WEB_HTML, "https://cn.bing.com/search?q=huoying"),
                )
            },
        )

        explorer.use { exp ->
            val seeds = exp.collectSeeds(
                keyword = "火影",
                blockedDomains = { setOf("bilibili.com") },
            )
            val urls = seeds.map { it.url }
            assertTrue(urls.contains("https://vod-small-a.example/play/101-1-1.html"))
            assertTrue(urls.contains("https://vod-small-a.example/play/101-1-2.html"))
            assertTrue(urls.contains("https://vod-small-b.example/vod-play-id-99-sid-1-pid-1.html"))
            assertTrue(urls.contains("https://anime-small-c.example/voddetail/77.html"))
            assertFalse(urls.any { "bilibili.com" in it })
            assertFalse(urls.any { "/baike/" in it })
            assertFalse(urls.any { it.endsWith(".apk") })
            assertFalse(urls.any { "antispider" in it || "sogou.com" in it })

            // First 3 seeds must cover 3 distinct small domains (round-robin interleaving).
            assertEquals(3, seeds.take(3).map { it.host }.distinct().size)
        }
    }

    @Test
    fun crawlOpenWebSmallSitesDeepProbesDetailPageToEpisodeAndBuildsDeferredFriendQueue() {
        val crawler = BoundedSiteVideoCrawler.withScriptedCalls(newCall = { req ->
            ScriptedCall(req) { r ->
                val url = r.url.toString()
                when {
                    url.endsWith("/robots.txt") -> Response.Builder()
                        .request(r)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()

                    url == "https://anime-small.example/voddetail/501.html" -> htmlResponse(
                        r,
                        """
                        <html>
                        <head>
                          <title>火影忍者疾风传 - 详情介绍</title>
                          <meta property="og:image" content="https://anime-small.example/posters/naruto.jpg">
                        </head>
                        <body>
                          <h1>火影忍者疾风传</h1>
                          <div class="module-play-list">
                            <a href="/vodplay/501-1-1.html">第01集</a>
                            <a href="/vodplay/501-1-2.html">第02集</a>
                          </div>
                          <div class="recommend">
                            <a href="/vodplay/888-1-1.html">海贼王 第01集</a>
                          </div>
                          <div class="friendlink">
                            <h4>友情链接</h4>
                            <a href="https://partner-vod.example/">伙伴动漫网</a>
                          </div>
                        </body>
                        </html>
                        """.trimIndent(),
                    )

                    url == "https://anime-small.example/vodplay/501-1-1.html" -> htmlResponse(
                        r,
                        """
                        <html>
                        <head><title>第01集</title></head>
                        <body>
                          <div class="stui-player__video"></div>
                          <script>var player_aaaa={"url":"https://cdn.anime-small.example/hls/501-1.m3u8"};</script>
                        </body>
                        </html>
                        """.trimIndent(),
                    )

                    url == "https://anime-small.example/vodplay/501-1-2.html" -> htmlResponse(
                        r,
                        """
                        <html>
                        <head><title>第02集</title></head>
                        <body>
                          <video src="https://cdn.anime-small.example/mp4/501-2.mp4"></video>
                        </body>
                        </html>
                        """.trimIndent(),
                    )

                    url == "https://anime-small.example/vodplay/888-1-1.html" -> htmlResponse(
                        r,
                        """
                        <html>
                        <head><title>海贼王 第01集</title></head>
                        <body><video src="https://cdn.anime-small.example/mp4/888-1.mp4"></video></body>
                        </html>
                        """.trimIndent(),
                    )

                    url == "https://anime-small.example/" -> htmlResponse(
                        r,
                        """
                        <html><body>
                          <a href="/vodplay/888-1-1.html">海贼王 第01集</a>
                        </body></html>
                        """.trimIndent(),
                    )

                    url == "https://partner-vod.example/" -> htmlResponse(
                        r,
                        """
                        <html><body>
                          <a href="/voddetail/909.html">咒术回战</a>
                        </body></html>
                        """.trimIndent(),
                    )

                    url == "https://partner-vod.example/voddetail/909.html" -> htmlResponse(
                        r,
                        """
                        <html>
                        <head><title>咒术回战 全集</title></head>
                        <body>
                          <div class="playlist"><a href="/vodplay/909-1-1.html">立即播放</a></div>
                        </body></html>
                        """.trimIndent(),
                    )

                    url == "https://partner-vod.example/vodplay/909-1-1.html" -> htmlResponse(
                        r,
                        """
                        <html>
                        <head><title>正片播放</title></head>
                        <body><video src="https://cdn.partner-vod.example/909.mp4"></video></body>
                        </html>
                        """.trimIndent(),
                    )

                    else -> htmlResponse(r, "<html><body>Not found</body></html>", status = 404)
                }
            }
        })

        crawler.use { c ->
            val seeds = listOf(
                OpenWebSeedCandidate(
                    url = "https://anime-small.example/voddetail/501.html",
                    host = "anime-small.example",
                    titleHint = "火影忍者疾风传 在线观看",
                    score = 500,
                    sourceEngine = "so",
                ),
            )
            val res = c.crawlOpenWebSmallSites(
                seeds = seeds,
                keyword = "火影",
                crawlFriendLinks = true,
                blockedDomains = { emptySet() },
            )
            assertEquals(SiteCrawlOutcome.COMPLETED, res.summary.outcome)
            assertEquals(2, res.summary.items.size)
            assertTrue(res.summary.items.all { !it.fromFriendLink && it.keywordMatched })
            assertTrue(res.summary.items.any { it.pageUrl == "https://anime-small.example/vodplay/501-1-1.html" })
            assertTrue(res.summary.items.all { it.title!!.contains("火影忍者疾风传") })
            assertTrue(res.summary.items.all { it.thumbnailUrl == "https://anime-small.example/posters/naruto.jpg" })

            // Non-keyword & partner site videos were NOT loaded yet, but queued in deferredFriendContinuation.
            val friendCont = res.deferredFriendContinuation
            assertNotNull(friendCont)

            // Crawl keyword-related sites' internal video pages without keyword matching, filling one page cleanly.
            val friendSummary = c.crawlOpenWebRelatedVideosPage(
                continuation = friendCont!!,
                targetItemCount = 6,
                blockedDomains = { emptySet() },
                excludedPageUrls = { res.summary.items.mapTo(HashSet()) { it.pageUrl } },
            )
            assertEquals(SiteCrawlOutcome.COMPLETED, friendSummary.outcome)
            assertTrue(friendSummary.items.all { it.fromFriendLink })
            assertTrue(friendSummary.items.any { it.pageUrl == "https://anime-small.example/vodplay/888-1-1.html" })
            assertTrue(friendSummary.items.any { it.pageUrl == "https://partner-vod.example/vodplay/909-1-1.html" && it.title!!.contains("咒术回战") })
        }
    }

    @Test
    fun relatedVideosPageCrawlerFillsExactPageSizeWithoutKeywordMatchAndFiltersHomepageBlogAndWordPressNoise() {
        val crawler = BoundedSiteVideoCrawler.withScriptedCalls(newCall = { req ->
            ScriptedCall(req) { r ->
                val url = r.url.toString()
                when {
                    url.endsWith("/robots.txt") -> Response.Builder()
                        .request(r)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("".toResponseBody("text/plain".toMediaType()))
                        .build()

                    url == "https://vod-related.example/play/ys-1-1.html" -> htmlResponse(
                        r,
                        """
                        <html><head><title>黄石公园纪录片 第01集</title></head>
                        <body><video src="https://cdn.vod-related.example/ys.mp4"></video></body></html>
                        """.trimIndent(),
                    )

                    url == "https://vod-related.example/" -> htmlResponse(
                        r,
                        """
                        <html>
                        <head><title>小站影院首页</title></head>
                        <body>
                          <!-- Decorative hero video on root homepage must NEVER be emitted as a video item -->
                          <video autoplay muted loop src="https://cdn.vod-related.example/banner.mp4"></video>
                          <a href="/vodtype/1.html">电影频道</a>
                          <a href="/articles/travel-guide.html">黄石公园旅游攻略</a>
                          <a href="/2024/05/25/blog-post/">日常游记博客</a>
                          <div class="friendlink">
                            <h4>友情链接</h4>
                            <a href="https://ja.wordpress.org/">Powered by WordPress</a>
                          </div>
                        </body></html>
                        """.trimIndent(),
                    )

                    url == "https://vod-related.example/vodtype/1.html" -> htmlResponse(
                        r,
                        """
                        <html><body>
                          ${(1..8).joinToString("\n") { i -> """<a href="/vodplay/${100 + i}-1-1.html">精选影片 $i - 第01集</a>""" }}
                          <a href="/vodplay/101-1-2.html">精选影片 1 - 第02集</a>
                        </body></html>
                        """.trimIndent(),
                    )

                    url == "https://vod-related.example/articles/travel-guide.html" -> htmlResponse(
                        r,
                        """
                        <html>
                        <head>
                          <title>黄石公园攻略【2026 最新】美国旅游指南</title>
                          <meta property="og:type" content="article">
                        </head>
                        <body>
                          <article><p>${"攻略正文内容。".repeat(120)}</p><video src="https://cdn.vod-related.example/promo.mp4"></video></article>
                        </body></html>
                        """.trimIndent(),
                    )

                    url == "https://vod-related.example/2024/05/25/blog-post/" -> htmlResponse(
                        r,
                        """
                        <html><head><title>旅行博客</title></head>
                        <body><video src="https://cdn.vod-related.example/blog.mp4"></video></body></html>
                        """.trimIndent(),
                    )

                    url.startsWith("https://vod-related.example/vodplay/") -> {
                        val slug = url.substringAfterLast('/').removeSuffix(".html")
                        val num = slug.substringBefore('-').toIntOrNull()?.minus(100) ?: 0
                        val ep = slug.substringAfterLast('-')
                        htmlResponse(
                            r,
                            """
                            <html><head><title>精选影片 $num - 第0${ep}集</title></head>
                            <body><video src="https://cdn.vod-related.example/$slug.mp4"></video></body></html>
                            """.trimIndent(),
                        )
                    }

                    else -> htmlResponse(r, "<html><body>Not found</body></html>", status = 404)
                }
            }
        })

        crawler.use { c ->
            val seeds = listOf(
                OpenWebSeedCandidate(
                    url = "https://vod-related.example/play/ys-1-1.html",
                    host = "vod-related.example",
                    titleHint = "黄石公园纪录片",
                    score = 500,
                    sourceEngine = "so",
                ),
            )
            val direct = c.crawlOpenWebSmallSites(
                seeds = seeds,
                keyword = "黄石公园",
                crawlFriendLinks = true,
                blockedDomains = { emptySet() },
            )
            assertEquals(1, direct.summary.items.size)
            assertNotNull(direct.deferredFriendContinuation)

            val page1 = c.crawlOpenWebRelatedVideosPage(
                continuation = direct.deferredFriendContinuation!!,
                targetItemCount = 6,
                blockedDomains = { emptySet() },
                excludedPageUrls = { setOf("https://vod-related.example/play/ys-1-1.html") },
            )
            assertEquals(SiteCrawlOutcome.COMPLETED, page1.outcome)
            assertEquals(6, page1.items.size)
            assertTrue(page1.items.all { it.fromFriendLink && !it.keywordMatched })
            assertFalse(page1.items.any { it.pageUrl == "https://vod-related.example/" })
            assertFalse(page1.items.any { "travel-guide" in it.pageUrl || "2024/05/25" in it.pageUrl || "wordpress" in it.pageUrl })
            // Episode 2 of series 101 was deduplicated while distinct movies 1..8 were available.
            assertEquals(1, page1.items.count { "/vodplay/101-" in it.pageUrl })
            assertTrue(page1.hasMorePages)
            assertNotNull(page1.continuation)

            val seenUrls = page1.items.mapTo(HashSet()) { it.pageUrl } + "https://vod-related.example/play/ys-1-1.html"
            val seenSeries = page1.items.mapTo(HashSet()) { c.computeSeriesGroupingKey(it.host, it.pageUrl, it.title) }
            val page2 = c.crawlOpenWebRelatedVideosPage(
                continuation = page1.continuation!!,
                targetItemCount = 6,
                blockedDomains = { emptySet() },
                excludedPageUrls = { seenUrls },
                existingSeriesKeys = seenSeries,
            )
            assertEquals(SiteCrawlOutcome.COMPLETED, page2.outcome)
            assertTrue(page2.items.size >= 2)
        }
    }

    @Test
    fun generalTopicSearchPrioritizesRootBlacklistDropsWebDecoysAndKeepsVerifiedVideoEngineSeeds() {
        val largeBlacklist = linkedSetOf(
            "commons.wikimedia.org", "bilibili.com", "x.com", "vimeo.com", "dailymotion.com", "youtube.com",
            "douyin.com", "tiktok.com", "iqiyi.com", "v.qq.com", "haokan.baidu.com", "quanmin.baidu.com",
        ).apply {
            for (i in 1..30) add("sub$i.minor-news.example.com")
            add("iq.com")
        }

        val probeExplorer = OpenWebSmallSiteExplorer(allowLoopbackForDebug = true)
        val defaultSpecs = probeExplorer.buildDefaultEngineSpecs(
            keyword = "猕猴桃",
            blockedDomains = largeBlacklist,
            searxngSearchUrls = emptyList(),
        )
        probeExplorer.close()
        val firstYahooSpec = defaultSpecs.first { it.kind == OpenWebEngineKind.YAHOO_VIDEO }
        assertTrue("Expected youtube.com in first Yahoo -site: exclusions", "youtube.com" in firstYahooSpec.url)
        assertTrue("Expected bilibili.com in first Yahoo -site: exclusions", "bilibili.com" in firstYahooSpec.url)

        val decoyTarget = "https://decoy-drama.example/play/36894-2-1.html"
        val decoyB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(decoyTarget.toByteArray(Charsets.UTF_8))

        val explorer = OpenWebSmallSiteExplorer.forTestSpecs(
            scriptedCallFactory = { req ->
                ScriptedCall(req) { r ->
                    val url = r.url.toString()
                    when {
                        "video.search.yahoo.com" in url -> htmlResponse(
                            r,
                            """
                            <html><body>
                              <a class="video-tile" data-referenceurl="https://www.youlai.example/video/article/08576Balg4.html" aria-label="猕猴桃的功效与作用"></a>
                              <a class="video-tile" data-referenceurl="https://news.youth-vid.example/gn/202406/t20240628_15344332.htm" aria-label="陕西眉县：猕猴桃种植科技"></a>
                              <a class="video-tile" data-referenceurl="https://sdxw.iqilu.example/share/YS0yMS0x.html" aria-label="青州：软枣猕猴桃喜获丰收"></a>
                            </body></html>
                            """.trimIndent(),
                        )
                        "www.bing.com/search" in url -> htmlResponse(
                            r,
                            """
                            <html><body>
                              <li class="b_algo">
                                <h2><a href="https://www.bing.com/ck/a?u=a1$decoyB64">機智醫生生活線上看 - 第01集</a></h2>
                              </li>
                            </body></html>
                            """.trimIndent(),
                        )
                        else -> htmlResponse(r, "<html><body></body></html>")
                    }
                }
            },
            specsBuilder = { _, _, _ ->
                listOf(
                    OpenWebEngineSpec("yv", OpenWebEngineKind.YAHOO_VIDEO, "https://video.search.yahoo.com/search/video?p=kiwi"),
                    OpenWebEngineSpec("bw", OpenWebEngineKind.BING_WEB_HTML, "https://www.bing.com/search?q=kiwi"),
                )
            },
        )

        val seeds = explorer.use { it.collectSeeds("猕猴桃", blockedDomains = { largeBlacklist }) }
        val seedUrls = seeds.map { it.url }
        assertFalse("Decoy web result without keyword must be dropped", seedUrls.any { "decoy-drama.example" in it })
        assertTrue(seedUrls.contains("https://www.youlai.example/video/article/08576Balg4.html"))
        assertTrue(seedUrls.contains("https://news.youth-vid.example/gn/202406/t20240628_15344332.htm"))
        assertTrue(seedUrls.contains("https://sdxw.iqilu.example/share/YS0yMS0x.html"))
        assertTrue(seeds.all { it.fromVideoEngine })

        val crawler = BoundedSiteVideoCrawler.withScriptedCalls(newCall = { req ->
            ScriptedCall(req) { r ->
                when (r.url.toString()) {
                    "https://www.youlai.example/video/article/08576Balg4.html" -> htmlResponse(
                        r,
                        """<html><head><title>猕猴桃的功效与作用</title></head><body><video controls src="https://cdn.youlai.example/v1.mp4"></video></body></html>""",
                    )
                    "https://news.youth-vid.example/gn/202406/t20240628_15344332.htm" -> htmlResponse(
                        r,
                        """<html><head><title>陕西眉县：猕猴桃种植科技</title></head><body><video controls src="https://cdn.youth-vid.example/v2.mp4"></video></body></html>""",
                    )
                    "https://sdxw.iqilu.example/share/YS0yMS0x.html" -> htmlResponse(
                        r,
                        """<html><head><title>青州：软枣猕猴桃喜获丰收</title></head><body><video controls src="https://cdn.iqilu.example/v3.mp4"></video></body></html>""",
                    )
                    else -> htmlResponse(r, "", status = 404)
                }
            }
        })

        crawler.use { c ->
            val res = c.crawlOpenWebSmallSites(
                seeds = seeds,
                keyword = "猕猴桃",
                crawlFriendLinks = false,
                blockedDomains = { largeBlacklist },
            )
            assertEquals(3, res.summary.items.size)
            assertTrue(res.summary.items.all { it.verified && !it.fromFriendLink && it.keywordMatched })
            assertTrue(res.summary.items.none { c.isOpenWebNoiseUrlOrTitle(it.pageUrl, it.title, verifiedVideoPage = it.verified) })
        }
    }

    @Test
    fun yahooAnchorTextExtractionAndMultiWaveBlacklistRotationCoverAllDomains() {
        val blocked48 = LinkedHashSet<String>().apply {
            for (i in 1..48) add("blocked-giant-$i.example")
        }
        val probeExplorer = OpenWebSmallSiteExplorer(allowLoopbackForDebug = true)
        try {
            val wave0YahooUrls = probeExplorer.buildDefaultEngineSpecs("猕猴桃", blocked48, emptyList(), serpWaveOffset = 0)
                .filter { it.kind == OpenWebEngineKind.YAHOO_VIDEO }
                .joinToString(" ") { it.url }
            val wave2YahooUrls = probeExplorer.buildDefaultEngineSpecs("猕猴桃", blocked48, emptyList(), serpWaveOffset = 2)
                .filter { it.kind == OpenWebEngineKind.YAHOO_VIDEO }
                .joinToString(" ") { it.url }
            assertTrue("Wave 0 covers early blacklist domains", "blocked-giant-1.example" in wave0YahooUrls)
            assertTrue("Wave 2 rotates to cover mid-list blacklist domains", "blocked-giant-17.example" in wave2YahooUrls)

            val yahooHtml = """
                <html><body><ul>
                  <li id="resitem-0">
                    <a data-referenceurl="https://www.youlai.example/video/article/08576Balg4.html">02:15</a>
                    <a data-referenceurl="https://www.youlai.example/video/article/08576Balg4.html"><span><b>猕猴桃</b>的功效与作用-有来医生</span></a>
                  </li>
                </ul></body></html>
            """.trimIndent()
            val hits = probeExplorer.parseYahooVideoHits(yahooHtml, "https://video.search.yahoo.com/")
            assertTrue(hits.any { it.titleHint?.contains("猕猴桃的功效与作用") == true })
            assertFalse(hits.any { it.titleHint == "02:15" })
        } finally {
            probeExplorer.close()
        }
    }
}
