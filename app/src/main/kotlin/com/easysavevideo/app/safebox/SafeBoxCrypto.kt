package com.easysavevideo.app.safebox

import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.StreamingAead
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.streamingaead.PredefinedStreamingAeadParameters
import com.google.crypto.tink.streamingaead.StreamingAeadConfig
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Locale
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

internal enum class SafeBoxFileCategory {
    TEXT,
    DOCX,
    VIDEO,
    IMAGE,
    OTHER,
}

internal object SafeBoxPolicy {
    const val MIN_PASSWORD_LENGTH = 6
    const val DEFAULT_AUTO_LOCK_HOURS = 1
    const val MIN_AUTO_LOCK_HOURS = 1
    const val MAX_AUTO_LOCK_HOURS = 720
    const val MIN_SPLIT_RATIO = 0.22f
    const val MAX_SPLIT_RATIO = 0.65f
    const val DEFAULT_SPLIT_RATIO = 0.35f
    val PAGE_SIZE_OPTIONS = listOf(10, 20, 30)

    private val EDITABLE_TEXT_EXTENSIONS = setOf(
        "txt", "md", "markdown", "log", "csv", "tsv", "json", "xml",
        "html", "htm", "ini", "conf", "cfg", "yaml", "yml", "properties",
        "kt", "java", "py", "js", "ts", "css", "sql", "sh",
    )
    private val VIDEO_EXTENSIONS = setOf("mp4", "m4v", "mkv", "webm", "mov", "3gp", "avi")
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp")

    fun validateSetupPassword(password: String, confirm: String): SetupPasswordValidation {
        if (password.length < MIN_PASSWORD_LENGTH) return SetupPasswordValidation.TOO_SHORT
        if (password != confirm) return SetupPasswordValidation.MISMATCH
        return SetupPasswordValidation.OK
    }

    enum class SetupPasswordValidation { OK, TOO_SHORT, MISMATCH }

    fun extractExtension(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        if (dot <= 0 || dot == fileName.lastIndex) return ""
        return fileName.substring(dot + 1).lowercase(Locale.ROOT)
    }

    fun classifyFile(fileName: String, mimeType: String? = null): SafeBoxFileCategory {
        val ext = extractExtension(fileName)
        return when {
            ext in EDITABLE_TEXT_EXTENSIONS -> SafeBoxFileCategory.TEXT
            ext == "docx" -> SafeBoxFileCategory.DOCX
            ext in VIDEO_EXTENSIONS || mimeType?.startsWith("video/") == true -> SafeBoxFileCategory.VIDEO
            ext in IMAGE_EXTENSIONS || mimeType?.startsWith("image/") == true -> SafeBoxFileCategory.IMAGE
            mimeType?.startsWith("text/") == true -> SafeBoxFileCategory.TEXT
            else -> SafeBoxFileCategory.OTHER
        }
    }

    fun computeAutoLockDeadlineMs(unlockedAtElapsedMs: Long, autoLockHours: Int): Long {
        val safeHours = autoLockHours.coerceIn(MIN_AUTO_LOCK_HOURS, MAX_AUTO_LOCK_HOURS).toLong()
        val durationMs = safeHours * 3_600_000L
        return if (Long.MAX_VALUE - unlockedAtElapsedMs < durationMs) Long.MAX_VALUE else unlockedAtElapsedMs + durationMs
    }

    fun isAutoLockExpired(nowElapsedMs: Long, deadlineElapsedMs: Long): Boolean =
        nowElapsedMs >= deadlineElapsedMs

    fun shouldLockOnBackground(lockOnBackgroundSetting: Boolean, systemPickerInFlight: Boolean): Boolean =
        lockOnBackgroundSetting && !systemPickerInFlight

    fun totalPages(totalCount: Int, pageSize: Int): Int {
        val safeSize = pageSize.coerceAtLeast(1)
        return if (totalCount <= 0) 1 else ((totalCount - 1) / safeSize) + 1
    }

    fun <T> slicePage(items: List<T>, pageIndex: Int, pageSize: Int): List<T> {
        if (items.isEmpty()) return emptyList()
        val safeSize = pageSize.coerceAtLeast(1)
        val totalP = totalPages(items.size, safeSize)
        val clampedPage = pageIndex.coerceIn(0, totalP - 1)
        val start = clampedPage * safeSize
        if (start >= items.size) return emptyList()
        return items.subList(start, minOf(items.size, start + safeSize))
    }

    fun formatRemainingMillis(remainingMs: Long): String {
        val totalSec = (remainingMs.coerceAtLeast(0L) + 999L) / 1_000L
        val hours = totalSec / 3600L
        val minutes = (totalSec % 3600L) / 60L
        val seconds = totalSec % 60L
        return if (hours > 0L) {
            String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
        }
    }

    fun extractDocxPreviewText(docxStream: InputStream, maxChars: Int = 200_000): String {
        ZipInputStream(docxStream).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                if (entry.name == "word/document.xml") {
                    val xmlBytes = readBoundedBytes(zis, 8 * 1024 * 1024)
                    return parseWordDocumentXml(xmlBytes, maxChars)
                }
            }
        }
        return ""
    }

    private fun parseWordDocumentXml(xmlBytes: ByteArray, maxChars: Int): String {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
        val sb = StringBuilder()
        fun walk(node: Node) {
            if (sb.length >= maxChars) return
            val local = node.localName ?: node.nodeName.substringAfterLast(':')
            when (node.nodeType) {
                Node.ELEMENT_NODE -> {
                    when (local) {
                        "tab" -> sb.append('\t')
                        "br", "cr" -> sb.append('\n')
                        "t" -> {
                            val txt = node.textContent
                            if (!txt.isNullOrEmpty()) sb.append(txt)
                            return
                        }
                    }
                    var child = node.firstChild
                    while (child != null && sb.length < maxChars) {
                        walk(child)
                        child = child.nextSibling
                    }
                    if (local == "p" && sb.isNotEmpty() && sb.last() != '\n') {
                        sb.append('\n')
                    }
                }
                Node.DOCUMENT_NODE -> {
                    var child = node.firstChild
                    while (child != null && sb.length < maxChars) {
                        walk(child)
                        child = child.nextSibling
                    }
                }
            }
        }
        walk(doc)
        return sb.toString().trim()
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (total < maxBytes) {
            val n = input.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }
}

internal class SafeBoxUnlockedSession(
    private val metadataKeyBytes: ByteArray,
    private val streamingAead: StreamingAead,
    val unlockedAtElapsedMs: Long,
) : AutoCloseable {
    @Volatile var closed = false
        private set

    private val random = SecureRandom()

    fun encryptBinary(plainBytes: ByteArray, aadTag: String): ByteArray {
        check(!closed) { "SAFEBOX_SESSION_LOCKED" }
        val iv = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(metadataKeyBytes, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aadTag.toByteArray(Charsets.UTF_8))
        val ct = cipher.doFinal(plainBytes)
        return iv + ct
    }

    fun decryptBinary(cipherBlob: ByteArray, aadTag: String): ByteArray {
        check(!closed) { "SAFEBOX_SESSION_LOCKED" }
        require(cipherBlob.size > 12 + 16) { "INVALID_METADATA_BLOB" }
        val iv = cipherBlob.copyOfRange(0, 12)
        val ct = cipherBlob.copyOfRange(12, cipherBlob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(metadataKeyBytes, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aadTag.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(ct)
    }

    fun encryptMetadataString(plainText: String, aadTag: String): ByteArray =
        encryptBinary(plainText.toByteArray(Charsets.UTF_8), aadTag)

    fun decryptMetadataString(cipherBlob: ByteArray, aadTag: String): String =
        String(decryptBinary(cipherBlob, aadTag), Charsets.UTF_8)

    fun encryptStreamToFile(plainInput: InputStream, destEncFile: File, itemId: String): Long {
        check(!closed) { "SAFEBOX_SESSION_LOCKED" }
        val aad = ("sbox-blob-v1:$itemId").toByteArray(Charsets.UTF_8)
        var totalPlainBytes = 0L
        FileOutputStream(destEncFile).use { fos ->
            val nonClosingOut = object : OutputStream() {
                override fun write(b: Int) = fos.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) = fos.write(b, off, len)
                override fun flush() = fos.flush()
                override fun close() = fos.flush()
            }
            streamingAead.newEncryptingStream(nonClosingOut, aad).use { encOut ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = plainInput.read(buf)
                    if (n <= 0) break
                    encOut.write(buf, 0, n)
                    totalPlainBytes += n
                }
            }
            fos.fd.sync()
        }
        return totalPlainBytes
    }

    fun openDecryptingStream(encFile: File, itemId: String): InputStream {
        check(!closed) { "SAFEBOX_SESSION_LOCKED" }
        val aad = ("sbox-blob-v1:$itemId").toByteArray(Charsets.UTF_8)
        return streamingAead.newDecryptingStream(FileInputStream(encFile), aad)
    }

    fun decryptToStream(encFile: File, itemId: String, plainOut: OutputStream) {
        openDecryptingStream(encFile, itemId).use { decIn ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = decIn.read(buf)
                if (n <= 0) break
                plainOut.write(buf, 0, n)
            }
            plainOut.flush()
        }
    }

    override fun close() {
        closed = true
        metadataKeyBytes.fill(0)
    }
}

internal object SafeBoxCrypto {
    private const val FORMAT_MAGIC = 0x53425831 // "SBX1"
    private const val PBKDF2_ITERATIONS = 120_000
    private const val SALT_BYTES = 16
    private const val KEYSET_AAD = "esv-safebox-keyset-v1"
    private const val META_WRAP_AAD = "esv-safebox-meta-v1"

    private fun tinkConfig(): com.google.crypto.tink.Configuration {
        StreamingAeadConfig.register()
        return RegistryConfiguration.get()
    }

    fun createSealedMasterEnvelope(password: CharArray): ByteArray {
        require(password.size >= SafeBoxPolicy.MIN_PASSWORD_LENGTH) { "PASSWORD_TOO_SHORT" }
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val kekBytes = deriveKek(password, salt)
        val metadataKey = ByteArray(32).also(random::nextBytes)
        try {
            val wrapperAead = JcaGcmAead(kekBytes)
            val wrappedMeta = wrapperAead.encrypt(metadataKey, META_WRAP_AAD.toByteArray(Charsets.UTF_8))
            val conf = tinkConfig()
            val streamingHandle = KeysetHandle.generateNew(PredefinedStreamingAeadParameters.AES256_GCM_HKDF_1MB)
            val wrappedStreaming = TinkProtoKeysetFormat.serializeEncryptedKeyset(
                streamingHandle,
                wrapperAead,
                KEYSET_AAD.toByteArray(Charsets.UTF_8),
                conf,
            )
            val out = ByteArrayOutputStream()
            DataOutputStream(out).use { dos ->
                dos.writeInt(FORMAT_MAGIC)
                dos.writeInt(PBKDF2_ITERATIONS)
                dos.writeInt(salt.size)
                dos.write(salt)
                dos.writeInt(wrappedMeta.size)
                dos.write(wrappedMeta)
                dos.writeInt(wrappedStreaming.size)
                dos.write(wrappedStreaming)
            }
            return out.toByteArray()
        } finally {
            kekBytes.fill(0)
            metadataKey.fill(0)
        }
    }

    fun openSealedMasterEnvelope(
        envelopeBytes: ByteArray,
        password: CharArray,
        nowElapsedMs: Long,
    ): SafeBoxUnlockedSession? {
        if (password.size < SafeBoxPolicy.MIN_PASSWORD_LENGTH) return null
        var kekBytes: ByteArray? = null
        try {
            DataInputStream(ByteArrayInputStream(envelopeBytes)).use { dis ->
                val magic = dis.readInt()
                if (magic != FORMAT_MAGIC) return null
                val iterations = dis.readInt()
                if (iterations !in 10_000..1_000_000) return null
                val saltLen = dis.readInt()
                if (saltLen !in 16..64) return null
                val salt = ByteArray(saltLen).also(dis::readFully)
                val metaLen = dis.readInt()
                if (metaLen !in 28..512) return null
                val wrappedMeta = ByteArray(metaLen).also(dis::readFully)
                val streamLen = dis.readInt()
                if (streamLen !in 28..16_384) return null
                val wrappedStreaming = ByteArray(streamLen).also(dis::readFully)

                kekBytes = deriveKek(password, salt, iterations)
                val wrapperAead = JcaGcmAead(kekBytes!!)
                val metadataKey = wrapperAead.decrypt(wrappedMeta, META_WRAP_AAD.toByteArray(Charsets.UTF_8))
                val conf = tinkConfig()
                val streamingHandle = TinkProtoKeysetFormat.parseEncryptedKeyset(
                    wrappedStreaming,
                    wrapperAead,
                    KEYSET_AAD.toByteArray(Charsets.UTF_8),
                    conf,
                )
                val streamingAead = streamingHandle.getPrimitive(conf, StreamingAead::class.java)
                return SafeBoxUnlockedSession(
                    metadataKeyBytes = metadataKey,
                    streamingAead = streamingAead,
                    unlockedAtElapsedMs = nowElapsedMs,
                )
            }
        } catch (_: Throwable) {
            return null
        } finally {
            kekBytes?.fill(0)
        }
    }

    private fun deriveKek(password: CharArray, salt: ByteArray, iterations: Int = PBKDF2_ITERATIONS): ByteArray {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    private class JcaGcmAead(private val keyBytes: ByteArray) : Aead {
        private val random = SecureRandom()

        override fun encrypt(plaintext: ByteArray, associatedData: ByteArray?): ByteArray {
            val iv = ByteArray(12).also(random::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            if (associatedData != null && associatedData.isNotEmpty()) cipher.updateAAD(associatedData)
            return iv + cipher.doFinal(plaintext)
        }

        override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray?): ByteArray {
            if (ciphertext.size < 28) throw GeneralSecurityException("ciphertext too short")
            val iv = ciphertext.copyOfRange(0, 12)
            val body = ciphertext.copyOfRange(12, ciphertext.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            if (associatedData != null && associatedData.isNotEmpty()) cipher.updateAAD(associatedData)
            return cipher.doFinal(body)
        }
    }
}
