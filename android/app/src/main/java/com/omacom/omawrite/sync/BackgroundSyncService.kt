package com.omacom.omawrite.sync

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import com.omacom.omawrite.MainActivity
import com.omacom.omawrite.R
import com.omacom.omawrite.data.OmawriteDb
import com.omacom.omawrite.data.PrefsStore
import com.omacom.omawrite.data.SyncEngine
import com.omacom.omawrite.recorder.OmawriteAccessibilityService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight background Foreground Service that auto-connects over LAN or Tailscale,
 * syncs notes continuously (offline-first with Git-like conflicts), and syncs text + image
 * clipboards bidirectionally between phone and PC.
 */
class BackgroundSyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var prefs: PrefsStore
    private lateinit var db: OmawriteDb
    private lateinit var syncEngine: SyncEngine
    private lateinit var clipSync: ClipboardSyncManager
    private lateinit var clipboardManager: ClipboardManager

    private var loopJob: Job? = null
    @Volatile
    private var activeBaseUrl: String? = null

    /**
     * A local copy waiting to be pushed. Background clipboard reads are
     * best-effort (Android/OEMs may return null/empty while another app owns
     * focus), so a failed push is NOT dropped when attempts run out: the
     * pending flag stays set until the push succeeds, proves already-synced
     * (including the echo of a PC clip pulled into the system clipboard,
     * whose sha ClipboardSyncManager sets before `setPrimaryClip`), proves
     * not-pushable (sensitive/blank/oversized), or a new copy/manual push
     * supersedes it. Per foreground opportunity at most
     * [MAX_CLIP_PUSH_ATTEMPTS_PER_OPPORTUNITY] tries run; after that the
     * loop pauses and re-arms in bursts with exponential backoff
     * ([clipPushBackoffMs]) instead of hammering every tick forever.
     */
    @Volatile
    private var pendingClipPush: Boolean = false

    @Volatile
    private var clipPushAttempts: Int = 0

    @Volatile
    private var lastClipPushAttemptMs: Long = 0L
    private val clipPushInFlight = AtomicBoolean(false)

    /**
     * Sets the in-memory pending flag and its durable [PrefsStore] mirror
     * together, so a pending push survives process death (restored in
     * [onCreate]) while the in-memory flag stays authoritative in-process.
     */
    private fun setPendingClipPush(value: Boolean) {
        pendingClipPush = value
        prefs.pendingClipPush = value
    }

    /**
     * True while the current clip change is the echo of a clipboard write
     * inflicted by OmawriteAccessibilityService itself (paste temp clip /
     * prior-clip restore), per its companion contract: suppress while
     * `now - lastSelfClipboardWriteMs < SELF_CLIPBOARD_SUPPRESSION_WINDOW_MS`.
     */
    private fun isSelfClipboardSuppressed(nowMs: Long = System.currentTimeMillis()): Boolean {
        val last = OmawriteAccessibilityService.lastSelfClipboardWriteMs
        return last != 0L &&
            nowMs - last < OmawriteAccessibilityService.SELF_CLIPBOARD_SUPPRESSION_WINDOW_MS
    }

    /**
     * If the pending push is only our own self-write echo, treat it as
     * already handled (clear pending durably + reset burst state) and
     * return true; the temp/restored clip must never be pushed as a user copy.
     */
    private fun clearSelfClipEchoIfSuppressed(): Boolean {
        if (!isSelfClipboardSuppressed()) return false
        setPendingClipPush(false)
        clipPushAttempts = 0
        lastClipPushAttemptMs = 0L
        return true
    }

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (clearSelfClipEchoIfSuppressed()) return@OnPrimaryClipChangedListener
        setPendingClipPush(true)
        clipPushAttempts = 0
        lastClipPushAttemptMs = 0L
        val base = activeBaseUrl ?: return@OnPrimaryClipChangedListener
        scope.launch {
            tryFlushPendingClipPush(base)
        }
    }

    private fun clipPushBackoffMs(attempts: Int): Long {
        val exp = (attempts - MAX_CLIP_PUSH_ATTEMPTS_PER_OPPORTUNITY).coerceIn(0, 4)
        return (CLIP_PUSH_BACKOFF_INITIAL_MS shl exp).coerceAtMost(CLIP_PUSH_BACKOFF_MAX_MS)
    }

    private suspend fun tryFlushPendingClipPush(base: String) {
        if (!pendingClipPush) return
        // Self-write echo (paste temp / prior-clip restore): already handled.
        if (clearSelfClipEchoIfSuppressed()) return
        // Burst budget for this opportunity spent: keep pendingClipPush set
        // (never drop on attempts) and pause until the exponential backoff
        // for the current attempt count elapses, or the next
        // new-copy/manual opportunity resets the counter to 0.
        if (clipPushAttempts >= MAX_CLIP_PUSH_ATTEMPTS_PER_OPPORTUNITY &&
            System.currentTimeMillis() - lastClipPushAttemptMs < clipPushBackoffMs(clipPushAttempts)
        ) return
        if (!clipPushInFlight.compareAndSet(false, true)) return
        try {
            if (!pendingClipPush) return
            // Re-check under the in-flight guard: a self-write may have
            // landed between the entry check and acquiring it.
            if (clearSelfClipEchoIfSuppressed()) return
            lastClipPushAttemptMs = System.currentTimeMillis()
            when (clipSync.pushLocalClipboardResult(base)) {
                ClipboardSyncManager.PushResult.PUSHED,
                ClipboardSyncManager.PushResult.ALREADY_SYNCED,
                ClipboardSyncManager.PushResult.SKIPPED -> {
                    setPendingClipPush(false)
                    clipPushAttempts = 0
                    lastClipPushAttemptMs = 0L
                }
                ClipboardSyncManager.PushResult.FAILED -> {
                    // Unreadable in background or PUT failed: stay pending.
                    // clipPushAttempts only gates/backoffs retries; it
                    // never clears pendingClipPush by itself.
                    clipPushAttempts++
                }
            }
        } finally {
            clipPushInFlight.set(false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = PrefsStore(this)
        // Restore a push left pending by a previous process instance; the
        // sync loop (and ACTION_PUSH flush) retries it on later ticks.
        pendingClipPush = prefs.pendingClipPush
        db = OmawriteDb.get(this)
        syncEngine = SyncEngine(db, prefs)
        clipSync = ClipboardSyncManager(this, prefs)
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboardManager.addPrimaryClipChangedListener(clipListener)
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!prefs.isPaired) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notif = buildNotification("Auto-syncing notes & clipboard")
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            lastStartError = null
        } catch (e: Exception) {
            // Android 15 can refuse startForeground when the dataSync quota
            // is exhausted. Record the refusal + backoff and stop instead of
            // crashing the process from onStartCommand.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            ) {
                lastStartError = e.message ?: e.toString()
            }
            runCatching {
                val timeouts = prefs.dataSyncTimeoutCount + 1
                prefs.dataSyncTimeoutCount = timeouts
                prefs.dataSyncNextRestartAtMs =
                    DataSyncQuota.nextRestartAtMs(System.currentTimeMillis(), timeouts)
            }
            runCatching { PeriodicSyncWorker.enqueueOneTime(this) }
            stopSelf()
            return START_NOT_STICKY
        }
        // FGS is up: (re)assert the WorkManager fallback so it self-heals
        // even if the app hasn't been opened since install/update.
        runCatching { PeriodicSyncWorker.enqueue(this) }

        if (intent?.action == ACTION_PUSH_CLIPBOARD) {
            setPendingClipPush(true)
            clipPushAttempts = 0
            lastClipPushAttemptMs = 0L
            scope.launch {
                val base = activeBaseUrl ?: probeReachableUrl()
                activeBaseUrl = base
                if (base != null) tryFlushPendingClipPush(base)
                // No reachable server yet: pendingClipPush stays set and
                // the sync loop retries it on later ticks.
            }
        }

        if (loopJob == null || loopJob?.isActive != true) {
            startSyncLoop()
        }
        return START_STICKY
    }

    /**
     * Android 15+ kills dataSync foreground services that exhaust their
     * quota and calls onTimeout instead of crashing the app; stop cleanly.
     * Before stopping, queue a one-time WorkManager sync (REPLACE any
     * pending one-time pass) so pending notes/clipboard work is not lost
     * with the service, and record an exponential backoff so the periodic
     * worker does not burn a still-exhausted quota on every run.
     * (API 35 callback — never invoked on older Android.)
     */
    override fun onTimeout(startId: Int) {
        runCatching {
            val timeouts = prefs.dataSyncTimeoutCount + 1
            prefs.dataSyncTimeoutCount = timeouts
            prefs.dataSyncNextRestartAtMs =
                DataSyncQuota.nextRestartAtMs(System.currentTimeMillis(), timeouts)
        }
        runCatching { PeriodicSyncWorker.enqueueOneTime(this) }
        stopSelf(startId)
    }

    private fun startSyncLoop() {
        loopJob = scope.launch {
            var tick = 0
            var offlineDelayMs = OFFLINE_BACKOFF_INITIAL_MS
            while (isActive) {
                if (!prefs.isPaired) {
                    stopSelf()
                    return@launch
                }

                // Trust the cached URL instead of re-pinging it every tick:
                // ping only when there is no usable cache (first run, cache
                // no longer in prefs.serverUrls, or a failed syncAll below
                // cleared it). syncAll probes candidates itself every 8th
                // tick, so a dead cached URL is detected there at the
                // latest, within ~20s.
                val cached = activeBaseUrl
                val base = if (cached != null && cached in prefs.serverUrls) {
                    cached
                } else {
                    probeReachableUrl()
                }
                activeBaseUrl = base

                if (base != null) {
                    offlineDelayMs = OFFLINE_BACKOFF_INITIAL_MS
                    // Clipboard sync runs every ~2.5s (0-byte no-op when unchanged)
                    if (prefs.clipboardSyncEnabled) {
                        // Retry any pending local push first, so a local copy
                        // wins over a stale remote pull overwriting it.
                        if (pendingClipPush) {
                            // tryFlushPendingClipPush enforces the
                            // per-opportunity burst budget + backoff pause;
                            // pending itself is never dropped on attempts.
                            tryFlushPendingClipPush(base)
                        }
                        clipSync.pullRemoteClipboard(base)
                    }
                    // Full vault notes sync runs every ~20s (every 8th tick)
                    if (tick % 8 == 0) {
                        val rep = syncEngine.syncAll()
                        if (rep.ok && (prefs.dataSyncTimeoutCount != 0 || prefs.dataSyncNextRestartAtMs != 0L)) {
                            // Healthy pass: quota backoff no longer applies.
                            prefs.dataSyncTimeoutCount = 0
                            prefs.dataSyncNextRestartAtMs = 0L
                        }
                        // Adopt the engine's reachability verdict: ok ->
                        // refresh cache to the URL it actually used;
                        // unreachable (blank activeUrl) -> clear cache so
                        // the next tick reprobes instead of trusting a
                        // dead URL.
                        activeBaseUrl = rep.activeUrl.takeIf { it.isNotBlank() }
                        val label = when {
                            !rep.ok -> rep.message
                            rep.conflicts > 0 -> "Connected · ${rep.conflicts} conflict(s) to review"
                            else -> "Connected to ${prefs.desktopHost.ifBlank { "PC" }} · Notes & Clipboard live"
                        }
                        updateNotification(label)
                    }
                    tick++
                    delay(2500L)
                } else {
                    updateNotification("Offline — waiting for PC on LAN or Tailscale")
                    tick = 0
                    delay(offlineDelayMs)
                    offlineDelayMs = (offlineDelayMs * 2).coerceAtMost(OFFLINE_BACKOFF_MAX_MS)
                }
            }
        }
    }

    private fun probeReachableUrl(): String? {
        for (url in prefs.serverUrls) {
            if (pingUrl(url)) return url
        }
        return null
    }

    private fun pingUrl(base: String): Boolean = runCatching {
        val conn = (URL("$base/api/ping").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 2000
            readTimeout = 2000
            setRequestProperty("Authorization", "Bearer ${prefs.deviceToken}")
        }
        val ok = conn.responseCode == 200
        conn.disconnect()
        ok
    }.getOrDefault(false)

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Omawrite Background Sync",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Keeps notes and clipboard synced with your desktop."
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_launcher_omawrite)
            .setContentTitle("Omawrite Sync")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    override fun onDestroy() {
        runCatching { clipboardManager.removePrimaryClipChangedListener(clipListener) }
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "omawrite_sync_channel"
        private const val NOTIF_ID = 47821
        /** Tries per foreground/manual/new-clip opportunity; exhausting
         *  this pauses retries (with backoff re-arm), never drops pending. */
        private const val MAX_CLIP_PUSH_ATTEMPTS_PER_OPPORTUNITY = 3
        private const val CLIP_PUSH_BACKOFF_INITIAL_MS = 5_000L
        private const val CLIP_PUSH_BACKOFF_MAX_MS = 60_000L
        private const val OFFLINE_BACKOFF_INITIAL_MS = 8_000L
        private const val OFFLINE_BACKOFF_MAX_MS = 60_000L
        const val ACTION_PUSH_CLIPBOARD = "com.omacom.omawrite.PUSH_CLIPBOARD"

        /**
         * Message of the last ForegroundServiceStartNotAllowedException from
         * [ensureRunning]/[pushClipboardNow] (Android 12+ background-start
         * restrictions), or null if the last start succeeded / none failed
         * that way. Surfaced for UI/diagnostics — previously the failure was
         * swallowed silently and sync just never ran.
         */
        @Volatile
        var lastStartError: String? = null

        fun ensureRunning(context: Context) {
            val prefs = PrefsStore(context)
            if (!prefs.isPaired) return
            val intent = Intent(context, BackgroundSyncService::class.java)
            startForegroundSafely(context, intent)
        }

        fun pushClipboardNow(context: Context) {
            val prefs = PrefsStore(context)
            if (!prefs.isPaired) return
            val intent = Intent(context, BackgroundSyncService::class.java).apply {
                action = ACTION_PUSH_CLIPBOARD
            }
            startForegroundSafely(context, intent)
        }

        private fun startForegroundSafely(context: Context, intent: Intent) {
            try {
                ContextCompat.startForegroundService(context, intent)
                lastStartError = null
            } catch (e: Exception) {
                // Specific-catch note: ForegroundServiceStartNotAllowedException
                // only exists on API 31+, so it is matched behind an SDK check
                // inside this generic catch instead of a `catch` clause naming
                // the class (which older runtimes cannot resolve when any
                // exception unwinds). Other startup failures stay swallowed,
                // as before — background sync is best-effort.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is ForegroundServiceStartNotAllowedException
                ) {
                    lastStartError = e.message ?: e.toString()
                }
            }
        }
    }
}
