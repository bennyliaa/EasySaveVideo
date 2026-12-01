package com.easysavevideo.discovery

import com.easysavevideo.core.model.DiscoveryMode
import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.core.model.OperationContext
import com.easysavevideo.core.model.RepeatPolicy
import com.easysavevideo.core.model.ResourceBudget
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Serialized coordinator. Runtime.execute and cancellation hooks must return promptly; provider search
 * and parsing run in the isolated runtime. A durable store is injected separately by Android's data layer.
 * No Provider, candidate, or discovery event can start a save or recording.
 */
class VideoDiscoveryCoordinator(
    private val registry: ProviderRegistry,
    private val runtime: ProviderRuntime,
    private val durableStore: DiscoveryStore,
    private val timer: DiscoveryTimer,
    private val clock: EpochClock = EpochClock(System::currentTimeMillis),
    private var limits: DiscoveryLimits = DiscoveryLimits(),
    private val sourceConfigurationKey: String? = null,
    private val sessionAdmission: SessionCandidateAdmission? = null,
    private val providerCallbackLatency: ProviderCallbackLatencyRecorder? = null,
    private val commonsStageDiagnostics: CommonsStageDiagnosticsRecorder? = null,
    private val blacklistedDomains: () -> Set<String> = { emptySet() },
    private val progressivePageFill: Boolean = false,
    private val requireTitleMatchQuery: Boolean = false,
    private val excludedPageUrls: () -> Set<String> = { emptySet() },
    private val retryDelayMillis: (Int) -> Long = { attempt -> (if (attempt == 1) 1000L else 3000L) + ThreadLocalRandom.current().nextLong(251) },
) : AutoCloseable {
    /** Preserve the old fully positional constructor as well as trailing retry lambdas. */
    constructor(registry: ProviderRegistry, runtime: ProviderRuntime, durableStore: DiscoveryStore,
        timer: DiscoveryTimer, clock: EpochClock, limits: DiscoveryLimits, sourceConfigurationKey: String?,
        retryDelayMillis: (Int) -> Long) : this(registry, runtime, durableStore, timer, clock, limits,
            sourceConfigurationKey, null, null, null, { emptySet() }, false, false, { emptySet() }, retryDelayMillis)

    constructor(registry: ProviderRegistry, runtime: ProviderRuntime, durableStore: DiscoveryStore,
        timer: DiscoveryTimer, clock: EpochClock, limits: DiscoveryLimits, sourceConfigurationKey: String?,
        sessionAdmission: SessionCandidateAdmission?, retryDelayMillis: (Int) -> Long) : this(registry,
            runtime, durableStore, timer, clock, limits, sourceConfigurationKey, sessionAdmission, null, null, { emptySet() }, false, false, { emptySet() }, retryDelayMillis)

    constructor(registry: ProviderRegistry, runtime: ProviderRuntime, durableStore: DiscoveryStore,
        timer: DiscoveryTimer, clock: EpochClock, limits: DiscoveryLimits, sourceConfigurationKey: String?,
        sessionAdmission: SessionCandidateAdmission?, providerCallbackLatency: ProviderCallbackLatencyRecorder?,
        retryDelayMillis: (Int) -> Long) : this(registry, runtime, durableStore, timer, clock, limits,
            sourceConfigurationKey, sessionAdmission, providerCallbackLatency, null, { emptySet() }, false, false, { emptySet() }, retryDelayMillis)

    private fun matchesTitleRequirement(title: String?, query: String): Boolean =
        !requireTitleMatchQuery || QueryRelevanceMatcher.titleContainsQuery(title, query)

    private fun isUrlExcluded(url: String, blocked: Set<String>, excluded: Set<String>): Boolean =
        (blocked.isNotEmpty() && SiteBlacklistPolicy.isBlocked(url, blocked)) ||
            (excluded.isNotEmpty() && DownloadedPageUrlNormalizer.matches(url, excluded))

    private data class ActiveRequest(
        val provider: VideoSearchProvider,
        val descriptor: ProviderDescriptor,
        val request: SearchRequest,
        val viewRevision: Long,
        var operation: DiscoveryOperation,
        var handle: CancellationHandle? = null,
        var retry: CancellationHandle? = null,
        var inFlight: Boolean = false,
        val explicitCandidateId: String? = null,
        val summaryGeneration: Long = 0,
        val authority: ProviderAuthorityView? = null,
    )
    private val summaryFence = VerificationSummaryFence()
    private var latencySession: ProviderCallbackLatencyRecorder.Session? = null
    private var commonsStageSession: CommonsStageDiagnosticsRecorder.Session? = null
    private val lock = Any()
    private var store: DiscoveryStore = durableStore
    private var incognitoStore: InMemoryDiscoveryStore? = null
    private var cachedAvailable: Int? = null
    private var cachedProgress: Map<String, ProviderProgress?>? = null
    private var cachedProgressDescriptors: Map<String, ProviderDescriptor>? = null
    private var current: DiscoveryCheckpoint? = null
        set(value) { field = value; cachedAvailable = null; cachedProgress = null }
    private var epoch = 0L
    private var operationSequence = 0L
    private val scheduler = DiscoveryScheduler(limits)
    private val pool = ResultPool(limits.poolCapacity)
    private var pendingPool = PendingCandidatePool(limits.poolCapacity)
    private val sessionProgress = mutableMapOf<String, ProviderProgress>()
    // At most the registry's 32 sources. Views are never persisted or renewed for old candidates.
    private val sourceAuthorities = mutableMapOf<String, ProviderAuthorityView>()
    private val observedAuthorityDescriptors = mutableMapOf<String, ProviderDescriptor>()
    private val retiredAuthoritySources = mutableSetOf<String>()
    init { require(sourceConfigurationKey == null || sourceConfigurationKey.matches(Regex("[a-f0-9]{64}"))) }
    private val active = ConcurrentHashMap<String, ActiveRequest>()
    private val lifecycleSuspensionGeneration = AtomicLong(0)
    private val appliedLifecycleSuspensionGeneration = AtomicLong(0)
    private val lifecycleUpdatePending: Boolean get() = lifecycleSuspensionGeneration.get() != appliedLifecycleSuspensionGeneration.get()
    private val powerSuspensionGeneration = AtomicLong(0)
    private val appliedPowerSuspensionGeneration = AtomicLong(0)
    private val powerPolicyUpdatePending: Boolean get() = powerSuspensionGeneration.get() != appliedPowerSuspensionGeneration.get()
    private val sourceConfigurationSuspended = java.util.concurrent.atomic.AtomicBoolean(false)
    private val gateOpen: Boolean get() = scheduler.gateOpen && !lifecycleUpdatePending && !powerPolicyUpdatePending &&
        !sourceConfigurationSuspended.get()
    private val health = mutableMapOf<String, ProviderHealth>()
    private data class NoNewPages(val queryKey: String, val providerVersion: String, val count: Int)
    private val noNewPages = mutableMapOf<String, NoNewPages>()
    private val consecutiveEmptyDemands = mutableMapOf<String, Int>()
    private var pumping = false
    private var roundRobin = 0
    private var targetPageIndex = 0
    private var progressiveStepsForDemand = 0
    private var cooldownWakeup: CancellationHandle? = null
    private var terminalState: DiscoveryState? = null
    private var lastError: DiscoveryError? = null
    private var closed = false

    private fun isTargetPageSatisfied(checkpoint: DiscoveryCheckpoint? = current): Boolean {
        val cp = checkpoint ?: return true
        if (cp.profile.query.isBlank()) return true
        val target = cp.pool.pages.firstOrNull { it.pageIndex == targetPageIndex } ?: return false
        return target.orderedResultIds.size >= limits.pageSize
    }

    fun start(sessionId: String, profile: SearchProfile, incognito: Boolean = false,
        allowSessionCandidateVerification: Boolean = false, diagnosticsCapture: CommonsStageCapture? = null): SessionStamp = synchronized(lock) {
        check(!closed)
        sessionAdmission?.revoke()
        cancelAll(); pendingPool.clear(); explicitlyAttempted.clear(); sessionProgress.clear(); clearAuthorityState()
        latencySession = providerCallbackLatency?.beginSession()
        commonsStageDiagnostics?.endSession(commonsStageSession)
        commonsStageSession = commonsStageDiagnostics?.beginSession(diagnosticsCapture)
        incognitoStore?.clear()
        incognitoStore = if (incognito) InMemoryDiscoveryStore() else null
        store = incognitoStore ?: durableStore
        val previousEpoch = try { store.transaction { checkpoint(sessionId)?.stamp?.epoch ?: 0 } }
        catch (_: Exception) { current = null; failStorage(); throw DiscoveryFailure(DiscoveryError.STORAGE_UNAVAILABLE) }
        epoch = maxOf(epoch, previousEpoch) + 1
        val stamp = SessionStamp(sessionId, epoch)
        val checkpoint = DiscoveryCheckpoint(stamp, profile.copy(filters = profile.filters.copy(sourceNamespaces = profile.filters.sourceNamespaces.toSet())),
            sourceConfigurationKey = sourceConfigurationKey)
        try { store.transaction { putCheckpoint(checkpoint) }; current = checkpoint; terminalState = null; lastError = null
        } catch (failure: Exception) { current = null; failStoreOperation(failure) }
        noNewPages.clear()
        consecutiveEmptyDemands.clear()
        targetPageIndex = 0
        progressiveStepsForDemand = 0
        if (current != null) {
            if (allowSessionCandidateVerification && profile.query.isNotBlank()) sessionAdmission?.beginUserSearch(stamp, profile.queryKey)
            beginRound(); pump()
        }
        stamp
    }

    /** Resume only a complete committed checkpoint. In-flight operations are never restored. */
    fun restore(sessionId: String, requireExplicitSearch: Boolean = false): Boolean = synchronized(lock) {
        check(!closed); sessionAdmission?.revoke(); cancelAll(); pendingPool.clear(); explicitlyAttempted.clear(); sessionProgress.clear(); clearAuthorityState(); current = null; incognitoStore?.clear(); incognitoStore = null; store = durableStore
        latencySession = providerCallbackLatency?.beginSession()
        commonsStageDiagnostics?.endSession(commonsStageSession)
        commonsStageSession = null
        try {
            val previous = store.transaction { checkpoint(sessionId) } ?: return false
            epoch = maxOf(epoch, previous.stamp.epoch) + 1
            val changed = previous.sourceConfigurationKey != sourceConfigurationKey || requireExplicitSearch
            val nextStamp = SessionStamp(sessionId, epoch)
            val restoredPool = if (changed) PoolState() else {
                val scrubbed = scrubBlockedPool(
                    previous.pool.copy(pages = previous.pool.pages.map { it.copy(stamp = nextStamp) }),
                    blacklistedDomains(),
                    previous.profile.query,
                    excludedPageUrls(),
                )
                if (progressivePageFill) {
                    store.transaction {
                        pool.repackPagesAfterScrub(
                            scrubbed,
                            nextStamp,
                            limits.pageSize,
                            previous.profile.historyPolicy,
                            previous.profile.sortOrder,
                            previous.profile.query,
                        ) { seen(previous.profile.profileId, it) }
                    }
                } else {
                    scrubbed
                }
            }
            current = previous.copy(stamp = nextStamp,
                pool = restoredPool,
                sourceConfigurationKey = sourceConfigurationKey,
                queryAuthorized = previous.queryAuthorized && !changed)
            store.transaction {
                if (changed) resetProgress(previous.profile.profileId)
                putCheckpoint(current!!)
            }
            targetPageIndex = 0
            progressiveStepsForDemand = 0
            terminalState = null; lastError = null; noNewPages.clear(); consecutiveEmptyDemands.clear(); beginRound(); pump(); true
        } catch (failure: Exception) { current = null; failStoreOperation(failure); false }
    }

    /** Capture this generation before reading adapter foreground/visibility/media-priority flags. */
    fun currentSuspensionGeneration(): Long = lifecycleSuspensionGeneration.get()

    fun suspendImmediately(): Long {
        sessionAdmission?.revoke()
        summaryFence.invalidate()
        val generation = lifecycleSuspensionGeneration.incrementAndGet()
        active.values.forEach { it.operation.cancellation.cancel() }
        return generation
    }

    /** Nonblocking fence for adapters about to enqueue a policy change, even during a store commit.
     * Pass the returned generation with its snapshot if the adapter does not coalesce to latest state.
     * This latch is separate from lifecycle and cannot reopen foreground/visibility/Save/Record gates.
     */
    fun suspendPowerImmediately(): Long {
        sessionAdmission?.revoke()
        summaryFence.invalidate()
        val generation = powerSuspensionGeneration.incrementAndGet()
        active.values.forEach { it.operation.cancellation.cancel() }
        return generation
    }

    /** A changed observation (or an immediate fence) retires automatic demand, without refunding
     * attempts. Relaxation never launches work. Another explicit user-demand action is required.
     * Generation fencing keeps a newer immediate suspension closed if an older update was queued.
     */
    fun setPowerSignals(signals: DiscoveryPowerSignals, suspensionGeneration: Long = powerSuspensionGeneration.get()) = synchronized(lock) {
        require(suspensionGeneration >= 0 && suspensionGeneration <= powerSuspensionGeneration.get())
        if (closed || suspensionGeneration < appliedPowerSuspensionGeneration.get()) return
        val fenced = suspensionGeneration != appliedPowerSuspensionGeneration.get()
        if (scheduler.powerSignals == signals && !fenced) return
        scheduler.powerSignals(signals)
        sessionAdmission?.revoke()
        cancelAll()
        appliedPowerSuspensionGeneration.set(suspensionGeneration)
    }

    fun currentCheckpoint(): DiscoveryCheckpoint? = synchronized(lock) { current?.detached() }
    fun pendingCandidates(): List<PendingVideoCandidate> = synchronized(lock) {
        refreshAuthorityState()
        if (closed || current == null) emptyList() else {
            val blocked = blacklistedDomains()
            val excluded = excludedPageUrls()
            val query = current?.profile?.query.orEmpty()
            pendingPool.snapshot(query)
                .filterNot { isUrlExcluded(it.canonicalPageUrl, blocked, excluded) }
                .filter { matchesTitleRequirement(it.sourceReported?.title, query) }
        }
    }
    /** Explicit demand uses the existing runtime/pipeline, scheduler budget and commit fences.
     * One attempt per candidate per session; repeated clicks never refund or resend requests. */
    private val explicitlyAttempted = mutableSetOf<String>()
    fun invalidateVerificationSummary() { summaryFence.invalidate() }
    fun verificationGeneration(): Long = summaryFence.generation
    fun verificationSummary(): VerificationSummary? = synchronized(lock) {
        refreshAuthorityState(); summaryFence.snapshot()
    }
    fun verifyPending(stamp: SessionStamp, candidateId: String): Boolean = synchronized(lock) {
        refreshAuthorityState()
        val checkpoint = current ?: return false
        if (closed || !gateOpen || checkpoint.stamp != stamp || !checkpoint.queryAuthorized ||
            candidateId in explicitlyAttempted || explicitlyAttempted.size >= limits.poolCapacity) return false
        val candidate = pendingPool.snapshot().find { it.candidateId == candidateId } ?: return false
        val blocked = blacklistedDomains()
        if (SiteBlacklistPolicy.isBlocked(candidate.canonicalPageUrl, blocked)) {
            scrubPendingPool(blocked)
            return false
        }
        val source = registry.all().find { it.descriptor.id in candidate.provenance && !active.containsKey(it.descriptor.id) && it.refusal(checkpoint.profile) == null } ?: return false
        if (!scheduler.roundActive) scheduler.beginRound(availableCount())
        if (!scheduler.canLaunch(source.descriptor.id, availableCount())) return false
        if (source.searchBudget != null && sessionAdmission != null && !sessionAdmission.permitsSource(checkpoint.stamp)) return false
        val descriptor = source.descriptor.detachedDescriptor()
        val authority = sourceAuthorities[descriptor.id]
        if (source.requiresAuthority && (authority == null || authority.descriptor != descriptor || !authority.isCurrent(clock.nowMillis()))) return false
        val pendingDescriptor = descriptor
        val provider = object : VideoSearchProvider {
            override val descriptor = pendingDescriptor
            override val requiresAuthority = authority != null
            override fun refusal(profile: SearchProfile): DiscoveryError? = source.refusal(profile)
            override fun search(request: SearchRequest, operation: DiscoveryOperation): ProviderPage =
                ProviderPage(candidates = listOf(CandidateUrl(candidate.canonicalPageUrl, candidate.sourceReported)), exhausted = true)
            override fun acquire(request: SearchRequest, operation: DiscoveryOperation): ProviderRequestLease? {
                val original = authority ?: return null
                if (request.expectedDescriptor != descriptor || !original.isCurrent(clock.nowMillis()))
                    throw DiscoveryFailure(DiscoveryError.CANCELLED)
                return object : ProviderRequestLease {
                    override val authority = original
                    override fun search(request: SearchRequest, operation: DiscoveryOperation): ProviderPage =
                        ProviderPage(candidates = listOf(CandidateUrl(candidate.canonicalPageUrl, candidate.sourceReported)), exhausted = true)
                    override fun close() { /* Original request resources have already closed. */ }
                }
            }
        }
        val cancellation = DiscoveryCancellation()
        val deadline = clock.nowMillis() + minOf(4000L, limits.requestDeadlineMillis)
        val operation = DiscoveryOperation(OperationContext("discovery-${++operationSequence}",
            if (source.searchBudget != null) sessionAdmission?.boundDeadline(checkpoint.stamp, deadline) ?: deadline else deadline, cancellation, 0,
            resourceBudget = ResourceBudget(1, limits.maxResponseBytes)), cancellation)
        val request = ActiveRequest(provider, provider.descriptor, SearchRequest(checkpoint.stamp, checkpoint.profile, null, descriptor),
            checkpoint.pool.viewRevision, operation, explicitCandidateId = candidateId, summaryGeneration = summaryFence.generation, authority = authority)
        explicitlyAttempted += candidateId
        pendingPool.mark(candidateId, true)
        active[provider.descriptor.id] = request
        launch(request, availableCount())
        if (!request.inFlight) pendingPool.mark(candidateId, false)
        true
    }
    /** Irreversible for this coordinator: lifecycle/power callbacks cannot reopen an edited source set. */
    fun suspendSourcesImmediately() {
        sessionAdmission?.revoke()
        summaryFence.invalidate()
        sourceConfigurationSuspended.set(true)
        active.values.forEach { it.operation.cancellation.cancel() }
    }

    private fun reconcileGateTransition(wasOpen: Boolean) {
        if (!gateOpen) { sessionAdmission?.revoke(); cancelAll(endRound = false) }
        else if (!wasOpen && !closed) {
            // Immediate suspension may precede a coalesced UI resume. Retire the cancelled
            // operation/accounting before reopening; its late failure is not source health.
            cancelAll(endRound = false)
            if (scheduler.roundActive) terminalState = null
            pump()
        }
    }

    /** A queued resume cannot clear a newer immediate foreground or Save/Record suspension. */
    fun setVisibility(foreground: Boolean, discoveryVisible: Boolean,
        suspensionGeneration: Long = currentSuspensionGeneration()) = synchronized(lock) {
        require(suspensionGeneration >= 0 && suspensionGeneration <= lifecycleSuspensionGeneration.get())
        if (suspensionGeneration < appliedLifecycleSuspensionGeneration.get()) return
        val wasOpen = gateOpen
        scheduler.visibility(foreground, discoveryVisible)
        appliedLifecycleSuspensionGeneration.set(suspensionGeneration)
        reconcileGateTransition(wasOpen)
    }
    fun setPriority(saveActive: Boolean, recordingActive: Boolean) = synchronized(lock) {
        val wasOpen = gateOpen
        scheduler.priority(saveActive, recordingActive)
        reconcileGateTransition(wasOpen)
    }
    /** Apply visibility and media-priority atomically so reopening never revokes an active session lease on an intermediate closed gate. */
    fun setLifecycle(foreground: Boolean, discoveryVisible: Boolean, saveActive: Boolean, recordingActive: Boolean,
        suspensionGeneration: Long = currentSuspensionGeneration()) = synchronized(lock) {
        require(suspensionGeneration >= 0 && suspensionGeneration <= lifecycleSuspensionGeneration.get())
        if (suspensionGeneration < appliedLifecycleSuspensionGeneration.get()) return
        val wasOpen = gateOpen
        scheduler.priority(saveActive, recordingActive)
        scheduler.visibility(foreground, discoveryVisible)
        appliedLifecycleSuspensionGeneration.set(suspensionGeneration)
        reconcileGateTransition(wasOpen)
    }
    fun setMode(mode: DiscoveryMode) = synchronized(lock) {
        val previous = scheduler.mode
        if (previous == mode) return
        scheduler.mode(mode)
        // Invalidate every old retry context when lowering the budget. Uncooperative old workers
        // cannot be forcibly killed; the runtime refuses new work until physical slots are available.
        if (limits.concurrency(mode) < limits.concurrency(previous)) cancelAll(endRound = false)
        beginRound(); pump()
    }

    /** Explicit new demand, such as the next-page action. A exhausted six-request round is not auto-refilled. */
    fun requestMore() = synchronized(lock) {
        if (closed || current == null) return
        refreshAuthorityState(); retiredAuthoritySources.clear()
        val checkpoint = current ?: return
        if (progressivePageFill) {
            targetPageIndex = checkpoint.pool.pages.firstOrNull { it.orderedResultIds.size < limits.pageSize }?.pageIndex
                ?: checkpoint.pool.pages.size
            progressiveStepsForDemand = 0
        }
        if (gateOpen && checkpoint.queryAuthorized) sessionAdmission?.renewForExplicitDemand(checkpoint.stamp)
        terminalState = null; beginRound(); pump()
    }

    /**
     * Prepares explicit foreground user-initiated continuation ("Search more" / "Next page"):
     * renews or revives [SessionCandidateAdmission] when authorized by the UI adapter, and clears
     * local non-rate-limit cooldowns so a direct user click is never silently ignored.
     */
    fun prepareExplicitUserDemand(allowSessionCandidateVerification: Boolean = false) = synchronized(lock) {
        if (closed || !gateOpen) return
        refreshAuthorityState(); retiredAuthoritySources.clear()
        var checkpoint = current ?: return
        if (checkpoint.profile.query.isBlank()) return
        if (!checkpoint.queryAuthorized && allowSessionCandidateVerification) {
            val authorized = checkpoint.copy(queryAuthorized = true)
            try {
                store.transaction { putCheckpoint(authorized) }
                current = authorized
                checkpoint = authorized
            } catch (failure: Exception) {
                failStoreOperation(failure)
                return
            }
        }
        if (checkpoint.queryAuthorized && allowSessionCandidateVerification && sessionAdmission != null) {
            if (sessionAdmission.permitsSource(checkpoint.stamp)) {
                sessionAdmission.renewForExplicitDemand(checkpoint.stamp)
            } else if (sessionAdmission.status() in setOf(SessionAdmissionStatus.INACTIVE, SessionAdmissionStatus.EXPIRED)) {
                sessionAdmission.beginUserSearch(checkpoint.stamp, checkpoint.profile.queryKey)
            }
        }
        val now = clock.nowMillis()
        for (provider in registry.all()) {
            val id = provider.descriptor.id
            val prog = readProgress(checkpoint.profile, provider.descriptor.detachedDescriptor())
            if ((!progressivePageFill || prog?.exhausted == true) &&
                (noNewPages[id]?.takeIf { it.queryKey == checkpoint.profile.queryKey }?.count ?: 0) > 0
            ) {
                consecutiveEmptyDemands[id] = (consecutiveEmptyDemands[id] ?: 0) + 1
            }
            val h = health[id] ?: continue
            if (h.blockedQueryKey == null && h.lastError != DiscoveryError.RATE_LIMITED && h.cooldownUntilEpochMillis > now) {
                if (h.failureCount < 2 || prog != null) {
                    health[id] = h.copy(cooldownUntilEpochMillis = 0, cooldownQueryKey = null, cooldownProviderVersion = null)
                    noNewPages.remove(id)
                }
            }
        }
    }

    /** Explicit foreground user click on "Search more results"; returns true when at least one request is active. */
    fun requestMoreFromUser(allowSessionCandidateVerification: Boolean = false): Boolean = synchronized(lock) {
        if (closed || current == null || !gateOpen) return false
        prepareExplicitUserDemand(allowSessionCandidateVerification)
        val checkpoint = current ?: return false
        if (progressivePageFill) {
            targetPageIndex = checkpoint.pool.pages.firstOrNull { it.orderedResultIds.size < limits.pageSize }?.pageIndex
                ?: checkpoint.pool.pages.size
            progressiveStepsForDemand = 0
        }
        terminalState = null; beginRound(); pump()
        active.isNotEmpty()
    }

    /**
     * Demands that [pageIndex] reach at least [DiscoveryLimits.pageSize] items when [progressivePageFill]
     * is active. Stops immediately if [pageIndex] already has a full page.
     */
    fun demandPageFill(pageIndex: Int) = synchronized(lock) {
        if (closed || !progressivePageFill || pageIndex < 0) return
        val checkpoint = current ?: return
        if (checkpoint.profile.query.isBlank() || !checkpoint.queryAuthorized) return
        targetPageIndex = pageIndex
        progressiveStepsForDemand = 0
        if (isTargetPageSatisfied(checkpoint)) {
            scheduler.finishRound()
            return
        }
        refreshAuthorityState(); retiredAuthoritySources.clear()
        if (gateOpen) sessionAdmission?.renewForExplicitDemand(checkpoint.stamp)
        terminalState = null; beginRound(); pump()
    }

    fun page(pageIndex: Int): PageSnapshot? = synchronized(lock) {
        val checkpoint = current ?: return null
        checkpoint.pool.pages.firstOrNull { it.pageIndex == pageIndex }?.let { return it.copy(orderedResultIds = it.orderedResultIds.toList()) }
        try {
            val result = store.transaction {
                val persisted = checkpoint(checkpoint.stamp.sessionId) ?: return@transaction null
                if (persisted.stamp != checkpoint.stamp) return@transaction null
                val (updated, page) = pool.materialize(persisted.pool, persisted.stamp, pageIndex, limits.pageSize,
                    persisted.profile.historyPolicy, persisted.profile.sortOrder, persisted.profile.query) { seen(persisted.profile.profileId, it) }
                val next = persisted.copy(pool = updated); putCheckpoint(next); next to page
            }
            if (result != null) { current = result.first; if (result.second != null) { beginRound(); pump() } }
            result?.second?.let { it.copy(orderedResultIds = it.orderedResultIds.toList()) }
        } catch (_: IllegalArgumentException) { throw IllegalArgumentException("Invalid page index")
        } catch (failure: Exception) { failStoreOperation(failure); null }
    }
    fun results(page: PageSnapshot): List<VideoSearchResult> = synchronized(lock) {
        val checkpoint = current ?: return emptyList()
        if (page.stamp != checkpoint.stamp || page.revision != checkpoint.pool.viewRevision) return emptyList()
        val blocked = blacklistedDomains()
        val excluded = excludedPageUrls()
        val query = checkpoint.profile.query
        val byId = checkpoint.pool.entries.associateBy { it.result.resultId }
        page.orderedResultIds.mapNotNull { id ->
            byId[id]?.result
                ?.takeUnless { isUrlExcluded(it.canonicalPageUrl, blocked, excluded) }
                ?.takeIf { matchesTitleRequirement(it.title, query) }
                ?.let { result ->
                    result.copy(provenance = result.provenance.toSet(), identityAliases = result.identityAliases.toSet(), rights = result.rights.detached())
                }
        }
    }

    /** Immediately scrubs newly blacklisted hosts from both verified results and pending candidates. */
    fun applyBlacklist(blockedDomains: Set<String> = blacklistedDomains()) = synchronized(lock) {
        val excluded = excludedPageUrls()
        if (closed || (blockedDomains.isEmpty() && excluded.isEmpty() && !requireTitleMatchQuery)) return
        val checkpoint = current ?: return
        scrubPendingPool(blockedDomains, checkpoint.profile.query, excluded)
        val scrubbed = scrubBlockedPool(checkpoint.pool, blockedDomains, checkpoint.profile.query, excluded)
        if (scrubbed === checkpoint.pool) return
        try {
            val updated = store.transaction {
                val persisted = checkpoint(checkpoint.stamp.sessionId) ?: return@transaction null
                val nextPool = scrubBlockedPool(persisted.pool, blockedDomains, persisted.profile.query, excluded)
                if (nextPool === persisted.pool) {
                    persisted
                } else {
                    val finalPool = if (progressivePageFill) {
                        pool.repackPagesAfterScrub(
                            nextPool,
                            persisted.stamp,
                            limits.pageSize,
                            persisted.profile.historyPolicy,
                            persisted.profile.sortOrder,
                            persisted.profile.query,
                        ) { seen(persisted.profile.profileId, it) }
                    } else {
                        nextPool
                    }
                    persisted.copy(pool = finalPool).also(::putCheckpoint)
                }
            }
            if (updated != null) {
                current = updated
                cachedAvailable = null
                if (progressivePageFill) {
                    targetPageIndex = targetPageIndex.coerceAtMost(updated.pool.pages.lastIndex.coerceAtLeast(0))
                }
            }
        } catch (failure: Exception) {
            failStoreOperation(failure)
        }
    }

    private fun scrubPendingPool(blockedDomains: Set<String>, query: String = "", excluded: Set<String> = excludedPageUrls()) {
        if ((blockedDomains.isEmpty() && excluded.isEmpty() && (!requireTitleMatchQuery || query.isBlank())) || pendingPool.size == 0) return
        val currentPending = pendingPool.snapshot()
        val kept = currentPending
            .filterNot { isUrlExcluded(it.canonicalPageUrl, blockedDomains, excluded) }
            .filter { matchesTitleRequirement(it.sourceReported?.title, query) }
        if (kept.size != currentPending.size) {
            val rebuilt = PendingCandidatePool(limits.poolCapacity)
            rebuilt.add(kept, emptySet())
            pendingPool = rebuilt
        }
    }

    private fun scrubBlockedPool(poolState: PoolState, blockedDomains: Set<String>, query: String = "", excluded: Set<String> = emptySet()): PoolState {
        if ((blockedDomains.isEmpty() && excluded.isEmpty() && (!requireTitleMatchQuery || query.isBlank())) || poolState.entries.isEmpty()) return poolState
        val droppedIds = poolState.entries
            .filter {
                isUrlExcluded(it.result.canonicalPageUrl, blockedDomains, excluded) ||
                    !matchesTitleRequirement(it.result.title, query)
            }
            .mapTo(hashSetOf()) { it.result.resultId }
        if (droppedIds.isEmpty()) return poolState
        val keptEntries = poolState.entries.filter { it.result.resultId !in droppedIds }
        var nextIndex = 0
        val keptPages = poolState.pages.mapNotNull { page ->
            val filteredIds = page.orderedResultIds.filter { it !in droppedIds }
            if (filteredIds.isEmpty()) {
                null
            } else {
                val index = nextIndex++
                if (filteredIds.size == page.orderedResultIds.size && page.pageIndex == index) page
                else page.copy(pageIndex = index, orderedResultIds = filteredIds)
            }
        }
        return poolState.copy(entries = keptEntries, pages = keptPages)
    }

    fun reviseView(policy: RepeatPolicy, pageSize: Int = limits.pageSize, currentPageIndex: Int = 0, sortOrder: ResultSort? = null): Boolean = synchronized(lock) {
        val checkpoint = current ?: return false
        val newLimits = limits.copy(pageSize = pageSize)
        cancelAll()
        try {
            val updated = store.transaction {
                val persisted = checkpoint(checkpoint.stamp.sessionId) ?: return@transaction null
                val effectiveSort = sortOrder ?: persisted.profile.sortOrder
                val revisedPool = if (progressivePageFill) {
                    val scrubbed = scrubBlockedPool(persisted.pool, blacklistedDomains(), persisted.profile.query, excludedPageUrls())
                    val bumped = scrubbed.copy(viewRevision = persisted.pool.viewRevision + 1)
                    if (sortOrder != null && sortOrder != persisted.profile.sortOrder) {
                        pool.repackPagesAfterScrub(
                            bumped.copy(pages = emptyList()),
                            persisted.stamp,
                            pageSize,
                            policy,
                            effectiveSort,
                            persisted.profile.query,
                        ) { seen(persisted.profile.profileId, it) }
                    } else {
                        pool.repackPagesAfterScrub(
                            bumped,
                            persisted.stamp,
                            pageSize,
                            policy,
                            effectiveSort,
                            persisted.profile.query,
                        ) { seen(persisted.profile.profileId, it) }
                    }
                } else {
                    pool.revise(persisted.pool, persisted.stamp, currentPageIndex, pageSize)
                }
                val next = persisted.copy(profile = persisted.profile.copy(historyPolicy = policy, sortOrder = effectiveSort),
                    pool = revisedPool)
                putCheckpoint(next); next
            } ?: return false
            current = updated
            limits = newLimits; scheduler.limits(newLimits)
            if (progressivePageFill) {
                targetPageIndex = 0
                progressiveStepsForDemand = 0
            }
            terminalState = null; beginRound(); pump(); terminalState != DiscoveryState.FAILED
        } catch (failure: Exception) { failStoreOperation(failure); false }
    }

    fun recordSeen(page: PageSnapshot, fingerprint: String, event: SeenEvent, atEpochMillis: Long = clock.nowMillis(),
        stillCurrent: () -> Boolean = { true }): Boolean = synchronized(lock) {
        val checkpoint = current ?: return false
        if (closed || sourceConfigurationSuspended.get() || !stillCurrent() || page.stamp != checkpoint.stamp || page.revision != checkpoint.pool.viewRevision ||
            checkpoint.pool.pages.none { it == page && fingerprint in it.orderedResultIds } ||
            event == SeenEvent.SHOWN && !gateOpen) return false
        val result = checkpoint.pool.entries.firstOrNull { it.result.fingerprint == fingerprint }?.result ?: return false
        try {
            val recorded = store.transaction {
                val persisted = checkpoint(checkpoint.stamp.sessionId) ?: return@transaction false
                if (!stillCurrent() || persisted.stamp != page.stamp || persisted.pool.viewRevision != page.revision ||
                    persisted.profile.profileId != checkpoint.profile.profileId ||
                    persisted.pool.pages.none { it == page && fingerprint in it.orderedResultIds }) return@transaction false
                beforeCommit { if (!stillCurrent()) throw DiscoveryFailure(DiscoveryError.CANCELLED) }
                beforeCommit { if (sourceConfigurationSuspended.get()) throw DiscoveryFailure(DiscoveryError.CANCELLED) }
                val old = mergeSeenRecords(checkpoint.profile.profileId, fingerprint,
                    (result.identityAliases + fingerprint).mapNotNull { seen(checkpoint.profile.profileId, it) })
                    ?: SeenRecord(checkpoint.profile.profileId, fingerprint, atEpochMillis)
                val updated = old.record(event, atEpochMillis)
                (result.identityAliases + fingerprint).forEach { putSeen(updated.copy(fingerprint = it)) }
                linkSeenAliases(checkpoint.profile.profileId, result.identityAliases + fingerprint)
                true
            }; if (recorded) cachedAvailable = null; recorded
        } catch (failure: Exception) {
            if (failure !is DiscoveryFailure || failure.code != DiscoveryError.CANCELLED) failStoreOperation(failure)
            false
        }
    }
    /** Count-only local read. A failed read is unavailable, never a fabricated zero or new demand. */
    fun historyStatistics(profileId: String? = null): HistoryStatistics? = synchronized(lock) {
        try { store.transaction { historyStatistics(profileId) } } catch (_: Exception) { null }
    }
    fun clearHistory(profileId: String? = null): Boolean = synchronized(lock) {
        if (sourceConfigurationSuspended.get()) return false
        val checkpoint = current
        val affectsCurrent = checkpoint != null && (profileId == null || checkpoint.profile.profileId == profileId)
        if (affectsCurrent) cancelAll()
        try {
            val updated = store.transaction {
                beforeCommit { if (sourceConfigurationSuspended.get()) throw DiscoveryFailure(DiscoveryError.CANCELLED) }
                clearSeen(profileId)
                if (affectsCurrent) checkpoint(checkpoint!!.stamp.sessionId) else null
            }
            if (updated != null) {
                current = updated
                if (terminalState != DiscoveryState.FAILED && terminalState != DiscoveryState.CAPACITY_REACHED) terminalState = null
            }
            true
        } catch (failure: Exception) {
            if (failure !is DiscoveryFailure || failure.code != DiscoveryError.CANCELLED) failStoreOperation(failure)
            false
        }
    }
    fun resetProgress(profileId: String, providerId: String? = null): Boolean = synchronized(lock) {
        if (sourceConfigurationSuspended.get()) return false
        val affectsCurrent = current?.profile?.profileId == profileId
        if (affectsCurrent) {
            pendingPool.removeProvider(providerId)
            // End automatic demand, but do not cancel unrelated providers already in flight.
            scheduler.finishRound()
            cancelRequests { it.request.profile.profileId == profileId && (providerId == null || it.descriptor.id == providerId) }
        }
        try {
            store.transaction {
                beforeCommit { if (sourceConfigurationSuspended.get()) throw DiscoveryFailure(DiscoveryError.CANCELLED) }
                resetProgress(profileId, providerId)
            }
            if (affectsCurrent) {
                if (providerId == null) { sessionProgress.clear(); sourceAuthorities.clear() }
                else { sessionProgress.remove(providerId); sourceAuthorities.remove(providerId) }
                cachedProgress = null; terminalState = null
                val resetIds = registry.all().map { it.descriptor.id }.filter { providerId == null || it == providerId }
                resetIds.forEach { id ->
                    noNewPages.remove(id)
                    consecutiveEmptyDemands.remove(id)
                    if (health[id]?.cooldownQueryKey != null) health.remove(id)
                }
            }
            true
        } catch (failure: Exception) {
            if (failure !is DiscoveryFailure || failure.code != DiscoveryError.CANCELLED) failStoreOperation(failure)
            false
        }
    }
    fun status(): DiscoveryStatus = synchronized(lock) {
        val available = availableCount()
        val state = when {
            closed || !gateOpen -> DiscoveryState.SUSPENDED
            registry.all().isEmpty() -> DiscoveryState.NO_SOURCES
            current?.queryAuthorized == false -> DiscoveryState.IDLE
            terminalState == DiscoveryState.FAILED || terminalState == DiscoveryState.CAPACITY_REACHED -> terminalState!!
            active.values.any { it.inFlight } -> DiscoveryState.FILLING
            active.values.any { it.retry != null } -> DiscoveryState.BACKOFF
            progressivePageFill && current?.profile?.query?.isNotBlank() == true && isTargetPageSatisfied() -> DiscoveryState.BUFFERED
            available >= scheduler.powerPolicy.lowWatermark -> DiscoveryState.BUFFERED
            terminalState == DiscoveryState.BACKOFF -> if (registry.all().any {
                (relevantHealth(it.descriptor)?.cooldownUntilEpochMillis ?: 0) > clock.nowMillis()
            }) DiscoveryState.BACKOFF else DiscoveryState.EXHAUSTED
            terminalState != null -> terminalState!!
            current == null || current?.profile?.query?.isBlank() == true -> DiscoveryState.IDLE
            else -> DiscoveryState.EXHAUSTED
        }
        val checkpoint = current
        val now = clock.nowMillis()
        val admissionCapReached = sessionAdmission?.status() in setOf(
            SessionAdmissionStatus.REQUEST_LIMIT,
            SessionAdmissionStatus.BYTE_LIMIT,
            SessionAdmissionStatus.PAGE_LIMIT,
        )
        val providers = registry.all().map { provider ->
            val id = provider.descriptor.id
            val cachedProg = cachedProgress?.get(id)
            val base = providerDiscoveryProgress(provider.descriptor, cachedProg, relevantHealth(provider.descriptor),
                checkpoint?.profile?.queryKey.orEmpty(), now, gateOpen, active[id]?.inFlight == true,
                active[id]?.retry != null, lastError == DiscoveryError.STORAGE_UNAVAILABLE,
                checkpoint?.profile?.query?.isNotBlank() == true)
            val emptyDemandsExhausted = (!progressivePageFill || cachedProg?.exhausted == true) && (consecutiveEmptyDemands[id] ?: 0) >= 2
            if (((provider.searchBudget != null && admissionCapReached) || emptyDemandsExhausted) &&
                base.state !in setOf(ProviderDiscoveryState.BLOCKED, ProviderDiscoveryState.REQUESTING, ProviderDiscoveryState.STORAGE_UNAVAILABLE)
            ) {
                base.copy(state = ProviderDiscoveryState.EXHAUSTED, hasContinuation = false)
            } else {
                base
            }
        }
        DiscoveryStatus(state, available, current?.pool?.pages?.size ?: 0, scheduler.requestsThisRound,
            scheduler.inFlightCount, registry.all().associate { it.descriptor.id to (relevantHealth(it.descriptor) ?: ProviderHealth()) }, lastError, providers,
            scheduler.powerPolicy, scheduler.roundActive, powerPolicyUpdatePending)
    }

    private fun availableCount(): Int {
        refreshAuthorityState()
        val checkpoint = current ?: return 0
        val providers = registry.all()
        val descriptors = providers.associate { it.descriptor.id to it.descriptor.detachedDescriptor() }
        val guardedIds = providers.filter { it.requiresAuthority }.map { it.descriptor.id }.toSet()
        if (cachedProgressDescriptors?.keys != descriptors.keys || descriptors.any { (id, descriptor) ->
                cachedProgressDescriptors?.get(id)?.progressScope != descriptor.progressScope }) cachedProgress = null
        cachedProgressDescriptors = descriptors
        val now = clock.nowMillis()
        // Legacy progress is a cached presentation fact: status must still report incompatible or
        // expired cursors without rereading/mutating the store. readProgress alone admits execution.
        // Authority-backed facts additionally require the exact live view before presentation.
        cachedProgress = cachedProgress?.mapValues { (id, progress) ->
            progress?.takeIf { id !in guardedIds || usableProgress(it, checkpoint.profile, descriptors.getValue(id), now) }
        }
        if (cachedAvailable != null && cachedProgress != null) return cachedAvailable!!
        return try {
            val snapshot = store.transaction {
                val cache = mutableMapOf<String, SeenRecord?>()
                val count = cachedAvailable ?: pool.available(checkpoint.pool, checkpoint.profile.historyPolicy,
                    checkpoint.profile.sortOrder, checkpoint.profile.query) { fingerprint ->
                    if (cache.containsKey(fingerprint)) cache[fingerprint] else seen(checkpoint.profile.profileId, fingerprint).also { cache[fingerprint] = it }
                }.size
                count to (cachedProgress ?: descriptors.mapValues { (id, descriptor) ->
                    val progress = if (descriptor.progressScope == ProviderProgressScope.SESSION) sessionProgress[id]
                    else progress(checkpoint.profile.profileId, id, checkpoint.profile.queryKey)
                    progress?.takeIf { id !in guardedIds || usableProgress(it, checkpoint.profile, descriptor, now) }
                })
            }
            cachedAvailable = snapshot.first; cachedProgress = snapshot.second; snapshot.first
        }
        catch (_: Exception) { failStorage(); 0 }
    }

    private fun clearAuthorityState() {
        sourceAuthorities.clear(); observedAuthorityDescriptors.clear(); retiredAuthoritySources.clear()
        cachedProgressDescriptors = null
    }

    /** C -> A only; invalidation does not refund attempts or create fresh automatic demand. */
    private fun refreshAuthorityState() {
        val sources = registry.all().map { it to it.descriptor.detachedDescriptor() }
        val descriptors = sources.associate { (_, descriptor) -> descriptor.id to descriptor }
        val now = clock.nowMillis()
        val invalid = sourceAuthorities.filter { (id, authority) ->
            descriptors[id] != authority.descriptor || !authority.isCurrent(now)
        }.keys.toMutableSet()
        for ((provider, descriptor) in sources) {
            if (!provider.requiresAuthority) continue
            val old = observedAuthorityDescriptors.put(descriptor.id, descriptor)
            if (old != null && old != descriptor) invalid += descriptor.id
        }
        if (invalid.isNotEmpty()) {
            sessionAdmission?.revoke()
            invalid.forEach { id ->
                pendingPool.removeProvider(id); sourceAuthorities.remove(id); sessionProgress.remove(id)
                health.remove(id); noNewPages.remove(id); retiredAuthoritySources += id
            }
            cachedProgress = null; summaryFence.invalidate()
            if (terminalState != DiscoveryState.FAILED && terminalState != DiscoveryState.CAPACITY_REACHED) terminalState = null
            cancelRequests { it.descriptor.id in invalid }
            lastError = health.values.mapNotNull { it.lastError }.firstOrNull()
        }
        observedAuthorityDescriptors.keys.retainAll(descriptors.keys)
        retiredAuthoritySources.retainAll(descriptors.keys)
        // Always retire the old identity and its pending candidates before obtaining any new view.
        // All refresh callers hold C outside S; start/restore have already cleared pending bindings.
        warmProgressAuthorities(sources)
    }

    private fun warmProgressAuthorities(sources: List<Pair<VideoSearchProvider, ProviderDescriptor>>) {
        if (closed || current == null) return
        for ((provider, descriptor) in sources) {
            if (!provider.requiresAuthority || descriptor.progressScope != ProviderProgressScope.DURABLE ||
                descriptor.id in retiredAuthoritySources || descriptor.id in sourceAuthorities) continue
            // C -> A, outside S. This only restores permission to inspect the stored identity;
            // it never acquires execution resources, observes health, or authorizes a query.
            // Descriptor getters may advance the owner's observed clock. Sample immediately
            // before this call, after all descriptor reads, rather than reuse refresh's old time.
            val authority = try { provider.progressAuthority(descriptor, clock.nowMillis()) }
                catch (_: Exception) { null } catch (_: LinkageError) { null }
            if (authority != null && authority.descriptor == descriptor && authority.isCurrent(clock.nowMillis())) {
                sourceAuthorities[descriptor.id] = authority
                cachedProgress = null
            }
        }
    }

    private fun usableProgress(progress: ProviderProgress, profile: SearchProfile,
        descriptor: ProviderDescriptor, nowMillis: Long): Boolean {
        if (progress.profileId != profile.profileId || progress.queryKey != profile.queryKey ||
            !progress.isCompatible(descriptor, nowMillis)) return false
        if (registry.find(descriptor.id)?.requiresAuthority != true) return true
        // Compatibility aliases are a legacy facility, never interchangeable rule authority.
        if (progress.providerVersion != descriptor.version) return false
        val authority = sourceAuthorities[descriptor.id] ?: return false
        return authority.descriptor == descriptor && authority.isCurrent(nowMillis)
    }

    private fun beginRound() {
        // Pending injected signals have not been evaluated yet. Even deferred page materialization
        // must not renew accounting between the immediate fence and its serialized policy update.
        if (closed || current == null || current?.queryAuthorized == false || powerPolicyUpdatePending) return
        val count = availableCount()
        if (terminalState == DiscoveryState.FAILED) return
        if (progressivePageFill) {
            if (isTargetPageSatisfied()) {
                scheduler.finishRound()
                return
            }
            if (scheduler.beginRound(0)) terminalState = null
            return
        }
        if (scheduler.beginRound(count)) terminalState = null
    }

    private fun relevantHealth(descriptor: ProviderDescriptor): ProviderHealth? {
        val value = health[descriptor.id] ?: return null
        val profile = current?.profile ?: return null
        if (value.blockedQueryKey != null && value.blockedQueryKey != profile.queryKey) return null
        if (value.cooldownQueryKey != null &&
            (value.cooldownQueryKey != profile.queryKey || value.cooldownProviderVersion != descriptor.version)) return null
        return value
    }

    private fun pump() {
        refreshAuthorityState()
        if (pumping || closed || current == null || terminalState == DiscoveryState.FAILED || !gateOpen) return
        if (current?.profile?.query?.isBlank() == true) { scheduler.finishRound(); return }
        if (requireTitleMatchQuery && !QueryRelevanceMatcher.hasSearchableTerm(current?.profile?.query.orEmpty())) {
            terminalState = DiscoveryState.EXHAUSTED
            scheduler.finishRound()
            return
        }
        pumping = true
        try {
            while (scheduler.roundActive && gateOpen) {
                val available = availableCount()
                if (progressivePageFill) {
                    if (isTargetPageSatisfied()) {
                        cooldownWakeup?.cancel(); cooldownWakeup = null
                        cancelRequests { it.explicitCandidateId == null }
                        scheduler.finishRound()
                        break
                    }
                    val maxProgressiveSteps = maxOf(MAX_PROGRESSIVE_STEPS_PER_DEMAND, limits.pageSize * 4)
                    if (progressiveStepsForDemand >= maxProgressiveSteps) {
                        scheduler.finishRound()
                        break
                    }
                    if (scheduler.requestsThisRound >= scheduler.powerPolicy.maxRequestsPerRound) {
                        scheduler.finishRound()
                        if (!scheduler.beginRound(0)) break
                    }
                } else {
                    if (available >= scheduler.powerPolicy.highWatermark || scheduler.requestsThisRound >= scheduler.powerPolicy.maxRequestsPerRound) { scheduler.finishRound(); break }
                }
                if (scheduler.inFlightCount >= scheduler.powerPolicy.concurrency) break
                val checkpointPool = current?.pool
                if (checkpointPool != null && checkpointPool.entries.size >= limits.poolCapacity) {
                    val pinned = checkpointPool.pages.flatMap { it.orderedResultIds }.toSet()
                    if (checkpointPool.entries.all { it.result.resultId in pinned }) {
                        terminalState = DiscoveryState.CAPACITY_REACHED; lastError = DiscoveryError.CAPACITY_REACHED
                        cancelAll(); break
                    }
                }
                val providers = registry.all()
                if (providers.isEmpty()) { scheduler.finishRound(); break }
                var chosen: Triple<VideoSearchProvider, ProviderDescriptor, ProviderProgress?>? = null
                for (offset in providers.indices) {
                    val index = (roundRobin + offset) % providers.size
                    val provider = providers[index]
                    val descriptor = provider.descriptor.detachedDescriptor()
                    if (provider.requiresAuthority && observedAuthorityDescriptors[descriptor.id] != descriptor) {
                        retiredAuthoritySources += descriptor.id
                        continue
                    }
                    val checkpoint = current ?: break
                    if (provider.searchBudget != null && sessionAdmission != null && !sessionAdmission.permitsSource(checkpoint.stamp)) continue
                    val sourceHealth = relevantHealth(descriptor)
                    if (provider.descriptor.id in retiredAuthoritySources || active.containsKey(provider.descriptor.id) || (sourceHealth?.cooldownUntilEpochMillis ?: 0) > clock.nowMillis() ||
                        sourceHealth?.blockedQueryKey == checkpoint.profile.queryKey) continue
                    if (pendingPool.size >= limits.poolCapacity &&
                        pendingPool.snapshot().any { provider.descriptor.id in it.provenance }) continue
                    val refusal = provider.refusal(checkpoint.profile)
                    if (refusal != null) {
                        health[provider.descriptor.id] = ProviderHealth(lastError = refusal, blockedQueryKey = checkpoint.profile.queryKey)
                        lastError = refusal
                        continue
                    }
                    val progress = readProgress(checkpoint.profile, descriptor)
                    if (terminalState == DiscoveryState.FAILED) return
                    val emptyDemandBlocked = (!progressivePageFill || progress?.exhausted == true) &&
                        (consecutiveEmptyDemands[descriptor.id] ?: 0) >= 2
                    if (progress?.exhausted == true || emptyDemandBlocked) continue
                    chosen = Triple(provider, descriptor, progress); roundRobin = (index + 1) % providers.size; break
                }
                if (chosen == null) {
                    if (active.isEmpty()) {
                        scheduler.finishRound()
                        val now = clock.nowMillis()
                        val activeProfile = current?.profile
                        val earliestEligibleCooldown = if (activeProfile != null) {
                            providers.mapNotNull { candidateProvider ->
                                val desc = candidateProvider.descriptor.detachedDescriptor()
                                val h = relevantHealth(desc)
                                val until = h?.cooldownUntilEpochMillis ?: 0L
                                if (until <= now || h?.blockedQueryKey == activeProfile.queryKey ||
                                    desc.id in retiredAuthoritySources
                                ) {
                                    null
                                } else {
                                    val prog = readProgress(activeProfile, desc)
                                    if (prog?.exhausted == true) null else until
                                }
                            }.minOrNull()
                        } else {
                            null
                        }
                        if (terminalState == DiscoveryState.FAILED) return
                        terminalState = when {
                            earliestEligibleCooldown != null ||
                                providers.any { (relevantHealth(it.descriptor)?.cooldownUntilEpochMillis ?: 0) > now } -> DiscoveryState.BACKOFF
                            providers.all { relevantHealth(it.descriptor)?.blockedQueryKey == current?.profile?.queryKey } -> DiscoveryState.UNSUPPORTED_FILTER
                            else -> DiscoveryState.EXHAUSTED
                        }
                        val maxProgressiveSteps = maxOf(MAX_PROGRESSIVE_STEPS_PER_DEMAND, limits.pageSize * 4)
                        val expectedStamp = current?.stamp
                        if (progressivePageFill && !isTargetPageSatisfied() && earliestEligibleCooldown != null &&
                            expectedStamp != null && progressiveStepsForDemand < maxProgressiveSteps && gateOpen
                        ) {
                            cooldownWakeup?.cancel()
                            cooldownWakeup = timer.schedule((earliestEligibleCooldown - now).coerceAtLeast(50L)) {
                                synchronized(lock) {
                                    cooldownWakeup = null
                                    if (!closed && gateOpen && progressivePageFill && current?.stamp == expectedStamp &&
                                        !isTargetPageSatisfied() &&
                                        progressiveStepsForDemand < maxOf(MAX_PROGRESSIVE_STEPS_PER_DEMAND, limits.pageSize * 4)
                                    ) {
                                        terminalState = null
                                        beginRound()
                                        pump()
                                    }
                                }
                            }
                        }
                    }
                    break
                }
                cooldownWakeup?.cancel(); cooldownWakeup = null
                val (provider, descriptor, progress) = chosen
                val checkpoint = current ?: break
                val cancellation = DiscoveryCancellation()
                val deadline = clock.nowMillis() + limits.requestDeadlineMillis
                val operation = DiscoveryOperation(OperationContext("discovery-${++operationSequence}",
                    if (provider.searchBudget != null) sessionAdmission?.boundDeadline(checkpoint.stamp, deadline) ?: deadline else deadline, cancellation, limits.maxRetries,
                    resourceBudget = ResourceBudget(scheduler.powerPolicy.concurrency, limits.maxResponseBytes)), cancellation)
                val currentTargetCount = checkpoint.pool.pages.firstOrNull { it.pageIndex == targetPageIndex }?.orderedResultIds?.size ?: 0
                val desiredResultCount = if (progressivePageFill) {
                    (limits.pageSize - currentTargetCount).coerceIn(1, limits.maxCandidatesPerResponse)
                } else {
                    limits.pageSize.coerceIn(1, limits.maxCandidatesPerResponse)
                }
                val knownUrls = if (progressivePageFill && checkpoint.pool.entries.isNotEmpty()) {
                    checkpoint.pool.entries.mapTo(LinkedHashSet(checkpoint.pool.entries.size)) { it.result.canonicalPageUrl }
                } else {
                    emptySet()
                }
                val searchReq = SearchRequest(
                    stamp = checkpoint.stamp,
                    profile = checkpoint.profile,
                    progress = progress,
                    expectedDescriptor = descriptor,
                    desiredResultCount = desiredResultCount,
                    maxResultCount = limits.maxCandidatesPerResponse,
                    knownPageUrls = knownUrls,
                )
                val request = ActiveRequest(provider, descriptor, searchReq, checkpoint.pool.viewRevision, operation, summaryGeneration = summaryFence.generation)
                active[descriptor.id] = request
                launch(request, if (progressivePageFill) 0 else available)
                if (progressivePageFill && request.inFlight) {
                    progressiveStepsForDemand++
                }
            }
        } finally { pumping = false }
    }

    private fun readProgress(profile: SearchProfile, descriptor: ProviderDescriptor): ProviderProgress? = try {
        if (descriptor.progressScope == ProviderProgressScope.SESSION) {
            sessionProgress[descriptor.id]?.takeIf { usableProgress(it, profile, descriptor, clock.nowMillis()) }
        } else store.transaction {
            val old = progress(profile.profileId, descriptor.id, profile.queryKey)
            if (old != null && !usableProgress(old, profile, descriptor, clock.nowMillis())) {
                resetProgress(profile.profileId, descriptor.id, profile.queryKey)
                cachedProgress = cachedProgress?.plus(descriptor.id to null); null
            } else old
        }
    } catch (failure: Exception) { failStoreOperation(failure); null }

    private fun launch(request: ActiveRequest, available: Int) {
        val id = request.descriptor.id
        // readProgress may have blocked since pump's earlier lifecycle check. Register first,
        // then recheck so suspendImmediately can either see/cancel this request or prevent launch.
        if (!gateOpen || request.operation.cancellation.isCancelled) { active.remove(id, request); return }
        if (!scheduler.reserve(id, available)) { active.remove(id); return }
        request.inFlight = true
        // Each retry has a new operation object while retaining the round cancellation token and
        // absolute deadline. A late duplicate callback from an older attempt has no authority over
        // the newer attempt, including its slot accounting, retry timer, health or committed cursor.
        val launchedOperation = request.operation
        launchedOperation.commonsStageTrace = if (request.descriptor.id == "wikimedia-commons")
            commonsStageDiagnostics?.started(commonsStageSession, launchedOperation.context.attempt, launchedOperation.cancellation) else null
        if (!launchedOperation.cancellation.isCancelled)
            providerCallbackLatency?.started(latencySession, launchedOperation, id, launchedOperation.context.attempt)
        val handle = try { runtime.execute(request.provider, request.request, launchedOperation) { outcome ->
            // Observe the callback before waiting for C; this is not page publication or worker release.
            // Only fixed technical classifications enter the optional, bounded local recorder.
            if (lifecycleUpdatePending || powerPolicyUpdatePending || sourceConfigurationSuspended.get())
                providerCallbackLatency?.cancelled(launchedOperation)
            else providerCallbackLatency?.callback(launchedOperation, when (outcome) {
                is ProviderOutcome.Success -> ProviderCallbackTerminal.SUCCESS_REPORTED
                is ProviderOutcome.Failure -> when (outcome.code) {
                    DiscoveryError.CANCELLED -> ProviderCallbackTerminal.CANCELLED_REPORTED
                    DiscoveryError.DEADLINE_EXCEEDED -> ProviderCallbackTerminal.DEADLINE_REPORTED
                    DiscoveryError.BUSY -> ProviderCallbackTerminal.BUSY_REPORTED
                    else -> ProviderCallbackTerminal.FAILURE_REPORTED
                }
            })
            launchedOperation.commonsStageTrace?.finish(when (outcome) {
                is ProviderOutcome.Success -> CommonsStageOutcome.SUCCESS
                is ProviderOutcome.Failure -> when (outcome.code) {
                    DiscoveryError.CANCELLED -> CommonsStageOutcome.CANCELLED
                    DiscoveryError.DEADLINE_EXCEEDED -> CommonsStageOutcome.DEADLINE
                    else -> CommonsStageOutcome.FAILURE
                }
            })
            synchronized(lock) { completed(request, launchedOperation, outcome) }
        } } catch (_: Exception) {
            launchedOperation.commonsStageTrace?.finish(CommonsStageOutcome.FAILURE, CommonsStageFailure.OTHER)
            providerCallbackLatency?.executeFailed(launchedOperation)
            completed(request, launchedOperation, ProviderOutcome.Failure(DiscoveryError.PROVIDER_FAILURE)); CancellationHandle {}
        }
        if (active[id] === request && request.operation === launchedOperation && request.inFlight && gateOpen && !request.operation.cancellation.isCancelled) request.handle = handle
        else if (request.operation.cancellation.isCancelled || current?.stamp != request.request.stamp || !gateOpen) handle.cancel()
    }

    private fun completed(request: ActiveRequest, launchedOperation: DiscoveryOperation, outcome: ProviderOutcome) {
        val id = request.descriptor.id
        if (active[id] !== request || request.operation !== launchedOperation || !request.inFlight) return
        request.inFlight = false; request.handle = null; scheduler.release(id)
        val checkpoint = current
        val descriptorChanged = registry.find(id)?.descriptor != request.descriptor
        val authorityInvalid = outcome is ProviderOutcome.Success && (
            request.provider.requiresAuthority && outcome.authority == null ||
                outcome.authority != null && (outcome.authority.descriptor != request.descriptor ||
                    !outcome.authority.isCurrent(clock.nowMillis())) ||
                request.authority != null && outcome.authority !== request.authority)
        if (checkpoint == null || checkpoint.stamp != request.request.stamp || !gateOpen ||
            (request.operation.cancellation.isCancelled && outcome is ProviderOutcome.Success) || descriptorChanged || authorityInvalid) {
            request.explicitCandidateId?.let { pendingPool.mark(it, false, VerificationSummary("scheduler", EngineOutcome.CANCELLED, EngineEvidence.NONE)) }
            active.remove(id)
            if (request.provider.requiresAuthority && (descriptorChanged || authorityInvalid)) retiredAuthoritySources += id
            refreshAuthorityState(); pump(); return
        }
        if (outcome is ProviderOutcome.Failure) outcome.retryAtEpochMillis?.let { retryAt ->
            val previous = health[id] ?: ProviderHealth()
            health[id] = previous.copy(cooldownUntilEpochMillis = maxOf(
                if (previous.cooldownQueryKey == null) previous.cooldownUntilEpochMillis else 0, retryAt),
                lastError = outcome.code, blockedQueryKey = null, cooldownQueryKey = null, cooldownProviderVersion = null)
            lastError = outcome.code
        }
        if (clock.nowMillis() >= request.operation.context.deadlineEpochMillis) {
            finishFailure(request, DiscoveryError.DEADLINE_EXCEEDED); pump(); return
        }
        when (outcome) {
            is ProviderOutcome.Success -> acceptPage(request, outcome.page, outcome.authority)
            is ProviderOutcome.Failure -> {
                val next = request.operation.context.nextAttempt(clock.nowMillis())
                val now = clock.nowMillis()
                val localDelay = if (next != null) retryDelayMillis(next.attempt).coerceIn(0, 4000) else 0
                val serverDelay = outcome.retryAtEpochMillis?.let { if (it <= now) 0 else it - now } ?: 0
                val delay = maxOf(localDelay, serverDelay)
                if (progressivePageFill && outcome.retryable && next != null && !isTargetPageSatisfied() &&
                    scheduler.roundActive && scheduler.requestsThisRound >= scheduler.powerPolicy.maxRequestsPerRound) {
                    scheduler.finishRound()
                    scheduler.beginRound(0)
                }
                if (outcome.retryable && next != null && scheduler.requestsThisRound < scheduler.powerPolicy.maxRequestsPerRound &&
                    delay < (next.deadlineEpochMillis - now).coerceAtLeast(0)) {
                    request.operation = request.operation.copy(context = next)
                    request.retry = timer.schedule(delay) {
                        synchronized(lock) {
                            request.retry = null
                            if (active[id] === request && gateOpen && current?.stamp == request.request.stamp &&
                                !request.operation.cancellation.isCancelled && clock.nowMillis() < next.deadlineEpochMillis &&
                                clock.nowMillis() >= (outcome.retryAtEpochMillis ?: 0)) {
                                if (progressivePageFill && !isTargetPageSatisfied() &&
                                    scheduler.roundActive && scheduler.requestsThisRound >= scheduler.powerPolicy.maxRequestsPerRound) {
                                    scheduler.finishRound()
                                    scheduler.beginRound(0)
                                }
                                launch(request, if (progressivePageFill) 0 else availableCount()); pump()
                            } else if (active[id] === request) {
                                if (clock.nowMillis() < (outcome.retryAtEpochMillis ?: 0)) finishFailure(request, outcome.code, outcome.retryAtEpochMillis)
                                else finishFailure(request, DiscoveryError.DEADLINE_EXCEEDED)
                                pump()
                            }
                        }
                    }
                } else finishFailure(request, outcome.code, outcome.retryAtEpochMillis)
            }
        }
        pump()
    }

    private fun acceptPage(request: ActiveRequest, page: ValidatedProviderPage, authority: ProviderAuthorityView?) {
        val id = request.descriptor.id
        val checkpoint = current ?: return
        try {
            // Snapshot before the store transaction: no authority/provider callbacks under S.
            val provenance = sessionAdmission?.provenance(checkpoint.stamp).orEmpty()
            val blocked = blacklistedDomains()
            val excluded = excludedPageUrls()
            val activeQuery = checkpoint.profile.query
            val filteredResults = page.results
                .filterNot { isUrlExcluded(it.canonicalPageUrl, blocked, excluded) }
                .filter { matchesTitleRequirement(it.title, activeQuery) }
            val filteredPending = page.pendingCandidates
                .filterNot { isUrlExcluded(it.canonicalPageUrl, blocked, excluded) }
                .filter { matchesTitleRequirement(it.sourceReported?.title, activeQuery) }
            val enrichedResults = filteredResults.map { it.copy(provenance = it.provenance + provenance[it.canonicalPageUrl].orEmpty()) }
            val accepted = store.transaction {
                beforeCommit {
                    if (!gateOpen || request.operation.cancellation.isCancelled) throw DiscoveryFailure(DiscoveryError.CANCELLED)
                    // Runtime delivery ends its I/O timer; persistence may still take time. The
                    // original absolute deadline also fences the final atomic publication.
                    val now = clock.nowMillis()
                    request.operation.check(now)
                    if (authority != null && !authority.publishIfCurrent(now, request.operation) {})
                        throw DiscoveryFailure(DiscoveryError.CANCELLED)
                }
                val persisted = checkpoint(checkpoint.stamp.sessionId) ?: return@transaction null
                if (persisted.stamp != request.request.stamp || persisted.pool.viewRevision != request.viewRevision ||
                    !gateOpen || request.operation.cancellation.isCancelled) return@transaction null
                val blockedNow = blacklistedDomains()
                val excludedNow = excludedPageUrls()
                val persistedQuery = persisted.profile.query
                val scrubbedPersisted = scrubBlockedPool(persisted.pool, blockedNow, persistedQuery, excludedNow)
                val enrichedPool = scrubbedPersisted.copy(entries = scrubbedPersisted.entries.map { entry ->
                    entry.copy(result = entry.result.copy(provenance = entry.result.provenance + provenance[entry.result.canonicalPageUrl].orEmpty()))
                })
                val admittedResults = enrichedResults
                    .filterNot { isUrlExcluded(it.canonicalPageUrl, blockedNow, excludedNow) }
                    .filter { matchesTitleRequirement(it.title, persistedQuery) }
                val admitted = pool.admit(enrichedPool, admittedResults, clock.nowMillis())
                val incomingAliases = admittedResults.flatMap { it.identityAliases }.toSet()
                for (entry in admitted.state.entries.filter { it.result.identityAliases.any(incomingAliases::contains) }) {
                    val result = entry.result
                    val previous = mergeSeenRecords(persisted.profile.profileId, result.fingerprint,
                        (result.identityAliases + result.fingerprint).mapNotNull { seen(persisted.profile.profileId, it) })
                    val facts = previous ?: SeenRecord(persisted.profile.profileId, result.fingerprint, clock.nowMillis())
                    (result.identityAliases + result.fingerprint).forEach { putSeen(facts.copy(fingerprint = it)) }
                    linkSeenAliases(persisted.profile.profileId, result.identityAliases + result.fingerprint)
                }
                val newIds = admitted.added.map { it.resultId }.toSet()
                val eligibleNew = pool.available(admitted.state, persisted.profile.historyPolicy,
                    persisted.profile.sortOrder, persisted.profile.query) {
                    seen(persisted.profile.profileId, it)
                }.count { it.result.resultId in newIds }
                val finalPoolState = if (progressivePageFill && request.explicitCandidateId == null) {
                    pool.packAvailableIntoPages(
                        admitted.state,
                        persisted.stamp,
                        limits.pageSize,
                        persisted.profile.historyPolicy,
                        persisted.profile.sortOrder,
                        persisted.profile.query,
                    ) { seen(persisted.profile.profileId, it) }
                } else {
                    admitted.state
                }
                val next = persisted.copy(pool = finalPoolState)
                putCheckpoint(next)
                if (request.explicitCandidateId == null && request.descriptor.progressScope == ProviderProgressScope.DURABLE)
                    putProgress(ProviderProgress(persisted.profile.profileId, id, persisted.profile.queryKey, request.descriptor.version,
                        request.descriptor.cursorSchemaVersion, page.nextCursor, page.cursorExpiresAtEpochMillis, page.exhausted, clock.nowMillis()))
                if (!gateOpen || request.operation.cancellation.isCancelled) throw DiscoveryFailure(DiscoveryError.CANCELLED)
                next to eligibleNew
            }
            active.remove(id)
            if (accepted == null) { request.explicitCandidateId?.let { pendingPool.mark(it, false) }; return }
            val now = clock.nowMillis()
            val nextProgress = ProviderProgress(checkpoint.profile.profileId, id, checkpoint.profile.queryKey, request.descriptor.version,
                request.descriptor.cursorSchemaVersion, page.nextCursor, page.cursorExpiresAtEpochMillis, page.exhausted, now)
            val confirmedUrls = accepted.first.pool.entries.map { it.result.canonicalPageUrl }.toSet()
            val confirmedAliases = accepted.first.pool.entries.flatMap { it.result.identityAliases }.toSet()
            val previousEmpty = noNewPages[id]?.takeIf {
                it.queryKey == checkpoint.profile.queryKey && it.providerVersion == request.descriptor.version
            }?.count ?: 0
            val repeated = page.nextCursor != null && page.nextCursor == request.request.progress?.cursor && !page.exhausted
            // Prepare hashes, bounded merges and report lookup under C before entering A.
            val stagedPending = PendingCandidatePool(limits.poolCapacity)
            val blockedAfter = blacklistedDomains()
            val excludedAfter = excludedPageUrls()
            stagedPending.add(
                pendingPool.snapshot()
                    .filterNot { isUrlExcluded(it.canonicalPageUrl, blockedAfter, excludedAfter) }
                    .filter { matchesTitleRequirement(it.sourceReported?.title, activeQuery) },
                emptySet(),
            )
            val candidateAdds = stagedPending.add(
                filteredPending
                    .filterNot { isUrlExcluded(it.canonicalPageUrl, blockedAfter, excludedAfter) }
                    .filter { matchesTitleRequirement(it.sourceReported?.title, activeQuery) },
                confirmedUrls,
                confirmedAliases,
            )
            request.explicitCandidateId?.let { candidateId ->
                stagedPending.mark(candidateId, false, page.verificationReports.find { it.candidateId == candidateId }?.summary
                    ?: VerificationSummary("scheduler", EngineOutcome.UNKNOWN, EngineEvidence.NONE))
            }
            val latestSummary = page.verificationReports.lastOrNull()?.summary
            val maxNoNewBeforeCooldown = if (progressivePageFill) MAX_EMPTY_FILTERED_PAGES else 2
            val noNew = if (accepted.second == 0 && candidateAdds == 0) minOf(previousEmpty + 1, maxNoNewBeforeCooldown) else 0
            val stagedNoNew = NoNewPages(checkpoint.profile.queryKey, request.descriptor.version, noNew)
            val stagedHealth = if (!page.exhausted && (repeated || noNew >= maxNoNewBeforeCooldown)) ProviderHealth(0, now + limits.cooldownMillis,
                if (repeated) DiscoveryError.REPEATED_CURSOR else DiscoveryError.NO_NEW_RESULTS,
                cooldownQueryKey = checkpoint.profile.queryKey, cooldownProviderVersion = request.descriptor.version) else ProviderHealth()
            // C -> A: only reference/finite map updates and the existing atomic summary fence.
            // No registry, clock, store, source, cancellation hook or listener is called here.
            val publish: () -> Unit = {
                if (request.explicitCandidateId == null && request.descriptor.progressScope == ProviderProgressScope.SESSION)
                    sessionProgress[id] = nextProgress
                if (authority != null) sourceAuthorities[id] = authority
                current = accepted.first
                pendingPool = stagedPending
                if (latestSummary != null) summaryFence.publish(request.summaryGeneration, latestSummary)
                if (request.explicitCandidateId == null) {
                    if (accepted.second > 0 || candidateAdds > 0) consecutiveEmptyDemands.remove(id)
                    noNewPages[id] = stagedNoNew
                    health[id] = stagedHealth
                }
            }
            val publicationTime = clock.nowMillis()
            val published = if (!gateOpen || request.operation.cancellation.isCancelled || publicationTime >= request.operation.context.deadlineEpochMillis) false
                else if (authority == null) { publish(); true }
                else authority.publishIfCurrent(publicationTime, request.operation, publish)
            if (!published) {
                // The beforeCommit gate already admitted these independently validated facts.
                // A successful DB commit preserves history even if authority was revoked during I/O.
                if (filteredResults.isNotEmpty()) {
                    current = accepted.first
                    // Removing already-confirmed duplicates uses committed history, not renewed
                    // source authority. No unverified candidate from this response is added.
                    pendingPool.add(emptyList(), confirmedUrls, confirmedAliases)
                }
                if (authority != null) {
                    retiredAuthoritySources += id
                    if (!authority.isCurrent(publicationTime)) { pendingPool.removeProvider(id); sessionProgress.remove(id) }
                }
                cachedProgress = null
                return
            }
            lastError = health[id]?.lastError ?: registry.all().mapNotNull { relevantHealth(it.descriptor)?.lastError }.firstOrNull()
            if (progressivePageFill && isTargetPageSatisfied()) {
                cancelRequests { it.explicitCandidateId == null }
                scheduler.finishRound()
            }

        } catch (failure: DiscoveryFailure) {
            active.remove(id)
            if (failure.code == DiscoveryError.CAPACITY_REACHED) {
                terminalState = DiscoveryState.CAPACITY_REACHED; lastError = failure.code; cancelAll()
            } else if (failure.code != DiscoveryError.CANCELLED) finishFailure(request, failure.code)
            else if (authority != null && !authority.isCurrent(clock.nowMillis())) {
                retiredAuthoritySources += id; pendingPool.removeProvider(id); sessionProgress.remove(id)
                sourceAuthorities.remove(id); cachedProgress = null; summaryFence.invalidate()
            }
        } catch (_: Exception) { active.remove(id); failStorage() }
        finally {
            // The request may already have left active when a final commit guard throws.
            // Always finish its candidate directly; cancellation cleanup cannot recover that identity.
            request.explicitCandidateId?.let { candidateId ->
                val candidate = pendingPool.snapshot().find { it.candidateId == candidateId }
                val summary = if (request.operation.cancellation.isCancelled || !gateOpen)
                    VerificationSummary("scheduler", EngineOutcome.CANCELLED, EngineEvidence.NONE)
                else candidate?.verification ?: VerificationSummary("scheduler", EngineOutcome.UNKNOWN, EngineEvidence.NONE)
                pendingPool.mark(candidateId, false, summary)
            }
        }
    }

    private fun finishFailure(request: ActiveRequest, error: DiscoveryError, retryAtEpochMillis: Long? = null) {
        active.remove(request.descriptor.id)
        request.retry?.cancel()
        request.explicitCandidateId?.let {
            pendingPool.mark(it, false, VerificationSummary("scheduler", EngineOutcome.UNKNOWN, EngineEvidence.NONE))
            return
        }
        val previous = health[request.descriptor.id] ?: ProviderHealth()
        val blocked = error in setOf(DiscoveryError.UNSUPPORTED_FILTER, DiscoveryError.SOURCE_CONFIGURATION, DiscoveryError.INVALID_QUERY)
        val localCooldownDuration = if (progressivePageFill && !isTargetPageSatisfied() &&
            error != DiscoveryError.RATE_LIMITED && retryAtEpochMillis == null
        ) {
            when (previous.failureCount) {
                0 -> minOf(limits.cooldownMillis, 1_500L)
                1 -> minOf(limits.cooldownMillis, 3_500L)
                2 -> minOf(limits.cooldownMillis, 8_000L)
                else -> limits.cooldownMillis
            }
        } else {
            limits.cooldownMillis
        }
        health[request.descriptor.id] = ProviderHealth(previous.failureCount + 1,
            if (blocked) 0 else maxOf(clock.nowMillis() + localCooldownDuration, previous.cooldownUntilEpochMillis, retryAtEpochMillis ?: 0), error,
            if (blocked) request.request.profile.queryKey else null)
        lastError = error
    }
    private fun cancelRequests(predicate: (ActiveRequest) -> Boolean) {
        val cancelled = active.values.filter(predicate)
        // Remove identities before invoking cancellation: callbacks may be synchronous.
        cancelled.forEach {
            active.remove(it.descriptor.id, it); scheduler.release(it.descriptor.id)
            it.operation.commonsStageTrace?.event(CommonsStage.CANCEL_SIGNAL, CommonsStageFailure.CANCELLED)
            it.operation.commonsStageTrace?.finish(CommonsStageOutcome.CANCELLED, CommonsStageFailure.CANCELLED)
            providerCallbackLatency?.cancelled(it.operation)
            it.explicitCandidateId?.let { id -> pendingPool.mark(id, false, VerificationSummary("scheduler", EngineOutcome.CANCELLED, EngineEvidence.NONE)) }
        }
        cancelled.forEach { it.operation.cancellation.cancel(); it.retry?.cancel(); it.handle?.cancel() }
    }
    private fun cancelAll(endRound: Boolean = true) {
        cooldownWakeup?.cancel(); cooldownWakeup = null
        summaryFence.invalidate()
        // Remove identities before callbacks. Lifecycle and media priority pause the existing round;
        // they never refund spent requests. Policy changes retire it and need fresh explicit demand.
        if (endRound) scheduler.suspend() else scheduler.pause()
        val cancelled = active.values.toList(); active.clear()
        cancelled.forEach { request ->
            request.operation.commonsStageTrace?.event(CommonsStage.CANCEL_SIGNAL, CommonsStageFailure.CANCELLED)
            request.operation.commonsStageTrace?.finish(CommonsStageOutcome.CANCELLED, CommonsStageFailure.CANCELLED)
            providerCallbackLatency?.cancelled(request.operation)
            request.explicitCandidateId?.let { pendingPool.mark(it, false, VerificationSummary("scheduler", EngineOutcome.CANCELLED, EngineEvidence.NONE)) }
        }
        cancelled.forEach { it.operation.cancellation.cancel(); it.retry?.cancel(); it.handle?.cancel() }
    }
    private fun failStoreOperation(failure: Exception) {
        if (failure is DiscoveryFailure && failure.code == DiscoveryError.CAPACITY_REACHED) {
            terminalState = DiscoveryState.CAPACITY_REACHED; lastError = failure.code; cancelAll()
        } else failStorage()
    }
    private fun failStorage() { terminalState = DiscoveryState.FAILED; lastError = DiscoveryError.STORAGE_UNAVAILABLE; cancelAll() }
    override fun close() = synchronized(lock) {
        sessionAdmission?.revoke()
        closed = true; cancelAll(); providerCallbackLatency?.endSession(latencySession); commonsStageDiagnostics?.endSession(commonsStageSession); pendingPool.clear(); explicitlyAttempted.clear(); sessionProgress.clear(); clearAuthorityState(); incognitoStore?.clear(); incognitoStore = null; current = null
    }

    private companion object {
        const val MAX_PROGRESSIVE_STEPS_PER_DEMAND = 80
        const val MAX_EMPTY_FILTERED_PAGES = 64
    }
}
