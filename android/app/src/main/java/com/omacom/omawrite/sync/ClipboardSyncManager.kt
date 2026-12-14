package com.omacom.omawrite.sync

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Base64
import androidx.core.content.FileProvider
import com.omacom.omawrite.data.PrefsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class ClipboardSyncManager(
    private val context: Context,
    private val prefs: PrefsStore,
) {
    private val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    /**
     * Reads current Android clipboard (plain text OR image URI) and pushes to PC if changed.
     * Safe to call whenever the app or floating overlay has focus.
     *
     * Background reads are best-effort only: Android restricts clipboard
     * access to the focused/IME app (and some OEMs return null/empty or a
     * stale clip to background services), so a `false` return can mean
     * "not readable right now" rather than "clipboard empty/unchanged".
     * Callers must treat false as retryable, not as proof there is nothing
     * to push (BackgroundSyncService keeps such pushes pending and retries).
     */
    suspend fun pushLocalClipboard(activeBaseUrl: String): Boolean = withContext(Dispatchers.IO) {
        if (!prefs.isPaired || !prefs.clipboardSyncEnabled) return@withContext false
        val clip = runCatching { clipboard.primaryClip }.getOrNull() ?: return@withContext false
        if (clip.itemCount == 0) return@withContext false

        val item = clip.getItemAt(0)
        val uri = item.uri
        if (uri != null) {
            val mime = context.contentResolver.getType(uri).orEmpty()
            if (mime.startsWith("image/")) {
                val bytes = runCatching {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                }.getOrNull() ?: return@withContext false
                if (bytes.isEmpty() || bytes.size > 12 * 1024 * 1024) return@withContext false
                val sha = sha256Hex(bytes)
                if (sha == prefs.lastClipboardSha) return@withContext false

                val payload = JSONObject().apply {
                    put("kind", "image")
                    put("mime", mime)
                    put("dataBase64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                }
                val ok = putClipboard(activeBaseUrl, payload)
                if (ok) prefs.lastClipboardSha = sha
                return@withContext ok
            }
        }

        val text = runCatching { item.coerceToText(context)?.toString() }.getOrNull().orEmpty()
        if (text.isBlank()) return@withContext false
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > 512 * 1024) return@withContext false
        val sha = sha256Hex(bytes)
        if (sha == prefs.lastClipboardSha) return@withContext false

        val payload = JSONObject().apply {
            put("kind", "text")
            put("mime", "text/plain")
            put("text", text)
        }
        val ok = putClipboard(activeBaseUrl, payload)
        if (ok) prefs.lastClipboardSha = sha
        ok
    }

    /**
     * Pulls latest PC clipboard item (text OR PNG/JPEG/WebP image) and writes directly
     * into Android's system clipboard with loop prevention.
     */
    suspend fun pullRemoteClipboard(activeBaseUrl: String): String? = withContext(Dispatchers.IO) {
        if (!prefs.isPaired || !prefs.clipboardSyncEnabled) return@withContext null
        val since = prefs.lastClipboardSha
        val urlStr = if (since.isNotBlank()) {
            "$activeBaseUrl/api/clipboard?sinceSha=$since"
        } else {
            "$activeBaseUrl/api/clipboard"
        }
        val res = httpGet(urlStr) ?: return@withContext null
        val root = runCatching { JSONObject(res) }.getOrNull() ?: return@withContext null
        if (!root.optBoolean("changed", false)) return@withContext null
        val item = root.optJSONObject("item") ?: return@withContext null
        val sha = item.optString("sha256").trim()
        if (sha.isBlank() || sha == prefs.lastClipboardSha) return@withContext null

        val kind = item.optString("kind")
        if (kind == "image") {
            val mime = item.optString("mime", "image/png")
            val b64 = item.optString("dataBase64")
            if (b64.isBlank()) return@withContext null
            val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return@withContext null
            val ext = when {
                mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
                mime.contains("webp") -> "webp"
                else -> "png"
            }
            val dir = File(context.cacheDir, "clipboard_sync").apply { mkdirs() }
            val outFile = File(dir, "pc_clip.$ext")
            outFile.writeBytes(bytes)
            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                outFile
            )
            prefs.lastClipboardSha = sha
            withContext(Dispatchers.Main) {
                clipboard.setPrimaryClip(ClipData.newUri(context.contentResolver, "Omawrite Image", contentUri))
            }
            return@withContext "Synced image from PC"
        }

        if (kind == "text") {
            val text = item.optString("text")
            if (text.isBlank()) return@withContext null
            prefs.lastClipboardSha = sha
            withContext(Dispatchers.Main) {
                clipboard.setPrimaryClip(ClipData.newPlainText("Omawrite PC", text))
            }
            return@withContext "Synced text from PC"
        }
        null
    }

    private fun putClipboard(baseUrl: String, payload: JSONObject): Boolean = runCatching {
        val conn = (URL("$baseUrl/api/clipboard").openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            connectTimeout = 4000
            readTimeout = 8000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer ${prefs.deviceToken}")
        }
        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
        val ok = conn.responseCode in 200..299
        conn.disconnect()
        ok
    }.getOrDefault(false)

    private fun httpGet(urlStr: String): String? = runCatching {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 3000
            readTimeout = 6000
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer ${prefs.deviceToken}")
        }
        val code = conn.responseCode
        val text = if (code in 200..299) {
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } else {
            null
        }
        conn.disconnect()
        text
    }.getOrNull()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
