package com.easysavevideo.app.save

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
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
    fun isCurrent() = System.currentTimeMillis() < expiresAtMillis && stillCurrent()
    override fun toString() = "PageSaveSelection([redacted])"
}

sealed interface PageSaveDetection {
    data class Found(val selection: PageSaveSelection) : PageSaveDetection
    data class Unavailable(val reason: Reason) : PageSaveDetection
    enum class Reason { STALE_PAGE, NO_MEDIA, UNSUPPORTED, JAVASCRIPT_DISABLED, TIMED_OUT, INVALID_RESPONSE }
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
        view: WebView,
        context: BrowserContextRef,
        epoch: Long,
        pageUrl: String,
        stillCurrent: () -> Boolean,
        callback: (PageSaveDetection) -> Unit,
    ) = inspectFromUserClick(view, context, epoch, pageUrl, stillCurrent, emptyList(), callback)

    /** Called only by the native Save button. The caller fences tab/session/epoch/View identity. */
    fun inspectFromUserClick(
        view: WebView,
        context: BrowserContextRef,
        epoch: Long,
        pageUrl: String,
        stillCurrent: () -> Boolean,
        observedCues: List<ObservedMediaCue> = emptyList(),
        callback: (PageSaveDetection) -> Unit,
    ) {
        check(Looper.myLooper() == Looper.getMainLooper())
        cancel()
        if (!view.settings.javaScriptEnabled) {
            callback(PageSaveDetection.Unavailable(PageSaveDetection.Reason.JAVASCRIPT_DISABLED)); return
        }
        if (!stillCurrent() || view.url != pageUrl) {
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
            view.evaluateJavascript(SCRIPT) { response ->
                if (token != generation || delivered) return@evaluateJavascript
                if (!stillCurrent() || view.url != pageUrl) {
                    deliver(PageSaveDetection.Unavailable(PageSaveDetection.Reason.STALE_PAGE)); return@evaluateJavascript
                }
                deliver(
                    parseEvaluateJavascriptResponse(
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

        internal fun parseDetectionPayload(
            decoded: String,
            context: BrowserContextRef,
            epoch: Long,
            pageUrl: String,
            stillCurrent: () -> Boolean,
            observedCues: List<ObservedMediaCue> = emptyList(),
            adapters: List<PageSiteAdapter> = PageSiteAdapterRegistry.defaults,
        ): PageSaveDetection = try {
            if (decoded.length > 192 * 1024) throw IllegalArgumentException()
            val root = PageJsonParser.parseObject(decoded)
            if (root.optString("page") != pageUrl) throw IllegalArgumentException()
            val array = root.getJSONArray("items")
            if (array.length() > 32) throw IllegalArgumentException()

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
                    )
                }
            } else emptyList()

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

            fun allocateExtraIndices(videoNumber: Int): PageSaveCandidateIndices {
                val slot = nextExtraSlot.coerceIn(0, 31)
                nextExtraSlot++
                return pageSaveCandidateIndices(videoNumber, slot)
            }

            for (cue in observedCues) {
                val cleanUrl = cue.url.substringBefore('#')
                if (DocumentMediaCueStore.isPublicHttpsUrl(cleanUrl) == null) continue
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

                val existingIdx = seen[source.value]
                if (existingIdx != null) {
                    val existing = entries[existingIdx]
                    if (isHls && !existing.candidate.protected) {
                        entries[existingIdx] = existing.copy(
                            candidate = existing.candidate.copy(supported = true, method = TaskMethod.STREAM),
                        )
                    }
                    continue
                }
                if (entries.size >= 32) continue

                val blobMeta = primaryBlob?.takeIf { isHls || isMp4 }
                val inheritMetadata = primaryBlob ?: primaryNonAd?.takeIf { domSnapshots.size == 1 && !it.inAdContainer }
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

            for (adapter in adapters) {
                if (!adapter.supports(pageUrl)) continue
                for (adapted in adapter.enrich(snapshot)) {
                    val cleanUrl = adapted.url.substringBefore('#')
                    if (DocumentMediaCueStore.isPublicHttpsUrl(cleanUrl) == null) continue
                    val source = SourceUrl(cleanUrl)
                    val isProtected = primaryProtected
                    val supported = adapted.supported && !isProtected

                    val existingIdx = seen[source.value]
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

            val ranked = rankAndFilterCandidates(entries)
            if (ranked.isEmpty()) PageSaveDetection.Unavailable(if (sawUnsupported)
                PageSaveDetection.Reason.UNSUPPORTED else PageSaveDetection.Reason.NO_MEDIA)
            else PageSaveDetection.Found(PageSaveSelection(context, epoch, pageUrl, ranked,
                System.currentTimeMillis() + 60_000, stillCurrent))
        } catch (_: Exception) {
            PageSaveDetection.Unavailable(PageSaveDetection.Reason.INVALID_RESPONSE)
        }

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
                    .thenByDescending { (it.candidate.width ?: 0).toLong() * (it.candidate.height ?: 0).toLong() }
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
                  isBlob:isBlob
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
                      inAdContainer: isInAdContainer(v)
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
              function collectJsonLdMedia(media, dw, dh, ddur) {
                if (!media || jsonLd.length >= 16) return;
                if (Array.isArray(media)) {
                  for (var i = 0; i < media.length && i < 8 && jsonLd.length < 16; i++) collectJsonLdMedia(media[i], dw, dh, ddur);
                  return;
                }
                if (typeof media !== 'object') return;
                var cu = typeof media.contentUrl === 'string' ? media.contentUrl.substring(0, 8192) : '';
                if (!cu) return;
                var ef = typeof media.encodingFormat === 'string' ? media.encodingFormat.substring(0, 128) : '';
                var dur = typeof media.duration === 'string' ? media.duration.substring(0, 64) : (typeof media.duration === 'number' && Number.isFinite(media.duration) ? String(media.duration) : ddur);
                var w = typeof media.width === 'number' && Number.isFinite(media.width) ? Math.round(media.width) : dw;
                var h = typeof media.height === 'number' && Number.isFinite(media.height) ? Math.round(media.height) : dh;
                jsonLd.push({contentUrl:cu, embedUrl:'', encodingFormat:ef, duration:dur, width:w, height:h});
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
                  if (cu || eu) jsonLd.push({contentUrl:cu, embedUrl:eu, encodingFormat:ef, duration:dur, width:w, height:h});
                  if (node.encoding) collectJsonLdMedia(node.encoding, w, h, dur);
                  if (node.associatedMedia) collectJsonLdMedia(node.associatedMedia, w, h, dur);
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
              return JSON.stringify({page:String(location.href).substring(0,8192), items:items, jsonLd:jsonLd, unsupported:unsupported});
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
