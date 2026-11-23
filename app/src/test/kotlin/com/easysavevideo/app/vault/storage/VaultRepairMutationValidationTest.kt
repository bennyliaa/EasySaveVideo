package com.easysavevideo.app.vault.storage

import com.easysavevideo.app.vault.*
import com.easysavevideo.core.model.VaultRetryLedger
import org.junit.Assert.*
import org.junit.Test

class VaultRepairMutationValidationTest {
    private val oldId = VaultPersistentIdentity(
        vaultId = "vault-1",
        installationId = "install-1",
        initializationOperationId = "op-old",
        deviceKeyAlias = "esv.vault.v1.op-old.device",
        biometricKeyAlias = "esv.vault.v1.op-old.biometric",
    )
    private val newId = oldId.copy(
        initializationOperationId = "op-new",
        deviceKeyAlias = "esv.vault.v1.op-new.device",
        biometricKeyAlias = "esv.vault.v1.op-new.biometric",
    )
    private fun blob(seed: Int) = VaultCiphertext(ByteArray(32) { (seed + it).toByte() })
    private fun passwordSlot(gen: Long, seed: Int) = VaultSlotRecord("password-v1", gen, VaultSlotKind.PASSWORD, blob(seed), true)
    private fun recoverySlot(gen: Long) = VaultSlotRecord("recovery-v1", gen, VaultSlotKind.RECOVERY, blob(50), true)
    private fun biometricSlot(gen: Long) = VaultSlotRecord("biometric-v1", gen, VaultSlotKind.BIOMETRIC, blob(60), true)

    private fun beforeSnapshot(biometric: VaultBiometricState = VaultBiometricState.ACTIVE): VaultStoredSnapshot {
        val slots = buildList {
            add(passwordSlot(1L, 1))
            if (biometric != VaultBiometricState.NONE) add(biometricSlot(2L))
            add(recoverySlot(2L))
        }
        return VaultStoredSnapshot(
            oldId,
            VaultStorePhase.READY,
            5L,
            VaultStagedData(
                slots = slots,
                catalogKeysetEnvelope = blob(10),
                catalogEnvelope = blob(11),
                catalogRevision = 4L,
                installationMarker = blob(12),
                retryLedger = VaultRetryLedger(4L, 2L, 1, 9L),
                retryLedgerEnvelope = blob(13),
                recoveryState = VaultRecoveryState.ACTIVE,
                biometricState = biometric,
            ),
        )
    }

    private fun validKeyLossProposal(before: VaultStoredSnapshot): VaultRepairProposal {
        val old = before.data!!
        val afterData = old.copy(
            slots = listOf(passwordSlot(5L, 71)),
            catalogKeysetEnvelope = blob(72),
            catalogEnvelope = blob(73),
            catalogRevision = 5L,
            installationMarker = blob(74),
            retryLedger = VaultRetryLedger(5L, 2L, 1, 9L),
            retryLedgerEnvelope = blob(75),
            recoveryState = VaultRecoveryState.NONE,
            pendingPassword = null,
            biometricState = VaultBiometricState.NONE,
        )
        return VaultRepairProposal(
            reason = VaultFailureReason.DEVICE_KEY_UNAVAILABLE,
            before = before,
            proposed = VaultStoredSnapshot(newId, VaultStorePhase.READY, 6L, afterData),
            operationId = "repair_0_abc",
            retiredDeviceKeyAlias = oldId.deviceKeyAlias,
        )
    }

    private fun validLedgerRepairProposal(before: VaultStoredSnapshot): VaultRepairProposal {
        val old = before.data!!
        val bio = old.slots.singleOrNull { it.kind == VaultSlotKind.BIOMETRIC }
        val afterData = old.copy(
            slots = listOfNotNull(passwordSlot(5L, 81), bio).sortedBy { it.kind.ordinal },
            catalogKeysetEnvelope = blob(82),
            catalogEnvelope = blob(83),
            catalogRevision = 5L,
            retryLedger = VaultRetryLedger(5L, 3L, 2, 10L),
            retryLedgerEnvelope = blob(85),
            recoveryState = VaultRecoveryState.NONE,
            pendingPassword = null,
        )
        return VaultRepairProposal(
            reason = VaultFailureReason.RETRY_LEDGER_UNAVAILABLE_OR_CORRUPT,
            before = before,
            proposed = VaultStoredSnapshot(oldId, VaultStorePhase.READY, 6L, afterData),
            operationId = "repair_2_def",
            retiredDeviceKeyAlias = null,
        )
    }

    private fun rejected(block: () -> Unit) {
        try {
            block()
            fail("Expected IllegalArgumentException or VaultStoreFault")
        } catch (_: IllegalArgumentException) {
        } catch (_: VaultStoreFault) {
        }
    }

    @Test fun validKeyLossAndLedgerRepairProposalsPassShapeValidation() {
        val before = beforeSnapshot()
        val k1 = validKeyLossProposal(before)
        assertEquals(6L, VaultRepairMutationValidation.requireValid(before, k1).storeRevision)

        val k2 = validLedgerRepairProposal(before)
        assertEquals(6L, VaultRepairMutationValidation.requireValid(before, k2).storeRevision)
    }

    @Test fun rejectsUnsupportedReasonIdentityChangesAndSecurityDowngrades() {
        val before = beforeSnapshot()
        val k1 = validKeyLossProposal(before)
        val k2 = validLedgerRepairProposal(before)

        // Foreign installation reclaim prohibited (A2)
        rejected {
            VaultRepairMutationValidation.requireValid(
                before,
                VaultRepairProposal(
                    VaultFailureReason.INSTALLATION_MISMATCH_OR_CORRUPT,
                    before,
                    k2.proposed,
                    "repair_1_x",
                    null,
                ),
            )
        }
        // Changing vaultId/installationId rejected
        rejected {
            VaultRepairMutationValidation.requireValid(
                before,
                VaultRepairProposal(
                    k1.reason, before,
                    k1.proposed.copy(identity = k1.proposed.identity.copy(vaultId = "other")),
                    k1.operationId, k1.retiredDeviceKeyAlias,
                ),
            )
        }
        // Decreased retry count rejected (A4)
        rejected {
            VaultRepairMutationValidation.requireValid(
                before,
                VaultRepairProposal(
                    k2.reason, before,
                    k2.proposed.copy(data = k2.proposed.data!!.copy(retryLedger = VaultRetryLedger(5L, 0L, -1, null))),
                    k2.operationId, null,
                ),
            )
        }
        // Kept recovery code slot rejected (A3)
        rejected {
            val badData = k1.proposed.data!!.copy(
                slots = k1.proposed.data!!.slots + recoverySlot(5L),
                recoveryState = VaultRecoveryState.ACTIVE,
            )
            VaultRepairMutationValidation.requireValid(
                before,
                VaultRepairProposal(k1.reason, before, k1.proposed.copy(data = badData), k1.operationId, k1.retiredDeviceKeyAlias),
            )
        }
        // Biometric retained on 2.1 rejected
        rejected {
            val badData = k1.proposed.data!!.copy(
                slots = k1.proposed.data!!.slots + biometricSlot(2L),
                biometricState = VaultBiometricState.ACTIVE,
            )
            VaultRepairMutationValidation.requireValid(
                before,
                VaultRepairProposal(k1.reason, before, k1.proposed.copy(data = badData), k1.operationId, k1.retiredDeviceKeyAlias),
            )
        }
        // Missing new password rotation rejected (A3)
        rejected {
            val badData = k2.proposed.data!!.copy(
                slots = k2.proposed.data!!.slots.map { if (it.kind == VaultSlotKind.PASSWORD) it.copy(generation = 1L) else it },
            )
            VaultRepairMutationValidation.requireValid(
                before,
                VaultRepairProposal(k2.reason, before, k2.proposed.copy(data = badData), k2.operationId, null),
            )
        }
        // Non-READY phase rejected
        rejected {
            VaultRepairMutationValidation.requireValid(before.copy(phase = VaultStorePhase.STAGED), k1)
        }
    }
}
