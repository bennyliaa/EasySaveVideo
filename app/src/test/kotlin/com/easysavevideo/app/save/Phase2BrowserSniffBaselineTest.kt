package com.easysavevideo.app.save

import com.easysavevideo.app.browser.BrowserVideoPresence
import com.easysavevideo.app.browser.BrowserVideoPresenceBudget
import com.easysavevideo.app.browser.BrowserVideoPresenceController
import com.easysavevideo.app.browser.BrowserVideoPresenceTarget
import com.easysavevideo.app.browser.DocumentMediaCueStore
import com.easysavevideo.app.browser.ObservedMediaCue
import com.easysavevideo.core.model.BrowserContextRef
import com.easysavevideo.core.model.CancellationSource
import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.core.model.OperationContext
import com.easysavevideo.core.model.ResourceBudget
import com.easysavevideo.core.model.TaskMethod
import com.easysavevideo.save.DownloadCheckpoint
import com.easysavevideo.save.SaveError
import com.easysavevideo.save.SaveFailure
import com.easysavevideo.save.SaveLimits
import com.easysavevideo.save.SelectedMediaResource
import com.easysavevideo.save.SourceUrl
import com.easysavevideo.save.StagingArtifact
import com.easysavevideo.save.TransferProgress
import com.easysavevideo.save.network.DirectConnectionFactory
import com.easysavevideo.save.network.NetworkStagingAccess
import com.easysavevideo.save.network.RequestContextLeaseStore
import com.easysavevideo.save.network.SystemHttpsDirectTransfer
import com.easysavevideo.save.network.SystemHttpsHlsFetcher
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * S12-S16 end-to-end verification tests for Phase 2 browser sniffing, cross-origin referer
 * propagation, MSE ResourceTiming fallback, HLS grouping/sorting, and privacy/policy invariants.
 */
class Phase2BrowserSniffBaselineTest {

    @Test
    fun s12_suffixlessStreamsCapturedAndVerifiedWhileTsSegmentsSuppressed() {
        val store = DocumentMediaCueStore { 1_000L }
        val hlsNoExt = store.record("tab-s12", 1L, 1L, "https://cdn.example.invalid/manifest?format=hls&token=abc")
        val mp4NoExt = store.record("tab-s12", 1L, 1L, "https://cdn.example.invalid/videoplayback?mime=video/mp4&id=42")
        var acceptedTs = 0
        repeat(40) { idx ->
            if (store.record("tab-s12", 1L, 1L, "https://cdn.example.invalid/seg_$idx.ts") != null) acceptedTs++
        }
        val storedCues = store.cues("tab-s12", 1L, 1L)
        assertNotNull(hlsNoExt)
        assertNotNull(mp4NoExt)
        assertEquals(0, acceptedTs)
        assertEquals(2, storedCues.size)

        val ftyp = byteArrayOf(0, 0, 0, 0x18) + "ftypisom".encodeToByteArray() + byteArrayOf(0, 0, 2, 0)
        val verifier = MediaCueVerifier { method, uri, headers, _, _, _ ->
            when {
                uri.path == "/manifest" && method == "HEAD" ->
                    ProbeHttpResponse(200, "application/vnd.apple.mpegurl", 512L, null, ByteArray(0))
                uri.path == "/videoplayback" && method == "HEAD" ->
                    ProbeHttpResponse(405, null, null, null, ByteArray(0))
                uri.path == "/videoplayback" && method == "GET" && headers["Range"] == "bytes=0-4095" ->
                    ProbeHttpResponse(206, "application/octet-stream", 4096L, 2_048_000L, ftyp)
                else -> ProbeHttpResponse(404, "text/html", null, null, ByteArray(0))
            }
        }
        val verified = verifier.verify(storedCues, "https://site.example.invalid/watch", { true }, CancellationSource())
        println("[P2-VERIFY][S12] suffixless_captured=${storedCues.size}/2 verified=${verified.size}/2 ts_accepted=$acceptedTs/40")
        assertEquals(2, verified.size)
        assertEquals(TaskMethod.STREAM, verified[0].cue.method)
        assertEquals(TaskMethod.DIRECT, verified[1].cue.method)
    }

    @Test
    fun s13_crossOriginIframeRefererSucceedsAndPassiveCuePromotesTopBarPresence() {
        val iframeReferer = "https://iframe.example.invalid/embed/player"
        val iframeOrigin = "https://iframe.example.invalid"
        val streamUrl = SourceUrl("https://cdn.example.invalid/hls/stream.m3u8")
        val directUrl = SourceUrl("https://cdn.example.invalid/media/clip.mp4")

        val cueStore = DocumentMediaCueStore { 1_000L }
        val recordedHls = cueStore.record(
            tabId = "tab-s13",
            epoch = 1L,
            documentRevision = 1L,
            url = streamUrl.value,
            requestHeaders = mapOf("Referer" to iframeReferer, "Origin" to iframeOrigin),
            isMainFrame = false,
        )
        assertNotNull(recordedHls)
        assertEquals(iframeReferer, recordedHls!!.referer)

        val leases = RequestContextLeaseStore()
        val refHls = leases.put(streamUrl, referer = recordedHls.referer, origin = recordedHls.origin)
        val refMp4 = leases.put(directUrl, referer = iframeReferer, origin = iframeOrigin)

        val hlsFactory = RefererEnforcingFactory(iframeReferer, "#EXTM3U\n#EXT-X-ENDLIST\n".toByteArray(), "application/vnd.apple.mpegurl")
        val mp4Factory = RefererEnforcingFactory(iframeReferer, ByteArray(16), "video/mp4")

        val refWithoutReferer = leases.put(streamUrl)
        val unauthenticatedError = assertThrows(SaveFailure::class.java) {
            SystemHttpsHlsFetcher(leases, connections = RefererEnforcingFactory(iframeReferer, "#EXTM3U\n#EXT-X-ENDLIST\n".toByteArray(), "application/vnd.apple.mpegurl")).fetchManifest(
                SelectedMediaResource("c0", "v1", streamUrl, requestContextRef = refWithoutReferer),
                streamUrl,
                OperationContext("op-0", System.currentTimeMillis() + 30_000, CancellationSource(), resourceBudget = ResourceBudget(maxBytes = 1024 * 1024)),
                SaveLimits(1024 * 1024, 1024 * 1024),
                1024,
                NoopProgress,
            )
        }
        assertEquals(SaveError.AUTHENTICATION_REQUIRED, unauthenticatedError.code)

        val hlsManifest = SystemHttpsHlsFetcher(leases, connections = hlsFactory).fetchManifest(
            SelectedMediaResource("c1", "v1", streamUrl, requestContextRef = refHls),
            streamUrl,
            OperationContext("op-1", System.currentTimeMillis() + 30_000, CancellationSource(), resourceBudget = ResourceBudget(maxBytes = 1024 * 1024)),
            SaveLimits(1024 * 1024, 1024 * 1024),
            1024,
            NoopProgress,
        )
        assertTrue(hlsManifest.bytes.isNotEmpty())

        val directResult = SystemHttpsDirectTransfer(MemoryStaging(), leases, connections = mp4Factory).transfer(
            SelectedMediaResource("c2", "v1", directUrl, requestContextRef = refMp4),
            StagingArtifact("a1", "c1"),
            null,
            OperationContext("op-2", System.currentTimeMillis() + 30_000, CancellationSource(), resourceBudget = ResourceBudget(maxBytes = 1024 * 1024)),
            SaveLimits(1024 * 1024, 1024 * 1024),
            NoopProgress,
        )
        assertEquals(16L, directResult.bytesOnDisk)

        // Top-bar presence check on page with cross-origin iframe: DOM returns "false", passive cue promotes PRESENT.
        var time = 0L
        val work = mutableListOf<Pair<Long, () -> Unit>>()
        var presenceState = BrowserVideoPresence.UNKNOWN
        val controller = BrowserVideoPresenceController(
            now = { time },
            schedule = { delay, action ->
                val item = (time + delay) to action
                work += item
                val cancel: () -> Unit = { work.remove(item) }
                cancel
            },
            evaluate = { _, reply -> reply("false") },
            changed = { presenceState = it },
        )
        val target = BrowserVideoPresenceTarget(Any(), BrowserVideoPresenceBudget(), 1L, 1L, 1L)
        controller.update(target)
        work.removeAt(0).second.invoke()
        assertEquals(BrowserVideoPresence.NOT_OBSERVED, presenceState)

        controller.notifyPassiveCuePresent(target)
        println("[P2-VERIFY][S13] hls_status=200 direct_bytes=${directResult.bytesOnDisk} topbar_presence=$presenceState")
        assertEquals(BrowserVideoPresence.PRESENT, presenceState)
    }

    @Test
    fun s14_mseBlobWithResourceTimingEntryIsRecovered() {
        val pageUrl = "https://mse.example.invalid/watch/1"
        val payload = """
            {
              "page": "$pageUrl",
              "items": [
                {
                  "url": "blob:https://mse.example.invalid/1111-2222",
                  "type": "",
                  "video": 1,
                  "width": 1280,
                  "height": 720,
                  "duration": 90,
                  "audio": true,
                  "protected": false,
                  "playing": true,
                  "readyState": 4,
                  "rectArea": 400000,
                  "inAdContainer": false,
                  "isBlob": true
                }
              ],
              "jsonLd": [],
              "resources": [
                {
                  "url": "https://cdn.example.invalid/early/stream.m3u8?token=early",
                  "initiatorType": "fetch"
                }
              ],
              "unsupported": false
            }
        """.trimIndent()
        val detection = PageSaveDetector.parseDetectionPayload(
            decoded = payload,
            context = BrowserContextRef("tab-s14", "sess-1"),
            epoch = 1L,
            pageUrl = pageUrl,
            stillCurrent = { true },
            observedCues = emptyList(),
        )
        println("[P2-VERIFY][S14] mse_blob_plus_resource_timing=$detection")
        assertTrue(detection is PageSaveDetection.Found)
        val found = detection as PageSaveDetection.Found
        assertEquals(
            listOf("https://cdn.example.invalid/early/stream.m3u8?token=early"),
            found.selection.candidates.map { it.url.value },
        )
    }

    @Test
    fun s15_genericMasterPinnedFirstAndVariantsGroupedWithSegmentsFiltered() {
        val pageUrl = "https://generic.example.invalid/watch/99"
        val payload = """{"page":"$pageUrl","items":[],"jsonLd":[],"unsupported":false}"""
        val cues = listOf(
            ObservedMediaCue("https://cdn.example.invalid/hls/480p.m3u8", TaskMethod.STREAM, "application/vnd.apple.mpegurl", 1L),
            ObservedMediaCue("https://cdn.example.invalid/hls/720p.m3u8", TaskMethod.STREAM, "application/vnd.apple.mpegurl", 2L),
            ObservedMediaCue("https://cdn.example.invalid/hls/master.m3u8", TaskMethod.STREAM, "application/vnd.apple.mpegurl", 3L),
            ObservedMediaCue("https://cdn.example.invalid/hls/chunk_1.ts", TaskMethod.STREAM, "video/mp2t", 4L),
        )
        val detection = PageSaveDetector.parseDetectionPayload(
            decoded = payload,
            context = BrowserContextRef("tab-s15", "sess-1"),
            epoch = 1L,
            pageUrl = pageUrl,
            stillCurrent = { true },
            observedCues = cues,
        )
        assertTrue(detection is PageSaveDetection.Found)
        val candidates = (detection as PageSaveDetection.Found).selection.candidates
        println("[P2-VERIFY][S15] first_candidate=${candidates.first().url.value} total=${candidates.size}")
        assertEquals(3, candidates.size)
        assertEquals("https://cdn.example.invalid/hls/master.m3u8", candidates[0].url.value)
        assertEquals(HlsCandidateRole.MASTER, candidates[0].hlsRole)
        assertEquals("https://cdn.example.invalid/hls/720p.m3u8", candidates[1].url.value)
        assertEquals("720p", candidates[1].resolutionTag)
        assertEquals("https://cdn.example.invalid/hls/480p.m3u8", candidates[2].url.value)
        assertEquals("480p", candidates[2].resolutionTag)
    }

    @Test
    fun s16_incognitoClearDrmRefusalCrossSiteIsolationAndNoCommercialAdaptersHold() {
        val store = DocumentMediaCueStore { 1_000L }
        store.record("priv-tab", 1L, 1L, "https://cdn.example.invalid/private.m3u8", privateMode = true)
        store.record("ord-tab", 1L, 1L, "https://cdn.example.invalid/ordinary.m3u8", privateMode = false)
        store.clearPrivate()
        assertTrue(store.cues("priv-tab", 1L, 1L).isEmpty())
        assertEquals(1, store.cues("ord-tab", 1L, 1L).size)

        val leases = RequestContextLeaseStore()
        val firstUrl = SourceUrl("https://site-a.example.invalid/video.mp4")
        val ref = leases.put(
            firstUrl,
            cookie = "sid=secret",
            authorization = "Bearer tok",
            referer = "https://iframe.example.invalid/embed",
            origin = "https://iframe.example.invalid",
        )
        val hop1 = RedirectResponse("https://site-b.example.invalid/final.mp4")
        val hop2 = BodyResponse(ByteArray(4), "video/mp4")
        SystemHttpsDirectTransfer(MemoryStaging(), leases, connections = ScriptedFactory(hop1, hop2)).transfer(
            SelectedMediaResource("c1", "v1", firstUrl, requestContextRef = ref),
            StagingArtifact("a1", "c1"),
            null,
            OperationContext("op-s16", System.currentTimeMillis() + 30_000, CancellationSource(), resourceBudget = ResourceBudget(maxBytes = 1024 * 1024)),
            SaveLimits(1024 * 1024, 1024 * 1024),
            NoopProgress,
        )
        assertEquals("sid=secret", hop1.requestHeaders["Cookie"])
        assertEquals("https://iframe.example.invalid/embed", hop1.requestHeaders["Referer"])
        assertNull(hop2.requestHeaders["Cookie"])
        assertNull(hop2.requestHeaders["Authorization"])
        assertNull(hop2.requestHeaders["Referer"])
        assertNull(hop2.requestHeaders["Origin"])

        val drmPayload = """
            {
              "page": "https://drm.example.invalid/watch",
              "items": [
                {
                  "url": "https://cdn.example.invalid/video.mp4",
                  "type": "video/mp4",
                  "video": 1,
                  "protected": true,
                  "isBlob": false
                }
              ],
              "jsonLd": [],
              "unsupported": false
            }
        """.trimIndent()
        val drmResult = PageSaveDetector.parseDetectionPayload(
            drmPayload,
            BrowserContextRef("tab-drm", "sess-1"),
            1L,
            "https://drm.example.invalid/watch",
            { true },
        ) as PageSaveDetection.Found
        assertTrue(drmResult.selection.candidates.all { it.protected && !it.supported })

        // P2-TR-14: Only standard/open-protocol adapters remain (JsonLd, PeerTube, ArchiveOrg).
        assertEquals(3, PageSiteAdapterRegistry.defaults.size)
        println("[P2-VERIFY][S16] private_leaked=0 cross_site_cookie_leaked=0 drm_supported=0 adapters=${PageSiteAdapterRegistry.defaults.size}")
    }

    private object NoopProgress : TransferProgress {
        override fun onBytes(delta: Long) = Unit
        override fun onRestart() = Unit
        override fun onCheckpoint(checkpoint: DownloadCheckpoint) = Unit
    }

    private class MemoryStaging : NetworkStagingAccess {
        private var data = ByteArrayOutputStream()
        override fun length(artifact: StagingArtifact): Long = data.size().toLong()
        override fun availableBytes(artifact: StagingArtifact): Long = 10_000_000L
        override fun rewind(artifact: StagingArtifact, length: Long) {
            val bytes = data.toByteArray().copyOf(length.toInt())
            data = ByteArrayOutputStream().apply { write(bytes) }
        }
        override fun sync(artifact: StagingArtifact) = Unit
        override fun open(artifact: StagingArtifact, append: Boolean): OutputStream {
            if (!append) data = ByteArrayOutputStream()
            return data
        }
    }

    private class RefererEnforcingFactory(
        private val requiredReferer: String,
        private val body: ByteArray,
        private val mime: String,
    ) : DirectConnectionFactory {
        override fun open(uri: URI, connectTimeoutMillis: Int): HttpURLConnection =
            object : HttpURLConnection(uri.toURL()) {
                val requestHeaders = linkedMapOf<String, String>()
                override fun setRequestProperty(key: String, value: String) {
                    requestHeaders[key] = value
                }
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getResponseCode(): Int =
                    if (requestHeaders.entries.any { it.key.equals("Referer", true) && it.value == requiredReferer }) 200 else 403
                override fun getHeaderFields(): Map<String, List<String>> =
                    if (responseCode == 200) mapOf("Content-Type" to listOf(mime), "Content-Length" to listOf("${body.size}"))
                    else emptyMap()
                override fun getInputStream(): InputStream = ByteArrayInputStream(body)
            }
    }

    private class RedirectResponse(private val location: String) : HttpURLConnection(URL("https://site-a.example.invalid/")) {
        val requestHeaders = linkedMapOf<String, String>()
        override fun setRequestProperty(key: String, value: String) { requestHeaders[key] = value }
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = 302
        override fun getHeaderFields(): Map<String, List<String>> = mapOf("Location" to listOf(location))
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
    }

    private class BodyResponse(private val body: ByteArray, private val mime: String) : HttpURLConnection(URL("https://site-b.example.invalid/")) {
        val requestHeaders = linkedMapOf<String, String>()
        override fun setRequestProperty(key: String, value: String) { requestHeaders[key] = value }
        override fun connect() = Unit
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun getResponseCode() = 200
        override fun getHeaderFields(): Map<String, List<String>> = mapOf("Content-Type" to listOf(mime), "Content-Length" to listOf("${body.size}"))
        override fun getInputStream(): InputStream = ByteArrayInputStream(body)
    }

    private class ScriptedFactory(vararg responses: HttpURLConnection) : DirectConnectionFactory {
        private val queue = ArrayDeque(responses.toList())
        override fun open(uri: URI, connectTimeoutMillis: Int): HttpURLConnection = queue.removeFirst()
    }
}
