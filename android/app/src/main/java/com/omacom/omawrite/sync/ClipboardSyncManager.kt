package com.omacom.omawrite.sync

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.util.Base64
import android.util.Log
import androidx.core.content.FileProvider
import com.omacom.omawrite.data.PrefsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

class ClipboardSyncManager(
    private val context: Context,
    private val prefs: PrefsStore,
) {
    private val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    companion object {
        private const val TAG = "ClipboardSyncManager"

        /** Mirrors sync-daemon clipboard.ts MAX_TEXT_BYTES (512 KiB of UTF-8). */
        const val MAX_TEXT_BYTES = 512 * 1024

        /** Mirrors sync-daemon clipboard.ts MAX_IMAGE_BYTES (12 MiB). */
        const val MAX_IMAGE_BYTES = 12 * 1024 * 1024

        /** Upper bound for one GET /api/clipboard response body (base64 + envelope). */
        const val MAX_PULL_RESPONSE_BYTES = 18 * 1024 * 1024
    }

    /** Distinguishes the reasons [pushLocalClipboardResult] did not push. */
    enum class PushResult {
        /** Pushed to the PC; [PrefsStore.lastClipboardSha] updated. */
        PUSHED,

        /**
         * Clipboard content is already the last synced content (sha match).
         * Includes the echo of a PC-originated clip written by
         * [pullRemoteClipboard]: that path sets `lastClipboardSha` before
         * `setPrimaryClip`, so the clip-listener echo resolves to this and
         * callers can clear their pending flag instead of retrying it.
         */
        ALREADY_SYNCED,

        /**
         * This clip must never (or currently cannot) be pushed: sensitive,
         * blank, oversized, or clipboard sync is off/unpaired. Retrying this
         * clip cannot succeed; a new copy/manual push re-arms pushers.
         */
        SKIPPED,

        /**
         * Retryable failure: clipboard unreadable in the background
         * (null/empty primary clip, unreadable image bytes) or the PUT
         * failed. Callers must keep the push pending, not drop it.
         */
        FAILED,
    }

    /**
     * Reads current Android clipboard (plain text OR image URI) and pushes to PC if changed.
     * Safe to call whenever the app or floating overlay has focus.
     *
     * Background reads are best-effort only: Android restricts clipboard
     * access to the focused/IME app (and some OEMs return null/empty or a
     * stale clip to background services), so use [pushLocalClipboardResult]
     * when the distinction matters: [PushResult.FAILED] means "not readable
     * right now" and must stay pending, while
     * [PushResult.ALREADY_SYNCED]/[PushResult.SKIPPED] mean this clip needs
     * no (further) push. [pushLocalClipboard] keeps the old Boolean shape
     * (`true` only for [PushResult.PUSHED]) for simple callers.
     */
    suspend fun pushLocalClipboard(activeBaseUrl: String): Boolean =
        pushLocalClipboardResult(activeBaseUrl) == PushResult.PUSHED

    suspend fun pushLocalClipboardResult(activeBaseUrl: String): PushResult =
        withContext(Dispatchers.IO) {
        if (!prefs.isPaired || !prefs.clipboardSyncEnabled) return@withContext PushResult.SKIPPED
        val clip = runCatching { clipboard.primaryClip }.getOrNull()
            ?: return@withContext PushResult.FAILED
        if (clip.itemCount == 0) return@withContext PushResult.FAILED
        // Password-manager / sensitive clips never leave this device.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && clip.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true)
            return@withContext PushResult.SKIPPED

        val item = clip.getItemAt(0)
        val uri = item.uri
        if (uri != null) {
            val mime = context.contentResolver.getType(uri).orEmpty()
            if (mime.startsWith("image/")) {
                // Cap-while-reading: never pull a huge image into memory.
                val outcome = runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        ClipboardLimits.readCapped(input, MAX_IMAGE_BYTES)
                    }
                }.getOrNull() ?: return@withContext PushResult.FAILED
                val bytes = when (outcome) {
                    is ClipboardLimits.ReadOutcome.Data -> outcome.bytes
                    ClipboardLimits.ReadOutcome.Empty -> return@withContext PushResult.FAILED
                    ClipboardLimits.ReadOutcome.Oversized -> {
                        Log.w(TAG, "Skipping oversized clipboard image (> $MAX_IMAGE_BYTES bytes)")
                        return@withContext PushResult.SKIPPED
                    }
                }
                val sha = sha256Hex(bytes)
                if (sha == prefs.lastClipboardSha) return@withContext PushResult.ALREADY_SYNCED

                val payload = JSONObject().apply {
                    put("kind", "image")
                    put("mime", mime)
                    put("dataBase64", Base64.encodeToString(bytes, Base64.NO_WRAP))
                }
                val ok = putClipboard(activeBaseUrl, payload)
                if (ok) prefs.lastClipboardSha = sha
                return@withContext if (ok) PushResult.PUSHED else PushResult.FAILED
            }
        }

        val text = runCatching { item.coerceToText(context)?.toString() }.getOrNull().orEmpty()
        if (text.isBlank()) return@withContext PushResult.SKIPPED
        if (text.length > MAX_TEXT_BYTES) return@withContext PushResult.SKIPPED
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_TEXT_BYTES) return@withContext PushResult.SKIPPED
        val sha = sha256Hex(bytes)
        if (sha == prefs.lastClipboardSha) return@withContext PushResult.ALREADY_SYNCED

        val payload = JSONObject().apply {
            put("kind", "text")
            put("mime", "text/plain")
            put("text", text)
        }
        val ok = putClipboard(activeBaseUrl, payload)
        if (ok) prefs.lastClipboardSha = sha
        if (ok) PushResult.PUSHED else PushResult.FAILED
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
            // Reject oversize pulls from the base64 length before decoding
            // (avoids allocating a giant buffer just to discard it).
            val estimatedBytes = ClipboardLimits.base64DecodedByteLength(b64)
            if (estimatedBytes > MAX_IMAGE_BYTES) {
                Log.w(TAG, "Skipping oversized pulled image: ~$estimatedBytes bytes > MAX_IMAGE_BYTES ($MAX_IMAGE_BYTES)")
                return@withContext null
            }
            val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return@withContext null
            // Cap enforced BEFORE writeBytes/setPrimaryClip: oversize pulls
            // are skipped whole (no partial file, no clipboard write, no
            // lastClipboardSha update), never logged with clip content.
            if (bytes.size > MAX_IMAGE_BYTES) {
                Log.w(TAG, "Skipping oversized pulled image: ${bytes.size} bytes > MAX_IMAGE_BYTES ($MAX_IMAGE_BYTES)")
                return@withContext null
            }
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
                clipboard.setPrimaryClip(
                    sensitiveClip(ClipData.newUri(context.contentResolver, "Omawrite Image", contentUri))
                )
            }
            // Drop screenshots pulled earlier (pc_clip.* with another
            // extension) so they don't accumulate in cache. The new file
            // stays: the clipboard URI above points at it.
            runCatching {
                val writtenAt = outFile.lastModified()
                dir.listFiles()
                    ?.filter { it.name.startsWith("pc_clip.") }
                    ?.filter { it.absolutePath != outFile.absolutePath && it.lastModified() < writtenAt }
                    ?.forEach { it.delete() }
            }
            return@withContext "Synced image from PC"
        }

        if (kind == "text") {
            val text = item.optString("text")
            if (text.isBlank()) return@withContext null
            // Cap is on UTF-8 encoded bytes (mirrors daemon), checked BEFORE
            // lastClipboardSha/setPrimaryClip: oversize pulls are skipped
            // whole (no partial clipboard write), never logged with content.
            val utf8Size = text.toByteArray(Charsets.UTF_8).size
            if (utf8Size > MAX_TEXT_BYTES) {
                Log.w(TAG, "Skipping oversized pulled text: $utf8Size UTF-8 bytes > MAX_TEXT_BYTES ($MAX_TEXT_BYTES)")
                return@withContext null
            }
            prefs.lastClipboardSha = sha
            withContext(Dispatchers.Main) {
                clipboard.setPrimaryClip(sensitiveClip(ClipData.newPlainText("Omawrite PC", text)))
            }
            return@withContext "Synced text from PC"
        }
        null
    }

    /**
     * Marks a PC-originated clip sensitive (API 33+) so paste previews and
     * other apps treat it as sensitive content. [pushLocalClipboard] also
     * skips such clips via its EXTRA_IS_SENSITIVE check, on top of the sha
     * loop prevention. Best-effort: any failure returns the clip unchanged.
     */
    private fun sensitiveClip(clip: ClipData): ClipData {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return runCatching {
                val description = clip.description ?: return@runCatching clip
                val mimeTypes = description.filterMimeTypes("*/*")
                if (mimeTypes == null || mimeTypes.isEmpty()) {
                    val extras = description.extras ?: PersistableBundle()
                    extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    description.extras = extras
                    clip
                } else {
                    // Clone the description: extras on the ClipData-owned
                    // copy are not reliably mutable across OEM builds.
                    val cloned = ClipDescription(description.label ?: "Omawrite", mimeTypes)
                    val extras = cloned.extras ?: PersistableBundle()
                    extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                    cloned.extras = extras
                    ClipData(cloned, clip.getItemAt(0))
                }
            }.getOrElse { clip }
        }
        return clip
    }

    private fun putClipboard(baseUrl: String, payload: JSONObject): Boolean = runCatching {
        // Raw HttpURLConnection path (not SyncEngine.httpRequest): declare the
        // exact body length up front instead of chunked streaming.
        val bodyBytes = payload.toString().toByteArray(Charsets.UTF_8)
        val conn = (URL("$baseUrl/api/clipboard").openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            connectTimeout = 4000
            readTimeout = 8000
            doOutput = true
            setFixedLengthStreamingMode(bodyBytes.size)
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Authorization", "Bearer ${prefs.deviceToken}")
        }
        conn.outputStream.use { it.write(bodyBytes) }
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
            conn.inputStream.use { input ->
                when (val outcome = ClipboardLimits.readCapped(input, MAX_PULL_RESPONSE_BYTES)) {
                    is ClipboardLimits.ReadOutcome.Data -> String(outcome.bytes, Charsets.UTF_8)
                    else -> null
                }
            }
        } else {
            null
        }
        conn.disconnect()
        text
    }.getOrNull()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
