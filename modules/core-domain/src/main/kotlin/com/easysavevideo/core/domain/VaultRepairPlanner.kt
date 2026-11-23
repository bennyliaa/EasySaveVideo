package com.easysavevideo.core.domain

import com.easysavevideo.core.model.VaultRepairAction
import com.easysavevideo.core.model.VaultRepairDecisionInput
import com.easysavevideo.core.model.VaultRepairFailureKind
import com.easysavevideo.core.model.VaultRepairPlan
import com.easysavevideo.core.model.VaultRepairPolicyDecisions
import com.easysavevideo.core.model.VaultRepairStage
import com.easysavevideo.core.model.VaultRetryLedger
import com.easysavevideo.core.model.VaultRetryPolicy

object VaultRepairLimits {
    const val MAX_TRANSIENT_RETRIES: Int = 3
}

/**
 * Pure conservative retry-ledger policy (confirmed decision A4):
 * preserves the stricter of observed and last-known-trusted attempt counts and never resets to zero.
 */
object VaultRepairLedgerPolicy {
    fun conservativeNext(
        observed: VaultRetryLedger,
        lastKnownTrusted: VaultRetryLedger?,
        policy: VaultRetryPolicy,
    ): VaultRetryLedger {
        require(policy.isValid()) { "invalid-retry-policy" }
        require(observed.ledgerRevision in 0 until Long.MAX_VALUE) { "invalid-observed-revision" }
        require(observed.reservedAttemptCount >= 0L) { "invalid-observed-count" }
        val trustedCount = lastKnownTrusted?.reservedAttemptCount?.coerceAtLeast(0L) ?: 0L
        val count = maxOf(observed.reservedAttemptCount, trustedCount)
        val trustedRevision = lastKnownTrusted?.ledgerRevision?.coerceAtLeast(0L) ?: 0L
        val baseRevision = maxOf(observed.ledgerRevision, trustedRevision)
        require(baseRevision < Long.MAX_VALUE - 1L) { "ledger-revision-overflow" }
        val tier = policy.tierFor(count)
        val reservationId = if (count == 0L) null else {
            observed.outstandingReservationId?.takeIf { it > 0L }
                ?: lastKnownTrusted?.outstandingReservationId?.takeIf { it > 0L }
                ?: 1L
        }
        return VaultRetryLedger(
            ledgerRevision = baseRevision + 1L,
            reservedAttemptCount = count,
            delayTier = tier,
            outstandingReservationId = reservationId,
        )
    }
}

/** Pure, deterministic decision planner for B3 vault failure & recovery paths. */
class VaultRepairPlanner {
    fun plan(
        input: VaultRepairDecisionInput,
        policy: VaultRepairPolicyDecisions = VaultRepairPolicyDecisions(),
    ): VaultRepairPlan {
        require(
            !policy.allowAbandonAndWipe &&
                !policy.allowForeignReclaim &&
                policy.rotateRecoveryCodeOnRepair &&
                policy.requireNewPasswordOnKeyLoss &&
                policy.requireNewPasswordOnLedgerCorrupt &&
                policy.conservativeRetryLedger
        ) { "unsupported-repair-policy" }
        require(input.transientRetryCount >= 0) { "invalid-retry-count" }

        if (input.mediaObjectCorruptOnly) {
            return VaultRepairPlan(
                allowedActions = listOf(VaultRepairAction.QUARANTINE_MEDIA_OBJECT),
                requiresRecoveryCodeAuth = false,
                requiresNewPassword = false,
                revokesOldRecoveryCode = false,
                revokesBiometricBinding = false,
                preservesCiphertext = true,
                preservesStrictestRetryCount = true,
                maxTransientRetriesRemaining = 0,
            )
        }

        if (input.interruptedStage in setOf(VaultRepairStage.COMMIT_INTENT, VaultRepairStage.POINTER_SWITCHED)) {
            return VaultRepairPlan(
                allowedActions = listOf(VaultRepairAction.VERIFY_AND_RESUME_REPAIR),
                requiresRecoveryCodeAuth = false,
                requiresNewPassword = false,
                revokesOldRecoveryCode = false,
                revokesBiometricBinding = false,
                preservesCiphertext = true,
                preservesStrictestRetryCount = true,
                maxTransientRetriesRemaining = 0,
            )
        }

        val retriesRemaining = (VaultRepairLimits.MAX_TRANSIENT_RETRIES - input.transientRetryCount).coerceAtLeast(0)
        return when (input.failureKind) {
            VaultRepairFailureKind.DEVICE_KEY_UNAVAILABLE -> {
                val canRecover = input.hasActiveRecoveryCode
                VaultRepairPlan(
                    allowedActions = if (canRecover) listOf(VaultRepairAction.RECOVER_WITH_CODE) else listOf(VaultRepairAction.NONE),
                    requiresRecoveryCodeAuth = canRecover,
                    requiresNewPassword = canRecover,
                    revokesOldRecoveryCode = canRecover,
                    revokesBiometricBinding = canRecover,
                    preservesCiphertext = true,
                    preservesStrictestRetryCount = true,
                    maxTransientRetriesRemaining = 0,
                )
            }

            VaultRepairFailureKind.RETRY_LEDGER_UNAVAILABLE_OR_CORRUPT -> {
                val actions = buildList {
                    if (input.hasActiveRecoveryCode) add(VaultRepairAction.RECOVER_WITH_CODE)
                    if (retriesRemaining > 0) add(VaultRepairAction.RETRY_INSPECT)
                    if (isEmpty()) add(VaultRepairAction.NONE)
                }
                val canRecoverWithCode = VaultRepairAction.RECOVER_WITH_CODE in actions
                VaultRepairPlan(
                    allowedActions = actions,
                    requiresRecoveryCodeAuth = canRecoverWithCode,
                    requiresNewPassword = canRecoverWithCode,
                    revokesOldRecoveryCode = canRecoverWithCode,
                    revokesBiometricBinding = false,
                    preservesCiphertext = true,
                    preservesStrictestRetryCount = true,
                    maxTransientRetriesRemaining = retriesRemaining,
                )
            }

            VaultRepairFailureKind.INSTALLATION_MISMATCH_OR_CORRUPT,
            VaultRepairFailureKind.STORE_UNREADABLE_PERSISTENT,
            VaultRepairFailureKind.UNKNOWN,
            -> VaultRepairPlan(
                allowedActions = listOf(VaultRepairAction.NONE),
                requiresRecoveryCodeAuth = false,
                requiresNewPassword = false,
                revokesOldRecoveryCode = false,
                revokesBiometricBinding = false,
                preservesCiphertext = true,
                preservesStrictestRetryCount = true,
                maxTransientRetriesRemaining = 0,
            )

            VaultRepairFailureKind.STORE_UNREADABLE_TRANSIENT -> VaultRepairPlan(
                allowedActions = if (retriesRemaining > 0) listOf(VaultRepairAction.RETRY_INSPECT) else listOf(VaultRepairAction.NONE),
                requiresRecoveryCodeAuth = false,
                requiresNewPassword = false,
                revokesOldRecoveryCode = false,
                revokesBiometricBinding = false,
                preservesCiphertext = true,
                preservesStrictestRetryCount = true,
                maxTransientRetriesRemaining = retriesRemaining,
            )

            VaultRepairFailureKind.STORE_INCOMPLETE -> {
                val canRollback = input.storeInitializedBeforeReady &&
                    !input.hasCommittedMedia &&
                    input.interruptedStage in setOf(
                        VaultRepairStage.IDLE,
                        VaultRepairStage.PREPARED,
                        VaultRepairStage.EXECUTING,
                    )
                VaultRepairPlan(
                    allowedActions = if (canRollback) listOf(VaultRepairAction.ROLLBACK_INCOMPLETE_INIT) else listOf(VaultRepairAction.NONE),
                    requiresRecoveryCodeAuth = false,
                    requiresNewPassword = false,
                    revokesOldRecoveryCode = false,
                    revokesBiometricBinding = false,
                    preservesCiphertext = true,
                    preservesStrictestRetryCount = true,
                    maxTransientRetriesRemaining = 0,
                )
            }
        }
    }
}
