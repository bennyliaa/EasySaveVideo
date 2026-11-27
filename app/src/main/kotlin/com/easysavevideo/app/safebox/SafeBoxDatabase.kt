package com.easysavevideo.app.safebox

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

data class SafeBoxFolderItem(
    val folderId: String?,
    val name: String,
    val fileCount: Int,
    val createdAtMs: Long,
)

data class SafeBoxFileItem(
    val itemId: String,
    val folderId: String?,
    val name: String,
    val mimeType: String,
    val extension: String,
    val sizeBytes: Long,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val durationMs: Long = 0L,
    val width: Int = 0,
    val height: Int = 0,
    val hasEncryptedThumb: Boolean = false,
) {
    internal val category: SafeBoxFileCategory
        get() = SafeBoxPolicy.classifyFile(name, mimeType)
}

internal class SafeBoxDatabase(context: Context, dbFile: File) :
    SQLiteOpenHelper(context.applicationContext, dbFile.absolutePath, null, 2) {

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE safebox_folders (
                folder_id TEXT PRIMARY KEY NOT NULL,
                enc_name BLOB NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE safebox_files (
                item_id TEXT PRIMARY KEY NOT NULL,
                folder_id TEXT,
                enc_name BLOB NOT NULL,
                mime_type TEXT NOT NULL,
                extension TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL,
                duration_ms INTEGER NOT NULL DEFAULT 0,
                width INTEGER NOT NULL DEFAULT 0,
                height INTEGER NOT NULL DEFAULT 0,
                enc_thumb BLOB
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX safebox_files_folder_idx ON safebox_files(folder_id, updated_at DESC)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            runCatching { db.execSQL("ALTER TABLE safebox_files ADD COLUMN duration_ms INTEGER NOT NULL DEFAULT 0") }
            runCatching { db.execSQL("ALTER TABLE safebox_files ADD COLUMN width INTEGER NOT NULL DEFAULT 0") }
            runCatching { db.execSQL("ALTER TABLE safebox_files ADD COLUMN height INTEGER NOT NULL DEFAULT 0") }
            runCatching { db.execSQL("ALTER TABLE safebox_files ADD COLUMN enc_thumb BLOB") }
        }
    }

    fun listFolders(session: SafeBoxUnlockedSession, rootLabel: String): List<SafeBoxFolderItem> {
        val db = readableDatabase
        val countsByFolder = HashMap<String?, Int>()
        db.rawQuery("SELECT folder_id, COUNT(*) FROM safebox_files GROUP BY folder_id", null).use { c ->
            while (c.moveToNext()) {
                val fid = if (c.isNull(0)) null else c.getString(0)
                countsByFolder[fid] = c.getInt(1)
            }
        }
        val userFolders = ArrayList<SafeBoxFolderItem>()
        db.rawQuery("SELECT folder_id, enc_name, created_at FROM safebox_folders ORDER BY created_at ASC", null).use { c ->
            while (c.moveToNext()) {
                val fid = c.getString(0)
                val enc = c.getBlob(1)
                val created = c.getLong(2)
                val name = runCatching {
                    session.decryptMetadataString(enc, "folder:$fid")
                }.getOrDefault("Folder")
                userFolders.add(
                    SafeBoxFolderItem(
                        folderId = fid,
                        name = name,
                        fileCount = countsByFolder[fid] ?: 0,
                        createdAtMs = created,
                    ),
                )
            }
        }
        val rootItem = SafeBoxFolderItem(
            folderId = null,
            name = rootLabel,
            fileCount = countsByFolder[null] ?: 0,
            createdAtMs = 0L,
        )
        return listOf(rootItem) + userFolders
    }

    fun listFilesInFolder(session: SafeBoxUnlockedSession, folderId: String?): List<SafeBoxFileItem> {
        val db = readableDatabase
        val cols = "item_id, folder_id, enc_name, mime_type, extension, size_bytes, created_at, updated_at, duration_ms, width, height, (CASE WHEN enc_thumb IS NOT NULL THEN 1 ELSE 0 END)"
        val sql = if (folderId == null) {
            "SELECT $cols FROM safebox_files WHERE folder_id IS NULL ORDER BY updated_at DESC"
        } else {
            "SELECT $cols FROM safebox_files WHERE folder_id = ? ORDER BY updated_at DESC"
        }
        val args = if (folderId == null) null else arrayOf(folderId)
        val out = ArrayList<SafeBoxFileItem>()
        db.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                val itemId = c.getString(0)
                val fid = if (c.isNull(1)) null else c.getString(1)
                val enc = c.getBlob(2)
                val mime = c.getString(3)
                val ext = c.getString(4)
                val size = c.getLong(5)
                val created = c.getLong(6)
                val updated = c.getLong(7)
                val durMs = c.getLong(8)
                val w = c.getInt(9)
                val h = c.getInt(10)
                val hasThumb = c.getInt(11) != 0
                val name = runCatching {
                    session.decryptMetadataString(enc, "file:$itemId")
                }.getOrDefault("File")
                out.add(
                    SafeBoxFileItem(
                        itemId = itemId,
                        folderId = fid,
                        name = name,
                        mimeType = mime,
                        extension = ext,
                        sizeBytes = size,
                        createdAtMs = created,
                        updatedAtMs = updated,
                        durationMs = durMs,
                        width = w,
                        height = h,
                        hasEncryptedThumb = hasThumb,
                    ),
                )
            }
        }
        return out
    }

    fun readDecryptedThumbnail(session: SafeBoxUnlockedSession, itemId: String): ByteArray? {
        readableDatabase.rawQuery("SELECT enc_thumb FROM safebox_files WHERE item_id = ?", arrayOf(itemId)).use { c ->
            if (!c.moveToFirst() || c.isNull(0)) return null
            val enc = c.getBlob(0) ?: return null
            return runCatching { session.decryptBinary(enc, "thumb:$itemId") }.getOrNull()
        }
    }

    fun updateVideoMediaMeta(
        session: SafeBoxUnlockedSession,
        itemId: String,
        durationMs: Long,
        width: Int,
        height: Int,
        jpegThumbBytes: ByteArray?,
    ) {
        val cv = ContentValues().apply {
            if (durationMs > 0L) put("duration_ms", durationMs)
            if (width > 0) put("width", width)
            if (height > 0) put("height", height)
            if (jpegThumbBytes != null && jpegThumbBytes.isNotEmpty()) {
                put("enc_thumb", session.encryptBinary(jpegThumbBytes, "thumb:$itemId"))
            }
        }
        if (cv.size() > 0) {
            writableDatabase.update("safebox_files", cv, "item_id = ?", arrayOf(itemId))
        }
    }

    fun insertFolder(session: SafeBoxUnlockedSession, folderId: String, name: String, nowMs: Long) {
        val enc = session.encryptMetadataString(name, "folder:$folderId")
        writableDatabase.insertOrThrow(
            "safebox_folders",
            null,
            ContentValues().apply {
                put("folder_id", folderId)
                put("enc_name", enc)
                put("created_at", nowMs)
            },
        )
    }

    fun renameFolder(session: SafeBoxUnlockedSession, folderId: String, newName: String) {
        val enc = session.encryptMetadataString(newName, "folder:$folderId")
        writableDatabase.update(
            "safebox_folders",
            ContentValues().apply { put("enc_name", enc) },
            "folder_id = ?",
            arrayOf(folderId),
        )
    }

    fun deleteFolderAndReturnFileIds(folderId: String): List<String> {
        val db = writableDatabase
        val itemIds = ArrayList<String>()
        db.beginTransaction()
        try {
            db.rawQuery("SELECT item_id FROM safebox_files WHERE folder_id = ?", arrayOf(folderId)).use { c ->
                while (c.moveToNext()) itemIds.add(c.getString(0))
            }
            db.delete("safebox_files", "folder_id = ?", arrayOf(folderId))
            db.delete("safebox_folders", "folder_id = ?", arrayOf(folderId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return itemIds
    }

    fun insertFile(
        session: SafeBoxUnlockedSession,
        itemId: String,
        folderId: String?,
        name: String,
        mimeType: String,
        extension: String,
        sizeBytes: Long,
        nowMs: Long,
        durationMs: Long = 0L,
        width: Int = 0,
        height: Int = 0,
        jpegThumbBytes: ByteArray? = null,
    ) {
        val enc = session.encryptMetadataString(name, "file:$itemId")
        val encThumb = if (jpegThumbBytes != null && jpegThumbBytes.isNotEmpty()) {
            session.encryptBinary(jpegThumbBytes, "thumb:$itemId")
        } else {
            null
        }
        writableDatabase.insertOrThrow(
            "safebox_files",
            null,
            ContentValues().apply {
                put("item_id", itemId)
                if (folderId == null) putNull("folder_id") else put("folder_id", folderId)
                put("enc_name", enc)
                put("mime_type", mimeType)
                put("extension", extension)
                put("size_bytes", sizeBytes)
                put("created_at", nowMs)
                put("updated_at", nowMs)
                put("duration_ms", durationMs)
                put("width", width)
                put("height", height)
                if (encThumb != null) put("enc_thumb", encThumb) else putNull("enc_thumb")
            },
        )
    }

    fun renameFile(session: SafeBoxUnlockedSession, itemId: String, newName: String, nowMs: Long) {
        val enc = session.encryptMetadataString(newName, "file:$itemId")
        val ext = SafeBoxPolicy.extractExtension(newName)
        writableDatabase.update(
            "safebox_files",
            ContentValues().apply {
                put("enc_name", enc)
                put("extension", ext)
                put("updated_at", nowMs)
            },
            "item_id = ?",
            arrayOf(itemId),
        )
    }

    fun updateFileSizeAndTime(itemId: String, newSizeBytes: Long, nowMs: Long) {
        writableDatabase.update(
            "safebox_files",
            ContentValues().apply {
                put("size_bytes", newSizeBytes)
                put("updated_at", nowMs)
            },
            "item_id = ?",
            arrayOf(itemId),
        )
    }

    fun moveFiles(itemIds: List<String>, targetFolderId: String?, nowMs: Long) {
        if (itemIds.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cv = ContentValues().apply {
                if (targetFolderId == null) putNull("folder_id") else put("folder_id", targetFolderId)
                put("updated_at", nowMs)
            }
            for (id in itemIds) {
                db.update("safebox_files", cv, "item_id = ?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteFiles(itemIds: List<String>) {
        if (itemIds.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (id in itemIds) {
                db.delete("safebox_files", "item_id = ?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
