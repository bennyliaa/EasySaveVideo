package com.easysavevideo.app.discovery

import android.content.Context
import com.easysavevideo.commons.CommonsIdentity
import com.easysavevideo.commons.maintenance.ProviderPackageKind
import com.easysavevideo.commons.maintenance.ProviderPackageVerifier
import com.easysavevideo.commons.maintenance.ProviderRepository
import com.easysavevideo.commons.maintenance.ProviderRepositoryResult
import com.easysavevideo.commons.maintenance.ProviderTarget
import com.easysavevideo.commons.maintenance.ProviderUpdateError
import com.easysavevideo.commons.maintenance.ProviderUpdateKind
import com.easysavevideo.commons.maintenance.ProviderUpdateOutcome
import com.easysavevideo.commons.maintenance.ProviderUpdateRuntime
import com.easysavevideo.commons.maintenance.ProviderUpdateSource
import com.easysavevideo.commons.maintenance.RepositoryPolicyVerifier
import com.easysavevideo.commons.rules.AnonymousRuleHttpSource
import com.easysavevideo.commons.rules.RuleResponseSource
import com.easysavevideo.commons.rules.SignedJsonVideoSearchProvider
import com.easysavevideo.commons.rules.SignedRuleVideoSearchProvider
import com.easysavevideo.core.model.EpochClock
import com.easysavevideo.discovery.CancellationHandle
import com.easysavevideo.discovery.DiscoveryError
import com.easysavevideo.discovery.DiscoveryFailure
import com.easysavevideo.discovery.DiscoveryTimer
import com.easysavevideo.discovery.JvmDiscoveryTimer
import com.easysavevideo.discovery.ProviderDescriptor
import com.easysavevideo.discovery.VideoSearchProvider
import java.io.File
import java.security.PublicKey
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Non-secret host status for read-only diagnostics and management UI. */
data class DeclarativeProviderHostStatus(
    val interpreterEnabled: Boolean,
    val configuredTargetCount: Int,
    val activeTargetCount: Int,
    val packageRootsConfigured: Boolean,
    val policyRootsConfigured: Boolean,
    val updateEndpointConfigured: Boolean,
    val targetIds: List<String> = emptyList(),
) {
    override fun toString(): String = "DeclarativeProviderHostStatus([redacted])"
}

/** Fixed host-compiled specification for one signed declarative rule target. */
internal class DeclarativeProviderSpec(
    val admission: ProviderRepositoryAdmission,
    packageTrustedKeys: Map<String, PublicKey> = emptyMap(),
    policyTrustedKeys: Map<String, PublicKey> = emptyMap(),
    private val responseSourceFactory: ((ProviderTarget, EpochClock) -> RuleResponseSource)? = null,
    val updatePackageSource: ProviderUpdateSource? = null,
    val updatePolicySource: ProviderUpdateSource? = null,
) {
    val target: ProviderTarget get() = admission.target
    val providerId: String get() = target.providerId
    val sourceName: String get() = target.sourceName
    val packageTrustedKeys: Map<String, PublicKey> = Collections.unmodifiableMap(LinkedHashMap(packageTrustedKeys))
    val policyTrustedKeys: Map<String, PublicKey> = Collections.unmodifiableMap(LinkedHashMap(policyTrustedKeys))
    val packageRootsConfigured: Boolean get() = this.packageTrustedKeys.isNotEmpty()
    val policyRootsConfigured: Boolean get() = this.policyTrustedKeys.isNotEmpty()
    val updateEndpointConfigured: Boolean get() = updatePackageSource != null || updatePolicySource != null

    init {
        require(target.kind in setOf(
            ProviderPackageKind.DECLARATIVE_JSON_CANDIDATES_V1,
            ProviderPackageKind.BOUNDED_HTTP_CANDIDATES_V1,
        ))
        require(providerId != CommonsIdentity.PROVIDER_ID)
        require(providerId !in RESERVED_PROVIDER_IDS)
    }

    internal fun createResponseSource(clock: EpochClock): RuleResponseSource = when {
        responseSourceFactory != null -> responseSourceFactory.invoke(target, clock)
        target.kind == ProviderPackageKind.BOUNDED_HTTP_CANDIDATES_V1 ->
            AnonymousRuleHttpSource(requireNotNull(target.httpEndpoint), clock)
        else -> RuleResponseSource { throw DiscoveryFailure(DiscoveryError.SOURCE_CONFIGURATION) }
    }

    override fun toString(): String = "DeclarativeProviderSpec([redacted])"

    private companion object {
        val RESERVED_PROVIDER_IDS = setOf("local-demo", "searxng-1", "searxng-2", "searxng-3")
    }
}

/**
 * Bounded process owner for signed declarative rule repositories, providers, updates and management.
 * When [interpreterEnabled] is false, initialization, disk opens, updates and providers remain closed.
 */
internal class DeclarativeProviderHost(
    val interpreterEnabled: Boolean,
    specs: List<DeclarativeProviderSpec>,
    private val directoryProvider: () -> File,
    private val clock: EpochClock = EpochClock(System::currentTimeMillis),
    private val timerProvider: () -> DiscoveryTimer = { JvmDiscoveryTimer() },
) : AutoCloseable {
    private val specList: List<DeclarativeProviderSpec> = specs.toList()
    private val specById: Map<String, DeclarativeProviderSpec> = specList.associateBy { it.providerId }

    init {
        require(specList.size <= ProviderRepositoryOwner.MAX_RULE_TARGETS)
        require(specById.size == specList.size)
        require(specList.map { it.admission.directoryName }.distinct().size == specList.size)
    }

    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private val revisions = AtomicLong(0)
    val managementRevision: Long get() = revisions.get()

    private val changeSubscribers = CopyOnWriteArrayList<() -> Unit>()
    private val repositories = mutableMapOf<String, ProviderRepository>()
    private val knownGenerations = mutableMapOf<String, Long>()
    private val registeredObservers = mutableSetOf<String>()
    private val changeHandles = mutableListOf<AutoCloseable>()
    private val cachedProviders = mutableMapOf<String, VideoSearchProvider>()
    private val updateRuntimes = mutableMapOf<Pair<String, ProviderUpdateKind>, ProviderUpdateRuntime>()
    private var sharedTimer: DiscoveryTimer? = null

    private val owner: ProviderRepositoryOwner? = if (interpreterEnabled && specList.isNotEmpty()) {
        ProviderRepositoryOwner(specList.map { it.admission }) { directory, target ->
            val spec = checkNotNull(specById[target.providerId]) { "TARGET_NOT_ADMITTED" }
            ProviderRepository(
                directory = directory,
                target = target,
                verifier = ProviderPackageVerifier(spec.packageTrustedKeys, target),
                clock = clock,
                policyVerifier = RepositoryPolicyVerifier(spec.policyTrustedKeys, target),
            )
        }
    } else null

    fun initialize() {
        if (!interpreterEnabled || closed.get()) return
        specList.forEach { openRepository(it.providerId) }
    }

    internal fun openRepository(providerId: String): ProviderRepository? {
        if (!interpreterEnabled || closed.get()) return null
        val activeOwner = owner ?: return null
        if (providerId !in specById) return null
        synchronized(lock) { repositories[providerId] }?.let { return it }
        val repo = activeOwner.openTarget(directoryProvider(), providerId) ?: return null
        val generation = repo.snapshot().generation
        val shouldObserve = synchronized(lock) {
            if (closed.get()) false
            else {
                repositories.putIfAbsent(providerId, repo)
                knownGenerations.putIfAbsent(providerId, generation)
                registeredObservers.add(providerId)
            }
        }
        if (shouldObserve) {
            val handle = try {
                repo.observeChanges { syncRepositoryChange(providerId, repo.snapshot().generation) }
            } catch (_: Exception) {
                null
            }
            if (handle != null) {
                val closeNow = synchronized(lock) {
                    if (closed.get()) true else { changeHandles += handle; false }
                }
                if (closeNow) try { handle.close() } catch (_: Exception) { }
            }
        } else if (closed.get()) {
            try { repo.close() } catch (_: Exception) { }
            return null
        }
        return synchronized(lock) { repositories[providerId] }
    }

    fun providers(disabledIds: Set<String> = emptySet()): List<VideoSearchProvider> {
        if (!interpreterEnabled || closed.get()) return emptyList()
        return specList.mapNotNull { spec ->
            if (spec.providerId in disabledIds) return@mapNotNull null
            val repo = synchronized(lock) { repositories[spec.providerId] } ?: return@mapNotNull null
            val descriptor = repo.ruleDescriptor()
            if (repo.snapshot().policy.enabled && descriptor.version != "unavailable") {
                providerFor(spec, repo)
            } else null
        }
    }

    fun sourceChoices(descriptors: List<ProviderDescriptor>): List<DiscoverySourceChoice> {
        if (!interpreterEnabled || closed.get()) return emptyList()
        return descriptors.mapNotNull { descriptor ->
            val spec = specById[descriptor.id] ?: return@mapNotNull null
            if (descriptor.version == "unavailable") null
            else DiscoverySourceChoice(
                namespace = spec.providerId,
                label = spec.sourceName,
                synthetic = false,
                candidateOnly = true,
            )
        }
    }

    fun managementBackend(providerId: String): ProviderManagementBackend? {
        if (!interpreterEnabled || closed.get() || providerId !in specById) return null
        return object : ProviderManagementBackend {
            private fun repository(): ProviderRepository =
                checkNotNull(openRepository(providerId)) { "LOCAL_UNAVAILABLE" }

            override fun inspect() = repository().snapshot()
            override fun rejectCandidate(expectedVersion: Long, checkCancelled: () -> Unit) =
                changed(repository().rejectCandidate(expectedVersion, checkCancelled))

            override fun rollback(expectedGeneration: Long, checkCancelled: () -> Unit) =
                changed(repository().rollback(expectedGeneration, checkCancelled))

            private fun changed(result: ProviderRepositoryResult): ProviderRepositoryResult {
                if (result is ProviderRepositoryResult.Success) {
                    syncRepositoryChange(providerId, result.snapshot.generation)
                }
                return result
            }
        }
    }

    fun executePackageUpdate(
        providerId: String,
        deadlineEpochMillis: Long,
        callback: (ProviderUpdateOutcome) -> Unit,
    ): CancellationHandle = executeUpdate(providerId, ProviderUpdateKind.PACKAGE, deadlineEpochMillis, callback)

    fun executePolicyUpdate(
        providerId: String,
        deadlineEpochMillis: Long,
        callback: (ProviderUpdateOutcome) -> Unit,
    ): CancellationHandle = executeUpdate(providerId, ProviderUpdateKind.REPOSITORY_POLICY, deadlineEpochMillis, callback)

    private fun executeUpdate(
        providerId: String,
        kind: ProviderUpdateKind,
        deadlineEpochMillis: Long,
        callback: (ProviderUpdateOutcome) -> Unit,
    ): CancellationHandle {
        fun unavailable(): CancellationHandle {
            callback(ProviderUpdateOutcome.Failure(ProviderUpdateError.SOURCE_UNAVAILABLE))
            return CancellationHandle {}
        }
        if (!interpreterEnabled || closed.get()) return unavailable()
        val spec = specById[providerId] ?: return unavailable()
        val source = if (kind == ProviderUpdateKind.PACKAGE) spec.updatePackageSource else spec.updatePolicySource
        if (source == null) return unavailable()
        val repo = openRepository(providerId) ?: return unavailable()
        val runtime = synchronized(lock) {
            if (closed.get()) null
            else updateRuntimes.getOrPut(providerId to kind) {
                val timer = sharedTimer ?: timerProvider().also { sharedTimer = it }
                ProviderUpdateRuntime(repo, source, clock, timer, kind = kind)
            }
        } ?: return unavailable()
        return runtime.execute(deadlineEpochMillis) { outcome ->
            val completed = (outcome as? ProviderUpdateOutcome.Completed)?.result as? ProviderRepositoryResult.Success
            if (completed != null) {
                syncRepositoryChange(providerId, completed.snapshot.generation)
            }
            callback(outcome)
        }
    }

    fun subscribeChanges(callback: () -> Unit): AutoCloseable {
        if (!interpreterEnabled || closed.get()) return AutoCloseable {}
        changeSubscribers += callback
        return AutoCloseable { changeSubscribers.remove(callback) }
    }

    fun status(): DeclarativeProviderHostStatus {
        if (!interpreterEnabled || closed.get()) {
            return DeclarativeProviderHostStatus(
                interpreterEnabled = false,
                configuredTargetCount = 0,
                activeTargetCount = 0,
                packageRootsConfigured = false,
                policyRootsConfigured = false,
                updateEndpointConfigured = false,
                targetIds = emptyList(),
            )
        }
        val opened = synchronized(lock) { specList.mapNotNull { repositories[it.providerId] } }
        val activeCount = opened.count { repo ->
            repo.snapshot().policy.enabled && repo.ruleDescriptor().version != "unavailable"
        }
        return DeclarativeProviderHostStatus(
            interpreterEnabled = true,
            configuredTargetCount = specList.size,
            activeTargetCount = activeCount,
            packageRootsConfigured = specList.any { it.packageRootsConfigured },
            policyRootsConfigured = specList.any { it.policyRootsConfigured },
            updateEndpointConfigured = specList.any { it.updateEndpointConfigured },
            targetIds = specList.map { it.providerId },
        )
    }

    private fun providerFor(spec: DeclarativeProviderSpec, repo: ProviderRepository): VideoSearchProvider = synchronized(lock) {
        cachedProviders.getOrPut(spec.providerId) {
            val source = spec.createResponseSource(clock)
            when (spec.target.kind) {
                ProviderPackageKind.DECLARATIVE_JSON_CANDIDATES_V1 -> SignedJsonVideoSearchProvider(repo, source, clock)
                ProviderPackageKind.BOUNDED_HTTP_CANDIDATES_V1 -> SignedRuleVideoSearchProvider(repo, source, clock)
                ProviderPackageKind.COMMONS_PARAMETERS_V1 -> error("UNSUPPORTED_TARGET_KIND")
            }
        }
    }

    private fun syncRepositoryChange(providerId: String, generation: Long) {
        val changed = synchronized(lock) {
            val previous = knownGenerations.put(providerId, generation)
            previous != generation
        }
        if (changed) notifyChanged()
    }

    private fun notifyChanged() {
        revisions.incrementAndGet()
        changeSubscribers.forEach { subscriber ->
            try { subscriber() } catch (_: Exception) { }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val runtimes: List<ProviderUpdateRuntime>
        val timer: DiscoveryTimer?
        val handles: List<AutoCloseable>
        val repos: List<ProviderRepository>
        synchronized(lock) {
            runtimes = updateRuntimes.values.toList()
            updateRuntimes.clear()
            timer = sharedTimer
            sharedTimer = null
            handles = changeHandles.toList()
            changeHandles.clear()
            cachedProviders.clear()
            registeredObservers.clear()
            knownGenerations.clear()
            repos = repositories.values.toList()
            repositories.clear()
        }
        changeSubscribers.clear()
        runtimes.forEach { try { it.close() } catch (_: Exception) { } }
        try { (timer as? AutoCloseable)?.close() } catch (_: Exception) { }
        handles.forEach { try { it.close() } catch (_: Exception) { } }
        repos.forEach { try { it.close() } catch (_: Exception) { } }
    }

    override fun toString(): String = "DeclarativeProviderHost([redacted])"
}

/**
 * Single production gate and wiring entry point for signed declarative rule Providers.
 * The interpreter/execution gate remains closed by default; no build property, intent, or
 * preference overrides [INTERPRETER_ENABLED].
 */
object DeclarativeProviderRegistration {
    const val INTERPRETER_ENABLED: Boolean = false
    private val productionSpecs: List<DeclarativeProviderSpec> = emptyList()

    private val lock = Any()
    @Volatile private var host: DeclarativeProviderHost? = null
    private val subscribers = CopyOnWriteArrayList<() -> Unit>()

    val configured: Boolean get() = INTERPRETER_ENABLED && productionSpecs.isNotEmpty()
    val managementRevision: Long get() = if (INTERPRETER_ENABLED) host?.managementRevision ?: 0L else 0L

    fun status(): DeclarativeProviderHostStatus =
        if (!INTERPRETER_ENABLED) DeclarativeProviderHostStatus(
            interpreterEnabled = false,
            configuredTargetCount = 0,
            activeTargetCount = 0,
            packageRootsConfigured = false,
            policyRootsConfigured = false,
            updateEndpointConfigured = false,
            targetIds = emptyList(),
        )
        else host?.status() ?: DeclarativeProviderHostStatus(
            interpreterEnabled = true,
            configuredTargetCount = productionSpecs.size,
            activeTargetCount = 0,
            packageRootsConfigured = productionSpecs.any { it.packageRootsConfigured },
            policyRootsConfigured = productionSpecs.any { it.policyRootsConfigured },
            updateEndpointConfigured = productionSpecs.any { it.updateEndpointConfigured },
            targetIds = productionSpecs.map { it.providerId },
        )

    fun initialize(context: Context) {
        if (!INTERPRETER_ENABLED) return
        getOrCreateHost(context).initialize()
    }

    fun providers(disabledIds: Set<String> = emptySet()): List<VideoSearchProvider> =
        if (!INTERPRETER_ENABLED) emptyList() else host?.providers(disabledIds).orEmpty()

    fun sourceChoices(descriptors: List<ProviderDescriptor>): List<DiscoverySourceChoice> =
        if (!INTERPRETER_ENABLED) emptyList() else host?.sourceChoices(descriptors).orEmpty()

    fun managementBackend(context: Context, providerId: String): ProviderManagementBackend? =
        if (!INTERPRETER_ENABLED) null else getOrCreateHost(context).managementBackend(providerId)

    fun subscribeChanges(callback: () -> Unit): AutoCloseable {
        if (!INTERPRETER_ENABLED) return AutoCloseable {}
        subscribers += callback
        return AutoCloseable { subscribers.remove(callback) }
    }

    private fun getOrCreateHost(context: Context): DeclarativeProviderHost = synchronized(lock) {
        host ?: run {
            val app = context.applicationContext
            DeclarativeProviderHost(
                interpreterEnabled = INTERPRETER_ENABLED,
                specs = productionSpecs,
                directoryProvider = { File(app.filesDir, "provider-rules") },
            ).also { created ->
                created.subscribeChanges { subscribers.forEach { callback -> try { callback() } catch (_: Exception) { } } }
                host = created
            }
        }
    }
}
