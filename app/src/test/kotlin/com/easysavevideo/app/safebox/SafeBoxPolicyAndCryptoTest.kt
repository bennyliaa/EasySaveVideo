package com.easysavevideo.app.safebox

import com.easysavevideo.app.library.LibraryExportDestination
import com.easysavevideo.app.ui.shell.EsvDestination
import com.easysavevideo.app.ui.shell.SettingsEdit
import com.easysavevideo.core.model.AppSettings
import com.easysavevideo.core.model.SafeBoxSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory

class SafeBoxPolicyAndCryptoTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun fourthBottomNavigationRootIsSafeBox() {
        assertEquals(
            listOf(
                EsvDestination.DISCOVER,
                EsvDestination.TASKS,
                EsvDestination.LIBRARY,
                EsvDestination.SAFEBOX,
            ),
            EsvDestination.roots,
        )
        assertEquals(EsvDestination.SAFEBOX, EsvDestination.roots[3])
    }

    @Test
    fun setupPasswordRequiresSixOrMoreCharsAndExactConfirmation() {
        assertEquals(
            SafeBoxPolicy.SetupPasswordValidation.TOO_SHORT,
            SafeBoxPolicy.validateSetupPassword("12345", "12345"),
        )
        assertEquals(
            SafeBoxPolicy.SetupPasswordValidation.MISMATCH,
            SafeBoxPolicy.validateSetupPassword("123456", "654321"),
        )
        assertEquals(
            SafeBoxPolicy.SetupPasswordValidation.OK,
            SafeBoxPolicy.validateSetupPassword("123456", "123456"),
        )
    }

    @Test
    fun masterEnvelopeAndStreamingEncryptionRoundTripAndRejectWrongPasswordOrTamper() {
        val envelope = SafeBoxCrypto.createSealedMasterEnvelope("vaultPass88".toCharArray())
        assertNull(SafeBoxCrypto.openSealedMasterEnvelope(envelope, "wrongPass".toCharArray(), 1_000L))
        assertNull(SafeBoxCrypto.openSealedMasterEnvelope(envelope, "12345".toCharArray(), 1_000L))

        val session = SafeBoxCrypto.openSealedMasterEnvelope(envelope, "vaultPass88".toCharArray(), 5_000L)
        assertNotNull(session)
        session!!.use { unlocked ->
            val encFolder = unlocked.encryptMetadataString("PrivateDocs", "folder:f1")
            assertEquals("PrivateDocs", unlocked.decryptMetadataString(encFolder, "folder:f1"))

            val fakeJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 4, 0xFF.toByte(), 0xD9.toByte())
            val encThumb = unlocked.encryptBinary(fakeJpeg, "thumb:item-001")
            org.junit.Assert.assertArrayEquals(fakeJpeg, unlocked.decryptBinary(encThumb, "thumb:item-001"))

            val wrongAadResult = runCatching { unlocked.decryptMetadataString(encFolder, "folder:f2") }
            assertTrue(wrongAadResult.isFailure)

            val plainText = "Hello Vault!\nLine 2 edited content.".repeat(300)
            val encFile = tempFolder.newFile("note.enc")
            val written = unlocked.encryptStreamToFile(
                ByteArrayInputStream(plainText.toByteArray(Charsets.UTF_8)),
                encFile,
                "item-001",
            )
            assertEquals(plainText.toByteArray(Charsets.UTF_8).size.toLong(), written)

            val decryptedOut = ByteArrayOutputStream()
            unlocked.decryptToStream(encFile, "item-001", decryptedOut)
            assertEquals(plainText, String(decryptedOut.toByteArray(), Charsets.UTF_8))

            // Tampering with ciphertext must fail authenticated streaming decryption.
            val rawBytes = encFile.readBytes()
            rawBytes[rawBytes.lastIndex - 4] = (rawBytes[rawBytes.lastIndex - 4].toInt() xor 0x55).toByte()
            encFile.writeBytes(rawBytes)
            val tamperedResult = runCatching {
                unlocked.decryptToStream(encFile, "item-001", ByteArrayOutputStream())
            }
            assertTrue(tamperedResult.isFailure && tamperedResult.exceptionOrNull() is IOException)
        }
        assertTrue(session.closed)
    }

    @Test
    fun autoLockDefaultOneHourAndBackgroundContinueTimerPolicy() {
        val defaults = SafeBoxSettings()
        assertEquals(1, defaults.autoLockHours)
        assertFalse(defaults.lockOnBackground)

        val deadline1h = SafeBoxPolicy.computeAutoLockDeadlineMs(unlockedAtElapsedMs = 10_000L, autoLockHours = 1)
        assertEquals(3_610_000L, deadline1h)
        assertFalse(SafeBoxPolicy.isAutoLockExpired(3_609_999L, deadline1h))
        assertTrue(SafeBoxPolicy.isAutoLockExpired(3_610_000L, deadline1h))

        val appSettings = AppSettings()
        val updatedHours = SettingsEdit.SafeBoxAutoLockHours(6).applyTo(appSettings)!!
        assertEquals(6, updatedHours.safeBox.autoLockHours)
        val updatedBg = SettingsEdit.SafeBoxLockOnBackground(true).applyTo(updatedHours)!!
        assertTrue(updatedBg.safeBox.lockOnBackground)

        // When lockOnBackground is false, backgrounding keeps timer counting down without immediate lock.
        assertFalse(SafeBoxPolicy.shouldLockOnBackground(lockOnBackgroundSetting = false, systemPickerInFlight = false))
        // When lockOnBackground is true, backgrounding locks immediately unless SAF system picker is in flight.
        assertTrue(SafeBoxPolicy.shouldLockOnBackground(lockOnBackgroundSetting = true, systemPickerInFlight = false))
        assertFalse(SafeBoxPolicy.shouldLockOnBackground(lockOnBackgroundSetting = true, systemPickerInFlight = true))
    }

    @Test
    fun paginationAndDocxClassificationAndPreviewWork() {
        val items = (1..25).map { "item-$it" }
        assertEquals(3, SafeBoxPolicy.totalPages(items.size, 10))
        assertEquals((1..10).map { "item-$it" }, SafeBoxPolicy.slicePage(items, 0, 10))
        assertEquals((11..20).map { "item-$it" }, SafeBoxPolicy.slicePage(items, 1, 10))
        assertEquals((21..25).map { "item-$it" }, SafeBoxPolicy.slicePage(items, 2, 10))

        assertEquals(SafeBoxFileCategory.TEXT, SafeBoxPolicy.classifyFile("notes.txt"))
        assertEquals(SafeBoxFileCategory.DOCX, SafeBoxPolicy.classifyFile("report.docx"))
        assertEquals(SafeBoxFileCategory.VIDEO, SafeBoxPolicy.classifyFile("clip.mp4"))
        assertEquals(SafeBoxFileCategory.IMAGE, SafeBoxPolicy.classifyFile("photo.png"))
        assertEquals(SafeBoxFileCategory.OTHER, SafeBoxPolicy.classifyFile("archive.7z"))

        val docxBytes = ByteArrayOutputStream().also { baos ->
            ZipOutputStream(baos).use { zos ->
                zos.putNextEntry(ZipEntry("word/document.xml"))
                val xml = """
                    <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                    <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                      <w:body>
                        <w:p><w:r><w:t>First vault paragraph</w:t></w:r></w:p>
                        <w:p><w:r><w:t>Second vault paragraph</w:t></w:r></w:p>
                      </w:body>
                    </w:document>
                """.trimIndent()
                zos.write(xml.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }.toByteArray()

        val extracted = SafeBoxPolicy.extractDocxPreviewText(ByteArrayInputStream(docxBytes))
        assertEquals("First vault paragraph\nSecond vault paragraph", extracted)
    }

    @Test
    fun safeBoxResourceStringsHaveExactLocaleParity() {
        val mainDir = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        fun parse(locale: String): Map<String, String> {
            val factory = DocumentBuilderFactory.newInstance().apply {
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            }
            val nodes = factory.newDocumentBuilder()
                .parse(File(mainDir, "res/$locale/safebox.xml"))
                .getElementsByTagName("string")
            return (0 until nodes.length).associate { idx ->
                val node = nodes.item(idx)
                node.attributes.getNamedItem("name").nodeValue to node.textContent
            }
        }
        val en = parse("values")
        val zh = parse("values-zh-rCN")
        assertEquals(en.keys, zh.keys)
        assertTrue(zh.getValue("sbox_setup_warning").contains("永久"))
        assertTrue(LibraryExportDestination.SAFEBOX in LibraryExportDestination.entries)
        assertTrue(zh.getValue("sbox_lib_export_safebox_note").contains("根目录"))
    }
}
