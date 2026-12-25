package com.omacom.omawrite.sync

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.omacom.omawrite.data.PrefsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** One row of the Files tile's transfer list. */
data class TransferItem(
    val id: String,
    val name: String,
    val direction: String,
    val state: String,
    val bytes: Long = 0L,
    val total: Long = -1L,
    val message: String = "",
    val tsMs: Long = System.currentTimeMillis(),
) {
    val isRunning: Boolean get() = state == STATE_RUNNING
    val isFailed: Boolean get() = state == STATE_FAILED

    companion object {
        const val DIRECTION_UPLOAD = "upload"
        const val DIRECTION_DOWNLOAD = "download"
        const val STATE_RUNNING = "running"
        const val STATE_DONE = "done"
        const val STATE_FAILED = "failed"
    }
}

/**
 * Phone <-> PC file transfer (spec §4.5):
 * - upload: `POST /api/files?name=&mime=` with the raw body streamed from a
 *   content URI (file picker or share sheet);
 * - receive: `file.offer` event -> `GET /api/files/:id` -> MediaStore
 *   Downloads/notesmex (app downloads dir before API 29) -> `DELETE /api/files/:id`.
 *
 * Transfer state lives in [items] so the Files tile shows live progress.
 */
object FileTransferManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _items = MutableStateFlow<List<TransferItem>>(emptyList())
    val items: StateFlow<List<TransferItem>> = _items

    private val listenerRegistered = AtomicBoolean(false)

    private const val MAX_ITEMS = 6
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val UPLOAD_READ_TIMEOUT_MS = 120_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 120_000
    private const val DELETE_TIMEOUT_MS = 4_000
    private const val BUFFER_BYTES = 64 * 1024
    private const val PROGRESS_REPORT_MS = 120L
    private const val SAVED_FOLDER = "notesmex"

    @Volatile
    private var appContextForHub: Context? = null

    /** Register the hub listener once so PC file offers download automatically. */
    fun ensureHubListener(context: Context) {
        val app = context.applicationContext
        appContextForHub = app
        if (!listenerRegistered.compareAndSet(false, true)) return
        DeviceHub.get(app).addEventListener { event ->
            if (event.type != "file.offer") return@addEventListener
            val offer = FileCodec.parseOffer(event.data) ?: return@addEventListener
            if (offer.expiresAtMs > 0L && offer.expiresAtMs <= System.currentTimeMillis()) return@addEventListener
            val ctx = appContextForHub ?: app
            download(ctx, offer)
        }
    }

    /** Stream a content URI to the PC. Runs in the background. */
    fun uploadFromUri(context: Context, uri: Uri) {
        val app = context.applicationContext
        scope.launch { uploadBlocking(app, uri) }
    }

    private fun uploadBlocking(app: Context, uri: Uri) {
        val meta = queryMeta(app, uri)
        val mime = runCatching { app.contentResolver.getType(uri) }.getOrNull() ?: FileCodec.DEFAULT_MIME
        val name = FileCodec.sanitizeName(meta.first ?: "file")
        val size = meta.second
        val itemId = "up:${UUID.randomUUID()}"
        upsert(
            TransferItem(
                id = itemId,
                name = name,
                direction = TransferItem.DIRECTION_UPLOAD,
                state = TransferItem.STATE_RUNNING,
                bytes = 0L,
                total = size ?: -1L,
                message = "Sending to your PC…",
            ),
        )
        val prefs = PrefsStore(app)
        val token = prefs.deviceToken
        val bases = prefs.serverUrls
        if (!prefs.isPaired || token.isBlank() || bases.isEmpty()) {
            finishItem(itemId, TransferItem.STATE_FAILED, "Pair your PC first")
            return
        }
        var lastError = "Can't reach your PC"
        for (base in bases) {
            val outcome = runCatching {
                uploadOnce(app, uri, base, token, name, mime, size, itemId)
            }.getOrElse { UploadOutcome(false, true, it.message ?: "Upload failed") }
            if (outcome.ok) {
                finishItem(itemId, TransferItem.STATE_DONE, "Sent to your PC")
                return
            }
            lastError = outcome.message
            if (!outcome.retryable) break
        }
        finishItem(itemId, TransferItem.STATE_FAILED, lastError)
    }

    private class UploadOutcome(val ok: Boolean, val retryable: Boolean, val message: String)

    private fun uploadOnce(
        context: Context,
        uri: Uri,
        base: String,
        token: String,
        name: String,
        mime: String,
        size: Long?,
        itemId: String,
    ): UploadOutcome {
        val conn = openConnection(
            FileCodec.uploadUrl(base, name, mime),
            "POST",
            token,
            CONNECT_TIMEOUT_MS,
            UPLOAD_READ_TIMEOUT_MS,
        )
        try {
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", mime)
            if (size != null && size >= 0L) {
                conn.setFixedLengthStreamingMode(size)
            } else {
                conn.setChunkedStreamingMode(BUFFER_BYTES)
            }
            val source = context.contentResolver.openInputStream(uri)
                ?: return UploadOutcome(false, false, "Can't read that file")
            source.use { src ->
                conn.outputStream.use { dst ->
                    copyWithProgress(src, dst, size ?: -1L, itemId)
                }
            }
            val code = conn.responseCode
            if (code in 200..299) return UploadOutcome(true, false, "Sent to your PC")
            val serverError = readErrorBody(conn)
            val message = serverError ?: when (code) {
                401 -> "Device token revoked — re-pair with desktop"
                413 -> "File is too large for notesmex"
                429 -> "Too many uploads at once — try again"
                else -> "Upload failed (HTTP $code)"
            }
            return UploadOutcome(false, code >= 500 || code == 408, message)
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private class DownloadOutcome(val ok: Boolean, val retryable: Boolean, val message: String)

    /** Pull one offered file, save it, then confirm with DELETE. Runs in the background. */
    fun download(context: Context, offer: FileOffer) {
        val app = context.applicationContext
        scope.launch {
            val itemId = "dl:${offer.id}"
            upsert(
                TransferItem(
                    id = itemId,
                    name = offer.name,
                    direction = TransferItem.DIRECTION_DOWNLOAD,
                    state = TransferItem.STATE_RUNNING,
                    bytes = 0L,
                    total = offer.size,
                    message = "Receiving from your PC…",
                ),
            )
            val prefs = PrefsStore(app)
            val token = prefs.deviceToken
            val bases = prefs.serverUrls
            if (!prefs.isPaired || token.isBlank() || bases.isEmpty()) {
                finishItem(itemId, TransferItem.STATE_FAILED, "Pair your PC first")
                return@launch
            }
            var lastError = "Can't reach your PC"
            for (base in bases) {
                val outcome = runCatching {
                    downloadOnce(app, base, token, offer, itemId)
                }.getOrElse { DownloadOutcome(false, true, it.message ?: "Download failed") }
                if (outcome.ok) {
                    deleteOffer(base, token, offer.id)
                    finishItem(itemId, TransferItem.STATE_DONE, outcome.message)
                    return@launch
                }
                lastError = outcome.message
                if (!outcome.retryable) break
            }
            finishItem(itemId, TransferItem.STATE_FAILED, lastError)
        }
    }

    private fun downloadOnce(
        context: Context,
        base: String,
        token: String,
        offer: FileOffer,
        itemId: String,
    ): DownloadOutcome {
        val conn = openConnection(
            FileCodec.fileUrl(base, offer.id),
            "GET",
            token,
            CONNECT_TIMEOUT_MS,
            DOWNLOAD_READ_TIMEOUT_MS,
        )
        try {
            val code = conn.responseCode
            if (code == 404) return DownloadOutcome(false, false, "File expired or already delivered")
            if (code !in 200..299) {
                return DownloadOutcome(false, code >= 500 || code == 408, "Download failed (HTTP $code)")
            }
            val headerName = FileCodec.decodeHeaderName(conn.getHeaderField("X-Notesmex-Name"))
            val name = FileCodec.sanitizeName(headerName ?: offer.name)
            val total = conn.contentLengthLong.takeIf { it > 0L } ?: offer.size
            updateProgress(itemId, 0L, total)
            val savedTo = saveStream(context, conn.inputStream, name, offer.mime, itemId)
            return DownloadOutcome(true, false, "Saved to $savedTo")
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    private fun deleteOffer(base: String, token: String, id: String) {
        runCatching {
            val conn = openConnection(
                FileCodec.fileUrl(base, id),
                "DELETE",
                token,
                CONNECT_TIMEOUT_MS,
                DELETE_TIMEOUT_MS,
            )
            try {
                conn.responseCode
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun saveStream(
        context: Context,
        input: InputStream,
        name: String,
        mime: String,
        itemId: String,
    ): String {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + SAVED_FOLDER)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val inserted = resolver.insert(collection, values) ?: throw IOException("Can't create download")
            try {
                val out = resolver.openOutputStream(inserted) ?: throw IOException("Can't open download")
                out.use { dst ->
                    input.use { src -> copyWithProgress(src, dst, -1L, itemId) }
                }
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(inserted, done, null, null)
                return "Downloads/$SAVED_FOLDER/$name"
            } catch (e: Exception) {
                runCatching { resolver.delete(inserted, null, null) }
                throw e
            }
        }
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), SAVED_FOLDER)
        if (!dir.exists() && !dir.mkdirs()) throw IOException("Can't create download folder")
        var target = File(dir, name)
        if (target.exists()) {
            val dot = name.lastIndexOf('.')
            val base = if (dot > 0) name.substring(0, dot) else name
            val ext = if (dot > 0) name.substring(dot) else ""
            var counter = 2
            while (target.exists() && counter < 1000) {
                target = File(dir, "$base ($counter)$ext")
                counter += 1
            }
        }
        FileOutputStream(target).use { dst ->
            input.use { src -> copyWithProgress(src, dst, -1L, itemId) }
        }
        return target.absolutePath
    }

    private fun copyWithProgress(src: InputStream, dst: OutputStream, total: Long, itemId: String): Long {
        val buffer = ByteArray(BUFFER_BYTES)
        var done = 0L
        var lastReport = 0L
        while (true) {
            val read = src.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            dst.write(buffer, 0, read)
            done += read
            val now = System.currentTimeMillis()
            if (now - lastReport >= PROGRESS_REPORT_MS || (total > 0L && done >= total)) {
                lastReport = now
                updateProgress(itemId, done, total)
            }
        }
        dst.flush()
        updateProgress(itemId, done, total)
        return done
    }

    private fun queryMeta(context: Context, uri: Uri): Pair<String?, Long?> {
        var name: String? = null
        var size: Long? = null
        runCatching {
            val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) name = cursor.getString(nameIdx)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        }
        return name to size
    }

    private fun readErrorBody(conn: HttpURLConnection): String? = runCatching {
        val raw = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        if (raw.isNullOrBlank()) null else JSONObject(raw).optString("error", "").trim().ifEmpty { null }
    }.getOrNull()

    private fun openConnection(
        url: String,
        method: String,
        token: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutMs
        conn.useCaches = false
        conn.setRequestProperty("Authorization", "Bearer $token")
        return conn
    }

    private fun upsert(item: TransferItem) {
        _items.update { list ->
            listOf(item) + list.filter { it.id != item.id }.take((MAX_ITEMS - 1).coerceAtLeast(0))
        }
    }

    private fun updateProgress(id: String, bytes: Long, total: Long = -1L) {
        _items.update { list ->
            list.map { item ->
                if (item.id != id) item
                else item.copy(
                    bytes = bytes,
                    total = if (total > 0L) total else item.total,
                )
            }
        }
    }

    private fun finishItem(id: String, state: String, message: String) {
        _items.update { list ->
            list.map { item ->
                if (item.id != id) item
                else item.copy(
                    state = state,
                    message = message,
                    tsMs = System.currentTimeMillis(),
                    bytes = if (state == TransferItem.STATE_DONE && item.total > 0L) item.total else item.bytes,
                )
            }
        }
    }
}
