package com.easysavevideo.app.vault.storage

import com.easysavevideo.app.vault.VaultBiometricState
import com.easysavevideo.app.vault.VaultFailureReason
import com.easysavevideo.app.vault.VaultRecoveryState
import com.easysavevideo.app.vault.VaultRepairProposal
import com.easysavevideo.app.vault.VaultSlotKind
import com.easysavevideo.app.vault.VaultStorePhase
import com.easysavevideo.app.vault.VaultStoredSnapshot

/** Necessary finite shape checks for B3 repair proposals. The injected auth registry owns proof authority. */
internal object VaultRepairMutationValidation {
    fun requireValid(before: VaultStoredSnapshot, proposal: VaultRepairProposal): VaultStoredSnapshot {
        VaultSnapshotCodec.validate(before)
        require(before.phase == VaultStorePhase.READY)
        require(proposal.before == before)
        require(proposal.reason in setOf(
            VaultFailureReason.DEVICE_KEY_UNAVAILABLE,
            VaultFailureReason.RETRY_LEDGER_UNAVAILABLE_OR_CORRUPT,
        ))
        require(before.storeRevision < Long.MAX_VALUE - 1L)
        require(proposal.proposed.phase == VaultStorePhase.READY)
        require(proposal.proposed.storeRevision == before.storeRevision + 1L)
        val after = VaultSnapshotCodec.freeze(proposal.proposed)
        val old = requireNotNull(before.data)
        val data = requireNotNull(after.data)

        require(after.identity.vaultId == before.identity.vaultId)
        require(after.identity.installationId == before.identity.installationId)
        require(after.identity.schemaVersion == before.identity.schemaVersion)
        require(after.identity.rootVersion == before.identity.rootVersion)

        when (proposal.reason) {
            VaultFailureReason.DEVICE_KEY_UNAVAILABLE -> {
                require(after.identity.initializationOperationId != before.identity.initializationOperationId)
                require(after.identity.deviceKeyAlias != before.identity.deviceKeyAlias)
                require(after.identity.biometricKeyAlias != before.identity.biometricKeyAlias)
                require(data.biometricState == VaultBiometricState.NONE)
                require(data.slots.none { it.kind == VaultSlotKind.BIOMETRIC })
                require(proposal.retiredDeviceKeyAlias == before.identity.deviceKeyAlias)
            }

            VaultFailureReason.RETRY_LEDGER_UNAVAILABLE_OR_CORRUPT -> {
                require(after.identity == before.identity)
                require(data.installationMarker == old.installationMarker)
                require(data.biometricState == old.biometricState)
                require(
                    data.slots.singleOrNull { it.kind == VaultSlotKind.BIOMETRIC } ==
                        old.slots.singleOrNull { it.kind == VaultSlotKind.BIOMETRIC }
                )
                require(proposal.retiredDeviceKeyAlias == null)
            }

            else -> error("unsupported-repair-reason")
        }

        require(old.catalogRevision < Long.MAX_VALUE - 1L)
        require(data.catalogRevision == old.catalogRevision + 1L)
        require(data.recoveryState == VaultRecoveryState.NONE)
        require(data.slots.none { it.kind == VaultSlotKind.RECOVERY })
        require(data.pendingPassword == null)
        val primary = data.slots.single { it.kind == VaultSlotKind.PASSWORD || it.kind == VaultSlotKind.PIN }
        require(primary.generation == data.catalogRevision)
        require(data.catalogEnvelope != old.catalogEnvelope)
        require(data.catalogKeysetEnvelope != old.catalogKeysetEnvelope)
        require(data.retryLedger.ledgerRevision > old.retryLedger.ledgerRevision)
        require(data.retryLedger.reservedAttemptCount >= old.retryLedger.reservedAttemptCount)
        require(data.mediaJournalEnvelope == old.mediaJournalEnvelope)
        require(data.mediaJournalRevision == old.mediaJournalRevision)
        require(proposal.operationId.length in 1..128 && proposal.operationId.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_'
        })
        return after
    }
}
