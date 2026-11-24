package com.easysavevideo.app.vault.crypto

import com.easysavevideo.app.vault.*
import com.easysavevideo.app.vault.storage.VaultMediaFiles
import com.easysavevideo.app.vault.storage.VaultSnapshotCodec
import com.easysavevideo.app.vault.storage.validateVaultMediaProposalShape
import com.easysavevideo.core.model.VaultAttemptIdentity
import com.easysavevideo.core.model.VaultRetryLedger
import com.easysavevideo.library.MediaReadRef
import com.easysavevideo.library.export.ExportEvidence
import com.easysavevideo.library.export.ExportInput
import com.easysavevideo.library.export.ExportRelease
import com.google.crypto.tink.Aead
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

/**
 * End-to-end integration test combining real AndroidVaultAuthentication (real Tink AEAD +
 * StreamingAead + VaultSnapshotCodec) and real VaultMediaFiles on canonical directories.
 */
class VaultMediaEndToEndIntegrationTest {
    private fun context() = VaultOperationContext(100_000L, VaultMonotonicClock { 0L })
    private fun password() = VaultCredentialInput(VaultCredentialKind.PASSWORD, "initial-vault-password-15".toCharArray())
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

    @Test fun moveInSealEncryptCommitAndReadOnlyDecryptEndToEnd() {
        val tempDir = Files.createTempDirectory("esv-vault-e2e-").toFile().canonicalFile
        try {
            val deviceKeys = mutableMapOf<String, Aead>()
            val auth = AndroidVaultAuthentication(
                deviceAead = { alias, _ -> deviceKeys[alias] ?: throw VaultOperationException(VaultFailure.DEVICE_KEY_UNAVAILABLE) },
                deviceKeyExists = { alias -> deviceKeys.containsKey(alias) },
                createDeviceKey = { alias, _ -> deviceKeys[alias] = inMemoryGcmDeviceAead() },
            )
            val mediaFiles = VaultMediaFiles({ tempDir }, {})
            val ctx = context()

            val identity = VaultPersistentIdentity(
                vaultId = "vault-e2e-1",
                installationId = "install-e2e-1",
                initializationOperationId = "init-op-e2e-1",
                deviceKeyAlias = "esv.vault.v1.init-op-e2e-1.device",
                biometricKeyAlias = "esv.vault.v1.init-op-e2e-1.biometric",
            )
            val staged = password().use { pw -> auth.preparePasswordSetup(identity, pw, ctx) }
            val stagedSnapshot = VaultStoredSnapshot(identity, VaultStorePhase.STAGED, 2L, staged)
            password().use { pw -> auth.verifyStaged(stagedSnapshot, pw, ctx).use { auth.validateStagedVerification(stagedSnapshot, it) } }
            val readySnapshot = VaultSnapshotCodec.freeze(stagedSnapshot.copy(phase = VaultStorePhase.READY, storeRevision = 3L))

            val ledger1 = VaultRetryLedger(1L, 1L, VaultRuntimeLimits.retryPolicy().tierFor(1L), 1L)
            var snapshot = VaultSnapshotCodec.freeze(readySnapshot.copy(
                storeRevision = 4L,
                data = readySnapshot.data!!.copy(retryLedger = ledger1, retryLedgerEnvelope = auth.sealLedger(identity, ledger1, ctx)),
            ))
            val attempt1 = VaultAttemptIdentity(1L, 1L, 0L)
            val root = password().use { pw -> auth.unlockPassword(snapshot, pw, attempt1, ctx) }

            val sourceRef = MediaReadRef("55e4ef93-38f9-40b4-aa1a-17953a51a37d", 2L, 1L)
            val operation = VaultMediaOperation("0123456789abcdef0123456789abcdef", 1L, VaultMediaKind.MOVE_IN)
            val objectId = VaultMediaObjectIdentity("fedcba9876543210fedcba9876543210", 1L)

            var trackedJournal: VaultMediaJournal? = null
            fun applyJournalStep(journal: VaultMediaJournal) {
                val mutation = auth.sealMediaJournal(root, snapshot, journal, ctx)
                val proposal = auth.validateMediaMutation(snapshot, mutation, ctx)
                assertEquals(sourceRef, proposal.source)
                assertEquals(proposal.journal.source, proposal.source)
                assertEquals(journal.phase, proposal.phase)
                validateVaultMediaProposalShape(snapshot, proposal, catalogChange = false, previousJournal = trackedJournal)
                trackedJournal = proposal.journal
                snapshot = VaultSnapshotCodec.freeze(proposal.proposed)
                mutation.close()
            }

            // Phase 1: PREPARED (Bug #1 check: sealMediaJournal propagates proposal.source)
            val preparedJournal = VaultMediaJournal(operation, VaultMediaPhase.PREPARED, snapshot.data!!.catalogRevision,
                source = sourceRef, objectIdentity = objectId)
            applyJournalStep(preparedJournal)

            mediaFiles.preflightReservation(operation, objectId)
            mediaFiles.confirmReservation(operation, objectId)

            val plaintext = ByteArray(1_200_000) { (it * 31 + 7).toByte() }
            val plainEvidence = ExportEvidence(plaintext.size.toLong(), sha256Hex(plaintext))
            val sourceEvidence = VaultMediaSourceEvidence(sourceRef, plainEvidence, "BBB_Test_C6.mp4", 10_000L, 640, 360)

            // Phase 2: SOURCE_RESERVED
            val reservedJournal = preparedJournal.copy(phase = VaultMediaPhase.SOURCE_RESERVED, plaintextEvidence = plainEvidence)
            applyJournalStep(reservedJournal)

            val preparedImport = auth.prepareMediaImport(root, snapshot, sourceEvidence, operation, objectId, ctx)
            val partFile = mediaFiles.create(operation, objectId)
            // Bug #2 check: freshly created unsealed .part file reports size == 0L and blocks readAt
            assertEquals(0L, partFile.size())
            assertThrows(IllegalArgumentException::class.java) { partFile.readAt(0L, ByteArray(1), 0, 1) }

            // Phase 3: ENCRYPTING
            val encryptingJournal = reservedJournal.copy(phase = VaultMediaPhase.ENCRYPTING)
            applyJournalStep(encryptingJournal)

            val moveSource = object : VaultMoveSourceCapability {
                override val metadata = sourceEvidence
                override val input = object : ExportInput {
                    override val stream = ByteArrayInputStream(plaintext)
                    override fun close() = ExportRelease.RELEASED
                }
            }
            auth.encryptMedia(preparedImport, moveSource, partFile, openGate, ctx)
            assertTrue(partFile.size() > plaintext.size)

            val finalProof = auth.verifyFinalMedia(preparedImport, partFile, openGate, ctx)
            val finalEvidence = auth.validateFinalizedMedia(finalProof, partFile, ctx)
            assertEquals(mediaFiles.evidence(partFile, ctx), finalEvidence.ciphertext)

            // Phase 4: VERIFIED
            val verifiedJournal = encryptingJournal.copy(phase = VaultMediaPhase.VERIFIED, ciphertextEvidence = finalEvidence.ciphertext)
            applyJournalStep(verifiedJournal)

            // Phase 5: COMMITTED_SOURCE_PENDING + catalog commit + promote .part -> .cipher
            val committedJournal = verifiedJournal.copy(
                phase = VaultMediaPhase.COMMITTED_SOURCE_PENDING,
                expectedCatalogRevision = snapshot.data!!.catalogRevision + 1L,
            )
            val commitMutation = auth.finishMediaImport(root, snapshot, preparedImport, finalProof, committedJournal, ctx)
            val commitProposal = auth.validateMediaMutation(snapshot, commitMutation, ctx)
            assertEquals(sourceRef, commitProposal.source)
            assertTrue(commitProposal.durablePin)
            validateVaultMediaProposalShape(snapshot, commitProposal, catalogChange = true, previousJournal = trackedJournal)
            // Negative store-shape checks: catalogKeysetEnvelope cannot mutate when catalogChange=false,
            // and retryLedger cannot mutate when catalogChange=true.
            val badKeysetSnap = commitProposal.proposed.copy(data = commitProposal.proposed.data!!.copy(
                catalogRevision = snapshot.data!!.catalogRevision,
                catalogEnvelope = snapshot.data!!.catalogEnvelope,
            ))
            assertThrows(IllegalArgumentException::class.java) {
                validateVaultMediaProposalShape(snapshot, commitProposal.copy(proposed = badKeysetSnap), catalogChange = false)
            }
            val badLedgerSnap = commitProposal.proposed.copy(data = commitProposal.proposed.data!!.copy(
                retryLedger = ledger1.copy(reservedAttemptCount = ledger1.reservedAttemptCount + 1L),
            ))
            assertThrows(IllegalArgumentException::class.java) {
                validateVaultMediaProposalShape(snapshot, commitProposal.copy(proposed = badLedgerSnap), catalogChange = true)
            }
            mediaFiles.promote(partFile)
            val committedSnapshot = VaultSnapshotCodec.freeze(commitProposal.proposed)

            assertEquals(ExportRelease.RELEASED, partFile.closeAndObserve())
            finalProof.close()
            preparedImport.close()
            commitMutation.close()
            root.close()

            // Re-unlock on committed snapshot and verify read-only access ("read_only" operationId, Bug #3)
            val ledger2 = VaultRetryLedger(2L, 2L, VaultRuntimeLimits.retryPolicy().tierFor(2L), 2L)
            val nextUnlockSnap = VaultSnapshotCodec.freeze(committedSnapshot.copy(
                storeRevision = committedSnapshot.storeRevision + 1L,
                data = committedSnapshot.data!!.copy(retryLedger = ledger2, retryLedgerEnvelope = auth.sealLedger(identity, ledger2, ctx)),
            ))
            val unlocked = password().use { pw -> auth.unlockPassword(nextUnlockSnap, pw, VaultAttemptIdentity(2L, 1L, 0L), ctx) }
            val catalog = auth.authenticateCatalog(unlocked, nextUnlockSnap, ctx)
            assertEquals(1, catalog.entries.size)
            assertEquals(objectId, catalog.entries.single().identity)
            assertEquals("BBB_Test_C6.mp4", catalog.entries.single().displayName)

            val readOnlyFile = mediaFiles.open(objectId)
            assertEquals("read_only", readOnlyFile.operationId)
            val readRef = VaultMediaReadRef(identity.vaultId, objectId.objectId, objectId.generation, catalog.catalogRevision)

            // openMediaRead with "read_only" handle decrypts exact plaintext
            val reader = auth.openMediaRead(unlocked, nextUnlockSnap, readRef, readOnlyFile, openGate, ctx)
            assertEquals(plaintext.size.toLong(), reader.authenticatedSize)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16_384)
            var pos = 0L
            while (pos < reader.authenticatedSize) {
                val n = reader.readAt(pos, buf, 0, buf.size, ctx)
                assertTrue(n > 0)
                out.write(buf, 0, n)
                pos += n
            }
            assertEquals(-1, reader.readAt(pos, buf, 0, 1, ctx))
            assertArrayEquals(plaintext, out.toByteArray())
            assertEquals(ExportRelease.RELEASED, reader.closeAndObserve())

            // verifyCommittedMedia also accepts the "read_only" handle
            val committedProof = auth.verifyCommittedMedia(unlocked, nextUnlockSnap, readRef, readOnlyFile, openGate, ctx)
            assertEquals(finalEvidence.ciphertext, auth.validateFinalizedMedia(committedProof, readOnlyFile, ctx).ciphertext)
            committedProof.close()

            // Negative security invariants: foreign operationId and mismatched identity still rejected
            val foreignOpFile = object : VaultOwnedCiphertext by readOnlyFile {
                override val operationId: String = "other-operation-id"
            }
            val foreignOpErr = assertThrows(VaultOperationException::class.java) {
                auth.openMediaRead(unlocked, nextUnlockSnap, readRef, foreignOpFile, openGate, ctx)
            }
            assertEquals(VaultFailure.CORRUPT, foreignOpErr.category)
            val wrongIdentityFile = object : VaultOwnedCiphertext by readOnlyFile {
                override val identity: VaultMediaObjectIdentity = VaultMediaObjectIdentity("wrong-object-id", 1L)
            }
            val wrongIdErr = assertThrows(VaultOperationException::class.java) {
                auth.openMediaRead(unlocked, nextUnlockSnap, readRef, wrongIdentityFile, openGate, ctx)
            }
            assertEquals(VaultFailure.CORRUPT, wrongIdErr.category)

            assertEquals(ExportRelease.RELEASED, readOnlyFile.closeAndObserve())
            assertThrows(IllegalArgumentException::class.java) { readOnlyFile.size() }
            unlocked.close()
            auth.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
