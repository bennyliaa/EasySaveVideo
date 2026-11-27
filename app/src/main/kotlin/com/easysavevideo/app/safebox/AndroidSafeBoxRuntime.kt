package com.easysavevideo.app.safebox

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.AtomicFile
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.easysavevideo.app.R
import com.easysavevideo.app.diagnostics.SensitiveLogSanitizer
import com.easysavevideo.app.save.storage.AndroidSaveStorage
import com.easysavevideo.core.model.SafeBoxSettings
import com.easysavevideo.library.ConfirmedDeleteRequest
import com.easysavevideo.library.LibraryRepository
import com.easysavevideo.library.MediaItem
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

enum class SafeBoxAuthPhase {
    LOADING,
    SETUP_REQUIRED,
    LOCKED,
    UNLOCKED,
}

data class SafeBoxTextEditorState(
    val itemId: String,
    val fileName: String,
    val content: String,
    val editing: Boolean = false,
)

data class SafeBoxDocxPreviewState(
    val itemId: String,
    val fileName: String,
    val extractedText: String,
)

data class SafeBoxMediaPreviewState(
    val itemId: String,
    val fileName: String,
    val isVideo: Boolean,
    val tempPlainPath: String,
    val sizeBytes: Long = 0L,
    val durationMs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val updatedAtMs: Long = 0L,
    val playlistIndex: Int = 0,
    val playlistCount: Int = 1,
)

private data class ProbedVideoMeta(
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val jpegThumbBytes: ByteArray?,
)

data class SafeBoxUiState(
    val phase: SafeBoxAuthPhase = SafeBoxAuthPhase.LOADING,
    val busy: Boolean = false,
    val authErrorRes: Int? = null,
    val autoLockRemainingMs: Long = 0L,
    val selectedFolderId: String? = null,
    val allFolders: List<SafeBoxFolderItem> = emptyList(),
    val folderPage: Int = 0,
    val folderPageSize: Int = 10,
    val allFilesInFolder: List<SafeBoxFileItem> = emptyList(),
    val filePage: Int = 0,
    val filePageSize: Int = 10,
    val openTextEditor: SafeBoxTextEditorState? = null,
    val openDocxPreview: SafeBoxDocxPreviewState? = null,
    val openMediaPreview: SafeBoxMediaPreviewState? = null,
    val pendingToast: String? = null,
    val pendingRootExportCount: Int = 0,
    val pendingExportRequestId: String? = null,
    val libraryRefreshGeneration: Int = 0,
) {
    internal val pagedFolders: List<SafeBoxFolderItem>
        get() = SafeBoxPolicy.slicePage(allFolders, folderPage, folderPageSize)

    internal val folderTotalPages: Int
        get() = SafeBoxPolicy.totalPages(allFolders.size, folderPageSize)

    internal val pagedFiles: List<SafeBoxFileItem>
        get() = SafeBoxPolicy.slicePage(allFilesInFolder, filePage, filePageSize)

    internal val fileTotalPages: Int
        get() = SafeBoxPolicy.totalPages(allFilesInFolder.size, filePageSize)
}

class AndroidSafeBoxRuntime(
    context: Context,
    private val saveStorage: AndroidSaveStorage,
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = appContext.getSharedPreferences("safebox_ui_prefs", Context.MODE_PRIVATE)
    private val rootDir = File(appContext.noBackupFilesDir.canonicalFile, "safebox_v1").apply { mkdirs() }
    private val blobsDir = File(rootDir, "blobs").apply { mkdirs() }
    private val previewCacheDir = File(rootDir, "preview_cache").apply { mkdirs() }
    private val masterFile = AtomicFile(File(rootDir, "safebox_master.bin"))
    private val database = SafeBoxDatabase(appContext, File(rootDir, "safebox.db"))

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "esv-safebox-io").apply { isDaemon = true }
    }
    private data class CachedSafeBoxThumb(val image: ImageBitmap, val byteCount: Int)
    private val thumbThreadSeq = java.util.concurrent.atomic.AtomicInteger(1)
    private val thumbExecutor = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "esv-safebox-thumb-${thumbThreadSeq.getAndIncrement()}").apply { isDaemon = true }
    }
    // 28 MiB byte-bounded LRU (~250 thumbnails at 320x180 RGB_565); promotes recently watched/imported items.
    private val thumbnailCache = object : LruCache<String, CachedSafeBoxThumb>(28 * 1024 * 1024) {
        override fun sizeOf(key: String, value: CachedSafeBoxThumb): Int = value.byteCount.coerceAtLeast(1)
    }
    private val inFlightThumbIds = ConcurrentHashMap.newKeySet<String>()
    private val probedMissingThumbIds = ConcurrentHashMap.newKeySet<String>()

    @Volatile private var unlockedSession: SafeBoxUnlockedSession? = null
    @Volatile private var autoLockDeadlineElapsedMs: Long = 0L
    @Volatile private var configuredSettings: SafeBoxSettings = SafeBoxSettings()
    @Volatile private var pendingRootExports: List<MediaItem> = emptyList()
    @Volatile private var pendingRootExportCtx: Context? = null
    @Volatile var systemPickerInFlight: Boolean = false
    @Volatile private var closed = false

    var state by mutableStateOf(
        SafeBoxUiState(
            phase = SafeBoxAuthPhase.LOADING,
            folderPageSize = prefs.getInt("folder_page_size", 10).let { if (it in SafeBoxPolicy.PAGE_SIZE_OPTIONS) it else 10 },
            filePageSize = prefs.getInt("file_page_size", 10).let { if (it in SafeBoxPolicy.PAGE_SIZE_OPTIONS) it else 10 },
        ),
    )
        private set

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (closed) return
            val sess = unlockedSession ?: return
            if (sess.closed) return
            val now = SystemClock.elapsedRealtime()
            val deadline = autoLockDeadlineElapsedMs
            if (SafeBoxPolicy.isAutoLockExpired(now, deadline)) {
                lockNow()
            } else {
                state = state.copy(autoLockRemainingMs = (deadline - now).coerceAtLeast(0L))
                mainHandler.postDelayed(this, 1_000L)
            }
        }
    }

    init {
        ioExecutor.execute {
            clearPreviewCacheFiles()
            val exists = masterFile.baseFile.isFile && masterFile.baseFile.length() > 32L
            mainHandler.post {
                if (!closed) {
                    state = state.copy(
                        phase = if (exists) SafeBoxAuthPhase.LOCKED else SafeBoxAuthPhase.SETUP_REQUIRED,
                    )
                }
            }
        }
    }

    fun consumeToast(): String? {
        val t = state.pendingToast ?: return null
        state = state.copy(pendingToast = null)
        return t
    }

    fun requestExportFromPlayer(itemId: String) {
        state = state.copy(pendingExportRequestId = itemId)
    }

    fun consumeExportRequest(): String? {
        val id = state.pendingExportRequestId ?: return null
        state = state.copy(pendingExportRequestId = null)
        return id
    }

    fun clearAuthError() {
        if (state.authErrorRes != null) {
            state = state.copy(authErrorRes = null)
        }
    }

    fun applySettings(next: SafeBoxSettings) {
        configuredSettings = next
        val sess = unlockedSession ?: return
        if (sess.closed) return
        val newDeadline = SafeBoxPolicy.computeAutoLockDeadlineMs(sess.unlockedAtElapsedMs, next.autoLockHours)
        autoLockDeadlineElapsedMs = newDeadline
        val now = SystemClock.elapsedRealtime()
        if (SafeBoxPolicy.isAutoLockExpired(now, newDeadline)) {
            lockNow()
        } else {
            state = state.copy(autoLockRemainingMs = (newDeadline - now).coerceAtLeast(0L))
        }
    }

    fun onAppBackgrounded() {
        if (SafeBoxPolicy.shouldLockOnBackground(configuredSettings.lockOnBackground, systemPickerInFlight)) {
            lockNow()
        }
    }

    fun onAppForegrounded() {
        val sess = unlockedSession ?: return
        val now = SystemClock.elapsedRealtime()
        if (sess.closed || SafeBoxPolicy.isAutoLockExpired(now, autoLockDeadlineElapsedMs)) {
            lockNow()
        } else {
            mainHandler.removeCallbacks(tickRunnable)
            mainHandler.post(tickRunnable)
        }
    }

    fun onAppExited() {
        lockNow()
    }

    fun lockNow() {
        mainHandler.removeCallbacks(tickRunnable)
        val prev = unlockedSession
        unlockedSession = null
        autoLockDeadlineElapsedMs = 0L
        prev?.close()
        synchronized(thumbnailCache) { thumbnailCache.evictAll() }
        inFlightThumbIds.clear()
        probedMissingThumbIds.clear()
        val hasMaster = masterFile.baseFile.isFile && masterFile.baseFile.length() > 32L
        state = state.copy(
            phase = if (hasMaster) SafeBoxAuthPhase.LOCKED else SafeBoxAuthPhase.SETUP_REQUIRED,
            busy = false,
            authErrorRes = null,
            autoLockRemainingMs = 0L,
            allFolders = emptyList(),
            allFilesInFolder = emptyList(),
            openTextEditor = null,
            openDocxPreview = null,
            openMediaPreview = null,
        )
        ioExecutor.execute { clearPreviewCacheFiles() }
    }

    fun setupPassword(password: String, confirm: String, rootLabel: String) {
        if (state.busy) return
        when (SafeBoxPolicy.validateSetupPassword(password, confirm)) {
            SafeBoxPolicy.SetupPasswordValidation.TOO_SHORT -> {
                state = state.copy(authErrorRes = R.string.sbox_err_too_short)
                return
            }
            SafeBoxPolicy.SetupPasswordValidation.MISMATCH -> {
                state = state.copy(authErrorRes = R.string.sbox_err_mismatch)
                return
            }
            SafeBoxPolicy.SetupPasswordValidation.OK -> Unit
        }
        state = state.copy(busy = true, authErrorRes = null)
        val chars = password.toCharArray()
        ioExecutor.execute {
            try {
                val envelope = SafeBoxCrypto.createSealedMasterEnvelope(chars.copyOf())
                val stream = masterFile.startWrite()
                try {
                    stream.write(envelope)
                    masterFile.finishWrite(stream)
                } catch (err: Throwable) {
                    masterFile.failWrite(stream)
                    throw err
                }
                val nowElapsed = SystemClock.elapsedRealtime()
                val session = SafeBoxCrypto.openSealedMasterEnvelope(envelope, chars.copyOf(), nowElapsed)
                    ?: throw IllegalStateException("unwrap failed")
                val folders = database.listFolders(session, rootLabel)
                val files = database.listFilesInFolder(session, null)
                mainHandler.post {
                    if (closed) {
                        session.close()
                        return@post
                    }
                    installUnlockedSession(session, folders, files, selectedFolder = null, rootLabel = rootLabel)
                }
            } catch (err: Throwable) {
                android.util.Log.w("ESVSafeBox", SensitiveLogSanitizer.redact("setupPassword failed: ${err.javaClass.simpleName}"))
                mainHandler.post {
                    if (!closed) state = state.copy(busy = false, authErrorRes = R.string.sbox_err_op_failed)
                }
            } finally {
                chars.fill('\u0000')
            }
        }
    }

    fun unlock(password: String, rootLabel: String) {
        if (state.busy) return
        if (password.length < SafeBoxPolicy.MIN_PASSWORD_LENGTH) {
            state = state.copy(authErrorRes = R.string.sbox_err_wrong_password)
            return
        }
        state = state.copy(busy = true, authErrorRes = null)
        val chars = password.toCharArray()
        ioExecutor.execute {
            try {
                if (!masterFile.baseFile.isFile) {
                    mainHandler.post {
                        if (!closed) state = state.copy(phase = SafeBoxAuthPhase.SETUP_REQUIRED, busy = false)
                    }
                    return@execute
                }
                val envelope = masterFile.readFully()
                val nowElapsed = SystemClock.elapsedRealtime()
                val session = SafeBoxCrypto.openSealedMasterEnvelope(envelope, chars, nowElapsed)
                if (session == null) {
                    mainHandler.post {
                        if (!closed) state = state.copy(busy = false, authErrorRes = R.string.sbox_err_wrong_password)
                    }
                    return@execute
                }
                val folders = database.listFolders(session, rootLabel)
                val files = database.listFilesInFolder(session, null)
                mainHandler.post {
                    if (closed) {
                        session.close()
                        return@post
                    }
                    installUnlockedSession(session, folders, files, selectedFolder = null, rootLabel = rootLabel)
                }
            } catch (_: Throwable) {
                mainHandler.post {
                    if (!closed) state = state.copy(busy = false, authErrorRes = R.string.sbox_err_wrong_password)
                }
            } finally {
                chars.fill('\u0000')
            }
        }
    }

    private fun installUnlockedSession(
        session: SafeBoxUnlockedSession,
        folders: List<SafeBoxFolderItem>,
        files: List<SafeBoxFileItem>,
        selectedFolder: String?,
        rootLabel: String,
    ) {
        unlockedSession?.close()
        unlockedSession = session
        val deadline = SafeBoxPolicy.computeAutoLockDeadlineMs(session.unlockedAtElapsedMs, configuredSettings.autoLockHours)
        autoLockDeadlineElapsedMs = deadline
        val remaining = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        val queued = pendingRootExports
        val queuedCtx = pendingRootExportCtx ?: appContext
        pendingRootExports = emptyList()
        pendingRootExportCtx = null
        state = state.copy(
            phase = SafeBoxAuthPhase.UNLOCKED,
            busy = queued.isNotEmpty(),
            authErrorRes = null,
            autoLockRemainingMs = remaining,
            selectedFolderId = if (queued.isNotEmpty()) null else selectedFolder,
            allFolders = folders,
            folderPage = 0,
            allFilesInFolder = files,
            filePage = 0,
            pendingRootExportCount = 0,
        )
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.postDelayed(tickRunnable, 1_000L)
        if (queued.isNotEmpty()) {
            exportFromMediaLibraryToRoot(queued, rootLabel, queuedCtx)
        }
    }

    fun selectFolder(folderId: String?, rootLabel: String) {
        val session = unlockedSession ?: return
        if (session.closed || state.busy) return
        ioExecutor.execute {
            runCatching {
                val folders = database.listFolders(session, rootLabel)
                val files = database.listFilesInFolder(session, folderId)
                mainHandler.post {
                    if (!closed && unlockedSession === session) {
                        state = state.copy(
                            selectedFolderId = folderId,
                            allFolders = folders,
                            allFilesInFolder = files,
                            filePage = 0,
                        )
                    }
                }
            }
        }
    }

    fun setFolderPage(page: Int) {
        val clamped = page.coerceIn(0, (state.folderTotalPages - 1).coerceAtLeast(0))
        state = state.copy(folderPage = clamped)
    }

    fun setFolderPageSize(size: Int) {
        if (size !in SafeBoxPolicy.PAGE_SIZE_OPTIONS) return
        prefs.edit().putInt("folder_page_size", size).apply()
        state = state.copy(folderPageSize = size, folderPage = 0)
    }

    fun setFilePage(page: Int) {
        val clamped = page.coerceIn(0, (state.fileTotalPages - 1).coerceAtLeast(0))
        state = state.copy(filePage = clamped)
    }

    fun setFilePageSize(size: Int) {
        if (size !in SafeBoxPolicy.PAGE_SIZE_OPTIONS) return
        prefs.edit().putInt("file_page_size", size).apply()
        state = state.copy(filePageSize = size, filePage = 0)
    }

    fun createFolder(rawName: String, rootLabel: String, onDone: (Int?) -> Unit) {
        val session = unlockedSession ?: return
        val name = rawName.trim()
        if (name.isEmpty()) {
            onDone(R.string.sbox_err_name_empty)
            return
        }
        if (state.allFolders.any { it.name.equals(name, ignoreCase = true) }) {
            onDone(R.string.sbox_err_name_exists)
            return
        }
        ioExecutor.execute {
            try {
                val newId = UUID.randomUUID().toString()
                database.insertFolder(session, newId, name, System.currentTimeMillis())
                val folders = database.listFolders(session, rootLabel)
                val files = database.listFilesInFolder(session, newId)
                mainHandler.post {
                    if (!closed && unlockedSession === session) {
                        val idx = folders.indexOfFirst { it.folderId == newId }.coerceAtLeast(0)
                        val targetPage = idx / state.folderPageSize.coerceAtLeast(1)
                        state = state.copy(
                            selectedFolderId = newId,
                            allFolders = folders,
                            folderPage = targetPage,
                            allFilesInFolder = files,
                            filePage = 0,
                        )
                        onDone(null)
                    }
                }
            } catch (_: Throwable) {
                mainHandler.post { onDone(R.string.sbox_err_op_failed) }
            }
        }
    }

    fun renameFolder(folderId: String, rawNewName: String, rootLabel: String, onDone: (Int?) -> Unit) {
        val session = unlockedSession ?: return
        val name = rawNewName.trim()
        if (name.isEmpty()) {
            onDone(R.string.sbox_err_name_empty)
            return
        }
        if (state.allFolders.any { it.folderId != folderId && it.name.equals(name, ignoreCase = true) }) {
            onDone(R.string.sbox_err_name_exists)
            return
        }
        ioExecutor.execute {
            try {
                database.renameFolder(session, folderId, name)
                val folders = database.listFolders(session, rootLabel)
                mainHandler.post {
                    if (!closed && unlockedSession === session) {
                        state = state.copy(allFolders = folders)
                        onDone(null)
                    }
                }
            } catch (_: Throwable) {
                mainHandler.post { onDone(R.string.sbox_err_op_failed) }
            }
        }
    }

    fun deleteFolder(folderId: String, rootLabel: String, localizedCtx: Context) {
        val session = unlockedSession ?: return
        state = state.copy(busy = true)
        ioExecutor.execute {
            try {
                val removedIds = database.deleteFolderAndReturnFileIds(folderId)
                removedIds.forEach { id -> runCatching { File(blobsDir, "$id.enc").delete() } }
                val nextSelected = if (state.selectedFolderId == folderId) null else state.selectedFolderId
                val folders = database.listFolders(session, rootLabel)
                val files = database.listFilesInFolder(session, nextSelected)
                val msg = localizedCtx.getString(R.string.sbox_toast_deleted, 1 + removedIds.size)
                mainHandler.post {
                    if (!closed && unlockedSession === session) {
                        state = state.copy(
                            busy = false,
                            selectedFolderId = nextSelected,
                            allFolders = folders,
                            folderPage = state.folderPage.coerceAtMost(SafeBoxPolicy.totalPages(folders.size, state.folderPageSize) - 1),
                            allFilesInFolder = files,
                            filePage = 0,
                            pendingToast = msg,
                        )
                    }
                }
            } catch (_: Throwable) {
                mainHandler.post {
                    if (!closed) state = state.copy(busy = false)
                }
            }
        }
    }

    fun createNewTextFile(rawFileName: String, content: String, rootLabel: String, localizedCtx: Context, onDone: (Int?) -> Unit) {
        val session = unlockedSession ?: return
        val base = rawFileName.trim()
        if (base.isEmpty()) {
            onDone(R.string.sbox_err_name_empty)
            return
        }
        val finalName = if (SafeBoxPolicy.extractExtension(base).isEmpty()) "$base.txt" else base
        val folderId = state.selectedFolderId
        if (state.allFilesInFolder.any { it.name.equals(finalName, ignoreCase = true) }) {
            onDone(R.string.sbox_err_name_exists)
            return
        }
        ioExecutor.execute {
            val itemId = UUID.randomUUID().toString()
            val blobFile = File(blobsDir, "$itemId.enc")
            try {
                val bytes = content.toByteArray(Charsets.UTF_8)
                val written = session.encryptStreamToFile(ByteArrayInputStream(bytes), blobFile, itemId)
                val now = System.currentTimeMillis()
                database.insertFile(
                    session = session,
                    itemId = itemId,
                    folderId = folderId,
                    name = finalName,
                    mimeType = "text/plain",
                    extension = SafeBoxPolicy.extractExtension(finalName),
                    sizeBytes = written,
                    nowMs = now,
                )
                refreshCatalogOnIo(session, folderId, rootLabel, localizedCtx.getString(R.string.sbox_text_saved))
                mainHandler.post { onDone(null) }
            } catch (_: Throwable) {
                runCatching { blobFile.delete() }
                mainHandler.post { onDone(R.string.sbox_err_op_failed) }
            }
        }
    }

    fun openFileViewer(item: SafeBoxFileItem) {
        val session = unlockedSession ?: return
        if (session.closed || state.busy) return
        val blobFile = File(blobsDir, "${item.itemId}.enc")
        if (!blobFile.isFile) return

        when (item.category) {
            SafeBoxFileCategory.TEXT -> {
                state = state.copy(busy = true)
                ioExecutor.execute {
                    try {
                        val out = ByteArrayOutputStream()
                        session.openDecryptingStream(blobFile, item.itemId).use { decIn ->
                            val buf = ByteArray(16 * 1024)
                            var total = 0
                            while (total < 2 * 1024 * 1024) {
                                val n = decIn.read(buf, 0, minOf(buf.size, 2 * 1024 * 1024 - total))
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                total += n
                            }
                        }
                        val text = String(out.toByteArray(), Charsets.UTF_8)
                        mainHandler.post {
                            if (!closed && unlockedSession === session) {
                                state = state.copy(
                                    busy = false,
                                    openTextEditor = SafeBoxTextEditorState(
                                        itemId = item.itemId,
                                        fileName = item.name,
                                        content = text,
                                        editing = false,
                                    ),
                                )
                            }
                        }
                    } catch (_: Throwable) {
                        mainHandler.post { if (!closed) state = state.copy(busy = false) }
                    }
                }
            }
            SafeBoxFileCategory.DOCX -> {
                state = state.copy(busy = true)
                ioExecutor.execute {
                    try {
                        val extracted = session.openDecryptingStream(blobFile, item.itemId).use { decIn ->
                            SafeBoxPolicy.extractDocxPreviewText(decIn)
                        }
                        mainHandler.post {
                            if (!closed && unlockedSession === session) {
                                state = state.copy(
                                    busy = false,
                                    openDocxPreview = SafeBoxDocxPreviewState(
                                        itemId = item.itemId,
                                        fileName = item.name,
                                        extractedText = extracted,
                                    ),
                                )
                            }
                        }
                    } catch (_: Throwable) {
                        mainHandler.post { if (!closed) state = state.copy(busy = false) }
                    }
                }
            }
            SafeBoxFileCategory.VIDEO, SafeBoxFileCategory.IMAGE -> {
                if (item.category == SafeBoxFileCategory.VIDEO) {
                    synchronized(thumbnailCache) { thumbnailCache.get(item.itemId) }
                }
                val videoPlaylist = state.allFilesInFolder.filter { it.category == SafeBoxFileCategory.VIDEO }
                val pIdx = videoPlaylist.indexOfFirst { it.itemId == item.itemId }.coerceAtLeast(0)
                val pCount = videoPlaylist.size.coerceAtLeast(1)
                state = state.copy(busy = true)
                ioExecutor.execute {
                    clearPreviewCacheFiles()
                    val ext = item.extension.ifEmpty { if (item.category == SafeBoxFileCategory.VIDEO) "mp4" else "jpg" }
                    val tempPlain = File(previewCacheDir, "prev-${UUID.randomUUID()}.$ext")
                    try {
                        FileOutputStream(tempPlain).use { fos ->
                            session.decryptToStream(blobFile, item.itemId, fos)
                            fos.fd.sync()
                        }
                        mainHandler.post {
                            if (!closed && unlockedSession === session) {
                                state = state.copy(
                                    busy = false,
                                    openMediaPreview = SafeBoxMediaPreviewState(
                                        itemId = item.itemId,
                                        fileName = item.name,
                                        isVideo = item.category == SafeBoxFileCategory.VIDEO,
                                        tempPlainPath = tempPlain.absolutePath,
                                        sizeBytes = item.sizeBytes,
                                        durationMs = item.durationMs,
                                        width = item.width,
                                        height = item.height,
                                        updatedAtMs = item.updatedAtMs,
                                        playlistIndex = pIdx,
                                        playlistCount = pCount,
                                    ),
                                )
                            } else {
                                runCatching { tempPlain.delete() }
                            }
                        }
                    } catch (_: Throwable) {
                        runCatching { tempPlain.delete() }
                        mainHandler.post { if (!closed) state = state.copy(busy = false) }
                    }
                }
            }
            SafeBoxFileCategory.OTHER -> Unit
        }
    }

    fun openAdjacentVideo(delta: Int) {
        val current = state.openMediaPreview?.takeIf { it.isVideo } ?: return
        val videos = state.allFilesInFolder.filter { it.category == SafeBoxFileCategory.VIDEO }
        val idx = videos.indexOfFirst { it.itemId == current.itemId }
        if (idx < 0) return
        val nextItem = videos.getOrNull(idx + delta) ?: return
        openFileViewer(nextItem)
    }

    fun openFirstVideoInFolder() {
        val first = state.allFilesInFolder.firstOrNull { it.category == SafeBoxFileCategory.VIDEO } ?: return
        openFileViewer(first)
    }

    fun peekCachedVideoThumbnail(itemId: String): ImageBitmap? =
        synchronized(thumbnailCache) { thumbnailCache.snapshot()[itemId]?.image }

    private fun decodeAndCacheThumbBytes(itemId: String, bytes: ByteArray, session: SafeBoxUnlockedSession): ImageBitmap? {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
        val decoded = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull() ?: return null
        val img = decoded.asImageBitmap()
        val byteCount = decoded.allocationByteCount.coerceAtLeast(1)
        if (!closed && !session.closed) {
            synchronized(thumbnailCache) {
                thumbnailCache.put(itemId, CachedSafeBoxThumb(img, byteCount))
            }
        }
        return img
    }

    fun loadVideoThumbnail(
        item: SafeBoxFileItem,
        rootLabel: String,
        onLoaded: (ImageBitmap?) -> Unit,
    ) {
        if (item.category != SafeBoxFileCategory.VIDEO) {
            onLoaded(null)
            return
        }
        val cached = synchronized(thumbnailCache) { thumbnailCache.get(item.itemId)?.image }
        if (cached != null) {
            onLoaded(cached)
            return
        }
        val session = unlockedSession ?: return
        if (session.closed) return
        if (!inFlightThumbIds.add(item.itemId)) return

        thumbExecutor.execute {
            try {
                var jpegBytes = if (item.hasEncryptedThumb) {
                    database.readDecryptedThumbnail(session, item.itemId)
                } else {
                    null
                }
                var backfilledDurationMs = item.durationMs
                var backfilledWidth = item.width
                var backfilledHeight = item.height
                var backfilledHasThumb = item.hasEncryptedThumb
                var backfilledMeta = false
                if (jpegBytes == null && probedMissingThumbIds.add(item.itemId)) {
                    val blobFile = File(blobsDir, "${item.itemId}.enc")
                    if (blobFile.isFile && !closed && !session.closed) {
                        val tmp = File(previewCacheDir, "thumbprobe-${UUID.randomUUID()}.${item.extension.ifEmpty { "mp4" }}")
                        try {
                            FileOutputStream(tmp).use { fos ->
                                session.decryptToStream(blobFile, item.itemId, fos)
                            }
                            val probed = extractVideoMetaAndThumbFromFile(tmp)
                            if (probed.durationMs > 0L || probed.jpegThumbBytes != null) {
                                database.updateVideoMediaMeta(
                                    session = session,
                                    itemId = item.itemId,
                                    durationMs = probed.durationMs,
                                    width = probed.width,
                                    height = probed.height,
                                    jpegThumbBytes = probed.jpegThumbBytes,
                                )
                                jpegBytes = probed.jpegThumbBytes
                                if (probed.durationMs > 0L) backfilledDurationMs = probed.durationMs
                                if (probed.width > 0) backfilledWidth = probed.width
                                if (probed.height > 0) backfilledHeight = probed.height
                                if (probed.jpegThumbBytes != null) backfilledHasThumb = true
                                backfilledMeta = true
                            }
                        } finally {
                            runCatching { tmp.delete() }
                        }
                    }
                }
                val bmp = jpegBytes?.let { bytes -> decodeAndCacheThumbBytes(item.itemId, bytes, session) }
                @Suppress("UNUSED_VARIABLE") val unusedRoot = rootLabel
                mainHandler.post {
                    if (!closed && unlockedSession === session) {
                        if (backfilledMeta) {
                            // Update ONLY the single changed media item in-place; never reload other cards.
                            val updatedAll = state.allFilesInFolder.map { existing ->
                                if (existing.itemId == item.itemId) {
                                    existing.copy(
                                        durationMs = backfilledDurationMs,
                                        width = backfilledWidth,
                                        height = backfilledHeight,
                                        hasEncryptedThumb = backfilledHasThumb,
                                    )
                                } else {
                                    existing
                                }
                            }
                            state = state.copy(allFilesInFolder = updatedAll)
                        }
                        onLoaded(bmp)
                    } else {
                        onLoaded(null)
                    }
                }
            } catch (_: Throwable) {
                mainHandler.post { onLoaded(null) }
            } finally {
                inFlightThumbIds.remove(item.itemId)
            }
        }
    }

    fun closeViewer() {
        val oldMedia = state.openMediaPreview?.tempPlainPath
        state = state.copy(openTextEditor = null, openDocxPreview = null, openMediaPreview = null)
        if (oldMedia != null) {
            ioExecutor.execute { runCatching { File(oldMedia).delete() } }
        }
    }

    fun setTextEditorMode(editing: Boolean) {
        val ed = state.openTextEditor ?: return
        state = state.copy(openTextEditor = ed.copy(editing = editing))
    }

    fun updateTextEditorDraft(nextContent: String) {
        val ed = state.openTextEditor ?: return
        state = state.copy(openTextEditor = ed.copy(content = nextContent))
    }

    fun saveEditedTextFile(rootLabel: String, localizedCtx: Context) {
        val session = unlockedSession ?: return
        val ed = state.openTextEditor ?: return
        state = state.copy(busy = true)
        val folderId = state.selectedFolderId
        ioExecutor.execute {
            val tempEnc = File(blobsDir, "${ed.itemId}.tmp")
            val finalEnc = File(blobsDir, "${ed.itemId}.enc")
            try {
                val bytes = ed.content.toByteArray(Charsets.UTF_8)
                val written = session.encryptStreamToFile(ByteArrayInputStream(bytes), tempEnc, ed.itemId)
                if (!tempEnc.renameTo(finalEnc)) {
                    finalEnc.delete()
                    check(tempEnc.renameTo(finalEnc)) { "RENAME_FAILED" }
                }
                database.updateFileSizeAndTime(ed.itemId, written, System.currentTimeMillis())
                val folders = database.listFolders(session, rootLabel)
                val files = database.listFilesInFolder(session, folderId)
                val toast = localizedCtx.getString(R.string.sbox_text_saved)
                mainHandler.post {
                    if (!closed && unlockedSession === session) {
                        state = state.copy(
                            busy = false,
                            allFolders = folders,
                            allFilesInFolder = files,
                            openTextEditor = ed.copy(editing = false),
                            pendingToast = toast,
                        )
                    }
                }
            } catch (_: Throwable) {
                runCatching { tempEnc.delete() }
                mainHandler.post { if (!closed) state = state.copy(busy = false) }
            }
        }
    }

    fun renameFile(itemId: String, rawNewName: String, rootLabel: String, onDone: (Int?) -> Unit) {
        val session = unlockedSession ?: return
        val name = rawNewName.trim()
        if (name.isEmpty()) {
            onDone(R.string.sbox_err_name_empty)
            return
        }
        if (state.allFilesInFolder.any { it.itemId != itemId && it.name.equals(name, ignoreCase = true) }) {
            onDone(R.string.sbox_err_name_exists)
            return
        }
        val folderId = state.selectedFolderId
        ioExecutor.execute {
            try {
                database.renameFile(session, itemId, name, System.currentTimeMillis())
                refreshCatalogOnIo(session, folderId, rootLabel, null)
                mainHandler.post { onDone(null) }
            } catch (_: Throwable) {
                mainHandler.post { onDone(R.string.sbox_err_op_failed) }
            }
        }
    }

    fun moveFiles(itemIds: List<String>, targetFolderId: String?, rootLabel: String, localizedCtx: Context) {
        val session = unlockedSession ?: return
        if (itemIds.isEmpty()) return
        val currentFolder = state.selectedFolderId
        val destName = state.allFolders.firstOrNull { it.folderId == targetFolderId }?.name ?: rootLabel
        state = state.copy(busy = true)
        ioExecutor.execute {
            try {
                database.moveFiles(itemIds, targetFolderId, System.currentTimeMillis())
                val toast = localizedCtx.getString(R.string.sbox_toast_moved, itemIds.size, destName)
                refreshCatalogOnIo(session, currentFolder, rootLabel, toast)
            } finally {
                mainHandler.post { if (!closed) state = state.copy(busy = false) }
            }
        }
    }

    fun createFolderAndMoveFiles(
        rawFolderName: String,
        itemIds: List<String>,
        rootLabel: String,
        localizedCtx: Context,
        onDone: (Int?) -> Unit,
    ) {
        val session = unlockedSession ?: return
        val name = rawFolderName.trim()
        if (name.isEmpty()) {
            onDone(R.string.sbox_err_name_empty)
            return
        }
        if (state.allFolders.any { it.name.equals(name, ignoreCase = true) }) {
            onDone(R.string.sbox_err_name_exists)
            return
        }
        val currentFolder = state.selectedFolderId
        state = state.copy(busy = true)
        ioExecutor.execute {
            try {
                val newId = UUID.randomUUID().toString()
                val now = System.currentTimeMillis()
                database.insertFolder(session, newId, name, now)
                if (itemIds.isNotEmpty()) {
                    database.moveFiles(itemIds, newId, now)
                }
                val toast = localizedCtx.getString(R.string.sbox_toast_moved, itemIds.size, name)
                refreshCatalogOnIo(session, currentFolder, rootLabel, toast)
                mainHandler.post { onDone(null) }
            } catch (_: Throwable) {
                mainHandler.post {
                    if (!closed) state = state.copy(busy = false)
                    onDone(R.string.sbox_err_op_failed)
                }
            }
        }
    }

    fun exportFromMediaLibraryToRoot(
        items: List<MediaItem>,
        rootLabel: String,
        localizedCtx: Context,
    ): Boolean {
        if (items.isEmpty()) return true
        val session = unlockedSession
        if (session == null || session.closed) {
            pendingRootExports = items.toList()
            pendingRootExportCtx = localizedCtx
            state = state.copy(pendingRootExportCount = items.size)
            return false
        }
        state = state.copy(busy = true, selectedFolderId = null)
        ioExecutor.execute {
            var importedCount = 0
            try {
                val existingNames = database.listFilesInFolder(session, null)
                    .map { it.name.lowercase(Locale.ROOT) }
                    .toMutableSet()
                for (media in items) {
                    if (closed || session.closed) break
                    val rawTitle = if (media.displayName.endsWith(".mp4", ignoreCase = true)) {
                        media.displayName
                    } else {
                        "${media.displayName}.mp4"
                    }
                    val uniqueName = deduplicateFileName(rawTitle, existingNames)
                    existingNames.add(uniqueName.lowercase(Locale.ROOT))
                    val itemId = UUID.randomUUID().toString()
                    val blobFile = File(blobsDir, "$itemId.enc")
                    try {
                        val probed = saveStorage.openLibraryMedia(media.readRef()).use { libIn ->
                            extractVideoMetaAndThumbFromFd(libIn.stream.fd)
                        }
                        val size = saveStorage.openLibraryMedia(media.readRef()).use { libIn ->
                            session.encryptStreamToFile(libIn.stream, blobFile, itemId)
                        }
                        database.insertFile(
                            session = session,
                            itemId = itemId,
                            folderId = null,
                            name = uniqueName,
                            mimeType = "video/mp4",
                            extension = "mp4",
                            sizeBytes = size,
                            nowMs = System.currentTimeMillis(),
                            durationMs = media.durationMillis ?: probed.durationMs,
                            width = media.width ?: probed.width,
                            height = media.height ?: probed.height,
                            jpegThumbBytes = probed.jpegThumbBytes,
                        )
                        probed.jpegThumbBytes?.let { decodeAndCacheThumbBytes(itemId, it, session) }
                        importedCount++
                    } catch (_: Throwable) {
                        runCatching { blobFile.delete() }
                    }
                }
                val toast = if (importedCount > 0) {
                    localizedCtx.getString(R.string.sbox_toast_exported_to_root, importedCount)
                } else {
                    localizedCtx.getString(R.string.sbox_err_op_failed)
                }
                refreshCatalogOnIo(session, null, rootLabel, toast)
            } finally {
                mainHandler.post { if (!closed) state = state.copy(busy = false) }
            }
        }
        return true
    }

    fun deleteFiles(itemIds: List<String>, rootLabel: String, localizedCtx: Context) {
        val session = unlockedSession ?: return
        if (itemIds.isEmpty()) return
        val currentFolder = state.selectedFolderId
        state = state.copy(busy = true)
        ioExecutor.execute {
            try {
                database.deleteFiles(itemIds)
                synchronized(thumbnailCache) { itemIds.forEach(thumbnailCache::remove) }
                probedMissingThumbIds.removeAll(itemIds.toSet())
                itemIds.forEach { id -> runCatching { File(blobsDir, "$id.enc").delete() } }
                refreshCatalogOnIo(
                    session,
                    currentFolder,
                    rootLabel,
                    localizedCtx.getString(R.string.sbox_toast_deleted, itemIds.size),
                )
            } finally {
                mainHandler.post { if (!closed) state = state.copy(busy = false) }
            }
        }
    }

    fun importExternalUris(uris: List<Uri>, rootLabel: String, localizedCtx: Context) {
        val session = unlockedSession ?: return
        if (uris.isEmpty()) return
        val targetFolder = state.selectedFolderId
        state = state.copy(busy = true)
        ioExecutor.execute {
            var importedCount = 0
            try {
                val existingNames = database.listFilesInFolder(session, targetFolder).map { it.name.lowercase(Locale.ROOT) }.toMutableSet()
                val resolver = appContext.contentResolver
                for (uri in uris) {
                    if (closed || session.closed) break
                    val rawName = queryDisplayName(uri) ?: "file_${System.currentTimeMillis()}"
                    val uniqueName = deduplicateFileName(rawName, existingNames)
                    existingNames.add(uniqueName.lowercase(Locale.ROOT))
                    val mime = resolver.getType(uri) ?: guessMimeFromName(uniqueName)
                    val itemId = UUID.randomUUID().toString()
                    val blobFile = File(blobsDir, "$itemId.enc")
                    val opened = runCatching { resolver.openInputStream(uri) }.getOrNull() ?: continue
                    try {
                        val isVideo = SafeBoxPolicy.classifyFile(uniqueName, mime) == SafeBoxFileCategory.VIDEO
                        val probed = if (isVideo) {
                            runCatching {
                                resolver.openFileDescriptor(uri, "r")?.use { pfd ->
                                    extractVideoMetaAndThumbFromFd(pfd.fileDescriptor)
                                }
                            }.getOrNull()
                        } else {
                            null
                        }
                        val size = opened.use { input ->
                            session.encryptStreamToFile(input, blobFile, itemId)
                        }
                        database.insertFile(
                            session = session,
                            itemId = itemId,
                            folderId = targetFolder,
                            name = uniqueName,
                            mimeType = mime,
                            extension = SafeBoxPolicy.extractExtension(uniqueName),
                            sizeBytes = size,
                            nowMs = System.currentTimeMillis(),
                            durationMs = probed?.durationMs ?: 0L,
                            width = probed?.width ?: 0,
                            height = probed?.height ?: 0,
                            jpegThumbBytes = probed?.jpegThumbBytes,
                        )
                        probed?.jpegThumbBytes?.let { decodeAndCacheThumbBytes(itemId, it, session) }
                        importedCount++
                    } catch (_: Throwable) {
                        runCatching { blobFile.delete() }
                    }
                }
                val toast = if (importedCount > 0) localizedCtx.getString(R.string.sbox_toast_imported, importedCount) else null
                refreshCatalogOnIo(session, targetFolder, rootLabel, toast)
            } finally {
                mainHandler.post { if (!closed) state = state.copy(busy = false) }
            }
        }
    }

    fun importFromMediaLibrary(
        items: List<MediaItem>,
        removeOriginal: Boolean,
        libraryRepo: LibraryRepository?,
        rootLabel: String,
        localizedCtx: Context,
    ) {
        val session = unlockedSession ?: return
        if (items.isEmpty()) return
        val targetFolder = state.selectedFolderId
        state = state.copy(busy = true)
        ioExecutor.execute {
            var importedCount = 0
            var removedAny = false
            try {
                val existingNames = database.listFilesInFolder(session, targetFolder).map { it.name.lowercase(Locale.ROOT) }.toMutableSet()
                for (media in items) {
                    if (closed || session.closed) break
                    val rawTitle = if (media.displayName.endsWith(".mp4", ignoreCase = true)) {
                        media.displayName
                    } else {
                        "${media.displayName}.mp4"
                    }
                    val uniqueName = deduplicateFileName(rawTitle, existingNames)
                    existingNames.add(uniqueName.lowercase(Locale.ROOT))
                    val itemId = UUID.randomUUID().toString()
                    val blobFile = File(blobsDir, "$itemId.enc")
                    try {
                        val probed = saveStorage.openLibraryMedia(media.readRef()).use { libIn ->
                            extractVideoMetaAndThumbFromFd(libIn.stream.fd)
                        }
                        val size = saveStorage.openLibraryMedia(media.readRef()).use { libIn ->
                            session.encryptStreamToFile(libIn.stream, blobFile, itemId)
                        }
                        database.insertFile(
                            session = session,
                            itemId = itemId,
                            folderId = targetFolder,
                            name = uniqueName,
                            mimeType = "video/mp4",
                            extension = "mp4",
                            sizeBytes = size,
                            nowMs = System.currentTimeMillis(),
                            durationMs = media.durationMillis ?: probed.durationMs,
                            width = media.width ?: probed.width,
                            height = media.height ?: probed.height,
                            jpegThumbBytes = probed.jpegThumbBytes,
                        )
                        probed.jpegThumbBytes?.let { decodeAndCacheThumbBytes(itemId, it, session) }
                        importedCount++
                        if (removeOriginal && libraryRepo != null) {
                            runCatching {
                                libraryRepo.requestDelete(
                                    ConfirmedDeleteRequest(media.readRef(), UUID.randomUUID().toString(), confirmed = true),
                                )
                                libraryRepo.processPendingDeletes(20)
                                removedAny = true
                            }
                        }
                    } catch (_: Throwable) {
                        runCatching { blobFile.delete() }
                    }
                }
                val toast = if (importedCount > 0) localizedCtx.getString(R.string.sbox_toast_imported, importedCount) else null
                refreshCatalogOnIo(session, targetFolder, rootLabel, toast, bumpLibrary = removedAny)
            } finally {
                mainHandler.post { if (!closed) state = state.copy(busy = false) }
            }
        }
    }

    fun exportFilesToTreeUri(itemIds: List<String>, treeUri: Uri, localizedCtx: Context) {
        val session = unlockedSession ?: return
        val targets = state.allFilesInFolder.filter { it.itemId in itemIds }
        if (targets.isEmpty()) return
        state = state.copy(busy = true)
        ioExecutor.execute {
            var exportedCount = 0
            try {
                val resolver = appContext.contentResolver
                val docId = DocumentsContract.getTreeDocumentId(treeUri)
                val dirDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                for (item in targets) {
                    if (closed || session.closed) break
                    val blobFile = File(blobsDir, "${item.itemId}.enc")
                    if (!blobFile.isFile) continue
                    val mime = item.mimeType.ifBlank { guessMimeFromName(item.name) }
                    val destUri = runCatching {
                        DocumentsContract.createDocument(resolver, dirDocUri, mime, item.name)
                    }.getOrNull() ?: continue
                    val ok = runCatching {
                        resolver.openOutputStream(destUri)?.use { out ->
                            session.decryptToStream(blobFile, item.itemId, out)
                        } != null
                    }.getOrDefault(false)
                    if (ok) exportedCount++
                }
            } finally {
                val msg = localizedCtx.getString(
                    if (exportedCount > 0) R.string.sbox_toast_exported else R.string.sbox_err_op_failed,
                    exportedCount,
                )
                mainHandler.post {
                    if (!closed) state = state.copy(busy = false, pendingToast = msg)
                }
            }
        }
    }

    fun exportSingleFileToUri(itemId: String, destUri: Uri, localizedCtx: Context) {
        val session = unlockedSession ?: return
        val blobFile = File(blobsDir, "$itemId.enc")
        if (!blobFile.isFile) return
        state = state.copy(busy = true)
        ioExecutor.execute {
            val ok = runCatching {
                appContext.contentResolver.openOutputStream(destUri)?.use { out ->
                    session.decryptToStream(blobFile, itemId, out)
                } != null
            }.getOrDefault(false)
            val msg = if (ok) {
                localizedCtx.getString(R.string.sbox_toast_exported, 1)
            } else {
                localizedCtx.getString(R.string.sbox_err_op_failed)
            }
            mainHandler.post {
                if (!closed) state = state.copy(busy = false, pendingToast = msg)
            }
        }
    }

    fun exportVideosToMediaLibrary(itemIds: List<String>, localizedCtx: Context) {
        val session = unlockedSession ?: return
        val targets = state.allFilesInFolder.filter { it.itemId in itemIds && it.category == SafeBoxFileCategory.VIDEO }
        if (targets.isEmpty()) return
        state = state.copy(busy = true)
        ioExecutor.execute {
            var exportedCount = 0
            try {
                val stagingDir = saveStorage.cropStagingDirectory()
                for (item in targets) {
                    if (closed || session.closed) break
                    val blobFile = File(blobsDir, "${item.itemId}.enc")
                    if (!blobFile.isFile) continue
                    val staged = File(stagingDir, "sbox-export-${UUID.randomUUID()}.mp4")
                    try {
                        FileOutputStream(staged).use { fos ->
                            session.decryptToStream(blobFile, item.itemId, fos)
                            fos.fd.sync()
                        }
                        val (w, h, durMs) = probeVideoDimensionsAndDuration(staged)
                        saveStorage.importVaultVideoToLibrary(
                            stagedFile = staged,
                            desiredDisplayName = item.name,
                            outWidth = w,
                            outHeight = h,
                            outDurationMillis = durMs,
                        )
                        exportedCount++
                    } catch (_: Throwable) {
                        runCatching { staged.delete() }
                    }
                }
            } finally {
                val msg = if (exportedCount > 0) {
                    localizedCtx.getString(R.string.sbox_toast_exported, exportedCount)
                } else {
                    localizedCtx.getString(R.string.sbox_err_op_failed)
                }
                val bumped = exportedCount > 0
                mainHandler.post {
                    if (!closed) {
                        state = state.copy(
                            busy = false,
                            pendingToast = msg,
                            libraryRefreshGeneration = if (bumped) state.libraryRefreshGeneration + 1 else state.libraryRefreshGeneration,
                        )
                    }
                }
            }
        }
    }

    private fun refreshCatalogOnIo(
        session: SafeBoxUnlockedSession,
        folderId: String?,
        rootLabel: String,
        toast: String?,
        bumpLibrary: Boolean = false,
    ) {
        val folders = database.listFolders(session, rootLabel)
        val files = database.listFilesInFolder(session, folderId)
        mainHandler.post {
            if (!closed && unlockedSession === session) {
                val maxFilePage = (SafeBoxPolicy.totalPages(files.size, state.filePageSize) - 1).coerceAtLeast(0)
                val maxFolderPage = (SafeBoxPolicy.totalPages(folders.size, state.folderPageSize) - 1).coerceAtLeast(0)
                state = state.copy(
                    busy = false,
                    allFolders = folders,
                    folderPage = state.folderPage.coerceAtMost(maxFolderPage),
                    allFilesInFolder = files,
                    filePage = state.filePage.coerceAtMost(maxFilePage),
                    pendingToast = toast ?: state.pendingToast,
                    libraryRefreshGeneration = if (bumpLibrary) state.libraryRefreshGeneration + 1 else state.libraryRefreshGeneration,
                )
            }
        }
    }

    private fun probeVideoDimensionsAndDuration(file: File): Triple<Int, Int, Long> {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            var width = 640
            var height = 360
            var maxDurUs = 1_000_000L
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                    maxDurUs = max(maxDurUs, fmt.getLong(MediaFormat.KEY_DURATION))
                }
                if (mime.startsWith("video/")) {
                    val w = if (fmt.containsKey(MediaFormat.KEY_WIDTH)) fmt.getInteger(MediaFormat.KEY_WIDTH) else 640
                    val h = if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) fmt.getInteger(MediaFormat.KEY_HEIGHT) else 360
                    val rot = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) fmt.getInteger(MediaFormat.KEY_ROTATION) else 0
                    width = if (rot % 180 == 0) w else h
                    height = if (rot % 180 == 0) h else w
                }
            }
            return Triple(width.coerceAtLeast(16), height.coerceAtLeast(16), (maxDurUs / 1_000L).coerceAtLeast(1L))
        } catch (_: Throwable) {
            return Triple(640, 360, 1_000L)
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) {
                    val name = c.getString(0).trim()
                    if (name.isNotEmpty()) return name
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    }

    private fun guessMimeFromName(name: String): String {
        return when (SafeBoxPolicy.extractExtension(name)) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "3gp" -> "video/3gpp"
            "avi" -> "video/x-msvideo"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "txt", "md", "markdown", "log", "ini", "conf", "cfg", "yaml", "yml", "properties" -> "text/plain"
            "csv" -> "text/csv"
            "json" -> "application/json"
            "xml" -> "application/xml"
            "html", "htm" -> "text/html"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            else -> "application/octet-stream"
        }
    }

    private fun deduplicateFileName(rawName: String, existingLower: Set<String>): String {
        val clean = rawName.replace('/', '_').replace('\\', '_').trim().ifEmpty { "file" }
        if (clean.lowercase(Locale.ROOT) !in existingLower) return clean
        val dot = clean.lastIndexOf('.')
        val stem = if (dot > 0) clean.substring(0, dot) else clean
        val ext = if (dot > 0) clean.substring(dot) else ""
        for (i in 2..999) {
            val cand = "$stem ($i)$ext"
            if (cand.lowercase(Locale.ROOT) !in existingLower) return cand
        }
        return "${UUID.randomUUID()}$ext"
    }

    private fun extractVideoThumbFromFd(fd: FileDescriptor): ByteArray? =
        extractVideoMetaAndThumbFromFd(fd).jpegThumbBytes

    private fun extractVideoMetaAndThumbFromFd(fd: FileDescriptor): ProbedVideoMeta {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(fd)
            readRetrieverMetaAndJpeg(retriever)
        } catch (_: Throwable) {
            ProbedVideoMeta(0L, 0, 0, null)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun extractVideoMetaAndThumbFromFile(file: File): ProbedVideoMeta {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            readRetrieverMetaAndJpeg(retriever)
        } catch (_: Throwable) {
            ProbedVideoMeta(0L, 0, 0, null)
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun readRetrieverMetaAndJpeg(retriever: MediaMetadataRetriever): ProbedVideoMeta {
        val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        val w = if (rot % 180 == 0) rawW else rawH
        val h = if (rot % 180 == 0) rawH else rawW

        val sampleTimeUs = if (durMs > 600L) minOf(1_000_000L, (durMs * 1_000L) / 3L) else 0L
        val frame = runCatching {
            retriever.getFrameAtTime(sampleTimeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0L)
        }.getOrNull()

        val jpeg = if (frame != null) {
            try {
                val maxEdge = max(frame.width, frame.height).coerceAtLeast(1)
                val targetMax = 320
                val scaled = if (maxEdge > targetMax) {
                    val ratio = targetMax.toFloat() / maxEdge.toFloat()
                    val sw = (frame.width * ratio).roundToInt().coerceAtLeast(16)
                    val sh = (frame.height * ratio).roundToInt().coerceAtLeast(16)
                    Bitmap.createScaledBitmap(frame, sw, sh, true)
                } else {
                    frame
                }
                try {
                    ByteArrayOutputStream().use { baos ->
                        scaled.compress(Bitmap.CompressFormat.JPEG, 78, baos)
                        baos.toByteArray()
                    }
                } finally {
                    if (scaled !== frame) runCatching { scaled.recycle() }
                }
            } finally {
                runCatching { frame.recycle() }
            }
        } else {
            null
        }
        return ProbedVideoMeta(durMs, w, h, jpeg)
    }

    private fun clearPreviewCacheFiles() {
        runCatching { previewCacheDir.listFiles()?.forEach { it.delete() } }
    }

    override fun close() {
        closed = true
        lockNow()
        thumbExecutor.shutdownNow()
        ioExecutor.shutdownNow()
        runCatching { database.close() }
    }
}
