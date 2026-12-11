package com.omacom.omawrite.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.MessageDigest

data class NotePage(
    val path: String,
    val collection: String,
    val name: String,
    val title: String,
    val content: String,
    val baseContent: String,
    val baseSha256: String,
    val updatedAtMs: Long,
    val dirty: Boolean,
    val deleted: Boolean,
    val conflictRemoteContent: String? = null,
    val conflictRemoteSha256: String? = null,
) {
    val hasConflict: Boolean get() = conflictRemoteContent != null
}

data class TypedVaultEntry(
    val id: Long,
    val sessionKey: String,
    val appPackage: String,
    val appLabel: String,
    val screenTitle: String,
    val text: String,
    val kind: String, // "DRAFT" or "DELETED"
    val pinned: Boolean,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    val isDeleted: Boolean get() = kind == KIND_DELETED

    companion object {
        const val KIND_DRAFT = "DRAFT"
        const val KIND_DELETED = "DELETED"
    }
}

class OmawriteDb private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "omawrite.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE collections (
                name TEXT PRIMARY KEY,
                created_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE pages (
                path TEXT PRIMARY KEY,
                collection TEXT NOT NULL,
                name TEXT NOT NULL,
                title TEXT NOT NULL,
                content TEXT NOT NULL,
                base_content TEXT NOT NULL,
                base_sha256 TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                dirty INTEGER NOT NULL DEFAULT 0,
                deleted INTEGER NOT NULL DEFAULT 0,
                conflict_remote_content TEXT,
                conflict_remote_sha256 TEXT
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE typed_vault (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                session_key TEXT NOT NULL,
                app_package TEXT NOT NULL,
                app_label TEXT NOT NULL,
                screen_title TEXT NOT NULL,
                text TEXT NOT NULL,
                kind TEXT NOT NULL,
                pinned INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_typed_vault_updated ON typed_vault(updated_at_ms DESC)")
        db.execSQL("CREATE INDEX idx_typed_vault_session ON typed_vault(session_key, kind)")

        // Seed default Inbox collection offline so app is immediately usable before pairing.
        val now = System.currentTimeMillis()
        val colCv = ContentValues().apply {
            put("name", "Inbox")
            put("created_at_ms", now)
        }
        db.insertWithOnConflict("collections", null, colCv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    // --- Collections & Pages ---

    @Synchronized
    fun listCollections(): List<String> {
        val out = mutableListOf<String>()
        readableDatabase.rawQuery(
            "SELECT name FROM collections ORDER BY LOWER(name) ASC",
            null
        ).use { c ->
            while (c.moveToNext()) out += c.getString(0)
        }
        return out
    }

    @Synchronized
    fun ensureCollection(name: String) {
        val clean = sanitizeSegment(name) ?: return
        val cv = ContentValues().apply {
            put("name", clean)
            put("created_at_ms", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("collections", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    @Synchronized
    fun listPages(includeDeleted: Boolean = false): List<NotePage> {
        val where = if (includeDeleted) "" else "WHERE deleted = 0"
        val out = mutableListOf<NotePage>()
        readableDatabase.rawQuery(
            """
            SELECT path, collection, name, title, content, base_content, base_sha256,
                   updated_at_ms, dirty, deleted, conflict_remote_content, conflict_remote_sha256
            FROM pages $where
            ORDER BY CASE WHEN conflict_remote_content IS NOT NULL THEN 0 ELSE 1 END, updated_at_ms DESC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) out += readPage(c)
        }
        return out
    }

    @Synchronized
    fun getPage(path: String): NotePage? {
        readableDatabase.rawQuery(
            """
            SELECT path, collection, name, title, content, base_content, base_sha256,
                   updated_at_ms, dirty, deleted, conflict_remote_content, conflict_remote_sha256
            FROM pages WHERE path = ?
            """.trimIndent(),
            arrayOf(path)
        ).use { c ->
            return if (c.moveToFirst()) readPage(c) else null
        }
    }

    @Synchronized
    fun saveLocalEdit(collection: String, rawName: String, content: String): NotePage {
        val cleanCol = sanitizeSegment(collection) ?: "Inbox"
        val cleanFile = sanitizeFileName(rawName)
        val path = "$cleanCol/$cleanFile"
        ensureCollection(cleanCol)

        val existing = getPage(path)
        val now = System.currentTimeMillis()
        val page = NotePage(
            path = path,
            collection = cleanCol,
            name = cleanFile,
            title = extractTitle(cleanFile, content),
            content = content,
            baseContent = existing?.baseContent ?: "",
            baseSha256 = existing?.baseSha256 ?: "",
            updatedAtMs = now,
            dirty = true,
            deleted = false,
            conflictRemoteContent = existing?.conflictRemoteContent,
            conflictRemoteSha256 = existing?.conflictRemoteSha256,
        )
        upsertPage(page)
        return page
    }

    @Synchronized
    fun upsertPage(page: NotePage) {
        ensureCollection(page.collection)
        val cv = ContentValues().apply {
            put("path", page.path)
            put("collection", page.collection)
            put("name", page.name)
            put("title", page.title)
            put("content", page.content)
            put("base_content", page.baseContent)
            put("base_sha256", page.baseSha256)
            put("updated_at_ms", page.updatedAtMs)
            put("dirty", if (page.dirty) 1 else 0)
            put("deleted", if (page.deleted) 1 else 0)
            if (page.conflictRemoteContent != null) {
                put("conflict_remote_content", page.conflictRemoteContent)
                put("conflict_remote_sha256", page.conflictRemoteSha256)
            } else {
                putNull("conflict_remote_content")
                putNull("conflict_remote_sha256")
            }
        }
        writableDatabase.insertWithOnConflict("pages", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    fun markPageDeleted(path: String) {
        val existing = getPage(path) ?: return
        upsertPage(
            existing.copy(
                deleted = true,
                dirty = true,
                updatedAtMs = System.currentTimeMillis(),
                conflictRemoteContent = null,
                conflictRemoteSha256 = null,
            )
        )
    }

    @Synchronized
    fun hardDeletePage(path: String) {
        writableDatabase.delete("pages", "path = ?", arrayOf(path))
    }

    // --- Meaningful Typed Text Vault (100% On-Device) ---

    @Synchronized
    fun upsertSessionDraft(
        sessionKey: String,
        appPackage: String,
        appLabel: String,
        screenTitle: String,
        text: String,
        timestampMs: Long,
    ): Long {
        val trimmed = text.trim()
        if (trimmed.length < 4) return -1L

        val existingId = readableDatabase.rawQuery(
            "SELECT id FROM typed_vault WHERE session_key = ? AND kind = ? ORDER BY updated_at_ms DESC LIMIT 1",
            arrayOf(sessionKey, TypedVaultEntry.KIND_DRAFT)
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }

        if (existingId > 0) {
            val cv = ContentValues().apply {
                put("text", trimmed)
                put("screen_title", screenTitle)
                put("updated_at_ms", timestampMs)
            }
            writableDatabase.update("typed_vault", cv, "id = ?", arrayOf(existingId.toString()))
            return existingId
        }

        val cv = ContentValues().apply {
            put("session_key", sessionKey)
            put("app_package", appPackage)
            put("app_label", appLabel)
            put("screen_title", screenTitle)
            put("text", trimmed)
            put("kind", TypedVaultEntry.KIND_DRAFT)
            put("pinned", 0)
            put("created_at_ms", timestampMs)
            put("updated_at_ms", timestampMs)
        }
        val id = writableDatabase.insert("typed_vault", null, cv)
        pruneOldVaultEntries()
        return id
    }

    /** Record-everything mode: every text burst is its own immutable entry. */
    @Synchronized
    fun insertTextSnapshot(
        sessionKey: String,
        appPackage: String,
        appLabel: String,
        screenTitle: String,
        text: String,
        timestampMs: Long,
    ): Long {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return -1L

        val cv = ContentValues().apply {
            put("session_key", sessionKey)
            put("app_package", appPackage)
            put("app_label", appLabel)
            put("screen_title", screenTitle)
            put("text", trimmed)
            put("kind", TypedVaultEntry.KIND_DRAFT)
            put("pinned", 0)
            put("created_at_ms", timestampMs)
            put("updated_at_ms", timestampMs)
        }
        val id = writableDatabase.insert("typed_vault", null, cv)
        pruneOldVaultEntries()
        return id
    }

    @Synchronized
    fun insertDeletedSnapshot(
        sessionKey: String,
        appPackage: String,
        appLabel: String,
        screenTitle: String,
        deletedText: String,
        timestampMs: Long,
    ): Long {
        val trimmed = deletedText.trim()
        if (trimmed.isEmpty()) return -1L

        val cv = ContentValues().apply {
            put("session_key", sessionKey)
            put("app_package", appPackage)
            put("app_label", appLabel)
            put("screen_title", screenTitle)
            put("text", trimmed)
            put("kind", TypedVaultEntry.KIND_DELETED)
            put("pinned", 0)
            put("created_at_ms", timestampMs)
            put("updated_at_ms", timestampMs)
        }
        val id = writableDatabase.insert("typed_vault", null, cv)
        pruneOldVaultEntries()
        return id
    }

    @Synchronized
    fun listVaultEntries(
        query: String = "",
        kindFilter: String? = null,
        pinnedOnly: Boolean = false,
        limit: Int = 200,
    ): List<TypedVaultEntry> {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (!kindFilter.isNullOrBlank()) {
            clauses += "kind = ?"
            args += kindFilter
        }
        if (pinnedOnly) {
            clauses += "pinned = 1"
        }
        if (query.isNotBlank()) {
            clauses += "(text LIKE ? OR app_label LIKE ? OR screen_title LIKE ?)"
            val like = "%${query.trim()}%"
            args += like
            args += like
            args += like
        }
        val where = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
        val out = mutableListOf<TypedVaultEntry>()
        readableDatabase.rawQuery(
            """
            SELECT id, session_key, app_package, app_label, screen_title, text, kind,
                   pinned, created_at_ms, updated_at_ms
            FROM typed_vault $where
            ORDER BY pinned DESC, updated_at_ms DESC
            LIMIT $limit
            """.trimIndent(),
            args.toTypedArray()
        ).use { c ->
            while (c.moveToNext()) {
                out += TypedVaultEntry(
                    id = c.getLong(0),
                    sessionKey = c.getString(1),
                    appPackage = c.getString(2),
                    appLabel = c.getString(3),
                    screenTitle = c.getString(4),
                    text = c.getString(5),
                    kind = c.getString(6),
                    pinned = c.getInt(7) == 1,
                    createdAtMs = c.getLong(8),
                    updatedAtMs = c.getLong(9),
                )
            }
        }
        return out
    }

    @Synchronized
    fun toggleVaultPin(id: Long) {
        writableDatabase.execSQL(
            "UPDATE typed_vault SET pinned = CASE WHEN pinned = 1 THEN 0 ELSE 1 END WHERE id = ?",
            arrayOf(id)
        )
    }

    @Synchronized
    fun deleteVaultEntry(id: Long) {
        writableDatabase.delete("typed_vault", "id = ?", arrayOf(id.toString()))
    }

    @Synchronized
    fun clearUnpinnedVault() {
        writableDatabase.delete("typed_vault", "pinned = 0", null)
    }

    private fun pruneOldVaultEntries() {
        // Keep up to 1500 unpinned entries on device so SQLite stays tiny & snappy.
        writableDatabase.execSQL(
            """
            DELETE FROM typed_vault
            WHERE pinned = 0 AND id NOT IN (
                SELECT id FROM typed_vault WHERE pinned = 0 ORDER BY updated_at_ms DESC LIMIT 1500
            )
            """.trimIndent()
        )
    }

    private fun readPage(c: android.database.Cursor): NotePage = NotePage(
        path = c.getString(0),
        collection = c.getString(1),
        name = c.getString(2),
        title = c.getString(3),
        content = c.getString(4),
        baseContent = c.getString(5),
        baseSha256 = c.getString(6),
        updatedAtMs = c.getLong(7),
        dirty = c.getInt(8) == 1,
        deleted = c.getInt(9) == 1,
        conflictRemoteContent = if (c.isNull(10)) null else c.getString(10),
        conflictRemoteSha256 = if (c.isNull(11)) null else c.getString(11),
    )

    companion object {
        @Volatile
        private var instance: OmawriteDb? = null

        fun get(context: Context): OmawriteDb =
            instance ?: synchronized(this) {
                instance ?: OmawriteDb(context.applicationContext).also { instance = it }
            }

        fun sha256Hex(text: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun sanitizeSegment(raw: String): String? {
            val cleaned = raw.trim().replace(Regex("[\\\\/:*?\"<>|]"), "-").replace(Regex("\\s+"), " ")
            if (cleaned.isEmpty() || cleaned == "." || cleaned == ".." || cleaned.startsWith(".")) return null
            return cleaned
        }

        fun sanitizeFileName(raw: String): String {
            val base = sanitizeSegment(raw) ?: "Untitled"
            return if (base.endsWith(".md", ignoreCase = true)) base else "$base.md"
        }

        fun extractTitle(fileName: String, content: String): String {
            val heading = Regex("^#\\s+(.+)$", RegexOption.MULTILINE).find(content)?.groupValues?.get(1)?.trim()
            if (!heading.isNullOrEmpty()) return heading
            return fileName.removeSuffix(".md")
        }
    }
}
