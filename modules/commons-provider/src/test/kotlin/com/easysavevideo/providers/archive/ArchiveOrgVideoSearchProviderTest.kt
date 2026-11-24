package com.easysavevideo.providers.archive

import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.core.model.OperationContext
import com.easysavevideo.core.model.ResourceBudget
import com.easysavevideo.discovery.DiscoveryCancellation
import com.easysavevideo.discovery.DiscoveryError
import com.easysavevideo.discovery.DiscoveryFailure
import com.easysavevideo.discovery.DiscoveryOperation
import com.easysavevideo.discovery.ProviderProgress
import com.easysavevideo.discovery.SearchFilters
import com.easysavevideo.discovery.SearchProfile
import com.easysavevideo.discovery.SearchRequest
import com.easysavevideo.discovery.SessionStamp
import com.easysavevideo.discovery.ValidationLevel
import com.easysavevideo.providers.ProviderHttpCall
import com.easysavevideo.providers.ProviderHttpRequest
import com.easysavevideo.providers.ProviderHttpResponse
import com.easysavevideo.providers.ProviderHttpTransport
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.atomic.AtomicBoolean

class ArchiveOrgVideoSearchProviderTest {
    private class MutableClock(var now: Long = 10_000L) : EpochClock {
        override fun nowMillis(): Long = now
    }

    private fun operation(deadline: Long = 30_000L, maxBytes: Long? = null): DiscoveryOperation {
        val cancellation = DiscoveryCancellation()
        return DiscoveryOperation(
            OperationContext("archive-test", deadline, cancellation, resourceBudget = ResourceBudget(1, maxBytes)),
            cancellation,
        )
    }

    private fun searchRequest(
        query: String = "nasa apollo",
        safeSearch: Boolean = true,
        cursor: String? = null,
        namespaces: Set<String> = emptySet(),
    ): SearchRequest = SearchRequest(
        stamp = SessionStamp("session", 1),
        profile = SearchProfile(
            profileId = "prof",
            query = query,
            filters = SearchFilters(sourceNamespaces = namespaces, safeSearch = safeSearch),
        ),
        progress = cursor?.let {
            ProviderProgress("prof", ArchiveOrgVideoSearchProvider.PROVIDER_ID, "q", ArchiveOrgVideoSearchProvider.VERSION, 1, it, null, false, null)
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

    @Test fun parsesArchiveDocsRuntimesSafeSearchAndPagination() {
        val clock = MutableClock()
        val json = """
            {
              "responseHeader": { "status": 0 },
              "response": {
                "numFound": 45,
                "start": 0,
                "docs": [
                  {
                    "identifier": "Apollo11Launch",
                    "title": "Apollo 11 <i>Launch</i>",
                    "description": ["Part one", "Part two"],
                    "publicdate": "2010-07-20T12:00:00Z",
                    "runtime": "01:02:03"
                  },
                  {
                    "identifier": "ShortFilm_02",
                    "title": ["Minutes Seconds"],
                    "description": "Numeric seconds",
                    "publicdate": "2022-01-15",
                    "runtime": "09:56"
                  },
                  {
                    "identifier": "SecondsOnly_03",
                    "title": "Seconds Float",
                    "runtime": ["125.5"]
                  },
                  {
                    "identifier": "../evil-traversal",
                    "title": "Should Be Skipped"
                  }
                ]
              }
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val (transport, requests) = scriptedTransport(
            { req ->
                ProviderHttpResponse(200, req.url, mapOf("Content-Type" to listOf("application/json; charset=utf-8")), ByteArrayInputStream(json))
            },
            { req ->
                ProviderHttpResponse(
                    200,
                    req.url,
                    mapOf("Content-Type" to listOf("application/json")),
                    ByteArrayInputStream("""{"response":{"numFound":21,"start":20,"docs":[{"identifier":"LastPageItem","title":"Last","runtime":42}]}}""".toByteArray()),
                )
            },
        )
        val provider = ArchiveOrgVideoSearchProvider(clock = clock, transportOverride = transport)
        val first = provider.search(searchRequest(safeSearch = true), operation())
        val firstQuery = URLDecoder.decode(requests[0].url.rawQuery, "UTF-8")
        assertEquals("archive.org", requests[0].url.host)
        assertEquals("/advancedsearch.php", requests[0].url.rawPath)
        assertTrue(firstQuery.contains("q=(nasa apollo) AND mediatype:movies AND -subject:(adult OR nsfw)"))
        assertTrue(firstQuery.contains("output=json"))
        assertTrue(firstQuery.contains("rows=20"))
        assertTrue(firstQuery.contains("page=1"))
        assertTrue(firstQuery.contains("fl[]=identifier"))
        assertTrue(firstQuery.contains("fl[]=runtime"))
        assertFalse(first.exhausted)
        assertEquals("2", first.nextCursor)
        assertEquals(3, first.results.size)

        val d0 = first.results[0]
        assertEquals("https://archive.org/details/Apollo11Launch", d0.pageUrl)
        assertEquals("https://archive.org/services/img/Apollo11Launch", d0.thumbnailUrl)
        assertTrue(d0.videoConfirmed)
        assertEquals("Apollo 11 Launch", d0.title)
        assertEquals("Internet Archive", d0.sourceName)
        assertEquals("archive-org", d0.sourceNamespace)
        assertEquals("Apollo11Launch", d0.sourceVideoId)
        assertEquals((3600L + 120L + 3L) * 1000L, d0.durationMs)
        assertEquals("Part one Part two", d0.description)
        assertNotNull(d0.publishedAtEpochMillis)
        assertEquals(ValidationLevel.STATIC_METADATA, d0.validationLevel)
        assertEquals(90, d0.validationConfidence)

        assertEquals((9L * 60L + 56L) * 1000L, first.results[1].durationMs)
        assertEquals(125_500L, first.results[2].durationMs)

        val second = provider.search(searchRequest(safeSearch = false, cursor = first.nextCursor), operation())
        val secondQuery = URLDecoder.decode(requests[1].url.rawQuery, "UTF-8")
        assertTrue(secondQuery.contains("page=2"))
        assertFalse(secondQuery.contains("-subject:(adult OR nsfw)"))
        assertTrue(second.exhausted)
        assertNull(second.nextCursor)
        assertEquals(42_000L, second.results.single().durationMs)
    }

    @Test fun rejectsRedirectsPublicDnsFailuresCooldownAndOversizedBodies() {
        val clock = MutableClock(5_000L)
        val privateDnsClient = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByAddress(byteArrayOf(10, 0, 0, 1)))
            })
            .build()
        assertEquals(
            DiscoveryError.PROVIDER_FAILURE,
            assertThrows(DiscoveryFailure::class.java) {
                ArchiveOrgVideoSearchProvider(client = privateDnsClient, clock = clock)
                    .search(searchRequest(), operation())
            }.code,
        )

        val (redirectTransport, _) = scriptedTransport({ req ->
            ProviderHttpResponse(302, URI("https://other.example.org/"), emptyMap(), ByteArrayInputStream(byteArrayOf()))
        })
        assertEquals(
            DiscoveryError.PROVIDER_FAILURE,
            assertThrows(DiscoveryFailure::class.java) {
                ArchiveOrgVideoSearchProvider(clock = clock, transportOverride = redirectTransport)
                    .search(searchRequest(), operation())
            }.code,
        )

        val (rateTransport, rateRequests) = scriptedTransport({ req ->
            ProviderHttpResponse(503, req.url, mapOf("Retry-After" to listOf("10")), ByteArrayInputStream(byteArrayOf()))
        })
        val rateProvider = ArchiveOrgVideoSearchProvider(clock = clock, transportOverride = rateTransport)
        val rateError = assertThrows(DiscoveryFailure::class.java) {
            rateProvider.search(searchRequest(), operation())
        }
        assertEquals(DiscoveryError.RATE_LIMITED, rateError.code)
        assertEquals(15_000L, rateError.retryAtEpochMillis)
        assertEquals(
            DiscoveryError.RATE_LIMITED,
            assertThrows(DiscoveryFailure::class.java) {
                rateProvider.search(searchRequest(), operation())
            }.code,
        )
        assertEquals(1, rateRequests.size)

        val bodyClosed = AtomicBoolean(false)
        val (oversizeTransport, _) = scriptedTransport({ req ->
            val stream = object : ByteArrayInputStream(ByteArray(1024)) {
                override fun close() { bodyClosed.set(true); super.close() }
            }
            ProviderHttpResponse(
                200,
                req.url,
                mapOf("Content-Type" to listOf("application/json"), "Content-Length" to listOf("1024")),
                stream,
            )
        })
        assertEquals(
            DiscoveryError.RESPONSE_TOO_LARGE,
            assertThrows(DiscoveryFailure::class.java) {
                ArchiveOrgVideoSearchProvider(clock = clock, transportOverride = oversizeTransport)
                    .search(searchRequest(), operation(maxBytes = 512))
            }.code,
        )
        assertTrue(bodyClosed.get())
    }

    @Test fun invalidCursorDeadlineAndMalformedJsonFailClosed() {
        val clock = MutableClock(10_000L)
        val (transport, requests) = scriptedTransport({ req ->
            ProviderHttpResponse(
                200,
                req.url,
                mapOf("Content-Type" to listOf("application/json")),
                ByteArrayInputStream("""{"response":{"docs":[{"identifier":"a","runtime":"invalid"}]}}""".toByteArray()),
            )
        })
        val provider = ArchiveOrgVideoSearchProvider(clock = clock, transportOverride = transport)
        assertEquals(
            DiscoveryError.INVALID_RESULT,
            assertThrows(DiscoveryFailure::class.java) {
                provider.search(searchRequest(cursor = "0"), operation())
            }.code,
        )
        assertEquals(
            DiscoveryError.DEADLINE_EXCEEDED,
            assertThrows(DiscoveryFailure::class.java) {
                provider.search(searchRequest(), operation(deadline = 10_000L))
            }.code,
        )
        assertEquals(0, requests.size)

        val page = provider.search(searchRequest(), operation())
        assertNull(page.results.single().durationMs)
    }
}
