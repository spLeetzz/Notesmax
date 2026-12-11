package com.omacom.omawrite.sync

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

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        val base = activeBaseUrl ?: return@OnPrimaryClipChangedListener
        scope.launch {
            clipSync.pushLocalClipboard(base)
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
            scope.launch {
                val base = activeBaseUrl ?: probeReachableUrl()
                if (base != null) clipSync.pushLocalClipboard(base)
            }
        }

        if (loopJob == null || loopJob?.isActive != true) {
            startSyncLoop()
        }
        return START_STICKY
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
        const val ACTION_PUSH_CLIPBOARD = "com.omacom.omawrite.PUSH_CLIPBOARD"

        fun ensureRunning(context: Context) {
            val prefs = PrefsStore(context)
            if (!prefs.isPaired) return
            val intent = Intent(context, BackgroundSyncService::class.java)
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun pushClipboardNow(context: Context) {
            val prefs = PrefsStore(context)
            if (!prefs.isPaired) return
            val intent = Intent(context, BackgroundSyncService::class.java).apply {
                action = ACTION_PUSH_CLIPBOARD
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }
    }
}
