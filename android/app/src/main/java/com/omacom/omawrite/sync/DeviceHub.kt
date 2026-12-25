package com.omacom.omawrite.sync

import android.content.Context
import com.omacom.omawrite.data.PrefsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

/** One event envelope as relayed by the notesmex daemon (spec §4.1). */
data class HubEvent(
    val seq: Long,
    val tsMs: Long = 0L,
    val from: String = "",
    val to: String = "",
    val type: String = "",
    val data: JSONObject = JSONObject(),
)

/** One page returned by `GET /api/events`. */
data class EventsPage(
    val events: List<HubEvent>,
    val cursor: Long,
    val resync: Boolean,
)

data class CursorAdvance(
    val cursor: Long,
    val resync: Boolean,
    val events: List<HubEvent>,
)

data class DesktopBattery(val level: Int, val charging: Boolean)

data class DeviceSnapshot(
    val hostName: String,
    val hostDeviceId: String,
    val capabilities: List<String>,
    val battery: DesktopBattery?,
    val desktopName: String,
    val desktopOnline: Boolean,
)

/**
 * Pure cursor / resync / snapshot decoding for [DeviceHub]. Kept free of
 * Android types so it runs as a plain JVM unit test.
 */
object DeviceEventCodec {
    /** Types a phone may post to `POST /api/events` (spec §4.1 whitelist). */
    val OUTBOUND_TYPES: Set<String> = setOf(
        "battery",
        "ping",
        "notification.posted",
        "notification.removed",
        "media.state",
        "share.text",
        "command.result",
    )

    fun canSend(type: String): Boolean = type in OUTBOUND_TYPES

    fun parsePage(body: String): EventsPage? {
        val obj = try {
            JSONObject(body)
        } catch (e: JSONException) {
            return null
        }
        val events = mutableListOf<HubEvent>()
        val arr = obj.optJSONArray("events")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val ev = arr.optJSONObject(i) ?: continue
                val seq = if (ev.has("seq")) ev.optLong("seq", -1L) else -1L
                if (seq <= 0L) continue
                events += HubEvent(
                    seq = seq,
                    tsMs = ev.optLong("tsMs", 0L),
                    from = ev.optString("from", ""),
                    to = ev.optString("to", ""),
                    type = ev.optString("type", ""),
                    data = ev.optJSONObject("data") ?: JSONObject(),
                )
            }
        }
        var cursor = if (obj.has("cursor")) obj.optLong("cursor", 0L) else 0L
        if (cursor < 0L) cursor = 0L
        val maxSeq = events.maxOfOrNull { it.seq } ?: 0L
        if (maxSeq > cursor) cursor = maxSeq
        return EventsPage(events = events, cursor = cursor, resync = obj.optBoolean("resync", false))
    }

    /**
     * Cursor bookkeeping for one poll. A daemon restart resets `seq` to 1, so
     * a returned cursor or event sequence below [since] (or a cursor of 0 with
     * a non-zero [since]) is treated as a resync: the cursor follows the
     * daemon and callers re-fetch their snapshots.
     */
    fun advance(since: Long, page: EventsPage): CursorAdvance {
        val minSeq = page.events.minOfOrNull { it.seq }
        val rewound = since > 0L && (
            page.cursor < since ||
                (minSeq != null && minSeq < since)
            )
        val resync = page.resync || rewound
        val cursor = if (resync) page.cursor else maxOf(since, page.cursor)
        return CursorAdvance(cursor = cursor, resync = resync, events = page.events)
    }

    fun parseDevicesSnapshot(body: String): DeviceSnapshot? {
        val obj = try {
            JSONObject(body)
        } catch (e: JSONException) {
            return null
        }
        val host = obj.optJSONObject("host")
        val desktop = obj.optJSONObject("desktop")
        val caps = mutableListOf<String>()
        obj.optJSONArray("capabilities")?.let { arr ->
            for (i in 0 until arr.length()) {
                val c = arr.optString(i, "")
                if (c.isNotBlank()) caps += c
            }
        }
        val battery = obj.optJSONObject("battery")?.let { b ->
            if (b.has("level")) {
                DesktopBattery(
                    level = b.optInt("level", 0).coerceIn(0, 100),
                    charging = b.optBoolean("charging", false),
                )
            } else {
                null
            }
        }
        return DeviceSnapshot(
            hostName = host?.optString("name", "") ?: "",
            hostDeviceId = host?.optString("deviceId", "") ?: "",
            capabilities = caps,
            battery = battery,
            desktopName = desktop?.optString("name", "") ?: "",
            desktopOnline = desktop?.optBoolean("online", false) ?: false,
        )
    }
}

data class DeviceHubState(
    val connected: Boolean = false,
    val cursor: Long = 0L,
    val desktopName: String = "",
    val desktopOnline: Boolean = false,
    val battery: DesktopBattery? = null,
    val capabilities: List<String> = emptyList(),
    val lastEventAtMs: Long = 0L,
    val lastSnapshotAtMs: Long = 0L,
    val resyncCount: Int = 0,
    val lastError: String = "",
)

/**
 * Long-poll client for the daemon event hub (`GET /api/events`).
 *
 * One process-wide instance holds the poll loop, the device-facing state the
 * Device tab renders (online, PC name, PC battery, capabilities) and the
 * `POST /api/events` sender feature tiles use.
 */
class DeviceHub private constructor(
    private val prefs: PrefsStore,
) {
    private val _state = MutableStateFlow(DeviceHubState())
    val state: StateFlow<DeviceHubState> = _state

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val eventListeners = CopyOnWriteArrayList<(HubEvent) -> Unit>()
    private val resyncListeners = CopyOnWriteArrayList<() -> Unit>()

    private var pollJob: Job? = null
    @Volatile
    private var activeConnection: HttpURLConnection? = null
    @Volatile
    private var cachedBase: String? = null
    @Volatile
    private var stopped = false

    /** Listeners run on the hub's IO dispatcher; marshal to main before touching UI state. */
    fun addEventListener(listener: (HubEvent) -> Unit) {
        eventListeners += listener
    }

    fun removeEventListener(listener: (HubEvent) -> Unit) {
        eventListeners -= listener
    }

    /** Called after the daemon restarted or the ring buffer fell behind; re-fetch snapshots. */
    fun addResyncListener(listener: () -> Unit) {
        resyncListeners += listener
    }

    fun removeResyncListener(listener: () -> Unit) {
        resyncListeners -= listener
    }

    fun start() {
        if (pollJob?.isActive == true) return
        stopped = false
        pollJob = scope.launch { pollLoop() }
    }

    fun stop() {
        stopped = true
        activeConnection?.let { runCatching { it.disconnect() } }
        pollJob?.cancel()
        pollJob = null
        cachedBase = null
        _state.update { it.copy(connected = false) }
    }

    /**
     * Single TLS/connection seam for everything the hub sends: the Android
     * certificate pin lands here when TLS is enabled on the daemon.
     */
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

    private suspend fun pollLoop() {
        var backoffMs = INITIAL_BACKOFF_MS
        while (currentCoroutineContext().isActive && !stopped) {
            if (!prefs.isPaired) {
                _state.update { it.copy(connected = false, lastError = "Not paired") }
                cachedBase = null
                delay(IDLE_PAUSED_MS)
                continue
            }
            val token = prefs.deviceToken
            if (token.isBlank()) {
                delay(IDLE_PAUSED_MS)
                continue
            }
            var base = cachedBase?.takeIf { it in prefs.serverUrls }
            if (base == null) base = probeBase(token)
            cachedBase = base
            if (base == null) {
                _state.update { it.copy(connected = false, lastError = OFFLINE_MESSAGE) }
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                continue
            }

            val since = _state.value.cursor
            when (val result = pollOnce(base, token, since)) {
                is PollResult.Page -> {
                    backoffMs = INITIAL_BACKOFF_MS
                    val advance = DeviceEventCodec.advance(since, result.page)
                    val now = System.currentTimeMillis()
                    _state.update {
                        it.copy(
                            connected = true,
                            cursor = advance.cursor,
                            lastEventAtMs = if (advance.events.isNotEmpty()) now else it.lastEventAtMs,
                            resyncCount = if (advance.resync) it.resyncCount + 1 else it.resyncCount,
                            lastError = "",
                        )
                    }
                    val needsSnapshot = advance.resync ||
                        _state.value.lastSnapshotAtMs == 0L ||
                        now - _state.value.lastSnapshotAtMs > SNAPSHOT_REFRESH_MS
                    if (needsSnapshot) refreshSnapshot(base, token)
                    if (advance.resync) {
                        for (l in resyncListeners) runCatching { l() }
                    }
                    for (ev in advance.events) {
                        for (l in eventListeners) runCatching { l(ev) }
                    }
                }
                is PollResult.Error -> {
                    when (result.kind) {
                        PollError.Unauthorized -> {
                            cachedBase = null
                            _state.update {
                                it.copy(
                                    connected = false,
                                    lastError = "Device token revoked — re-pair with desktop",
                                )
                            }
                            delay(UNAUTHORIZED_BACKOFF_MS)
                        }
                        PollError.TooManyPolls -> {
                            _state.update {
                                it.copy(
                                    connected = false,
                                    lastError = "Another event stream is open — retrying",
                                )
                            }
                            delay(TOO_MANY_POLLS_BACKOFF_MS)
                        }
                        PollError.NotSupported -> {
                            cachedBase = null
                            _state.update {
                                it.copy(
                                    connected = false,
                                    lastError = "Desktop daemon has no event stream — update notesmex on your PC",
                                )
                            }
                            delay(UNAUTHORIZED_BACKOFF_MS)
                        }
                        PollError.Malformed, PollError.Offline -> {
                            cachedBase = null
                            _state.update { it.copy(connected = false, lastError = OFFLINE_MESSAGE) }
                            delay(backoffMs)
                            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
                        }
                    }
                }
            }
        }
    }

    private fun probeBase(token: String): String? {
        for (base in prefs.serverUrls) {
            val ok = runCatching {
                val c = openConnection("$base/api/ping", "GET", token, PROBE_TIMEOUT_MS, PROBE_TIMEOUT_MS)
                try {
                    c.responseCode == 200
                } finally {
                    c.disconnect()
                }
            }.getOrDefault(false)
            if (ok) return base
        }
        return null
    }

    private fun pollOnce(base: String, token: String, since: Long): PollResult {
        val url = "$base/api/events?since=$since&timeout=$POLL_TIMEOUT_MS"
        var conn: HttpURLConnection? = null
        try {
            val c = openConnection(url, "GET", token, CONNECT_TIMEOUT_MS, POLL_TIMEOUT_MS + 5000)
            conn = c
            activeConnection = c
            val code = c.responseCode
            if (code == 401) return PollResult.Error(PollError.Unauthorized)
            if (code == 409) return PollResult.Error(PollError.TooManyPolls)
            if (code == 404 || code == 405) return PollResult.Error(PollError.NotSupported)
            if (code != 200) return PollResult.Error(PollError.Offline)
            val body = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val page = DeviceEventCodec.parsePage(body)
                ?: return PollResult.Error(PollError.Malformed)
            return PollResult.Page(page)
        } catch (e: SocketTimeoutException) {
            return PollResult.Error(PollError.Offline)
        } catch (e: IOException) {
            return PollResult.Error(PollError.Offline)
        } finally {
            activeConnection = null
            runCatching { conn?.disconnect() }
        }
    }

    private fun refreshSnapshot(base: String, token: String) {
        val body = runCatching {
            val c = openConnection("$base/api/devices", "GET", token, CONNECT_TIMEOUT_MS, SNAPSHOT_TIMEOUT_MS)
            try {
                if (c.responseCode == 200) {
                    c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    null
                }
            } finally {
                c.disconnect()
            }
        }.getOrNull() ?: return
        val snap = DeviceEventCodec.parseDevicesSnapshot(body) ?: return
        _state.update {
            it.copy(
                desktopName = snap.desktopName.ifBlank { snap.hostName },
                desktopOnline = snap.desktopOnline,
                battery = snap.battery,
                capabilities = snap.capabilities,
                lastSnapshotAtMs = System.currentTimeMillis(),
            )
        }
    }

    /**
     * Post one phone→PC event. Returns true only when the daemon accepted it
     * (2xx); unknown or desktop-only types are rejected locally.
     */
    suspend fun send(type: String, data: JSONObject = JSONObject()): Boolean {
        if (!DeviceEventCodec.canSend(type)) return false
        if (!prefs.isPaired) return false
        val token = prefs.deviceToken
        if (token.isBlank()) return false
        val payload = JSONObject().apply {
            put("type", type)
            put("data", data)
        }.toString()
        val bases = buildList<String> {
            cachedBase?.let { add(it) }
            for (b in prefs.serverUrls) if (b !in this) add(b)
        }
        for (base in bases) {
            val ok = runCatching {
                val c = openConnection("$base/api/events", "POST", token, CONNECT_TIMEOUT_MS, SEND_TIMEOUT_MS)
                try {
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json")
                    c.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                    c.responseCode in 200..299
                } finally {
                    c.disconnect()
                }
            }.getOrDefault(false)
            if (ok) {
                cachedBase = base
                return true
            }
        }
        return false
    }

    /** Fire-and-forget [send] for Compose tile callbacks. */
    fun sendInBackground(
        type: String,
        data: JSONObject = JSONObject(),
        onResult: (Boolean) -> Unit = {},
    ) {
        scope.launch {
            val ok = runCatching { send(type, data) }.getOrDefault(false)
            runCatching { onResult(ok) }
        }
    }

    /** Force a reachability probe + `/api/devices` refresh (e.g. the PC card refresh). */
    fun refreshNow() {
        scope.launch {
            if (!prefs.isPaired) return@launch
            val token = prefs.deviceToken
            if (token.isBlank()) return@launch
            var base = cachedBase?.takeIf { it in prefs.serverUrls } ?: probeBase(token)
            if (base == null) {
                _state.update { it.copy(connected = false, lastError = OFFLINE_MESSAGE) }
                return@launch
            }
            cachedBase = base
            refreshSnapshot(base, token)
        }
    }

    private sealed interface PollResult {
        data class Page(val page: EventsPage) : PollResult
        data class Error(val kind: PollError) : PollResult
    }

    private enum class PollError { Offline, Unauthorized, TooManyPolls, NotSupported, Malformed }

    companion object {
        private const val POLL_TIMEOUT_MS = 25_000
        private const val CONNECT_TIMEOUT_MS = 4_000
        private const val PROBE_TIMEOUT_MS = 2_500
        private const val SNAPSHOT_TIMEOUT_MS = 4_000
        private const val SEND_TIMEOUT_MS = 4_000
        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 8_000L
        private const val UNAUTHORIZED_BACKOFF_MS = 15_000L
        private const val TOO_MANY_POLLS_BACKOFF_MS = 5_000L
        private const val IDLE_PAUSED_MS = 2_000L
        private const val SNAPSHOT_REFRESH_MS = 30_000L
        private const val OFFLINE_MESSAGE = "Offline — waiting for your PC"

        @Volatile
        private var instance: DeviceHub? = null

        fun get(context: Context): DeviceHub {
            val app = context.applicationContext
            return instance ?: synchronized(this) {
                instance ?: DeviceHub(PrefsStore(app)).also { instance = it }
            }
        }

        fun ensureRunning(context: Context) {
            get(context).start()
        }

        /** Drop the poll loop and singleton (used on unpair or tests). */
        fun shutdown() {
            synchronized(this) {
                instance?.stop()
                instance = null
            }
        }
    }
}
