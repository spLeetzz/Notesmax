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
     * focus), so a failed push is NOT dropped: it stays pending and retries
     * on loop ticks (up to [MAX_CLIP_PUSH_ATTEMPTS] tries), clearing on
     * success. While the user keeps using the phone, focus returns and a
     * later attempt can read the clip properly.
     */
    @Volatile
    private var pendingClipPush: Boolean = false

    @Volatile
    private var clipPushAttempts: Int = 0
    private val clipPushInFlight = AtomicBoolean(false)

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        pendingClipPush = true
        clipPushAttempts = 0
        val base = activeBaseUrl ?: return@OnPrimaryClipChangedListener
        scope.launch {
            tryFlushPendingClipPush(base)
        }
    }

    private suspend fun tryFlushPendingClipPush(base: String) {
        if (!pendingClipPush) return
        if (!clipPushInFlight.compareAndSet(false, true)) return
        try {
            if (!pendingClipPush) return
            val ok = clipSync.pushLocalClipboard(base)
            if (ok) {
                pendingClipPush = false
                clipPushAttempts = 0
            } else if (++clipPushAttempts >= MAX_CLIP_PUSH_ATTEMPTS) {
                // Bounded retries exhausted (e.g. clip unreadable/empty or
                // unchanged): drop the pending flag instead of retrying
                // forever. The next real copy re-arms it via clipListener.
                pendingClipPush = false
                clipPushAttempts = 0
            }
            // Otherwise: leave pendingClipPush set — the sync loop retries
            // on its next ticks, by when the clipboard may be readable.
        } finally {
            clipPushInFlight.set(false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = PrefsStore(this)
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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        if (intent?.action == ACTION_PUSH_CLIPBOARD) {
            pendingClipPush = true
            clipPushAttempts = 0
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
     * (API 35 callback — never invoked on older Android versions.)
     */
    override fun onTimeout(startId: Int) {
        stopSelf(startId)
    }

    private fun startSyncLoop() {
        loopJob = scope.launch {
            var tick = 0
            while (isActive) {
                if (!prefs.isPaired) {
                    stopSelf()
                    return@launch
                }

                val base = activeBaseUrl?.takeIf { pingUrl(it) } ?: probeReachableUrl()
                activeBaseUrl = base

                if (base != null) {
                    // Clipboard sync runs every ~2.5s (0-byte no-op when unchanged)
                    if (prefs.clipboardSyncEnabled) {
                        // Retry any pending local push first, so a local copy
                        // wins over a stale remote pull overwriting it.
                        if (pendingClipPush) {
                            tryFlushPendingClipPush(base)
                        }
                        clipSync.pullRemoteClipboard(base)
                    }
                    // Full vault notes sync runs every ~20s (every 8th tick)
                    if (tick % 8 == 0) {
                        val rep = syncEngine.syncAll()
                        val label = if (rep.conflicts > 0) {
                            "Connected · ${rep.conflicts} conflict(s) to review"
                        } else {
                            "Connected to ${prefs.desktopHost.ifBlank { "PC" }} · Notes & Clipboard live"
                        }
                        updateNotification(label)
                    }
                    tick++
                    delay(2500L)
                } else {
                    updateNotification("Offline — waiting for PC on LAN or Tailscale")
                    tick = 0
                    delay(8000L)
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
        private const val MAX_CLIP_PUSH_ATTEMPTS = 6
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
