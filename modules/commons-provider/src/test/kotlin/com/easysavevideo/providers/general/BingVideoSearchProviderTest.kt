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
import java.net.URI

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
        // SafeSearch=false retains the item with IsAdultThumb=true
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

    @Test fun blacklistPreservesNextCursorAndSogouJsonParserDecodesBase32TargetUrls() {
        // All 5 valid items on sampleVrhmHtml are blacklisted -> results=0, but nextCursor="p:26" stays alive!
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
        assertEquals("679277657368645038", sgItem.sourceVideoId)
    }

    @Test fun multiSourceParsersAndHostInterleavingSurviveExtendedBlacklist() {
        val extendedBlacklist = setOf(
            "commons.wikimedia.org", "bilibili.com", "x.com", "vimeo.com", "dailymotion.com",
            "youtube.com", "douyin.com", "tiktok.com", "iqiyi.com", "news.qq.com",
            "tv.sohu.com", "v.qq.com", "newsa.html5.qq.com",
        )

        val huyaJson = """
            {"response":{"122":{"docs":[
              {"vid":1134638546,"title":"小海透露叮当杯半决赛","user_nickname":"绝地刚枪王","cover":"https://v-huya-img2.msstatic.com/screenshot/99.jpg"},
              {"vid":1134638547,"title":"叮当集锦第二期","user_nickname":"阿泽","cover":"https://v-huya-img2.msstatic.com/screenshot/100.jpg"}
            ]}}}
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val huyaPage = HuyaVideoResponseParser.parse(huyaJson, extendedBlacklist) {}
        assertEquals(2, huyaPage.results.size)
        assertEquals("https://v.huya.com/play/1134638546.html", huyaPage.results[0].pageUrl)
        assertEquals("v.huya.com", huyaPage.results[0].sourceName)

        val acfunJson = """
            {"result":0,"videoList":[
              {"contentId":37044500,"title":"叮叮当当舞","playDuration":"01:13","coverUrl":"https://tx-free-imgs.acfun.cn/newUpload/cover1.jpeg","userName":"香菜猫饼"},
              {"contentId":37095200,"title":"小叮当经典片段","playDuration":"01:12","coverUrl":"https://tx-free-imgs.acfun.cn/newUpload/cover2.jpeg","userName":"经典动画"}
            ]}
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val acfunPage = AcFunVideoResponseParser.parse(acfunJson, extendedBlacklist) {}
        assertEquals(2, acfunPage.results.size)
        assertEquals("https://www.acfun.cn/v/ac37044500", acfunPage.results[0].pageUrl)
        assertEquals(73_000L, acfunPage.results[0].durationMs)
        assertEquals("acfun.cn", acfunPage.results[0].sourceName)

        val baiduHtml = """
            <html><body>
              <a href="https://m.baidu.com/tc?extra=%7B%22log_loc%22%3A%22https%253A%252F%252Fhaokan.baidu.com%252Fv%253Fvid%253D8092%22%2C%22loc%22%3A%22https%253A%252F%252Fhaokan.baidu.com%252Fv%253Fvid%253D8092%22%7D" data-loc="https://haokan.baidu.com/v?vid=8092">
                <img class="c-img-img" src="https://t15.baidu.com/it/u=1,2&amp;fm=225"/>
                <span class="video-left-text">02:05</span>
                <span class="c-text-line-text">叮当猫怀旧金曲</span>
                <span class="author-name__30Xnz">音悦台</span>
              </a>
              <a href="https://m.baidu.com/tc?extra=%7B%22log_loc%22%3A%22https%253A%252F%252Fv.youku.com%252Fv_show%252Fid_XNjUx.html%22%2C%22loc%22%3A%22http%253A%252F%252Fv.youku.com%252Fv_show%252Fid_XNjUx.html%22%7D" data-loc="http://v.youku.com/v_show/id_XNjUx.html">
                <img class="c-img-img" src="https://t14.baidu.com/it/u=3,4&amp;fm=225"/>
                <span class="video-left-text">01:45</span>
                <span class="c-text-line-text">《小叮当》双胞胎相认</span>
                <span class="author-name__30Xnz">优酷视频官方</span>
              </a>
              <a data-loc="https://www.bilibili.com/video/BV1blocked">
                <span class="c-text-line-text">应被黑名单过滤</span>
              </a>
            </body></html>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val baiduPage = BaiduMobileVideoResponseParser.parse(baiduHtml, "https://m.baidu.com/sf/vsearch", extendedBlacklist) {}
        assertEquals(2, baiduPage.results.size)
        assertEquals("haokan.baidu.com", baiduPage.results[0].sourceName)
        assertEquals("v.youku.com", baiduPage.results[1].sourceName)
        assertEquals(105_000L, baiduPage.results[1].durationMs)

        val interleaved = BingVideoSearchProvider.interleaveByHost(
            huyaPage.results + acfunPage.results + baiduPage.results,
            maxItems = 10,
        )
        assertEquals(6, interleaved.size)
        // First 4 cards represent 4 distinct hosts so blacklisting 1 domain never wipes the screen!
        assertEquals(
            setOf("v.huya.com", "acfun.cn", "haokan.baidu.com", "v.youku.com"),
            interleaved.take(4).mapNotNull { it.sourceName }.toSet(),
        )
    }
}
