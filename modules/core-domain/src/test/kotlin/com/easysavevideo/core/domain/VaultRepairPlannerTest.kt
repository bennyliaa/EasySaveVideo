package com.easysavevideo.core.domain

import com.easysavevideo.core.model.*
import org.junit.Assert.*
import org.junit.Test

class VaultRepairPlannerTest {
    private val planner = VaultRepairPlanner()
    private val policy = VaultRetryPolicy(
        delaysMillis = listOf(0L, 0L, 0L, 1_000L, 5_000L),
        maximumDelayMillis = 10_000L,
        authenticationTimeoutMillis = 15_000L,
        persistenceTimeoutMillis = 5_000L,
        cleanupTimeoutMillis = 5_000L,
    )

    @Test fun defaultPolicyMatchesConfirmedDecisionsA1ThroughA4() {
        val decisions = VaultRepairPolicyDecisions()
        assertFalse(decisions.allowAbandonAndWipe)
        assertFalse(decisions.allowForeignReclaim)
        assertTrue(decisions.rotateRecoveryCodeOnRepair)
        assertTrue(decisions.requireNewPasswordOnKeyLoss)
        assertTrue(decisions.requireNewPasswordOnLedgerCorrupt)
        assertTrue(decisions.conservativeRetryLedger)
    }

    @Test fun disallowedPolicyOverridesAreRejected() {
        val input = VaultRepairDecisionInput(VaultRepairFailureKind.DEVICE_KEY_UNAVAILABLE, hasActiveRecoveryCode = false)
        listOf(
            VaultRepairPolicyDecisions(allowAbandonAndWipe = true),
            VaultRepairPolicyDecisions(allowForeignReclaim = true),
            VaultRepairPolicyDecisions(rotateRecoveryCodeOnRepair = false),
            VaultRepairPolicyDecisions(requireNewPasswordOnKeyLoss = false),
            VaultRepairPolicyDecisions(requireNewPasswordOnLedgerCorrupt = false),
            VaultRepairPolicyDecisions(conservativeRetryLedger = false),
        ).forEach { badPolicy ->
            try {
                planner.plan(input, badPolicy)
                fail("Expected rejection for $badPolicy")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test fun decisionTableCoversAllSevenFailureKindsAndInvariants() {
        val k1WithCode = planner.plan(VaultRepairDecisionInput(VaultRepairFailureKind.DEVICE_KEY_UNAVAILABLE, hasActiveRecoveryCode = true))
        assertEquals(listOf(VaultRepairAction.RECOVER_WITH_CODE), k1WithCode.allowedActions)
        assertTrue(k1WithCode.requiresRecoveryCodeAuth)
        assertTrue(k1WithCode.requiresNewPassword)
        assertTrue(k1WithCode.revokesOldRecoveryCode)
        assertTrue(k1WithCode.revokesBiometricBinding)
        assertTrue(k1WithCode.preservesCiphertext)
        assertTrue(k1WithCode.preservesStrictestRetryCount)

        val k1NoCode = planner.plan(VaultRepairDecisionInput(VaultRepairFailureKind.DEVICE_KEY_UNAVAILABLE, hasActiveRecoveryCode = false))
        assertEquals(listOf(VaultRepairAction.NONE), k1NoCode.allowedActions)
        assertFalse(k1NoCode.requiresRecoveryCodeAuth)
        assertFalse(k1NoCode.requiresNewPassword)

        val k2WithCode = planner.plan(VaultRepairDecisionInput(VaultRepairFailureKind.RETRY_LEDGER_UNAVAILABLE_OR_CORRUPT, hasActiveRecoveryCode = true, transientRetryCount = 0))
        assertEquals(listOf(VaultRepairAction.RECOVER_WITH_CODE, VaultRepairAction.RETRY_INSPECT), k2WithCode.allowedActions)
        assertTrue(k2WithCode.requiresRecoveryCodeAuth)
        assertTrue(k2WithCode.requiresNewPassword)
        assertTrue(k2WithCode.revokesOldRecoveryCode)
        assertFalse(k2WithCode.revokesBiometricBinding)

        val k2ExhaustedNoCode = planner.plan(VaultRepairDecisionInput(VaultRepairFailureKind.RETRY_LEDGER_UNAVAILABLE_OR_CORRUPT, hasActiveRecoveryCode = false, transientRetryCount = 3))
        assertEquals(listOf(VaultRepairAction.NONE), k2ExhaustedNoCode.allowedActions)

        listOf(false, true).forEach { hasCode ->
            val foreign = planner.plan(VaultRepairDecisionInput(VaultRepairFailureKind.INSTALLATION_MISMATCH_OR_CORRUPT, hasActiveRecoveryCode = hasCode))
            assertEquals(listOf(VaultRepairAction.NONE), foreign.allowedActions)
            assertFalse(foreign.requiresRecoveryCodeAuth)

            val persistent = planner.plan(VaultRepairDecisionInput(VaultRepairFailureKind.STORE_UNREADABLE_PERSISTENT, hasActiveRecoveryCode = hasCode))
            assertEquals(listOf(VaultRepairAction.NONE), persistent.allowedActions)

            val unknown = planner.plan(VaultRepairDecisionInput(VaultRepairFailureKind.UNKNOWN, hasActiveRecoveryCode = hasCode))
            assertEquals(listOf(VaultRepairAction.NONE), unknown.allowedActions)
        }

        (0..4).forEach { attempt ->
            val t = planner.plan(VaultRepairDecisionInput(VaultRepairFailureKind.STORE_UNREADABLE_TRANSIENT, hasActiveRecoveryCode = true, transientRetryCount = attempt))
            if (attempt < VaultRepairLimits.MAX_TRANSIENT_RETRIES) {
                assertEquals(listOf(VaultRepairAction.RETRY_INSPECT), t.allowedActions)
                assertEquals(VaultRepairLimits.MAX_TRANSIENT_RETRIES - attempt, t.maxTransientRetriesRemaining)
            } else {
                assertEquals(listOf(VaultRepairAction.NONE), t.allowedActions)
                assertEquals(0, t.maxTransientRetriesRemaining)
            }
        }
    }

    @Test fun incompleteInitAndCommittedCommitStagesFollowJournalSafetyRules() {
        listOf(VaultRepairStage.IDLE, VaultRepairStage.PREPARED, VaultRepairStage.EXECUTING).forEach { stage ->
            val safe = planner.plan(
                VaultRepairDecisionInput(
                    failureKind = VaultRepairFailureKind.STORE_INCOMPLETE,
                    hasActiveRecoveryCode = false,
                    interruptedStage = stage,
                    storeInitializedBeforeReady = true,
                    hasCommittedMedia = false,
                )
            )
            assertEquals(listOf(VaultRepairAction.ROLLBACK_INCOMPLETE_INIT), safe.allowedActions)

            val withCommittedMedia = planner.plan(
                VaultRepairDecisionInput(
                    failureKind = VaultRepairFailureKind.STORE_INCOMPLETE,
                    hasActiveRecoveryCode = false,
                    interruptedStage = stage,
                    storeInitializedBeforeReady = true,
                    hasCommittedMedia = true,
                )
            )
            assertEquals(listOf(VaultRepairAction.NONE), withCommittedMedia.allowedActions)
        }

        listOf(VaultRepairStage.COMMIT_INTENT, VaultRepairStage.POINTER_SWITCHED).forEach { committedStage ->
            val resume = planner.plan(
                VaultRepairDecisionInput(
                    failureKind = VaultRepairFailureKind.STORE_INCOMPLETE,
                    hasActiveRecoveryCode = false,
                    interruptedStage = committedStage,
                    storeInitializedBeforeReady = true,
                    hasCommittedMedia = false,
                )
            )
            assertEquals(listOf(VaultRepairAction.VERIFY_AND_RESUME_REPAIR), resume.allowedActions)
        }

        val mediaQuarantine = planner.plan(
            VaultRepairDecisionInput(
                failureKind = VaultRepairFailureKind.UNKNOWN,
                hasActiveRecoveryCode = false,
                mediaObjectCorruptOnly = true,
            )
        )
        assertEquals(listOf(VaultRepairAction.QUARANTINE_MEDIA_OBJECT), mediaQuarantine.allowedActions)
    }

    @Test fun conservativeLedgerNeverZeroesOrDecreasesCount() {
        val observed = VaultRetryLedger(ledgerRevision = 2L, reservedAttemptCount = 1L, delayTier = 0, outstandingReservationId = 9L)
        val trusted = VaultRetryLedger(ledgerRevision = 5L, reservedAttemptCount = 4L, delayTier = 3, outstandingReservationId = 14L)
        val next = VaultRepairLedgerPolicy.conservativeNext(observed, trusted, policy)
        assertEquals(6L, next.ledgerRevision)
        assertEquals(4L, next.reservedAttemptCount)
        assertEquals(policy.tierFor(4L), next.delayTier)
        assertEquals(9L, next.outstandingReservationId)

        val zeroObserved = VaultRetryLedger(ledgerRevision = 0L, reservedAttemptCount = 0L, delayTier = -1, outstandingReservationId = null)
        val fromTrustedZero = VaultRepairLedgerPolicy.conservativeNext(zeroObserved, trusted, policy)
        assertEquals(4L, fromTrustedZero.reservedAttemptCount)
        assertEquals(14L, fromTrustedZero.outstandingReservationId)

        val trueZero = VaultRepairLedgerPolicy.conservativeNext(zeroObserved, zeroObserved, policy)
        assertEquals(1L, trueZero.ledgerRevision)
        assertEquals(0L, trueZero.reservedAttemptCount)
        assertEquals(-1, trueZero.delayTier)
        assertNull(trueZero.outstandingReservationId)
    }

    @Test fun repairLogEventFormatsOnlyBoundedEnums() {
        val event = VaultRepairLogEvent(VaultRepairStage.VERIFIED, VaultRepairLogResult.FAILED, VaultRepairLogCategory.INTEGRITY)
        assertEquals("vault_repair stage=VERIFIED result=FAILED category=INTEGRITY", event.format())
    }
}
