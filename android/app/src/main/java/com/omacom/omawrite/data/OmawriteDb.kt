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
    val deletedRemote: Boolean = false,
    val forceRecreate: Boolean = false,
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
    val kind: String, // "DRAFT", "DELETED" or "CLEARED"
    val pinned: Boolean,
    val createdAtMs: Long,
    val updatedAtMs: Long,
) {
    val isDeleted: Boolean get() = kind == KIND_DELETED

    /** Field cleared wholesale / message sent — stored, but not a deletion. */
    val isCleared: Boolean get() = kind == KIND_CLEARED

    companion object {
        const val KIND_DRAFT = "DRAFT"
        const val KIND_DELETED = "DELETED"
        const val KIND_CLEARED = "CLEARED"
    }
}

class OmawriteDb private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "omawrite.db", null, 3) {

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
                conflict_remote_sha256 TEXT,
                deleted_remote INTEGER NOT NULL DEFAULT 0,
                force_recreate INTEGER NOT NULL DEFAULT 0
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

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // Idempotent: the PRAGMA guard makes a re-run (upgrade retried
            // after a crash post-ALTER but pre-version-bump, or a db that
            // already carries the column) a no-op instead of failing with
            // "duplicate column name".
            val hasDeletedRemote = db.rawQuery("PRAGMA table_info(pages)", null).use { c ->
                var found = false
                while (c.moveToNext()) {
                    if (c.getString(1) == "deleted_remote") {
                        found = true
                        break
                    }
                }
                found
            }
            if (!hasDeletedRemote) {
                db.execSQL("ALTER TABLE pages ADD COLUMN deleted_remote INTEGER NOT NULL DEFAULT 0")
            }
        }
        if (oldVersion < 3) {
            // Same idempotent PRAGMA guard as the v2 block above; a direct
            // v1->v3 upgrade runs both blocks in order.
            val hasForceRecreate = db.rawQuery("PRAGMA table_info(pages)", null).use { c ->
                var found = false
                while (c.moveToNext()) {
                    if (c.getString(1) == "force_recreate") {
                        found = true
                        break
                    }
                }
                found
            }
            if (!hasForceRecreate) {
                db.execSQL("ALTER TABLE pages ADD COLUMN force_recreate INTEGER NOT NULL DEFAULT 0")
            }
        }
    }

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

    /** Delete a collection and all its page rows (e.g. server-tombstoned). */
    @Synchronized
    fun deleteCollection(name: String) {
        val clean = sanitizeSegment(name) ?: return
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("pages", "collection = ?", arrayOf(clean))
            db.delete("collections", "name = ?", arrayOf(clean))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun listPages(includeDeleted: Boolean = false): List<NotePage> {
        val where = if (includeDeleted) "" else "WHERE deleted = 0"
        val out = mutableListOf<NotePage>()
        readableDatabase.rawQuery(
            """
            SELECT path, collection, name, title, content, base_content, base_sha256,
                   updated_at_ms, dirty, deleted, conflict_remote_content, conflict_remote_sha256,
                   deleted_remote, force_recreate
            FROM pages $where
            ORDER BY CASE WHEN conflict_remote_content IS NOT NULL OR deleted_remote = 1 THEN 0 ELSE 1 END, updated_at_ms DESC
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
                   updated_at_ms, dirty, deleted, conflict_remote_content, conflict_remote_sha256,
                   deleted_remote, force_recreate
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
        val title = extractTitle(cleanFile, content)
        if (existing != null) {
            // Hot path (typing): one UPDATE that leaves base_content and the
            // conflict/deleted metadata untouched, instead of REPLACE
            // rewriting both copies of the document on every save.
            val cv = ContentValues().apply {
                put("content", content)
                put("title", title)
                put("updated_at_ms", now)
                put("dirty", 1)
                put("deleted", 0)
            }
            writableDatabase.update("pages", cv, "path = ?", arrayOf(path))
            return existing.copy(
                title = title,
                content = content,
                updatedAtMs = now,
                dirty = true,
                deleted = false,
            )
        }
        val page = NotePage(
            path = path,
            collection = cleanCol,
            name = cleanFile,
            title = title,
            content = content,
            baseContent = "",
            baseSha256 = "",
            updatedAtMs = now,
            dirty = true,
            deleted = false,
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
            put("deleted_remote", if (page.deletedRemote) 1 else 0)
            put("force_recreate", if (page.forceRecreate) 1 else 0)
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
                forceRecreate = false,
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
        if (trimmed.isEmpty()) return -1L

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
        pruneOldVaultEntries(timestampMs)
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

        // Dedupe: an identical draft already recorded for this app within the
        // last 5 minutes (e.g. the same burst flushed twice via tick + focus)
        // returns its existing id instead of inserting a duplicate row.
        val dedupeId = readableDatabase.rawQuery(
            """
            SELECT id FROM typed_vault
            WHERE kind = ? AND app_package = ? AND text = ? AND updated_at_ms >= ?
            ORDER BY updated_at_ms DESC LIMIT 1
            """.trimIndent(),
            arrayOf(
                TypedVaultEntry.KIND_DRAFT,
                appPackage,
                trimmed,
                (timestampMs - 5 * 60 * 1000L).toString(),
            )
        ).use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }
        if (dedupeId > 0) return dedupeId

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
        pruneOldVaultEntries(timestampMs)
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
        pruneOldVaultEntries(timestampMs)
        return id
    }

    /**
     * Cleared/sent text: same insert shape as a deletion, but kind CLEARED so
     * it is never conflated with backspace deletions (and never restorable).
     * Keeps any text of >= 1 char (after trim). Dedupes against the newest
     * CLEARED row for the same package: identical trimmed text within
     * 5 minutes returns that row's id instead of inserting a duplicate
     * (repeated sends/clears of the same text flood nothing).
     */
    @Synchronized
    fun insertClearedSnapshot(
        sessionKey: String,
        appPackage: String,
        appLabel: String,
        screenTitle: String,
        clearedText: String,
        timestampMs: Long,
    ): Long {
        val trimmed = clearedText.trim()
        if (trimmed.isEmpty()) return -1L

        val newest = readableDatabase.rawQuery(
            """
            SELECT id, text, updated_at_ms FROM typed_vault
            WHERE kind = ? AND app_package = ?
            ORDER BY updated_at_ms DESC LIMIT 1
            """.trimIndent(),
            arrayOf(TypedVaultEntry.KIND_CLEARED, appPackage),
        ).use { c ->
            if (c.moveToFirst()) Triple(c.getLong(0), c.getString(1), c.getLong(2)) else null
        }
        if (newest != null && newest.second == trimmed &&
            newest.third >= timestampMs - 5 * 60 * 1000L
        ) {
            return newest.first
        }

        val cv = ContentValues().apply {
            put("session_key", sessionKey)
            put("app_package", appPackage)
            put("app_label", appLabel)
            put("screen_title", screenTitle)
            put("text", trimmed)
            put("kind", TypedVaultEntry.KIND_CLEARED)
            put("pinned", 0)
            put("created_at_ms", timestampMs)
            put("updated_at_ms", timestampMs)
        }
        val id = writableDatabase.insert("typed_vault", null, cv)
        pruneOldVaultEntries(timestampMs)
        return id
    }

    @Synchronized
    fun listVaultEntries(
        query: String = "",
        kindFilter: String? = null,
        pinnedOnly: Boolean = false,
        limit: Int = 200,
        kindIn: List<String>? = null,
    ): List<TypedVaultEntry> {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (!kindFilter.isNullOrBlank()) {
            clauses += "kind = ?"
            args += kindFilter
        }
        if (!kindIn.isNullOrEmpty()) {
            clauses += "kind IN (${kindIn.joinToString(",") { "?" }})"
            args += kindIn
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

    @Synchronized
    fun countUnpinnedVault(): Int =
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM typed_vault WHERE pinned = 0",
            null,
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }

    /**
     * Per-kind unpinned count at which a prune found no eligible rows
     * (all rows exempt: pinned, or >= [VAULT_LONG_TEXT_MIN] chars within
     * 30 days). While the count is unchanged since that prune — and until
     * [VAULT_PRUNE_SLACK] further rows have arrived — prune skips the
     * DELETE select instead of rerunning it futilely on every insert.
     * In-memory only; cleared for a kind whenever a prune actually
     * evicts rows.
     */
    private val lastPruneSkippedCount = mutableMapOf<String, Int>()

    /**
     * Separate per-kind vault quotas (pinned rows are never counted or
     * evicted in any kind):
     * - DRAFT entries: cap [VAULT_DRAFT_CAP].
     * - DELETED entries: cap [VAULT_DELETED_CAP].
     * - CLEARED entries: cap [VAULT_CLEARED_CAP] — kept separate so a flood
     *   of sends/clears cannot evict genuine backspace deletions.
     * Entries with text length >= [VAULT_LONG_TEXT_MIN] are exempt from
     * eviction unless older than 30 days, within each kind. Eviction is
     * shortest-then-oldest first among eligible rows, and a kind is only
     * pruned (down to its cap) once its unpinned count exceeds
     * cap + [VAULT_PRUNE_SLACK] — the count check runs on every insert, the
     * deletes are amortised.
     * [nowMs] is the timestamp of the insert that triggered the prune.
     */
    private fun pruneOldVaultEntries(nowMs: Long) {
        pruneVaultGroup(nowMs, VAULT_DRAFT_CAP, TypedVaultEntry.KIND_DRAFT)
        pruneVaultGroup(nowMs, VAULT_DELETED_CAP, TypedVaultEntry.KIND_DELETED)
        pruneVaultGroup(nowMs, VAULT_CLEARED_CAP, TypedVaultEntry.KIND_CLEARED)
    }

    private fun pruneVaultGroup(nowMs: Long, cap: Int, kind: String) {
        val kindArgs = arrayOf(kind)
        val count = readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM typed_vault WHERE pinned = 0 AND kind = ?",
            kindArgs,
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        if (count <= cap + VAULT_PRUNE_SLACK) return
        val skippedAt = lastPruneSkippedCount[kind]
        if (skippedAt != null && count >= skippedAt && count < skippedAt + VAULT_PRUNE_SLACK) return

        val excess = count - cap
        val longTextExpiryMs = nowMs - VAULT_LONG_TEXT_MAX_AGE_MS
        val ids = mutableListOf<Long>()
        readableDatabase.rawQuery(
            """
            SELECT id FROM typed_vault
            WHERE pinned = 0 AND kind = ?
              AND (length(text) < $VAULT_LONG_TEXT_MIN OR updated_at_ms < ?)
            ORDER BY length(text) ASC, updated_at_ms ASC
            LIMIT ?
            """.trimIndent(),
            kindArgs + arrayOf(longTextExpiryMs.toString(), excess.toString()),
        ).use { c ->
            while (c.moveToNext()) ids += c.getLong(0)
        }
        if (ids.isEmpty()) {
            lastPruneSkippedCount[kind] = count
            return
        }
        lastPruneSkippedCount.remove(kind)
        for (id in ids) {
            writableDatabase.delete("typed_vault", "id = ?", arrayOf(id.toString()))
        }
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
        deletedRemote = c.getInt(12) == 1,
        forceRecreate = c.getInt(13) == 1,
    )

    companion object {
        /** Per-kind vault caps for unpinned rows (see pruneOldVaultEntries). */
        const val VAULT_DRAFT_CAP = 1200
        const val VAULT_DELETED_CAP = 500
        const val VAULT_CLEARED_CAP = 300
        private const val VAULT_PRUNE_SLACK = 50
        private const val VAULT_LONG_TEXT_MIN = 80

        /** 30 days in ms; long entries older than this lose eviction exemption. */
        private const val VAULT_LONG_TEXT_MAX_AGE_MS = 2592000000L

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
