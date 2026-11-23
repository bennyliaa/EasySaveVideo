package com.easysavevideo.app.vault.crypto

import android.security.keystore.KeyPermanentlyInvalidatedException
import com.easysavevideo.app.vault.*
import com.easysavevideo.app.vault.storage.VaultRepairMutationValidation
import com.easysavevideo.app.vault.storage.VaultSnapshotCodec
import com.easysavevideo.core.model.VaultAttemptIdentity
import com.easysavevideo.core.model.VaultRetryLedger
import com.easysavevideo.library.MediaReadRef
import com.easysavevideo.library.export.ExportEvidence
import com.easysavevideo.library.export.ExportRelease
import com.google.crypto.tink.Aead
import java.io.ByteArrayOutputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

/**
 * Real Tink AEAD + StreamingAead + VaultControlledMediaReader verification for B3 repair paths
 * using in-memory Keystore alias maps and ciphertext byte fixtures (no AndroidKeyStore or SQLite).
 */
class VaultRepairCryptoTest {
    private fun context() = VaultOperationContext(100_000L, VaultMonotonicClock { 0L })
    private fun oldPassword() = VaultCredentialInput(VaultCredentialKind.PASSWORD, "initial-vault-password-15".toCharArray())
    private fun newPassword() = VaultCredentialInput(VaultCredentialKind.PASSWORD, "repaired-vault-password-2".toCharArray())
    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    private val openGate = object : VaultMediaPublicationGate {
        override fun requireCurrent() = Unit
        override fun admit(): VaultMediaIoPermit = object : VaultMediaIoPermit {
            override fun publish(scratch: ByteArray, sourceOffset: Int, destination: ByteArray, destinationOffset: Int, length: Int) {
                System.arraycopy(scratch, sourceOffset, destination, destinationOffset, length)
            }
            override fun close() = Unit
        }
    }

    private class MemoryCipherFile(
        override val operationId: String,
        override val identity: VaultMediaObjectIdentity,
        var bytes: ByteArray,
        var zeroProgressForever: Boolean = false,
        var reportedSizeOverride: Long? = null,
    ) : VaultOwnedCiphertext {
        var closes = 0
        override fun append(bytes: ByteArray, offset: Int, length: Int) = error("read-only-fixture")
        override fun readAt(position: Long, bytes: ByteArray, offset: Int, length: Int): Int {
            if (zeroProgressForever) return 0
            if (position >= this.bytes.size) return -1
            val count = minOf(length.toLong(), this.bytes.size.toLong() - position).toInt()
            System.arraycopy(this.bytes, position.toInt(), bytes, offset, count)
            return count
        }
        override fun size(): Long = reportedSizeOverride ?: bytes.size.toLong()
        override fun forceAndCloseWrite(): ExportRelease = ExportRelease.RELEASED
        override fun closeAndObserve(): ExportRelease { closes++; return ExportRelease.RELEASED }
    }

    private fun inMemoryGcmDeviceAead(): Aead {
        val keyBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val key = SecretKeySpec(keyBytes, "AES")
        val rng = SecureRandom()
        return object : Aead {
            override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
                val iv = ByteArray(12).also { rng.nextBytes(it) }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
                cipher.updateAAD(associatedData)
                return iv + cipher.doFinal(plaintext)
            }
            override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, ciphertext, 0, 12))
                cipher.updateAAD(associatedData)
                return cipher.doFinal(ciphertext, 12, ciphertext.size - 12)
            }
        }
    }

    private inner class Fixture {
        val deviceKeys = mutableMapOf<String, Aead>()
        val invalidatedAliases = mutableSetOf<String>()
        var failCreateDeviceKey = false
        var createDeviceCalls = 0
        var deletedAliases = mutableListOf<String>()

        val auth = AndroidVaultAuthentication(
            deviceAead = { alias, _ ->
                if (alias in invalidatedAliases) throw KeyPermanentlyInvalidatedException()
                deviceKeys[alias] ?: throw VaultOperationException(VaultFailure.DEVICE_KEY_UNAVAILABLE)
            },
            deviceKeyExists = { alias -> deviceKeys.containsKey(alias) || alias in invalidatedAliases },
            createDeviceKey = { alias, _ ->
                createDeviceCalls++
                if (failCreateDeviceKey) throw VaultOperationException(VaultFailure.UNAVAILABLE)
                deviceKeys[alias] = inMemoryGcmDeviceAead()
            },
            deleteDeviceKey = { permission, validate ->
                val alias = validate(permission)
                deviceKeys.remove(alias)
                invalidatedAliases.remove(alias)
                deletedAliases += alias
                AndroidVaultKeystore.AliasRetirementResult.ABSENT
            },
        )

        val identity = VaultPersistentIdentity(
            vaultId = "vault-repair-1",
            installationId = "install-repair-1",
            initializationOperationId = "init-op-1",
            deviceKeyAlias = "esv.vault.v1.init-op-1.device",
            biometricKeyAlias = "esv.vault.v1.init-op-1.biometric",
        )
        var snapshot: VaultStoredSnapshot
        var recoveryChars: CharArray
        lateinit var mediaEntry: VaultMediaEntry
        lateinit var mediaPlaintext: ByteArray
        lateinit var mediaFile: MemoryCipherFile

        init {
            val ctx = context()
            val staged = oldPassword().use { pw -> auth.preparePasswordSetup(identity, pw, ctx) }
            val stagedSnapshot = VaultStoredSnapshot(identity, VaultStorePhase.STAGED, 2L, staged)
            oldPassword().use { pw -> auth.verifyStaged(stagedSnapshot, pw, ctx).use { auth.validateStagedVerification(stagedSnapshot, it) } }
            val readySnapshot = stagedSnapshot.copy(phase = VaultStorePhase.READY, storeRevision = 3L)

            // Reserve retry count = 1, enroll recovery code, activate recovery code, and add an active media object.
            val ledger1 = VaultRetryLedger(1L, 1L, 0, 7L)
            val snapReserved = readySnapshot.copy(
                storeRevision = 4L,
                data = staged.copy(retryLedger = ledger1, retryLedgerEnvelope = auth.sealLedger(identity, ledger1, ctx)),
            )
            val attempt = VaultAttemptIdentity(1L, 1L, 0L)
            val root = oldPassword().use { pw -> auth.unlockPassword(snapReserved, pw, attempt, ctx) }
            val enrollment = auth.prepareRecoveryEnrollment(root, snapReserved, ctx)
            val display = enrollment.takeDisplay()
            recoveryChars = display.copyCharacters()
            display.close()
            val enrollProposal = auth.validateCredentialMutation(snapReserved, enrollment.mutation, ctx)
            enrollment.close()
            val snapPendingRec = snapReserved.copy(storeRevision = 5L, data = enrollProposal.data)
            val activationMut = VaultRecoveryInput(recoveryChars.copyOf()).use { code ->
                auth.prepareRecoveryActivation(snapPendingRec, code, ctx)
            }
            val actProposal = auth.validateCredentialMutation(snapPendingRec, activationMut, ctx)
            activationMut.close()
            val snapActiveRec = snapPendingRec.copy(storeRevision = 6L, data = actProposal.data)

            // Reset retry count to 2 (testing non-zero conservative ledger preservation) + attach real encrypted media object.
            val ledger2 = VaultRetryLedger(2L, 2L, VaultRuntimeLimits.retryPolicy().tierFor(2L), 8L)
            val activeData = snapActiveRec.data!!.copy(
                catalogRevision = actProposal.data.catalogRevision + 1L,
                retryLedger = ledger2,
                retryLedgerEnvelope = auth.sealLedger(identity, ledger2, ctx),
            )
            val objId = VaultMediaObjectIdentity("media-obj-1", 1L)
            val moveOp = VaultMediaOperation("move-op-1", 1L, VaultMediaKind.MOVE_IN)
            val srcRef = MediaReadRef("src-1", 1L, 1L)
            mediaPlaintext = ByteArray(1024) { (it % 251).toByte() }
            val plainEv = ExportEvidence(mediaPlaintext.size.toLong(), sha256Hex(mediaPlaintext))
            val streamingKey = VaultTinkStreamingKeysets.fresh()
            val cipherOut = ByteArrayOutputStream()
            VaultTinkStreamingKeysets.primitive(streamingKey)
                .newEncryptingStream(cipherOut, VaultMediaCatalogWire.aad(identity, objId, plainEv, 2))
                .use { it.write(mediaPlaintext) }
            val cipherBytes = cipherOut.toByteArray()
            mediaFile = MemoryCipherFile(moveOp.operationId, objId, cipherBytes)
            val cipherEv = VaultCiphertextEvidence(cipherBytes.size.toLong(), sha256Hex(cipherBytes))

            val rootHandle = auth.let {
                val rootUnlock = oldPassword().use { pw -> auth.unlockPassword(
                    snapActiveRec.copy(data = snapActiveRec.data!!.copy(retryLedger = ledger2, retryLedgerEnvelope = activeData.retryLedgerEnvelope)),
                    pw, VaultAttemptIdentity(1L, 2L, 1L), ctx) }
                // Unwrap root handle cleanly using the recovery slot so catalog reseal stays authentic
                rootUnlock.close()
                VaultRecoverySlot.unwrapPersisted(
                    identity,
                    snapActiveRec.data!!.slots.single { it.kind == VaultSlotKind.RECOVERY }.slotId,
                    snapActiveRec.data!!.slots.single { it.kind == VaultSlotKind.RECOVERY }.generation,
                    snapActiveRec.data!!.slots.single { it.kind == VaultSlotKind.RECOVERY }.envelope,
                    recoveryChars.copyOf(),
                    ctx,
                )
            }
            root.close()

            val wrappedStreaming = VaultCiphertext(
                VaultTinkStreamingKeysets.wrap(
                    streamingKey,
                    VaultTinkKeysets.primitive(rootHandle),
                    VaultMediaCatalogWire.aad(identity, objId, plainEv, 1),
                )
            )
            mediaEntry = VaultMediaEntry(
                identity = objId,
                profile = VaultMediaLimits.PROFILE,
                plaintext = plainEv,
                ciphertext = cipherEv,
                wrappedKeyset = wrappedStreaming,
                displayName = "sample.mp4",
                durationMillis = 1000L,
                width = 320,
                height = 180,
                moveOperation = moveOp,
                source = srcRef,
            )
            val catKey = VaultTinkKeysets.unwrap(
                activeData.catalogKeysetEnvelope.copyBytes(),
                VaultTinkKeysets.primitive(rootHandle),
                VaultCryptoWire.aad(identity, VaultAadPurpose.ROOT_CATALOG_KEYSET, revision = actProposal.data.catalogRevision),
            )
            val withMediaPlain = VaultMediaCatalogWire.encode(identity, activeData, listOf(mediaEntry))
            val newCatKeyEnv = VaultCiphertext(VaultTinkKeysets.wrap(catKey, VaultTinkKeysets.primitive(rootHandle), VaultCryptoWire.aad(identity, VaultAadPurpose.ROOT_CATALOG_KEYSET, revision = activeData.catalogRevision)))
            val newCatEnv = VaultCiphertext(VaultTinkKeysets.primitive(catKey).encrypt(withMediaPlain, VaultCryptoWire.aad(identity, VaultAadPurpose.CATALOG, revision = activeData.catalogRevision)), VaultRuntimeLimits.EMPTY_CATALOG_BYTES)
            snapshot = snapActiveRec.copy(
                storeRevision = 7L,
                data = activeData.copy(catalogKeysetEnvelope = newCatKeyEnv, catalogEnvelope = newCatEnv),
            )
        }
    }

    @Test fun missingOrInvalidatedDeviceKeyReturnsDeviceKeyUnavailableDistinctFromProviderError() {
        val f = Fixture()
        val ctx = context()
        // Healthy check
        assertEquals(f.snapshot.data!!.retryLedger, f.auth.authenticateLedger(f.snapshot, ctx))

        // Delete key alias from store -> DEVICE_KEY_UNAVAILABLE (not UNAVAILABLE)
        f.deviceKeys.remove(f.identity.deviceKeyAlias)
        val missing = assertThrows(VaultOperationException::class.java) { f.auth.authenticateLedger(f.snapshot, ctx) }
        assertEquals(VaultFailure.DEVICE_KEY_UNAVAILABLE, missing.category)

        // Invalidate key in Keystore -> DEVICE_KEY_UNAVAILABLE
        f.invalidatedAliases.add(f.identity.deviceKeyAlias)
        val invalidated = assertThrows(VaultOperationException::class.java) { f.auth.authenticateLedger(f.snapshot, ctx) }
        assertEquals(VaultFailure.DEVICE_KEY_UNAVAILABLE, invalidated.category)
    }

    @Test fun realTinkKeyLossRepairVerifiesMediaRotatesKeyAndPreservesCiphertextAndCount() {
        val f = Fixture()
        val ctx = context()
        val before = f.snapshot
        // Simulate lost device key (deleted) AND an optional higher last-known trusted ledger count = 3
        f.deviceKeys.remove(f.identity.deviceKeyAlias)
        val lastTrusted = VaultRetryLedger(5L, 3L, VaultRuntimeLimits.retryPolicy().tierFor(3L), 99L)

        val mutation = VaultRecoveryInput(f.recoveryChars.copyOf()).use { code ->
            newPassword().use { pw ->
                f.auth.prepareRecoveryRepair(
                    snapshot = before,
                    reason = VaultFailureReason.DEVICE_KEY_UNAVAILABLE,
                    recoveryCode = code,
                    newPassword = pw,
                    lastKnownTrustedLedger = lastTrusted,
                    openMediaFile = { id -> assertEquals(f.mediaEntry.identity, id); f.mediaFile },
                    gate = openGate,
                    context = ctx,
                )
            }
        }
        val proposal = f.auth.validateRepairMutation(before, mutation, ctx)
        val validated = VaultRepairMutationValidation.requireValid(before, proposal)
        assertEquals(VaultRecoveryState.NONE, validated.data!!.recoveryState)
        assertEquals(VaultBiometricState.NONE, validated.data!!.biometricState)
        assertEquals(3L, validated.data!!.retryLedger.reservedAttemptCount)
        assertTrue(validated.data!!.retryLedger.ledgerRevision > lastTrusted.ledgerRevision)
        assertNotEquals(before.identity.deviceKeyAlias, validated.identity.deviceKeyAlias)

        // Retire old device alias only after verifying exact committed snapshot match
        val retired = f.auth.retireRepairedDeviceAlias(validated, mutation, ctx)
        assertEquals(VaultBiometricAliasRetirementResult.ABSENT, retired)
        assertTrue(f.deletedAliases.contains(before.identity.deviceKeyAlias))
        mutation.close()

        // Unlock with NEW password works and existing encrypted media object decrypts identically!
        val attemptLedger = VaultRetryLedger(validated.data!!.retryLedger.ledgerRevision + 1L, 4L, VaultRuntimeLimits.retryPolicy().tierFor(4L), 100L)
        val readyForUnlock = validated.copy(
            storeRevision = validated.storeRevision + 1L,
            data = validated.data!!.copy(
                retryLedger = attemptLedger,
                retryLedgerEnvelope = f.auth.sealLedger(validated.identity, attemptLedger, ctx),
            ),
        )
        val unlocked = newPassword().use { pw ->
            f.auth.unlockPassword(readyForUnlock, pw, VaultAttemptIdentity(2L, 1L, 0L), ctx)
        }
        val catalog = f.auth.authenticateCatalog(unlocked, readyForUnlock, ctx)
        assertEquals(listOf(f.mediaEntry), catalog.entries)
        val reader = f.auth.openMediaRead(unlocked, readyForUnlock, VaultMediaReadRef(readyForUnlock.identity.vaultId, f.mediaEntry.identity.objectId, f.mediaEntry.identity.generation, readyForUnlock.data!!.catalogRevision), f.mediaFile, openGate, ctx)
        val decrypted = ByteArray(f.mediaPlaintext.size)
        assertEquals(f.mediaPlaintext.size, reader.readAt(0L, decrypted, 0, decrypted.size, ctx))
        assertArrayEquals(f.mediaPlaintext, decrypted)
        assertEquals(ExportRelease.RELEASED, reader.closeAndObserve())
        unlocked.close()

        // Old password must fail after repair
        val oldRejected = assertThrows(VaultOperationException::class.java) {
            oldPassword().use { oldPw ->
                f.auth.unlockPassword(readyForUnlock, oldPw, VaultAttemptIdentity(2L, 2L, 0L), ctx)
            }
        }
        assertEquals(VaultFailure.REJECTED, oldRejected.category)
    }

    @Test fun ledgerCorruptRepairVerifiesInstallationMarkerAndBlocksForeignInstallBypass() {
        val f = Fixture()
        val ctx = context()
        // Corrupt retryLedgerEnvelope while keeping device key and marker intact
        val corruptedLedgerSnap = f.snapshot.copy(
            data = f.snapshot.data!!.copy(retryLedgerEnvelope = VaultCiphertext(ByteArray(32) { 7 })),
        )
        val mutation = VaultRecoveryInput(f.recoveryChars.copyOf()).use { code ->
            newPassword().use { pw ->
                f.auth.prepareRecoveryRepair(
                    snapshot = corruptedLedgerSnap,
                    reason = VaultFailureReason.RETRY_LEDGER_UNAVAILABLE_OR_CORRUPT,
                    recoveryCode = code,
                    newPassword = pw,
                    lastKnownTrustedLedger = VaultRetryLedger(4L, 2L, VaultRuntimeLimits.retryPolicy().tierFor(2L), 8L),
                    openMediaFile = { f.mediaFile },
                    gate = openGate,
                    context = ctx,
                )
            }
        }
        val proposal = f.auth.validateRepairMutation(corruptedLedgerSnap, mutation, ctx)
        val validated = VaultRepairMutationValidation.requireValid(corruptedLedgerSnap, proposal)
        assertEquals(VaultRecoveryState.NONE, validated.data!!.recoveryState)
        assertEquals(2L, validated.data!!.retryLedger.reservedAttemptCount)
        mutation.close()

        // Foreign marker disguised as ledger corruption MUST fail with INSTALLATION_MISMATCH_OR_CORRUPT
        val foreignMarker = corruptedLedgerSnap.copy(
            data = corruptedLedgerSnap.data!!.copy(installationMarker = VaultCiphertext(ByteArray(32) { 99 })),
        )
        val foreignErr = assertThrows(VaultOperationException::class.java) {
            VaultRecoveryInput(f.recoveryChars.copyOf()).use { code ->
                newPassword().use { pw ->
                    f.auth.prepareRecoveryRepair(
                        snapshot = foreignMarker,
                        reason = VaultFailureReason.RETRY_LEDGER_UNAVAILABLE_OR_CORRUPT,
                        recoveryCode = code,
                        newPassword = pw,
                        lastKnownTrustedLedger = null,
                        openMediaFile = { f.mediaFile },
                        gate = openGate,
                        context = ctx,
                    )
                }
            }
        }
        assertEquals(VaultFailure.INSTALLATION_MISMATCH_OR_CORRUPT, foreignErr.category)

        // Direct 2.3 request rejected immediately (A2)
        val directForeign = assertThrows(VaultOperationException::class.java) {
            VaultRecoveryInput(f.recoveryChars.copyOf()).use { code ->
                newPassword().use { pw ->
                    f.auth.prepareRecoveryRepair(
                        snapshot = f.snapshot,
                        reason = VaultFailureReason.INSTALLATION_MISMATCH_OR_CORRUPT,
                        recoveryCode = code,
                        newPassword = pw,
                        lastKnownTrustedLedger = null,
                        openMediaFile = { f.mediaFile },
                        gate = openGate,
                        context = ctx,
                    )
                }
            }
        }
        assertEquals(VaultFailure.REJECTED, directForeign.category)
    }

    @Test fun repairRejectsWrongCodeCreateKeyFailureAndCorruptedMediaWithoutDowngradeOrMutation() {
        val f = Fixture()
        val ctx = context()
        val beforeBytes = VaultSnapshotCodec.encode(f.snapshot)
        f.deviceKeys.remove(f.identity.deviceKeyAlias)

        // Wrong recovery code -> REJECTED, no new device key created
        val callsBeforeWrongCode = f.createDeviceCalls
        val wrongCode = CharArray(43) { 'A' }
        val wrongErr = assertThrows(VaultOperationException::class.java) {
            VaultRecoveryInput(wrongCode).use { code ->
                newPassword().use { pw ->
                    f.auth.prepareRecoveryRepair(
                        f.snapshot, VaultFailureReason.DEVICE_KEY_UNAVAILABLE, code, pw, null,
                        { f.mediaFile }, openGate, ctx,
                    )
                }
            }
        }
        assertEquals(VaultFailure.REJECTED, wrongErr.category)
        assertEquals(callsBeforeWrongCode, f.createDeviceCalls)

        // Device key creation failure -> fails closed, no software/cleartext fallback
        f.failCreateDeviceKey = true
        val createFail = assertThrows(VaultOperationException::class.java) {
            VaultRecoveryInput(f.recoveryChars.copyOf()).use { code ->
                newPassword().use { pw ->
                    f.auth.prepareRecoveryRepair(
                        f.snapshot, VaultFailureReason.DEVICE_KEY_UNAVAILABLE, code, pw, null,
                        { f.mediaFile }, openGate, ctx,
                    )
                }
            }
        }
        assertEquals(VaultFailure.UNAVAILABLE, createFail.category)
        f.failCreateDeviceKey = false

        // Corrupted media scenarios during VERIFY: truncated, trailing byte, 0-progress EOF
        val originalCipher = f.mediaFile.bytes.copyOf()
        val corruptCases = listOf<(MemoryCipherFile) -> Unit>(
            { it.bytes = originalCipher.copyOf(originalCipher.size - 16) }, // truncated
            { it.bytes = originalCipher + byteArrayOf(1, 2) }, // trailing bytes
            { it.zeroProgressForever = true }, // zero-progress EOF (bounded retries, no spin)
        )
        corruptCases.forEach { corruptor ->
            f.mediaFile.bytes = originalCipher.copyOf()
            f.mediaFile.zeroProgressForever = false
            f.deviceKeys.keys.removeAll { it != f.identity.deviceKeyAlias }
            corruptor(f.mediaFile)
            val err = assertThrows(VaultOperationException::class.java) {
                VaultRecoveryInput(f.recoveryChars.copyOf()).use { code ->
                    newPassword().use { pw ->
                        f.auth.prepareRecoveryRepair(
                            f.snapshot, VaultFailureReason.DEVICE_KEY_UNAVAILABLE, code, pw, null,
                            { f.mediaFile }, openGate, ctx,
                        )
                    }
                }
            }
            assertTrue("Expected failure on corrupt media, got ${err.category}", err.category in setOf(VaultFailure.CORRUPT, VaultFailure.UNAVAILABLE))
        }
        assertArrayEquals(beforeBytes, VaultSnapshotCodec.encode(f.snapshot))
    }
}
