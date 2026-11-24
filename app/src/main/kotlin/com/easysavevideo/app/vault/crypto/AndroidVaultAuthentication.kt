package com.easysavevideo.app.vault.crypto

import com.easysavevideo.app.vault.*
import com.easysavevideo.core.domain.VaultRepairLedgerPolicy
import com.easysavevideo.core.model.VaultAttemptIdentity
import com.easysavevideo.core.model.VaultRetryLedger
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeysetHandle
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.IdentityHashMap
import java.util.UUID
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import com.easysavevideo.library.export.ExportEvidence
import com.easysavevideo.library.export.ExportRelease

/** Real production adapter, instantiated only behind the separately closed entry gate.
 * One serial worker calls operations; registry revocation never waits on KDF or platform work.
 * Setup executes persistent-key creation and therefore requires the protected authorized flow.
 */
internal class AndroidVaultAuthentication(
    private val keystore: AndroidVaultKeystore = AndroidVaultKeystore(),
    // Internal platform seam: production always uses the existing exact-alias KeyStore leaf.
    private val deviceAead: (String, Boolean) -> Aead = keystore::deviceAead,
    private val biometric: (VaultBiometricBinding) -> VaultBiometricCryptoLeaf = { throw VaultOperationException(VaultFailure.UNSUPPORTED) },
    private val createBiometricKey: (String) -> Unit = { keystore.createBiometricKey(it); Unit },
    private val biometricText: (VaultBiometricBinding) -> Pair<CharSequence, CharSequence> = { throw VaultOperationException(VaultFailure.UNSUPPORTED) },
    private val deviceKeyExists: ((String) -> Boolean)? = null,
    private val createDeviceKey: (String, Boolean) -> Unit = { alias, requireHardware -> keystore.createDeviceKey(alias, requireHardware); Unit },
    private val deleteDeviceKey: (VaultRepairAliasRetirement, (VaultRepairAliasRetirement) -> String) -> AndroidVaultKeystore.AliasRetirementResult = keystore::deleteDeviceKey,
    private val deleteIncompleteAliases: (VaultPersistentIdentity?) -> AndroidVaultKeystore.AliasRetirementResult = keystore::deleteIncompleteInitializationAliases,
) : VaultAuthenticationPort {
    private val operationLock = Any()
    private val registryLock = Any()
    private var closed = false
    private val roots = IdentityHashMap<VaultRootCapability, Root>()
    private val proofs = IdentityHashMap<VaultStagedVerification, Proof>()
    private val mutations = IdentityHashMap<VaultCredentialMutation, Mutation>()
    private val repairMutations = IdentityHashMap<VaultRepairMutation, RepairMutation>()
    private val repairRetirements = IdentityHashMap<VaultRepairAliasRetirement, RepairAliasRetirement>()

    private val biometricOperations = IdentityHashMap<VaultBiometricOperation, BiometricOperation>()
    private val aliasRetirements = IdentityHashMap<VaultBiometricAliasRetirement, AliasRetirement>()

    private inner class BiometricOperation(
        val snapshot: VaultStoredSnapshot, val attempt: VaultAttemptIdentity?, val binding: VaultBiometricBinding,
        val workflowContext: VaultOperationContext, override val context: VaultOperationContext,
        val root: VaultRootCapability? = null,
    ) : VaultBiometricOperation {
        var pending: VaultBiometricPending? = null
        var started = false
        var revoked = false
        var continuation = false
        var resultSent = false
        var completed: ((VaultBiometricResult) -> Unit)? = null
        var stageProposal: VaultStagedData? = null
        var activationClaimed = false
        private val listeners = mutableListOf<() -> Unit>()
        override fun ownsSystemPromptFocus(): Boolean {
            val leaf = synchronized(registryLock) {
                if (closed || revoked || biometricOperations[this] !== this) null else pending
            }
            return leaf?.ownsSystemPromptFocus() == true
        }
        override fun onDrain(listener: () -> Unit) {
            synchronized(registryLock) { listeners += listener }
            pending?.onDrain { listener() }
        }
        override fun observeDrain(): ExportRelease = synchronized(registryLock) {
            if (continuation || pending?.observeDrain()?.let { it != ExportRelease.RELEASED } == true) ExportRelease.UNCONFIRMED
            else ExportRelease.RELEASED
        }
        override fun close() {
            val leaf = synchronized(registryLock) { revoked = true; pending }
            leaf?.close()
            if (observeDrain() == ExportRelease.RELEASED) synchronized(registryLock) {
                biometricOperations.remove(this); stageProposal = null; completed = null
            }
        }
        fun current() {
            // Host/runtime callbacks may take their own gate. Never invoke them under registryLock.
            context.checkActive(); binding.requireCurrent()
            synchronized(registryLock) { requireRegistered() }
        }
        fun requireRegistered() {
            requireOpen(); context.checkActive()
            if (biometricOperations[this] !== this || revoked) throw VaultOperationException(VaultFailure.CANCELLED)
        }
        fun deliver(result: VaultBiometricResult) {
            val consumer = synchronized(registryLock) {
                if (resultSent) null else { resultSent = true; completed }
            }
            if (consumer == null) { retireBiometricResult(result); return }
            try { consumer(result) } catch (_: Exception) { retireBiometricResult(result) }
        }
        override fun toString() = "VaultBiometricOperation(REDACTED)"
    }
    private inner class AliasRetirement(val root: VaultRootCapability, val fingerprint: ByteArray,
        val snapshot: VaultStoredSnapshot, val binding: VaultBiometricBinding,
        val context: VaultOperationContext, val kind: VaultBiometricAliasRetirementKind,
        val generation: Long?) : VaultBiometricAliasRetirement {
        var consumed = false
        var unknown = false
        override fun close() = synchronized(registryLock) {
            // Unknown deletion is an unresolved exact intent; closing cannot refresh its budget.
            if (!unknown) { aliasRetirements.remove(this); fingerprint.fill(0) }
        }
        override fun toString() = "VaultBiometricAliasRetirement(REDACTED)"
    }
    override fun observeBiometricDrain(): ExportRelease = synchronized(registryLock) {
        if (biometricOperations.values.any { it.observeDrain() != ExportRelease.RELEASED }) ExportRelease.UNCONFIRMED
        else ExportRelease.RELEASED
    }
    override fun biometricAvailability(snapshot: VaultStoredSnapshot, context: VaultOperationContext): VaultBiometricAvailability = serial(context) {
        requireReadyData(snapshot)
        // Availability is only an observation. It grants neither alias creation nor a Root.
        if (snapshot.data?.biometricState != VaultBiometricState.ACTIVE) VaultBiometricAvailability.UNAVAILABLE
        else if (!keystore.hasBiometricAlias(snapshot.identity)) VaultBiometricAvailability.KEY_UNAVAILABLE
        else VaultBiometricAvailability.AVAILABLE
    }
    private fun freshPasswordRoot(root: VaultRootCapability, snapshot: VaultStoredSnapshot,
        attempt: VaultAttemptIdentity, context: VaultOperationContext): KeysetHandle {
        val handle = ownedRoot(root, snapshot)
        synchronized(registryLock) {
            val owned = roots[root] ?: throw VaultOperationException(VaultFailure.REJECTED)
            if (!owned.passwordAuthenticated || owned.attempt != attempt || !owned.operation.sharesOperation(context))
                throw VaultOperationException(VaultFailure.REJECTED)
        }
        context.checkActive()
        val data = requireReadyData(snapshot)
        if (data.pendingPassword != null || data.retryLedger.reservedAttemptCount != 0L ||
            data.retryLedger.outstandingReservationId != null) throw VaultOperationException(VaultFailure.REJECTED)
        authenticateLedger(snapshot, context); verifyCatalog(handle, snapshot, context)
        return handle
    }
    private fun requireBiometricIdle() {
        if (observeBiometricDrain() != ExportRelease.RELEASED || observeMediaDrain() != ExportRelease.RELEASED)
            throw VaultOperationException(VaultFailure.RELEASE_UNKNOWN)
        synchronized(registryLock) {
            if (aliasRetirements.values.any { it.unknown } || mediaPrepared.isNotEmpty() || mediaMutations.isNotEmpty())
                throw VaultOperationException(VaultFailure.INCOMPLETE)
        }
    }
    private fun biometricOperation(snapshot: VaultStoredSnapshot, attempt: VaultAttemptIdentity?,
        binding: VaultBiometricBinding, context: VaultOperationContext, root: VaultRootCapability? = null): BiometricOperation {
        context.checkActive(); binding.requireCurrent()
        val operation = BiometricOperation(snapshot, attempt, binding, context,
            context.bounded(VaultRuntimeLimits.PROMPT_MILLIS), root)
        synchronized(registryLock) { requireOpen(); biometricOperations[operation] = operation }
        return operation
    }
    override fun prepareBiometricUnlock(snapshot: VaultStoredSnapshot, attempt: VaultAttemptIdentity,
        binding: VaultBiometricBinding, context: VaultOperationContext): VaultBiometricOperation = serial(context) {
        require(binding.purpose == VaultBiometricPurpose.UNLOCK)
        requireBiometricIdle()
        val data = requireReadyData(snapshot)
        requireReservedAttempt(data, attempt)
        if (data.biometricState != VaultBiometricState.ACTIVE) throw VaultOperationException(VaultFailure.REJECTED)
        authenticateLedger(snapshot, context)
        val operation = biometricOperation(snapshot, attempt, binding, context)
        prepareBiometricDecrypt(operation, activate = false)
    }
    override fun prepareBiometricEnrollment(root: VaultRootCapability, snapshot: VaultStoredSnapshot, attempt: VaultAttemptIdentity,
        binding: VaultBiometricBinding, context: VaultOperationContext): VaultBiometricOperation = serial(context) {
        require(binding.purpose == VaultBiometricPurpose.ENROLL_WRAP && binding.workflowIdentity != null)
        requireBiometricIdle(); binding.requireCurrent()
        val handle = freshPasswordRoot(root, snapshot, attempt, context)
        val data = requireReadyData(snapshot)
        if (data.biometricState !in setOf(VaultBiometricState.NONE, VaultBiometricState.REVOKED))
            throw VaultOperationException(VaultFailure.REJECTED)
        val generation = nextCatalogRevision(snapshot)
        if (data.slots.any { it.kind == VaultSlotKind.BIOMETRIC && it.generation >= generation })
            throw VaultOperationException(VaultFailure.REJECTED)
        val leaf = biometric(binding)
        val text = biometricText(binding)
        if (leaf.availability() != VaultBiometricAvailability.AVAILABLE) throw VaultOperationException(VaultFailure.UNAVAILABLE)
        // Existing aliases, including NONE orphans, require a separate exact retirement permit.
        if (keystore.hasBiometricAlias(snapshot.identity)) throw VaultOperationException(VaultFailure.INCOMPLETE)
        context.checkActive(); binding.requireCurrent(); requireRootCurrent(root, handle, context)
        createBiometricKey(snapshot.identity.biometricKeyAlias)
        context.checkActive(); binding.requireCurrent()
        val operation = biometricOperation(snapshot, attempt, binding, context, root)
        try {
            operation.pending = leaf.prepareWrapRoot(snapshot.identity, VaultCryptoWire.BIOMETRIC_SLOT, generation, handle,
                text.first, text.second, operation.context, binding) { outcome ->
                finishBiometric(operation) {
                    when (outcome) {
                        is AndroidVaultBiometric.Outcome.Failed -> biometricFailure(outcome.failure)
                        is AndroidVaultBiometric.Outcome.Completed -> {
                            requireRootCurrent(root, handle, operation.context)
                            val slot = VaultSlotRecord(VaultCryptoWire.BIOMETRIC_SLOT, generation, VaultSlotKind.BIOMETRIC, outcome.value, true)
                            val proposed = resealCatalog(handle, snapshot, data.copy(
                                slots = (data.slots.filter { it.kind != VaultSlotKind.BIOMETRIC } + slot).sortedBy { it.kind.ordinal },
                                catalogRevision = generation, biometricState = VaultBiometricState.PENDING), operation.context)
                            operation.current(); requireRootCurrent(root, handle, operation.context)
                            val mutation = registerMutation(snapshot, proposed, VaultCredentialMutationKind.STAGE_BIOMETRIC, null, operation.context)
                            operation.stageProposal = proposed
                            VaultBiometricResult.Mutation(mutation)
                        }
                    }
                }
            }
            operation
        } catch (failure: Exception) { operation.close(); throw failure }
    }
    override fun prepareBiometricActivation(snapshot: VaultStoredSnapshot, enrollment: VaultBiometricOperation,
        binding: VaultBiometricBinding, context: VaultOperationContext): VaultBiometricOperation = serial(context) {
        require(binding.purpose == VaultBiometricPurpose.ENROLL_VERIFY && binding.workflowIdentity != null)
        requireBiometricIdle()
        val previous = synchronized(registryLock) { biometricOperations[enrollment] }
            ?: throw VaultOperationException(VaultFailure.REJECTED)
        requireLineage(previous.workflowContext, context)
        if (previous.revoked || previous.activationClaimed || previous.binding.purpose != VaultBiometricPurpose.ENROLL_WRAP ||
            !previous.binding.sameWorkflow(binding) || !previous.resultSent || previous.stageProposal == null ||
            snapshot != previous.snapshot.copy(storeRevision = previous.snapshot.storeRevision + 1, data = previous.stageProposal))
            throw VaultOperationException(VaultFailure.CONFLICT)
        val data = requireReadyData(snapshot)
        if (data.biometricState != VaultBiometricState.PENDING || data.pendingPassword != null)
            throw VaultOperationException(VaultFailure.REJECTED)
        authenticateLedger(snapshot, context)
        // Ledger verification may execute provider work. Recheck and consume the original
        // enrollment capability atomically with registration of its one successor operation.
        context.checkActive(); binding.requireCurrent()
        val operation = BiometricOperation(snapshot, previous.attempt, binding, context,
            context.bounded(VaultRuntimeLimits.PROMPT_MILLIS))
        synchronized(registryLock) {
            requireOpen(); context.checkActive()
            if (biometricOperations[enrollment] !== previous || previous.revoked || previous.activationClaimed ||
                previous.binding.purpose != VaultBiometricPurpose.ENROLL_WRAP || !previous.binding.sameWorkflow(binding) ||
                !previous.resultSent || previous.stageProposal == null || snapshot != previous.snapshot.copy(
                    storeRevision = previous.snapshot.storeRevision + 1, data = previous.stageProposal))
                throw VaultOperationException(VaultFailure.REJECTED)
            previous.activationClaimed = true
            biometricOperations[operation] = operation
        }
        prepareBiometricDecrypt(operation, activate = true)
    }
    private fun prepareBiometricDecrypt(operation: BiometricOperation, activate: Boolean): BiometricOperation {
        val snapshot = operation.snapshot
        val data = requireReadyData(snapshot)
        val slot = data.slots.single { it.kind == VaultSlotKind.BIOMETRIC }
        try {
            val text = biometricText(operation.binding)
            operation.pending = biometric(operation.binding).prepareUnwrapRoot(snapshot.identity, slot.slotId, slot.generation,
                slot.envelope, text.first, text.second, operation.context, operation.binding) { outcome ->
                finishBiometric(operation) {
                    when (outcome) {
                        is AndroidVaultBiometric.Outcome.Failed -> biometricFailure(outcome.failure)
                        is AndroidVaultBiometric.Outcome.Completed -> {
                            val handle = outcome.value
                            verifyCatalog(handle, snapshot, operation.context)
                            operation.current()
                            if (activate) {
                                val proposed = resealCatalog(handle, snapshot, data.copy(catalogRevision = nextCatalogRevision(snapshot),
                                    biometricState = VaultBiometricState.ACTIVE), operation.context)
                                operation.current()
                                VaultBiometricResult.Mutation(registerMutation(snapshot, proposed,
                                    VaultCredentialMutationKind.ACTIVATE_BIOMETRIC, null, operation.context))
                            } else {
                                val fingerprint = VaultCryptoWire.catalogFingerprint(snapshot)
                                val root = synchronized(registryLock) {
                                    operation.requireRegistered()
                                    Root(handle, snapshot.identity, checkNotNull(operation.attempt), fingerprint,
                                        operation.context, passwordAuthenticated = false).also { roots[it] = it }
                                }
                                VaultBiometricResult.Unlocked(root)
                            }
                        }
                    }
                }
            }
            return operation
        } catch (failure: Exception) { operation.close(); throw failure }
    }
    override fun startBiometric(operation: VaultBiometricOperation, completed: (VaultBiometricResult) -> Unit) {
        val owned = synchronized(registryLock) { biometricOperations[operation] }
            ?: throw VaultOperationException(VaultFailure.REJECTED)
        owned.current()
        synchronized(registryLock) {
            owned.requireRegistered()
            if (owned.started) throw VaultOperationException(VaultFailure.REJECTED)
            owned.started = true; owned.completed = completed
        }
        checkNotNull(owned.pending).start()
    }
    private fun finishBiometric(operation: BiometricOperation, block: () -> VaultBiometricResult) {
        synchronized(registryLock) { operation.continuation = true }
        var result: VaultBiometricResult? = null
        try {
            result = serial(operation.context) { operation.current(); block() }
            if (result !is VaultBiometricResult.Failed) operation.current()
            operation.deliver(result)
            result = null // Ownership transfers only after the exact callback returns normally.
        } catch (failure: Exception) {
            result?.let(::retireBiometricResult)
            operation.deliver(VaultBiometricResult.Failed((failure as? VaultOperationException)?.category ?: VaultFailure.REJECTED))
        } finally { synchronized(registryLock) { operation.continuation = false } }
    }
    private fun retireBiometricResult(result: VaultBiometricResult) {
        when (result) {
            is VaultBiometricResult.Unlocked -> result.root.close()
            is VaultBiometricResult.Mutation -> result.mutation.close()
            is VaultBiometricResult.Failed -> Unit
        }
    }
    private fun biometricFailure(failure: AndroidVaultBiometric.Failure): VaultBiometricResult.Failed = when (failure) {
        AndroidVaultBiometric.Failure.CANCELLED -> VaultBiometricResult.Failed(VaultFailure.CANCELLED)
        AndroidVaultBiometric.Failure.TIMEOUT -> VaultBiometricResult.Failed(VaultFailure.DEADLINE)
        AndroidVaultBiometric.Failure.TEMPORARY_LOCKOUT -> VaultBiometricResult.Failed(VaultFailure.UNAVAILABLE, VaultBiometricAvailability.TEMPORARY_LOCKOUT)
        AndroidVaultBiometric.Failure.PERMANENT_LOCKOUT -> VaultBiometricResult.Failed(VaultFailure.UNAVAILABLE, VaultBiometricAvailability.PERMANENT_LOCKOUT)
        AndroidVaultBiometric.Failure.SLOT_UNAVAILABLE -> VaultBiometricResult.Failed(VaultFailure.UNAVAILABLE, VaultBiometricAvailability.KEY_UNAVAILABLE)
        else -> VaultBiometricResult.Failed(VaultFailure.REJECTED)
    }
    override fun prepareBiometricRevocation(root: VaultRootCapability, snapshot: VaultStoredSnapshot, attempt: VaultAttemptIdentity,
        binding: VaultBiometricBinding, context: VaultOperationContext): VaultCredentialMutation = serial(context) {
        require(binding.purpose == VaultBiometricPurpose.RETIRE_ALIAS && binding.workflowIdentity != null)
        requireBiometricIdle(); binding.requireCurrent()
        val handle = freshPasswordRoot(root, snapshot, attempt, context)
        val data = requireReadyData(snapshot)
        if (data.biometricState !in setOf(VaultBiometricState.PENDING, VaultBiometricState.ACTIVE))
            throw VaultOperationException(VaultFailure.REJECTED)
        val proposed = resealCatalog(handle, snapshot, data.copy(catalogRevision = nextCatalogRevision(snapshot),
            biometricState = VaultBiometricState.REVOKED), context)
        binding.requireCurrent(); requireRootCurrent(root, handle, context)
        registerMutation(snapshot, proposed, VaultCredentialMutationKind.REVOKE_BIOMETRIC, null, context)
    }
    override fun prepareBiometricAliasRetirement(root: VaultRootCapability, snapshot: VaultStoredSnapshot, attempt: VaultAttemptIdentity,
        binding: VaultBiometricBinding, context: VaultOperationContext): VaultBiometricAliasRetirement = serial(context) {
        require(binding.purpose == VaultBiometricPurpose.RETIRE_ALIAS && binding.workflowIdentity != null)
        requireBiometricIdle(); binding.requireCurrent()
        freshPasswordRoot(root, snapshot, attempt, context)
        val data = requireReadyData(snapshot)
        val kind = when (data.biometricState) {
            VaultBiometricState.NONE -> VaultBiometricAliasRetirementKind.ORPHAN_NONE
            VaultBiometricState.REVOKED -> VaultBiometricAliasRetirementKind.REVOKED_SLOT
            else -> throw VaultOperationException(VaultFailure.REJECTED)
        }
        val generation = data.slots.singleOrNull { it.kind == VaultSlotKind.BIOMETRIC }?.generation
        if ((kind == VaultBiometricAliasRetirementKind.ORPHAN_NONE) != (generation == null))
            throw VaultOperationException(VaultFailure.REJECTED)
        synchronized(registryLock) {
            if (aliasRetirements.isNotEmpty()) throw VaultOperationException(VaultFailure.INCOMPLETE)
            AliasRetirement(root, VaultCryptoWire.snapshotFingerprint(snapshot), snapshot, binding, context, kind, generation)
                .also { aliasRetirements[it] = it }
        }
    }
    override fun retireBiometricAlias(snapshot: VaultStoredSnapshot, permission: VaultBiometricAliasRetirement,
        context: VaultOperationContext): VaultBiometricAliasRetirementResult = serial(context) {
        val owned = synchronized(registryLock) { aliasRetirements[permission] }
            ?: throw VaultOperationException(VaultFailure.REJECTED)
        requireLineage(owned.context, context); owned.binding.requireCurrent()
        if (owned.consumed) {
            // Unknown intent can be reconciled only by exact read-only absence under its original budget.
            if (!owned.unknown) throw VaultOperationException(VaultFailure.REJECTED)
            validateAliasRetirement(owned, snapshot, context)
            if (keystore.hasBiometricAlias(snapshot.identity)) return@serial VaultBiometricAliasRetirementResult.UNKNOWN
            owned.unknown = false; owned.close(); return@serial VaultBiometricAliasRetirementResult.ABSENT
        }
        validateAliasRetirement(owned, snapshot, context)
        val result = keystore.deleteBiometricKey(permission) { candidate ->
            if (candidate !== owned) throw VaultOperationException(VaultFailure.REJECTED)
            validateAliasRetirement(owned, snapshot, context)
            synchronized(registryLock) {
                if (aliasRetirements[owned] !== owned || owned.consumed)
                    throw VaultOperationException(VaultFailure.REJECTED)
                owned.consumed = true
            }
            owned.snapshot.identity
        }
        when (result) {
            AndroidVaultKeystore.AliasRetirementResult.ABSENT -> { owned.close(); VaultBiometricAliasRetirementResult.ABSENT }
            AndroidVaultKeystore.AliasRetirementResult.UNKNOWN -> { owned.unknown = true; VaultBiometricAliasRetirementResult.UNKNOWN }
        }
    }
    private fun validateAliasRetirement(owned: AliasRetirement, snapshot: VaultStoredSnapshot, context: VaultOperationContext) {
        requireLineage(owned.context, context); owned.binding.requireCurrent()
        synchronized(registryLock) {
            if (aliasRetirements[owned] !== owned) throw VaultOperationException(VaultFailure.REJECTED)
        }
        val actual = VaultCryptoWire.snapshotFingerprint(snapshot)
        try { if (!MessageDigest.isEqual(owned.fingerprint, actual)) throw VaultOperationException(VaultFailure.CONFLICT) }
        finally { actual.fill(0) }
        ownedRoot(owned.root, snapshot)
        if (observeBiometricDrain() != ExportRelease.RELEASED || observeMediaDrain() != ExportRelease.RELEASED)
            throw VaultOperationException(VaultFailure.RELEASE_UNKNOWN)
        synchronized(registryLock) {
            if (mediaPrepared.isNotEmpty() || mediaMutations.isNotEmpty() || mutations.isNotEmpty())
                throw VaultOperationException(VaultFailure.INCOMPLETE)
        }
    }

    private val mediaPrepared = IdentityHashMap<VaultPreparedMediaImport, PreparedMedia>()
    private val mediaMutations = IdentityHashMap<VaultMediaMutation, MediaMutation>()
    private val mediaProofs = IdentityHashMap<VaultFinalizedMediaProof, MediaProof>()
    private val mediaReaders = IdentityHashMap<VaultMediaReadCapability, MediaReaderOwner>()
    private class MediaReaderOwner(val root: VaultRootCapability, val reader: VaultControlledMediaReader)
    private inner class PreparedMedia(val root: VaultRootCapability, val rootHandle: KeysetHandle,
        var handle: KeysetHandle?, val binding: ByteArray, val source: VaultMediaSourceEvidence,
        val operation: VaultMediaOperation, val identity: VaultMediaObjectIdentity, val wrapped: VaultCiphertext,
        val context: VaultOperationContext) : VaultPreparedMediaImport {
        var writeStarted = false
        var writeCompleted = false
        var file: VaultOwnedCiphertext? = null
        override fun close() { synchronized(registryLock) { mediaPrepared.remove(this); handle = null; binding.fill(0) } }
        override fun toString() = "VaultPreparedMediaImport(REDACTED)"
    }
    private inner class MediaMutation(val fingerprint: ByteArray, val proposal: VaultMediaProposal,
        val context: VaultOperationContext, val root: VaultRootCapability, val rootHandle: KeysetHandle) : VaultMediaMutation {
        override fun close() { synchronized(registryLock) { mediaMutations.remove(this); fingerprint.fill(0) } }
        override fun toString() = "VaultMediaMutation(REDACTED)"
    }
    private inner class MediaProof(val file: VaultOwnedCiphertext, val root: VaultRootCapability,
        val evidence: VaultMediaFinalizedEvidence, val context: VaultOperationContext,
        val prepared: VaultPreparedMediaImport? = null, val committedEntry: VaultMediaEntry? = null,
        val committedSnapshot: ByteArray? = null) : VaultFinalizedMediaProof {
        override fun close() { synchronized(registryLock) { mediaProofs.remove(this); committedSnapshot?.fill(0) } }
        override fun toString() = "VaultFinalizedMediaProof(REDACTED)"
    }

    /** Ciphertext-only registry entry. The original operation remains authoritative across
     * narrower worker/SQL deadlines; a new operation cannot resurrect a cancelled proof.
     */
    private inner class Mutation(val fingerprint: ByteArray, val proposal: VaultCredentialMutationProposal,
        val operation: VaultOperationContext) : VaultCredentialMutation {
        override fun close() { synchronized(registryLock) { mutations.remove(this); fingerprint.fill(0) } }
        override fun toString() = "VaultCredentialMutation(REDACTED)"
    }
    private inner class RepairMutation(val fingerprint: ByteArray, val proposal: VaultRepairProposal,
        val operation: VaultOperationContext) : VaultRepairMutation {
        var aliasRetired = proposal.retiredDeviceKeyAlias == null
        override fun close() { synchronized(registryLock) { repairMutations.remove(this); fingerprint.fill(0) } }
        override fun toString() = "VaultRepairMutation(REDACTED)"
    }
    private inner class RepairAliasRetirement(val alias: String) : VaultRepairAliasRetirement {
        var consumed = false
        override fun close() { synchronized(registryLock) { repairRetirements.remove(this) } }
        override fun toString() = "VaultRepairAliasRetirement(REDACTED)"
    }

    private inner class Root(
        var keyset: KeysetHandle?, val identity: VaultPersistentIdentity,
        val attempt: VaultAttemptIdentity, val catalogBinding: ByteArray,
        val operation: VaultOperationContext, val passwordAuthenticated: Boolean = true,
    ) : VaultRootCapability {
        var revoked = false
        override fun close() {
            val readers = synchronized(registryLock) {
                revoked = true
                mediaPrepared.values.filter { it.root === this }.toList().forEach { it.close() }
                mediaMutations.values.filter { it.root === this }.toList().forEach { it.close() }
                mediaProofs.values.filter { it.root === this }.toList().forEach { it.close() }
                mediaReaders.values.filter { it.root === this }.map { it.reader }
                    .also { list -> list.forEach { it.revoke() } }
            }
            var unknown = false
            // Never hold the registry/revocation gate while waiting on actual reader IO or close.
            readers.forEach { if (it.closeAndObserve() != ExportRelease.RELEASED) unknown = true }
            if (unknown) throw VaultOperationException(VaultFailure.RELEASE_UNKNOWN)
            synchronized(registryLock) {
                if (mediaReaders.values.any { it.root === this }) throw VaultOperationException(VaultFailure.RELEASE_UNKNOWN)
                roots.remove(this); keyset = null; catalogBinding.fill(0)
            }
        }
        override fun toString() = "VaultRootCapability(REDACTED)"
    }
    private inner class Proof(val fingerprint: ByteArray) : VaultStagedVerification {
        override fun requireMatches(snapshot: VaultStoredSnapshot) = validateStagedVerification(snapshot, this)
        override fun close() { synchronized(registryLock) { proofs.remove(this); fingerprint.fill(0) } }
        override fun toString() = "VaultStagedVerification(REDACTED)"
    }

    override fun hasExistingVaultAliases(context: VaultOperationContext): Boolean = serial(context) {
        keystore.hasExistingVaultAliases().also { context.checkActive() }
    }

    override fun validatePasswordInput(input: VaultCredentialInput) {
        val chars = input.copyCharacters()
        try { VaultCryptoProfile.normalizeCredential(chars, profileKind(input.kind)).fill('\u0000') }
        catch (_: IllegalArgumentException) { throw VaultOperationException(VaultFailure.REJECTED) }
        finally { chars.fill('\u0000') }
    }

    override fun preparePasswordSetup(identity: VaultPersistentIdentity, input: VaultCredentialInput,
        context: VaultOperationContext): VaultStagedData = serial(context) {
        VaultCryptoWire.requireIdentity(identity)
        // Validate before any entropy or KeyStore side effect. Values never enter a DTO or log.
        val chars = input.copyCharacters()
        try { VaultCryptoProfile.normalizeCredential(chars, profileKind(input.kind)).fill('\u0000') }
        finally { chars.fill('\u0000') }
        context.checkActive()
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        passwordAead(input, salt, context).use { password ->
            context.checkActive()
            createDeviceKey(identity.deviceKeyAlias, input.kind == VaultCredentialKind.PIN)
            context.checkActive()
            val device = deviceAead(identity.deviceKeyAlias, input.kind == VaultCredentialKind.PIN)
            val root = VaultTinkKeysets.freshAes256Gcm()
            context.checkActive()
            val catalog = VaultTinkKeysets.freshAes256Gcm()
            val kind = slotKind(input.kind)
            val slotAad = passwordAad(identity, kind, salt)
            val outerAad = passwordAad(identity, kind, salt, VaultAadPurpose.DEVICE_PASSWORD_OUTER)
            val encryptedRoot = VaultTinkKeysets.wrap(root, nestedPassword(password, device, outerAad), slotAad)
            val slot = VaultSlotRecord(VaultCryptoWire.PASSWORD_SLOT, 1, kind,
                VaultCiphertext(VaultCryptoWire.passwordEnvelope(salt, encryptedRoot)), required = true)
            val encryptedCatalogKey = VaultTinkKeysets.wrap(catalog, VaultTinkKeysets.primitive(root),
                VaultCryptoWire.aad(identity, VaultAadPurpose.ROOT_CATALOG_KEYSET, revision = 1))
            val catalogPlain = VaultCryptoWire.emptyCatalog(identity, slot, 1)
            val catalogCipher = try { VaultTinkKeysets.primitive(catalog).encrypt(catalogPlain,
                VaultCryptoWire.aad(identity, VaultAadPurpose.CATALOG, revision = 1)) }
                finally { catalogPlain.fill(0) }
            val initialLedger = VaultRetryLedger(0, 0, -1, null)
            val marker = device.encrypt(VaultCryptoWire.marker(identity),
                VaultCryptoWire.aad(identity, VaultAadPurpose.INSTALLATION_MARKER))
            val result = VaultStagedData(listOf(slot), VaultCiphertext(encryptedCatalogKey),
                VaultCiphertext(catalogCipher, VaultRuntimeLimits.EMPTY_CATALOG_BYTES), 1,
                VaultCiphertext(marker), initialLedger, sealLedger(identity, initialLedger, context))
            context.checkActive()
            result // Setup never publishes or registers a root capability.
        }
    }

    override fun verifyStaged(snapshot: VaultStoredSnapshot, input: VaultCredentialInput,
        context: VaultOperationContext): VaultStagedVerification = serial(context) {
        if (snapshot.phase != VaultStorePhase.STAGED) throw VaultOperationException(VaultFailure.INCOMPLETE)
        val root = unwrapPassword(snapshot, input, context)
        verifyCatalog(root, snapshot, context)
        val fingerprint = VaultCryptoWire.snapshotFingerprint(snapshot)
        synchronized(registryLock) {
            requireOpen(); context.checkActive()
            Proof(fingerprint).also { proofs[it] = it }
        }
    }

    override fun validateStagedVerification(snapshot: VaultStoredSnapshot, verification: VaultStagedVerification) {
        synchronized(registryLock) {
            requireOpen()
            val proof = proofs[verification] ?: throw VaultOperationException(VaultFailure.REJECTED)
            if (snapshot.phase != VaultStorePhase.STAGED ||
                !MessageDigest.isEqual(proof.fingerprint, VaultCryptoWire.snapshotFingerprint(snapshot)))
                throw VaultOperationException(VaultFailure.CONFLICT)
        }
    }

    override fun authenticateLedger(snapshot: VaultStoredSnapshot, context: VaultOperationContext): VaultRetryLedger = serial(context) {
        val data = requireData(snapshot)
        deviceKeyExists?.let { exists ->
            if (!ledgerCheck { exists(snapshot.identity.deviceKeyAlias) }) {
                throw VaultOperationException(VaultFailure.DEVICE_KEY_UNAVAILABLE)
            }
        }
        // Preserve the trusted stage; a provider/permission failure is not evidence of corrupt bytes.
        val device = ledgerCheck { deviceAead(snapshot.identity.deviceKeyAlias, false) }
        val marker = authenticatedRecord(device, data.installationMarker,
            VaultCryptoWire.aad(snapshot.identity, VaultAadPurpose.INSTALLATION_MARKER),
            VaultFailure.INSTALLATION_MISMATCH_OR_CORRUPT)
        try {
            if (!MessageDigest.isEqual(marker, VaultCryptoWire.marker(snapshot.identity)))
                throw VaultOperationException(VaultFailure.INSTALLATION_MISMATCH_OR_CORRUPT)
        } finally { marker.fill(0) }
        val expected = VaultCryptoWire.ledger(data.retryLedger)
        try {
            val actual = authenticatedRecord(device, data.retryLedgerEnvelope,
                VaultCryptoWire.aad(snapshot.identity, VaultAadPurpose.RETRY_LEDGER, revision = data.retryLedger.ledgerRevision),
                VaultFailure.RETRY_LEDGER_UNAVAILABLE_OR_CORRUPT)
            try {
                if (!MessageDigest.isEqual(actual, expected))
                    throw VaultOperationException(VaultFailure.RETRY_LEDGER_UNAVAILABLE_OR_CORRUPT)
            } finally { actual.fill(0) }
        } finally { expected.fill(0) }
        context.checkActive()
        data.retryLedger
    }

    private fun authenticatedRecord(device: Aead, envelope: VaultCiphertext, aad: ByteArray,
        mismatch: VaultFailure): ByteArray = ledgerCheck {
        // These device envelopes have the existing fixed 12-byte IV / 16-byte GCM tag format.
        if (envelope.size !in 28..VaultRuntimeLimits.ENVELOPE_BYTES) throw VaultOperationException(mismatch)
        try { device.decrypt(envelope.copyBytes(), aad) }
        catch (_: javax.crypto.AEADBadTagException) { throw VaultOperationException(mismatch) }
    }

    private inline fun <T> ledgerCheck(block: () -> T): T = try { block() }
        catch (failure: VaultOperationException) { throw failure }
        catch (_: android.security.keystore.KeyPermanentlyInvalidatedException) {
            // Also retained for an invalidation observed while using an already looked-up device key.
            throw VaultOperationException(VaultFailure.DEVICE_KEY_UNAVAILABLE)
        }
        catch (_: Exception) { throw VaultOperationException(VaultFailure.UNAVAILABLE) }

    override fun sealLedger(identity: VaultPersistentIdentity, ledger: VaultRetryLedger,
        context: VaultOperationContext): VaultCiphertext = serial(context) {
        val plain = VaultCryptoWire.ledger(ledger)
        try { VaultCiphertext(deviceAead(identity.deviceKeyAlias, false).encrypt(plain,
            VaultCryptoWire.aad(identity, VaultAadPurpose.RETRY_LEDGER, revision = ledger.ledgerRevision))) }
        finally { plain.fill(0); context.checkActive() }
    }

    override fun unlockPassword(snapshot: VaultStoredSnapshot, input: VaultCredentialInput,
        attempt: VaultAttemptIdentity, context: VaultOperationContext): VaultRootCapability = serial(context) {
        if (snapshot.phase != VaultStorePhase.READY || attempt.processInstance <= 0 || attempt.attemptId <= 0 || attempt.authEpoch < 0)
            throw VaultOperationException(VaultFailure.REJECTED)
        val ledger = authenticateLedger(snapshot, context)
        if (ledger.reservedAttemptCount <= 0 || ledger.outstandingReservationId == null)
            throw VaultOperationException(VaultFailure.REJECTED)
        val root = unwrapPassword(snapshot, input, context)
        verifyCatalog(root, snapshot, context) // No key scope exists before real persisted catalog authentication.
        val binding = VaultCryptoWire.catalogFingerprint(snapshot)
        synchronized(registryLock) {
            requireOpen(); context.checkActive()
            Root(root, snapshot.identity, attempt, binding, context).also { roots[it] = it }
        }
    }

    override fun readEmptyCatalog(root: VaultRootCapability, snapshot: VaultStoredSnapshot,
        context: VaultOperationContext): VaultEmptyCatalog = serial(context) {
        val handle = synchronized(registryLock) {
            requireOpen()
            val owned = roots[root] ?: throw VaultOperationException(VaultFailure.REJECTED)
            if (owned.revoked || snapshot.phase != VaultStorePhase.READY || owned.identity != snapshot.identity ||
                !MessageDigest.isEqual(owned.catalogBinding, VaultCryptoWire.catalogFingerprint(snapshot)))
                throw VaultOperationException(VaultFailure.CONFLICT)
            owned.keyset ?: throw VaultOperationException(VaultFailure.REJECTED)
        }
        val catalog = verifyCatalog(handle, snapshot, context)
        if (catalog.entries.isNotEmpty()) throw VaultOperationException(VaultFailure.UNSUPPORTED)
        val result = VaultEmptyCatalog(catalog.catalogRevision)
        synchronized(registryLock) {
            requireOpen(); context.checkActive()
            if (roots[root]?.keyset !== handle || roots[root]?.revoked != false) throw VaultOperationException(VaultFailure.CANCELLED)
            result
        }
    }

    override fun observeMediaDrain(): ExportRelease = synchronized(registryLock) {
        if (mediaReaders.isEmpty() && mediaPrepared.isEmpty()) ExportRelease.RELEASED else ExportRelease.UNCONFIRMED
    }

    override fun authenticateCatalog(root: VaultRootCapability, snapshot: VaultStoredSnapshot,
        context: VaultOperationContext): VaultAuthenticatedCatalog = serial(context) {
        val handle = ownedRoot(root, snapshot)
        verifyCatalog(handle, snapshot, context).also { requireRootCurrent(root, handle, context) }
    }

    override fun authenticateMediaJournal(root: VaultRootCapability, snapshot: VaultStoredSnapshot,
        context: VaultOperationContext): VaultMediaJournal? = serial(context) {
        val handle = ownedRoot(root, snapshot)
        readMediaJournal(handle, snapshot, context).also { requireRootCurrent(root, handle, context) }
    }

    override fun prepareMediaImport(root: VaultRootCapability, snapshot: VaultStoredSnapshot,
        source: VaultMediaSourceEvidence, operation: VaultMediaOperation, identity: VaultMediaObjectIdentity,
        context: VaultOperationContext): VaultPreparedMediaImport = serial(context) {
        val handle = ownedRoot(root, snapshot)
        val catalog = verifyCatalog(handle, snapshot, context)
        val journal = readMediaJournal(handle, snapshot, context) ?: throw VaultOperationException(VaultFailure.INCOMPLETE)
        require(operation.kind == VaultMediaKind.MOVE_IN && journal.operation == operation && journal.source == source.source &&
            journal.objectIdentity == identity && journal.phase in setOf(VaultMediaPhase.SOURCE_RESERVED, VaultMediaPhase.ENCRYPTING) &&
            !journal.cancelRequested && catalog.entries.none { it.identity.objectId == identity.objectId }) { "media-import-binding" }
        synchronized(registryLock) {
            requireRootCurrent(root, handle, context)
            require(mediaPrepared.isEmpty() && mediaReaders.isEmpty()) { "media-busy" }
        }
        require(identity.generation in 1 until Long.MAX_VALUE && operation.sequence in 1 until Long.MAX_VALUE) { "media-import-profile" }
        val streaming = VaultTinkStreamingKeysets.fresh()
        val wrapped = VaultCiphertext(VaultTinkStreamingKeysets.wrap(streaming, VaultTinkKeysets.primitive(handle),
            VaultMediaCatalogWire.aad(snapshot.identity, identity, source.evidence, 1)))
        // Capacity check is completed before the store creates any output file.
        val placeholder = VaultMediaEntry(identity, VaultMediaLimits.PROFILE, source.evidence,
            VaultCiphertextEvidence(source.evidence.bytes + 56, "0".repeat(64)), wrapped, source.displayName,
            source.durationMillis, source.width, source.height, operation, source.source)
        val capacity = VaultMediaCatalogWire.encode(snapshot.identity,
            requireData(snapshot).copy(catalogRevision = nextCatalogRevision(snapshot)), catalog.entries + placeholder)
        capacity.fill(0)
        synchronized(registryLock) {
            requireRootCurrent(root, handle, context)
            PreparedMedia(root, handle, streaming, VaultCryptoWire.catalogFingerprint(snapshot), source, operation,
                identity, wrapped, context).also { mediaPrepared[it] = it }
        }
    }

    override fun encryptMedia(prepared: VaultPreparedMediaImport, source: VaultMoveSourceCapability,
        target: VaultOwnedCiphertext, gate: VaultMediaPublicationGate, context: VaultOperationContext): Unit = serial(context) {
        val owned = requirePrepared(prepared, context)
        require(source.metadata == owned.source && target.identity == owned.identity &&
            target.operationId == owned.operation.operationId) { "media-import-source" }
        synchronized(registryLock) {
            require(!owned.writeStarted) { "media-no-restart" }; owned.writeStarted = true; owned.file = target
        }
        val check = { requirePrepared(prepared, context); Unit }
        require(withMediaIo(gate, context, check) { target.size() } == 0L) { "media-output-not-empty" }
        val raw = object : OutputStream() {
            override fun write(value: Int) { val one = byteArrayOf(value.toByte()); try { write(one, 0, 1) } finally { one.fill(0) } }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                require(offset >= 0 && length >= 0 && offset <= bytes.size - length)
                var done = 0
                while (done < length) {
                    val chunk = minOf(VaultMediaLimits.BUFFER_BYTES, length - done)
                    withMediaIo(gate, context, check) { target.append(bytes, offset + done, chunk) }
                    done += chunk
                }
            }
            override fun close() { /* Workflow, not Tink, owns actual output force/release. */ }
        }
        val buffer = ByteArray(VaultMediaLimits.BUFFER_BYTES)
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L; var zero = 0
        var stream: OutputStream? = null
        var streamCloseStarted = false
        var sourceCloseStarted = false
        try {
            stream = withMediaIo(gate, context, check) { VaultTinkStreamingKeysets.primitive(requireNotNull(owned.handle))
                .newEncryptingStream(raw, VaultMediaCatalogWire.aad(rootIdentity(owned.root), owned.identity, owned.source.evidence, 2)) }
            while (true) {
                context.checkActive(); check()
                val readPermit = gate.admit()
                try {
                    val read = source.input.stream.read(buffer)
                    context.checkActive(); check()
                    require(read in -1..buffer.size) { "media-source-count" }
                    if (read < 0) break
                    if (read == 0) { require(++zero <= VaultMediaLimits.MAX_ZERO_PROGRESS) { "media-zero-progress" }; continue }
                    zero = 0
                    require(count <= owned.source.evidence.bytes - read) { "media-source-size" }
                    digest.update(buffer, 0, read); count += read
                    withMediaIo(gate, context, check) { stream.write(buffer, 0, read) }
                } finally { buffer.fill(0); readPermit.close() }
            }
            require(count == owned.source.evidence.bytes && hex(digest.digest()) == owned.source.evidence.sha256) { "media-source-mismatch" }
            withMediaIo(gate, context, check) { streamCloseStarted = true; stream.close() }; stream = null
            if (withMediaIo(gate, context, check) { target.forceAndCloseWrite() } != ExportRelease.RELEASED)
                throw VaultOperationException(VaultFailure.RELEASE_UNKNOWN)
            sourceCloseStarted = true
            if (source.input.close() != ExportRelease.RELEASED) throw VaultOperationException(VaultFailure.RELEASE_UNKNOWN)
            requirePrepared(prepared, context).writeCompleted = true
        } finally {
            buffer.fill(0)
            if (!streamCloseStarted) {
                streamCloseStarted = true
                try { stream?.close() } catch (_: Exception) { }
            }
            // A close attempt is never blindly repeated after an uncertain result.
            if (!sourceCloseStarted) {
                sourceCloseStarted = true
                val release = try { source.input.close() } catch (_: Exception) { ExportRelease.UNCONFIRMED }
                if (release != ExportRelease.RELEASED) throw VaultOperationException(VaultFailure.RELEASE_UNKNOWN)
            }
        }
    }

    override fun verifyFinalMedia(prepared: VaultPreparedMediaImport, file: VaultOwnedCiphertext,
        gate: VaultMediaPublicationGate, context: VaultOperationContext): VaultFinalizedMediaProof = serial(context) {
        val owned = requirePrepared(prepared, context)
        require(owned.writeCompleted && owned.file === file) { "media-not-finalized" }
        val check = { requirePrepared(prepared, context); Unit }
        val ciphertext = digestCiphertext(file, gate, context, check)
        verifyPlaintext(owned.root, requireNotNull(owned.handle), rootIdentity(owned.root), owned.identity,
            owned.source.evidence, ciphertext, file, gate, context, check)
        synchronized(registryLock) {
            requirePrepared(prepared, context)
            MediaProof(file, owned.root, VaultMediaFinalizedEvidence(owned.identity, owned.source.evidence, ciphertext),
                context, prepared).also { mediaProofs[it] = it }
        }
    }

    override fun verifyCommittedMedia(root: VaultRootCapability, snapshot: VaultStoredSnapshot, ref: VaultMediaReadRef,
        file: VaultOwnedCiphertext, gate: VaultMediaPublicationGate, context: VaultOperationContext): VaultFinalizedMediaProof = serial(context) {
        val handle = ownedRoot(root, snapshot)
        val entry = selectMedia(handle, snapshot, ref, context)
        requireFile(file, entry)
        val check = { requireRootCurrent(root, handle, context) }
        require(digestCiphertext(file, gate, context, check) == entry.ciphertext) { "media-ciphertext-mismatch" }
        val streaming = unwrapMedia(handle, snapshot.identity, entry)
        verifyPlaintext(root, streaming, snapshot.identity, entry.identity, entry.plaintext, entry.ciphertext, file, gate, context, check)
        synchronized(registryLock) {
            requireRootCurrent(root, handle, context)
            MediaProof(file, root, VaultMediaFinalizedEvidence(entry.identity, entry.plaintext, entry.ciphertext), context,
                committedEntry = entry, committedSnapshot = VaultCryptoWire.snapshotFingerprint(snapshot))
                .also { mediaProofs[it] = it }
        }
    }

    override fun finishMediaImport(root: VaultRootCapability, expected: VaultStoredSnapshot,
        prepared: VaultPreparedMediaImport, proof: VaultFinalizedMediaProof, nextJournal: VaultMediaJournal,
        context: VaultOperationContext): VaultMediaMutation = serial(context) {
        val handle = ownedRoot(root, expected)
        val owned = requirePrepared(prepared, context)
        require(owned.root === root && owned.rootHandle === handle) { "media-root-substitution" }
        val binding = VaultCryptoWire.catalogFingerprint(expected)
        try { require(MessageDigest.isEqual(binding, owned.binding)) { "media-stale-catalog" } } finally { binding.fill(0) }
        val final = synchronized(registryLock) {
            val registered = mediaProofs[proof] ?: throw VaultOperationException(VaultFailure.REJECTED)
            require(registered.prepared === prepared && registered.file === owned.file) { "media-proof-substitution" }
            validateFinalizedMedia(proof, registered.file, context)
        }
        val before = requireReadyData(expected)
        val catalog = verifyCatalog(handle, expected, context)
        require(nextJournal.operation == owned.operation && nextJournal.source == owned.source.source &&
            nextJournal.objectIdentity == owned.identity && nextJournal.phase == VaultMediaPhase.COMMITTED_SOURCE_PENDING &&
            !nextJournal.cancelRequested && nextJournal.expectedCatalogRevision == before.catalogRevision + 1 &&
            nextJournal.plaintextEvidence == final.plaintext && nextJournal.ciphertextEvidence == final.ciphertext) { "media-final-journal" }
        VaultMediaJournalWire.requireSuccessor(readMediaJournal(handle, expected, context), nextJournal)
        val entry = VaultMediaEntry(owned.identity, VaultMediaLimits.PROFILE, final.plaintext, final.ciphertext, owned.wrapped,
            owned.source.displayName, owned.source.durationMillis, owned.source.width, owned.source.height, owned.operation, owned.source.source)
        val catalogKey = VaultTinkKeysets.unwrap(before.catalogKeysetEnvelope.copyBytes(), VaultTinkKeysets.primitive(handle),
            VaultCryptoWire.aad(expected.identity, VaultAadPurpose.ROOT_CATALOG_KEYSET, revision = before.catalogRevision))
        var proposed = before.copy(catalogRevision = nextCatalogRevision(expected))
        val plain = VaultMediaCatalogWire.encode(expected.identity, proposed, catalog.entries + entry)
        val envelope = try { VaultTinkKeysets.primitive(catalogKey).encrypt(plain,
            VaultCryptoWire.aad(expected.identity, VaultAadPurpose.CATALOG, revision = proposed.catalogRevision)) }
            finally { plain.fill(0) }
        proposed = proposed.copy(catalogKeysetEnvelope = VaultCiphertext(VaultTinkKeysets.wrap(catalogKey,
            VaultTinkKeysets.primitive(handle), VaultCryptoWire.aad(expected.identity, VaultAadPurpose.ROOT_CATALOG_KEYSET,
                revision = proposed.catalogRevision))), catalogEnvelope = VaultCiphertext(envelope, VaultRuntimeLimits.EMPTY_CATALOG_BYTES))
        proposed = sealJournalData(handle, expected.identity, proposed, nextJournal, context)
        requireRootCurrent(root, handle, context)
        registerMediaMutation(expected, proposed, nextJournal, context, root, handle, owned.identity, owned.source.source, true)
    }

    override fun sealMediaJournal(root: VaultRootCapability, expected: VaultStoredSnapshot, next: VaultMediaJournal,
        context: VaultOperationContext): VaultMediaMutation = serial(context) {
        val handle = ownedRoot(root, expected)
        require(next.expectedCatalogRevision == requireReadyData(expected).catalogRevision &&
            next.phase != VaultMediaPhase.COMMITTED_SOURCE_PENDING) { "media-journal-catalog" }
        val previous = readMediaJournal(handle, expected, context)
        VaultMediaJournalWire.requireSuccessor(previous, next)
        next.batch?.let { batch ->
            // Confirmation, revision refresh and each untouched-row activation authenticate the
            // original immutable identities against this current exact root/catalog snapshot.
            // This does not rebase a previously issued MediaMutation or adopt newer generations.
            if (previous?.batch == null || previous.operation != next.operation ||
                previous.expectedCatalogRevision != next.expectedCatalogRevision ||
                previous.batch.runCount != batch.runCount || next.phase == VaultMediaPhase.CHILD_CREATE_INTENT) {
                val catalog = verifyCatalog(handle, expected, context)
                requireBatchSources(catalog, next)
            }
            if (previous?.batch == null) VaultMediaJournalWire.requireCapacity(next)
        }
        if (next.cancelRequested && next.operation.kind == VaultMediaKind.MOVE_IN) {
            require(verifyCatalog(handle, expected, context).entries.none {
                it.identity == next.objectIdentity || it.moveOperation == next.operation
            }) { "media-committed-not-cancellable" }
        }
        val proposed = sealJournalData(handle, expected.identity, requireReadyData(expected), next, context)
        requireRootCurrent(root, handle, context)
        registerMediaMutation(expected, proposed, next, context, root, handle, source = next.source)
    }

    override fun validateMediaMutation(expected: VaultStoredSnapshot, mutation: VaultMediaMutation,
        context: VaultOperationContext): VaultMediaProposal = synchronized(registryLock) {
        requireOpen(); context.checkActive()
        val registered = mediaMutations[mutation] ?: throw VaultOperationException(VaultFailure.REJECTED)
        requireLineage(registered.context, context)
        requireRootCurrent(registered.root, registered.rootHandle, context)
        val actual = VaultCryptoWire.snapshotFingerprint(expected)
        try { if (!MessageDigest.isEqual(actual, registered.fingerprint)) throw VaultOperationException(VaultFailure.CONFLICT) }
        finally { actual.fill(0) }
        registered.proposal
    }

    override fun validateFinalizedMedia(proof: VaultFinalizedMediaProof, file: VaultOwnedCiphertext,
        context: VaultOperationContext): VaultMediaFinalizedEvidence = synchronized(registryLock) {
        requireOpen(); context.checkActive()
        val registered = mediaProofs[proof] ?: throw VaultOperationException(VaultFailure.REJECTED)
        requireLineage(registered.context, context)
        if (registered.file !== file || roots[registered.root]?.keyset == null || roots[registered.root]?.revoked != false) throw VaultOperationException(VaultFailure.REJECTED)
        registered.evidence
    }

    override fun validateCommittedMedia(expected: VaultStoredSnapshot, operation: VaultMediaOperation,
        source: com.easysavevideo.library.MediaReadRef, file: VaultOwnedCiphertext, proof: VaultFinalizedMediaProof,
        context: VaultOperationContext): VaultMediaEntry = synchronized(registryLock) {
        validateFinalizedMedia(proof, file, context)
        val registered = mediaProofs[proof] ?: throw VaultOperationException(VaultFailure.REJECTED)
        val entry = registered.committedEntry ?: throw VaultOperationException(VaultFailure.REJECTED)
        val actual = VaultCryptoWire.snapshotFingerprint(expected)
        try {
            if (registered.committedSnapshot == null || !MessageDigest.isEqual(actual, registered.committedSnapshot) ||
                entry.moveOperation != operation || entry.source != source || !entry.sourceCleanupPending)
                throw VaultOperationException(VaultFailure.CONFLICT)
        } finally { actual.fill(0) }
        entry
    }

    override fun openMediaRead(root: VaultRootCapability, snapshot: VaultStoredSnapshot, ref: VaultMediaReadRef,
        file: VaultOwnedCiphertext, gate: VaultMediaPublicationGate, context: VaultOperationContext): VaultMediaReadCapability = serial(context) {
        val handle = ownedRoot(root, snapshot)
        val entry = selectMedia(handle, snapshot, ref, context)
        requireFile(file, entry)
        val check = { requireRootCurrent(root, handle, context) }
        require(digestCiphertext(file, gate, context, check) == entry.ciphertext) { "media-ciphertext-mismatch" }
        createReader(root, unwrapMedia(handle, snapshot.identity, entry), snapshot.identity, entry.identity,
            entry.plaintext, entry.ciphertext, file, gate, context, check)
    }

    private fun createReader(root: VaultRootCapability, streaming: KeysetHandle, identity: VaultPersistentIdentity,
        objectIdentity: VaultMediaObjectIdentity, evidence: ExportEvidence, ciphertext: VaultCiphertextEvidence,
        file: VaultOwnedCiphertext, gate: VaultMediaPublicationGate, context: VaultOperationContext,
        check: () -> Unit): VaultControlledMediaReader {
        synchronized(registryLock) { requireOpen(); require(mediaReaders.isEmpty()) { "media-reader-busy" } }
        val raw = VaultCiphertextReadChannel(file, ciphertext.bytes, gate, context, check)
        var reader: VaultControlledMediaReader? = null
        try {
            val channel = withMediaIo(gate, context, check) { VaultTinkStreamingKeysets.primitive(streaming)
                .newSeekableDecryptingChannel(raw, VaultMediaCatalogWire.aad(identity, objectIdentity, evidence, 2)) }
            val created = VaultControlledMediaReader(
                evidence.bytes, channel, gate, context, check,
                onReleased = { synchronized(registryLock) { mediaReaders.remove(reader) } },
                observedCiphertextProgress = { raw.bytesRead },
            )
            reader = created
            synchronized(registryLock) {
                // Register before checking late rejection, so UNKNOWN close always has an owner.
                mediaReaders[created] = MediaReaderOwner(root, created)
                requireOpen(); check()
            }
            created.authenticateFinalSegment(context)
            check(); context.checkActive()
            return created
        } catch (failure: Exception) {
            // An unconfirmed close retains the registered reader; no replacement can bypass it.
            if (reader == null) raw.close() else if (reader.closeAndObserve() != ExportRelease.RELEASED)
                throw VaultOperationException(VaultFailure.RELEASE_UNKNOWN)
            throw failure
        }
    }

    private fun verifyPlaintext(root: VaultRootCapability, streaming: KeysetHandle, identity: VaultPersistentIdentity,
        objectIdentity: VaultMediaObjectIdentity, evidence: ExportEvidence, ciphertext: VaultCiphertextEvidence,
        file: VaultOwnedCiphertext, gate: VaultMediaPublicationGate, context: VaultOperationContext, check: () -> Unit) {
        val reader = createReader(root, streaming, identity, objectIdentity, evidence, ciphertext, file, gate, context, check)
        val buffer = ByteArray(VaultMediaLimits.BUFFER_BYTES)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            var offset = 0L
            while (offset < evidence.bytes) {
                val count = reader.readAt(offset, buffer, 0, minOf(buffer.size.toLong(), evidence.bytes - offset).toInt(), context)
                require(count > 0) { "media-truncated" }; digest.update(buffer, 0, count); offset += count; buffer.fill(0)
            }
            require(reader.readAt(offset, buffer, 0, 1, context) == -1 && hex(digest.digest()) == evidence.sha256) { "media-plaintext-mismatch" }
        } finally {
            buffer.fill(0)
            if (reader.closeAndObserve() != ExportRelease.RELEASED) throw VaultOperationException(VaultFailure.RELEASE_UNKNOWN)
        }
    }

    private fun digestCiphertext(file: VaultOwnedCiphertext, gate: VaultMediaPublicationGate,
        context: VaultOperationContext, check: () -> Unit): VaultCiphertextEvidence {
        val extent = withMediaIo(gate, context, check) { file.size() }
        require(extent in 1..VaultMediaLimits.MAX_CIPHERTEXT_BYTES) { "media-cipher-size" }
        val buffer = ByteArray(VaultMediaLimits.BUFFER_BYTES); val digest = MessageDigest.getInstance("SHA-256")
        try {
            var offset = 0L; var zero = 0
            while (offset < extent) {
                val requested = minOf(buffer.size.toLong(), extent - offset).toInt()
                val count = withMediaIo(gate, context, check) { file.readAt(offset, buffer, 0, requested) }
                require(count in 0..requested) { "media-cipher-truncated" }
                if (count == 0) { require(++zero <= VaultMediaLimits.MAX_ZERO_PROGRESS) { "media-zero-progress" }; continue }
                zero = 0; digest.update(buffer, 0, count); offset += count; buffer.fill(0)
            }
            zero = 0
            while (true) {
                val eof = withMediaIo(gate, context, check) { file.readAt(extent, buffer, 0, 1) }
                if (eof == -1) break
                require(eof == 0 && ++zero <= VaultMediaLimits.MAX_ZERO_PROGRESS) { "media-cipher-trailer" }
            }
            require(withMediaIo(gate, context, check) { file.size() } == extent) { "media-cipher-changed" }
            return VaultCiphertextEvidence(extent, hex(digest.digest()))
        } finally { buffer.fill(0) }
    }

    private fun selectMedia(handle: KeysetHandle, snapshot: VaultStoredSnapshot, ref: VaultMediaReadRef,
        context: VaultOperationContext): VaultMediaEntry {
        if (ref.vaultId != snapshot.identity.vaultId || ref.catalogRevision != requireReadyData(snapshot).catalogRevision)
            throw VaultOperationException(VaultFailure.CONFLICT)
        return verifyCatalog(handle, snapshot, context).entries.singleOrNull { it.identity == ref.identity }
            ?: throw VaultOperationException(VaultFailure.REJECTED)
    }
    private fun requireFile(file: VaultOwnedCiphertext, entry: VaultMediaEntry) {
        require(file.identity == entry.identity &&
            (file.operationId == entry.moveOperation.operationId || file.operationId == "read_only")) { "media-file-substitution" }
    }
    private fun unwrapMedia(root: KeysetHandle, identity: VaultPersistentIdentity, entry: VaultMediaEntry): KeysetHandle =
        VaultTinkStreamingKeysets.unwrap(entry.wrappedKeyset.copyBytes(), VaultTinkKeysets.primitive(root),
            VaultMediaCatalogWire.aad(identity, entry.identity, entry.plaintext, 1))
    private fun requirePrepared(value: VaultPreparedMediaImport, context: VaultOperationContext): PreparedMedia = synchronized(registryLock) {
        requireOpen()
        val owned = mediaPrepared[value] ?: throw VaultOperationException(VaultFailure.REJECTED)
        requireLineage(owned.context, context); requireRootCurrent(owned.root, owned.rootHandle, context)
        if (owned.handle == null) throw VaultOperationException(VaultFailure.CANCELLED)
        owned
    }
    private fun requireRootCurrent(root: VaultRootCapability, handle: KeysetHandle, context: VaultOperationContext) = synchronized(registryLock) {
        requireOpen(); context.checkActive()
        if (roots[root]?.keyset !== handle || roots[root]?.revoked != false) throw VaultOperationException(VaultFailure.CANCELLED)
    }
    private fun rootIdentity(root: VaultRootCapability): VaultPersistentIdentity = synchronized(registryLock) {
        val owned = roots[root] ?: throw VaultOperationException(VaultFailure.CANCELLED)
        if (owned.revoked) throw VaultOperationException(VaultFailure.CANCELLED)
        owned.identity
    }
    private fun requireLineage(original: VaultOperationContext, context: VaultOperationContext) {
        original.checkActive(); context.checkActive()
        if (!original.sharesOperation(context) || context.deadlineElapsedMillis > original.deadlineElapsedMillis)
            throw VaultOperationException(VaultFailure.REJECTED)
    }
    private inline fun <T> withMediaIo(gate: VaultMediaPublicationGate, context: VaultOperationContext,
        check: () -> Unit, block: () -> T): T {
        context.checkActive(); check()
        val permit = gate.admit()
        try { return block().also { context.checkActive(); check() } } finally { permit.close() }
    }
    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    /** Caller DTOs are not proofs; only verifyCatalog's authenticated result reaches this check. */
    private fun requireBatchSources(catalog: VaultAuthenticatedCatalog, journal: VaultMediaJournal) {
        VaultMediaJournalWire.requireSourcePlan(catalog, journal)
    }

    private fun readMediaJournal(root: KeysetHandle, snapshot: VaultStoredSnapshot,
        context: VaultOperationContext): VaultMediaJournal? {
        val data = requireData(snapshot)
        val envelope = data.mediaJournalEnvelope ?: return null
        require(data.mediaJournalRevision in 1 until Long.MAX_VALUE && envelope.size <= VaultMediaJournalWire.MAX_ENVELOPE_BYTES)
        val input = DataInputStream(ByteArrayInputStream(envelope.copyBytes()))
        require(input.readInt() == 0x45534a45 && input.readInt() == 1) { "media-journal-envelope" }
        val header = with(VaultMediaWireIO) { input.blob(2048) }
        val payload = with(VaultMediaWireIO) { input.blob(VaultMediaJournalWire.MAX_ENVELOPE_BYTES) }
        require(input.available() == 0) { "media-journal-envelope-trailer" }
        val primitive = VaultTinkKeysets.primitive(root)
        val binding = primitive.decrypt(header, VaultMediaJournalWire.aad(snapshot.identity, data.mediaJournalRevision, 1))
        try {
            val decoded = VaultMediaJournalWire.decodeBinding(binding)
            val plain = primitive.decrypt(payload, VaultMediaJournalWire.aad(snapshot.identity, data.mediaJournalRevision, 2, binding))
            try {
                val journal = VaultMediaJournalWire.decode(plain)
                val actualBinding = VaultMediaJournalWire.binding(journal)
                try { require(MessageDigest.isEqual(binding, actualBinding)) { "media-journal-binding" } }
                finally { actualBinding.fill(0) }
                require(decoded.expectedCatalogRevision <= data.catalogRevision && journal.expectedCatalogRevision == decoded.expectedCatalogRevision) { "media-journal-future" }
                context.checkActive(); return journal
            } finally { plain.fill(0) }
        } finally { binding.fill(0) }
    }
    private fun sealJournalData(root: KeysetHandle, identity: VaultPersistentIdentity, data: VaultStagedData,
        journal: VaultMediaJournal, context: VaultOperationContext): VaultStagedData {
        require(data.mediaJournalRevision in 0 until Long.MAX_VALUE - 1)
        val revision = data.mediaJournalRevision + 1
        val binding = VaultMediaJournalWire.binding(journal); val plain = VaultMediaJournalWire.encode(journal)
        try {
            val primitive = VaultTinkKeysets.primitive(root)
            val header = primitive.encrypt(binding, VaultMediaJournalWire.aad(identity, revision, 1))
            val payload = primitive.encrypt(plain, VaultMediaJournalWire.aad(identity, revision, 2, binding))
            val envelope = with(VaultMediaWireIO) { encode(VaultMediaJournalWire.MAX_ENVELOPE_BYTES) {
                writeInt(0x45534a45); writeInt(1); blob(header, 2048); blob(payload, VaultMediaJournalWire.MAX_ENVELOPE_BYTES)
            } }
            context.checkActive()
            return data.copy(mediaJournalEnvelope = VaultCiphertext(envelope), mediaJournalRevision = revision)
        } finally { binding.fill(0); plain.fill(0) }
    }
    private fun registerMediaMutation(expected: VaultStoredSnapshot, data: VaultStagedData, journal: VaultMediaJournal,
        context: VaultOperationContext, root: VaultRootCapability, rootHandle: KeysetHandle,
        identity: VaultMediaObjectIdentity? = null,
        source: com.easysavevideo.library.MediaReadRef? = null, pin: Boolean = false): VaultMediaMutation {
        require(expected.storeRevision in 1 until Long.MAX_VALUE - 1)
        val proposed = expected.copy(storeRevision = expected.storeRevision + 1, data = data)
        val fingerprint = VaultCryptoWire.snapshotFingerprint(expected)
        return synchronized(registryLock) {
            try {
                requireRootCurrent(root, rootHandle, context)
                MediaMutation(fingerprint, VaultMediaProposal(journal.operation, journal.phase, proposed, journal, identity, source, pin),
                    context, root, rootHandle)
                    .also { mediaMutations[it] = it }
            } catch (failure: Exception) { fingerprint.fill(0); throw failure }
        }
    }

    override fun prepareRecoveryEnrollment(root: VaultRootCapability, snapshot: VaultStoredSnapshot,
        context: VaultOperationContext): VaultRecoveryEnrollment = serial(context) {
        val handle = ownedRoot(root, snapshot)
        val data = requireReadyData(snapshot)
        if (data.recoveryState == VaultRecoveryState.ACTIVE || data.pendingPassword != null)
            throw VaultOperationException(VaultFailure.REJECTED)
        authenticateLedger(snapshot, context)
        verifyCatalog(handle, snapshot, context)
        val revision = nextCatalogRevision(snapshot)
        val generated = VaultRecoverySlot.generateForProtectedDisplay(context)
        var holder: VaultRecoveryInput? = null
        var mutation: VaultCredentialMutation? = null
        try {
            val recovery = VaultSlotRecord(VaultCryptoWire.RECOVERY_SLOT, revision, VaultSlotKind.RECOVERY,
                VaultRecoverySlot.wrap(handle, snapshot.identity, VaultCryptoWire.RECOVERY_SLOT, revision, generated, context), true)
            val proposed = resealCatalog(handle, snapshot, data.copy(slots = (data.slots.filter { it.kind != VaultSlotKind.RECOVERY } + recovery).sortedBy { it.kind.ordinal },
                catalogRevision = revision, recoveryState = VaultRecoveryState.PENDING), context)
            // Revocation may race with work but never waits on entropy, encryption or KDF.
            mutation = synchronized(registryLock) {
                requireOpen(); context.checkActive()
                if (roots[root]?.keyset !== handle || roots[root]?.revoked != false) throw VaultOperationException(VaultFailure.CANCELLED)
                registerMutation(snapshot, proposed, VaultCredentialMutationKind.STAGE_RECOVERY, null, context)
            }
            holder = VaultRecoveryInput(generated)
            VaultRecoveryEnrollment(mutation, holder)
        } catch (failure: Exception) {
            holder?.close(); mutation?.close(); throw failure
        } finally { generated.fill('\u0000') }
    }

    override fun verifyPendingRecovery(snapshot: VaultStoredSnapshot, input: VaultRecoveryInput,
        context: VaultOperationContext): Unit = serial(context) {
        // The generated holder is tested only against actual durable ciphertext. This check
        // deliberately issues no activation proof and retains neither root nor display code.
        unwrapRecovery(snapshot, input, VaultRecoveryState.PENDING, context)
        Unit
    }

    override fun prepareRecoveryActivation(snapshot: VaultStoredSnapshot, input: VaultRecoveryInput,
        context: VaultOperationContext): VaultCredentialMutation = serial(context) {
        val handle = unwrapRecovery(snapshot, input, VaultRecoveryState.PENDING, context)
        val data = requireReadyData(snapshot)
        val proposed = resealCatalog(handle, snapshot, data.copy(catalogRevision = nextCatalogRevision(snapshot),
            recoveryState = VaultRecoveryState.ACTIVE), context)
        registerMutation(snapshot, proposed, VaultCredentialMutationKind.ACTIVATE_RECOVERY, null, context)
    }

    override fun preparePasswordReset(snapshot: VaultStoredSnapshot, input: VaultRecoveryInput,
        password: VaultCredentialInput, attempt: VaultAttemptIdentity,
        context: VaultOperationContext): VaultCredentialMutation = serial(context) {
        if (password.kind != VaultCredentialKind.PASSWORD) throw VaultOperationException(VaultFailure.REJECTED)
        validatePasswordInput(password) // Independent password policy before any new wrapping material.
        val data = requireReadyData(snapshot)
        requireReservedAttempt(data, attempt)
        val handle = unwrapRecovery(snapshot, input, VaultRecoveryState.ACTIVE, context)
        val revision = nextCatalogRevision(snapshot)
        val replacement = wrapPassword(handle, snapshot.identity, password, revision, context)
        val pending = VaultPendingPassword(replacement, attempt, data.retryLedger)
        val proposed = resealCatalog(handle, snapshot, data.copy(catalogRevision = revision, pendingPassword = pending), context)
        registerMutation(snapshot, proposed, VaultCredentialMutationKind.STAGE_PASSWORD_RESET, attempt, context)
    }

    override fun verifyPendingPasswordReset(snapshot: VaultStoredSnapshot, password: VaultCredentialInput,
        attempt: VaultAttemptIdentity, context: VaultOperationContext): VaultCredentialMutation = serial(context) {
        if (password.kind != VaultCredentialKind.PASSWORD) throw VaultOperationException(VaultFailure.REJECTED)
        val data = requireReadyData(snapshot)
        requireReservedAttempt(data, attempt)
        val pending = data.pendingPassword ?: throw VaultOperationException(VaultFailure.REJECTED)
        if (data.recoveryState != VaultRecoveryState.ACTIVE || pending.attempt != attempt ||
            pending.reservation != data.retryLedger) throw VaultOperationException(VaultFailure.CONFLICT)
        // Uses the actual persisted pending slot. Ordinary unlock never selects this slot.
        val handle = unwrapPasswordSlot(snapshot, pending.slot, password, context)
        verifyCatalog(handle, snapshot, context)
        val proposed = resealCatalog(handle, snapshot, data.copy(slots = (data.slots.filter { it.kind != VaultSlotKind.PASSWORD && it.kind != VaultSlotKind.PIN && it.kind != VaultSlotKind.RECOVERY } + pending.slot).sortedBy { it.kind.ordinal },
            catalogRevision = nextCatalogRevision(snapshot), recoveryState = VaultRecoveryState.NONE,
            pendingPassword = null), context)
        // Keep the original ledger/envelope: store authenticates RESET and freezes the final
        // whole record once. Its uncertainty reconciliation must reuse exactly those bytes.
        registerMutation(snapshot, proposed, VaultCredentialMutationKind.ACTIVATE_PASSWORD_RESET, attempt, context)
    }

    override fun validateCredentialMutation(snapshot: VaultStoredSnapshot, mutation: VaultCredentialMutation,
        context: VaultOperationContext): VaultCredentialMutationProposal = synchronized(registryLock) {
        requireOpen(); context.checkActive()
        val registered = mutations[mutation] ?: throw VaultOperationException(VaultFailure.REJECTED)
        registered.operation.checkActive()
        if (!registered.operation.sharesOperation(context) ||
            context.deadlineElapsedMillis > registered.operation.deadlineElapsedMillis)
            throw VaultOperationException(VaultFailure.REJECTED)
        val actual = VaultCryptoWire.snapshotFingerprint(snapshot)
        try {
            if (snapshot.phase != VaultStorePhase.READY || !MessageDigest.isEqual(registered.fingerprint, actual))
                throw VaultOperationException(VaultFailure.CONFLICT)
        } finally { actual.fill(0) }
        registered.proposal
    }

    override fun prepareRecoveryRepair(
        snapshot: VaultStoredSnapshot,
        reason: VaultFailureReason,
        recoveryCode: VaultRecoveryInput,
        newPassword: VaultCredentialInput,
        lastKnownTrustedLedger: VaultRetryLedger?,
        openMediaFile: ((VaultMediaObjectIdentity) -> VaultOwnedCiphertext)?,
        gate: VaultMediaPublicationGate,
        context: VaultOperationContext,
    ): VaultRepairMutation = serial(context) {
        if (reason !in setOf(VaultFailureReason.DEVICE_KEY_UNAVAILABLE, VaultFailureReason.RETRY_LEDGER_UNAVAILABLE_OR_CORRUPT)) {
            throw VaultOperationException(VaultFailure.REJECTED)
        }
        validatePasswordInput(newPassword)
        val data = requireReadyData(snapshot)
        if (data.recoveryState != VaultRecoveryState.ACTIVE) throw VaultOperationException(VaultFailure.REJECTED)
        val recoverySlot = data.slots.single { it.kind == VaultSlotKind.RECOVERY }

        if (reason == VaultFailureReason.RETRY_LEDGER_UNAVAILABLE_OR_CORRUPT) {
            deviceKeyExists?.let { exists ->
                if (!ledgerCheck { exists(snapshot.identity.deviceKeyAlias) }) {
                    throw VaultOperationException(VaultFailure.DEVICE_KEY_UNAVAILABLE)
                }
            }
            val device = ledgerCheck { deviceAead(snapshot.identity.deviceKeyAlias, false) }
            val marker = authenticatedRecord(
                device,
                data.installationMarker,
                VaultCryptoWire.aad(snapshot.identity, VaultAadPurpose.INSTALLATION_MARKER),
                VaultFailure.INSTALLATION_MISMATCH_OR_CORRUPT,
            )
            try {
                if (!MessageDigest.isEqual(marker, VaultCryptoWire.marker(snapshot.identity))) {
                    throw VaultOperationException(VaultFailure.INSTALLATION_MISMATCH_OR_CORRUPT)
                }
            } finally {
                marker.fill(0)
            }
        } else {
            val keyMissing = deviceKeyExists?.let { exists -> !ledgerCheck { exists(snapshot.identity.deviceKeyAlias) } } ?: false
            val confirmedUnavailable = keyMissing || try {
                val oldDevice = deviceAead(snapshot.identity.deviceKeyAlias, false)
                val marker = authenticatedRecord(
                    oldDevice,
                    data.installationMarker,
                    VaultCryptoWire.aad(snapshot.identity, VaultAadPurpose.INSTALLATION_MARKER),
                    VaultFailure.INSTALLATION_MISMATCH_OR_CORRUPT,
                )
                marker.fill(0)
                false
            } catch (failure: VaultOperationException) {
                if (failure.category == VaultFailure.DEVICE_KEY_UNAVAILABLE) true else throw failure
            } catch (_: android.security.keystore.KeyPermanentlyInvalidatedException) {
                true
            }
            if (!confirmedUnavailable) throw VaultOperationException(VaultFailure.CONFLICT)
        }

        val chars = recoveryCode.copyCharacters()
        val root = try {
            try {
                VaultCryptoProfile.decodeRecovery(chars).fill(0)
            } catch (_: IllegalArgumentException) {
                throw VaultOperationException(VaultFailure.REJECTED)
            }
            try {
                VaultRecoverySlot.unwrapPersisted(
                    snapshot.identity,
                    recoverySlot.slotId,
                    recoverySlot.generation,
                    recoverySlot.envelope,
                    chars,
                    context,
                )
            } catch (_: GeneralSecurityException) {
                throw VaultOperationException(VaultFailure.REJECTED)
            }
        } finally {
            chars.fill('\u0000')
        }
        val existingCatalog = verifyCatalog(root, snapshot, context)
        context.checkActive()

        val nextRevision = nextCatalogRevision(snapshot)
        val newPasswordRequiredHw = newPassword.kind == VaultCredentialKind.PIN
        val nextIdentity: VaultPersistentIdentity
        val nextMarker: VaultCiphertext
        val repairDevice: Aead
        val retiredAlias: String?
        if (reason == VaultFailureReason.DEVICE_KEY_UNAVAILABLE) {
            val opId = UUID.randomUUID().toString()
            nextIdentity = snapshot.identity.copy(
                initializationOperationId = opId,
                deviceKeyAlias = "${VaultCryptoWire.ALIAS_PREFIX}$opId.device",
                biometricKeyAlias = "${VaultCryptoWire.ALIAS_PREFIX}$opId.biometric",
            )
            createDeviceKey(nextIdentity.deviceKeyAlias, newPasswordRequiredHw)
            context.checkActive()
            repairDevice = deviceAead(nextIdentity.deviceKeyAlias, newPasswordRequiredHw)
            nextMarker = VaultCiphertext(
                repairDevice.encrypt(
                    VaultCryptoWire.marker(nextIdentity),
                    VaultCryptoWire.aad(nextIdentity, VaultAadPurpose.INSTALLATION_MARKER),
                )
            )
            retiredAlias = snapshot.identity.deviceKeyAlias
        } else {
            nextIdentity = snapshot.identity
            repairDevice = deviceAead(nextIdentity.deviceKeyAlias, newPasswordRequiredHw)
            nextMarker = data.installationMarker
            retiredAlias = null
        }

        val nextLedger = VaultRepairLedgerPolicy.conservativeNext(
            observed = data.retryLedger,
            lastKnownTrusted = lastKnownTrustedLedger,
            policy = VaultRuntimeLimits.retryPolicy(),
        )
        val ledgerPlain = VaultCryptoWire.ledger(nextLedger)
        val nextLedgerEnvelope = try {
            VaultCiphertext(
                repairDevice.encrypt(
                    ledgerPlain,
                    VaultCryptoWire.aad(nextIdentity, VaultAadPurpose.RETRY_LEDGER, revision = nextLedger.ledgerRevision),
                )
            )
        } finally {
            ledgerPlain.fill(0)
        }
        val newPasswordSlot = wrapPassword(root, nextIdentity, newPassword, nextRevision, context)
        val nextBiometricState = if (reason == VaultFailureReason.DEVICE_KEY_UNAVAILABLE) {
            VaultBiometricState.NONE
        } else {
            data.biometricState
        }
        val nextSlots = if (reason == VaultFailureReason.DEVICE_KEY_UNAVAILABLE) {
            listOf(newPasswordSlot)
        } else {
            (data.slots.filter { it.kind == VaultSlotKind.BIOMETRIC } + newPasswordSlot).sortedBy { it.kind.ordinal }
        }
        val seedData = data.copy(
            slots = nextSlots,
            catalogRevision = nextRevision,
            installationMarker = nextMarker,
            retryLedger = nextLedger,
            retryLedgerEnvelope = nextLedgerEnvelope,
            recoveryState = VaultRecoveryState.NONE,
            pendingPassword = null,
            biometricState = nextBiometricState,
        )
        val proposedData = resealCatalogForIdentity(
            root = root,
            beforeIdentity = snapshot.identity,
            beforeData = data,
            nextIdentity = nextIdentity,
            nextData = seedData,
            entries = existingCatalog.entries,
            context = context,
        )
        val proposedSnapshot = VaultStoredSnapshot(
            identity = nextIdentity,
            phase = VaultStorePhase.READY,
            storeRevision = snapshot.storeRevision + 1L,
            data = proposedData,
        )

        // Mandatory pre-commit VERIFY phase (design §1.1, §2.1(f)): ledger + marker + new password + catalog + media final segment.
        val verifiedLedger = authenticateLedger(proposedSnapshot, context)
        if (verifiedLedger != nextLedger) throw VaultOperationException(VaultFailure.CORRUPT)
        val verifiedRoot = unwrapPassword(proposedSnapshot, newPassword, context)
        val verifiedCatalog = verifyCatalog(verifiedRoot, proposedSnapshot, context)
        if (verifiedCatalog.entries != existingCatalog.entries) throw VaultOperationException(VaultFailure.CORRUPT)
        verifiedCatalog.entries.lastOrNull()?.let { entry ->
            val opener = openMediaFile ?: throw VaultOperationException(VaultFailure.UNAVAILABLE)
            verifyRepairedMediaEntry(verifiedRoot, proposedSnapshot, entry, opener, gate, context)
        }

        val beforeFingerprint = VaultCryptoWire.snapshotFingerprint(snapshot)
        val proposalDigest = VaultCryptoWire.snapshotFingerprint(proposedSnapshot)
        val opId = try {
            "repair_${reason.ordinal}_" + proposalDigest.joinToString("") { "%02x".format(it.toInt() and 255) }
        } finally {
            proposalDigest.fill(0)
        }
        synchronized(registryLock) {
            try {
                requireOpen(); context.checkActive()
                RepairMutation(
                    beforeFingerprint,
                    VaultRepairProposal(reason, snapshot, proposedSnapshot, opId, retiredAlias),
                    context,
                ).also { repairMutations[it] = it }
            } catch (failure: Exception) {
                beforeFingerprint.fill(0)
                throw failure
            }
        }
    }

    override fun validateRepairMutation(expected: VaultStoredSnapshot, mutation: VaultRepairMutation,
        context: VaultOperationContext): VaultRepairProposal = synchronized(registryLock) {
        requireOpen(); context.checkActive()
        val registered = repairMutations[mutation] ?: throw VaultOperationException(VaultFailure.REJECTED)
        requireLineage(registered.operation, context)
        val actual = VaultCryptoWire.snapshotFingerprint(expected)
        try {
            if (expected.phase != VaultStorePhase.READY || !MessageDigest.isEqual(registered.fingerprint, actual)) {
                throw VaultOperationException(VaultFailure.CONFLICT)
            }
        } finally {
            actual.fill(0)
        }
        registered.proposal
    }

    override fun retireRepairedDeviceAlias(committed: VaultStoredSnapshot, mutation: VaultRepairMutation,
        context: VaultOperationContext): VaultBiometricAliasRetirementResult = serial(context) {
        val (targetAlias, registered) = synchronized(registryLock) {
            requireOpen(); context.checkActive()
            val reg = repairMutations[mutation] ?: throw VaultOperationException(VaultFailure.REJECTED)
            requireLineage(reg.operation, context)
            val actual = VaultCryptoWire.snapshotFingerprint(committed)
            val expected = VaultCryptoWire.snapshotFingerprint(reg.proposal.proposed)
            try {
                if (!MessageDigest.isEqual(actual, expected)) throw VaultOperationException(VaultFailure.CONFLICT)
            } finally {
                actual.fill(0); expected.fill(0)
            }
            val alias = reg.proposal.retiredDeviceKeyAlias
            if (alias == null || reg.aliasRetired) {
                return@serial VaultBiometricAliasRetirementResult.ABSENT
            }
            alias to reg
        }
        val permission = synchronized(registryLock) {
            requireOpen(); context.checkActive()
            RepairAliasRetirement(targetAlias).also { repairRetirements[it] = it }
        }
        val result = deleteDeviceKey(permission) { token ->
            synchronized(registryLock) {
                val owned = repairRetirements[token] ?: throw VaultOperationException(VaultFailure.REJECTED)
                if (owned.consumed) throw VaultOperationException(VaultFailure.REJECTED)
                owned.consumed = true
                owned.alias
            }
        }
        permission.close()
        when (result) {
            AndroidVaultKeystore.AliasRetirementResult.ABSENT -> {
                synchronized(registryLock) { registered.aliasRetired = true }
                VaultBiometricAliasRetirementResult.ABSENT
            }
            AndroidVaultKeystore.AliasRetirementResult.UNKNOWN -> VaultBiometricAliasRetirementResult.UNKNOWN
        }
    }

    override fun retireIncompleteInitializationAliases(identity: VaultPersistentIdentity?,
        context: VaultOperationContext): VaultBiometricAliasRetirementResult = serial(context) {
        when (deleteIncompleteAliases(identity)) {
            AndroidVaultKeystore.AliasRetirementResult.ABSENT -> VaultBiometricAliasRetirementResult.ABSENT
            AndroidVaultKeystore.AliasRetirementResult.UNKNOWN -> VaultBiometricAliasRetirementResult.UNKNOWN
        }
    }

    private fun resealCatalogForIdentity(
        root: KeysetHandle,
        beforeIdentity: VaultPersistentIdentity,
        beforeData: VaultStagedData,
        nextIdentity: VaultPersistentIdentity,
        nextData: VaultStagedData,
        entries: List<VaultMediaEntry>,
        context: VaultOperationContext,
    ): VaultStagedData {
        val catalog = VaultTinkKeysets.unwrap(
            beforeData.catalogKeysetEnvelope.copyBytes(),
            VaultTinkKeysets.primitive(root),
            VaultCryptoWire.aad(beforeIdentity, VaultAadPurpose.ROOT_CATALOG_KEYSET, revision = beforeData.catalogRevision),
        )
        context.checkActive()
        val keysetEnvelope = VaultTinkKeysets.wrap(
            catalog,
            VaultTinkKeysets.primitive(root),
            VaultCryptoWire.aad(nextIdentity, VaultAadPurpose.ROOT_CATALOG_KEYSET, revision = nextData.catalogRevision),
        )
        val plain = if (entries.isNotEmpty() || nextData.biometricState != VaultBiometricState.NONE) {
            VaultMediaCatalogWire.encode(nextIdentity, nextData, entries)
        } else {
            VaultCryptoWire.emptyCatalog(nextIdentity, nextData)
        }
        val catalogEnvelope = try {
            VaultTinkKeysets.primitive(catalog).encrypt(
                plain,
                VaultCryptoWire.aad(nextIdentity, VaultAadPurpose.CATALOG, revision = nextData.catalogRevision),
            )
        } finally {
            plain.fill(0)
        }
        context.checkActive()
        return nextData.copy(
            catalogKeysetEnvelope = VaultCiphertext(keysetEnvelope),
            catalogEnvelope = VaultCiphertext(catalogEnvelope, VaultRuntimeLimits.EMPTY_CATALOG_BYTES),
        )
    }

    private fun verifyRepairedMediaEntry(
        rootKey: KeysetHandle,
        snapshot: VaultStoredSnapshot,
        entry: VaultMediaEntry,
        openMediaFile: (VaultMediaObjectIdentity) -> VaultOwnedCiphertext,
        gate: VaultMediaPublicationGate,
        context: VaultOperationContext,
    ) {
        val binding = VaultCryptoWire.catalogFingerprint(snapshot)
        val attempt = VaultAttemptIdentity(1L, 1L, 0L)
        val tempCap = synchronized(registryLock) {
            try {
                requireOpen(); context.checkActive()
                Root(rootKey, snapshot.identity, attempt, binding, context).also { roots[it] = it }
            } catch (failure: Exception) {
                binding.fill(0)
                throw failure
            }
        }
        val check = { requireRootCurrent(tempCap, rootKey, context) }
        try {
            val file = openMediaFile(entry.identity)
            try {
                requireFile(file, entry)
                if (digestCiphertext(file, gate, context, check) != entry.ciphertext) {
                    throw VaultOperationException(VaultFailure.CORRUPT)
                }
                val streaming = unwrapMedia(rootKey, snapshot.identity, entry)
                val reader = createReader(
                    tempCap, streaming, snapshot.identity, entry.identity,
                    entry.plaintext, entry.ciphertext, file, gate, context, check,
                )
                val probe = ByteArray(1)
                try {
                    val lastCount = reader.readAt(entry.plaintext.bytes - 1L, probe, 0, 1, context)
                    val eof = reader.readAt(entry.plaintext.bytes, probe, 0, 1, context)
                    if (lastCount != 1 || eof != -1) throw VaultOperationException(VaultFailure.CORRUPT)
                } finally {
                    probe.fill(0)
                    if (reader.closeAndObserve() != ExportRelease.RELEASED) {
                        throw VaultOperationException(VaultFailure.RELEASE_UNKNOWN)
                    }
                }
            } finally {
                if (file.closeAndObserve() != ExportRelease.RELEASED) {
                    throw VaultOperationException(VaultFailure.RELEASE_UNKNOWN)
                }
            }
        } finally {
            tempCap.close()
        }
    }

    private fun registerMutation(snapshot: VaultStoredSnapshot, proposal: VaultStagedData,
        kind: VaultCredentialMutationKind, attempt: VaultAttemptIdentity?, context: VaultOperationContext): VaultCredentialMutation {
        val fingerprint = VaultCryptoWire.snapshotFingerprint(snapshot)
        // An operation ID identifies immutable ciphertext only. It is not an authorization token.
        val proposedSnapshot = snapshot.copy(storeRevision = snapshot.storeRevision + 1, data = proposal)
        val proposalDigest = VaultCryptoWire.snapshotFingerprint(proposedSnapshot)
        val operationId = try { "credential_${kind.ordinal}_" + proposalDigest.joinToString("") { "%02x".format(it.toInt() and 255) } }
            finally { proposalDigest.fill(0) }
        return synchronized(registryLock) {
            try {
                requireOpen(); context.checkActive()
                Mutation(fingerprint, VaultCredentialMutationProposal(kind, proposal, attempt, operationId), context)
                    .also { mutations[it] = it }
            } catch (failure: Exception) { fingerprint.fill(0); throw failure }
        }
    }

    private fun ownedRoot(root: VaultRootCapability, snapshot: VaultStoredSnapshot): KeysetHandle = synchronized(registryLock) {
        requireOpen()
        val owned = roots[root] ?: throw VaultOperationException(VaultFailure.REJECTED)
        val binding = VaultCryptoWire.catalogFingerprint(snapshot)
        try {
            if (owned.revoked || snapshot.phase != VaultStorePhase.READY || owned.identity != snapshot.identity ||
                !MessageDigest.isEqual(owned.catalogBinding, binding)) throw VaultOperationException(VaultFailure.CONFLICT)
            owned.keyset ?: throw VaultOperationException(VaultFailure.REJECTED)
        } finally { binding.fill(0) }
    }

    private fun requireReadyData(snapshot: VaultStoredSnapshot): VaultStagedData {
        if (snapshot.phase != VaultStorePhase.READY) throw VaultOperationException(VaultFailure.REJECTED)
        return requireData(snapshot)
    }
    private fun requireReservedAttempt(data: VaultStagedData, attempt: VaultAttemptIdentity) {
        VaultCryptoWire.requireAttempt(attempt)
        if (data.retryLedger.reservedAttemptCount <= 0 || data.retryLedger.outstandingReservationId == null)
            throw VaultOperationException(VaultFailure.REJECTED)
    }
    private fun nextCatalogRevision(snapshot: VaultStoredSnapshot): Long {
        val revision = requireReadyData(snapshot).catalogRevision
        if (revision >= Long.MAX_VALUE - 1 || snapshot.storeRevision >= Long.MAX_VALUE - 1)
            throw VaultOperationException(VaultFailure.REJECTED)
        return revision + 1
    }

    private fun unwrapRecovery(snapshot: VaultStoredSnapshot, input: VaultRecoveryInput,
        state: VaultRecoveryState, context: VaultOperationContext): KeysetHandle {
        val data = requireReadyData(snapshot)
        if (data.recoveryState != state) throw VaultOperationException(VaultFailure.REJECTED)
        val slot = data.slots.single { it.kind == VaultSlotKind.RECOVERY }
        authenticateLedger(snapshot, context) // Recovery does not bypass unhealthy ledger/marker checks.
        val chars = input.copyCharacters()
        try {
            // Invalid re-entry is a rejected credential, not a reason to discard a healthy Vault.
            try { VaultCryptoProfile.decodeRecovery(chars).fill(0) }
            catch (_: IllegalArgumentException) { throw VaultOperationException(VaultFailure.REJECTED) }
            val root = try { VaultRecoverySlot.unwrapPersisted(snapshot.identity, slot.slotId, slot.generation,
                slot.envelope, chars, context) }
                catch (_: GeneralSecurityException) { throw VaultOperationException(VaultFailure.REJECTED) }
            verifyCatalog(root, snapshot, context)
            return root // Restricted local keyset only; no Root capability/registry insertion.
        } finally { chars.fill('\u0000') }
    }

    private fun wrapPassword(root: KeysetHandle, identity: VaultPersistentIdentity, input: VaultCredentialInput,
        generation: Long, context: VaultOperationContext): VaultSlotRecord {
        context.checkActive()
        val salt = ByteArray(VaultCryptoProfile.SALT_BYTES).also { SecureRandom().nextBytes(it) }
        try {
            val kind = slotKind(input.kind)
            val device = deviceAead(identity.deviceKeyAlias, kind == VaultSlotKind.PIN)
            return passwordAead(input, salt, context).use { password ->
                val encrypted = VaultTinkKeysets.wrap(root,
                    nestedPassword(password, device, passwordAad(identity, kind, salt, VaultAadPurpose.DEVICE_PASSWORD_OUTER, generation)),
                    passwordAad(identity, kind, salt, generation = generation))
                VaultSlotRecord(VaultCryptoWire.PASSWORD_SLOT, generation, kind,
                    VaultCiphertext(VaultCryptoWire.passwordEnvelope(salt, encrypted)), true).also { context.checkActive() }
            }
        } finally { salt.fill(0) }
    }

    private fun resealCatalog(root: KeysetHandle, snapshot: VaultStoredSnapshot, proposed: VaultStagedData,
        context: VaultOperationContext): VaultStagedData {
        val before = requireReadyData(snapshot)
        require(proposed.catalogRevision == before.catalogRevision + 1)
        val catalog = VaultTinkKeysets.unwrap(before.catalogKeysetEnvelope.copyBytes(), VaultTinkKeysets.primitive(root),
            VaultCryptoWire.aad(snapshot.identity, VaultAadPurpose.ROOT_CATALOG_KEYSET, revision = before.catalogRevision))
        context.checkActive()
        val keysetEnvelope = VaultTinkKeysets.wrap(catalog, VaultTinkKeysets.primitive(root),
            VaultCryptoWire.aad(snapshot.identity, VaultAadPurpose.ROOT_CATALOG_KEYSET, revision = proposed.catalogRevision))
        val authenticatedBefore = VaultTinkKeysets.primitive(catalog).decrypt(before.catalogEnvelope.copyBytes(),
            VaultCryptoWire.aad(snapshot.identity, VaultAadPurpose.CATALOG, revision = before.catalogRevision))
        val plain = try { VaultMediaCatalogWire.resealPlaintext(snapshot.identity, before, proposed, authenticatedBefore) }
            finally { authenticatedBefore.fill(0) }
        val catalogEnvelope = try { VaultTinkKeysets.primitive(catalog).encrypt(plain,
            VaultCryptoWire.aad(snapshot.identity, VaultAadPurpose.CATALOG, revision = proposed.catalogRevision)) }
            finally { plain.fill(0) }
        context.checkActive()
        return proposed.copy(catalogKeysetEnvelope = VaultCiphertext(keysetEnvelope),
            catalogEnvelope = VaultCiphertext(catalogEnvelope, VaultRuntimeLimits.EMPTY_CATALOG_BYTES))
    }

    private fun unwrapPassword(snapshot: VaultStoredSnapshot, input: VaultCredentialInput,
        context: VaultOperationContext): KeysetHandle {
        return unwrapPasswordSlot(snapshot, passwordSlot(requireData(snapshot)), input, context)
    }
    private fun unwrapPasswordSlot(snapshot: VaultStoredSnapshot, slot: VaultSlotRecord,
        input: VaultCredentialInput, context: VaultOperationContext): KeysetHandle {
        if (slot.kind != slotKind(input.kind)) throw VaultOperationException(VaultFailure.REJECTED)
        val parsed = VaultCryptoWire.parsePasswordEnvelope(slot.envelope.copyBytes())
        VaultTinkKeysets.requireCanonicalEncrypted(parsed.encryptedKeyset)
        // A bad/missing ledger forbids KDF and password authentication even when ciphertext remains.
        authenticateLedger(snapshot, context)
        val device = deviceAead(snapshot.identity.deviceKeyAlias, slot.kind == VaultSlotKind.PIN)
        return passwordAead(input, parsed.salt, context).use { password ->
            try {
                val root = VaultTinkKeysets.unwrap(parsed.encryptedKeyset,
                    nestedPassword(password, device, passwordAad(snapshot.identity, slot.kind, parsed.salt, VaultAadPurpose.DEVICE_PASSWORD_OUTER, slot.generation)),
                    passwordAad(snapshot.identity, slot.kind, parsed.salt, generation = slot.generation))
                context.checkActive()
                root
            } catch (_: GeneralSecurityException) { throw VaultOperationException(VaultFailure.REJECTED) }
        }
    }

    private fun verifyCatalog(root: KeysetHandle, snapshot: VaultStoredSnapshot,
        context: VaultOperationContext): VaultAuthenticatedCatalog {
        val data = requireData(snapshot)
        val catalog = VaultTinkKeysets.unwrap(data.catalogKeysetEnvelope.copyBytes(), VaultTinkKeysets.primitive(root),
            VaultCryptoWire.aad(snapshot.identity, VaultAadPurpose.ROOT_CATALOG_KEYSET, revision = data.catalogRevision))
        val plain = VaultTinkKeysets.primitive(catalog).decrypt(data.catalogEnvelope.copyBytes(),
            VaultCryptoWire.aad(snapshot.identity, VaultAadPurpose.CATALOG, revision = data.catalogRevision))
        try {
            val result = VaultMediaCatalogWire.decode(snapshot.identity, data, plain)
            context.checkActive()
            return result
        } finally { plain.fill(0) }
    }
    private fun requireData(snapshot: VaultStoredSnapshot): VaultStagedData {
        VaultCryptoWire.requireIdentity(snapshot.identity)
        require(snapshot.storeRevision in 1 until Long.MAX_VALUE && snapshot.phase != VaultStorePhase.INITIALIZING) { "snapshot-phase" }
        return requireNotNull(snapshot.data) { "missing-staged-data" }.also {
            VaultCryptoWire.requireCredentialShape(it); VaultCryptoWire.requireLedger(it.retryLedger)
        }
    }
    private fun passwordSlot(data: VaultStagedData): VaultSlotRecord {
        VaultCryptoWire.requireCredentialShape(data)
        return data.slots.single { it.kind == VaultSlotKind.PIN || it.kind == VaultSlotKind.PASSWORD }
    }
    private fun passwordAead(input: VaultCredentialInput, salt: ByteArray, context: VaultOperationContext): VaultJcaAead {
        val bounded = context.bounded(VaultRuntimeLimits.KDF_MILLIS)
        val chars = input.copyCharacters()
        var derived: ByteArray? = null
        try {
            bounded.checkActive()
            derived = VaultCryptoProfile.deriveWrappingKey(chars, profileKind(input.kind), salt)
            bounded.checkActive()
            return VaultJcaAead.fromOwnedBytes(derived)
        } finally { chars.fill('\u0000'); derived?.fill(0) }
    }
    private fun profileKind(kind: VaultCredentialKind) = if (kind == VaultCredentialKind.PIN)
        VaultCryptoProfile.CredentialKind.PIN else VaultCryptoProfile.CredentialKind.PASSWORD
    private fun slotKind(kind: VaultCredentialKind) = if (kind == VaultCredentialKind.PIN) VaultSlotKind.PIN else VaultSlotKind.PASSWORD
    private fun passwordAad(identity: VaultPersistentIdentity, kind: VaultSlotKind, salt: ByteArray,
        purpose: VaultAadPurpose = VaultAadPurpose.PASSWORD_ROOT, generation: Long = 1) =
        VaultCryptoWire.aad(identity, purpose, kind, VaultCryptoWire.PASSWORD_SLOT, generation, salt = salt)
    private fun nestedPassword(password: Aead, device: Aead, deviceAad: ByteArray): Aead = object : Aead {
        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
            val inner = password.encrypt(plaintext, associatedData)
            return try { device.encrypt(inner, deviceAad) } finally { inner.fill(0) }
        }
        override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
            val inner = device.decrypt(ciphertext, deviceAad)
            return try { password.decrypt(inner, associatedData) } finally { inner.fill(0) }
        }
    }
    private fun requireOpen() { if (closed) throw VaultOperationException(VaultFailure.CANCELLED) }
    private inline fun <T> serial(context: VaultOperationContext, block: () -> T): T = synchronized(operationLock) {
        synchronized(registryLock) { requireOpen() }; context.checkActive()
        try { finishVaultCryptoResult(block(), context) { synchronized(registryLock) { requireOpen() } } }
        catch (failure: VaultOperationException) { throw failure }
        catch (_: GeneralSecurityException) { throw VaultOperationException(VaultFailure.CORRUPT) }
        catch (_: IllegalArgumentException) { throw VaultOperationException(VaultFailure.CORRUPT) }
        catch (_: com.easysavevideo.library.LibraryFailure) { throw VaultOperationException(VaultFailure.CORRUPT) }
        catch (_: java.io.IOException) { throw VaultOperationException(VaultFailure.CORRUPT) }
        catch (_: SecurityException) { throw VaultOperationException(VaultFailure.UNAVAILABLE) }
    }
    override fun close() {
        val pendingBiometric = synchronized(registryLock) { biometricOperations.values.toList() }
        pendingBiometric.forEach { it.close() }
        val ownedRoots = synchronized(registryLock) {
            closed = true
            proofs.values.toList().forEach { it.close() }
            mutations.values.toList().forEach { it.close() }
            repairMutations.values.toList().forEach { it.close() }
            repairRetirements.values.toList().forEach { it.close() }
            mediaPrepared.values.toList().forEach { it.close() }
            mediaMutations.values.toList().forEach { it.close() }
            mediaProofs.values.toList().forEach { it.close() }
            roots.values.toList()
        }
        var unknown = false
        ownedRoots.forEach { try { it.close() } catch (_: Exception) { unknown = true } }
        // A factory may have finished after its root was revoked. Retain and observe that exact
        // late reader too, even when the root registry has already completed its own retirement.
        val remaining = synchronized(registryLock) { mediaReaders.values.map { it.reader } }
        remaining.forEach { if (it.closeAndObserve() != ExportRelease.RELEASED) unknown = true }
        if (unknown || observeBiometricDrain() != ExportRelease.RELEASED || synchronized(registryLock) { mediaReaders.isNotEmpty() })
            throw VaultOperationException(VaultFailure.RELEASE_UNKNOWN)
    }
}

/** Last acceptance can fail after registration. Unreturned capabilities must be revoked too. */
internal fun <T> finishVaultCryptoResult(result: T, context: VaultOperationContext, requireOpen: () -> Unit): T {
    try { requireOpen(); context.checkActive(); return result }
    catch (failure: Exception) {
        if (result is VaultBiometricResult.Unlocked) result.root.close()
        if (result is VaultBiometricResult.Mutation) result.mutation.close()
        if (result is VaultMediaReadCapability) {
            result.revoke()
            if (result.closeAndObserve() != ExportRelease.RELEASED) throw VaultOperationException(VaultFailure.RELEASE_UNKNOWN)
        }
        if (result is VaultPreparedMediaImport || result is VaultMediaMutation || result is VaultFinalizedMediaProof)
            (result as AutoCloseable).close()
        if (result is VaultRootCapability || result is VaultStagedVerification || result is VaultCredentialMutation ||
            result is VaultRepairMutation || result is VaultRepairAliasRetirement ||
            result is VaultRecoveryEnrollment || result is VaultRecoveryInput || result is VaultBiometricOperation || result is VaultBiometricAliasRetirement) (result as AutoCloseable).close()
        throw failure
    }
}
