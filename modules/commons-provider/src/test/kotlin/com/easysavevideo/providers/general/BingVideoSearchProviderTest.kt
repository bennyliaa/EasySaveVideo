package com.easysavevideo.providers.general

import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.core.model.OperationContext
import com.easysavevideo.core.model.ResourceBudget
import com.easysavevideo.discovery.DiscoveryCancellation
import com.easysavevideo.discovery.DiscoveryError
import com.easysavevideo.discovery.DiscoveryFailure
import com.easysavevideo.discovery.DiscoveryOperation
import com.easysavevideo.discovery.ProviderProgress
import com.easysavevideo.discovery.ProviderProgressScope
import com.easysavevideo.discovery.SearchFilters
import com.easysavevideo.discovery.SearchProfile
import com.easysavevideo.discovery.SearchRequest
import com.easysavevideo.discovery.SessionStamp
import com.easysavevideo.discovery.ValidationLevel
import com.easysavevideo.providers.ProviderHttpCall
import com.easysavevideo.providers.ProviderHttpRequest
import com.easysavevideo.providers.ProviderHttpResponse
import com.easysavevideo.providers.ProviderHttpTransport
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class BingVideoSearchProviderTest {
    private class MutableClock(var now: Long = 10_000L) : EpochClock {
        override fun nowMillis(): Long = now
    }

    private fun operation(deadline: Long = 30_000L, maxBytes: Long? = null): DiscoveryOperation {
        val cancellation = DiscoveryCancellation()
        return DiscoveryOperation(
            OperationContext("bing-test", deadline, cancellation, resourceBudget = ResourceBudget(2, maxBytes)),
            cancellation,
        )
    }

    private fun searchRequest(
        query: String = "nature documentary",
        safeSearch: Boolean = true,
        cursor: String? = null,
        namespaces: Set<String> = emptySet(),
    ): SearchRequest = SearchRequest(
        stamp = SessionStamp("session", 1),
        profile = SearchProfile(
            profileId = "prof",
            query = query,
            locale = "zh-CN",
            filters = SearchFilters(sourceNamespaces = namespaces, safeSearch = safeSearch),
        ),
        progress = cursor?.let {
            ProviderProgress("prof", BingVideoSearchProvider.PROVIDER_ID, "q", BingVideoSearchProvider.VERSION, 1, it, null, false, null)
        },
    )

    private fun scriptedTransport(
        vararg replies: (ProviderHttpRequest) -> ProviderHttpResponse,
    ): Pair<ProviderHttpTransport, MutableList<ProviderHttpRequest>> {
        val queue = ArrayDeque(replies.toList())
        val requests = mutableListOf<ProviderHttpRequest>()
        val transport = ProviderHttpTransport { req ->
            requests += req
            val reply = queue.removeFirst()
            object : ProviderHttpCall {
                override fun execute(): ProviderHttpResponse = reply(req)
                override fun cancel() {}
            }
        }
        return transport to requests
    }

    private fun sampleVrhmHtml(): ByteArray {
        fun card(murl: String, vt: String, du: String, smturl: String?, thid: String, md5: String, adult: Boolean = false): String {
            val smtJson = if (smturl != null) "\"smturl\":\"$smturl\"," else ""
            val raw = """{"cid":"vrptalgo","du":"$du","md5":"$md5","murl":"$murl","thid":"$thid",$smtJson"vt":"$vt","IsAdultThumb":$adult}"""
                .replace("\"", "&quot;")
            return """<div class="mc_vtvc" vrhm="$raw"></div>"""
        }
        val html = buildString {
            append("<html><body>")
            append(card("https://www.bilibili.com/video/BV1xx", "自然风光4K", "06:30", "https://tse1.mm.bing.net/th/id/thumb1?pid=2.1", "OVP.1", "md5a"))
            append(card("https://www.youtube.com/watch?v=abc123", "Mountain Time Lapse", "1:02:05", null, "OVP.2", "md5b"))
            append(card("https://example.org/adult", "Restricted", "02:00", null, "OVP.3", "md5c", adult = true))
            append(card("https://www.bing.com/videos/riverview/related", "Internal", "01:00", null, "OVP.4", "md5d"))
            append(card("http://insecure.example.com/v.mp4", "Insecure", "01:00", null, "OVP.5", "md5e"))
            append(card("https://vimeo.com/111", "Clip 3", "00:45", null, "OVP.6", "md5f"))
            append(card("https://vimeo.com/222", "Clip 4", "03:15", null, "OVP.7", "md5g"))
            append(card("https://dailymotion.com/video/x1", "Clip 5", "04:20", null, "OVP.8", "md5h"))
            append("</body></html>")
        }
        return html.toByteArray(Charsets.UTF_8)
    }

    @Test fun parsesAsyncVrhmCardsSafeSearchDurationsThumbnailsAndPagination() {
        val (transport, requests) = scriptedTransport({ req ->
            ProviderHttpResponse(
                status = 200,
                url = req.url,
                headers = mapOf("Content-Type" to listOf("text/html; charset=utf-8")),
                body = ByteArrayInputStream(sampleVrhmHtml()),
            )
        })
        val provider = BingVideoSearchProvider(clock = MutableClock(), transportOverride = transport)
        assertEquals(ProviderProgressScope.SESSION, provider.descriptor.progressScope)
        assertNull(provider.searchBudget)

        val page = provider.search(searchRequest(query = "自然风光", safeSearch = true), operation())
        assertEquals(1, requests.size)
        val reqUri = requests.single().url.toASCIIString()
        assertTrue(reqUri.contains("/videos/asyncv2?"))
        assertTrue(reqUri.contains("adlt=strict"))
        assertTrue(reqUri.contains("first=1"))
        assertEquals(5, page.results.size)
        assertEquals("p:26", page.nextCursor)
        assertFalse(page.exhausted)

        val first = page.results[0]
        assertEquals("https://www.bilibili.com/video/BV1xx", first.pageUrl)
        assertEquals("自然风光4K", first.title)
        assertEquals("bilibili.com", first.sourceName)
        assertEquals("bing-videos", first.sourceNamespace)
        assertEquals(390_000L, first.durationMs)
        assertEquals("https://tse1.mm.bing.net/th/id/thumb1?pid=2.1", first.thumbnailUrl)
        assertTrue(first.videoConfirmed)
        assertEquals(ValidationLevel.STATIC_METADATA, first.validationLevel)

        val second = page.results[1]
        assertEquals("https://www.youtube.com/watch?v=abc123", second.pageUrl)
        assertEquals(3_725_000L, second.durationMs)
        assertEquals("https://tse1.mm.bing.net/th?id=OVP.2&pid=Api", second.thumbnailUrl)
    }

    @Test fun fallsBackToSearchPageWhenAsyncEmptyAndAllowsSingleRegionalHostRedirect() {
        val (transport, requests) = scriptedTransport(
            { req ->
                ProviderHttpResponse(
                    status = 200,
                    url = req.url,
                    headers = mapOf("Content-Type" to listOf("text/html")),
                    body = ByteArrayInputStream("<html><body></body></html>".toByteArray()),
                )
            },
            { req ->
                ProviderHttpResponse(
                    status = 302,
                    url = req.url,
                    headers = mapOf("Location" to listOf("https://cn.bing.com/videos/search?q=test&first=1&adlt=off")),
                    body = ByteArrayInputStream(ByteArray(0)),
                )
            },
            { req ->
                assertEquals("cn.bing.com", req.url.host)
                ProviderHttpResponse(
                    status = 200,
                    url = req.url,
                    headers = mapOf("Content-Type" to listOf("text/html; charset=utf-8")),
                    body = ByteArrayInputStream(sampleVrhmHtml()),
                )
            },
        )
        val provider = BingVideoSearchProvider(clock = MutableClock(), transportOverride = transport)
        val page = provider.search(searchRequest(safeSearch = false), operation())
        assertEquals(3, requests.size)
        assertTrue(requests[1].url.toASCIIString().contains("/videos/search?"))
        assertTrue(requests[1].url.toASCIIString().contains("adlt=off"))
        assertEquals(6, page.results.size)
    }

    @Test fun rejectsInvalidQueriesUnrelatedNamespaceAndEvilRedirects() {
        val provider = BingVideoSearchProvider(clock = MutableClock())
        assertEquals(DiscoveryError.INVALID_QUERY, provider.refusal(searchRequest(query = "   ").profile))
        val emptyPage = provider.search(searchRequest(namespaces = setOf("searxng-1")), operation())
        assertTrue(emptyPage.exhausted)
        assertTrue(emptyPage.results.isEmpty())

        val (badRedirectTransport, _) = scriptedTransport({ req ->
            ProviderHttpResponse(
                status = 302,
                url = req.url,
                headers = mapOf("Location" to listOf("https://evil.example.com/phish")),
                body = ByteArrayInputStream(ByteArray(0)),
            )
        })
        val badProvider = BingVideoSearchProvider(clock = MutableClock(), transportOverride = badRedirectTransport)
        val failure = assertThrows(DiscoveryFailure::class.java) {
            badProvider.search(searchRequest(), operation())
        }
        assertEquals(DiscoveryError.PROVIDER_FAILURE, failure.code)
    }

    @Test fun parsesPaginatedMmetaCardsWithImgAltAndBadgeDurationAndChineseMarketParams() {
        val page2Html = """
            <html><body>
            <div class="mc_vtvc b_canvas" mmeta="{&quot;mid&quot;:&quot;M1&quot;,&quot;murl&quot;:&quot;https://www.iqiyi.com/v_tiger1.html&quot;,&quot;pgurl&quot;:&quot;https://www.iqiyi.com/v_tiger1.html&quot;,&quot;turl&quot;:&quot;https://ts1.mm.bing.net/th?id=OVP.t1&quot;,&quot;md5&quot;:&quot;md5_1&quot;}">
                <a aria-label="虎式坦克纪录片 来源: 爱奇艺 · 时长: 11 分钟31 秒" href="https://www.iqiyi.com/v_tiger1.html">
                    <img alt="虎式坦克纪录片" src="https://tse1.mm.bing.net/th/id/OVP.t1?w=302&amp;h=169"/>
                    <div class="mc_bc_rc items">11:31</div>
                </a>
            </div>
            </body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val (transport, requests) = scriptedTransport({ req ->
            ProviderHttpResponse(
                status = 200,
                url = req.url,
                headers = mapOf("Content-Type" to listOf("text/html; charset=utf-8")),
                body = ByteArrayInputStream(page2Html),
            )
        })
        val provider = BingVideoSearchProvider(clock = MutableClock(), transportOverride = transport)
        val page = provider.search(searchRequest(query = "tiger", cursor = "p:26"), operation())
        val reqUri = requests.single().url.toASCIIString()
        assertTrue(reqUri.contains("SFX=2"))
        assertTrue(reqUri.contains("cc=cn"))
        assertTrue(reqUri.contains("setlang=zh-Hans"))
        assertEquals(1, page.results.size)
        val item = page.results.single()
        assertEquals("https://www.iqiyi.com/v_tiger1.html", item.pageUrl)
        assertEquals("虎式坦克纪录片", item.title)
        assertEquals(691_000L, item.durationMs)
        assertEquals("iqiyi.com", item.sourceName)
    }

    @Test fun blacklistAndExcludedUrlsFilterGeneralEngineParsersWhilePreservingContinuation() {
        val blocked = setOf("bilibili.com", "youtube.com", "vimeo.com", "dailymotion.com")
        val page = BingVideoResponseParser.parse(
            bytes = sampleVrhmHtml(),
            baseUrl = "https://www.bing.com/videos/asyncv2",
            first = 1,
            safeSearch = true,
            blocked = blocked,
            check = {},
        )
        assertTrue(page.results.isEmpty())
        assertEquals("p:26", page.nextCursor)
        assertFalse(page.exhausted)

        val sogouJson = """
            {
              "status": 0,
              "data": {
                "list": [
                  {
                    "titleEsc": "年轻时候的叮当真可爱",
                    "url": "/vc/np?type=play&link=gy4dqzrqmuzwezjwha2tanzvgq3gembxmqzdgmlbge4tamjwmi3asmjxhe2tqmjshe3dgclon5zg2ylml5ygyylzbfuhi5dqom5c6l3omv3xgyjonb2g23bvfzyxcltdn5ws65rrf5zwqylsmuwxm2lemvxt65tjmq6tmnzzgi3tonrvg4ztmobwgq2tamzyezthe33nozzw6z3pou6tc&query=%E5%8F%AE%E5%BD%93&docid=70000025_0756",
                    "picurl": "https://qqpublic.qpic.cn/qq_public/0/1-3290527254-727B126D70FB0B77BF4A7E6033A74F17/0",
                    "duration": "00:17"
                  }
                ]
              }
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val parsedSogou = SogouVideoResponseParser.parse(
            bytes = sogouJson,
            safeSearch = true,
            blocked = blocked,
            check = {},
        )
        assertEquals(1, parsedSogou.results.size)
        val sgItem = parsedSogou.results.single()
        assertEquals("https://newsa.html5.qq.com/v1/share-video?vid=679277657368645038", sgItem.pageUrl)
        assertEquals("年轻时候的叮当真可爱", sgItem.title)
        assertEquals(17_000L, sgItem.durationMs)
        assertEquals("newsa.html5.qq.com", sgItem.sourceName)

        val sogouStateHtml = """
            <html><head><script>
            window.__INITIAL_STATE__={"result":{"shortVideo":{"pages":3,"list":[
              {"titleEsc":"罗智演讲现场","url":"https://v.youku.com/v_show/id_XNjUxODg4.html?fromvsogou=1","picurl":"https://puui.qpic.cn/vpic/0/s1.jpg","duration":"01:45","dateTime":"2025-05-01 12:00:00"},
              {"titleEsc":"已下载视频","url":"https://weibo.com/tv/show/1034:1111","duration":"00:30"},
              {"titleEsc":"被屏蔽站点","url":"https://www.bilibili.com/video/BV1blocked","duration":"00:30"}
            ]}}};
            </script></head><body></body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val sogouHtmlPage = SogouVideoResponseParser.parseInitialStateHtml(
            bytes = sogouStateHtml,
            pageNum = 1,
            safeSearch = true,
            blocked = blocked,
            excluded = setOf("https://weibo.com/tv/show/1034:1111"),
            check = {},
        )
        assertEquals(1, sogouHtmlPage.results.size)
        assertEquals("https://v.youku.com/v_show/id_XNjUxODg4.html", sogouHtmlPage.results.single().pageUrl)

        val baiduHtml = """
            <html><body>
              <a href="https://m.baidu.com/tc?extra=%7B%22log_loc%22%3A%22https%253A%252F%252Fhaokan.baidu.com%252Fv%253Fvid%253D8092%22%2C%22loc%22%3A%22https%253A%252F%252Fhaokan.baidu.com%252Fv%253Fvid%253D8092%22%7D" data-loc="https://haokan.baidu.com/v?vid=8092">
                <img class="c-img-img" src="https://t15.baidu.com/it/u=1,2&amp;fm=225"/>
                <span class="video-left-text">02:05</span>
                <span class="c-text-line-text">叮当猫怀旧金曲</span>
              </a>
              <a href="https://m.baidu.com/tc?extra=%7B%22log_loc%22%3A%22https%253A%252F%252Fv.youku.com%252Fv_show%252Fid_XNjUx.html%22%2C%22loc%22%3A%22http%253A%252F%252Fv.youku.com%252Fv_show%252Fid_XNjUx.html%22%7D" data-loc="http://v.youku.com/v_show/id_XNjUx.html">
                <img class="c-img-img" src="https://t14.baidu.com/it/u=3,4&amp;fm=225"/>
                <span class="video-left-text">01:45</span>
                <span class="c-text-line-text">《小叮当》双胞胎相认</span>
              </a>
              <a data-loc="https://www.bilibili.com/video/BV1blocked">
                <span class="c-text-line-text">应被黑名单过滤</span>
              </a>
            </body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val baiduPage = BaiduMobileVideoResponseParser.parse(baiduHtml, "https://m.baidu.com/sf/vsearch", blocked) {}
        assertEquals(2, baiduPage.results.size)
        assertEquals("haokan.baidu.com", baiduPage.results[0].sourceName)
        assertEquals("v.youku.com", baiduPage.results[1].sourceName)
        assertEquals(105_000L, baiduPage.results[1].durationMs)

        val desktopBaiduAsyncHtml = """
            <!-- https://www.sznews.com/news/content/2025/luozhi.htm -->
            <div class="video_list video_short" srcid="4185">
              <a href="http://www.baidu.com/link?url=abc" class="small_img_con">
                <img src="https://gimg4.baidu.com/poster/u=1.jpg"/>
                <div class="time_con"><span class="video_play_timer">01:08</span></div>
              </a>
              <div class="video_small_intro">
                <a class="video-title c-link">院士<em>罗智</em>专访现场</a>
              </div>
            </div>
            <!-- https://www.bilibili.com/video/BV1blocked -->
            <div class="video_list video_short"><a class="video-title">应被黑名单过滤</a></div>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val deskBaiduPage = BaiduMobileVideoResponseParser.parse(desktopBaiduAsyncHtml, "https://www.baidu.com/sf/vsearch", blocked) {}
        assertEquals(1, deskBaiduPage.results.size)
        assertEquals("sznews.com", deskBaiduPage.results[0].sourceName)
        assertEquals("院士罗智专访现场", deskBaiduPage.results[0].title)
        assertEquals(68_000L, deskBaiduPage.results[0].durationMs)

        val elementAriaHtml = """
            <html><body>
              <div class="mc_vtvc" aria-label="[四川新闻] 罗智：追寻故乡的那一抹绿来源: CCTV · 时长: 6 分钟25 秒 · 单击以播放。" mmeta="{&quot;murl&quot;:&quot;https://news.cctv.com/2017/09/24/VIDE1.shtml&quot;}"></div>
            </body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val ariaPage = BingVideoResponseParser.parse(elementAriaHtml, "https://www.bing.com/videos/asyncv2", 1, true, blocked) {}
        assertEquals(1, ariaPage.results.size)
        assertEquals("[四川新闻] 罗智：追寻故乡的那一抹绿", ariaPage.results.single().title)

        // Verify duplicate vrhm/mmeta cards where outer card has vt=null never shadow the inner card's vt title,
        // and HTTP murl falls back cleanly to HTTPS pgurl!
        val duplicateStubHtml = """
            <html><body>
              <div class="mc_vtvc" vrhm="{&quot;murl&quot;:&quot;https://www.cw.com.tw/article/5100384&quot;,&quot;pgurl&quot;:&quot;https://www.cw.com.tw/article/5100384&quot;,&quot;md5&quot;:&quot;c1&quot;}"></div>
              <div class="mc_vtvc" mmeta="{&quot;murl&quot;:&quot;https://www.cw.com.tw/article/5100384&quot;,&quot;pgurl&quot;:&quot;https://www.cw.com.tw/article/5100384&quot;,&quot;vt&quot;:&quot;獨家專訪統一董座羅智先&quot;,&quot;du&quot;:&quot;04:12&quot;,&quot;turl&quot;:&quot;https://tse1.mm.bing.net/th?id=OVP.cw1&quot;}"></div>
              <div class="mc_vtvc" vrhm="{&quot;murl&quot;:&quot;http://cdn.ttv.com.tw/raw.mp4&quot;,&quot;pgurl&quot;:&quot;https://news.ttv.com.tw/news/1140826&quot;,&quot;vt&quot;:&quot;羅智強記者會回應&quot;,&quot;du&quot;:&quot;01:30&quot;}"></div>
            </body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val mergedPage = BingVideoResponseParser.parse(duplicateStubHtml, "https://cn.bing.com/videos/asyncv2", 1, true, blocked) {}
        assertEquals(2, mergedPage.results.size)
        assertEquals("獨家專訪統一董座羅智先", mergedPage.results[0].title)
        assertEquals(252_000L, mergedPage.results[0].durationMs)
        assertEquals("https://news.ttv.com.tw/news/1140826", mergedPage.results[1].pageUrl)
    }

    @Test fun generalPlannersContainZeroHardcodedWebsitesAndDeriveExclusionsPurelyFromUserBlacklist() {
        assertEquals("cute cat", BingVideoSearchProvider.cleanUpstreamQuery("\"cute cat\""))
        assertEquals("cat", BingVideoSearchProvider.cleanUpstreamQuery("#cat"))
        assertEquals("猫和老鼠", BingVideoSearchProvider.cleanUpstreamQuery("《猫和老鼠》"))
        assertEquals(
            "<div><a>keep</a></div>",
            BaiduMobileVideoResponseParser.stripTagBlocks("<div><script type=\"text/javascript\">var x=1;</script><a>keep</a></div>", "script"),
        )

        // Verify ALL Bing general facets across all pages contain ZERO site-specific filters!
        for (q in listOf("罗智", "猫咪", "cat")) {
            for (p in 1..12) {
                val (specs, _) = BingVideoSearchProvider.buildBingFacetSpecs(q, emptySet(), pageNum = p, slotsPerPage = 4)
                assertTrue(specs.none { it.qft?.contains("site-") == true || it.facetQuery.contains("site:") })
            }
        }

        // Verify Baidu general specs have ZERO site: operators when user blacklist is empty!
        val (baiduEmptyBlacklist, _) = BingVideoSearchProvider.buildBaiduGeneralSpecs("猫咪", emptySet(), batchIndex = 0, slotsPerBatch = 4)
        assertEquals(4, baiduEmptyBlacklist.size)
        assertTrue(baiduEmptyBlacklist.all { !it.wordQuery.contains("site:") })
        assertEquals(listOf(0, 10, 20), baiduEmptyBlacklist.take(3).map { it.pn })

        // When user configures a blacklist, Baidu general specs preserve exact subdomain specificity (never -site:baidu.com)!
        val userBlocked = linkedSetOf("www.bilibili.com", "tv.sohu.com", "haokan.baidu.com", "v.qq.com")
        val (baiduWithBlacklist, _) = BingVideoSearchProvider.buildBaiduGeneralSpecs("猫咪", userBlocked, batchIndex = 0, slotsPerBatch = 2)
        assertEquals(2, baiduWithBlacklist.size)
        assertEquals("猫咪", baiduWithBlacklist[0].wordQuery)
        assertTrue(baiduWithBlacklist[1].wordQuery.contains("-site:bilibili.com"))
        assertTrue(baiduWithBlacklist[1].wordQuery.contains("-site:tv.sohu.com"))
        assertTrue(baiduWithBlacklist[1].wordQuery.contains("-site:haokan.baidu.com"))
        assertTrue(baiduWithBlacklist[1].wordQuery.contains("-site:v.qq.com"))
        assertFalse(baiduWithBlacklist[1].wordQuery.contains("-site:baidu.com"))
        // Never positive `site:domain` targeting!
        assertTrue(baiduWithBlacklist.all { Regex("(?<!-)site:").find(it.wordQuery) == null })

        // Verify Latin Bing facets assign diverse global English markets instead of forcing cn/zh-Hans!
        val (latinSpecs, _) = BingVideoSearchProvider.buildBingFacetSpecs("tiger", emptySet(), pageNum = 1, slotsPerPage = 6)
        assertEquals(6, latinSpecs.size)
        assertTrue(latinSpecs.mapNotNull { it.marketCc }.toSet().containsAll(setOf("us", "gb", "au", "ca")))

        // Verify Yahoo & DuckDuckGo general planners emit zero site operators when blacklist is empty,
        // and pin observed high-frequency blocked domains across chunks when blacklist is large!
        val (yahooEmpty, _) = BingVideoSearchProvider.buildYahooGeneralSpecs("tiger", emptySet(), batchIndex = 0, slotsPerBatch = 2)
        assertTrue(yahooEmpty.all { !it.query.contains("site:") })
        val (ddgEmpty, _) = BingVideoSearchProvider.buildDuckDuckGoGeneralSpecs("tiger", emptySet(), batchIndex = 0, slotsPerBatch = 2)
        assertTrue(ddgEmpty.all { !it.query.contains("site:") })

        val largeBlocked = (1..25).mapTo(LinkedHashSet()) { "blocked$it.example" }.apply { add("youtube.com") }
        val (yahooInitialProbe, _) = BingVideoSearchProvider.buildYahooGeneralSpecs(
            rawQuery = "罗智",
            blocked = largeBlocked,
            batchIndex = 0,
            slotsPerBatch = 3,
            prioritizedBlocked = emptyList(),
        )
        assertEquals(3, yahooInitialProbe.size)
        // Batch 0 without prior observations includes 1 plain probe to observe un-suppressed blocked frequencies
        assertFalse(yahooInitialProbe[0].query.contains("-site:"))
        assertTrue(yahooInitialProbe[1].query.contains("-site:"))

        val (yahooPinned, _) = BingVideoSearchProvider.buildYahooGeneralSpecs(
            rawQuery = "tiger",
            blocked = largeBlocked,
            batchIndex = 0,
            slotsPerBatch = 3,
            prioritizedBlocked = listOf("youtube.com"),
        )
        assertEquals(3, yahooPinned.size)
        assertTrue(yahooPinned.all { it.query.contains("-site:youtube.com") })
        assertTrue(yahooPinned.all { Regex("(?<!-)site:").find(it.query) == null })

        val (yahooBatch2Han, _) = BingVideoSearchProvider.buildYahooGeneralSpecs(
            rawQuery = "罗智",
            blocked = largeBlocked,
            batchIndex = 1,
            slotsPerBatch = 3,
            prioritizedBlocked = listOf("youtube.com", "blocked20.example", "blocked21.example"),
        )
        assertEquals(3, yahooBatch2Han.size)
        assertTrue(yahooBatch2Han.all { it.query.contains("-site:youtube.com") && it.query.contains("-site:blocked20.example") })

        // Verify supplemental Bing negative-chunk specs emit nothing when blacklist is empty,
        // preserve exact subdomain rules, never emit positive site:, and never assign zh-Hans setlang!
        val (bingNegEmpty, bingNegEmptyEx) = BingVideoSearchProvider.buildBingNegativeSpecs("火影", emptySet(), batchIndex = 0)
        assertTrue(bingNegEmpty.isEmpty())
        assertTrue(bingNegEmptyEx)

        val subdomainBlocked = linkedSetOf("bilibili.com", "news.qq.com", "v.qq.com", "haokan.baidu.com", "youtube.com")
        val (bingNegHan, _) = BingVideoSearchProvider.buildBingNegativeSpecs(
            rawQuery = "火影",
            blocked = subdomainBlocked,
            batchIndex = 0,
            slotsPerBatch = 2,
            prioritizedBlocked = listOf("v.qq.com", "bilibili.com"),
        )
        assertEquals(2, bingNegHan.size)
        assertTrue(bingNegHan.all { it.facetQuery.contains("-site:v.qq.com") && it.facetQuery.contains("-site:news.qq.com") })
        assertTrue(bingNegHan.none { it.facetQuery.contains("-site:qq.com ") || it.facetQuery.endsWith("-site:qq.com") })
        assertTrue(bingNegHan.none { it.facetQuery.contains("-site:baidu.com ") || it.facetQuery.endsWith("-site:baidu.com") })
        assertTrue(bingNegHan.all { Regex("(?<!-)site:").find(it.facetQuery) == null })
        assertTrue(bingNegHan.none { it.marketLang.equals("zh-Hans", ignoreCase = true) })
    }

    @Test fun parsesYahooAndDuckDuckGoConfirmedVideosWhileRejectingStaticArticlesAndBlacklistedHosts() {
        val blocked = setOf("youtube.com", "tiktok.com")
        val observed = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
        val yahooHtml = """
            <html><body><ul>
              <li class="tile first Sr" id="resitem-0">
                <a class="video-tile" data-referenceurl="https://www.youtube.com/watch?v=IgFBq4jEKjg" data-origurl="https://www.youtube.com/embed/IgFBq4jEKjg">
                  <img src="https://up.yimg.com/ib/th/id/OVP.1?pid=Api" alt="Blocked YouTube Tiger"/>
                  <p class="time">09:52</p>
                  <p class="tile-title">Blocked YouTube <b>Tiger</b></p>
                </a>
              </li>
              <li class="tile Sr" id="resitem-1">
                <a class="video-tile" data-referenceurl="https://www.mlb.com/video/red-sox-vs-tigers-highlights-x1407">
                  <img src="https://up.yimg.com/ib/th/id/OVP.2?pid=Api" alt="Red Sox vs. Tigers Highlights"/>
                  <p class="time">02:39</p>
                  <p class="tile-title">Red Sox vs. <b>Tigers</b> Highlights</p>
                </a>
              </li>
              <li class="tile Sr" id="resitem-2">
                <a class="video-tile" data-referenceurl="https://www.factretriever.com/tiger-facts">
                  <img src="https://up.yimg.com/ib/th/id/OVP.3?pid=Api" alt="Static Article Without Video"/>
                  <p class="tile-title">64 Magnificent <b>Tiger</b> Facts</p>
                </a>
              </li>
              <li class="tile Sr" id="resitem-3">
                <a class="video-tile" data-referenceurl="https://archive.org/details/playtime-with-daniel" data-origurl="https://archive.org/embed/playtime-with-daniel">
                  <img src="https://th.bing.com/th/id/OVP.4?pid=Api" alt="Daniel Tiger"/>
                  <p class="tile-title">Daniel <b>Tiger</b> Playtime</p>
                </a>
              </li>
            </ul></body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val yahooPage = YahooVideoResponseParser.parse(
            bytes = yahooHtml,
            baseUrl = "https://video.search.yahoo.com/search/video",
            blocked = blocked,
            excluded = emptySet(),
            observedBlockedCounts = observed,
            check = {},
        )
        assertEquals(2, yahooPage.results.size)
        assertEquals("https://www.mlb.com/video/red-sox-vs-tigers-highlights-x1407", yahooPage.results[0].pageUrl)
        assertEquals("Red Sox vs. Tigers Highlights", yahooPage.results[0].title)
        assertEquals(159_000L, yahooPage.results[0].durationMs)
        assertEquals("mlb.com", yahooPage.results[0].sourceName)
        assertEquals("https://archive.org/details/playtime-with-daniel", yahooPage.results[1].pageUrl)
        assertEquals("https://tse1.mm.bing.net/th/id/OVP.4?pid=Api", yahooPage.results[1].thumbnailUrl)
        assertEquals(1, observed["youtube.com"]?.get())

        val ddgHtml = """<html><head><script>vqd='4-187135819553942768672701887551401831279';</script></head></html>"""
            .toByteArray(Charsets.UTF_8)
        assertEquals("4-187135819553942768672701887551401831279", DuckDuckGoVideoResponseParser.extractVqdToken(ddgHtml))

        val ddgJson = """
            {
              "results": [
                {"content": "https://www.tiktok.com/@u/video/1", "title": "Blocked Tiger", "duration": "0:15"},
                {"content": "https://www.factretriever.com/tiger-facts", "title": "Static Tiger Page"},
                {
                  "content": "https://globalnews.ca/video/4060563/tiger-vs-bear",
                  "title": "Tiger vs bear caught on camera",
                  "duration": "2:49",
                  "images": {"medium": "https://tse1.mm.bing.net/th/id/OVP.gn1?pid=Api"},
                  "published": "2024-05-10T12:00:00Z"
                }
              ],
              "next": "v.js?q=tiger&s=60"
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val ddgPage = DuckDuckGoVideoResponseParser.parse(
            bytes = ddgJson,
            blocked = blocked,
            excluded = emptySet(),
            observedBlockedCounts = observed,
            check = {},
        )
        assertEquals(1, ddgPage.results.size)
        assertEquals("https://globalnews.ca/video/4060563/tiger-vs-bear", ddgPage.results[0].pageUrl)
        assertEquals(169_000L, ddgPage.results[0].durationMs)
        assertFalse(ddgPage.exhausted)
        assertEquals(1, observed["tiktok.com"]?.get())
    }
}
