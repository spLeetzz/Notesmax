package com.omacom.omawrite.ui.device

import org.json.JSONException
import org.json.JSONObject

/** Latest clipboard item the PC daemon reports from `GET /api/clipboard`. */
data class LatestClip(
    val kind: String,
    val mime: String,
    val text: String,
    val sha256: String,
    val sourceDevice: String,
    val updatedAtMs: Long,
) {
    val isImage: Boolean get() = kind == "image"

    fun preview(maxChars: Int = ClipboardShareLogic.MAX_PREVIEW_CHARS): String {
        if (isImage) return if (mime.isBlank()) "Image" else "Image · $mime"
        val collapsed = ClipboardShareLogic.collapse(text)
        if (collapsed.isEmpty()) return "Empty clip"
        return if (collapsed.length <= maxChars) collapsed else collapsed.take(maxChars - 1).trimEnd() + "…"
    }
}

/** Result of a manual "Send now" clipboard push, decoupled from Android types for JVM tests. */
enum class PushOutcome { PUSHED, ALREADY_SYNCED, SKIPPED, FAILED }

/** Validated `share.text` payload or the reason it cannot be sent. */
sealed class ShareInput {
    data class Ready(val kind: String, val text: String) : ShareInput()
    object Empty : ShareInput()
    object TooLong : ShareInput()
}

/** Pure clipboard/share decoding and wording, unit-tested on the JVM. */
object ClipboardShareLogic {
    const val MAX_SHARE_BYTES = 8 * 1024
    const val MAX_PREVIEW_CHARS = 72

    fun parseLatestClip(body: String?): LatestClip? {
        if (body.isNullOrBlank()) return null
        val root = try {
            JSONObject(body)
        } catch (e: JSONException) {
            return null
        }
        if (!root.optBoolean("changed", false)) return null
        val item = root.optJSONObject("item") ?: return null
        val kind = item.optString("kind", "").trim()
        if (kind != "text" && kind != "image") return null
        return LatestClip(
            kind = kind,
            mime = item.optString("mime", "").trim(),
            text = if (kind == "text") item.optString("text", "") else "",
            sha256 = item.optString("sha256", "").trim(),
            sourceDevice = item.optString("sourceDevice", "").trim(),
            updatedAtMs = item.optLong("updatedAtMs", 0L),
        )
    }

    fun collapse(text: String): String = text.replace(Regex("\\s+"), " ").trim()

    fun clipSubtitle(clip: LatestClip?): String =
        if (clip == null) "Send phone clipboard to PC" else clip.preview(MAX_PREVIEW_CHARS)

    fun clipAge(updatedAtMs: Long, nowMs: Long): String {
        if (updatedAtMs <= 0L) return ""
        val sec = (nowMs - updatedAtMs).coerceAtLeast(0L) / 1000L
        return when {
            sec < 10 -> "just now"
            sec < 60 -> "${sec}s ago"
            sec < 3600 -> "${sec / 60}m ago"
            sec < 86400 -> "${sec / 3600}h ago"
            else -> "${sec / 86400}d ago"
        }
    }

    fun isUrl(text: String): Boolean {
        val lower = text.lowercase()
        val prefix = when {
            lower.startsWith("https://") -> "https://"
            lower.startsWith("http://") -> "http://"
            else -> return false
        }
        val rest = text.substring(prefix.length)
        if (rest.isEmpty() || rest.any { it.isWhitespace() }) return false
        val host = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        return host.isNotBlank() && host.contains('.')
    }

    fun classifyShare(raw: String): ShareInput {
        val text = raw.trim()
        if (text.isEmpty()) return ShareInput.Empty
        if (text.toByteArray(Charsets.UTF_8).size > MAX_SHARE_BYTES) return ShareInput.TooLong
        return ShareInput.Ready(kind = if (isUrl(text)) "url" else "text", text = text)
    }

    fun pushStatusMessage(outcome: PushOutcome): String = when (outcome) {
        PushOutcome.PUSHED -> "Sent to your PC"
        PushOutcome.ALREADY_SYNCED -> "Already on your PC"
        PushOutcome.SKIPPED -> "Nothing to send — clipboard is empty, sensitive, or sync is off"
        PushOutcome.FAILED -> "Couldn't send — check that your PC is online"
    }

    fun shareStatusMessage(ok: Boolean): String =
        if (ok) "Sent to your PC" else "Couldn't send — check that your PC is online"

    fun pingStatusMessage(ok: Boolean): String =
        if (ok) "Ping sent — your PC chimed ✓" else "Couldn't reach your PC — is it online?"

    fun baseCandidates(serverUrls: List<String>): List<String> =
        serverUrls.map { it.trim().trimEnd('/') }.filter { it.isNotBlank() }.distinct()
}
