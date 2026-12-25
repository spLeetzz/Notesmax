package com.omacom.omawrite.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.omacom.omawrite.data.PrefsStore

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = PrefsStore(context)
        if (!prefs.isPaired) return
        // Android 15 blocks a dataSync foreground-service start from
        // BOOT_COMPLETED. Queue the WorkManager pass first (it runs without
        // that restriction and performs a full sync on its own), then
        // best-effort start the continuous FGS for Android <= 14.
        runCatching { PeriodicSyncWorker.enqueue(context) }
        runCatching { PeriodicSyncWorker.enqueueOneTime(context) }
        BackgroundSyncService.ensureRunning(context)
    }
}
