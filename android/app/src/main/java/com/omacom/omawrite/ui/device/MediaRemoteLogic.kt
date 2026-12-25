package com.omacom.omawrite.ui.device

import org.json.JSONObject
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** PC media state as returned by `GET /api/devices` (`media`) and `POST /api/media/command`. */
data class PcMedia(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val playing: Boolean = false,
    val positionMs: Long? = null,
) {
    val label: String
        get() = when {
            title.isNotBlank() && artist.isNotBlank() -> "$title — $artist"
            title.isNotBlank() -> title
            artist.isNotBlank() -> artist
            else -> ""
        }
}

/** Pure media command/state encoding for the daemon's media feature (spec §4.2). */
object MediaCodec {
    val ACTIONS: List<String> = listOf("playPause", "next", "prev", "stop")

    fun parseMediaObject(obj: JSONObject?): PcMedia? {
        if (obj == null) return null
        val title = obj.optString("title", "")
        val artist = obj.optString("artist", "")
        val album = obj.optString("album", "")
        val playing = obj.optBoolean("playing", false)
        if (title.isBlank() && artist.isBlank() && album.isBlank() && !playing) return null
        val position = if (obj.has("positionMs") && !obj.isNull("positionMs")) {
            val p = obj.optLong("positionMs", -1L)
            if (p >= 0L) p else null
        } else {
            null
        }
        return PcMedia(title = title, artist = artist, album = album, playing = playing, positionMs = position)
    }

    /** `media` field of a `GET /api/devices` body; null when nothing is playing or the body is malformed. */
    fun parseDevicesMedia(body: String): PcMedia? {
        val obj = try {
            JSONObject(body)
        } catch (e: Exception) {
            return null
        }
        return parseMediaObject(obj.optJSONObject("media"))
    }

    /** `media` field of a `POST /api/media/command` response (`{ok, media}`). */
    fun parseCommandResponse(body: String): PcMedia? {
        val obj = try {
            JSONObject(body)
        } catch (e: Exception) {
            return null
        }
        return parseMediaObject(obj.optJSONObject("media"))
    }

    fun commandBody(action: String): JSONObject = JSONObject().put("action", action)
}

/** Daemon error body `{error}` extraction plus user-facing wording for media/remote statuses. */
object FeatureStatus {
    fun errorDetail(body: String): String {
        val obj = try {
            JSONObject(body)
        } catch (e: Exception) {
            return ""
        }
        return obj.optString("error", "")
    }

    fun mediaError(status: Int, body: String): String {
        val detail = errorDetail(body)
        return when (status) {
            400 -> if (detail.isNotBlank()) "Bad request: $detail" else "Bad request"
            401 -> "Device token revoked — re-pair with desktop"
            404, 405 -> "Update notesmex on your PC to control media"
            413 -> "Request too large"
            502 -> if (detail.isNotBlank()) "PC media command failed: $detail" else "PC media command failed"
            503 -> "No media player on your PC (playerctl not available)"
            else -> if (status in 200..299) "" else "PC returned HTTP $status"
        }
    }

    fun remoteError(status: Int, body: String): String {
        val detail = errorDetail(body)
        return when (status) {
            400 -> if (detail.isNotBlank()) "Rejected: $detail" else "Rejected by your PC"
            401 -> "Device token revoked — re-pair with desktop"
            404, 405 -> "Update notesmex on your PC to enable remote input"
            409 -> "Not armed on your PC — open Remote in notesmex on the PC"
            413 -> "Input too large"
            429 -> "Too fast — throttling"
            502 -> if (detail.isNotBlank()) detail else "PC input command failed"
            503 -> if (detail.isNotBlank()) "$detail on your PC" else "Remote input unavailable on your PC"
            else -> if (status in 200..299) "" else "PC returned HTTP $status"
        }
    }
}

/** Everything a phone can send to `POST /api/remote/input`. */
sealed class RemoteInput {
    data class Move(val dx: Int, val dy: Int) : RemoteInput()
    data class Click(val button: String = "left") : RemoteInput()
    data class Scroll(val dx: Int, val dy: Int) : RemoteInput()
    data class Key(val key: String) : RemoteInput()
    data class Text(val text: String) : RemoteInput()

    fun toJson(): JSONObject = when (this) {
        is Move -> JSONObject().put("kind", "move").put("dx", dx).put("dy", dy)
        is Click -> JSONObject().put("kind", "click").put("button", button)
        is Scroll -> JSONObject().put("kind", "scroll").put("dx", dx).put("dy", dy)
        is Key -> JSONObject().put("kind", "key").put("key", key)
        is Text -> JSONObject().put("kind", "text").put("text", text)
    }

    val continuous: Boolean
        get() = this is Move || this is Scroll
}

/** Key row keysyms accepted by `wtype -k` and the daemon's keysym whitelist. */
object RemoteKeys {
    val ESCAPE = RemoteInput.Key("Escape")
    val BACKSPACE = RemoteInput.Key("BackSpace")
    val TAB = RemoteInput.Key("Tab")
    val ENTER = RemoteInput.Key("Return")
    val LEFT = RemoteInput.Key("Left")
    val DOWN = RemoteInput.Key("Down")
    val UP = RemoteInput.Key("Up")
    val RIGHT = RemoteInput.Key("Right")

    val ROW: List<Pair<String, RemoteInput.Key>> = listOf(
        "Esc" to ESCAPE,
        "⌫" to BACKSPACE,
        "Tab" to TAB,
        "↵" to ENTER,
        "←" to LEFT,
        "↓" to DOWN,
        "↑" to UP,
        "→" to RIGHT,
    )
}

/** Mirrors the daemon's text validation so the tile can explain a rejection before sending. */
object RemoteText {
    const val MAX_BYTES = 4096

    fun validate(text: String): String? = when {
        text.isEmpty() -> "Type some text first"
        text.contains('\u0000') -> "Text can't contain NUL characters"
        text.startsWith("-") -> "Text can't start with '-'"
        text.toByteArray(Charsets.UTF_8).size > MAX_BYTES -> "Text is over 4 KB — type it in parts"
        else -> null
    }

    fun toInput(text: String): RemoteInput.Text? =
        if (validate(text) == null) RemoteInput.Text(text) else null
}

/** Merge queued continuous inputs (pointer moves, scroll steps) into fewer requests. */
object RemoteCoalescer {
    private const val MAX_MOVE = 2000
    private const val MAX_SCROLL = 10

    fun coalesce(items: List<RemoteInput>): List<RemoteInput> {
        val out = mutableListOf<RemoteInput>()
        var moveX = 0
        var moveY = 0
        var scrollX = 0
        var scrollY = 0
        fun flushMove() {
            if (moveX != 0 || moveY != 0) {
                out += RemoteInput.Move(
                    moveX.coerceIn(-MAX_MOVE, MAX_MOVE),
                    moveY.coerceIn(-MAX_MOVE, MAX_MOVE),
                )
                moveX = 0
                moveY = 0
            }
        }
        fun flushScroll() {
            if (scrollX != 0 || scrollY != 0) {
                val sx = scrollX.coerceIn(-MAX_SCROLL, MAX_SCROLL)
                val sy = scrollY.coerceIn(-MAX_SCROLL, MAX_SCROLL)
                if (sx != 0 || sy != 0) out += RemoteInput.Scroll(sx, sy)
                scrollX = 0
                scrollY = 0
            }
        }
        for (item in items) {
            when (item) {
                is RemoteInput.Move -> {
                    flushScroll()
                    moveX += item.dx
                    moveY += item.dy
                }
                is RemoteInput.Scroll -> {
                    flushMove()
                    scrollX += item.dx
                    scrollY += item.dy
                }
                else -> {
                    flushMove()
                    flushScroll()
                    out += item
                }
            }
        }
        flushMove()
        flushScroll()
        return out
    }
}

/**
 * Pure touchpad gesture state machine: feed pointer samples, get daemon inputs.
 *
 * - one-finger drag -> relative [RemoteInput.Move] (accumulated; read via [drain])
 * - one-finger tap  -> `click left` (returned from [up])
 * - two-finger tap  -> `click right` (returned from [up])
 * - two-finger drag -> wheel [RemoteInput.Scroll] (accumulated; read via [drain])
 *
 * Scroll sign follows the fingers: dragging down yields positive `dy` (wheel down).
 */
class RemoteGestureTracker(
    private val tapSlopPx: Float = 24f,
    private val tapMaxMs: Long = 320L,
    private val scrollStepPx: Float = 40f,
    private val maxMovePerEvent: Int = 400,
    private val maxScrollStepsPerEvent: Int = 10,
) {
    private data class Pointer(val downX: Float, val downY: Float, var x: Float, var y: Float)

    private enum class Mode { TAP, MOVE, SCROLL, DONE }

    private val pointers = LinkedHashMap<Int, Pointer>()
    private var downAtMs = 0L
    private var movedPx = 0f
    private var twoFingersSeen = false
    private var mode = Mode.DONE
    private var lastCentroidX: Float? = null
    private var lastCentroidY: Float? = null
    private var pendingMoveX = 0f
    private var pendingMoveY = 0f
    private var pendingScrollX = 0f
    private var pendingScrollY = 0f

    @Synchronized
    fun down(id: Int, x: Float, y: Float, tMs: Long) {
        if (pointers.isEmpty()) {
            downAtMs = tMs
            movedPx = 0f
            twoFingersSeen = false
            mode = Mode.TAP
            lastCentroidX = null
            lastCentroidY = null
            pendingMoveX = 0f
            pendingMoveY = 0f
            pendingScrollX = 0f
            pendingScrollY = 0f
        }
        pointers[id] = Pointer(x, y, x, y)
        if (pointers.size >= 2) {
            twoFingersSeen = true
            if (pointers.size == 2) {
                lastCentroidX = centroidX()
                lastCentroidY = centroidY()
                if (mode == Mode.MOVE) {
                    mode = Mode.SCROLL
                    clearPending()
                    lastCentroidX = centroidX()
                    lastCentroidY = centroidY()
                }
            }
        }
    }

    @Synchronized
    fun move(id: Int, x: Float, y: Float, tMs: Long) {
        val p = pointers[id] ?: return
        val dx = x - p.x
        val dy = y - p.y
        p.x = x
        p.y = y
        when (mode) {
            Mode.DONE -> return
            Mode.TAP -> {
                movedPx += sqrt(dx * dx + dy * dy)
                if (movedPx > tapSlopPx) {
                    mode = if (pointers.size >= 2) Mode.SCROLL else Mode.MOVE
                    lastCentroidX = centroidX()
                    lastCentroidY = centroidY()
                    pendingMoveX = 0f
                    pendingMoveY = 0f
                    pendingScrollX = 0f
                    pendingScrollY = 0f
                }
            }
            Mode.MOVE -> {
                if (pointers.size >= 2) {
                    mode = Mode.SCROLL
                    lastCentroidX = centroidX()
                    lastCentroidY = centroidY()
                    return
                }
                pendingMoveX += dx
                pendingMoveY += dy
            }
            Mode.SCROLL -> {
                val cx = centroidX()
                val cy = centroidY()
                val lx = lastCentroidX
                val ly = lastCentroidY
                lastCentroidX = cx
                lastCentroidY = cy
                if (lx != null && ly != null && pointers.size >= 2) {
                    pendingScrollX += cx - lx
                    pendingScrollY += cy - ly
                }
            }
        }
    }

    @Synchronized
    fun up(id: Int, x: Float, y: Float, tMs: Long): List<RemoteInput> {
        val p = pointers.remove(id) ?: return emptyList()
        if (mode == Mode.DONE) {
            if (pointers.isEmpty()) clearPointers()
            return emptyList()
        }
        if (mode == Mode.TAP) {
            val ex = x - p.x
            val ey = y - p.y
            movedPx += sqrt(ex * ex + ey * ey)
            if (movedPx > tapSlopPx) {
                mode = Mode.MOVE
                clearPending()
            }
        }
        if (pointers.isNotEmpty()) {
            lastCentroidX = null
            lastCentroidY = null
            return emptyList()
        }
        val elapsed = tMs - downAtMs
        val isTap = mode == Mode.TAP && movedPx <= tapSlopPx && elapsed in 0..tapMaxMs
        val clicks: List<RemoteInput> = when {
            !isTap -> emptyList()
            twoFingersSeen -> listOf(RemoteInput.Click("right"))
            else -> listOf(RemoteInput.Click("left"))
        }
        mode = Mode.DONE
        clearPointers()
        return clicks
    }

    /** Continuous inputs accumulated since the previous drain (moves only, or scroll steps). */
    @Synchronized
    fun drain(): List<RemoteInput> {
        val out = mutableListOf<RemoteInput>()
        val mx = pendingMoveX.roundToInt()
        val my = pendingMoveY.roundToInt()
        if (mx != 0 || my != 0) {
            val ex = mx.coerceIn(-maxMovePerEvent, maxMovePerEvent)
            val ey = my.coerceIn(-maxMovePerEvent, maxMovePerEvent)
            pendingMoveX -= ex
            pendingMoveY -= ey
            if (ex != 0 || ey != 0) out += RemoteInput.Move(ex, ey)
            else clearPendingMoves()
        }
        val sx = (pendingScrollX / scrollStepPx).toInt()
        val sy = (pendingScrollY / scrollStepPx).toInt()
        if (sx != 0 || sy != 0) {
            val ex = sx.coerceIn(-maxScrollStepsPerEvent, maxScrollStepsPerEvent)
            val ey = sy.coerceIn(-maxScrollStepsPerEvent, maxScrollStepsPerEvent)
            pendingScrollX -= ex * scrollStepPx
            pendingScrollY -= ey * scrollStepPx
            if (ex != 0 || ey != 0) out += RemoteInput.Scroll(ex, ey)
            else clearPendingScrolls()
        }
        return out
    }

    @Synchronized
    fun cancel() {
        clearPointers()
        clearPending()
        mode = Mode.DONE
        lastCentroidX = null
        lastCentroidY = null
        movedPx = 0f
        twoFingersSeen = false
    }

    private fun clearPointers() {
        pointers.clear()
    }

    private fun clearPending() {
        clearPendingMoves()
        clearPendingScrolls()
    }

    private fun clearPendingMoves() {
        pendingMoveX = 0f
        pendingMoveY = 0f
    }

    private fun clearPendingScrolls() {
        pendingScrollX = 0f
        pendingScrollY = 0f
    }

    private fun centroidX(): Float {
        if (pointers.isEmpty()) return 0f
        var sum = 0f
        for (p in pointers.values) sum += p.x
        return sum / pointers.size
    }

    private fun centroidY(): Float {
        if (pointers.isEmpty()) return 0f
        var sum = 0f
        for (p in pointers.values) sum += p.y
        return sum / pointers.size
    }
}

sealed class RemoteResultSummary {
    object Sent : RemoteResultSummary()
    data class NotArmed(val message: String) : RemoteResultSummary()
    data class Failed(val message: String) : RemoteResultSummary()
    object Throttled : RemoteResultSummary()
}

fun remoteSummaryForStatus(status: Int, body: String): RemoteResultSummary = when {
    status in 200..299 -> RemoteResultSummary.Sent
    status == 409 -> RemoteResultSummary.NotArmed(FeatureStatus.remoteError(409, body))
    status == 429 -> RemoteResultSummary.Throttled
    else -> RemoteResultSummary.Failed(FeatureStatus.remoteError(status, body))
}
