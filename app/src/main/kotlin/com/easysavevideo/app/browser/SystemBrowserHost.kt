package com.easysavevideo.app.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.easysavevideo.app.browser.bookmarks.BookmarkPageToken
import com.easysavevideo.app.browser.bookmarks.BookmarkPolicy
import com.easysavevideo.app.browser.gecko.GeckoBridgeProtocol
import com.easysavevideo.app.browser.gecko.GeckoRuntimeOwner
import com.easysavevideo.app.browser.gecko.GeckoSessionBridgeListener
import com.easysavevideo.app.browser.history.AndroidHistoryRuntime
import com.easysavevideo.app.browser.history.HistoryPurgeEvent
import com.easysavevideo.app.browser.history.HistoryRecordingAdapter
import com.easysavevideo.app.browser.privacy.*
import com.easysavevideo.app.discovery.*
import com.easysavevideo.app.save.AuthenticationOriginDocument
import com.easysavevideo.app.save.AuthenticationOriginDocuments
import com.easysavevideo.app.save.AuthenticationOriginToken
import com.easysavevideo.app.save.PageSaveInspectionSource
import com.easysavevideo.app.save.PageSaveSelection
import com.easysavevideo.app.save.SaveInspectionPage
import com.easysavevideo.app.save.authenticationOriginInteractionCurrent
import com.easysavevideo.core.domain.BrowserSessionController
import com.easysavevideo.core.model.*
import com.easysavevideo.discovery.DownloadedPageUrlNormalizer
import com.easysavevideo.discovery.PageSnapshot
import com.easysavevideo.discovery.VideoSearchResult
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSession.ContentDelegate
import org.mozilla.geckoview.GeckoSession.NavigationDelegate
import org.mozilla.geckoview.GeckoSession.PermissionDelegate
import org.mozilla.geckoview.GeckoSession.ProgressDelegate
import org.mozilla.geckoview.GeckoSession.PromptDelegate
import org.mozilla.geckoview.GeckoSession.ScrollDelegate
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.MediaSession
import org.mozilla.geckoview.WebRequestError
import org.mozilla.geckoview.WebResponse
import java.net.IDN
import java.net.URI
import java.util.Locale
import java.util.UUID
import java.util.WeakHashMap

/** Main-thread Android browser adapter backed exclusively by Mozilla GeckoView. */
class SystemBrowserHost(
    private val context: Context,
    private val errors: ErrorSink,
    private val onCheckpoint: (BrowserSessionCheckpoint) -> Unit,
    private val browserCommandAllowed: () -> Boolean,
    private val browserSurfaceAllowed: () -> Boolean,
    private val onChooseFiles: (FileChoice) -> Unit,
    private val onDiscoverySaveCompleted: DiscoverySaveOriginCompletion,
    private val ordinaryHistory: AndroidHistoryRuntime? = null,
) : BrowserAdapter, AutoCloseable {
    private val geckoOwner = GeckoRuntimeOwner.get(context)
    private val ordinaryController = BrowserSessionController(maxTabs = 12)
    private var privateController = BrowserSessionController(maxTabs = 12)
    private var privateMode = false
    private val controller: BrowserSessionController get() = if (privateMode) privateController else ordinaryController
    private val privateRuntime = PrivateBrowsingRuntime.get(context)
    private var privateSession: PrivateBrowsingSession? = null
    private var privateLease: PrivateSessionLease? = null
    private var privateIntegration: PrivateBrowserIntegration? = null
    private var privatePresentationBinding: PrivateBrowserPresentationBinding? = null
    private var boundPrivatePresentation: PrivateBrowsingPresentationClaim? = null
    private var issuedPrivatePresentation: PrivateBrowsingPresentationClaim? = null
    private var privatePresentationGeneration: Any = Any()
    private var openingPrivate = false
    private var openingGeneration = 0L
    private var transitioning = false
    private var checkingPrivateAudio = false
    @Volatile private var retiringPrivate = false
    @Volatile private var privacyBlocked = false
    private var privateReleaseFailed = false
    @Volatile private var closing = false
    private val privateViews = WeakHashMap<GeckoView, PrivateBrowsingSession>()
    // Failed native releases must stay strongly owned until process-level recovery; GC is not drain.
    private val quarantinedViews = mutableSetOf<GeckoView>()

    internal val isPrivateMode: Boolean get() = privateMode
    internal val privateStatus: PrivateBrowsingStatus get() = privateRuntime.status
    internal val privateIntegrationReady: Boolean get() = integrationReady() && !privacyBlocked && !closed
    internal val privateEntryAvailable: Boolean get() = canAct() && !privateMode && foreground &&
        browserSurfaceAllowed() && integrationReady() && canEnterPrivateMode() &&
        privateRuntime.status.phase in setOf(PrivateBrowsingPhase.READY, PrivateBrowsingPhase.ACTIVE)

    internal fun installPrivateIntegration(value: PrivateBrowserIntegration) {
        requireMain()
        check(!closed && !closing && !openingPrivate && privateSession == null && privateIntegration == null)
        // Only the trusted Activity composition installs this port after all three Save owners,
        // typed persistence, capture/window barriers and actual drain adapters have been wired.
        privateIntegration = value
    }

    /** Root input ownership is mandatory and default-closed, independent of capture eligibility. */
    internal fun installPrivatePresentationBinding(value: PrivateBrowserPresentationBinding) {
        requireMain()
        check(!closed && !closing && !openingPrivate && privateSession == null && privatePresentationBinding == null)
        check(!value.inputLifetime.isAdmitted)
        privatePresentationBinding = value
    }

    private fun canEnterPrivateMode(): Boolean = try { privateIntegration?.canEnterPrivateMode() == true } catch (_: Exception) { false }
    private fun integrationReady(): Boolean = try {
        privateIntegration?.ready() == true && privatePresentationBinding?.ready() == true
    } catch (_: Exception) { false }

    /** Revoke before any root/capture callback or native transition. No provider work is performed. */
    private fun revokePrivatePresentationInput() {
        privatePresentationGeneration = Any()
        boundPrivatePresentation = null
        privatePresentationBinding?.inputLifetime?.revoke()
        privateViews.keys.toList().forEach(privateRuntime::revokeViewInput)
    }

    private fun canAct(): Boolean = !closed && !closing && !openingPrivate && !transitioning && !checkingPrivateAudio && !retiringPrivate && !privacyBlocked

    private fun protectPrivateTransition(lifecycle: PrivateBrowserLifecycleTransition? = null): Boolean {
        if (transitioning) return false
        transitioning = true
        return try {
            revokePrivatePresentationInput()
            val integration = privateIntegration ?: return false
            val protected = if (lifecycle == null) integration.protectForPresentationTransition()
            else integration.protectForLifecycle(lifecycle)
            protected && !privacyBlocked
        } catch (_: Exception) { false } finally { transitioning = false }
    }

    private fun cancelPrivateOpening() {
        if (!openingPrivate) return
        openingPrivate = false; openingGeneration++
        privateRuntime.cancelOpening()
    }

    internal fun enterPrivateMode(): Boolean {
        requireMain()
        if (!canAct() || privateMode || !foreground || !browserSurfaceAllowed() || !integrationReady() || !canEnterPrivateMode()) return false
        if (!protectPrivateTransition()) { blockPrivateExposure(); return false }
        if (!leaveCurrentTab()) return false
        cancelTransientMediaProbes()
        val existing = privateSession
        if (existing != null) {
            if (!privateRuntime.owns(existing) || privateLease?.isLive() != true) { exitPrivateSession(); return false }
            privateMode = true; challengeThirdPartyCookieHint = false; interactionChanged(); publish(); resumeSelectedView(allowRehydrate = true); return !privacyBlocked
        }
        openingPrivate = true
        val generation = ++openingGeneration
        val accepted = try {
            privateRuntime.open { session ->
                val expected = openingPrivate && generation == openingGeneration
                if (expected) openingPrivate = false
                if (session == null) return@open
                if (!expected || closed || closing || privacyBlocked || !foreground || !browserSurfaceAllowed() ||
                    !integrationReady() || !canEnterPrivateMode() || !protectPrivateTransition()) {
                    // An unpublished session has no Host-owned Views or Save leases.
                    privateRuntime.retire(session, { it() }, { it() })
                    return@open
                }
                cancelTransientMediaProbes()
                privateSession = session; privateLease = PrivateSessionLease(session); privateReleaseFailed = false
                privateController = BrowserSessionController(maxTabs = 12)
                privateController.openTab(UUID.randomUUID().toString(), UUID.randomUUID().toString(), incognito = true)
                privateMode = true; challengeThirdPartyCookieHint = false; interactionChanged(); publish()
            }
        } catch (_: Exception) { false }
        if (!accepted && generation == openingGeneration) openingPrivate = false
        return accepted && !privacyBlocked
    }

    internal fun returnToOrdinaryMode(): Boolean {
        requireMain()
        if (closed || closing || transitioning || retiringPrivate || privacyBlocked) return false
        cancelPrivateOpening()
        if (!privateMode) return true
        if (!leaveCurrentTab()) return false
        cancelTransientMediaProbes()
        privateMode = false; challengeThirdPartyCookieHint = false; interactionChanged(); publish(); resumeSelectedView(allowRehydrate = true)
        return !privacyBlocked
    }

    /** Host fences first; runtime alone revokes the actual session and owns asynchronous clearing. */
    internal fun exitPrivateSession() {
        requireMain()
        if (retiringPrivate || transitioning) return
        cancelPrivateOpening()
        val session = privateSession ?: return
        val lease = privateLease
        retiringPrivate = true
        cancelTransientMediaProbes()
        val protected = protectPrivateTransition()
        if (!protected) blockPrivateExposure(retire = false)
        transitioning = true
        val owner = privateController
        // Remove live authority before invoking any native/user callback. Local lease revocation
        // dispatches real network-source cancellations before page destruction; independent projection is not a source.
        privateMode = false; privateSession = null; privateLease = null; challengeThirdPartyCookieHint = false
        interactionChanged(); authenticationDocuments.clear(); mediaCueStore.clearPrivate()
        lease?.revokeAndDrain { }
        // Fullscreen and file/JS results are independent native holders; retire them even when
        // one callback throws, and never acknowledge pages released after uncertain teardown.
        try { jsDialogs.cancel() } catch (_: Exception) { privateReleaseFailed = true }
        try { cancelFiles() } catch (_: Exception) { privateReleaseFailed = true }
        try { hideFullscreen() } catch (_: Exception) { privateReleaseFailed = true }
        var pagesAttempted = false
        var pagesReleased = false
        fun retirePages(done: () -> Unit) {
            if (!pagesAttempted) {
                pagesAttempted = true
                var failed = !protected || privateReleaseFailed || lease == null
                owner.state.tabs.toList().forEach { tab ->
                    try { owner.closeTab(tab.context.tabId) } catch (_: Exception) { failed = true }
                    try { if (!destroyEntry(tab.context)) failed = true } catch (_: Exception) { failed = true }
                }
                // Include an entry created before a native callback interrupted publication.
                entries.values.filter { it.session === session }.toList().forEach { entry ->
                    try { if (!destroyEntry(entry.context)) failed = true } catch (_: Exception) { failed = true }
                }
                privateNavigation.clear()
                pagesReleased = !failed && !privateReleaseFailed
            }
            if (pagesReleased) done() // Never acknowledge an uncertain detach/destroy/mute.
        }
        val accepted = try {
            privateRuntime.retire(session, ::retirePages) { done ->
                if (lease != null) lease.revokeAndDrain(done)
            }
        } catch (_: Exception) { false }
        if (!accepted) { retirePages { }; blockPrivateExposure(retire = false) }
        transitioning = false; retiringPrivate = false
        if (privateReleaseFailed) blockPrivateExposure(retire = false)
        publish(); if (!privacyBlocked) resumeSelectedView()
    }

    private fun blockPrivateExposure(retire: Boolean = true) {
        revokePrivatePresentationInput()
        cancelTransientMediaProbes()
        privacyBlocked = true; platformAvailable = false; privateReleaseFailed = true
        // This fallback is additional to the required Activity opaque cover. It is not proof that
        // window/recents protection succeeded; the Host stays blocked until it is recreated.
        privateViews.keys.toList().forEach { view ->
            try { view.visibility = View.INVISIBLE } catch (_: Exception) { quarantinedViews += view }
            try { privateRuntime.mute(view) } catch (_: Exception) { quarantinedViews += view }
        }
        try { fullScreenView?.visibility = View.INVISIBLE } catch (_: Exception) { }
        state = BrowserSessionState(); challengeThirdPartyCookieHint = false
        mediaCueStore.clearPrivate()
        notice = BrowserNotice.Resource(com.easysavevideo.app.R.string.br7_private_unconfirmed)
        if (retire && !transitioning && !retiringPrivate) exitPrivateSession()
    }

    /** Protection-path only: synchronously mute every private View without consulting grants. */
    internal fun mutePrivateCaptureAudio(): Boolean {
        requireMain()
        var success = true
        privateViews.keys.toList().forEach { view ->
            try { privateRuntime.mute(view) } catch (_: Exception) { success = false }
        }
        if (!success) blockPrivateExposure()
        return success
    }

    /** Re-evaluates existing composition proof after capture state changes; grants no new authority. */
    internal fun refreshPrivateCaptureAudio() {
        requireMain()
        resumeSelectedPrivateAudio()
    }

    private fun resumeSelectedPrivateAudio() {
        if (transitioning || checkingPrivateAudio || retiringPrivate) return
        val session = privateSession ?: return
        val selected = entries.values.firstOrNull { isSelected(it) }
        for (view in privateViews.keys.toList()) {
            try {
                val candidate = !privacyBlocked && foreground && selected != null && selected.view === view &&
                    selected.session === session && entryLive(selected)
                checkingPrivateAudio = true
                val allowed = try {
                    val binding = privatePresentationBinding
                    candidate && binding != null && privateBrowsingAudioAllowed(
                        binding.captureAudioDisposition(view),
                        normalPresentationVisible = {
                            val claim = boundPrivatePresentation
                            claim != null && claim.webView === view && browserSurfaceAllowed() &&
                                isPrivateBrowsingPresentationCurrent(claim) && binding.isVisible(claim)
                        },
                        existingIntegrationAllows = { privateIntegration?.allowVisibleAudio(view) == true },
                    )
                } finally { checkingPrivateAudio = false }
                if (allowed && foreground && !privacyBlocked && selected != null && isSelected(selected) &&
                    entryLive(selected) && privateSession === session && privateLease?.isLive() == true)
                    privateRuntime.unmuteVisible(session, view)
                else privateRuntime.mute(view)
            } catch (_: Exception) { checkingPrivateAudio = false; blockPrivateExposure(); return }
        }
    }

    private fun resumeSelectedView(allowRehydrate: Boolean = false) {
        if (!canAct() || !foreground || !browserSurfaceAllowed()) return
        val owner = controller
        val tab = owner.state.selectedTab ?: return
        var entry = authenticationEntry(tab.context)?.takeIf { entryLive(it) }
        val address = tab.address
        if (entry == null && allowRehydrate) {
            if (!tab.incognito && tab.context.tabId in history) entry = ensureEntry(tab.context)
            else if (address != null) {
                val request = owner.beginNavigation(tab.context.tabId, address, operation())
                loadOwned(request, if (tab.incognito) privateNavigation[tab.context.tabId]?.index?.takeIf { it >= 0 } else null)
                entry = authenticationEntry(tab.context)?.takeIf { entryLive(it) }
            }
        }
        val selected = entry ?: return
        if (!entryLive(selected) || !isSelected(selected)) return
        try {
            selected.geckoSession.setActive(true)
            resumeSelectedPrivateAudio()
        } catch (_: Exception) { if (selected.session != null) blockPrivateExposure() }
    }

    var state by mutableStateOf(controller.state); private set
    var settings by mutableStateOf(BrowserSettings()); private set
    internal var notice by mutableStateOf<BrowserNotice?>(null); private set
    var fullScreenView by mutableStateOf<View?>(null); private set
    var fullscreenMediaControlPulse by mutableIntStateOf(0); private set
    var fullscreenMediaPaused by mutableStateOf(false); private set
    var fullscreenMediaEnded by mutableStateOf(false); private set
    var fullscreenVideoEndedPulse by mutableIntStateOf(0); private set
    var fullscreenLoopEnabled by mutableStateOf(false); private set
    var fullscreenPositionMillis by mutableLongStateOf(0L); private set
    var fullscreenDurationMillis by mutableLongStateOf(0L); private set
    internal var keepOrdinaryFullscreenAcrossPause: Boolean = false
    var viewRevision by mutableStateOf(0); private set
    private var backCapabilityRevision by mutableStateOf(0)
    var platformAvailable by mutableStateOf(geckoOwner.available); private set
    var bookmarkNavigationRevision by mutableStateOf(0L); private set
    var challengeThirdPartyCookieHint by mutableStateOf(false); private set
    @Volatile private var thirdPartyCookiesEnabled = false

    private class Entry(
        val context: BrowserContextRef,
        val view: GeckoView,
        val geckoSession: GeckoSession,
        val owner: BrowserSessionController,
        val session: PrivateBrowsingSession?,
        val lease: PrivateSessionLease?,
        val historyRecorder: HistoryRecordingAdapter? = null,
        var request: BrowserRequest? = null,
        var suppressed: Boolean = false,
        var admission: NavigationAdmission? = null,
        var bookmarkAddress: String? = null,
        val inspectionDocument: BrowserInspectionDocument = BrowserInspectionDocument(),
        var jsDocument: Long = 0,
        var presenceBudget: BrowserVideoPresenceBudget = BrowserVideoPresenceBudget(),
        var presenceNavigationRevision: Long = 0,
        var jsDialogCount: Int = 0,
        var jsDialogsBlocked: Boolean = false,
        var historyPosition: Int? = null,
        var captureDocumentIdentity: Any = Any(),
        @Volatile var activeCueScope: CueScope? = null,
        @Volatile var challengeScope: CueScope? = null,
        @Volatile var currentUrl: String? = null,
        @Volatile var currentTitle: String? = null,
        var rawCanGoBack: Boolean = false,
        var canGoForward: Boolean = false,
        var backFloorMinIndex: Int? = null,
        var awaitingListLanding: Boolean = false,
        var listLandingPageStopped: Boolean = false,
        var preListSessionState: GeckoSession.SessionState? = null,
        var lastSessionState: GeckoSession.SessionState? = null,
        var activeMediaSession: MediaSession? = null,
        var loadProgress: Int = 0,
        var hasConfirmedMediaCue: Boolean = false,
        var locationCommittedAtMillis: Long = 0L,
        var domInteractiveAtMillis: Long = 0L,
        var lastCommittedUrl: String? = null,
        var pendingNavFromCommittedUrl: String? = null,
        var pendingNavStartedAtMillis: Long = 0L,
        val inTabBackStack: ArrayDeque<String> = ArrayDeque(),
        var pendingBackTargetUrl: String? = null,
        var preStartOriginUrl: String? = null,
        var lastUserTouchAtMillis: Long = 0L,
        var userNavigatedInSession: Boolean = false,
        var settleLoadedIfReady: (() -> Unit)? = null,
        val originCookies: MutableMap<String, String> = HashMap(),
    ) {
        val canGoBack: Boolean
            get() {
                if (rawCanGoBack) {
                    val floor = backFloorMinIndex ?: return true
                    if (userNavigatedInSession && !awaitingListLanding) {
                        val currentIdx = lastSessionState?.currentIndex
                        if (currentIdx == null) {
                            if (floor <= 0) return true
                        } else if (currentIdx > floor) {
                            return true
                        }
                    }
                }
                return inTabBackStack.isNotEmpty()
            }
    }

    private data class CueScope(
        val tabId: String,
        val epoch: Long,
        val documentRevision: Long,
        val incognito: Boolean,
    )

    /** URL-only history in RAM. Never a Bundle, checkpoint, diagnostic, or restored authority. */
    internal class PrivateNavigation {
        val addresses = mutableListOf<String>()
        var index = -1
        fun committed(address: String, position: Int?) {
            if (position != null && position in addresses.indices) {
                index = position; addresses[index] = address
            } else {
                while (addresses.size > index + 1) addresses.removeAt(addresses.lastIndex)
                addresses += address
                if (addresses.size > 128) addresses.removeAt(0)
                index = addresses.lastIndex
            }
        }
        fun target(delta: Int): Pair<Int, String>? = (index + delta).takeIf { it in addresses.indices }
            ?.let { it to addresses[it] }
        fun canBack() = index > 0
        fun canForward() = index >= 0 && index < addresses.lastIndex
    }

    private val privateNavigation = mutableMapOf<String, PrivateNavigation>()
    private val entries = LinkedHashMap<String, Entry>(4, 0.75f, true)
    private val entriesByGeckoSession = WeakHashMap<GeckoSession, Entry>()
    private val history = mutableMapOf<String, String>()
    private val authenticationDocuments = AuthenticationOriginDocuments(android.os.SystemClock::elapsedRealtime)
    private val mediaCueStore = DocumentMediaCueStore()
    private enum class ReleaseState { RELEASING, RELEASED, QUARANTINED }
    private val released = WeakHashMap<GeckoView, ReleaseState>()
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var closed = false
    private var foreground = true
    private var videoPresenceUiVisible = false
    internal var videoPresence by mutableStateOf(BrowserVideoPresence.UNKNOWN); private set

    private val videoPresenceController = BrowserVideoPresenceController(
        android.os.SystemClock::elapsedRealtime,
        schedule = { delay, action ->
            val work = Runnable { action() }
            handler.postDelayed(work, delay)
            val cancel: () -> Unit = { handler.removeCallbacks(work) }; cancel
        },
        evaluate = { target, reply ->
            syncVideoPresence()
            if (target == videoPresenceTarget()) {
                val entry = entries.values.firstOrNull { it.view === target.owner && entryLive(it) }
                if (entry != null) {
                    geckoOwner.bridge.checkVideoPresence(entry.geckoSession) { raw ->
                        syncVideoPresence()
                        if (target == videoPresenceTarget()) reply(raw)
                    }
                } else {
                    reply(null)
                }
            }
        },
        changed = { videoPresence = it },
    )

    internal fun setVideoPresenceUiVisible(visible: Boolean) {
        requireMain(); videoPresenceUiVisible = visible; syncVideoPresence()
    }

    private fun videoPresenceTarget(): BrowserVideoPresenceTarget? {
        if (!canAct() || !foreground || !videoPresenceUiVisible || !browserSurfaceAllowed() || !settings.javaScriptEnabled) return null
        val tab = state.selectedTab ?: return null
        val entry = entries[tab.context.tabId] ?: return null
        if (tab.loadState != BrowserLoadState.READY || entry.context != tab.context || entry.suppressed ||
            current(entry) == null || entry.bookmarkAddress == null || entry.bookmarkAddress != entry.currentUrl) return null
        return BrowserVideoPresenceTarget(
            entry.view, entry.presenceBudget, tab.epoch,
            interactionRevision, entry.presenceNavigationRevision,
        )
    }

    private fun syncVideoPresence() {
        val target = videoPresenceTarget()
        videoPresenceController.update(target)
        if (target != null && hasConfirmedPassiveCueForCurrentDocument()) {
            videoPresenceController.notifyPassiveCuePresent(target)
        }
    }

    private fun hasConfirmedPassiveCueForCurrentDocument(): Boolean {
        val tab = state.selectedTab ?: return false
        val entry = entries[tab.context.tabId] ?: return false
        if (tab.loadState != BrowserLoadState.READY || entry.context != tab.context || entry.suppressed ||
            current(entry) == null || entry.inspectionDocument.address == null ||
            entry.inspectionDocument.address != entry.currentUrl) return false
        return mediaCueStore.cues(tab.context.tabId, tab.epoch, entry.inspectionDocument.revision)
            .any { it.confidence == CueConfidence.CONFIRMED_EXT }
    }

    internal fun notifyVideoPresenceInteraction() {
        requireMain()
        videoPresenceController.notifyUserInteraction(videoPresenceTarget())
    }

    private var jsDialogUiVisible = false
    private var jsDialogUiBlocked = false
    internal var jsDialog by mutableStateOf<BrowserJsDialogRequest?>(null); private set
    private val jsDialogs = BrowserJsDialogController(android.os.SystemClock::elapsedRealtime) { jsDialog = it }

    internal fun setJsDialogUiVisible(visible: Boolean) {
        requireMain(); jsDialogUiVisible = visible
        if (!visible) jsDialogs.cancel()
    }

    internal fun setJsDialogUiBlocked(blocked: Boolean) {
        requireMain(); jsDialogUiBlocked = blocked
        if (blocked) jsDialogs.cancel()
    }

    internal fun finishJsDialog(request: BrowserJsDialogRequest, accepted: Boolean, input: String? = null, block: Boolean = false) {
        requireMain(); jsDialogs.finish(request, accepted, input, block)
    }

    private fun jsDialogAllowed(entry: Entry): Boolean = canAct() && isSelected(entry) && foreground && jsDialogUiVisible &&
        !jsDialogUiBlocked && settings.javaScriptEnabled && !entry.suppressed && !entry.jsDialogsBlocked &&
        entries[entry.context.tabId] === entry && state.selectedTab?.context == entry.context &&
        state.selectedTab?.loadState !in setOf(BrowserLoadState.CANCELLED, BrowserLoadState.FAILED) &&
        current(entry) != null && entry.admission?.hasStarted() == true &&
        fileChoice == null && !pickerInFlight && fullScreenView == null

    private fun showJsDialog(
        entry: Entry,
        geckoSession: GeckoSession,
        message: String,
        kind: BrowserJsDialogKind,
        defaultValue: String = "",
        completePrompt: (Boolean, String?) -> Unit,
    ) {
        requireMain()
        val pageUrl = entry.currentUrl
        if (geckoSession !== entry.geckoSession || !jsDialogAllowed(entry) ||
            (entry.session != null && !prepareEntryNavigation(entry))) {
            try { completePrompt(false, null) } catch (_: Exception) { }
            return
        }
        entry.captureDocumentIdentity = Any()
        val document = entry.jsDocument
        val epoch = state.selectedTab?.epoch
        val origin = BrowserJsDialogPolicy.origin(pageUrl, pageUrl)
        val valid = {
            jsDialogAllowed(entry) && entry.geckoSession === geckoSession && entry.jsDocument == document &&
                state.selectedTab?.epoch == epoch && origin != null &&
                BrowserJsDialogPolicy.origin(entry.currentUrl, entry.currentUrl) == origin
        }
        if (jsDialogs.offer(
                kind, origin, message, defaultValue,
                allowed = valid() && entry.jsDialogCount < BrowserJsDialogPolicy.MAX_PER_DOCUMENT,
                valid = valid, blockDocument = { entry.jsDialogsBlocked = true }, owner = entry.view,
            ) { accepted, input ->
                try {
                    completePrompt(accepted, input)
                } catch (_: RuntimeException) { }
            }) {
            entry.jsDialogCount++
        }
    }

    var pickerInFlight: Boolean = false
        private set
    private var fullscreenOwner: Entry? = null
    private var fileChoice: FileChoice? = null
    internal val hasPendingFileChoice: Boolean get() = fileChoice != null
    internal var evaluationOwner: com.easysavevideo.app.save.DebugSaveEvaluationOwner? = null

    internal fun beginEvaluationPage(): com.easysavevideo.app.save.DebugSaveEvaluationOwner.EvaluationPageLease? {
        if (!com.easysavevideo.app.BuildConfig.DEBUG) return null
        val page = saveInspectionPage()?.takeIf { it.isUsable() } ?: return null
        val entry = entries[page.context.tabId] ?: return null
        if (entry.session != null) return null
        return evaluationOwner?.beginPage(current(entry) ?: return null, entry.view, page.documentRevision)
    }

    internal fun openEvaluationCandidate(
        candidate: com.easysavevideo.discovery.PendingVideoCandidate,
        fixture: Boolean,
        sourceCurrent: () -> Boolean,
    ): Boolean {
        requireMain()
        val evaluation = evaluationOwner ?: return false
        if (!com.easysavevideo.app.BuildConfig.DEBUG || !evaluation.active() || !sourceCurrent() ||
            !canAct() || !foreground || privateMode || controller !== ordinaryController) return false
        val tab = state.selectedTab?.takeIf { !it.incognito } ?: return false
        val address = BrowserInputPolicy.address(candidate.canonicalPageUrl) ?: return false
        if (!touched() || !sourceCurrent()) return false
        val revision = interactionRevision
        val request = ordinaryController.beginNavigation(tab.context.tabId, address, operation())
        return loadOwned(request, continuation = {
            sourceCurrent() && interactionRevision == revision && ordinaryController.isCurrent(request)
        }, evaluationAdmission = { view -> evaluation.opened(candidate, fixture, request, view) })
    }

    private var interactionRevision by mutableLongStateOf(0L)
    private val discoveryOrigins = DiscoveryOriginTracker()
    private var discoveryOrigin: DiscoveryOriginToken? = null
    private var discoveryNavigation: DiscoveryNavigationFence? = null
    private var discoveryNavigationGeneration = 0L
    val hasUserInteracted: Boolean get() = interactionRevision > 0
    /** Fences user-selected detection across tab switches, including switch-away-and-back. */
    val saveInspectionRevision: Long get() = interactionRevision

    /** Passive in-memory media cue readback for the currently active accepted document only. */
    internal fun observedMediaCues(
        context: BrowserContextRef,
        epoch: Long,
        documentRevision: Long,
    ): List<ObservedMediaCue> {
        requireMain()
        if (!canAct() || !foreground || !browserSurfaceAllowed()) return emptyList()
        val tab = state.selectedTab ?: return emptyList()
        if (tab.context != context || tab.epoch != epoch) return emptyList()
        val entry = authenticationEntry(context) ?: return emptyList()
        if (!entryLive(entry) || !isSelected(entry) || entry.suppressed ||
            entry.inspectionDocument.revision != documentRevision) return emptyList()
        return mediaCueStore.cues(context.tabId, epoch, documentRevision)
    }

    internal class TransientMediaProbeHandle internal constructor(
        val isLive: () -> Boolean,
        val complete: () -> Unit,
    )

    internal class TransientMediaProbeRegistry {
        internal class EntryHandle(
            val context: BrowserContextRef,
            private val onCancel: () -> Unit,
        ) {
            private val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
            fun isLive(): Boolean = !cancelled.get()
            fun cancel() {
                if (cancelled.compareAndSet(false, true)) {
                    try { onCancel() } catch (_: Exception) { }
                }
            }
        }

        private val active = java.util.concurrent.CopyOnWriteArraySet<EntryHandle>()

        fun register(context: BrowserContextRef, onCancel: () -> Unit): EntryHandle {
            val handle = EntryHandle(context, onCancel)
            active.add(handle)
            return handle
        }

        fun unregister(handle: EntryHandle) {
            active.remove(handle)
        }

        fun cancel(context: BrowserContextRef? = null) {
            if (active.isEmpty()) return
            for (handle in active) {
                if (context == null || handle.context == context) {
                    active.remove(handle)
                    handle.cancel()
                }
            }
        }

        internal fun activeCountForTest(): Int = active.size
    }

    private val transientMediaProbes = TransientMediaProbeRegistry()

    private fun cancelTransientMediaProbes(context: BrowserContextRef? = null) {
        transientMediaProbes.cancel(context)
    }

    internal fun registerTransientMediaProbe(
        context: BrowserContextRef,
        epoch: Long,
        documentRevision: Long,
        onCancel: () -> Unit,
    ): TransientMediaProbeHandle? {
        requireMain()
        if (!canAct() || !foreground || !browserSurfaceAllowed()) return null
        val tab = state.selectedTab ?: return null
        if (tab.context != context || tab.epoch != epoch) return null
        val entry = authenticationEntry(context) ?: return null
        if (!entryLive(entry) || !isSelected(entry) || entry.suppressed ||
            entry.inspectionDocument.revision != documentRevision) return null
        val session = entry.session
        if (session == null) {
            val registered = transientMediaProbes.register(context, onCancel)
            return TransientMediaProbeHandle(
                isLive = { registered.isLive() },
                complete = { transientMediaProbes.unregister(registered) },
            )
        }
        val lease = entry.lease?.takeIf { it.isLive() && it === privateLease && privateRuntime.owns(session) }
            ?: return null
        val registered = transientMediaProbes.register(context, onCancel)
        val registration = lease.register(PrivateWorkKind.NETWORK_CANCEL) {
            transientMediaProbes.unregister(registered)
            registered.cancel()
        }
        if (registration == null) {
            transientMediaProbes.unregister(registered)
            return null
        }
        if (!registration.startQueued { true }) {
            transientMediaProbes.unregister(registered)
            registration.complete()
            return null
        }
        return TransientMediaProbeHandle(
            isLive = { registered.isLive() },
            complete = {
                transientMediaProbes.unregister(registered)
                registration.complete()
            },
        )
    }

    /** Only a host-accepted live document can authorize explicit media inspection. */
    internal fun saveInspectionPage(): SaveInspectionPage? {
        requireMain()
        val tab = state.selectedTab ?: return null
        val entry = entries[tab.context.tabId] ?: return null
        if (!canAct() || !foreground || !browserSurfaceAllowed() || !isSelected(entry) || entry.context != tab.context || entry.suppressed ||
            current(entry) == null || entry.admission?.hasStarted() != true) return null
        return SaveInspectionPage(
            tab.context, tab.epoch, tab.loadState == BrowserLoadState.READY,
            entry.inspectionDocument.address, entry.currentUrl, entry.view, saveInspectionRevision,
            entry.inspectionDocument.revision, entry.currentTitle ?: tab.title,
        )
    }

    internal fun pageSaveInspectionSource(page: SaveInspectionPage): PageSaveInspectionSource? {
        requireMain()
        val entry = entries[page.context.tabId]?.takeIf { entryLive(it) && it.view === page.viewIdentity } ?: return null
        val expectedUrl = page.pageUrl
        val isPrivate = entry.session != null
        val privateSessionOwner = entry.session
        return object : PageSaveInspectionSource {
            override val javaScriptEnabled: Boolean get() = settings.javaScriptEnabled
            override fun currentUrl(): String? = entry.currentUrl
            override fun evaluateSaveScript(callback: (String?) -> Unit) {
                var remaining = 2
                var scriptPayload: String? = null
                fun finishIfReady() {
                    if (--remaining == 0) callback(scriptPayload)
                }
                geckoOwner.bridge.inspectPageSave(entry.geckoSession) { payload ->
                    scriptPayload = payload
                    finishIfReady()
                }
                if (expectedUrl != null) {
                    geckoOwner.bridge.queryCookies(expectedUrl, isPrivate) { cookieHeader ->
                        if (entryLive(entry) && entry.currentUrl == expectedUrl) {
                            if (privateSessionOwner != null && privateSessionOwner.isLive()) {
                                privateRuntime.recordCookie(privateSessionOwner, expectedUrl, cookieHeader)
                            } else if (privateSessionOwner == null) {
                                val origin = BrowserInputPolicy.origin(expectedUrl)
                                if (origin != null) {
                                    if (cookieHeader.isNullOrBlank()) entry.originCookies.remove(origin)
                                    else entry.originCookies[origin] = cookieHeader
                                }
                            }
                        }
                        finishIfReady()
                    }
                } else {
                    finishIfReady()
                }
            }
        }
    }

    internal fun ordinarySameOriginCookie(sourceUrl: String): String? {
        requireMain()
        if (isPrivateMode) return null
        val page = state.selectedTab ?: return null
        val entry = entries[page.context.tabId] ?: return null
        val pageUrl = page.address?.value ?: return null
        val sourceOrigin = BrowserInputPolicy.origin(sourceUrl) ?: return null
        if (page.loadState != BrowserLoadState.READY || entry.currentUrl != pageUrl ||
            BrowserInputPolicy.origin(pageUrl) != sourceOrigin) return null
        return entry.originCookies[sourceOrigin]
    }

    internal fun userAgentString(): String = geckoOwner.defaultUserAgent

    /** Availability inspection must not touch the access-order View LRU. */
    private fun authenticationEntry(context: BrowserContextRef): Entry? =
        entries.entries.firstOrNull { it.key == context.tabId }?.value?.takeIf { it.context == context }

    /** Process-local document identity, never reconstructed from a URL or persisted tab. */
    private fun authenticationDocument(context: BrowserContextRef): AuthenticationOriginDocument? {
        val tab = state.tabs.singleOrNull { it.context == context } ?: return null
        val entry = authenticationEntry(context) ?: return null
        val request = entry.request ?: return null
        val address = entry.inspectionDocument.address ?: return null
        if (!canAct() || !foreground || !platformAvailable || !entryLive(entry) || entry.owner !== controller || entry.context != context || entry.suppressed ||
            request.context != context || !entry.owner.isCurrent(request) ||
            entry.admission?.hasStarted() != true || address != entry.currentUrl) return null
        return AuthenticationOriginDocument(
            context, tab.epoch, entry.inspectionDocument.revision,
            entry, entry.view, address, tab.loadState == BrowserLoadState.READY, tab.incognito,
        )
    }

    /**
     * Issues a fresh normal-browsing transition claim; never creates/loads a View or inspects page
     * text/cookies. Callers reserve/cover the root and bind this claim before attaching private Views.
     */
    internal fun capturePrivateBrowsingPresentation(): PrivateBrowsingPresentationClaim? {
        requireMain()
        return try {
            privateBrowsingPresentationIdentity(PrivateBrowsingPresentationKind.BROWSER)?.let { PrivateBrowsingPresentationClaim(it) }?.also {
                issuedPrivatePresentation = it
            }
        } catch (_: Exception) { null }
    }

    /** A private app route may show its protected Compose shell, never an attached browser View. */
    internal fun capturePrivateApplicationPresentation(): PrivateBrowsingPresentationClaim? {
        requireMain()
        return try {
            privateBrowsingPresentationIdentity(PrivateBrowsingPresentationKind.APPLICATION)?.let { PrivateBrowsingPresentationClaim(it) }?.also {
                issuedPrivatePresentation = it
            }
        } catch (_: Exception) { null }
    }

    private fun privateBrowsingPresentationIdentity(kind: PrivateBrowsingPresentationKind): PrivateBrowsingPresentationIdentity? {
        if (closed || closing || openingPrivate || transitioning || retiringPrivate || privacyBlocked ||
            !privateMode || !foreground || !platformAvailable) return null
        if ((kind == PrivateBrowsingPresentationKind.BROWSER) != browserSurfaceAllowed()) return null
        val session = privateSession ?: return null
        val lease = privateLease?.takeIf { it.isLive() && privateRuntime.owns(session) } ?: return null
        val owner = privateController
        val tab = owner.state.selectedTab ?: return null
        if (!tab.incognito || state.selectedTab?.context != tab.context || state.selectedTab?.epoch != tab.epoch) return null
        val entry = authenticationEntry(tab.context)
        val fullscreen = fullScreenView
        if (kind == PrivateBrowsingPresentationKind.APPLICATION && fullscreen != null) return null
        val renderedContent = privateBrowsingRenderedContent(
            tab.loadState, entry != null,
            tab.address != null, fullscreen != null,
        ) ?: return null
        if (entry != null && (!entryLive(entry) || !isSelected(entry) || entry.owner !== owner ||
                entry.session !== session || entry.lease !== lease)) return null
        if (fullscreen != null && fullscreenOwner !== entry) return null
        val errorShell = renderedContent == PrivateBrowsingRenderedContent.ERROR_SHELL
        return PrivateBrowsingPresentationIdentity(
            session, lease, owner, entry ?: tab.context,
            tab.context, tab.epoch, interactionRevision, privatePresentationGeneration,
            entry?.captureDocumentIdentity, entry?.jsDocument, entry?.view, fullscreen, kind,
            renderedContent, tab.loadState.takeIf { errorShell }, tab.error?.code.takeIf { errorShell },
        )
    }

    private fun privateBrowsingIdentityCurrent(claim: PrivateBrowsingPresentationClaim): Boolean =
        privateBrowsingPresentationIdentity(claim.kind)?.let(claim.identity::sameAs) == true

    /**
     * Short read-only main-thread predicate. Does not touch the access-order LRU, create/load pages,
     * inspect URLs/cookies, reenter commands, or require media inspection to have reached READY.
     */
    internal fun isPrivateBrowsingPresentationCurrent(claim: PrivateBrowsingPresentationClaim): Boolean {
        requireMain()
        return try {
            privateBrowsingIdentityCurrent(claim) && privateViews.keys.toList().all { view ->
                view === claim.webView || (view.parent == null && privateRuntime.isMuted(view))
            }
        } catch (_: Exception) { false }
    }

    internal fun bindPrivatePresentationInput(claim: PrivateBrowsingPresentationClaim): Boolean {
        requireMain()
        val binding = privatePresentationBinding ?: return false
        return try {
            if (!privateBrowsingIdentityCurrent(claim) ||
                (binding.inputLifetime.isAdmitted && boundPrivatePresentation !== claim)) return false
            val session = privateSession ?: return false
            privateViews.keys.toList().forEach { view ->
                if (view !== claim.webView) privateRuntime.revokeViewInput(view)
                privateRuntime.mute(view)
            }
            (claim.webView as? GeckoView)?.let { privateRuntime.bindViewInput(session, it, claim.presentationIdentity) }
            if (!privateBrowsingIdentityCurrent(claim)) {
                (claim.webView as? GeckoView)?.let(privateRuntime::revokeViewInput)
                false
            } else { boundPrivatePresentation = claim; true }
        } catch (_: Exception) { blockPrivateExposure(); false }
    }

    internal fun beforePrivateViewAttachment(view: View): Boolean {
        requireMain()
        val binding = privatePresentationBinding ?: return false
        val claim = boundPrivatePresentation ?: return false
        val webView = claim.webView as? GeckoView ?: return false
        fun attachmentCurrent(): Boolean = view.parent == null && privateViewAttachmentAllowed(
            claim, boundPrivatePresentation, view, binding.isCovered(), binding.inputLifetime.isAdmitted,
            privateBrowsingIdentityCurrent(claim),
        )
        return try {
            if (!attachmentCurrent()) return false
            val session = privateSession ?: return false
            privateRuntime.mute(webView)
            if (!attachmentCurrent()) return false
            privateRuntime.bindViewInput(session, webView, claim.presentationIdentity)
            if (!attachmentCurrent()) {
                privateRuntime.revokeViewInput(webView)
                false
            } else true
        } catch (_: Exception) { blockPrivateExposure(); false }
    }

    internal fun readPrivateOrdinaryDeparture(): PrivateHostOrdinaryDepartureReadback {
        requireMain()
        return try {
            val ordinary = !closed && !closing && !openingPrivate && !transitioning && !retiringPrivate &&
                !privacyBlocked && !privateMode && controller === ordinaryController &&
                state.selectedTab?.context == ordinaryController.state.selectedTab?.context &&
                state.selectedTab?.epoch == ordinaryController.state.selectedTab?.epoch
            val views = privateViews.keys.toList()
            val detached = !privateReleaseFailed && fullScreenView == null && fullscreenOwner == null &&
                views.all { it.parent == null && privateRuntime.isMuted(it) } &&
                quarantinedViews.none { it in privateViews }
            val oldClaim = issuedPrivatePresentation
            val retired = boundPrivatePresentation == null &&
                privatePresentationBinding?.inputLifetime?.isAdmitted != true &&
                (oldClaim == null || oldClaim.identity.hostGeneration !== privatePresentationGeneration) &&
                views.none(privateRuntime::hasViewInputBinding) && jsDialog == null &&
                fileChoice == null && !pickerInFlight
            PrivateHostOrdinaryDepartureReadback(ordinary, detached, retired)
        } catch (_: Exception) { PrivateHostOrdinaryDepartureReadback(false, false, false) }
    }

    internal fun capturePrivateCaptureTarget(): PrivateCaptureTarget? {
        requireMain()
        return try { capturePrivateCaptureTargetChecked() } catch (_: Exception) { null }
    }

    private fun capturePrivateCaptureTargetChecked(): PrivateCaptureTarget? {
        val page = saveInspectionPage()?.takeIf { it.isUsable() } ?: return null
        val entry = authenticationEntry(page.context) ?: return null
        val session = entry.session ?: return null
        if (!isSelected(entry) || !entryLive(entry) || !privateMode || !browserSurfaceAllowed() ||
            fullScreenView != null || pickerInFlight || fileChoice != null || jsDialog != null) return null
        return PrivateCaptureTarget(session, entry, entry.captureDocumentIdentity, entry.view)
    }

    internal fun isPrivateCaptureTargetCurrent(target: PrivateCaptureTarget): Boolean {
        requireMain()
        return try { isPrivateCaptureTargetCurrentChecked(target) } catch (_: Exception) { false }
    }

    private fun isPrivateCaptureTargetCurrentChecked(target: PrivateCaptureTarget): Boolean {
        val entry = target.tabIdentity as? Entry ?: return false
        if (closed || closing || openingPrivate || transitioning || retiringPrivate || privacyBlocked ||
            !privateMode || !foreground || !entryLive(entry) || !isSelected(entry) ||
            entry.session !== target.session || entry.view !== target.viewIdentity ||
            entry.captureDocumentIdentity !== target.documentIdentity || current(entry) == null || entry.suppressed ||
            fullScreenView != null || pickerInFlight || fileChoice != null || jsDialog != null) return false
        val tab = entry.owner.state.selectedTab ?: return false
        return tab.loadState == BrowserLoadState.READY && entry.admission?.hasStarted() == true &&
            entry.inspectionDocument.address != null && entry.inspectionDocument.address == entry.currentUrl
    }

    private fun invalidateDocumentAuthority(entry: Entry) {
        evaluationOwner?.documentInvalidated(entry.view)
        if (entry.session != null && isSelected(entry)) revokePrivatePresentationInput()
        else if (entry.session != null) privateRuntime.revokeViewInput(entry.view)
        entry.captureDocumentIdentity = Any()
        entry.inspectionDocument.started(); authenticationDocuments.invalidate(entry)
        cancelTransientMediaProbes(entry.context)
        entry.activeCueScope = null; entry.challengeScope = null; mediaCueStore.clearTab(entry.context.tabId)
        entry.originCookies.clear()
        entry.session?.takeIf { it.isLive() }?.let(privateRuntime::clearCookies)
    }

    internal fun captureSaveRequestContext(selection: PageSaveSelection, source: String): BrowserSaveRequestContext? {
        requireMain()
        return try { captureSaveRequestContextChecked(selection, source) } catch (_: Exception) { null }
    }

    private fun captureSaveRequestContextChecked(selection: PageSaveSelection, source: String): BrowserSaveRequestContext? {
        if (!selection.candidates.any { it.url.value == source && it.supported && !it.protected }) return null
        if (BrowserInputPolicy.address(source)?.value != source || Uri.parse(source).scheme != "https") return null
        val page = saveInspectionPage() ?: return null
        if (!selection.isCurrent() || !page.isUsable() || page.context != selection.context ||
            page.epoch != selection.epoch || page.pageUrl != selection.pageUrl) return null
        val entry = authenticationEntry(selection.context) ?: return null
        if (page.viewIdentity !== entry.view || page.documentRevision != entry.inspectionDocument.revision) return null
        val document = entry.inspectionDocument.revision
        val revision = page.revision
        val session = entry.session
        val lease = if (session != null) entry.lease?.takeIf { it.isLive() && it === privateLease && privateRuntime.owns(session) } ?: return null else null
        fun valid() = canAct() && foreground && browserSurfaceAllowed() && selection.isCurrent() && isSelected(entry) && current(entry) != null &&
            !entry.suppressed && entry.admission?.hasStarted() == true && entry.inspectionDocument.address == selection.pageUrl &&
            entries[selection.context.tabId] === entry &&
            state.selectedTab?.context == selection.context && state.selectedTab?.epoch == selection.epoch &&
            interactionRevision == revision && entry.inspectionDocument.revision == document && entry.currentUrl == selection.pageUrl &&
            (session == null || (privateSession === session && lease?.isLive() == true && privateRuntime.owns(session)))
        if (!valid()) return null
        return try {
            val sourceOrigin = BrowserInputPolicy.origin(source)
            val sameOrigin = sourceOrigin != null && sourceOrigin == BrowserInputPolicy.origin(selection.pageUrl)
            val cookie = if (!sameOrigin) null else if (session != null) privateRuntime.cookie(session, source)
            else entry.originCookies[sourceOrigin]
            val agent = userAgentString()
            val matchingCue = mediaCueStore.cues(selection.context.tabId, selection.epoch, document)
                .firstOrNull { it.url.substringBefore('#') == source }
            val candidate = selection.candidates.firstOrNull { it.url.value == source }
            val referer = DocumentMediaCueStore.sanitizePublicHttpsReferer(matchingCue?.referer)
                ?: DocumentMediaCueStore.sanitizePublicHttpsReferer(candidate?.referer)
                ?: DocumentMediaCueStore.sanitizePublicHttpsReferer(selection.pageUrl)
            val origin = DocumentMediaCueStore.sanitizePublicHttpsOrigin(matchingCue?.origin)
                ?: DocumentMediaCueStore.sanitizePublicHttpsOrigin(candidate?.origin)
            if (!valid()) null else {
                val resume = if (session != null && lease != null) retainedPrivateRequestAuthority(
                    entry, session, lease, source, selection.pageUrl, document, selection.epoch, referer, origin,
                ) else null
                BrowserSaveRequestContext(
                    if (lease == null) BrowserSavePartition.Ordinary else BrowserSavePartition.Private(lease),
                    cookie, agent, resume, referer, origin,
                )
            }
        } catch (_: Exception) { null }
    }

    /** Initial exact candidate checks have already succeeded. Never accepts a replacement source URL. */
    private fun retainedPrivateRequestAuthority(
        entry: Entry, session: PrivateBrowsingSession, lease: PrivateSessionLease,
        source: String, pageAddress: String, document: Long, epoch: Long,
        referer: String? = null, origin: String? = null,
    ): BrowserSaveResumeAuthority {
        lateinit var authority: BrowserSaveResumeAuthority
        authority = BrowserSaveResumeAuthority {
            requireMain()
            fun valid() = canAct() && foreground && privateMode && isSelected(entry) && entryLive(entry) &&
                entry.session === session && privateSession === session && entry.lease === lease && privateLease === lease &&
                lease.isLive() && privateRuntime.owns(session) && current(entry) != null && !entry.suppressed &&
                entry.owner.state.selectedTab?.epoch == epoch && entry.owner.state.selectedTab?.loadState == BrowserLoadState.READY &&
                entry.inspectionDocument.revision == document && entry.inspectionDocument.address == pageAddress && entry.currentUrl == pageAddress &&
                entry.admission?.hasStarted() == true && fileChoice == null && !pickerInFlight && jsDialog == null && fullScreenView == null
            if (!valid()) null else {
                val sameOrigin = BrowserInputPolicy.origin(source) == BrowserInputPolicy.origin(pageAddress)
                val cookie = if (sameOrigin) privateRuntime.cookie(session, source) else null
                val agent = userAgentString()
                if (!valid()) null else BrowserSaveRequestContext(
                    BrowserSavePartition.Private(lease), cookie, agent, authority, referer, origin,
                )
            }
        }
        return authority
    }

    internal fun captureAuthenticationOrigin(selection: PageSaveSelection, source: String): AuthenticationOriginToken? {
        requireMain()
        val page = saveInspectionPage() ?: return null
        if (!selection.isCurrent() || !page.isUsable() || page.context != selection.context ||
            page.epoch != selection.epoch || page.pageUrl != selection.pageUrl) return null
        val document = authenticationDocument(selection.context) ?: return null
        return authenticationDocuments.capture(document, source)
    }

    internal fun canSelectAuthenticationOrigin(token: AuthenticationOriginToken): Boolean {
        requireMain()
        if (!canAct() || !foreground || !platformAvailable || !browserCommandAllowed() ||
            pickerInFlight || fileChoice != null || jsDialog != null || fullScreenView != null) return false
        val context = authenticationDocuments.context(token) ?: return false
        val document = authenticationDocument(context) ?: return false
        return authenticationDocuments.resolve(token, document)
    }

    /** Explicit selection of an already-live entry only. Never restore history or create a View. */
    internal fun selectAuthenticationOrigin(token: AuthenticationOriginToken, expectedBrowserRevision: Long): Boolean {
        requireMain()
        if (!authenticationOriginInteractionCurrent(expectedBrowserRevision, interactionRevision)) return false
        if (!canSelectAuthenticationOrigin(token)) return false
        val context = authenticationDocuments.context(token) ?: return false
        val entry = authenticationEntry(context) ?: return false
        if (state.selectedTab?.context == context) return true
        if (!touched()) return false
        val selectionRevision = interactionRevision
        if (!leaveCurrentTab()) return false
        if (!authenticationOriginInteractionCurrent(selectionRevision, interactionRevision) ||
            !canSelectAuthenticationOrigin(token) || authenticationEntry(context) !== entry) return false
        if (entry.owner !== controller || !entry.owner.selectTab(context.tabId)) return false
        entry.geckoSession.setActive(true)
        publish()
        return state.selectedTab?.context == context
    }

    private val timeout = object : Runnable {
        override fun run() {
            if (closed) return
            discoveryOrigins.pruneExpired()
            val now = System.currentTimeMillis()
            evaluationOwner?.prune()
            entries.values.toList().forEach { entry ->
                if (entry.pendingNavFromCommittedUrl != null &&
                    entry.admission?.hasStarted() != true &&
                    entry.loadProgress == 0 &&
                    (entry.activeMediaSession != null ||
                        fullscreenOwner === entry ||
                        (entry.pendingNavStartedAtMillis > 0L && now - entry.pendingNavStartedAtMillis >= 4_000L))
                ) {
                    recoverAbortedNavigationToCommittedDocument(entry)
                }
                promoteLoadedDocumentIfLive(entry)
                val req = current(entry)
                if (req != null &&
                    !req.operation.cancelToken.isCancelled &&
                    now < req.operation.deadlineEpochMillis &&
                    req.operation.deadlineEpochMillis - now <= 5_000L &&
                    entryLive(entry) &&
                    !entry.suppressed &&
                    (entry.locationCommittedAtMillis > 0L ||
                        entry.domInteractiveAtMillis > 0L ||
                        entry.activeMediaSession != null ||
                        fullscreenOwner === entry)
                ) {
                    verifiedMainAddress(entry, entry.currentUrl)?.let { liveAddr ->
                        val adm = entry.admission
                        if (adm != null) {
                            if (!adm.hasStarted()) {
                                adm.allowRedirect(liveAddr.value)
                                adm.onStarted(liveAddr.value)
                            } else if (!adm.accepts(liveAddr.value)) {
                                adm.updateStarted(liveAddr.value)
                            }
                        }
                        entry.settleLoadedIfReady?.invoke()
                    }
                }
            }
            val expired = ordinaryController.expireOperations(now) + privateController.expireOperations(now)
            expired.forEach(::stop)
            if (expired.isNotEmpty()) publish()
            handler.postDelayed(this, 1_000)
        }
    }

    private var historyPurgeSubscription: AutoCloseable? = null

    init {
        geckoOwner.warmUp()
        privateRuntime.recover()
        newTab(userAction = false)
        historyPurgeSubscription = ordinaryHistory?.addPurgeListener { event ->
            handleOrdinaryHistoryPurge(event)
        }
        handler.postDelayed(timeout, 1_000)
    }

    class FileChoice internal constructor(
        internal val context: BrowserContextRef,
        internal val epoch: Long,
        val origin: String,
        val acceptTypes: Array<String>,
        val multiple: Boolean,
        internal val onResult: (Array<Uri>?) -> Unit,
    )

    fun restore(checkpoint: BrowserSessionCheckpoint?) {
        requireMain()
        if (checkpoint == null || hasUserInteracted || !canAct() || privateMode) return
        if (ordinaryHistory?.state?.let { it.ready && it.items.isEmpty() } == true) {
            clearOrdinaryBrowsingSession()
            return
        }
        invalidateDiscoveryOrigin(); challengeThirdPartyCookieHint = false
        ordinaryController.state.tabs.map { it.context.tabId }.forEach { id -> ordinaryController.closeTab(id)?.let(::destroy) }
        ordinaryController.restore(checkpoint) { UUID.randomUUID().toString() }
        if (ordinaryController.state.tabs.isEmpty()) newTab(userAction = false)
        publish(persist = false)
    }

    fun newTab(userAction: Boolean = true) {
        requireMain(); if (!canAct()) return
        val owner = controller
        if (owner.state.tabs.size >= 12) { notice = BrowserNotice.Resource(com.easysavevideo.app.R.string.br7_tab_limit); return }
        if (userAction && !touched()) return
        if (!leaveCurrentTab() || owner !== controller || !canAct()) return
        challengeThirdPartyCookieHint = false
        owner.openTab(UUID.randomUUID().toString(), UUID.randomUUID().toString(), incognito = privateMode)
        publish()
    }

    fun selectTab(id: String) {
        requireMain(); if (!canAct() || id == state.selectedTabId) return
        val owner = controller
        if (owner.state.tabs.none { it.context.tabId == id } || !touched() || !leaveCurrentTab() || owner !== controller) return
        if (owner.selectTab(id)) {
            challengeThirdPartyCookieHint = false
            owner.state.selectedTab?.let { tab -> if (!tab.incognito && id in history) ensureEntry(tab.context) }
            publish(); resumeSelectedView(allowRehydrate = true)
        }
    }

    fun closeTab(id: String) {
        requireMain(); if (!canAct()) return
        val owner = controller
        if (owner.state.tabs.none { it.context.tabId == id } || !touched() || !dismissTransientUi() || owner !== controller) return
        val wasSelected = state.selectedTabId == id
        cancelTransientMediaProbes()
        owner.closeTab(id)?.let(::destroy)
        if (!canAct()) return
        if (wasSelected) { challengeThirdPartyCookieHint = false }
        if (owner.state.tabs.isEmpty()) { if (privateMode) exitPrivateSession() else newTab(userAction = false) }
        publish(); resumeSelectedView(allowRehydrate = true)
    }

    private var pendingNextNavigateListFloor = false

    private fun prepareListFloorForNextNavigation() {
        pendingNextNavigateListFloor = true
    }

    /** Opens a URL clicked from a discovery/Mode-2 list card so Back returns to the list instead of an earlier card. */
    fun navigateFromList(input: String) {
        pendingNextNavigateListFloor = false
        navigateInternal(input, listFloorAnchor = true)
    }

    fun navigate(input: String) {
        val anchorFloor = pendingNextNavigateListFloor
        pendingNextNavigateListFloor = false
        navigateInternal(input, listFloorAnchor = anchorFloor)
    }

    private fun navigateInternal(input: String, listFloorAnchor: Boolean) {
        requireMain(); if (!canAct()) return
        val address = BrowserInputPolicy.address(input, allowBareHost = true)
        if (address == null) { notice = BrowserNotice.Resource(com.easysavevideo.app.R.string.br7_invalid_address); return }
        val owner = controller
        val tab = owner.state.selectedTab ?: return
        if (!touched() || owner !== controller || owner.state.selectedTab?.context != tab.context) return
        if (listFloorAnchor && owner === ordinaryController) {
            history.remove(tab.context.tabId)
        }
        entries[tab.context.tabId]?.takeIf { it.session == null && entryLive(it) }?.let { entry ->
            entry.preListSessionState = null
            entry.backFloorMinIndex = null
            entry.awaitingListLanding = false
            entry.listLandingPageStopped = false
            entry.inTabBackStack.clear()
            entry.pendingBackTargetUrl = null
            entry.preStartOriginUrl = null
            if (listFloorAnchor && owner === ordinaryController) {
                // Wipe prior list-card history before load() recreates the session so Page 1 cannot flash or remain in back history.
                history.remove(tab.context.tabId)
                entry.lastSessionState = null
                entry.rawCanGoBack = false
                entry.canGoForward = false
            }
        }
        load(owner.beginNavigation(tab.context.tabId, address, operation()))
        if (owner === ordinaryController) {
            entries[tab.context.tabId]?.takeIf { it.session == null && entryLive(it) }?.let { fresh ->
                fresh.inTabBackStack.clear()
                fresh.pendingBackTargetUrl = null
                fresh.preStartOriginUrl = null
                fresh.lastUserTouchAtMillis = 0L
                fresh.userNavigatedInSession = false
                if (listFloorAnchor) {
                    fresh.preListSessionState = null
                    fresh.backFloorMinIndex = 0
                    fresh.awaitingListLanding = true
                    fresh.listLandingPageStopped = false
                } else {
                    fresh.preListSessionState = null
                    fresh.backFloorMinIndex = null
                    fresh.awaitingListLanding = false
                    fresh.listLandingPageStopped = false
                }
            }
        }
    }

    private var openingOrdinaryAddress = false

    /** Explicit Discovery address admission; never changes mode or creates card/Seen authority. */
    internal fun openOrdinaryAddress(
        input: String, expectedContext: BrowserContextRef,
        expectedEpoch: Long, expectedInteractionRevision: Long, sourceCurrent: () -> Boolean,
    ): Boolean {
        requireMain()
        if (openingOrdinaryAddress) return false
        openingOrdinaryAddress = true
        try {
            fun sourceAllowed(): Boolean = sourceCurrent() && canAct() && foreground && browserCommandAllowed() &&
                !privateMode && controller === ordinaryController &&
                ordinaryController.state.selectedTab?.let { !it.incognito && it.context == expectedContext } == true
            if (!sourceAllowed() || ordinaryController.state.selectedTab?.epoch != expectedEpoch ||
                interactionRevision != expectedInteractionRevision) return false
            if (input.length > 8192 || input.any { it.code < 32 || it.code == 127 }) return false
            val address = BrowserInputPolicy.address(input, allowBareHost = true) ?: return false
            if (!touched()) return false
            val acceptedRevision = interactionRevision
            if (!sourceAllowed() || interactionRevision != acceptedRevision ||
                ordinaryController.state.selectedTab?.epoch != expectedEpoch) return false
            history.remove(expectedContext.tabId)
            entries[expectedContext.tabId]?.let {
                it.preListSessionState = null
                it.backFloorMinIndex = null
                it.awaitingListLanding = false
                it.listLandingPageStopped = false
                it.inTabBackStack.clear()
                it.pendingBackTargetUrl = null
                it.preStartOriginUrl = null
                it.lastSessionState = null
                it.rawCanGoBack = false
                it.canGoForward = false
            }
            val request = ordinaryController.beginNavigation(expectedContext.tabId, address, operation())
            return loadOwned(request, continuation = {
                sourceAllowed() && interactionRevision == acceptedRevision && ordinaryController.isCurrent(request)
            }).also { accepted ->
                if (accepted) {
                    entries[expectedContext.tabId]?.takeIf { it.session == null && entryLive(it) }?.let { fresh ->
                        fresh.inTabBackStack.clear()
                        fresh.pendingBackTargetUrl = null
                        fresh.preStartOriginUrl = null
                        fresh.lastUserTouchAtMillis = 0L
                        fresh.userNavigatedInSession = false
                        fresh.preListSessionState = null
                        fresh.backFloorMinIndex = 0
                        fresh.awaitingListLanding = true
                        fresh.listLandingPageStopped = false
                    }
                }
            }
        } catch (_: Exception) { return false } finally { openingOrdinaryAddress = false }
    }

    /** A history row opens only in the selected ordinary session, without changing its mode. */
    fun openOrdinaryHistory(address: String): Boolean {
        requireMain()
        if (!canAct() || privateMode || !foreground || !browserCommandAllowed() || !browserSurfaceAllowed() || state.selectedTab?.incognito != false ||
            BrowserInputPolicy.address(address)?.value != address) return false
        navigate(address)
        val tab = state.selectedTab ?: return false
        val entry = entries[tab.context.tabId] ?: return false
        return !closed && !tab.incognito && tab.loadState == BrowserLoadState.LOADING &&
            tab.address?.value == address && entry.context == tab.context && !entry.suppressed && current(entry) != null
    }

    /** Snapshot identity is revalidated synchronously on the explicit add click. No storage or load. */
    fun bookmarkPage(): BookmarkPageToken? {
        requireMain()
        val tab = state.selectedTab ?: return null
        val entry = entries[tab.context.tabId] ?: return null
        if (!canAct() || entry.session != null || !isSelected(entry) || current(entry) == null) return null
        return BookmarkPolicy.capture(
            tab, entry.currentUrl, entry.bookmarkAddress, entry.currentTitle,
            interactionRevision, bookmarkNavigationRevision, !closed && foreground,
        )
    }

    fun acceptBookmarkPage(expected: BookmarkPageToken?): BookmarkPageToken? =
        BookmarkPolicy.accept(expected, bookmarkPage())

    private fun handleOrdinaryHistoryPurge(event: HistoryPurgeEvent) {
        when (event) {
            HistoryPurgeEvent.ClearedAll -> clearOrdinaryBrowsingSession()
            is HistoryPurgeEvent.RemovedItem -> purgeRemovedOrdinaryHistoryAddress(event.address)
        }
    }

    /**
     * Completely resets all open ordinary tabs, live WebView sessions, back/forward state,
     * and persisted tab checkpoint when the user clears all browsing history.
     */
    internal fun clearOrdinaryBrowsingSession() {
        requireMain()
        if (closed || closing) return
        invalidateDiscoveryOrigin()
        if (!privateMode) {
            challengeThirdPartyCookieHint = false
            cancelTransientMediaProbes()
            if (fullScreenView != null) {
                try { hideFullscreen() } catch (_: Exception) { }
            }
        }
        history.clear()
        ordinaryController.state.tabs.map { it.context.tabId }.forEach { id ->
            ordinaryController.closeTab(id)?.let(::destroy)
        }
        if (ordinaryController.state.tabs.isEmpty()) {
            ordinaryController.openTab(UUID.randomUUID().toString(), UUID.randomUUID().toString(), incognito = false)
        }
        interactionChanged()
        publish(persist = true)
    }

    /**
     * Scrubs a single deleted history URL from open ordinary tabs, in-tab back stacks,
     * serialized GeckoSession states, and persisted checkpoints so "Return to Page" or Back cannot resurrect it.
     */
    internal fun purgeRemovedOrdinaryHistoryAddress(removedAddress: String) {
        requireMain()
        if (closed || closing) return
        val normalizedRemoved = DownloadedPageUrlNormalizer.normalize(removedAddress) ?: removedAddress.trim().trimEnd('/')
        fun matchesRemoved(candidate: String?): Boolean {
            if (candidate.isNullOrBlank()) return false
            val normCand = DownloadedPageUrlNormalizer.normalize(candidate) ?: candidate.trim().trimEnd('/')
            return normCand == normalizedRemoved || candidate.trim().trimEnd('/') == removedAddress.trim().trimEnd('/')
        }

        var changedAny = false
        val tabsSnapshot = ordinaryController.state.tabs.toList()
        for (tab in tabsSnapshot) {
            val tabId = tab.context.tabId
            val liveEntry = entries[tabId]?.takeIf { it.session == null }
            if (matchesRemoved(tab.address?.value) || matchesRemoved(liveEntry?.currentUrl)) {
                if (tabId == ordinaryController.state.selectedTabId && !privateMode) {
                    challengeThirdPartyCookieHint = false
                    if (fullScreenView != null) {
                        try { hideFullscreen() } catch (_: Exception) { }
                    }
                }
                history.remove(tabId)
                ordinaryController.closeTab(tabId)?.let(::destroy)
                changedAny = true
                continue
            }
            if (liveEntry != null) {
                val removedFromStack = liveEntry.inTabBackStack.removeAll { matchesRemoved(it) }
                val sessionSerialized = liveEntry.lastSessionState?.toString()
                val sessionMentions = sessionSerialized != null && (
                    removedAddress in sessionSerialized || normalizedRemoved in sessionSerialized
                    )
                if (removedFromStack || sessionMentions) {
                    if (sessionMentions) {
                        history.remove(tabId)
                        liveEntry.lastSessionState = null
                        liveEntry.rawCanGoBack = false
                        liveEntry.canGoForward = false
                    }
                    syncHistoryCapabilities(liveEntry)
                    changedAny = true
                }
            }
            val savedSerialized = history[tabId]
            if (savedSerialized != null && (removedAddress in savedSerialized || normalizedRemoved in savedSerialized)) {
                history.remove(tabId)
                changedAny = true
            }
        }
        if (ordinaryController.state.tabs.isEmpty()) {
            ordinaryController.openTab(UUID.randomUUID().toString(), UUID.randomUUID().toString(), incognito = false)
            changedAny = true
        }
        if (changedAny) {
            invalidateDiscoveryOrigin()
            interactionChanged()
            publish(persist = true)
            if (!privateMode) resumeSelectedView(allowRehydrate = true)
        }
    }

    /** Origin authority is process-local and never restored with tab addresses or history. */
    fun openDiscoveryResult(target: DiscoveryControlTarget, page: PageSnapshot, result: VideoSearchResult): Boolean {
        requireMain()
        if (!canAct() || privateMode || !foreground || !browserCommandAllowed() || state.selectedTab?.incognito == true ||
            !discoveryTargetMatchesPage(target, page, result)) return false
        prepareListFloorForNextNavigation()
        navigate(result.canonicalPageUrl)
        val tab = state.selectedTab ?: return false
        val entry = entries[tab.context.tabId] ?: return false
        if (closed || tab.incognito || tab.loadState != BrowserLoadState.LOADING ||
            tab.address?.value != result.canonicalPageUrl || current(entry) == null) return false
        dismissNotice()
        discoveryOrigin = discoveryOrigins.open(target, page, result, discoveryBrowserState(tab))
        if (discoveryOrigin != null) discoveryNavigation = DiscoveryNavigationFence(result.canonicalPageUrl)
        return true
    }

    fun captureSaveOrigin(): DiscoverySaveOriginHandle? {
        requireMain()
        val tab = state.selectedTab ?: return null
        val entry = entries[tab.context.tabId] ?: return null
        val token = discoveryOrigin ?: return null
        if (!canAct() || entry.session != null || !isSelected(entry) || tab.incognito || tab.loadState != BrowserLoadState.READY ||
            entry.currentUrl != tab.address?.value || discoveryNavigation?.accepts(entry.currentUrl) != true) return null
        val proof = discoveryOrigins.selectForSave(token, discoveryBrowserState(tab)) ?: return null
        return DiscoverySaveOriginHandle(discoveryOrigins, proof, onDiscoverySaveCompleted)
    }

    private fun discoveryBrowserState(tab: BrowserTab) = DiscoveryOriginBrowserState(
        tab.context, tab.epoch, discoveryNavigationGeneration, tab.incognito, !closed,
    )

    private fun invalidateDiscoveryOrigin() {
        discoveryNavigationGeneration++
        discoveryOrigins.invalidateAll(); discoveryOrigin = null; discoveryNavigation = null
    }

    override fun load(request: BrowserRequest) { loadOwned(request) }

    private fun loadOwned(
        request: BrowserRequest, historyPosition: Int? = null,
        continuation: (() -> Boolean)? = null, evaluationAdmission: ((Any) -> Boolean)? = null,
    ): Boolean {
        requireMain()
        val owner = ownerOf(request.context) ?: return false
        var capturedEntry: Entry? = null
        var accepted = false
        fun continuing(): Boolean = continuation?.invoke() != false && canAct() && owner.isCurrent(request)
        fun bound(entry: Entry): Boolean = continuing() && entryLive(entry) && entry.owner === owner &&
            current(entry) === request && (continuation == null ||
                entry.session == null && !entry.suppressed && isSelected(entry))
        try {
            if (!continuing()) return false
            val privateRequest = owner === privateController
            val displayed = owner === controller && owner.state.selectedTab?.context == request.context
            if (privateRequest && displayed && !preparePrivateNavigation()) return false
            if (displayed && !dismissTransientUi() || !owner.isCurrent(request)) return false
            if (continuation != null && !continuing()) return false
            if (displayed) { invalidateDiscoveryOrigin(); evaluationOwner?.invalidate(); challengeThirdPartyCookieHint = false }
            if (!browserCommandAllowed()) { fail(request, ErrorCode.POLICY_BLOCKED, owner = owner); return false }
            val entry = recreateEntry(request.context) ?: run { fail(request, ErrorCode.WEBVIEW_UNAVAILABLE, owner = owner); return false }
            capturedEntry = entry
            if (!entryLive(entry) || entry.owner !== owner || !owner.isCurrent(request)) return false
            if (continuation != null && !continuing()) return false
            val address = request.address ?: return false
            entry.request = request; entry.suppressed = false; entry.admission = NavigationAdmission(address.value)
            entry.historyPosition = historyPosition
            entry.currentTitle = null
            entry.loadProgress = 0
            entry.hasConfirmedMediaCue = false
            entry.locationCommittedAtMillis = 0L
            entry.domInteractiveAtMillis = 0L
            entry.lastCommittedUrl = null
            entry.pendingNavFromCommittedUrl = null
            entry.pendingNavStartedAtMillis = 0L
            entry.originCookies.clear()
            cancelTransientMediaProbes(entry.context)
            mediaCueStore.clearTab(entry.context.tabId)
            val cueScope = CueScope(entry.context.tabId, request.epoch, entry.inspectionDocument.revision, entry.session != null)
            entry.activeCueScope = cueScope
            entry.challengeScope = cueScope
            if (evaluationAdmission != null && !evaluationAdmission(entry.view)) return false
            try {
                entry.geckoSession.stop()
                if (current(entry) !== request) return false
                if (continuation != null && !bound(entry)) return false
                entry.historyRecorder?.controlledNavigationRequested()
                if (continuation != null && !bound(entry)) return false
                entry.geckoSession.loadUri(address.value)
            } catch (_: Exception) {
                if (entry.session != null) blockPrivateExposure()
                else fail(request, ErrorCode.WEBVIEW_UNAVAILABLE, owner = owner)
                if (continuation != null) return false
            }
            if (continuation != null && !bound(entry)) return false
            publish()
            if (entry.session == null) syncHistoryCapabilities(entry)
            accepted = if (continuation == null) true else bound(entry) &&
                owner.state.selectedTab?.loadState in setOf(BrowserLoadState.LOADING, BrowserLoadState.READY)
            return accepted
        } catch (failure: Exception) {
            if (continuation == null) throw failure
            return false
        } finally {
            if (continuation != null && !accepted) {
                val stopped = settleOrdinaryAddressRequest(owner, request) {
                    val entry = capturedEntry
                    if (entry != null && entryLive(entry) && entry.owner === owner &&
                        entries[request.context.tabId] === entry && entry.context == request.context &&
                        entry.request === request && owner.isCurrent(request)) entry.geckoSession.stop()
                }
                if (stopped) publish()
            }
        }
    }

    fun back(): Boolean {
        requireMain(); if (!canAct()) return false
        if (fullScreenView != null) {
            if (!touched()) return false
            hideFullscreen(); return true
        }
        return moveHistory(-1)
    }

    fun forward() { requireMain(); moveHistory(1) }

    private fun moveHistory(delta: Int): Boolean {
        if (!canAct()) return false
        val owner = controller
        val tab = owner.state.selectedTab ?: return false
        val old = entries[tab.context.tabId] ?: return false
        if (!entryLive(old) || !isSelected(old)) return false
        if (old.session != null) {
            val target = privateNavigation[tab.context.tabId]?.target(delta) ?: return false
            val address = BrowserInputPolicy.address(target.second) ?: return false
            if (!touched() || owner !== controller || !entryLive(old)) return false
            val request = owner.beginNavigation(tab.context.tabId, address, operation())
            loadOwned(request, target.first)
            return entries[tab.context.tabId]?.let { current(it) === request } == true
        }
        if ((delta < 0 && !effectiveCanGoBack(old)) || (delta > 0 && !old.canGoForward)) return false
        if (delta < 0 && !nativeGeckoCanGoBack(old)) {
            val targetBackUrl = old.inTabBackStack.lastOrNull() ?: return false
            val targetBackAddress = BrowserInputPolicy.address(targetBackUrl) ?: run {
                old.inTabBackStack.removeLast()
                syncHistoryCapabilities(old)
                return false
            }
            if (!touched() || !dismissTransientUi() || owner !== controller || !entryLive(old)) return false
            return navigateBackToUncommittedOrigin(owner, tab, old, targetBackAddress)
        }
        val sessionState = old.lastSessionState
        val floor = old.backFloorMinIndex
        val enforcePositiveFloor = delta < 0 && floor != null && floor > 0
        val targetIndex = sessionState?.let { it.currentIndex + delta }
        if (enforcePositiveFloor && targetIndex != null && targetIndex < floor!!) return false
        val sessionTargetUrl = if (sessionState != null && targetIndex != null && targetIndex in 0 until sessionState.size) {
            sessionState[targetIndex]?.uri
        } else null
        if (enforcePositiveFloor && sessionTargetUrl == null) return false
        val resolvedTargetUrl = sessionTargetUrl ?: if (delta < 0) old.inTabBackStack.lastOrNull() else null
        val target = resolvedTargetUrl?.let(BrowserInputPolicy::address)
        if (enforcePositiveFloor && target == null) return false
        if (!touched() || !dismissTransientUi() || owner !== controller || !entryLive(old)) return false
        val request = owner.beginHistoryNavigation(tab.context.tabId, operation())
        if (!entryLive(old) || !owner.isCurrent(request)) return false
        old.request = request
        old.suppressed = false
        old.admission = NavigationAdmission(target?.value)
        old.currentTitle = null
        old.loadProgress = 0
        old.hasConfirmedMediaCue = false
        old.locationCommittedAtMillis = 0L
        old.domInteractiveAtMillis = 0L
        old.lastCommittedUrl = null
        old.pendingNavFromCommittedUrl = null
        old.pendingNavStartedAtMillis = 0L
        if (delta < 0) {
            if (floor != null && targetIndex != null && targetIndex >= 0 && targetIndex <= floor) {
                old.inTabBackStack.clear()
                old.userNavigatedInSession = false
            } else if (old.inTabBackStack.isNotEmpty()) {
                old.inTabBackStack.removeLast()
            }
            old.pendingBackTargetUrl = target?.value
        } else {
            old.pendingBackTargetUrl = null
        }
        old.preStartOriginUrl = null
        old.originCookies.clear()
        mediaCueStore.clearTab(old.context.tabId)
        val cueScope = CueScope(old.context.tabId, request.epoch, old.inspectionDocument.revision, false)
        old.activeCueScope = cueScope
        old.challengeScope = cueScope
        challengeThirdPartyCookieHint = false
        old.historyRecorder?.controlledNavigationRequested()
        if (delta < 0) old.geckoSession.goBack() else old.geckoSession.goForward()
        publish(); return true
    }

    fun reload() {
        requireMain(); if (!canAct()) return
        val owner = controller
        val tab = owner.state.selectedTab ?: return
        if (!touched() || owner !== controller || owner.state.selectedTab?.context != tab.context) return
        val existing = entries[tab.context.tabId]?.takeIf { it.session == null && entryLive(it) }
        val preservedFloor = existing?.backFloorMinIndex
        val preservedBackStack = existing?.inTabBackStack?.toList().orEmpty()
        val preservedUserNavigated = existing?.userNavigatedInSession == true
        val request = owner.reload(tab.context.tabId, operation()) ?: return
        loadOwned(request, if (tab.incognito) privateNavigation[tab.context.tabId]?.index?.takeIf { it >= 0 } else null)
        if (preservedFloor != null || preservedBackStack.isNotEmpty() || preservedUserNavigated) {
            entries[tab.context.tabId]?.takeIf { it.session == null && entryLive(it) }?.let { fresh ->
                if (preservedFloor != null) fresh.backFloorMinIndex = preservedFloor
                fresh.userNavigatedInSession = preservedUserNavigated
                if (preservedBackStack.isNotEmpty()) {
                    fresh.inTabBackStack.clear()
                    fresh.inTabBackStack.addAll(preservedBackStack)
                }
                syncHistoryCapabilities(fresh)
                publish()
            }
        }
    }

    fun stopSelected() {
        requireMain(); if (!canAct() || !touched()) return
        controller.state.selectedTabId?.let { controller.cancelNavigation(it)?.let(::stop) }
        cancelFiles(); publish()
    }

    override fun stop(context: BrowserContextRef) {
        requireMain(); discoveryOrigins.invalidate(context)
        authenticationEntry(context)?.let { entry ->
            entry.historyRecorder?.cancel()
            entry.request = null; entry.suppressed = true; entry.admission?.cancel()
            entry.currentTitle = null; entry.loadProgress = 0; entry.hasConfirmedMediaCue = false
            entry.locationCommittedAtMillis = 0L; entry.domInteractiveAtMillis = 0L
            entry.lastCommittedUrl = null; entry.pendingNavFromCommittedUrl = null; entry.pendingNavStartedAtMillis = 0L
            entry.pendingBackTargetUrl = null
            entry.preStartOriginUrl = null
            invalidateDocumentAuthority(entry)
            try { jsDialogs.cancel(entry.view); entry.geckoSession.stop() } catch (_: Exception) {
                if (entry.session != null) blockPrivateExposure()
            }
        }
    }

    fun selectedView(): View? {
        requireMain()
        if (!canAct()) return null
        val tab = state.selectedTab ?: return null
        return entries[tab.context.tabId]?.takeIf { it.context == tab.context && isSelected(it) && entryLive(it) }?.view
    }

    private fun hasRecentUserInteraction(
        entry: Entry,
        hasUserGesture: Boolean,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = hasUserGesture || (entry.lastUserTouchAtMillis > 0L && nowMillis - entry.lastUserTouchAtMillis in 0L..2_500L)

    private fun nativeGeckoCanGoBack(entry: Entry): Boolean {
        if (!entry.rawCanGoBack) return false
        val floor = entry.backFloorMinIndex ?: return true
        if (!entry.userNavigatedInSession || entry.awaitingListLanding) return false
        val currentIdx = entry.lastSessionState?.currentIndex
        if (currentIdx == null) {
            if (floor <= 0) return true
            return false
        }
        return currentIdx > floor
    }

    private fun captureOriginUrlForInTabNavigation(
        entry: Entry,
        existingTab: BrowserTab?,
        existingUrl: String?,
        priorCommittedUrl: String?,
        hasUserGesture: Boolean,
        targetUrl: String,
    ): String? {
        if (entry.session != null) return null
        if (!hasRecentUserInteraction(entry, hasUserGesture)) return null
        val ready = existingTab?.loadState == BrowserLoadState.READY
        val committedLoading = existingTab?.loadState == BrowserLoadState.LOADING && entry.locationCommittedAtMillis > 0L
        val preStartOrigin = entry.preStartOriginUrl?.takeIf { hasUserGesture || entry.domInteractiveAtMillis > 0L }
        if (!ready && !committedLoading && preStartOrigin == null) return null
        val candidate = if (ready) {
            (existingUrl ?: existingTab?.address?.value)?.let { raw ->
                verifiedMainAddress(entry, raw)?.value ?: BrowserInputPolicy.address(raw)?.value
            } ?: priorCommittedUrl ?: preStartOrigin
        } else {
            (existingUrl ?: priorCommittedUrl)?.let { BrowserInputPolicy.address(it)?.value } ?: preStartOrigin
        }
        return candidate?.takeIf { it != targetUrl && BrowserInputPolicy.address(it) != null }
            ?: preStartOrigin?.takeIf { it != targetUrl && BrowserInputPolicy.address(it) != null }
    }

    private fun pushInTabBackOrigin(entry: Entry, originUrl: String, targetUrl: String) {
        if (originUrl == targetUrl) return
        if (entry.inTabBackStack.lastOrNull() == originUrl) return
        entry.inTabBackStack.addLast(originUrl)
        if (entry.inTabBackStack.size > 32) entry.inTabBackStack.removeFirst()
    }

    private fun recordSameDocumentBackIfMatched(entry: Entry, url: String) {
        if (entry.pendingBackTargetUrl == url) entry.pendingBackTargetUrl = null
        if (entry.inTabBackStack.lastOrNull() == url) {
            entry.inTabBackStack.removeLast()
            syncHistoryCapabilities(entry)
        }
    }

    private fun navigateBackToUncommittedOrigin(
        owner: BrowserSessionController,
        tab: BrowserTab,
        old: Entry,
        targetBackAddress: PageAddress,
    ): Boolean {
        val currentBeforeStop = old.currentUrl
        val admissionStarted = old.admission?.hasStarted() == true
        if (!admissionStarted && currentBeforeStop == targetBackAddress.value) {
            try {
                old.geckoSession.stop()
            } catch (_: Exception) {
            }
            if (!entryLive(old) || old.owner !== owner) return false
            if (recoverAbortedNavigationToCommittedDocument(old)) {
                if (old.inTabBackStack.lastOrNull() == targetBackAddress.value) {
                    old.inTabBackStack.removeLast()
                }
                if (old.inTabBackStack.isEmpty() && (old.backFloorMinIndex == null || (old.lastSessionState?.currentIndex ?: 0) <= (old.backFloorMinIndex ?: 0))) {
                    old.userNavigatedInSession = false
                }
                old.pendingBackTargetUrl = null
                challengeThirdPartyCookieHint = false
                syncHistoryCapabilities(old)
                publish()
                return true
            }
        }
        val remainingStack = if (old.inTabBackStack.isNotEmpty()) old.inTabBackStack.dropLast(1) else emptyList()
        val preservedFloor = old.backFloorMinIndex
        try {
            old.geckoSession.stop()
        } catch (_: Exception) {
        }
        if (!entryLive(old) || old.owner !== owner) return false
        history.remove(tab.context.tabId)
        old.lastSessionState = null
        old.rawCanGoBack = false
        old.canGoForward = false
        old.inTabBackStack.clear()
        old.pendingBackTargetUrl = null
        challengeThirdPartyCookieHint = false
        val request = owner.beginNavigation(tab.context.tabId, targetBackAddress, operation())
        loadOwned(request, null)
        entries[tab.context.tabId]?.takeIf { it.session == null && entryLive(it) }?.let { fresh ->
            fresh.inTabBackStack.clear()
            fresh.inTabBackStack.addAll(remainingStack)
            fresh.pendingBackTargetUrl = null
            fresh.preListSessionState = null
            fresh.userNavigatedInSession = remainingStack.isNotEmpty()
            if (preservedFloor != null && remainingStack.isEmpty()) {
                fresh.backFloorMinIndex = 0
                fresh.awaitingListLanding = true
                fresh.listLandingPageStopped = false
            } else {
                fresh.backFloorMinIndex = if (preservedFloor != null) 0 else null
                fresh.awaitingListLanding = false
                fresh.listLandingPageStopped = false
            }
            syncHistoryCapabilities(fresh)
            publish()
        }
        return true
    }

    private fun effectiveCanGoBack(entry: Entry): Boolean {
        if (entry.session != null) return privateNavigation[entry.context.tabId]?.canBack() == true
        return entry.canGoBack
    }

    fun selectedCanGoBack(): Boolean {
        requireMain()
        backCapabilityRevision
        if (!canAct()) return false
        val tab = state.selectedTab ?: return false
        val entry = entries[tab.context.tabId]?.takeIf { it.context == tab.context && isSelected(it) && entryLive(it) } ?: return false
        return effectiveCanGoBack(entry)
    }

    fun applySettings(value: BrowserSettings) {
        requireMain(); if (!canAct()) return
        settings = value
        thirdPartyCookiesEnabled = value.acceptThirdPartyCookies
        if (value.acceptThirdPartyCookies) challengeThirdPartyCookieHint = false
        if (!value.javaScriptEnabled) jsDialogs.cancel()
        for (entry in entries.values.toList()) {
            if (!entryLive(entry)) continue
            try { applyPreferences(entry) } catch (_: Exception) {
                if (entry.session != null) { blockPrivateExposure(); return }
                platformAvailable = false
            }
        }
        syncVideoPresence(); trimViews()
    }

    private val cookieClearFeedback = BrowserCookieClearFeedback()

    /** Boolean compatibility: true only for confirmed removal; false also covers failure/rejection. */
    fun clearCookies(feedbackCurrent: () -> Boolean = { true }, onComplete: (Boolean) -> Unit) {
        requireMain()
        if (!canAct() || privateMode) {
            if (privateMode) notice = BrowserNotice.Resource(com.easysavevideo.app.R.string.br7_private_data_scope)
            onComplete(false); return
        }
        val request = cookieClearFeedback.begin()
        val interaction = interactionRevision
        val presentation = privatePresentationGeneration
        fun currentPresentation(): Boolean {
            if (!canAct() || privateMode || !foreground || !jsDialogUiVisible) return false
            val current = feedbackCurrent() && browserSurfaceAllowed()
            return current && canAct() && !privateMode && foreground && jsDialogUiVisible &&
                interactionRevision == interaction && privatePresentationGeneration === presentation
        }
        if (notice is BrowserNotice.CookieClear) notice = null
        requestBrowserCookieClear(
            isAllowed = { cookieClearFeedback.isCurrent(request) && currentPresentation() && cookieClearFeedback.isCurrent(request) },
            prepare = ::cancelFiles,
            acquire = {
                entries.values.filter { it.session == null }.forEach { it.originCookies.clear() }
                object : BrowserCookieClearPort {
                    override fun removeAll(onRemoved: (Boolean) -> Unit) = geckoOwner.clearOrdinaryCookies(onRemoved)
                    override fun flush() = Unit
                }
            },
        ) { result ->
            if (cookieClearFeedback.consume(request, ::currentPresentation)) notice = BrowserNotice.CookieClear(result)
            onComplete(result.removed)
        }
    }

    fun clearCache() { clearCacheWithResult() }

    internal fun clearCacheWithResult(): BrowserCacheClearResult {
        requireMain()
        if (!canAct() || privateSession != null || privateMode) {
            if (privateSession != null || privateMode) notice = BrowserNotice.Resource(com.easysavevideo.app.R.string.br7_leave_private_first)
            return BrowserCacheClearResult.FAILED
        }
        val result = requestBrowserCacheClear { geckoOwner.clearCaches() }
        notice = BrowserNotice.Resource(
            when (result) {
                BrowserCacheClearResult.REQUESTED -> com.easysavevideo.app.R.string.br7_cache_requested
                BrowserCacheClearResult.FAILED -> com.easysavevideo.app.R.string.br7_cache_failed
            },
        )
        return result
    }

    fun persistCurrentSession() { requireMain(); if (!closed) onCheckpoint(ordinaryController.persistableSession()) }
    fun dismissNotice() { notice = null }
    fun showNotice(text: String) { notice = BrowserNotice.Text(text) }
    fun dismissChallengeThirdPartyCookieHint() { requireMain(); challengeThirdPartyCookieHint = false }

    fun resume() {
        requireMain(); if (closed || closing || privacyBlocked) return
        keepOrdinaryFullscreenAcrossPause = false
        if (privateMode && (!integrationReady() || !protectPrivateTransition(PrivateBrowserLifecycleTransition.RESUME))) { blockPrivateExposure(); return }
        foreground = true
        ordinaryHistory?.load()
        resumeSelectedView(); syncVideoPresence()
        if (fullScreenView != null) {
            fullscreenOwner?.takeIf(::entryLive)?.let { owner ->
                geckoOwner.bridge.setFullscreenControlsHidden(owner.geckoSession, true)
            }
            refreshFullscreenMediaState()
        }
    }

    fun pause() {
        evaluationOwner?.invalidate()
        requireMain(); if (closed || closing) return
        val preserveFullscreen = keepOrdinaryFullscreenAcrossPause && privateSession == null && !privateMode && fullScreenView != null
        cancelTransientMediaProbes()
        if (privateSession != null) revokePrivatePresentationInput()
        foreground = false; cancelPrivateOpening(); authenticationDocuments.clear()
        var failed = privateSession != null && !protectPrivateTransition(PrivateBrowserLifecycleTransition.PAUSE)
        privateViews.keys.toList().forEach { view ->
            try { privateRuntime.mute(view) } catch (_: Exception) { failed = true }
        }
        try { jsDialogs.cancel() } catch (_: Exception) { if (privateSession != null) failed = true }
        videoPresenceController.update(null)
        if (!pickerInFlight) try { cancelFiles() } catch (_: Exception) { if (privateSession != null) failed = true }
        if (!preserveFullscreen) {
            try { hideFullscreen() } catch (_: Exception) { if (privateSession != null) failed = true }
        }
        entries.values.toList().forEach { entry ->
            entry.historyRecorder?.cancel()
            if (!(preserveFullscreen && entry === fullscreenOwner)) {
                try { entry.geckoSession.setActive(false) } catch (_: Exception) { if (entry.session != null) failed = true }
            }
        }
        if (failed) blockPrivateExposure()
    }

    fun hideFullscreen() {
        clearFullscreenState(notifyGecko = true)
    }

    private fun clearFullscreenState(notifyGecko: Boolean) {
        requireMain()
        val view = fullScreenView
        val owner = fullscreenOwner
        if (view != null && owner?.session != null) {
            if (!transitioning && !retiringPrivate && !protectPrivateTransition()) blockPrivateExposure(retire = false)
            else revokePrivatePresentationInput()
        }
        fullScreenView = null; fullscreenOwner = null; fullscreenMediaPaused = false; fullscreenMediaEnded = false
        fullscreenLoopEnabled = false; fullscreenPositionMillis = 0L; fullscreenDurationMillis = 0L
        owner?.captureDocumentIdentity = Any()
        if (owner != null && entryLive(owner)) {
            geckoOwner.bridge.setFullscreenControlsHidden(owner.geckoSession, false)
        }
        if (notifyGecko) {
            var failed = false
            try { owner?.geckoSession?.exitFullScreen() } catch (_: Exception) { failed = true }
            if (failed && owner?.session != null) blockPrivateExposure()
        }
    }

    private fun recordFullscreenVideoEnded(entry: Entry) {
        if (fullscreenOwner !== entry || fullScreenView == null || !entryLive(entry) || fullscreenLoopEnabled) return
        val wasEnded = fullscreenMediaEnded
        fullscreenMediaEnded = true
        fullscreenMediaPaused = true
        if (!wasEnded) {
            fullscreenVideoEndedPulse++
        }
    }

    fun refreshFullscreenMediaState() {
        requireMain()
        val owner = fullscreenOwner ?: return
        if (fullScreenView == null || !entryLive(owner)) return
        val capturedEpoch = owner.request?.epoch
        geckoOwner.bridge.getVideoState(owner.geckoSession) { videoState ->
            if (fullscreenOwner !== owner || fullScreenView == null || !entryLive(owner) || owner.request?.epoch != capturedEpoch) return@getVideoState
            if (videoState == null || !videoState.found) return@getVideoState
            val wasEnded = fullscreenMediaEnded
            fullscreenMediaPaused = videoState.paused
            fullscreenMediaEnded = videoState.ended
            if (videoState.durationSeconds > 0.0) {
                fullscreenDurationMillis = (videoState.durationSeconds * 1000.0).toLong().coerceAtLeast(0L)
            }
            fullscreenPositionMillis = (videoState.currentTimeSeconds * 1000.0).toLong().coerceAtLeast(0L)
            if (videoState.ended && !fullscreenLoopEnabled && !wasEnded) {
                fullscreenVideoEndedPulse++
            }
            if (fullscreenLoopEnabled && !videoState.loop) {
                geckoOwner.bridge.setVideoLoop(owner.geckoSession, true) { }
            }
        }
    }

    fun toggleFullscreenPlayPause() {
        requireMain()
        val owner = fullscreenOwner ?: return
        if (fullScreenView == null || !entryLive(owner)) return
        val nextPaused = !fullscreenMediaPaused
        fullscreenMediaPaused = nextPaused
        fullscreenMediaControlPulse++
        val capturedEpoch = owner.request?.epoch
        geckoOwner.bridge.toggleVideoPlayPause(owner.geckoSession) { videoState ->
            applyFullscreenPlayPauseResult(owner, capturedEpoch, nextPaused, videoState)
        }
    }

    fun applyFullscreenMediaPaused(
        paused: Boolean,
        awaitPlaying: Boolean = false,
        onComplete: (() -> Unit)? = null,
    ) {
        requireMain()
        val owner = fullscreenOwner ?: run { onComplete?.invoke(); return }
        if (fullScreenView == null || !entryLive(owner)) { onComplete?.invoke(); return }
        fullscreenMediaPaused = paused
        val capturedEpoch = owner.request?.epoch
        val timeoutMs = if (awaitPlaying) 1_600L else 1_200L
        geckoOwner.bridge.setVideoPaused(owner.geckoSession, paused, awaitPlaying = awaitPlaying, timeoutMs = timeoutMs) { videoState ->
            applyFullscreenPlayPauseResult(owner, capturedEpoch, paused, videoState)
            onComplete?.invoke()
        }
    }

    private fun applyFullscreenPlayPauseResult(
        owner: Entry,
        capturedEpoch: Long?,
        fallbackPaused: Boolean,
        videoState: GeckoBridgeProtocol.FullscreenVideoState?,
    ) {
        if (fullscreenOwner !== owner || fullScreenView == null || !entryLive(owner) || owner.request?.epoch != capturedEpoch) return
        if (videoState != null && videoState.found) {
            val wasEnded = fullscreenMediaEnded
            fullscreenMediaPaused = videoState.paused
            fullscreenMediaEnded = videoState.ended
            if (videoState.durationSeconds > 0.0) {
                fullscreenDurationMillis = (videoState.durationSeconds * 1000.0).toLong().coerceAtLeast(0L)
            }
            fullscreenPositionMillis = (videoState.currentTimeSeconds * 1000.0).toLong().coerceAtLeast(0L)
            if (videoState.ended && !fullscreenLoopEnabled && !wasEnded) {
                fullscreenVideoEndedPulse++
            }
        } else {
            if (!fallbackPaused) fullscreenMediaEnded = false
            owner.activeMediaSession?.let { mediaSession ->
                runCatching { if (fallbackPaused) mediaSession.pause() else mediaSession.play() }
            }
        }
    }

    fun seekFullscreenMedia(targetMillis: Long) {
        requireMain()
        val owner = fullscreenOwner ?: return
        if (fullScreenView == null || !entryLive(owner)) return
        val maxDur = fullscreenDurationMillis.coerceAtLeast(0L)
        val clamped = if (maxDur > 0L) targetMillis.coerceIn(0L, maxDur) else targetMillis.coerceAtLeast(0L)
        fullscreenPositionMillis = clamped
        if (maxDur <= 0L || clamped < maxDur) {
            fullscreenMediaEnded = false
        }
        val seconds = clamped / 1000.0
        val capturedEpoch = owner.request?.epoch
        geckoOwner.bridge.seekVideo(owner.geckoSession, seconds) { videoState ->
            if (fullscreenOwner !== owner || fullScreenView == null || !entryLive(owner) || owner.request?.epoch != capturedEpoch) return@seekVideo
            if (videoState != null && videoState.found) {
                fullscreenMediaEnded = videoState.ended
                if (videoState.durationSeconds > 0.0) {
                    fullscreenDurationMillis = (videoState.durationSeconds * 1000.0).toLong().coerceAtLeast(0L)
                }
                fullscreenPositionMillis = (videoState.currentTimeSeconds * 1000.0).toLong().coerceAtLeast(0L)
            } else {
                owner.activeMediaSession?.let { mediaSession ->
                    runCatching { mediaSession.seekTo(seconds, false) }
                }
            }
        }
    }

    fun toggleFullscreenLoop() {
        requireMain()
        val owner = fullscreenOwner ?: return
        if (fullScreenView == null || !entryLive(owner)) return
        val next = !fullscreenLoopEnabled
        fullscreenLoopEnabled = next
        fullscreenControlsPulseCheck()
        geckoOwner.bridge.setVideoLoop(owner.geckoSession, next) { }
    }

    private fun fullscreenControlsPulseCheck() {
        if (fullScreenView != null) fullscreenMediaControlPulse++
    }

    fun finishFiles(choice: FileChoice, uris: List<Uri>?) {
        requireMain()
        if (fileChoice !== choice) return
        pickerInFlight = false; fileChoice = null
        val tab = state.selectedTab
        val entry = entries[choice.context.tabId]
        val valid = canAct() && foreground && tab?.context == choice.context && tab.epoch == choice.epoch &&
            entry != null && isSelected(entry) && current(entry) != null && BrowserInputPolicy.origin(entry.currentUrl) == choice.origin
        val accepted = uris?.take(if (choice.multiple) 8 else 1)?.filter { it.scheme == "content" }
        choice.onResult(if (valid && !accepted.isNullOrEmpty()) accepted.toTypedArray() else null)
    }

    fun beginFilePicker(choice: FileChoice): Boolean {
        requireMain()
        if (fileChoice !== choice || !canAct() || !foreground) return false
        val entry = authenticationEntry(choice.context) ?: return false
        if (!isSelected(entry) || current(entry) == null || entry.owner.state.selectedTab?.epoch != choice.epoch) return false
        pickerInFlight = true; return true
    }

    fun cancelFiles() {
        pickerInFlight = false
        val pending = fileChoice; fileChoice = null; pending?.onResult(null)
    }

    private fun dismissTransientUi(): Boolean {
        if (!canAct()) return false
        transitioning = true
        var success = true
        try {
            try { jsDialogs.cancel() } catch (_: Exception) { success = false }
            try { cancelFiles() } catch (_: Exception) { success = false }
            try { hideFullscreen() } catch (_: Exception) { success = false }
        } finally { transitioning = false }
        if (!success && privateMode) blockPrivateExposure()
        return success && canAct()
    }

    private fun preparePrivateNavigation(): Boolean {
        if (!canAct()) return false
        val session = privateSession
        if (session == null || privateLease?.isLive() != true || !privateRuntime.owns(session) ||
            !integrationReady() || !protectPrivateTransition()) { blockPrivateExposure(); return false }
        return canAct() && privateSession === session && privateLease?.isLive() == true
    }

    private fun prepareEntryNavigation(entry: Entry): Boolean {
        if (!entryLive(entry)) return false
        if (entry.session == null) return true
        if (isSelected(entry)) return preparePrivateNavigation() && entryLive(entry)
        return try { privateRuntime.revokeViewInput(entry.view); privateRuntime.mute(entry.view); entryLive(entry) } catch (_: Exception) {
            blockPrivateExposure(); false
        }
    }

    private fun leaveCurrentTab(): Boolean {
        if (!canAct() || privateMode && !preparePrivateNavigation()) return false
        cancelTransientMediaProbes()
        val selected = entries.values.firstOrNull { isSelected(it) }
        if (selected?.session != null) {
            selected.captureDocumentIdentity = Any()
            try { privateRuntime.mute(selected.view) } catch (_: Exception) { blockPrivateExposure(); return false }
        }
        if (!dismissTransientUi()) return false
        if (selected != null && entryLive(selected)) {
            selected.historyRecorder?.cancel()
            try { selected.geckoSession.setActive(false) } catch (_: Exception) {
                if (selected.session != null) blockPrivateExposure(); return false
            }
        }
        return canAct()
    }

    private fun interactionChanged() {
        if (privateSession != null) revokePrivatePresentationInput()
        entries.values.firstOrNull { isSelected(it) && it.session != null }?.captureDocumentIdentity = Any()
        interactionRevision++; invalidateDiscoveryOrigin(); evaluationOwner?.invalidate()
    }

    private fun touched(): Boolean {
        if (!canAct() || privateMode && !preparePrivateNavigation()) return false
        interactionChanged(); return true
    }

    private fun operation() = OperationContext(UUID.randomUUID().toString(), System.currentTimeMillis() + 60_000, CancellationSource())

    private fun publish(persist: Boolean = true) {
        backCapabilityRevision++
        state = if (privacyBlocked || closed) BrowserSessionState() else controller.state
        resumeSelectedPrivateAudio(); syncVideoPresence()
        if (persist && !closed) onCheckpoint(ordinaryController.persistableSession())
    }

    private fun requireMain() { check(Looper.myLooper() == Looper.getMainLooper()) }

    private fun applyPreferences(entry: Entry) {
        check(entryLive(entry))
        entry.geckoSession.settings.apply {
            allowJavascript = settings.javaScriptEnabled
            suspendMediaWhenInactive = true
        }
        geckoOwner.applyJavaScriptEnabled(settings.javaScriptEnabled)
        geckoOwner.applyThirdPartyCookies(settings.acceptThirdPartyCookies)
        val session = entry.session
        if (session != null) {
            check(entry.lease?.isLive() == true && entry.lease === privateLease && privateSession === session)
            privateRuntime.configureCookies(session, entry.view, settings.acceptThirdPartyCookies)
        }
    }

    private fun saveHistory(entry: Entry) {
        if (entry.session != null) return
        val serialized = entry.lastSessionState?.toString() ?: return
        if (serialized.toByteArray(Charsets.UTF_8).size <= 128 * 1024) {
            history[entry.context.tabId] = serialized
        } else {
            notice = BrowserNotice.Resource(com.easysavevideo.app.R.string.br7_history_too_large)
        }
    }

    private fun recreateEntry(ref: BrowserContextRef): Entry? {
        val old = authenticationEntry(ref)
        if (old != null) {
            old.activeCueScope = null; old.challengeScope = null; mediaCueStore.clearTab(ref.tabId)
            entries.remove(ref.tabId); old.historyRecorder?.cancel(); authenticationDocuments.invalidate(old)
            saveHistory(old)
            if (!releaseView(old.view, old.geckoSession) && old.session != null) { blockPrivateExposure(); return null }
        }
        return ensureEntry(ref)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureEntry(ref: BrowserContextRef): Entry? {
        if (!canAct()) return null
        entries[ref.tabId]?.let { return it.takeIf { value -> value.context == ref && entryLive(value) } }
        val runtime = geckoOwner.runtime
        if (runtime == null) {
            platformAvailable = false
            notice = BrowserNotice.Resource(com.easysavevideo.app.R.string.br7_webview_unavailable)
            errors.report(ErrorEnvelope(ErrorCode.WEBVIEW_UNAVAILABLE, ErrorModule.BROWSER, true, UserAction.OPEN_SYSTEM_BROWSER))
            return null
        }
        val owner = ownerOf(ref) ?: return null
        val session = if (owner === privateController) privateSession ?: return null else null
        val lease = if (session != null) privateLease?.takeIf { it.isLive() && privateRuntime.owns(session) } ?: return null else null
        var createdView: GeckoView? = null
        var createdSession: GeckoSession? = null
        return try {
            val view = if (session != null) {
                privateRuntime.createView(context, session, checkNotNull(privatePresentationBinding).inputLifetime)
                    .also { privateViews[it] = session }
            } else {
                GeckoView(context).apply { setViewBackend(GeckoView.BACKEND_TEXTURE_VIEW) }
            }
            createdView = view
            if (context is Activity) {
                view.setActivityContextDelegate { context }
            }
            if (session != null) {
                view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                view.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
                view.isSaveEnabled = false
                view.isSaveFromParentEnabled = false
                check(
                    view.importantForAutofill == View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS &&
                        view.importantForContentCapture == View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS &&
                        !view.isSaveEnabled && !view.isSaveFromParentEnabled,
                )
            }
            val sessionSettings = GeckoSessionSettings.Builder()
                .usePrivateMode(session != null)
                .apply { if (session != null) contextId(session.name.value) }
                .allowJavascript(settings.javaScriptEnabled)
                .suspendMediaWhenInactive(true)
                .build()
            val geckoSession = GeckoSession(sessionSettings)
            createdSession = geckoSession
            val entry = Entry(
                ref, view, geckoSession, owner, session, lease,
                if (session != null) null else ordinaryHistory?.recorder(ref, view),
            )
            entries[ref.tabId] = entry
            entriesByGeckoSession[geckoSession] = entry
            wireDelegates(entry)
            geckoOwner.bridge.registerSession(
                geckoSession,
                object : GeckoSessionBridgeListener {
                    override fun currentDocumentUrl(): String? = entry.currentUrl
                    override fun isPrivateSession(): Boolean = entry.session != null
                    override fun onNetCue(event: GeckoBridgeProtocol.NetCueEvent) {
                        handleNetCue(entry, event)
                    }
                    override fun onDocumentDomReady(href: String) {
                        handleDocumentDomReady(entry, href)
                    }
                    override fun onFullscreenVideoEnded() {
                        recordFullscreenVideoEnded(entry)
                    }
                },
            )
            geckoSession.open(runtime)
            view.setSession(geckoSession)
            applyPreferences(entry)
            if (session == null) {
                history.remove(ref.tabId)?.let { serialized ->
                    GeckoSession.SessionState.fromString(serialized)?.let(geckoSession::restoreState)
                }
            }
            view.setOnTouchListener { _, event ->
                if (entryLive(entry) && isSelected(entry)) {
                    if (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_UP) {
                        entry.lastUserTouchAtMillis = System.currentTimeMillis()
                    }
                    if (event.actionMasked == MotionEvent.ACTION_UP) {
                        notifyVideoPresenceInteraction()
                    }
                }
                false
            }
            geckoSession.setActive(foreground && isSelected(entry))
            if (session != null) privateRuntime.mute(view)
            trimViews(except = ref.tabId)
            if (!entryLive(entry)) null else { viewRevision++; platformAvailable = true; entry }
        } catch (_: Exception) {
            entries[ref.tabId]?.takeIf { it.view === createdView }?.let { entries.remove(ref.tabId) }
            createdSession?.let { entriesByGeckoSession.remove(it) }
            if (createdView != null) releaseView(createdView, createdSession) else createdSession?.close()
            if (session != null) blockPrivateExposure()
            else {
                platformAvailable = false
                notice = BrowserNotice.Resource(com.easysavevideo.app.R.string.br7_webview_unavailable)
                errors.report(ErrorEnvelope(ErrorCode.WEBVIEW_UNAVAILABLE, ErrorModule.BROWSER, true, UserAction.OPEN_SYSTEM_BROWSER))
            }
            null
        }
    }

    private fun trimViews(except: String? = state.selectedTabId) {
        while (entries.size > settings.maxActiveWebViews) {
            val visible = controller.state.selectedTabId
            val id = entries.keys.firstOrNull { it != except && it != visible }
                ?: entries.keys.firstOrNull { it != visible } ?: break
            val entry = entries.remove(id) ?: break
            entry.activeCueScope = null; entry.challengeScope = null; mediaCueStore.clearTab(id)
            entry.historyRecorder?.cancel(); authenticationDocuments.invalidate(entry); saveHistory(entry)
            entry.owner.cancelNavigation(id)
            if (!releaseView(entry.view, entry.geckoSession) && entry.session != null) { blockPrivateExposure(); break }
        }
        viewRevision++; publish(persist = false)
    }

    override fun destroy(context: BrowserContextRef) {
        requireMain()
        if (!destroyEntry(context)) blockPrivateExposure()
    }

    private fun destroyEntry(context: BrowserContextRef): Boolean {
        discoveryOrigins.invalidate(context); history.remove(context.tabId); privateNavigation.remove(context.tabId)
        mediaCueStore.clearTab(context.tabId)
        val entry = authenticationEntry(context) ?: return true
        entries.remove(context.tabId)
        entry.historyRecorder?.cancel(); authenticationDocuments.invalidate(entry)
        entry.request = null; entry.suppressed = true; entry.admission?.cancel()
        entry.currentTitle = null; entry.loadProgress = 0; entry.hasConfirmedMediaCue = false
        entry.locationCommittedAtMillis = 0L; entry.domInteractiveAtMillis = 0L
        entry.lastCommittedUrl = null; entry.pendingNavFromCommittedUrl = null; entry.pendingNavStartedAtMillis = 0L
        entry.inTabBackStack.clear(); entry.pendingBackTargetUrl = null
        entry.preStartOriginUrl = null
        invalidateDocumentAuthority(entry)
        val releasedOk = releaseView(entry.view, entry.geckoSession)
        viewRevision++
        return releasedOk || entry.session == null
    }

    private fun releaseView(view: GeckoView, geckoSession: GeckoSession? = null, rendererDead: Boolean = false): Boolean {
        evaluationOwner?.viewRemoved(view)
        released[view]?.let { return it == ReleaseState.RELEASED }
        released[view] = ReleaseState.RELEASING
        val session = privateViews[view]
        val privateView = session != null
        var success = true
        fun attempt(action: () -> Unit) { try { action() } catch (_: Exception) { success = false } }
        if (privateView) attempt { privateRuntime.revokeViewInput(view) }
        if (privateView && !rendererDead) attempt { privateRuntime.mute(view) }
        attempt { jsDialogs.cancel(view) }
        attempt { view.visibility = View.INVISIBLE }
        attempt { (view.parent as? ViewGroup)?.removeView(view) }
        geckoSession?.let { gs ->
            entriesByGeckoSession.remove(gs)
            attempt { geckoOwner.bridge.unregisterSession(gs) }
            if (!rendererDead) {
                attempt { gs.setActive(false) }
                attempt { gs.stop() }
                attempt { gs.navigationDelegate = null }
                attempt { gs.progressDelegate = null }
                attempt { gs.contentDelegate = null }
                attempt { gs.promptDelegate = null }
                attempt { gs.permissionDelegate = null }
                attempt { gs.scrollDelegate = null }
                attempt { gs.mediaSessionDelegate = null }
            }
        }
        attempt { view.setOnTouchListener(null) }
        attempt {
            val detached = view.releaseSession()
            if (detached !== geckoSession) detached?.let {
                entriesByGeckoSession.remove(it)
                geckoOwner.bridge.unregisterSession(it)
                if (!rendererDead) it.close()
            }
        }
        attempt { if (!rendererDead) geckoSession?.close() }
        attempt { view.removeAllViews() }
        if (success && privateView) attempt { privateRuntime.viewReleased(view) }
        if (!success && session != null) {
            try { privateRuntime.quarantineView(session, view) } catch (_: Exception) { privateReleaseFailed = true }
        }
        released[view] = if (success) ReleaseState.RELEASED else ReleaseState.QUARANTINED
        if (success) { privateViews.remove(view); quarantinedViews.remove(view) }
        else {
            quarantinedViews += view
            if (privateView) privateReleaseFailed = true
        }
        return success
    }

    private fun ownerOf(ref: BrowserContextRef): BrowserSessionController? = when {
        ordinaryController.state.tabs.any { it.context == ref } -> ordinaryController
        privateController.state.tabs.any { it.context == ref } -> privateController
        else -> null
    }

    private fun entryLive(entry: Entry): Boolean = !closed && !closing && !privacyBlocked && !retiringPrivate && !transitioning &&
        entries.entries.any { it.key == entry.context.tabId && it.value === entry } && released[entry.view] == null &&
        entry.owner.state.tabs.any { it.context == entry.context } &&
        (if (entry.session == null) entry.owner === ordinaryController && entry.lease == null
        else entry.owner === privateController && entry.session === privateSession && entry.lease === privateLease &&
            entry.lease?.isLive() == true && privateRuntime.owns(entry.session))

    private fun isSelected(entry: Entry): Boolean = !privacyBlocked && entry.owner === controller &&
        controller.state.selectedTab?.context == entry.context

    private fun current(entry: Entry): BrowserRequest? = entry.request?.takeIf {
        entryLive(entry) && it.context == entry.context && entry.owner.isCurrent(it)
    }

    private fun verifiedMainAddress(entry: Entry, url: String?): PageAddress? {
        if (!entryLive(entry)) return null
        val address = BrowserInputPolicy.address(url ?: return null) ?: return null
        return address.takeIf { entry.currentUrl == url }
    }

    private fun isLiveCommittedDocument(
        entry: Entry,
        now: Long = System.currentTimeMillis(),
        immediate: Boolean = false,
    ): Boolean {
        if (!entryLive(entry) || entry.suppressed) return false
        if (entry.admission?.hasStarted() != true) return false
        if (verifiedMainAddress(entry, entry.currentUrl) == null) return false
        val committedAt = entry.locationCommittedAtMillis
        val interactiveAt = entry.domInteractiveAtMillis
        if (fullscreenOwner === entry || entry.activeMediaSession != null) return true
        if (committedAt <= 0L) return false
        if (entry.hasConfirmedMediaCue || entry.loadProgress >= 80) return true
        if (interactiveAt > 0L) return immediate || now - interactiveAt >= 1_500L
        return !entry.currentTitle.isNullOrBlank() && (immediate || now - committedAt >= 2_500L)
    }

    private fun handleLoadingLocationChange(entry: Entry, url: String) {
        val addr = BrowserInputPolicy.address(url) ?: return
        val adm = entry.admission ?: return
        val now = System.currentTimeMillis()
        val wasStarted = adm.hasStarted()
        if (wasStarted) adm.updateStarted(addr.value)
        else {
            adm.allowRedirect(addr.value)
            if (!adm.onStarted(addr.value)) return
        }
        if (entry.locationCommittedAtMillis == 0L) entry.locationCommittedAtMillis = now
        if (entry.pendingNavFromCommittedUrl != addr.value) entry.pendingNavFromCommittedUrl = null
        val req = current(entry) ?: return
        val tab = entry.owner.state.tabs.firstOrNull { it.context == entry.context } ?: return
        if (!wasStarted || tab.address?.value != addr.value) {
            val savedProgress = entry.loadProgress
            if (entry.owner.acceptPageStarted(req, addr, now)) {
                if (savedProgress > 0) entry.owner.acceptProgress(req, savedProgress, now)
                publish(persist = false)
            }
        }
    }

    private fun handleDocumentDomReady(entry: Entry, href: String) {
        if (closed || closing || privacyBlocked || !entryLive(entry) || entry.suppressed) return
        val tab = entry.owner.state.tabs.firstOrNull { it.context == entry.context } ?: return
        if (tab.loadState != BrowserLoadState.LOADING) return
        val validHref = BrowserInputPolicy.address(href)?.value ?: return
        val currentUrl = entry.currentUrl ?: return
        if (validHref.substringBefore('#') != currentUrl.substringBefore('#')) return
        if (entry.locationCommittedAtMillis == 0L) handleLoadingLocationChange(entry, currentUrl)
        val now = System.currentTimeMillis()
        if (entry.domInteractiveAtMillis == 0L) entry.domInteractiveAtMillis = now
        promoteLoadedDocumentIfLive(entry)
    }

    private fun promoteLoadedDocumentIfLive(entry: Entry) {
        if (!isLiveCommittedDocument(entry)) return
        val tab = entry.owner.state.tabs.firstOrNull { it.context == entry.context } ?: return
        if (tab.loadState != BrowserLoadState.LOADING) return
        entry.settleLoadedIfReady?.invoke()
    }

    private fun recoverAbortedNavigationToCommittedDocument(entry: Entry): Boolean {
        if (!entryLive(entry) || entry.suppressed) return false
        val tab = entry.owner.state.tabs.firstOrNull { it.context == entry.context } ?: return false
        if (tab.loadState != BrowserLoadState.LOADING || entry.admission?.hasStarted() == true) return false
        val committed = entry.pendingNavFromCommittedUrl ?: entry.lastCommittedUrl ?: return false
        if (entry.currentUrl != committed) return false
        val req = current(entry) ?: return false
        val addr = verifiedMainAddress(entry, committed) ?: return false
        entry.admission?.allowRedirect(addr.value)
        if (entry.admission?.onStarted(addr.value) != true) return false
        val now = System.currentTimeMillis()
        entry.owner.acceptPageStarted(req, addr, now)
        entry.pendingNavFromCommittedUrl = null
        entry.pendingNavStartedAtMillis = 0L
        if (entry.inTabBackStack.lastOrNull() == committed) {
            entry.inTabBackStack.removeLast()
        }
        entry.pendingBackTargetUrl = null
        entry.settleLoadedIfReady?.invoke()
        syncHistoryCapabilities(entry)
        return entry.owner.state.tabs.firstOrNull { it.context == entry.context }?.loadState == BrowserLoadState.READY
    }

    private fun fail(
        request: BrowserRequest, code: ErrorCode, status: Int? = null,
        owner: BrowserSessionController? = ownerOf(request.context),
    ) {
        val exactOwner = owner ?: return
        val failingEntry = authenticationEntry(request.context)
        if (exactOwner.isCurrent(request) && failingEntry?.session != null &&
            !prepareEntryNavigation(failingEntry)) return
        val error = ErrorEnvelope(
            code, ErrorModule.BROWSER, code != ErrorCode.TLS_REJECTED,
            UserAction.RETRY, SafeContext(httpStatus = status),
        )
        if (exactOwner.acceptPageFailed(request, error, System.currentTimeMillis())) {
            authenticationEntry(request.context)?.takeIf { it.owner === exactOwner }?.let { entry ->
                entry.historyRecorder?.cancel()
                entry.currentTitle = null
                entry.loadProgress = 0
                entry.hasConfirmedMediaCue = false
                entry.locationCommittedAtMillis = 0L
                entry.domInteractiveAtMillis = 0L
                entry.lastCommittedUrl = null
                entry.pendingNavFromCommittedUrl = null
                entry.pendingNavStartedAtMillis = 0L
                entry.pendingBackTargetUrl = null
                invalidateDocumentAuthority(entry)
                jsDialogs.cancel(entry.view)
            }
            discoveryOrigins.invalidate(request.context)
            if (exactOwner === controller && exactOwner.state.selectedTab?.context == request.context) {
                challengeThirdPartyCookieHint = false
            }
            errors.report(error); publish()
        }
    }

    private fun handleNetCue(entry: Entry, event: GeckoBridgeProtocol.NetCueEvent) {
        if (closed || closing || privacyBlocked || !entryLive(entry)) return
        val challengeScope = entry.challengeScope
        if (challengeScope != null && !challengeScope.incognito && entry.session == null &&
            (event.isChallengeSubresource || isThirdPartyChallengeSubresource(event.url, event.isMainFrame)) &&
            !thirdPartyCookiesEnabled && !entry.suppressed && isSelected(entry)) {
            val selectedTab = state.selectedTab
            val currentScope = entry.challengeScope
            if (selectedTab != null && !selectedTab.incognito &&
                selectedTab.context == entry.context && selectedTab.epoch == challengeScope.epoch &&
                currentScope != null && currentScope.tabId == challengeScope.tabId &&
                currentScope.epoch == challengeScope.epoch && !settings.acceptThirdPartyCookies) {
                challengeThirdPartyCookieHint = true
            }
        }
        val scope = entry.activeCueScope ?: return
        if (scope.incognito && retiringPrivate) return
        val cue = mediaCueStore.record(
            tabId = scope.tabId,
            epoch = scope.epoch,
            documentRevision = scope.documentRevision,
            url = event.url,
            privateMode = scope.incognito,
            requestHeaders = event.requestHeaders,
            isMainFrame = event.isMainFrame,
            responseHeaders = event.responseHeaders,
        )
        if (cue != null && cue.confidence == CueConfidence.CONFIRMED_EXT && isSelected(entry)) {
            entry.hasConfirmedMediaCue = true
            val currentScope = entry.activeCueScope
            if (currentScope != null && currentScope.tabId == scope.tabId && currentScope.epoch == scope.epoch) {
                syncVideoPresence()
                promoteLoadedDocumentIfLive(entry)
            }
        }
    }

    private fun syncHistoryCapabilities(entry: Entry) {
        if (entry.session != null || !entryLive(entry)) return
        backCapabilityRevision++
        val req = current(entry) ?: return
        if (entry.owner.updateHistoryCapabilities(req, effectiveCanGoBack(entry), entry.canGoForward)) {
            publish(persist = false)
        }
    }

    private fun wireDelegates(entry: Entry) {
        val gs = entry.geckoSession
        gs.navigationDelegate = object : NavigationDelegate {
            override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                if (session !== entry.geckoSession || !entryLive(entry)) return
                entry.rawCanGoBack = canGoBack
                syncHistoryCapabilities(entry)
            }

            override fun onCanGoForward(session: GeckoSession, canGoForward: Boolean) {
                if (session !== entry.geckoSession || !entryLive(entry)) return
                entry.canGoForward = canGoForward
                syncHistoryCapabilities(entry)
            }

            override fun onLoadRequest(
                session: GeckoSession,
                request: NavigationDelegate.LoadRequest,
            ): GeckoResult<AllowOrDeny> {
                if (session !== entry.geckoSession || !entryLive(entry)) return GeckoResult.deny()
                val rawUrl = request.uri
                val address = BrowserInputPolicy.address(rawUrl)
                if (address == null) {
                    if (isSelected(entry)) notice = BrowserNotice.Resource(com.easysavevideo.app.R.string.br7_navigation_blocked)
                    recoverAbortedNavigationToCommittedDocument(entry)
                    return GeckoResult.deny()
                }
                if (entry.session != null && !prepareEntryNavigation(entry)) return GeckoResult.deny()
                if (!entryLive(entry)) return GeckoResult.deny()
                entry.captureDocumentIdentity = Any(); authenticationDocuments.invalidate(entry)
                if (isSelected(entry) && !dismissTransientUi()) return GeckoResult.deny()
                else jsDialogs.cancel(entry.view)
                if (!entryLive(entry)) return GeckoResult.deny()
                if (request.target == NavigationDelegate.TARGET_WINDOW_NEW &&
                    (fullScreenView != null || !request.hasUserGesture || entry.suppressed)) {
                    return GeckoResult.deny()
                }
                if (request.isRedirect) { discoveryOrigins.invalidate(entry.context); evaluationOwner?.viewRemoved(entry.view) }
                if (!request.hasUserGesture && current(entry) != null && entry.admission?.expects(address.value) == true) {
                    return GeckoResult.allow()
                }
                if (request.isRedirect && current(entry) != null) {
                    entry.admission?.allowRedirect(address.value)
                    return GeckoResult.allow()
                }
                val existingTab = entry.owner.state.tabs.firstOrNull { it.context == entry.context }
                val existingUrl = entry.currentUrl
                if (existingTab?.loadState == BrowserLoadState.READY &&
                    existingUrl != null &&
                    address.value.contains('#') &&
                    address.value.substringBefore('#') == existingUrl.substringBefore('#')
                ) {
                    return GeckoResult.allow()
                }
                val priorCommittedUrl = if (existingTab?.loadState == BrowserLoadState.READY) existingUrl else entry.pendingNavFromCommittedUrl
                val inTabOriginUrl = if (entry.session == null && !request.isRedirect && entry.pendingBackTargetUrl != address.value) {
                    captureOriginUrlForInTabNavigation(
                        entry,
                        existingTab,
                        existingUrl,
                        priorCommittedUrl,
                        request.hasUserGesture,
                        targetUrl = address.value,
                    )
                } else {
                    null
                }
                // Keep main-frame navigations in-place inside the live GeckoSession so
                // sessionStorage, Referer, Sec-Fetch-Site, and challenge state stay intact.
                invalidateDocumentAuthority(entry)
                if (!entryLive(entry) || (entry.session != null && !prepareEntryNavigation(entry))) return GeckoResult.deny()
                val owner = entry.owner
                val next = owner.beginNavigation(entry.context.tabId, address, operation())
                entry.request = next
                entry.suppressed = false
                entry.admission = NavigationAdmission(address.value)
                entry.historyPosition = null
                entry.currentTitle = null
                entry.loadProgress = 0
                entry.hasConfirmedMediaCue = false
                entry.locationCommittedAtMillis = 0L
                entry.domInteractiveAtMillis = 0L
                val userInitiatedLoad = !request.isRedirect && hasRecentUserInteraction(entry, request.hasUserGesture)
                entry.pendingNavFromCommittedUrl = priorCommittedUrl
                entry.pendingNavStartedAtMillis = System.currentTimeMillis()
                if (userInitiatedLoad) {
                    entry.userNavigatedInSession = true
                    if (entry.awaitingListLanding) {
                        entry.awaitingListLanding = false
                        entry.preListSessionState = null
                        entry.listLandingPageStopped = false
                    }
                } else if (entry.backFloorMinIndex != null && !entry.userNavigatedInSession) {
                    entry.awaitingListLanding = true
                    entry.listLandingPageStopped = false
                }
                mediaCueStore.clearTab(entry.context.tabId)
                val cueScope = CueScope(entry.context.tabId, next.epoch, entry.inspectionDocument.revision, entry.session != null)
                entry.activeCueScope = cueScope
                entry.challengeScope = cueScope
                cancelTransientMediaProbes(entry.context)
                discoveryOrigins.invalidate(entry.context)
                if (isSelected(entry)) challengeThirdPartyCookieHint = false
                if (inTabOriginUrl != null && entryLive(entry) && owner.isCurrent(next)) {
                    pushInTabBackOrigin(entry, inTabOriginUrl, address.value)
                    syncHistoryCapabilities(entry)
                }
                entry.preStartOriginUrl = null
                publish()
                return if (!entryLive(entry) || !owner.isCurrent(next)) GeckoResult.deny() else GeckoResult.allow()
            }

            override fun onSubframeLoadRequest(
                session: GeckoSession,
                request: NavigationDelegate.LoadRequest,
            ): GeckoResult<AllowOrDeny> {
                if (session !== entry.geckoSession || !entryLive(entry)) return GeckoResult.deny()
                return if (isAllowedSubframeUrl(request.uri)) GeckoResult.allow() else GeckoResult.deny()
            }

            override fun onNewSession(session: GeckoSession, uri: String): GeckoResult<GeckoSession>? {
                if (session === entry.geckoSession && entryLive(entry) && isSelected(entry) && !entry.suppressed && fullScreenView == null) {
                    val address = BrowserInputPolicy.address(uri)
                    if (address == null) {
                        notice = BrowserNotice.Resource(com.easysavevideo.app.R.string.br7_navigation_blocked)
                    } else {
                        if (entry.session != null && !prepareEntryNavigation(entry)) return null
                        if (!entryLive(entry)) return null
                        if (entry.admission?.expects(address.value) != true) {
                            val existingTab = entry.owner.state.tabs.firstOrNull { it.context == entry.context }
                            val existingUrl = entry.currentUrl
                            val priorCommittedUrl = if (existingTab?.loadState == BrowserLoadState.READY) existingUrl else entry.pendingNavFromCommittedUrl
                            val inTabOriginUrl = if (entry.session == null && entry.pendingBackTargetUrl != address.value) {
                                captureOriginUrlForInTabNavigation(
                                    entry,
                                    existingTab,
                                    existingUrl,
                                    priorCommittedUrl,
                                    hasUserGesture = true,
                                    targetUrl = address.value,
                                )
                            } else {
                                null
                            }
                            invalidateDocumentAuthority(entry)
                            val owner = entry.owner
                            val next = owner.beginNavigation(entry.context.tabId, address, operation())
                            entry.request = next
                            entry.suppressed = false
                            entry.admission = NavigationAdmission(address.value)
                            entry.historyPosition = null
                            entry.currentTitle = null
                            entry.loadProgress = 0
                            entry.hasConfirmedMediaCue = false
                            entry.locationCommittedAtMillis = 0L
                            entry.domInteractiveAtMillis = 0L
                            entry.pendingNavFromCommittedUrl = priorCommittedUrl
                            entry.pendingNavStartedAtMillis = System.currentTimeMillis()
                            entry.userNavigatedInSession = true
                            if (entry.awaitingListLanding) {
                                entry.awaitingListLanding = false
                                entry.preListSessionState = null
                                entry.listLandingPageStopped = false
                            }
                            mediaCueStore.clearTab(entry.context.tabId)
                            val cueScope = CueScope(entry.context.tabId, next.epoch, entry.inspectionDocument.revision, entry.session != null)
                            entry.activeCueScope = cueScope
                            entry.challengeScope = cueScope
                            cancelTransientMediaProbes(entry.context)
                            discoveryOrigins.invalidate(entry.context)
                            if (inTabOriginUrl != null && entryLive(entry) && owner.isCurrent(next)) {
                                pushInTabBackOrigin(entry, inTabOriginUrl, address.value)
                                syncHistoryCapabilities(entry)
                            }
                            publish()
                            if (!entryLive(entry) || !owner.isCurrent(next)) return null
                        }
                        session.loadUri(address.value)
                    }
                }
                return null
            }

            override fun onLocationChange(
                session: GeckoSession,
                url: String?,
                perms: MutableList<PermissionDelegate.ContentPermission>,
                hasUserGesture: Boolean,
            ) {
                if (session !== entry.geckoSession || !entryLive(entry) || url.isNullOrBlank()) return
                val previousUrl = entry.currentUrl
                entry.currentUrl = url
                val owner = entry.owner
                val tab = owner.state.tabs.firstOrNull { it.context == entry.context }
                val document = entry.inspectionDocument
                if (tab?.loadState != BrowserLoadState.READY) {
                    if (tab?.loadState == BrowserLoadState.LOADING) {
                        handleLoadingLocationChange(entry, url)
                    }
                    return
                }
                if (url == previousUrl) return
                if (fullscreenOwner === entry &&
                    fullScreenView != null &&
                    !fullscreenLoopEnabled &&
                    previousUrl != null &&
                    fullscreenDurationMillis > 1_500L &&
                    fullscreenPositionMillis >= fullscreenDurationMillis - 3_000L
                ) {
                    recordFullscreenVideoEnded(entry)
                }
                if (entry.session == null && owner === ordinaryController) {
                    val matchedBack = entry.pendingBackTargetUrl == url || entry.inTabBackStack.lastOrNull() == url
                    if (matchedBack) {
                        recordSameDocumentBackIfMatched(entry, url)
                        if (entry.inTabBackStack.isEmpty() && (entry.backFloorMinIndex == null || (entry.lastSessionState?.currentIndex ?: 0) <= (entry.backFloorMinIndex ?: 0))) {
                            entry.userNavigatedInSession = false
                        }
                    } else if (hasRecentUserInteraction(entry, hasUserGesture)) {
                        entry.userNavigatedInSession = true
                        if (entry.awaitingListLanding) {
                            entry.awaitingListLanding = false
                            entry.preListSessionState = null
                            entry.listLandingPageStopped = false
                        }
                        if (previousUrl != null && BrowserInputPolicy.address(previousUrl) != null) {
                            pushInTabBackOrigin(entry, previousUrl, url)
                            syncHistoryCapabilities(entry)
                        }
                    } else if (entry.backFloorMinIndex != null && !entry.userNavigatedInSession) {
                        entry.awaitingListLanding = true
                        entry.listLandingPageStopped = true
                    }
                }
                // Same-document SPA update on a READY page.
                evaluationOwner?.documentInvalidated(entry.view)
                if (entry.session != null && !prepareEntryNavigation(entry)) return
                if (!entryLive(entry)) return
                entry.captureDocumentIdentity = Any(); authenticationDocuments.invalidate(entry)
                jsDialogs.cancel(entry.view); entry.presenceNavigationRevision++
                if (isSelected(entry)) bookmarkNavigationRevision++
                val request = current(entry)
                val privateSess = entry.session
                val lease = entry.lease
                val memory = privateNavigation[entry.context.tabId]
                val previousRevision = document.revision
                entry.inspectionDocument.history(
                    url, entry.currentUrl, false,
                    request != null && !entry.suppressed && entry.admission?.hasStarted() == true,
                    true,
                )
                val observedAddress = entry.inspectionDocument.address
                val observedRevision = entry.inspectionDocument.revision
                if (previousUrl != null && previousUrl.substringBefore('#') == url.substringBefore('#')) {
                    mediaCueStore.promoteRevision(entry.context.tabId, tab.epoch, previousRevision, observedRevision)
                } else {
                    mediaCueStore.clearTab(entry.context.tabId)
                }
                entry.activeCueScope = if (observedAddress != null && request != null && !entry.suppressed) {
                    CueScope(entry.context.tabId, tab.epoch, observedRevision, entry.session != null)
                } else null
                entry.bookmarkAddress = url.takeIf { actual ->
                    request != null && entry.currentUrl == actual &&
                        BrowserInputPolicy.origin(actual) != null && BrowserInputPolicy.origin(actual) == BrowserInputPolicy.origin(tab.address?.value)
                }
                if (isSelected(entry) && discoveryNavigation?.onVisitedHistory(url) == false) invalidateDiscoveryOrigin()
                if (observedAddress != null) entry.lastCommittedUrl = observedAddress
                syncVideoPresence()
                if (privateSess != null && lease != null && request != null && memory != null && owner === privateController) {
                    if (BrowserSameDocumentUpdate.acceptPrivate(
                            owner, request, document,
                            observedAddress, observedRevision, memory, viewUrl = { entry.currentUrl },
                            stillCurrent = {
                                entry.geckoSession === session && entries[entry.context.tabId] === entry && entry.owner === owner &&
                                    owner === privateController && entry.session === privateSess && privateSess === privateSession &&
                                    entry.lease === lease && lease === privateLease && lease.isLive() && privateRuntime.owns(privateSess) &&
                                    privateViews[entry.view] === privateSess && current(entry) === request && !entry.suppressed &&
                                    entry.admission?.hasStarted() == true && entry.inspectionDocument === document &&
                                    document.revision == observedRevision && document.address == observedAddress &&
                                    privateNavigation[entry.context.tabId] === memory
                            },
                        )) publish(persist = false)
                } else if (entry.session == null && owner === ordinaryController && request != null &&
                    BrowserSameDocumentUpdate.accept(
                        owner, request, entry.inspectionDocument,
                        observedAddress, observedRevision,
                        canGoBack = { entry.canGoBack }, canGoForward = { entry.canGoForward },
                        viewUrl = { entry.currentUrl },
                        stillCurrent = {
                            entry.geckoSession === session && entry.owner === owner && owner === ordinaryController &&
                                current(entry) === request && !entry.suppressed &&
                                entry.admission?.hasStarted() == true
                        },
                    )) publish()
            }

            override fun onLoadError(session: GeckoSession, uri: String?, error: WebRequestError): GeckoResult<String>? {
                if (session !== entry.geckoSession) return null
                entry.awaitingListLanding = false
                entry.listLandingPageStopped = false
                entry.preListSessionState = null
                entry.pendingBackTargetUrl = null
                val checkUri = uri ?: entry.currentUrl
                if (checkUri == null || entry.admission?.accepts(checkUri) != true) return null
                if (entry.session != null && !prepareEntryNavigation(entry)) return null
                current(entry)?.let { fail(it, mapGeckoLoadError(error), owner = entry.owner) }
                return null
            }
        }

        val progressDelegate = object : ProgressDelegate {
            override fun onPageStart(session: GeckoSession, url: String) {
                if (session !== entry.geckoSession || !entryLive(entry) || entry.suppressed) return
                val address = BrowserInputPolicy.address(url) ?: return
                if (entry.session != null && !prepareEntryNavigation(entry)) return
                if (!entryLive(entry)) return
                val tabBeforeStart = entry.owner.state.tabs.firstOrNull { it.context == entry.context }
                val previousUrl = entry.currentUrl
                val userInitiatedStart = hasRecentUserInteraction(entry, false)
                val settledListOrigin = entry.awaitingListLanding &&
                    entry.listLandingPageStopped &&
                    tabBeforeStart?.loadState == BrowserLoadState.READY &&
                    userInitiatedStart
                val restoredInTabOrigin = if (
                    entry.session == null &&
                    userInitiatedStart &&
                    (!entry.awaitingListLanding || settledListOrigin) &&
                    entry.pendingBackTargetUrl != address.value &&
                    tabBeforeStart?.loadState == BrowserLoadState.READY &&
                    previousUrl != null &&
                    previousUrl != address.value
                ) {
                    BrowserInputPolicy.address(previousUrl)?.value
                } else {
                    null
                }
                if (userInitiatedStart && restoredInTabOrigin != null) {
                    entry.userNavigatedInSession = true
                } else if (!userInitiatedStart && entry.backFloorMinIndex != null && !entry.userNavigatedInSession) {
                    entry.awaitingListLanding = true
                    entry.listLandingPageStopped = false
                }
                entry.preStartOriginUrl = if (
                    entry.session == null &&
                    previousUrl != null &&
                    previousUrl != address.value &&
                    (tabBeforeStart?.loadState == BrowserLoadState.READY || entry.locationCommittedAtMillis > 0L)
                ) {
                    BrowserInputPolicy.address(previousUrl)?.value
                } else {
                    null
                }
                entry.currentUrl = url
                val loadingBeforeStart = tabBeforeStart?.loadState == BrowserLoadState.LOADING
                entry.loadProgress = if (loadingBeforeStart) entry.loadProgress.coerceIn(0, 15) else 0
                entry.currentTitle = null
                entry.hasConfirmedMediaCue = false
                entry.locationCommittedAtMillis = 0L
                entry.domInteractiveAtMillis = 0L
                entry.pendingNavFromCommittedUrl = null
                entry.pendingNavStartedAtMillis = System.currentTimeMillis()
                evaluationOwner?.documentStarted(current(entry), entry.view)
                invalidateDocumentAuthority(entry)
                entry.jsDocument++; entry.presenceBudget = BrowserVideoPresenceBudget()
                if (isSelected(entry)) videoPresenceController.update(null)
                entry.jsDialogCount = 0; entry.jsDialogsBlocked = false
                jsDialogs.cancel(entry.view)
                if (!entryLive(entry)) return
                if (isSelected(entry) && discoveryNavigation?.onStarted(address.value) == false) invalidateDiscoveryOrigin()
                var request = current(entry)
                val owner = entry.owner
                val tab = owner.state.tabs.firstOrNull { it.context == entry.context } ?: return
                if (request == null || tab.loadState == BrowserLoadState.READY) {
                    request = owner.beginNavigation(entry.context.tabId, address, operation()); entry.request = request
                    entry.historyPosition = null
                    discoveryOrigins.invalidate(entry.context); entry.admission = NavigationAdmission(address.value)
                }
                if (restoredInTabOrigin != null && entryLive(entry) && owner.isCurrent(request)) {
                    if (settledListOrigin) {
                        entry.awaitingListLanding = false
                        entry.preListSessionState = null
                        entry.listLandingPageStopped = false
                    }
                    pushInTabBackOrigin(entry, restoredInTabOrigin, address.value)
                    syncHistoryCapabilities(entry)
                }
                if (tab.loadState == BrowserLoadState.LOADING &&
                    entry.admission?.hasStarted() != true &&
                    entry.admission?.expects(address.value) != true &&
                    (previousUrl == null || address.value != previousUrl)
                ) {
                    entry.admission?.allowRedirect(address.value)
                }
                if (entry.admission?.onStarted(address.value) != true) return
                val acceptedStart = owner.acceptPageStarted(request, address, System.currentTimeMillis())
                if (acceptedStart) {
                    if (entry.loadProgress > 0) {
                        owner.acceptProgress(request, entry.loadProgress, System.currentTimeMillis())
                    }
                    val cueScope = CueScope(entry.context.tabId, request.epoch, entry.inspectionDocument.revision, entry.session != null)
                    entry.activeCueScope = cueScope
                    entry.challengeScope = cueScope
                    if (isSelected(entry)) challengeThirdPartyCookieHint = false
                }
                entry.historyRecorder?.started(
                    request,
                    owner.state.tabs.firstOrNull { it.context == entry.context }, owner.state.selectedTab?.context,
                    entry.view, address.value, entry.admission,
                    currentEntry = current(entry) === request && !entry.suppressed,
                    acceptedStart = acceptedStart,
                    active = entryLive(entry) && isSelected(entry) && foreground && browserSurfaceAllowed(),
                )
                if (isSelected(entry)) cancelFiles()
                publish()
            }

            override fun onProgressChange(session: GeckoSession, progress: Int) {
                if (session !== entry.geckoSession) return
                entry.loadProgress = progress.coerceIn(0, 100)
                current(entry)?.takeIf { entry.admission?.hasStarted() == true }?.let {
                    if (entry.owner.acceptProgress(it, progress, System.currentTimeMillis())) publish(persist = false)
                }
                if (entry.loadProgress >= 55 && entry.locationCommittedAtMillis > 0L) {
                    if (entry.domInteractiveAtMillis == 0L) entry.domInteractiveAtMillis = System.currentTimeMillis()
                    promoteLoadedDocumentIfLive(entry)
                }
            }

            override fun onPageStop(session: GeckoSession, success: Boolean) {
                if ((!success && !isLiveCommittedDocument(entry, immediate = true)) || session !== entry.geckoSession || entry.suppressed) return
                val request = current(entry) ?: return
                val url = entry.currentUrl ?: return
                val address = verifiedMainAddress(entry, url) ?: return
                if (entry.admission?.accepts(address.value) != true) return
                val owner = entry.owner
                val tab = owner.state.tabs.firstOrNull { it.context == entry.context } ?: return
                if (tab.loadState != BrowserLoadState.LOADING) return
                val memory = if (entry.session != null) privateNavigation.getOrPut(entry.context.tabId) { PrivateNavigation() } else null
                val position = entry.historyPosition?.takeIf { memory != null && it in memory.addresses.indices }
                if (entry.session == null && entry.awaitingListLanding) {
                    val freshState = entry.lastSessionState?.takeIf { it !== entry.preListSessionState }
                    if (freshState != null) {
                        entry.backFloorMinIndex = maxOf(entry.backFloorMinIndex ?: 0, freshState.currentIndex)
                        entry.awaitingListLanding = false
                        entry.preListSessionState = null
                        entry.listLandingPageStopped = false
                    } else {
                        entry.listLandingPageStopped = true
                    }
                }
                val canBack = memory?.let { if (position != null) position > 0 else it.index >= 0 } ?: effectiveCanGoBack(entry)
                val canForward = memory?.let { position != null && position < it.addresses.lastIndex } ?: entry.canGoForward
                val nowMillis = System.currentTimeMillis()
                val acceptedFinish = owner.acceptPageFinished(request, address, canBack, canForward, nowMillis)
                if (acceptedFinish) {
                    entry.lastCommittedUrl = address.value
                    entry.locationCommittedAtMillis = 0L
                    entry.domInteractiveAtMillis = 0L
                    entry.pendingNavFromCommittedUrl = null
                    entry.pendingNavStartedAtMillis = 0L
                    entry.pendingBackTargetUrl = null
                    entry.preStartOriginUrl = null
                    memory?.committed(address.value, position)
                    entry.historyRecorder?.finished(
                        request,
                        owner.state.tabs.firstOrNull { it.context == entry.context }, owner.state.selectedTab?.context,
                        entry.view, entry.currentUrl, address.value, entry.admission, entry.currentTitle,
                        currentEntry = current(entry) === request && !entry.suppressed, acceptedFinish = true,
                        active = entryLive(entry) && isSelected(entry) && foreground && browserSurfaceAllowed(), nowMillis = nowMillis,
                    )
                    val preFinishRevision = entry.inspectionDocument.revision
                    entry.inspectionDocument.finished(address.value, entry.currentUrl)
                    val finishedRevision = entry.inspectionDocument.revision
                    mediaCueStore.promoteRevision(entry.context.tabId, tab.epoch, preFinishRevision, finishedRevision)
                    val cueScope = if (entry.inspectionDocument.address != null) {
                        CueScope(entry.context.tabId, tab.epoch, finishedRevision, entry.session != null)
                    } else null
                    entry.activeCueScope = cueScope
                    entry.challengeScope = cueScope ?: CueScope(entry.context.tabId, tab.epoch, finishedRevision, entry.session != null)
                    if (entryLive(entry) && isSelected(entry) && entry.session == null && foreground)
                        evaluationOwner?.documentFinished(request, entry.view, entry.inspectionDocument.revision)
                    entry.bookmarkAddress = address.value; entry.presenceNavigationRevision++
                    if (isSelected(entry)) { bookmarkNavigationRevision++; discoveryNavigation?.onFinished() }
                    val isPrivate = entry.session != null
                    val privSession = entry.session
                    geckoOwner.bridge.queryCookies(address.value, isPrivate) { cookieHeader ->
                        if (entryLive(entry) && entry.currentUrl == address.value) {
                            if (privSession != null && privSession.isLive()) {
                                privateRuntime.recordCookie(privSession, address.value, cookieHeader)
                            } else if (privSession == null) {
                                BrowserInputPolicy.origin(address.value)?.let { origin ->
                                    if (cookieHeader.isNullOrBlank()) entry.originCookies.remove(origin)
                                    else entry.originCookies[origin] = cookieHeader
                                }
                            }
                        }
                    }
                    publish()
                }
            }

            override fun onSessionStateChange(session: GeckoSession, sessionState: GeckoSession.SessionState) {
                if (session === entry.geckoSession && entry.session == null && entryLive(entry)) {
                    val prev = entry.preListSessionState
                    entry.lastSessionState = sessionState
                    if (entry.awaitingListLanding && sessionState !== prev) {
                        entry.backFloorMinIndex = maxOf(entry.backFloorMinIndex ?: 0, sessionState.currentIndex)
                        if (entry.listLandingPageStopped) {
                            entry.awaitingListLanding = false
                            entry.preListSessionState = null
                            entry.listLandingPageStopped = false
                        }
                    }
                    syncHistoryCapabilities(entry)
                }
            }
        }
        gs.progressDelegate = progressDelegate
        entry.settleLoadedIfReady = { progressDelegate.onPageStop(gs, true) }

        gs.contentDelegate = object : ContentDelegate {
            override fun onTitleChange(session: GeckoSession, title: String?) {
                if (session !== entry.geckoSession) return
                entry.currentTitle = title
                current(entry)?.takeIf { entry.admission?.accepts(entry.currentUrl ?: "") == true }?.let {
                    if (entry.owner.acceptTitle(it, title, System.currentTimeMillis())) publish(persist = false)
                }
                if (!title.isNullOrBlank() && entry.locationCommittedAtMillis > 0L) {
                    if (entry.domInteractiveAtMillis == 0L) entry.domInteractiveAtMillis = System.currentTimeMillis()
                    promoteLoadedDocumentIfLive(entry)
                }
            }

            override fun onFullScreen(session: GeckoSession, fullScreen: Boolean) {
                if (session !== entry.geckoSession || !entryLive(entry)) return
                if (fullScreen) {
                    if (fullscreenOwner === entry && fullScreenView === entry.view) return
                    if (!canAct() || !isSelected(entry) || !foreground || state.selectedTab?.loadState in setOf(BrowserLoadState.CANCELLED, BrowserLoadState.FAILED)) {
                        runCatching { session.exitFullScreen() }; return
                    }
                    if ((entry.session != null && !prepareEntryNavigation(entry)) || !dismissTransientUi() || !entryLive(entry)) {
                        runCatching { session.exitFullScreen() }; return
                    }
                    entry.captureDocumentIdentity = Any()
                    fullScreenView = entry.view
                    fullscreenOwner = entry
                    fullscreenLoopEnabled = false
                    geckoOwner.bridge.setFullscreenControlsHidden(session, true)
                    geckoOwner.bridge.setVideoLoop(session, false) { }
                    if (!recoverAbortedNavigationToCommittedDocument(entry)) {
                        promoteLoadedDocumentIfLive(entry)
                    }
                } else if (fullscreenOwner === entry) {
                    clearFullscreenState(notifyGecko = false)
                }
            }

            override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                if (session === entry.geckoSession && entryLive(entry) && isSelected(entry)) {
                    notice = BrowserNotice.Resource(com.easysavevideo.app.R.string.br7_download_not_started)
                    recoverAbortedNavigationToCommittedDocument(entry)
                } else if (session === entry.geckoSession && entryLive(entry)) {
                    recoverAbortedNavigationToCommittedDocument(entry)
                }
            }

            override fun onCrash(session: GeckoSession) { handleRendererLoss(session) }
            override fun onKill(session: GeckoSession) { handleRendererLoss(session) }

            private fun handleRendererLoss(session: GeckoSession) {
                if (session !== entry.geckoSession) return
                val belongs = authenticationEntry(entry.context) === entry
                val privateSessionAffected = entry.session != null && entry.session === privateSession
                if (privateSessionAffected && !protectPrivateTransition()) blockPrivateExposure(retire = false)
                if (belongs) {
                    invalidateDocumentAuthority(entry)
                    if (isSelected(entry)) { try { cancelFiles(); hideFullscreen() } catch (_: Exception) { } }
                    entry.historyRecorder?.cancel(); entries.remove(entry.context.tabId)
                    entry.owner.rendererGone(setOf(entry.context.tabId))
                    history.remove(entry.context.tabId); discoveryOrigins.invalidate(entry.context)
                }
                val releasedOk = releaseView(entry.view, entry.geckoSession, rendererDead = true)
                if (!releasedOk && entry.session != null) blockPrivateExposure(retire = false)
                if (privateSessionAffected) exitPrivateSession()
                if (belongs && !closed) {
                    errors.report(ErrorEnvelope(ErrorCode.RENDERER_GONE, ErrorModule.BROWSER, true, UserAction.RETRY))
                    if (!privacyBlocked) notice = BrowserNotice.Resource(
                        if (entry.session != null) com.easysavevideo.app.R.string.br7_private_renderer_stopped
                        else com.easysavevideo.app.R.string.br7_renderer_stopped,
                    )
                    viewRevision++; publish()
                }
            }
        }

        gs.promptDelegate = object : PromptDelegate {
            override fun onAlertPrompt(session: GeckoSession, prompt: PromptDelegate.AlertPrompt): GeckoResult<PromptDelegate.PromptResponse> {
                val result = GeckoResult<PromptDelegate.PromptResponse>()
                showJsDialog(entry, session, prompt.message.orEmpty(), BrowserJsDialogKind.ALERT) { _, _ ->
                    result.complete(prompt.dismiss())
                }
                return result
            }

            override fun onButtonPrompt(session: GeckoSession, prompt: PromptDelegate.ButtonPrompt): GeckoResult<PromptDelegate.PromptResponse> {
                val result = GeckoResult<PromptDelegate.PromptResponse>()
                showJsDialog(entry, session, prompt.message.orEmpty(), BrowserJsDialogKind.CONFIRM) { accepted, _ ->
                    result.complete(
                        prompt.confirm(
                            if (accepted) PromptDelegate.ButtonPrompt.Type.POSITIVE
                            else PromptDelegate.ButtonPrompt.Type.NEGATIVE,
                        ),
                    )
                }
                return result
            }

            override fun onTextPrompt(session: GeckoSession, prompt: PromptDelegate.TextPrompt): GeckoResult<PromptDelegate.PromptResponse> {
                val result = GeckoResult<PromptDelegate.PromptResponse>()
                showJsDialog(entry, session, prompt.message.orEmpty(), BrowserJsDialogKind.PROMPT, prompt.defaultValue.orEmpty()) { accepted, input ->
                    result.complete(if (accepted) prompt.confirm(input.orEmpty()) else prompt.dismiss())
                }
                return result
            }

            override fun onBeforeUnloadPrompt(session: GeckoSession, prompt: PromptDelegate.BeforeUnloadPrompt): GeckoResult<PromptDelegate.PromptResponse> =
                GeckoResult.fromValue(prompt.confirm(AllowOrDeny.DENY))

            override fun onAuthPrompt(session: GeckoSession, prompt: PromptDelegate.AuthPrompt): GeckoResult<PromptDelegate.PromptResponse> {
                if (session === entry.geckoSession && entryLive(entry) && isSelected(entry)) {
                    notice = BrowserNotice.Resource(com.easysavevideo.app.R.string.br7_http_auth)
                }
                return GeckoResult.fromValue(prompt.dismiss())
            }

            override fun onFilePrompt(session: GeckoSession, prompt: PromptDelegate.FilePrompt): GeckoResult<PromptDelegate.PromptResponse> {
                val result = GeckoResult<PromptDelegate.PromptResponse>()
                val tab = state.selectedTab
                val origin = BrowserInputPolicy.origin(entry.currentUrl)
                if (!canAct() || session !== entry.geckoSession || !entryLive(entry) || !isSelected(entry) || !foreground ||
                    tab?.context != entry.context || tab.loadState in setOf(BrowserLoadState.CANCELLED, BrowserLoadState.FAILED) ||
                    origin == null || entries[entry.context.tabId] !== entry ||
                    prompt.type == PromptDelegate.FilePrompt.Type.FOLDER) {
                    result.complete(prompt.dismiss()); return result
                }
                if ((entry.session != null && !prepareEntryNavigation(entry)) || !dismissTransientUi() || !entryLive(entry)) {
                    result.complete(prompt.dismiss()); return result
                }
                entry.captureDocumentIdentity = Any()
                val choice = FileChoice(
                    entry.context, tab.epoch, origin,
                    BrowserInputPolicy.safeAcceptTypes(prompt.mimeTypes?.mapNotNull { it }?.toTypedArray() ?: emptyArray<String>()),
                    prompt.type == PromptDelegate.FilePrompt.Type.MULTIPLE,
                ) { uris ->
                    val response = when {
                        uris.isNullOrEmpty() -> prompt.dismiss()
                        prompt.type == PromptDelegate.FilePrompt.Type.MULTIPLE -> prompt.confirm(context, uris)
                        else -> prompt.confirm(context, uris.first())
                    }
                    result.complete(response)
                }
                fileChoice = choice; onChooseFiles(choice)
                return result
            }
        }

        gs.permissionDelegate = object : PermissionDelegate {
            override fun onAndroidPermissionsRequest(session: GeckoSession, permissions: Array<out String>?, callback: PermissionDelegate.Callback) {
                callback.reject()
            }

            override fun onMediaPermissionRequest(
                session: GeckoSession, uri: String,
                video: Array<out PermissionDelegate.MediaSource>?, audio: Array<out PermissionDelegate.MediaSource>?,
                callback: PermissionDelegate.MediaCallback,
            ) {
                callback.reject()
                if (foreground && browserSurfaceAllowed() && isSelected(entry) && current(entry) != null) {
                    notice = BrowserNotice.PermissionDenied(
                        BrowserPermissionKind.CAMERA_OR_MICROPHONE,
                        if (entry.session == null) BrowserInputPolicy.origin(uri) else null,
                    )
                }
            }

            override fun onContentPermissionRequest(
                session: GeckoSession,
                perm: PermissionDelegate.ContentPermission,
            ): GeckoResult<Int> {
                val decision = when (perm.permission) {
                    PermissionDelegate.PERMISSION_AUTOPLAY_INAUDIBLE -> PermissionDelegate.ContentPermission.VALUE_ALLOW
                    PermissionDelegate.PERMISSION_STORAGE_ACCESS ->
                        if (settings.acceptThirdPartyCookies) PermissionDelegate.ContentPermission.VALUE_ALLOW
                        else PermissionDelegate.ContentPermission.VALUE_DENY
                    PermissionDelegate.PERMISSION_GEOLOCATION -> {
                        if (foreground && browserSurfaceAllowed() && isSelected(entry) && current(entry) != null) {
                            notice = BrowserNotice.PermissionDenied(
                                BrowserPermissionKind.LOCATION,
                                if (entry.session == null) BrowserInputPolicy.origin(perm.uri) else null,
                            )
                        }
                        PermissionDelegate.ContentPermission.VALUE_DENY
                    }
                    else -> PermissionDelegate.ContentPermission.VALUE_DENY
                }
                return GeckoResult.fromValue(decision)
            }
        }

        gs.scrollDelegate = object : ScrollDelegate {
            override fun onScrollChanged(session: GeckoSession, scrollX: Int, scrollY: Int) {
                if (session === entry.geckoSession && entryLive(entry) && isSelected(entry)) {
                    notifyVideoPresenceInteraction()
                }
            }
        }

        gs.mediaSessionDelegate = object : MediaSession.Delegate {
            override fun onActivated(session: GeckoSession, mediaSession: MediaSession) {
                if (session !== entry.geckoSession || !entryLive(entry)) return
                entry.activeMediaSession = mediaSession
                if (entry.session != null) {
                    privateRuntime.attachMediaSession(entry.view, mediaSession)
                    resumeSelectedPrivateAudio()
                }
                if (!recoverAbortedNavigationToCommittedDocument(entry)) {
                    promoteLoadedDocumentIfLive(entry)
                }
            }

            override fun onDeactivated(session: GeckoSession, mediaSession: MediaSession) {
                if (session !== entry.geckoSession) return
                if (entry.activeMediaSession === mediaSession) entry.activeMediaSession = null
                if (entry.session != null) privateRuntime.attachMediaSession(entry.view, null)
            }

            override fun onPlay(session: GeckoSession, mediaSession: MediaSession) {
                if (session !== entry.geckoSession || !entryLive(entry) || !isSelected(entry)) return
                fullscreenMediaPaused = false
                fullscreenMediaEnded = false
                if (!recoverAbortedNavigationToCommittedDocument(entry)) {
                    promoteLoadedDocumentIfLive(entry)
                }
                if (fullScreenView != null) {
                    geckoOwner.bridge.setFullscreenControlsHidden(session, true)
                    fullscreenMediaControlPulse++
                }
            }

            override fun onPause(session: GeckoSession, mediaSession: MediaSession) {
                if (session !== entry.geckoSession || !entryLive(entry) || !isSelected(entry)) return
                if (fullScreenView != null &&
                    fullscreenLoopEnabled &&
                    fullscreenDurationMillis > 1_500L &&
                    fullscreenPositionMillis >= fullscreenDurationMillis - 900L
                ) {
                    runCatching {
                        mediaSession.seekTo(0.0, false)
                        mediaSession.play()
                    }
                    fullscreenMediaPaused = false
                    fullscreenPositionMillis = 0L
                    fullscreenMediaControlPulse++
                    return
                }
                if (fullScreenView != null &&
                    !fullscreenLoopEnabled &&
                    fullscreenDurationMillis > 1_500L &&
                    fullscreenPositionMillis >= fullscreenDurationMillis - 900L
                ) {
                    recordFullscreenVideoEnded(entry)
                }
                fullscreenMediaPaused = true
                if (fullScreenView != null) {
                    geckoOwner.bridge.setFullscreenControlsHidden(session, true)
                    fullscreenMediaControlPulse++
                }
            }

            override fun onPositionState(
                session: GeckoSession,
                mediaSession: MediaSession,
                state: MediaSession.PositionState,
            ) {
                if (session !== entry.geckoSession || !entryLive(entry) || !isSelected(entry)) return
                if (fullScreenView == null) return
                if (state.duration.isFinite() && state.duration > 0.0) {
                    fullscreenDurationMillis = (state.duration * 1000.0).toLong().coerceAtLeast(0L)
                }
                if (state.position.isFinite() && state.position >= 0.0) {
                    fullscreenPositionMillis = (state.position * 1000.0).toLong().coerceAtLeast(0L)
                }
            }
        }
    }

    override fun close() {
        evaluationOwner?.invalidate()
        requireMain(); if (closed || closing) return
        closing = true
        cancelTransientMediaProbes()
        revokePrivatePresentationInput()
        if (transitioning || checkingPrivateAudio || retiringPrivate) handler.post { completeClose() }
        else completeClose()
    }

    private fun completeClose() {
        if (closed) return
        if (transitioning || checkingPrivateAudio || retiringPrivate) { handler.post { completeClose() }; return }
        cancelTransientMediaProbes()
        cancelPrivateOpening(); exitPrivateSession()
        closed = true; cancelTransientMediaProbes(); authenticationDocuments.clear(); mediaCueStore.clearAll()
        historyPurgeSubscription?.close(); historyPurgeSubscription = null
        try { jsDialogs.cancel() } catch (_: Exception) { }
        videoPresenceController.close(); handler.removeCallbacks(timeout)
        try { cancelFiles() } catch (_: Exception) { }
        try { hideFullscreen() } catch (_: Exception) { }
        discoveryOrigins.close(); discoveryOrigin = null; discoveryNavigation = null
        val liveEntries = entries.values.toList(); entries.clear(); entriesByGeckoSession.clear()
        liveEntries.forEach { entry -> entry.historyRecorder?.cancel(); releaseView(entry.view, entry.geckoSession) }
        history.clear(); privateNavigation.clear(); challengeThirdPartyCookieHint = false; state = BrowserSessionState()
    }
}

/** Guarded-path cleanup only. Native callbacks may finish or replace the request synchronously. */
internal fun settleOrdinaryAddressRequest(
    owner: BrowserSessionController, request: BrowserRequest,
    stopCurrentEntry: () -> Unit,
): Boolean {
    fun ownLoading() = owner.isCurrent(request) && owner.state.tabs.any {
        it.context == request.context && it.loadState == BrowserLoadState.LOADING
    }
    if (!ownLoading()) return false
    try { stopCurrentEntry() } catch (_: Exception) { /* Still settle only this logical request. */ }
    if (!ownLoading()) return false
    return owner.cancelNavigation(request.context.tabId) != null
}

internal fun mapGeckoLoadError(error: WebRequestError?): ErrorCode = when {
    error == null -> ErrorCode.PAGE_LOAD_FAILED
    error.category == WebRequestError.ERROR_CATEGORY_SECURITY ||
        error.code == WebRequestError.ERROR_SECURITY_SSL ||
        error.code == WebRequestError.ERROR_SECURITY_BAD_CERT ||
        error.code == WebRequestError.ERROR_BAD_HSTS_CERT -> ErrorCode.TLS_REJECTED
    error.code == WebRequestError.ERROR_NET_TIMEOUT -> ErrorCode.NETWORK_TIMEOUT
    error.code in setOf(
        WebRequestError.ERROR_UNKNOWN_HOST,
        WebRequestError.ERROR_CONNECTION_REFUSED,
        WebRequestError.ERROR_OFFLINE,
        WebRequestError.ERROR_NET_RESET,
        WebRequestError.ERROR_NET_INTERRUPT,
    ) -> ErrorCode.NETWORK_UNAVAILABLE
    else -> ErrorCode.PAGE_LOAD_FAILED
}

internal fun isAllowedSubframeUrl(rawUrl: String?): Boolean {
    if (rawUrl.isNullOrBlank()) return false
    val trimmed = rawUrl.trim()
    if (trimmed.length !in 1..8192 || trimmed.any { it < ' ' || it == '\u007f' } || '\\' in trimmed) return false
    if (BrowserInputPolicy.address(trimmed) != null) return true
    return trimmed.equals("about:blank", ignoreCase = true) ||
        trimmed.equals("about:srcdoc", ignoreCase = true) ||
        trimmed.startsWith("blob:https://", ignoreCase = true) ||
        trimmed.startsWith("blob:http://", ignoreCase = true)
}

/** Subresource challenge domain matching for suggesting user-controlled third-party cookies. */
internal fun isThirdPartyChallengeSubresource(url: String?, isMainFrame: Boolean): Boolean {
    if (isMainFrame || url.isNullOrBlank() || url.length > 8192) return false
    val uri = runCatching { URI(url) }.getOrNull()
        ?: runCatching { URI(url.substringBefore('?').substringBefore('#')) }.getOrNull()
        ?: return false
    val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
    if (scheme != "https" && scheme != "http") return false
    if (uri.rawUserInfo != null) return false
    val rawHost = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
    if (rawHost.isBlank()) return false
    val host = if (rawHost.contains(':')) rawHost else IDN.toASCII(rawHost)
    val path = (uri.path ?: uri.rawPath).orEmpty().lowercase(Locale.ROOT)
    return when {
        host == "challenges.cloudflare.com" || host.endsWith(".challenges.cloudflare.com") -> true
        host == "hcaptcha.com" || host.endsWith(".hcaptcha.com") -> true
        host == "www.recaptcha.net" -> true
        host == "www.google.com" && (path == "/recaptcha" || path.startsWith("/recaptcha/")) -> true
        else -> false
    }
}

/** Interactive challenge pages (403/503 with cf-mitigated: challenge) need browser rendering rather than fatal HTTP error replacement. */
internal fun isInteractiveChallengeHttpError(
    statusCode: Int,
    mimeType: String?,
    headers: Map<String, String>?,
): Boolean {
    if (statusCode != 403 && statusCode != 503) return false
    if (!mimeType.isNullOrBlank() &&
        !mimeType.equals("text/html", ignoreCase = true) &&
        !mimeType.equals("application/xhtml+xml", ignoreCase = true)) return false
    return headers?.entries?.any { (name, value) ->
        name.equals("cf-mitigated", ignoreCase = true) &&
            value.split(',').any { it.trim().equals("challenge", ignoreCase = true) }
    } == true
}
