package com.easysavevideo.app.diagnostics

import android.content.Context
import com.easysavevideo.app.browser.BrowserCacheClearResult
import com.easysavevideo.app.storage.AndroidErrorSink
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal data class AppMaintenanceClearResult(
    val deletedFiles: Int,
    val freedBytes: Long,
    val browserCacheResult: BrowserCacheClearResult,
)

/**
 * Deletes children inside each target directory while preserving the root directories themselves.
 */
internal fun clearDirectoryContents(directories: List<File>): Pair<Int, Long> {
    var deletedCount = 0
    var freedBytes = 0L

    fun deleteEntry(file: File, removeSelf: Boolean) {
        if (!file.exists()) return
        if (file.isDirectory) {
            file.listFiles()?.forEach { child -> deleteEntry(child, removeSelf = true) }
            if (removeSelf && runCatching { file.delete() }.getOrDefault(false)) {
                deletedCount++
            }
        } else {
            val size = runCatching { file.length() }.getOrDefault(0L)
            if (runCatching { file.delete() }.getOrDefault(false)) {
                deletedCount++
                freedBytes += size.coerceAtLeast(0L)
            }
        }
    }

    directories.forEach { dir ->
        if (dir.exists()) deleteEntry(dir, removeSelf = false)
    }
    return deletedCount to freedBytes
}

internal fun clearAppLogsAndCacheFiles(
    context: Context,
    errorSink: AndroidErrorSink,
    browserCacheResult: BrowserCacheClearResult,
): AppMaintenanceClearResult {
    val latch = CountDownLatch(1)
    errorSink.clearAll { latch.countDown() }
    runCatching { latch.await(2, TimeUnit.SECONDS) }
    val dirs = listOfNotNull(
        File(context.noBackupFilesDir, "technical_errors"),
        context.cacheDir,
        context.externalCacheDir,
        File(context.filesDir, "logs"),
    )
    val (deleted, bytes) = clearDirectoryContents(dirs)
    return AppMaintenanceClearResult(
        deletedFiles = deleted,
        freedBytes = bytes,
        browserCacheResult = browserCacheResult,
    )
}

internal fun clearAppLogsAndCache(
    context: Context,
    errorSink: AndroidErrorSink,
    clearBrowserCache: () -> BrowserCacheClearResult,
): AppMaintenanceClearResult = clearAppLogsAndCacheFiles(
    context = context,
    errorSink = errorSink,
    browserCacheResult = clearBrowserCache(),
)
