package com.omacom.omawrite.sync

import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale

/** One PC -> phone file offer (`file.offer` event payload). */
data class FileOffer(
    val id: String,
    val name: String,
    val size: Long,
    val mime: String,
    val expiresAtMs: Long = 0L,
)

data class SharePayload(val kind: String, val text: String)

/**
 * Pure file-transfer and share-intent rules (spec §4.2, §4.5): offer parsing,
 * name/MIME hygiene, upload URL building and share classification.
 */
object FileCodec {
    const val DEFAULT_MIME = "application/octet-stream"
    const val MAX_NAME_BYTES = 180
    const val SHARE_TEXT_MAX_BYTES = 8 * 1024
    private val UUID_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val MIME_RE = Regex("^[a-z0-9][a-z0-9!#$&^_.+-]{0,126}/[a-z0-9][a-z0-9!#$&^_.+-]{0,126}$")

    fun sanitizeMime(raw: String?): String {
        val mime = (raw ?: "").trim().lowercase()
        return if (MIME_RE.matches(mime)) mime else DEFAULT_MIME
    }

    /**
     * Local name hygiene: last path component only, no control chars, no
     * leading dots/spaces, `..` neutralised, capped at 180 UTF-8 bytes.
     */
    fun sanitizeName(raw: String?): String {
        var name = raw ?: ""
        name = name.split('/', '\\').filter { it.isNotEmpty() }.lastOrNull() ?: ""
        name = name.replace(Regex("[\\u0000-\\u001f\\u007f]"), "")
        name = name.trimStart('.', ' ')
        name = name.replace(Regex("\\.{2,}"), "_")
        name = name.trimEnd('.', ' ')
        if (name.toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES) {
            val dot = name.lastIndexOf('.')
            var base = name
            var ext = ""
            if (dot > 0) {
                val candidate = name.substring(dot)
                if (candidate.length > 1 && candidate.toByteArray(Charsets.UTF_8).size <= 32) {
                    ext = candidate
                    base = name.substring(0, dot)
                }
            }
            val room = (MAX_NAME_BYTES - ext.toByteArray(Charsets.UTF_8).size).coerceAtLeast(1)
            name = NotificationCodec.truncateUtf8(base, room) + ext
        }
        name = name.trimEnd('.', ' ')
        return if (name.isEmpty()) "file" else name
    }

    /** Parse and validate a `file.offer` payload; null when malformed. */
    fun parseOffer(data: JSONObject): FileOffer? {
        val id = data.optString("id", "").trim().lowercase()
        if (!UUID_RE.matches(id)) return null
        val rawSize = data.optLong("size", -1L)
        if (rawSize < 0L) return null
        val name = sanitizeName(data.optString("name", ""))
        val mime = sanitizeMime(data.optString("mime", DEFAULT_MIME))
        return FileOffer(
            id = id,
            name = name,
            size = rawSize,
            mime = mime,
            expiresAtMs = data.optLong("expiresAtMs", 0L),
        )
    }

    fun queryEncode(value: String): String =
        URLEncoder.encode(value, "UTF-8")
            .replace("+", "%20")
            .replace("*", "%2A")
            .replace("%7E", "~")

    fun uploadUrl(base: String, name: String, mime: String): String =
        "${base.trimEnd('/')}/api/files?name=${queryEncode(sanitizeName(name))}&mime=${queryEncode(sanitizeMime(mime))}"

    fun fileUrl(base: String, id: String): String = "${base.trimEnd('/')}/api/files/$id"

    /** `X-Notesmex-Name` is percent-encoded when it is not printable ASCII. */
    fun decodeHeaderName(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (!value.contains('%')) return value
        return runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrNull()
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return ""
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.0f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        return String.format(Locale.US, "%.2f GB", mb / 1024.0)
    }

    fun progressPercent(done: Long, total: Long): Int {
        if (total <= 0L) return -1
        return ((done.coerceAtLeast(0L) * 100L) / total).coerceIn(0L, 100L).toInt()
    }
}

/** Share-sheet text/URL classification for `share.text` (spec §4.1). */
object ShareTextCodec {
    fun classify(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return "text"
        val lower = trimmed.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return "text"
        val parsed = runCatching { java.net.URI(trimmed) }.getOrNull() ?: return "text"
        val scheme = parsed.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return "text"
        return if (parsed.host.isNullOrEmpty()) "text" else "url"
    }

    fun payload(raw: String): SharePayload? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val capped = NotificationCodec.truncateUtf8(text, FileCodec.SHARE_TEXT_MAX_BYTES).trim()
        if (capped.isEmpty()) return null
        return SharePayload(kind = classify(capped), text = capped)
    }

    fun toJson(payload: SharePayload): JSONObject = JSONObject().apply {
        put("kind", payload.kind)
        put("text", payload.text)
    }
}
