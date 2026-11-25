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
}
