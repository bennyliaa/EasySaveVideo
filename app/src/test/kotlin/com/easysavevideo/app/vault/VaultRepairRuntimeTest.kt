package com.easysavevideo.app.vault

import com.easysavevideo.core.model.*
import java.util.ArrayDeque
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

/**
 * End-to-end VaultRuntime tests for B3 repair paths:
 * 2.1 key loss (with/without code), 2.2 ledger corruption (conservative cooldown, bounded retry),
 * 2.3 foreign install (blocked per A2), 2.4 transient vs persistent unreadable & incomplete init rollback,
 * outer lease/epoch fencing, precondition gating, and finite enum log scanning.
 */
class VaultRepairRuntimeTest {
    private val oldId = VaultPersistentIdentity(
        "vault-rt-1", "install-rt-1", "init-rt-1",
        "esv.vault.v1.init-rt-1.device", "esv.vault.v1.init-rt-1.biometric",
    )
    private val newId = oldId.copy(
        initializationOperationId = "init-rt-2",
        deviceKeyAlias = "esv.vault.v1.init-rt-2.device",
        biometricKeyAlias = "esv.vault.v1.init-rt-2.biometric",
    )
    private fun blob(seed: Int) = VaultCiphertext(ByteArray(32) { seed.toByte() })
    private fun code() = VaultRecoveryInput(CharArray(43) { 'B' })
    private fun pw() = VaultCredentialInput(VaultCredentialKind.PASSWORD, "repaired-runtime-pw-15".toCharArray())

    private fun readySnapshot(recoveryActive: Boolean = true, attemptCount: Long = 2L): VaultStoredSnapshot {
        val slots = buildList {
            add(VaultSlotRecord("password-v1", 1L, VaultSlotKind.PASSWORD, blob(1), true))
            if (recoveryActive) add(VaultSlotRecord("recovery-v1", 2L, VaultSlotKind.RECOVERY, blob(2), true))
        }
        val reservationId = if (attemptCount == 0L) null else 11L
        val tier = VaultRuntimeLimits.retryPolicy().tierFor(attemptCount)
        return VaultStoredSnapshot(
            oldId,
            VaultStorePhase.READY,
            5L,
            VaultStagedData(
                slots = slots,
                catalogKeysetEnvelope = blob(3),
                catalogEnvelope = blob(4),
                catalogRevision = 4L,
                installationMarker = blob(5),
                retryLedger = VaultRetryLedger(4L, attemptCount, tier, reservationId),
                retryLedgerEnvelope = blob(6),
                recoveryState = if (recoveryActive) VaultRecoveryState.ACTIVE else VaultRecoveryState.NONE,
            ),
        )
    }

    private class Clock : VaultMonotonicClock { var now = 100L; override fun elapsedMillis() = now }
    private class Lane : Executor {
        val queue = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { queue += command }
        fun drain() { var count = 0; while (queue.isNotEmpty()) { check(++count < 400); queue.removeFirst().run() } }
    }
    private class Timers : VaultWakeScheduler {
        val scheduled = mutableListOf<() -> Unit>()
        override fun schedule(delayMillis: Long, task: () -> Unit): VaultWakeCancellation {
            scheduled += task
            return VaultWakeCancellation { }
        }
    }
    private class FakeView : VaultPresentationPort {
        var rendered = VaultRenderedState(VaultRuntimeStatus.LOADING)
        var coverCount = 0
        override fun cover(generation: Long, onActuallyHidden: () -> Unit) {
            coverCount++
            rendered = VaultRenderedState(VaultRuntimeStatus.LOCKED, coverGeneration = generation)
            onActuallyHidden()
        }
        override fun presentEmpty(catalogRevision: Long) {
            rendered = rendered.copy(status = VaultRuntimeStatus.EMPTY, revision = catalogRevision)
        }
        override fun presentStatus(status: VaultRuntimeStatus) {
            rendered = rendered.copy(status = status, failureReason = null)
        }
        override fun presentFailure(reason: VaultFailureReason) {
            rendered = rendered.copy(status = VaultRuntimeStatus.UNAVAILABLE, revision = null, items = emptyList(), failureReason = reason)
        }
        override fun presentRecoveryState(state: VaultRecoveryState, pendingPassword: Boolean, notice: VaultRecoveryNotice) {
            rendered = rendered.copy(recoveryState = state, pendingPassword = pendingPassword, recoveryNotice = notice)
        }
        override fun presentRepairState(actions: List<VaultRepairAction>, stage: VaultRepairStage, notice: VaultRepairNotice) {
            rendered = rendered.copy(repairActions = actions, repairStage = stage, repairNotice = notice)
        }
    }

    private class FakeStore(var observation: VaultStoreObservation) : VaultStorePort {
        var rollbackAllowed = true
        var rollbackCalls = 0
        var casRepairCalls = 0
        var casFailCategory: VaultFailure? = null
        override fun inspect(context: VaultOperationContext) = observation
        override fun beginInitialization(identity: VaultPersistentIdentity, context: VaultOperationContext): VaultStoredSnapshot =
            error("unexpected-begin-init")
        override fun stage(expected: VaultStoredSnapshot, prepared: VaultStagedData, context: VaultOperationContext): VaultStoredSnapshot =
            error("unexpected-stage")
        override fun markReady(expected: VaultStoredSnapshot, verification: VaultStagedVerification, context: VaultOperationContext): VaultStoredSnapshot =
            error("unexpected-mark-ready")
        override fun compareAndSwapRetry(expected: VaultStoredSnapshot, write: VaultRetryWrite, authenticatedLedger: VaultCiphertext, context: VaultOperationContext): VaultStoredSnapshot =
            error("unexpected-retry-cas")
        override fun compareAndSwapRepair(expected: VaultStoredSnapshot, mutation: VaultRepairMutation, context: VaultOperationContext): VaultStoredSnapshot {
            casRepairCalls++
            casFailCategory?.let { throw VaultOperationException(it) }
            val prop = (mutation as FakeAuth.FakeRepairMut).proposal
            val committed = prop.proposed
            observation = VaultStoreObservation.Present(committed)
            return committed
        }
        override fun rollbackIncompleteInitialization(expected: VaultStoredSnapshot?, context: VaultOperationContext): Boolean {
            rollbackCalls++
            if (!rollbackAllowed) return false
            observation = VaultStoreObservation.Absent
            return true
        }
        override fun close() = Unit
    }

    private inner class FakeAuth : VaultAuthenticationPort {
        var ledgerFault: VaultFailure? = null
        var hasAliases = false
        var prepareRepairFail: VaultFailure? = null
        var retiredAliasCount = 0
        var retireIncompleteResult = VaultBiometricAliasRetirementResult.ABSENT
        var retryCountForProposal = 4L

        inner class FakeRepairMut(val proposal: VaultRepairProposal) : VaultRepairMutation {
            var closed = false
            override fun close() { closed = true }
        }

        override fun validatePasswordInput(input: VaultCredentialInput) {
            val chars = input.copyCharacters()
            try { require(chars.size >= 15) } finally { chars.fill('\u0000') }
        }
        override fun hasExistingVaultAliases(context: VaultOperationContext) = hasAliases
        override fun preparePasswordSetup(identity: VaultPersistentIdentity, input: VaultCredentialInput, context: VaultOperationContext) =
            error("no-setup")
        override fun verifyStaged(snapshot: VaultStoredSnapshot, input: VaultCredentialInput, context: VaultOperationContext) =
            error("no-verify-staged")
        override fun validateStagedVerification(snapshot: VaultStoredSnapshot, verification: VaultStagedVerification) =
            error("no-validate-staged")
        override fun authenticateLedger(snapshot: VaultStoredSnapshot, context: VaultOperationContext): VaultRetryLedger {
            ledgerFault?.let { throw VaultOperationException(it) }
            return snapshot.data!!.retryLedger
        }
        override fun sealLedger(identity: VaultPersistentIdentity, ledger: VaultRetryLedger, context: VaultOperationContext) = blob(7)
        override fun unlockPassword(snapshot: VaultStoredSnapshot, input: VaultCredentialInput, attempt: VaultAttemptIdentity, context: VaultOperationContext) =
            error("no-unlock")
        override fun readEmptyCatalog(root: VaultRootCapability, snapshot: VaultStoredSnapshot, context: VaultOperationContext) =
            error("no-catalog")

        override fun prepareRecoveryRepair(
            snapshot: VaultStoredSnapshot,
            reason: VaultFailureReason,
            recoveryCode: VaultRecoveryInput,
            newPassword: VaultCredentialInput,
            lastKnownTrustedLedger: VaultRetryLedger?,
            openMediaFile: ((VaultMediaObjectIdentity) -> VaultOwnedCiphertext)?,
            gate: VaultMediaPublicationGate,
            context: VaultOperationContext,
        ): VaultRepairMutation {
            gate.requireCurrent()
            prepareRepairFail?.let { throw VaultOperationException(it) }
            val targetIdentity = if (reason == VaultFailureReason.DEVICE_KEY_UNAVAILABLE) newId else snapshot.identity
            val nextTier = VaultRuntimeLimits.retryPolicy().tierFor(retryCountForProposal)
            val nextData = snapshot.data!!.copy(
                slots = listOf(VaultSlotRecord("password-v1", snapshot.data!!.catalogRevision + 1L, VaultSlotKind.PASSWORD, blob(77), true)),
                catalogRevision = snapshot.data!!.catalogRevision + 1L,
                retryLedger = VaultRetryLedger(snapshot.data!!.retryLedger.ledgerRevision + 1L, retryCountForProposal, nextTier, if (retryCountForProposal > 0L) 21L else null),
                recoveryState = VaultRecoveryState.NONE,
                biometricState = if (reason == VaultFailureReason.DEVICE_KEY_UNAVAILABLE) VaultBiometricState.NONE else snapshot.data!!.biometricState,
            )
            val proposed = snapshot.copy(identity = targetIdentity, storeRevision = snapshot.storeRevision + 1L, data = nextData)
            val retired = if (reason == VaultFailureReason.DEVICE_KEY_UNAVAILABLE) snapshot.identity.deviceKeyAlias else null
            return FakeRepairMut(VaultRepairProposal(reason, snapshot, proposed, "repair_op_1", retired))
        }

        override fun retireRepairedDeviceAlias(committed: VaultStoredSnapshot, mutation: VaultRepairMutation, context: VaultOperationContext): VaultBiometricAliasRetirementResult {
            if ((mutation as FakeRepairMut).proposal.retiredDeviceKeyAlias != null) {
                retiredAliasCount++
            }
            return VaultBiometricAliasRetirementResult.ABSENT
        }

        override fun retireIncompleteInitializationAliases(identity: VaultPersistentIdentity?, context: VaultOperationContext): VaultBiometricAliasRetirementResult {
            hasAliases = false
            return retireIncompleteResult
        }
        override fun close() = Unit
    }

    private inner class Fixture(
        observation: VaultStoreObservation = VaultStoreObservation.Present(readySnapshot()),
    ) {
        val clock = Clock()
        val work = Lane()
        val ui = Lane()
        val timers = Timers()
        val view = FakeView()
        val store = FakeStore(observation)
        val auth = FakeAuth()
        val logs = mutableListOf<VaultRepairLogEvent>()
        val runtime = VaultRuntime(store, auth, clock, work, ui, timers, view, 1L, repairLog = { logs += it })
        fun pump() { repeat(5) { work.drain(); ui.drain() }; assertTrue(work.queue.isEmpty()); assertTrue(ui.queue.isEmpty()) }
        fun start() { runtime.observePresence(true, true); runtime.start(); pump() }
    }

    @Test fun keyLossWithAndWithoutRecoveryCodeEnforcesPolicyAndTransitionsToLocked() {
        val logSyntax = Regex("^vault_repair stage=[A-Z_]+ result=[A-Z_]+ category=[A-Z_]+$")

        // With recovery code -> RECOVER_WITH_CODE -> LOCKED + REPAIRED_UNLOCK_REQUIRED + old alias retired
        val f = Fixture(VaultStoreObservation.Present(readySnapshot(recoveryActive = true)))
        f.auth.ledgerFault = VaultFailure.DEVICE_KEY_UNAVAILABLE
        f.start()
        assertEquals(VaultFailureReason.DEVICE_KEY_UNAVAILABLE, f.view.rendered.failureReason)
        assertEquals(listOf(VaultRepairAction.RECOVER_WITH_CODE), f.view.rendered.repairActions)

        val wf = requireNotNull(f.runtime.beginRepairWorkflow())
        assertTrue(f.runtime.coverForRepairHandoff(wf))
        f.pump()
        assertTrue(f.runtime.repairHostCleanupComplete())
        val coverBefore = f.view.coverCount

        f.auth.ledgerFault = null
        f.runtime.executeRecoveryRepair(wf, code(), pw())
        f.pump()

        assertTrue(f.view.coverCount > coverBefore)
        assertEquals(VaultRuntimeStatus.LOCKED, f.view.rendered.status)
        assertNull(f.view.rendered.failureReason)
        assertEquals(VaultRepairNotice.REPAIRED_UNLOCK_REQUIRED, f.view.rendered.repairNotice)
        assertTrue(f.view.rendered.repairActions.isEmpty())
        assertEquals(1, f.store.casRepairCalls)
        assertEquals(1, f.auth.retiredAliasCount)
        assertTrue(f.logs.isNotEmpty() && f.logs.all { logSyntax.matches(it.format()) })

        // Without recovery code -> no repair action, workflow refuses to start
        val noCode = Fixture(VaultStoreObservation.Present(readySnapshot(recoveryActive = false)))
        noCode.auth.ledgerFault = VaultFailure.DEVICE_KEY_UNAVAILABLE
        noCode.start()
        assertTrue(noCode.view.rendered.repairActions.isEmpty())
        assertNull(noCode.runtime.beginRepairWorkflow())
    }

    @Test fun ledgerCorruptWithAndWithoutCodePreservesCountAndBoundsRetry() {
        val f = Fixture(VaultStoreObservation.Present(readySnapshot(recoveryActive = true, attemptCount = 5L)))
        f.auth.ledgerFault = VaultFailure.RETRY_LEDGER_UNAVAILABLE_OR_CORRUPT
        f.auth.retryCountForProposal = 5L
        f.start()
        assertTrue(VaultRepairAction.RECOVER_WITH_CODE in f.view.rendered.repairActions)
        assertTrue(VaultRepairAction.RETRY_INSPECT in f.view.rendered.repairActions)

        val wf = requireNotNull(f.runtime.beginRepairWorkflow())
        f.runtime.executeRecoveryRepair(wf, code(), pw())
        f.pump()
        assertEquals(VaultRuntimeStatus.LOCKED, f.view.rendered.status)
        assertEquals(0, f.auth.retiredAliasCount)
        val committed = (f.store.observation as VaultStoreObservation.Present).snapshot
        assertEquals(VaultRecoveryState.NONE, committed.data!!.recoveryState)
        assertEquals(5L, committed.data!!.retryLedger.reservedAttemptCount)

        // Without code -> RETRY_INSPECT allowed max 3 times, then exhausted
        val noCode = Fixture(VaultStoreObservation.Present(readySnapshot(recoveryActive = false)))
        noCode.auth.ledgerFault = VaultFailure.RETRY_LEDGER_UNAVAILABLE_OR_CORRUPT
        noCode.start()
        assertEquals(listOf(VaultRepairAction.RETRY_INSPECT), noCode.view.rendered.repairActions)
        repeat(3) {
            noCode.runtime.retryInspectAfterFailure()
            noCode.pump()
        }
        assertTrue(noCode.view.rendered.repairActions.isEmpty())
        assertEquals(VaultRepairNotice.RETRY_FAILED, noCode.view.rendered.repairNotice)
    }

    @Test fun foreignInstallCannotRecoverEvenWithActiveRecoveryCode() {
        val f = Fixture(VaultStoreObservation.Present(readySnapshot(recoveryActive = true)))
        f.auth.ledgerFault = VaultFailure.INSTALLATION_MISMATCH_OR_CORRUPT
        f.start()
        assertEquals(VaultFailureReason.INSTALLATION_MISMATCH_OR_CORRUPT, f.view.rendered.failureReason)
        assertTrue(f.view.rendered.repairActions.isEmpty())
        assertNull(f.runtime.beginRepairWorkflow())
    }

    @Test fun storeTransientRetryPersistentCorruptAndIncompleteRollbackWorkAsDesigned() {
        // Transient UNAVAILABLE -> recovers on retry 2 without bypassing authenticateLedger
        val tr = Fixture(VaultStoreObservation.Unavailable(VaultFailure.UNAVAILABLE))
        tr.start()
        assertEquals(listOf(VaultRepairAction.RETRY_INSPECT), tr.view.rendered.repairActions)
        tr.runtime.retryInspectAfterFailure(); tr.pump()
        assertEquals(VaultRuntimeStatus.UNAVAILABLE, tr.view.rendered.status)
        assertEquals(listOf(VaultRepairAction.RETRY_INSPECT), tr.view.rendered.repairActions)

        tr.store.observation = VaultStoreObservation.Present(readySnapshot(recoveryActive = false, attemptCount = 0L))
        tr.runtime.retryInspectAfterFailure(); tr.pump()
        assertEquals(VaultRuntimeStatus.LOCKED, tr.view.rendered.status)
        assertNull(tr.view.rendered.failureReason)

        // Persistent CORRUPT -> 0 retries
        val perm = Fixture(VaultStoreObservation.Unavailable(VaultFailure.CORRUPT))
        perm.start()
        assertEquals(VaultFailureReason.STORE_UNREADABLE, perm.view.rendered.failureReason)
        assertTrue(perm.view.rendered.repairActions.isEmpty())

        // Incomplete STAGED -> rollback cleans up and transitions to SETUP_REQUIRED
        val inc = Fixture(VaultStoreObservation.Present(readySnapshot().copy(phase = VaultStorePhase.STAGED, storeRevision = 2L)))
        inc.auth.hasAliases = true
        inc.start()
        assertEquals(VaultFailureReason.STORE_INCOMPLETE, inc.view.rendered.failureReason)
        assertEquals(listOf(VaultRepairAction.ROLLBACK_INCOMPLETE_INIT), inc.view.rendered.repairActions)
        inc.runtime.rollbackIncompleteInitialization()
        inc.pump()
        assertEquals(1, inc.store.rollbackCalls)
        assertEquals(VaultRuntimeStatus.SETUP_REQUIRED, inc.view.rendered.status)
        assertEquals(VaultRepairNotice.INCOMPLETE_ROLLED_BACK, inc.view.rendered.repairNotice)

        // Blocked rollback (e.g. committed media guard) keeps STORE_INCOMPLETE locked
        val blockedInc = Fixture(VaultStoreObservation.Present(readySnapshot().copy(phase = VaultStorePhase.INITIALIZING, storeRevision = 1L, data = null)))
        blockedInc.store.rollbackAllowed = false
        blockedInc.start()
        blockedInc.runtime.rollbackIncompleteInitialization()
        blockedInc.pump()
        assertEquals(VaultRuntimeStatus.UNAVAILABLE, blockedInc.view.rendered.status)
        assertEquals(VaultRepairNotice.REPAIR_FAILED, blockedInc.view.rendered.repairNotice)
    }

    @Test fun failedRepairAndDepartureCancellationPreservePreviousSnapshotAndGatePreconditions() {
        val f = Fixture(VaultStoreObservation.Present(readySnapshot(recoveryActive = true)))
        f.auth.ledgerFault = VaultFailure.DEVICE_KEY_UNAVAILABLE
        f.start()
        val initialSnap = f.store.observation

        // Departure cancels workflow & stale execute cannot proceed
        val wf1 = requireNotNull(f.runtime.beginRepairWorkflow())
        assertTrue(f.runtime.repairWorkflowCurrent(wf1))
        f.runtime.observePresence(false, true)
        f.pump()
        assertFalse(f.runtime.repairWorkflowCurrent(wf1))
        f.runtime.observePresence(true, true)
        f.pump()
        f.runtime.executeRecoveryRepair(wf1, code(), pw())
        f.pump()
        assertEquals(0, f.store.casRepairCalls)
        assertEquals(initialSnap, f.store.observation)

        // Failed repair keeps failureSticky and sets REPAIR_FAILED
        val wf2 = requireNotNull(f.runtime.beginRepairWorkflow())
        f.auth.prepareRepairFail = VaultFailure.REJECTED
        f.runtime.executeRecoveryRepair(wf2, code(), pw())
        f.pump()
        assertEquals(VaultRuntimeStatus.UNAVAILABLE, f.view.rendered.status)
        assertEquals(VaultFailureReason.DEVICE_KEY_UNAVAILABLE, f.view.rendered.failureReason)
        assertEquals(VaultRepairNotice.REPAIR_FAILED, f.view.rendered.repairNotice)
        assertEquals(0, f.store.casRepairCalls)
        assertEquals(initialSnap, f.store.observation)
    }
}
