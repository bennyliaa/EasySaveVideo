package com.easysavevideo.core.model

/** Failure classification carried solely inside trusted runtime/planner boundaries. */
enum class VaultRepairFailureKind {
    DEVICE_KEY_UNAVAILABLE,
    RETRY_LEDGER_UNAVAILABLE_OR_CORRUPT,
    INSTALLATION_MISMATCH_OR_CORRUPT,
    STORE_UNREADABLE_TRANSIENT,
    STORE_UNREADABLE_PERSISTENT,
    STORE_INCOMPLETE,
    UNKNOWN,
}

/** Explicit stage machine for crash-safe, idempotent vault repair transitions. */
enum class VaultRepairStage {
    IDLE,
    INSPECTING,
    AWAIT_RECOVERY_CODE,
    PREPARED,
    EXECUTING,
    VERIFIED,
    COMMIT_INTENT,
    POINTER_SWITCHED,
    COMPLETE,
    FAILED,
}

/**
 * Approved bounded user-facing repair actions.
 * By confirmed policy (A1/A2/A4), there is no wipe-vault, zero-counter, or foreign-reclaim action.
 */
enum class VaultRepairAction {
    NONE,
    RETRY_INSPECT,
    RECOVER_WITH_CODE,
    ROLLBACK_INCOMPLETE_INIT,
    VERIFY_AND_RESUME_REPAIR,
    QUARANTINE_MEDIA_OBJECT,
}

enum class VaultRepairLogResult { STARTED, PASSED, FAILED, CANCELLED, REJECTED }

enum class VaultRepairLogCategory {
    NONE,
    DEVICE_KEY,
    INSTALLATION,
    RETRY_LEDGER,
    STORE_TRANSIENT,
    STORE_PERSISTENT,
    STORE_INCOMPLETE,
    INTEGRITY,
    MEDIA_OBJECT,
    POLICY,
    PRECONDITION,
    UNKNOWN,
}

/** Finite enum-only log entry: never includes aliases, paths, IDs, counts, or exception messages. */
data class VaultRepairLogEvent(
    val stage: VaultRepairStage,
    val result: VaultRepairLogResult,
    val category: VaultRepairLogCategory,
) {
    fun format(): String = "vault_repair stage=${stage.name} result=${result.name} category=${category.name}"
}

/** Confirmed A1–A4 policy decisions enforced across all repair planning and validation. */
data class VaultRepairPolicyDecisions(
    val allowAbandonAndWipe: Boolean = false,
    val allowForeignReclaim: Boolean = false,
    val rotateRecoveryCodeOnRepair: Boolean = true,
    val requireNewPasswordOnKeyLoss: Boolean = true,
    val requireNewPasswordOnLedgerCorrupt: Boolean = true,
    val conservativeRetryLedger: Boolean = true,
)

data class VaultRepairDecisionInput(
    val failureKind: VaultRepairFailureKind,
    val hasActiveRecoveryCode: Boolean,
    val transientRetryCount: Int = 0,
    val interruptedStage: VaultRepairStage = VaultRepairStage.IDLE,
    val storeInitializedBeforeReady: Boolean = false,
    val hasCommittedMedia: Boolean = false,
    val mediaObjectCorruptOnly: Boolean = false,
) {
    override fun toString(): String =
        "VaultRepairDecisionInput(kind=$failureKind, stage=$interruptedStage)"
}

data class VaultRepairPlan(
    val allowedActions: List<VaultRepairAction>,
    val requiresRecoveryCodeAuth: Boolean,
    val requiresNewPassword: Boolean,
    val revokesOldRecoveryCode: Boolean,
    val revokesBiometricBinding: Boolean,
    val preservesCiphertext: Boolean,
    val preservesStrictestRetryCount: Boolean,
    val maxTransientRetriesRemaining: Int,
) {
    override fun toString(): String =
        "VaultRepairPlan(actions=$allowedActions, codeAuth=$requiresRecoveryCodeAuth)"
}
