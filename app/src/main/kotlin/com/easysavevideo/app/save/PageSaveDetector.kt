package com.easysavevideo.app.save

import android.os.Handler
import android.os.Looper
import com.easysavevideo.app.browser.CueConfidence
import com.easysavevideo.app.browser.DocumentMediaCueStore
import com.easysavevideo.app.browser.ObservedMediaCue
import com.easysavevideo.core.model.BrowserContextRef
import com.easysavevideo.core.model.TaskMethod
import com.easysavevideo.save.SourceUrl
import java.util.Locale
import java.util.UUID

/** Short-lived, private functional values, never diagnostic payloads. */
data class PageSaveCandidate(
    val id: String,
    val url: SourceUrl,
    val displayIndices: PageSaveCandidateIndices,
    val width: Int?,
    val height: Int?,
    val durationMillis: Long?,
    val expectedAudio: Boolean,
    val protected: Boolean,
    val supported: Boolean,
    val method: TaskMethod = TaskMethod.DIRECT,
    val hlsRole: HlsCandidateRole? = null,
    val resolutionTag: String? = null,
    val bandwidthKbpsHint: Int? = null,
    val contentLengthBytes: Long? = null,
    val referer: String? = null,
    val origin: String? = null,
    val title: String? = null,
) {
    override fun toString() = "PageSaveCandidate([redacted])"
}

class PageSaveSelection(
    val context: BrowserContextRef,
    val epoch: Long,
    val pageUrl: String,
    val candidates: List<PageSaveCandidate>,
    val expiresAtMillis: Long,
    private val stillCurrent: () -> Boolean,
) {
    internal var evaluationLease: DebugSaveEvaluationOwner.EvaluationPageLease? = null
    internal var suspectCues: List<ObservedMediaCue> = emptyList()
    internal var decodedPayload: String? = null
    internal var pageTitle: String? = null
    fun isCurrent() = System.currentTimeMillis() < expiresAtMillis && stillCurrent()
    override fun toString() = "PageSaveSelection([redacted])"
}

    sealed interface PageSaveDetection {
    data class Found(val selection: PageSaveSelection) : PageSaveDetection
    data class Unavailable(val reason: Reason) : PageSaveDetection {
        internal var suspectCues: List<ObservedMediaCue> = emptyList()
        internal var decodedPayload: String? = null
    }
    enum class Reason { STALE_PAGE, NO_MEDIA, UNSUPPORTED, JAVASCRIPT_DISABLED, TIMED_OUT, INVALID_RESPONSE }
}

interface PageSaveInspectionSource {
    val javaScriptEnabled: Boolean
    fun currentUrl(): String?
    fun evaluateSaveScript(callback: (String?) -> Unit)
}

/** No bridges, observers, timers in the page, or network IO. Runs only on explicit user Save click. */
class PageSaveDetector(
    private val siteAdapters: List<PageSiteAdapter> = PageSiteAdapterRegistry.defaults,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var generation = 0L
    private var pendingTimeout: Runnable? = null

    fun cancel() {
        check(Looper.myLooper() == Looper.getMainLooper())
        generation++; pendingTimeout?.let(handler::removeCallbacks); pendingTimeout = null
    }

    /** Binary/source compatibility overload delegating with empty observed cues. */
    fun inspectFromUserClick(
        source: PageSaveInspectionSource,
        context: BrowserContextRef,
        epoch: Long,
        pageUrl: String,
        stillCurrent: () -> Boolean,
        callback: (PageSaveDetection) -> Unit,
    ) = inspectFromUserClick(source, context, epoch, pageUrl, stillCurrent, emptyList(), callback)

    /** Called only by the native Save button. The caller fences tab/session/epoch/View identity. */
    fun inspectFromUserClick(
        source: PageSaveInspectionSource,
        context: BrowserContextRef,
        epoch: Long,
        pageUrl: String,
        stillCurrent: () -> Boolean,
        observedCues: List<ObservedMediaCue> = emptyList(),
        callback: (PageSaveDetection) -> Unit,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        cancel()
        if (!source.javaScriptEnabled) {
            callback(PageSaveDetection.Unavailable(PageSaveDetection.Reason.JAVASCRIPT_DISABLED)); return
        }
        if (!stillCurrent() || source.currentUrl() != pageUrl) {
            callback(PageSaveDetection.Unavailable(PageSaveDetection.Reason.STALE_PAGE)); return
        }
        val token = generation
        var delivered = false
        fun deliver(result: PageSaveDetection) {
            if (token != generation || delivered) return
            delivered = true; pendingTimeout?.let(handler::removeCallbacks); pendingTimeout = null
            callback(result)
        }
        pendingTimeout = Runnable { deliver(PageSaveDetection.Unavailable(PageSaveDetection.Reason.TIMED_OUT)) }.also {
            handler.postDelayed(it, 5_000)
        }
        try {
            source.evaluateSaveScript { response ->
                if (token != generation || delivered) return@evaluateSaveScript
                if (!stillCurrent() || source.currentUrl() != pageUrl) {
                    deliver(PageSaveDetection.Unavailable(PageSaveDetection.Reason.STALE_PAGE)); return@evaluateSaveScript
                }
                deliver(
                    parseRawOrEncodedResponse(
                        response = response,
                        context = context,
                        epoch = epoch,
                        pageUrl = pageUrl,
                        stillCurrent = stillCurrent,
                        observedCues = observedCues,
                        adapters = siteAdapters,
                    ),
                )
            }
        } catch (_: RuntimeException) {
            deliver(PageSaveDetection.Unavailable(PageSaveDetection.Reason.INVALID_RESPONSE))
        }
    }

    internal data class CandidateEntry(
        val candidate: PageSaveCandidate,
        val playing: Boolean,
        val readyState: Int,
        val rectArea: Long,
        val inAdContainer: Boolean,
        val priorityBoost: Int,
        val order: Int,
    )

    companion object {
        internal fun parseRawOrEncodedResponse(
            response: String?,
            context: BrowserContextRef,
            epoch: Long,
            pageUrl: String,
            stillCurrent: () -> Boolean,
            observedCues: List<ObservedMediaCue> = emptyList(),
            adapters: List<PageSiteAdapter> = PageSiteAdapterRegistry.defaults,
        ): PageSaveDetection = try {
            if (response == null || response.length > 256 * 1024) throw IllegalArgumentException()
            val trimmed = response.trimStart()
            if (trimmed.startsWith("{")) {
                if (trimmed.length > 192 * 1024) throw IllegalArgumentException()
                parseDetectionPayload(trimmed, context, epoch, pageUrl, stillCurrent, observedCues, adapters)
            } else {
                parseEvaluateJavascriptResponse(response, context, epoch, pageUrl, stillCurrent, observedCues, adapters)
            }
        } catch (_: Exception) {
            PageSaveDetection.Unavailable(PageSaveDetection.Reason.INVALID_RESPONSE)
        }

        internal fun parseEvaluateJavascriptResponse(
            response: String?,
            context: BrowserContextRef,
            epoch: Long,
            pageUrl: String,
            stillCurrent: () -> Boolean,
            observedCues: List<ObservedMediaCue> = emptyList(),
            adapters: List<PageSiteAdapter> = PageSiteAdapterRegistry.defaults,
        ): PageSaveDetection = try {
            if (response == null || response.length > 256 * 1024) throw IllegalArgumentException()
            val decoded = PageJsonParser.parseStringLiteral(response) ?: throw IllegalArgumentException()
            if (decoded.length > 192 * 1024) throw IllegalArgumentException()
            parseDetectionPayload(decoded, context, epoch, pageUrl, stillCurrent, observedCues, adapters)
        } catch (_: Exception) {
            PageSaveDetection.Unavailable(PageSaveDetection.Reason.INVALID_RESPONSE)
        }

        internal fun mergeVerifiedCues(
            decodedPayload: String,
            context: BrowserContextRef,
            epoch: Long,
            pageUrl: String,
            stillCurrent: () -> Boolean,
            observedCues: List<ObservedMediaCue>,
            verifiedCues: List<VerifiedMediaCue>,
            adapters: List<PageSiteAdapter> = PageSiteAdapterRegistry.defaults,
        ): PageSaveDetection {
            val lengths = verifiedCues.associate { it.cue.url.substringBefore('#') to it.contentLengthBytes }
            return parseDetectionPayload(
                decoded = decodedPayload,
                context = context,
                epoch = epoch,
                pageUrl = pageUrl,
                stillCurrent = stillCurrent,
                observedCues = observedCues + verifiedCues.map { it.cue },
                adapters = adapters,
                collectSuspects = false,
                contentLengthsByUrl = lengths,
            )
        }

        internal fun parseDetectionPayload(
            decoded: String,
            context: BrowserContextRef,
            epoch: Long,
            pageUrl: String,
            stillCurrent: () -> Boolean,
            observedCues: List<ObservedMediaCue> = emptyList(),
            adapters: List<PageSiteAdapter> = PageSiteAdapterRegistry.defaults,
        ): PageSaveDetection = parseDetectionPayload(
            decoded = decoded,
            context = context,
            epoch = epoch,
            pageUrl = pageUrl,
            stillCurrent = stillCurrent,
            observedCues = observedCues,
            adapters = adapters,
            collectSuspects = true,
            contentLengthsByUrl = emptyMap(),
        )

        private fun parseDetectionPayload(
            decoded: String,
            context: BrowserContextRef,
            epoch: Long,
            pageUrl: String,
            stillCurrent: () -> Boolean,
            observedCues: List<ObservedMediaCue>,
            adapters: List<PageSiteAdapter>,
            collectSuspects: Boolean,
            contentLengthsByUrl: Map<String, Long?>,
        ): PageSaveDetection = try {
            if (decoded.length > 192 * 1024) throw IllegalArgumentException()
            val root = PageJsonParser.parseObject(decoded)
            if (root.optString("page") != pageUrl) throw IllegalArgumentException()
            val array = root.getJSONArray("items")
            if (array.length() > 32) throw IllegalArgumentException()

            val payloadPageTitle = SaveTitleSanitizer.sanitizeDisplayTitle(root.optString("pageTitle"))
            val entries = ArrayList<CandidateEntry>()
            val seen = HashMap<String, Int>()
            val domSnapshots = ArrayList<PageDomVideoSnapshot>(array.length())
            var sawUnsupported = root.optBoolean("unsupported")

            repeat(array.length()) { i ->
                val item = array.getJSONObject(i)
                val raw = item.optString("url")
                if (raw.length !in 1..8192) return@repeat

                val width = item.optInt("width").takeIf { it in 1..8192 }
                val height = item.optInt("height").takeIf { it in 1..8192 }
                val seconds = item.optDouble("duration", Double.NaN)
                val duration = (seconds * 1000).takeIf { it.isFinite() && it > 0 && it <= Long.MAX_VALUE.toDouble() }?.toLong()
                val mime = item.optString("type").lowercase(Locale.ROOT).substringBefore(';').trim()
                val audio = item.optBoolean("audio")
                val isProtected = item.optBoolean("protected")
                val playing = item.optBoolean("playing")
                val readyState = item.optInt("readyState", 0).coerceIn(0, 4)
                val rectArea = item.optLong("rectArea", 0L).coerceAtLeast(0L)
                val inAdContainer = item.optBoolean("inAdContainer")
                val isBlob = item.optBoolean("isBlob") || raw.startsWith("blob:", ignoreCase = true)
                val domTitle = SaveTitleSanitizer.sanitizeDisplayTitle(item.optString("title"))
                val videoNum = item.optInt("video", i + 1)
                val indices = pageSaveCandidateIndices(item.optInt("video", i + 1), i)

                domSnapshots.add(
                    PageDomVideoSnapshot(
                        url = raw,
                        type = mime,
                        videoIndex = videoNum.coerceIn(1, 32),
                        width = width,
                        height = height,
                        durationMillis = duration,
                        expectedAudio = audio,
                        protected = isProtected,
                        playing = playing,
                        readyState = readyState,
                        rectArea = rectArea,
                        inAdContainer = inAdContainer,
                        isBlob = isBlob,
                        title = domTitle,
                    ),
                )

                if (isBlob) {
                    sawUnsupported = true
                    return@repeat
                }

                val cleanUrl = raw.substringBefore('#')
                if (DocumentMediaCueStore.isPublicHttpsUrl(cleanUrl) == null) {
                    sawUnsupported = true
                    return@repeat
                }
                val source = SourceUrl(cleanUrl)
                val format = classifyMediaFormat(cleanUrl, mime, allowBlankExtension = true)
                val hls = format == MediaFormatKind.HLS_STREAM
                val mp4 = format == MediaFormatKind.DIRECT_MP4
                val supported = (mp4 || hls) && !isProtected

                val existingIdx = seen[source.value]
                if (existingIdx != null) {
                    val existing = entries[existingIdx]
                    val mergedMethod = if (hls && !existing.candidate.protected) TaskMethod.STREAM else existing.candidate.method
                    val mergedSupported = existing.candidate.supported || (hls && !existing.candidate.protected)
                    entries[existingIdx] = existing.copy(
                        candidate = existing.candidate.copy(
                            width = existing.candidate.width ?: width,
                            height = existing.candidate.height ?: height,
                            durationMillis = existing.candidate.durationMillis ?: duration,
                            expectedAudio = existing.candidate.expectedAudio || audio,
                            supported = mergedSupported && !existing.candidate.protected,
                            method = mergedMethod,
                            title = existing.candidate.title ?: domTitle,
                        ),
                        playing = existing.playing || playing,
                        readyState = maxOf(existing.readyState, readyState),
                        rectArea = maxOf(existing.rectArea, rectArea),
                        inAdContainer = existing.inAdContainer && inAdContainer,
                    )
                    return@repeat
                }

                seen[source.value] = entries.size
                entries.add(
                    CandidateEntry(
                        candidate = PageSaveCandidate(
                            id = UUID.randomUUID().toString(),
                            url = source,
                            displayIndices = indices,
                            width = width,
                            height = height,
                            durationMillis = duration,
                            expectedAudio = audio,
                            protected = isProtected,
                            supported = supported,
                            method = if (hls) TaskMethod.STREAM else TaskMethod.DIRECT,
                            title = domTitle,
                        ),
                        playing = playing,
                        readyState = readyState,
                        rectArea = rectArea,
                        inAdContainer = inAdContainer,
                        priorityBoost = 0,
                        order = entries.size,
                    ),
                )
            }

            val jsonLdArray = root.optJSONArray("jsonLd")
            val jsonLdItems = if (jsonLdArray != null) {
                val count = jsonLdArray.length().coerceAtMost(16)
                List(count) { idx ->
                    val obj = jsonLdArray.getJSONObject(idx)
                    PageJsonLdVideoItem(
                        contentUrl = obj.optString("contentUrl").takeIf { it.isNotBlank() },
                        embedUrl = obj.optString("embedUrl").takeIf { it.isNotBlank() },
                        encodingFormat = obj.optString("encodingFormat").takeIf { it.isNotBlank() },
                        durationMillis = parseIsoOrNumericDurationMillis(obj.optString("duration")),
                        width = obj.optInt("width").takeIf { it in 1..8192 },
                        height = obj.optInt("height").takeIf { it in 1..8192 },
                        name = SaveTitleSanitizer.sanitizeDisplayTitle(obj.optString("name")),
                    )
                }
            } else emptyList()

            val resolvedPageTitle = jsonLdItems.firstNotNullOfOrNull { it.name }
                ?: payloadPageTitle
                ?: domSnapshots.firstNotNullOfOrNull { it.title }
            val snapshot = PageDetectionSnapshot(pageUrl, domSnapshots, jsonLdItems, observedCues)
            val primaryBlob = domSnapshots
                .filter { it.isBlob }
                .maxWithOrNull(
                    compareBy<PageDomVideoSnapshot>(
                        { !it.inAdContainer },
                        { !it.protected },
                        { it.playing },
                        { !(it.rectArea in 1L until 400L) },
                        { it.rectArea },
                        { (it.width ?: 0).toLong() * (it.height ?: 0).toLong() },
                    ),
                )
            val primaryNonAd = snapshot.primaryNonAdVideo()
            val primaryProtected = snapshot.hasProtectedPrimaryVideo()
            var nextExtraSlot = array.length()
            val masterHintUrls = HashSet<String>()
            val suspectCandidates = LinkedHashMap<String, ObservedMediaCue>()

            fun allocateExtraIndices(videoNumber: Int): PageSaveCandidateIndices {
                val slot = nextExtraSlot.coerceIn(0, 31)
                nextExtraSlot++
                return pageSaveCandidateIndices(videoNumber, slot)
            }

            fun admitConfirmedCue(cue: ObservedMediaCue) {
                val cleanUrl = cue.url.substringBefore('#')
                if (DocumentMediaCueStore.isPublicHttpsUrl(cleanUrl) == null) return
                if (DocumentMediaCueStore.isRejectedAssetOrSegmentUrl(cleanUrl)) return
                val source = SourceUrl(cleanUrl)
                val format = classifyMediaFormat(cleanUrl, cue.mimeHint, allowBlankExtension = false)
                    ?: if (!cue.mimeHint.isNullOrBlank()) MediaFormatKind.UNSUPPORTED_CONTAINER
                    else if (cue.method == TaskMethod.STREAM) MediaFormatKind.HLS_STREAM
                    else MediaFormatKind.DIRECT_MP4
                val isHls = format == MediaFormatKind.HLS_STREAM
                val isMp4 = format == MediaFormatKind.DIRECT_MP4
                val matchedDom = primaryBlob ?: primaryNonAd
                val isProtected = primaryBlob?.protected ?: primaryProtected
                val supported = (isHls || isMp4) && !isProtected
                val method = if (isHls) TaskMethod.STREAM else TaskMethod.DIRECT
                val contentLength = contentLengthsByUrl[cleanUrl]
                if (cue.masterHint) masterHintUrls.add(cleanUrl)

                val existingIdx = seen[source.value]
                if (existingIdx != null) {
                    val existing = entries[existingIdx]
                    val upgradedMethod = if (isHls && !existing.candidate.protected) TaskMethod.STREAM else existing.candidate.method
                    val upgradedSupported = existing.candidate.supported || (supported && !existing.candidate.protected)
                    val cueTitle = SaveTitleSanitizer.sanitizeDisplayTitle(matchedDom?.title) ?: resolvedPageTitle
                    entries[existingIdx] = existing.copy(
                        candidate = existing.candidate.copy(
                            supported = upgradedSupported && !existing.candidate.protected,
                            method = upgradedMethod,
                            contentLengthBytes = existing.candidate.contentLengthBytes ?: contentLength,
                            referer = existing.candidate.referer ?: cue.referer,
                            origin = existing.candidate.origin ?: cue.origin,
                            title = existing.candidate.title ?: cueTitle,
                        ),
                    )
                    return
                }
                if (entries.size >= 32) return

                val blobMeta = primaryBlob?.takeIf { isHls || isMp4 }
                val inheritMetadata = primaryBlob ?: primaryNonAd?.takeIf { domSnapshots.size == 1 && !it.inAdContainer }
                val cueTitle = SaveTitleSanitizer.sanitizeDisplayTitle(inheritMetadata?.title) ?: resolvedPageTitle
                seen[source.value] = entries.size
                entries.add(
                    CandidateEntry(
                        candidate = PageSaveCandidate(
                            id = UUID.randomUUID().toString(),
                            url = source,
                            displayIndices = allocateExtraIndices(matchedDom?.videoIndex ?: 1),
                            width = inheritMetadata?.width,
                            height = inheritMetadata?.height,
                            durationMillis = inheritMetadata?.durationMillis,
                            expectedAudio = inheritMetadata?.expectedAudio ?: false,
                            protected = isProtected,
                            supported = supported,
                            method = method,
                            contentLengthBytes = contentLength,
                            referer = cue.referer,
                            origin = cue.origin,
                            title = cueTitle,
                        ),
                        playing = blobMeta?.playing ?: false,
                        readyState = blobMeta?.readyState ?: 0,
                        rectArea = blobMeta?.rectArea ?: 0L,
                        inAdContainer = blobMeta?.inAdContainer ?: false,
                        priorityBoost = 0,
                        order = entries.size,
                    ),
                )
            }

            fun recordSuspect(cue: ObservedMediaCue) {
                if (!collectSuspects || primaryProtected) return
                val cleanUrl = cue.url.substringBefore('#')
                if (DocumentMediaCueStore.isPublicHttpsUrl(cleanUrl) == null) return
                if (DocumentMediaCueStore.isRejectedAssetOrSegmentUrl(cleanUrl)) return
                val existing = suspectCandidates[cleanUrl]
                if (existing == null || cue.confidence.ordinal < existing.confidence.ordinal) {
                    suspectCandidates[cleanUrl] = cue.copy(url = cleanUrl)
                }
            }

            for (cue in observedCues) {
                if (cue.confidence == CueConfidence.CONFIRMED_EXT) {
                    admitConfirmedCue(cue)
                } else {
                    recordSuspect(cue)
                }
            }

            val resourcesArray = root.optJSONArray("resources")
            if (resourcesArray != null) {
                val resCount = resourcesArray.length().coerceAtMost(32)
                val pageReferer = DocumentMediaCueStore.sanitizePublicHttpsReferer(pageUrl)
                for (rIdx in 0 until resCount) {
                    val resObj = resourcesArray.getJSONObject(rIdx)
                    val rawResUrl = resObj.optString("url")
                    val cleanResUrl = rawResUrl.substringBefore('#')
                    if (DocumentMediaCueStore.isPublicHttpsUrl(cleanResUrl) == null) continue
                    if (DocumentMediaCueStore.isRejectedAssetOrSegmentUrl(cleanResUrl)) continue
                    val initType = resObj.optString("initiatorType").lowercase(Locale.ROOT)
                    if (initType !in RESOURCE_TIMING_INITIATOR_TYPES) continue
                    val classified = DocumentMediaCueStore.classifyCueDetailed(
                        cleanResUrl,
                        requestHeaders = null,
                        isMainFrame = false,
                    )
                    if (classified?.confidence == CueConfidence.CONFIRMED_EXT) {
                        admitConfirmedCue(
                            ObservedMediaCue(
                                url = cleanResUrl,
                                method = classified.method,
                                mimeHint = classified.mimeHint,
                                observedAtMillis = 0L,
                                confidence = CueConfidence.CONFIRMED_EXT,
                                referer = pageReferer,
                                masterHint = classified.masterHint,
                            ),
                        )
                    } else if (classified != null) {
                        recordSuspect(
                            ObservedMediaCue(
                                url = cleanResUrl,
                                method = classified.method,
                                mimeHint = classified.mimeHint,
                                observedAtMillis = 0L,
                                confidence = classified.confidence,
                                referer = pageReferer,
                                masterHint = classified.masterHint,
                            ),
                        )
                    } else {
                        recordSuspect(
                            ObservedMediaCue(
                                url = cleanResUrl,
                                method = TaskMethod.DIRECT,
                                mimeHint = null,
                                observedAtMillis = 0L,
                                confidence = CueConfidence.HEADER_HINT,
                                referer = pageReferer,
                            ),
                        )
                    }
                }
            }

            for (adapter in adapters) {
                if (!adapter.supports(pageUrl)) continue
                for (adapted in adapter.enrich(snapshot)) {
                    val cleanUrl = adapted.url.substringBefore('#')
                    if (DocumentMediaCueStore.isPublicHttpsUrl(cleanUrl) == null) continue
                    val source = SourceUrl(cleanUrl)
                    val isProtected = primaryProtected
                    val supported = adapted.supported && !isProtected

                    val existingIdx = seen[source.value]
                    val jsonLdTitle = jsonLdItems.firstOrNull {
                        it.contentUrl == cleanUrl || it.embedUrl == cleanUrl
                    }?.name ?: resolvedPageTitle
                    if (existingIdx != null) {
                        val existing = entries[existingIdx]
                        val upgradeStream = adapted.method == TaskMethod.STREAM && supported && !existing.candidate.protected
                        entries[existingIdx] = existing.copy(
                            candidate = existing.candidate.copy(
                                width = existing.candidate.width ?: adapted.width,
                                height = existing.candidate.height ?: adapted.height,
                                durationMillis = existing.candidate.durationMillis ?: adapted.durationMillis,
                                expectedAudio = existing.candidate.expectedAudio || adapted.expectedAudio,
                                supported = existing.candidate.supported || upgradeStream,
                                method = if (upgradeStream) TaskMethod.STREAM else existing.candidate.method,
                                title = existing.candidate.title ?: jsonLdTitle,
                            ),
                            priorityBoost = maxOf(existing.priorityBoost, adapted.priorityBoost),
                        )
                        continue
                    }
                    if (entries.size >= 32) continue

                    seen[source.value] = entries.size
                    entries.add(
                        CandidateEntry(
                            candidate = PageSaveCandidate(
                                id = UUID.randomUUID().toString(),
                                url = source,
                                displayIndices = allocateExtraIndices(adapted.videoIndex),
                                width = adapted.width,
                                height = adapted.height,
                                durationMillis = adapted.durationMillis,
                                expectedAudio = adapted.expectedAudio,
                                protected = isProtected,
                                supported = supported,
                                method = adapted.method,
                                title = jsonLdTitle,
                            ),
                            playing = primaryBlob?.playing ?: false,
                            readyState = primaryBlob?.readyState ?: 0,
                            rectArea = primaryBlob?.rectArea ?: 0L,
                            inAdContainer = false,
                            priorityBoost = adapted.priorityBoost,
                            order = entries.size,
                        ),
                    )
                }
            }

            val entriesWithTitles = entries.map { entry ->
                val resolvedTitle = entry.candidate.title ?: resolvedPageTitle
                if (resolvedTitle == entry.candidate.title) entry
                else entry.copy(candidate = entry.candidate.copy(title = resolvedTitle))
            }
            val normalizedEntries = HlsCandidateGrouper.normalizeEntries(entriesWithTitles, masterHintUrls)
            val ranked = rankAndFilterCandidates(normalizedEntries)
            val supportedUrls = ranked.filter { it.supported }.mapTo(HashSet()) { it.url.value }
            val unresolvedSuspects = if (!collectSuspects || primaryProtected) {
                emptyList()
            } else {
                suspectCandidates.values
                    .filter { it.url !in supportedUrls }
                    .sortedBy { it.confidence.ordinal }
            }
            if (ranked.isEmpty()) {
                PageSaveDetection.Unavailable(if (sawUnsupported) PageSaveDetection.Reason.UNSUPPORTED else PageSaveDetection.Reason.NO_MEDIA).also {
                    if (unresolvedSuspects.isNotEmpty()) {
                        it.suspectCues = unresolvedSuspects
                        it.decodedPayload = decoded
                    }
                }
            } else {
                PageSaveDetection.Found(
                    PageSaveSelection(context, epoch, pageUrl, ranked, System.currentTimeMillis() + 60_000, stillCurrent).also {
                        it.pageTitle = resolvedPageTitle
                        if (unresolvedSuspects.isNotEmpty()) {
                            it.suspectCues = unresolvedSuspects
                            it.decodedPayload = decoded
                        }
                    },
                )
            }
        } catch (_: Exception) {
            PageSaveDetection.Unavailable(PageSaveDetection.Reason.INVALID_RESPONSE)
        }

        private val RESOURCE_TIMING_INITIATOR_TYPES = setOf(
            "", "video", "audio", "media", "fetch", "xmlhttprequest", "other",
        )

        internal fun rankAndFilterCandidates(entries: List<CandidateEntry>): List<PageSaveCandidate> {
            if (entries.isEmpty()) return emptyList()
            fun isTiny(entry: CandidateEntry): Boolean = entry.rectArea in 1L until 400L
            val hasRealMainPlayer = entries.any {
                !it.inAdContainer && !isTiny(it) && it.candidate.supported && !it.candidate.protected
            }
            val filtered = if (hasRealMainPlayer) {
                entries.filterNot { it.inAdContainer || isTiny(it) }
            } else {
                entries
            }
            return filtered.sortedWith(
                compareByDescending<CandidateEntry> { it.candidate.supported && !it.candidate.protected }
                    .thenByDescending { it.playing }
                    .thenByDescending { !it.inAdContainer }
                    .thenByDescending { !isTiny(it) }
                    .thenByDescending { it.rectArea }
                    .thenByDescending {
                        when {
                            it.candidate.method == TaskMethod.STREAM && it.candidate.hlsRole == HlsCandidateRole.MASTER -> 2
                            it.candidate.method == TaskMethod.STREAM && it.candidate.hlsRole == HlsCandidateRole.VARIANT -> 0
                            else -> 1
                        }
                    }
                    .thenByDescending { (it.candidate.width ?: 0).toLong() * (it.candidate.height ?: 0).toLong() }
                    .thenByDescending { it.candidate.bandwidthKbpsHint ?: 0 }
                    .thenByDescending { it.priorityBoost }
                    .thenByDescending {
                        when (it.candidate.method) {
                            TaskMethod.STREAM -> 2
                            TaskMethod.DIRECT -> 1
                            else -> 0
                        }
                    }
                    .thenByDescending { it.candidate.expectedAudio }
                    .thenByDescending { it.readyState }
                    .thenBy { it.order },
            ).map { it.candidate }
        }

        // Trusted fixed script. Page-supplied strings are data and are never interpolated as source code.
        internal val SCRIPT = """
            (function() {
              'use strict';
              var items = [], jsonLd = [], unsupported = false;
              var seenRoots = [], rootQueue = [document], ri = 0;
              var seenVideos = [], videoIndex = 0;
              var adRe = /(?:^|[\s_-])(ad|ads|advert|advertisement|ad-container|ad-slot|ad-wrapper|adbox|adunit|preroll|midroll|postroll|sponsored|doubleclick|googlesyndication|imasdk)(?:$|[\s_-])/i;
              function cleanTitleText(raw) {
                if (typeof raw !== 'string') return '';
                return raw.replace(/\s+/g, ' ').trim().substring(0, 240);
              }
              function cleanMetaTitle(raw) {
                var text = cleanTitleText(raw);
                if (!text) return '';
                try {
                  var host = (location.hostname || '').toLowerCase().replace(/^www\./, '');
                  var parts = text.split(/\s+[-\u2013\u2014|]\s+/);
                  if (parts.length > 1) {
                    var tail = parts[parts.length - 1].toLowerCase().replace(/\s+/g, '');
                    var bare = host.split('.')[0];
                    if (tail && (tail === host || (bare && tail.indexOf(bare) !== -1 && tail.length <= 24))) {
                      var joined = parts.slice(0, parts.length - 1).join(' - ').trim();
                      if (joined.length >= 2) return joined;
                    }
                  }
                } catch (_) {}
                return text;
              }
              function extractPageTitle() {
                try {
                  var selectors = [
                    'meta[property="og:title"]',
                    'meta[name="twitter:title"]',
                    'meta[name="title"]',
                    'meta[itemprop="name"]'
                  ];
                  for (var i = 0; i < selectors.length; i++) {
                    var m = document.querySelector(selectors[i]);
                    var c = m && m.getAttribute ? cleanMetaTitle(m.getAttribute('content')) : '';
                    if (c) return c;
                  }
                  var h1 = document.querySelector('h1');
                  var h1Text = h1 && h1.textContent ? cleanMetaTitle(h1.textContent) : '';
                  if (h1Text && h1Text.length <= 160) return h1Text;
                  return cleanMetaTitle(document.title);
                } catch (_) {
                  return cleanMetaTitle(document.title);
                }
              }
              function extractVideoTitle(v) {
                try {
                  if (!v) return '';
                  var attrTitle = cleanTitleText(v.getAttribute ? (v.getAttribute('title') || v.getAttribute('aria-label') || '') : (v.title || ''));
                  if (attrTitle && !/^(video|player|play|pause)$/i.test(attrTitle)) return attrTitle;
                  var fig = v.closest ? v.closest('figure,article,section') : null;
                  if (fig && fig.querySelector) {
                    var h = fig.querySelector('figcaption,h1,h2,h3');
                    var ht = h && h.textContent ? cleanMetaTitle(h.textContent) : '';
                    if (ht && ht.length <= 160) return ht;
                  }
                } catch (_) {}
                return '';
              }
              function enqueueRoot(r) {
                if (!r || seenRoots.length >= 64) return;
                if (seenRoots.indexOf(r) !== -1) return;
                seenRoots.push(r);
                rootQueue.push(r);
              }
              function isInAdContainer(el) {
                var cur = el;
                for (var depth = 0; cur && depth < 8; depth++) {
                  if (cur.nodeType === 1) {
                    var id = typeof cur.id === 'string' ? cur.id : '';
                    var cls = typeof cur.className === 'string' ? cur.className : '';
                    if ((id && adRe.test(id)) || (cls && adRe.test(cls))) return true;
                    if (cur.getAttribute) {
                      var dataAd = cur.getAttribute('data-ad');
                      if (dataAd === 'true' || dataAd === '1' || cur.getAttribute('data-ad-slot') || cur.getAttribute('data-google-query-id')) return true;
                    }
                  }
                  var parent = cur.parentElement;
                  if (!parent && cur.getRootNode) {
                    var root = cur.getRootNode();
                    if (root && root.host) parent = root.host;
                    else if (root && root.nodeType === 9) {
                      try { if (root.defaultView && root.defaultView.frameElement) parent = root.defaultView.frameElement; } catch (_) {}
                    }
                  }
                  cur = parent;
                }
                return false;
              }
              function add(v, url, type, idx, meta) {
                if (!url || typeof url !== 'string' || url.length > 8192 || items.length >= 32) return;
                var isBlob = url.indexOf('blob:') === 0;
                if (!isBlob && url.indexOf('https://') !== 0) { unsupported = true; return; }
                items.push({
                  url:url,
                  type:(typeof type === 'string' ? type.substring(0,128) : ''),
                  video:idx,
                  width:meta.width,
                  height:meta.height,
                  duration:meta.duration,
                  audio:meta.audio,
                  protected:meta.protected,
                  playing:meta.playing,
                  readyState:meta.readyState,
                  rectArea:meta.rectArea,
                  inAdContainer:meta.inAdContainer,
                  isBlob:isBlob,
                  title:meta.title || ''
                });
              }
              function scanRoot(root) {
                if (!root || !root.querySelectorAll) return;
                try {
                  var videos = root.querySelectorAll('video');
                  for (var i = 0; i < videos.length && seenVideos.length < 32 && items.length < 32; i++) {
                    var v = videos[i];
                    if (seenVideos.indexOf(v) !== -1) continue;
                    seenVideos.push(v);
                    videoIndex++;
                    var rectArea = 0;
                    try {
                      var rect = v.getBoundingClientRect ? v.getBoundingClientRect() : null;
                      if (rect && Number.isFinite(rect.width) && Number.isFinite(rect.height) && rect.width > 0 && rect.height > 0) {
                        rectArea = Math.round(rect.width * rect.height);
                      }
                    } catch (_) {}
                    var meta = {
                      width: v.videoWidth || 0,
                      height: v.videoHeight || 0,
                      duration: Number.isFinite(v.duration) ? v.duration : null,
                      audio: !!(v.webkitAudioDecodedByteCount > 0 || v.mozHasAudio === true || (v.audioTracks && v.audioTracks.length > 0)),
                      protected: !!v.mediaKeys,
                      playing: !!(!v.paused && !v.ended && (v.readyState || 0) > 2),
                      readyState: v.readyState || 0,
                      rectArea: rectArea,
                      inAdContainer: isInAdContainer(v),
                      title: extractVideoTitle(v)
                    };
                    add(v, v.currentSrc, '', videoIndex, meta);
                    add(v, v.src, v.type, videoIndex, meta);
                    var children = v.getElementsByTagName ? v.getElementsByTagName('source') : [];
                    for (var j = 0; j < children.length && j < 32 && items.length < 32; j++) {
                      add(v, children[j].src, children[j].type, videoIndex, meta);
                    }
                  }
                } catch (_) {}
                try {
                  var frames = root.querySelectorAll('iframe');
                  for (var f = 0; f < frames.length && f < 32 && seenRoots.length < 64; f++) {
                    try {
                      var doc = frames[f].contentDocument;
                      if (doc) enqueueRoot(doc);
                    } catch (_) {}
                  }
                } catch (_) {}
                try {
                  var all = root.querySelectorAll('*');
                  for (var k = 0; k < all.length && k < 2048 && seenRoots.length < 64; k++) {
                    var sr = all[k].shadowRoot;
                    if (sr) enqueueRoot(sr);
                  }
                } catch (_) {}
              }
              seenRoots.push(document);
              while (ri < rootQueue.length && seenRoots.length <= 64 && items.length < 32) {
                scanRoot(rootQueue[ri++]);
              }
              function collectJsonLdMedia(media, dw, dh, ddur, dname) {
                if (!media || jsonLd.length >= 16) return;
                if (Array.isArray(media)) {
                  for (var i = 0; i < media.length && i < 8 && jsonLd.length < 16; i++) collectJsonLdMedia(media[i], dw, dh, ddur, dname);
                  return;
                }
                if (typeof media !== 'object') return;
                var cu = typeof media.contentUrl === 'string' ? media.contentUrl.substring(0, 8192) : '';
                if (!cu) return;
                var ef = typeof media.encodingFormat === 'string' ? media.encodingFormat.substring(0, 128) : '';
                var dur = typeof media.duration === 'string' ? media.duration.substring(0, 64) : (typeof media.duration === 'number' && Number.isFinite(media.duration) ? String(media.duration) : ddur);
                var w = typeof media.width === 'number' && Number.isFinite(media.width) ? Math.round(media.width) : dw;
                var h = typeof media.height === 'number' && Number.isFinite(media.height) ? Math.round(media.height) : dh;
                var nm = cleanTitleText(typeof media.name === 'string' ? media.name : '') || dname || '';
                jsonLd.push({contentUrl:cu, embedUrl:'', encodingFormat:ef, duration:dur, width:w, height:h, name:nm});
              }
              function collectJsonLd(node, depth, visited) {
                if (!node || typeof node !== 'object' || depth > 8 || visited.count >= 64 || jsonLd.length >= 16) return;
                visited.count++;
                if (Array.isArray(node)) {
                  for (var i = 0; i < node.length && i < 32 && jsonLd.length < 16; i++) collectJsonLd(node[i], depth + 1, visited);
                  return;
                }
                var t = node['@type'];
                var isVideo = false;
                if (typeof t === 'string') isVideo = t === 'VideoObject' || t.slice(-12) === '/VideoObject';
                else if (Array.isArray(t)) {
                  for (var j = 0; j < t.length; j++) {
                    if (typeof t[j] === 'string' && (t[j] === 'VideoObject' || t[j].slice(-12) === '/VideoObject')) { isVideo = true; break; }
                  }
                }
                if (isVideo) {
                  var cu = typeof node.contentUrl === 'string' ? node.contentUrl.substring(0, 8192) : '';
                  var eu = typeof node.embedUrl === 'string' ? node.embedUrl.substring(0, 8192) : '';
                  var ef = typeof node.encodingFormat === 'string' ? node.encodingFormat.substring(0, 128) : '';
                  var dur = typeof node.duration === 'string' ? node.duration.substring(0, 64) : (typeof node.duration === 'number' && Number.isFinite(node.duration) ? String(node.duration) : '');
                  var w = typeof node.width === 'number' && Number.isFinite(node.width) ? Math.round(node.width) : (node.width && typeof node.width.value === 'number' ? Math.round(node.width.value) : 0);
                  var h = typeof node.height === 'number' && Number.isFinite(node.height) ? Math.round(node.height) : (node.height && typeof node.height.value === 'number' ? Math.round(node.height.value) : 0);
                  var nm = cleanTitleText(typeof node.name === 'string' ? node.name : (typeof node.headline === 'string' ? node.headline : ''));
                  if (cu || eu) jsonLd.push({contentUrl:cu, embedUrl:eu, encodingFormat:ef, duration:dur, width:w, height:h, name:nm});
                  if (node.encoding) collectJsonLdMedia(node.encoding, w, h, dur, nm);
                  if (node.associatedMedia) collectJsonLdMedia(node.associatedMedia, w, h, dur, nm);
                }
                if (node['@graph']) collectJsonLd(node['@graph'], depth + 1, visited);
                if (node.mainEntity) collectJsonLd(node.mainEntity, depth + 1, visited);
                if (node.subjectOf) collectJsonLd(node.subjectOf, depth + 1, visited);
                if (node.video) collectJsonLd(node.video, depth + 1, visited);
              }
              try {
                var ldScripts = document.querySelectorAll('script[type="application/ld+json"],script[type^="application/ld+json;"]');
                for (var s = 0; s < ldScripts.length && s < 8 && jsonLd.length < 16; s++) {
                  var raw = ldScripts[s].textContent;
                  if (!raw || raw.length > 32768) continue;
                  try { collectJsonLd(JSON.parse(raw), 0, {count:0}); } catch (_) {}
                }
              } catch (_) {}
              var resources = [];
              try {
                if (typeof performance !== 'undefined' && performance && typeof performance.getEntriesByType === 'function') {
                  var perfEntries = performance.getEntriesByType('resource');
                  if (perfEntries && perfEntries.length) {
                    var seenRes = Object.create ? Object.create(null) : {};
                    var ignoredResExt = {
                      '.ts':1,'.m4s':1,'.m4f':1,'.aac':1,'.vtt':1,'.srt':1,'.key':1,'.mpd':1,
                      '.js':1,'.mjs':1,'.css':1,'.png':1,'.jpg':1,'.jpeg':1,'.gif':1,'.webp':1,
                      '.svg':1,'.ico':1,'.bmp':1,'.avif':1,'.woff':1,'.woff2':1,'.ttf':1,'.otf':1,'.eot':1,
                      '.json':1,'.xml':1,'.html':1,'.htm':1,'.xhtml':1,'.map':1,'.txt':1,'.wasm':1,
                      '.pdf':1,'.zip':1,'.gz':1,'.tar':1,'.rar':1,'.7z':1,'.mp3':1,'.m4a':1,'.ogg':1,'.wav':1,'.flac':1
                    };
                    var startIdx = perfEntries.length > 64 ? perfEntries.length - 64 : 0;
                    for (var p = perfEntries.length - 1; p >= startIdx && resources.length < 32; p--) {
                      var pe = perfEntries[p];
                      if (!pe || typeof pe.name !== 'string') continue;
                      var resUrl = pe.name;
                      if (!resUrl || resUrl.length > 8192 || resUrl.indexOf('https://') !== 0) continue;
                      var initType = typeof pe.initiatorType === 'string' ? pe.initiatorType.toLowerCase() : '';
                      if (initType !== 'video' && initType !== 'audio' && initType !== 'media' &&
                          initType !== 'fetch' && initType !== 'xmlhttprequest' && initType !== 'other' && initType !== '') continue;
                      var resPathOnly = resUrl.split('#')[0].split('?')[0].split(';')[0].split(',')[0].toLowerCase();
                      var resSlash = resPathOnly.lastIndexOf('/');
                      var resSeg = resSlash >= 0 ? resPathOnly.substring(resSlash + 1) : resPathOnly;
                      var resDot = resSeg.lastIndexOf('.');
                      var resExt = resDot >= 0 ? resSeg.substring(resDot) : '';
                      if ((resExt && Object.prototype.hasOwnProperty.call(ignoredResExt, resExt)) ||
                          resSeg.indexOf('.ts.') !== -1 || resSeg.indexOf('.m4s.') !== -1) continue;
                      if (Object.prototype.hasOwnProperty.call(seenRes, resUrl)) continue;
                      seenRes[resUrl] = true;
                      resources.push({url: resUrl, initiatorType: initType});
                    }
                  }
                }
              } catch (_) {}
              return JSON.stringify({page:String(location.href).substring(0,8192), pageTitle:extractPageTitle(), items:items, jsonLd:jsonLd, resources:resources, unsupported:unsupported});
            })();
        """.trimIndent()
    }
}

internal class PageJsonObj(private val fields: Map<String, Any?>) {
    fun optString(key: String): String = when (val v = fields[key]) {
        is String -> v
        is Number -> v.toString()
        is Boolean -> v.toString()
        else -> ""
    }

    fun optInt(key: String, fallback: Int = 0): Int = when (val v = fields[key]) {
        is Number -> {
            val d = v.toDouble()
            if (d.isFinite() && d >= Int.MIN_VALUE && d <= Int.MAX_VALUE) d.toInt() else fallback
        }
        is String -> v.toIntOrNull() ?: fallback
        else -> fallback
    }

    fun optLong(key: String, fallback: Long = 0L): Long = when (val v = fields[key]) {
        is Number -> {
            val d = v.toDouble()
            if (d.isFinite() && d >= Long.MIN_VALUE.toDouble() && d <= Long.MAX_VALUE.toDouble()) d.toLong() else fallback
        }
        is String -> v.toLongOrNull() ?: fallback
        else -> fallback
    }

    fun optDouble(key: String, fallback: Double = Double.NaN): Double = when (val v = fields[key]) {
        is Number -> v.toDouble()
        is String -> v.toDoubleOrNull() ?: fallback
        else -> fallback
    }

    fun optBoolean(key: String, fallback: Boolean = false): Boolean = when (val v = fields[key]) {
        is Boolean -> v
        is String -> when {
            v.equals("true", ignoreCase = true) -> true
            v.equals("false", ignoreCase = true) -> false
            else -> fallback
        }
        else -> fallback
    }

    fun getJSONArray(key: String): PageJsonArr {
        val v = fields[key] as? List<*> ?: throw IllegalArgumentException()
        return PageJsonArr(v)
    }

    fun optJSONArray(key: String): PageJsonArr? =
        (fields[key] as? List<*>)?.let { PageJsonArr(it) }
}

internal class PageJsonArr(private val values: List<Any?>) {
    fun length(): Int = values.size
    fun getJSONObject(index: Int): PageJsonObj {
        if (index !in values.indices) throw IllegalArgumentException()
        @Suppress("UNCHECKED_CAST")
        val map = values[index] as? Map<String, Any?> ?: throw IllegalArgumentException()
        return PageJsonObj(map)
    }
}

/** Pure-Kotlin bounded JSON reader so detector parsing runs identically on Android and JVM tests. */
internal class PageJsonParser private constructor(private val input: String) {
    private var offset = 0
    private var nodes = 0

    private fun readRootValue(): Any? {
        val value = readValue(0)
        skipWhitespace()
        if (offset != input.length) throw IllegalArgumentException()
        return value
    }

    private fun readValue(depth: Int): Any? {
        if (depth > 16 || ++nodes > 20_000) throw IllegalArgumentException()
        skipWhitespace()
        if (offset >= input.length) throw IllegalArgumentException()
        return when (input[offset]) {
            '{' -> readObject(depth)
            '[' -> readArray(depth)
            '"' -> readString()
            't' -> { expectLiteral("true"); true }
            'f' -> { expectLiteral("false"); false }
            'n' -> { expectLiteral("null"); null }
            '-', in '0'..'9' -> readNumber()
            else -> throw IllegalArgumentException()
        }
    }

    private fun readObject(depth: Int): Map<String, Any?> {
        offset++
        skipWhitespace()
        val fields = linkedMapOf<String, Any?>()
        if (take('}')) return fields
        do {
            skipWhitespace()
            val key = readString()
            if (key.length > 128 || fields.size >= 256) throw IllegalArgumentException()
            skipWhitespace()
            if (!take(':')) throw IllegalArgumentException()
            fields[key] = readValue(depth + 1)
            skipWhitespace()
        } while (take(','))
        if (!take('}')) throw IllegalArgumentException()
        return fields
    }

    private fun readArray(depth: Int): List<Any?> {
        offset++
        skipWhitespace()
        val list = ArrayList<Any?>()
        if (take(']')) return list
        do {
            if (list.size >= 256) throw IllegalArgumentException()
            list.add(readValue(depth + 1))
            skipWhitespace()
        } while (take(','))
        if (!take(']')) throw IllegalArgumentException()
        return list
    }

    private fun readString(): String {
        if (!take('"')) throw IllegalArgumentException()
        val sb = StringBuilder()
        while (offset < input.length) {
            val ch = input[offset++]
            when {
                ch == '"' -> return sb.toString()
                ch == '\\' -> {
                    if (offset >= input.length) throw IllegalArgumentException()
                    when (val esc = input[offset++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000c')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> sb.append(readUnicodeEscape())
                        else -> throw IllegalArgumentException()
                    }
                }
                ch.code < 32 -> throw IllegalArgumentException()
                else -> sb.append(ch)
            }
            if (sb.length > 192 * 1024) throw IllegalArgumentException()
        }
        throw IllegalArgumentException()
    }

    private fun readUnicodeEscape(): Char {
        if (input.length - offset < 4) throw IllegalArgumentException()
        val hex = input.substring(offset, offset + 4)
        val code = hex.toIntOrNull(16) ?: throw IllegalArgumentException()
        offset += 4
        return code.toChar()
    }

    private fun readNumber(): Number {
        val start = offset
        take('-')
        if (!take('0')) {
            if (offset >= input.length || input[offset] !in '1'..'9') throw IllegalArgumentException()
            while (offset < input.length && input[offset] in '0'..'9') offset++
        }
        var isFloating = false
        if (take('.')) {
            isFloating = true
            val digitsStart = offset
            while (offset < input.length && input[offset] in '0'..'9') offset++
            if (digitsStart == offset) throw IllegalArgumentException()
        }
        if (offset < input.length && (input[offset] == 'e' || input[offset] == 'E')) {
            isFloating = true
            offset++
            if (offset < input.length && (input[offset] == '+' || input[offset] == '-')) offset++
            val digitsStart = offset
            while (offset < input.length && input[offset] in '0'..'9') offset++
            if (digitsStart == offset) throw IllegalArgumentException()
        }
        if (offset - start > 64) throw IllegalArgumentException()
        val raw = input.substring(start, offset)
        return if (isFloating) {
            raw.toDoubleOrNull()?.takeIf { it.isFinite() } ?: throw IllegalArgumentException()
        } else {
            raw.toLongOrNull() ?: raw.toDoubleOrNull()?.takeIf { it.isFinite() } ?: throw IllegalArgumentException()
        }
    }

    private fun skipWhitespace() {
        while (offset < input.length && input[offset] in " \r\n\t") offset++
    }

    private fun expectLiteral(literal: String) {
        if (!input.startsWith(literal, offset)) throw IllegalArgumentException()
        offset += literal.length
    }

    private fun take(ch: Char): Boolean =
        if (offset < input.length && input[offset] == ch) {
            offset++; true
        } else false

    companion object {
        fun parseStringLiteral(raw: String): String? = try {
            PageJsonParser(raw).readRootValue() as? String
        } catch (_: Exception) {
            null
        }

        fun parseObject(raw: String): PageJsonObj {
            val value = PageJsonParser(raw).readRootValue()
            @Suppress("UNCHECKED_CAST")
            val map = value as? Map<String, Any?> ?: throw IllegalArgumentException()
            return PageJsonObj(map)
        }
    }
}
