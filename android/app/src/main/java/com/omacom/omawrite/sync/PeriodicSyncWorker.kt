package com.omacom.omawrite.sync

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.omacom.omawrite.data.OmawriteDb
import com.omacom.omawrite.data.PrefsStore
import com.omacom.omawrite.data.SyncEngine
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

/**
 * WorkManager periodic fallback for [BackgroundSyncService].
 *
 * The dataSync foreground service can be stopped by the Android 15
 * dataSync quota (`Service.onTimeout`) or by OEM battery killers, in
 * which case nothing would sync until the app is reopened. This worker
 * survives those kills: JobScheduler still runs it (~15 min, connected
 * network only) even when the foreground service is gone.
 *
 * One run is one sync pass: a single [SyncEngine.syncAll] (which probes
 * for a reachable base URL, pings, and reports the URL it used), then a
 * single best-effort clipboard push attempt followed by a pull (push
 * first, mirroring the service loop, so an unread local copy is not
 * overwritten by a stale remote pull).
 */
class PeriodicSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val prefs = PrefsStore(applicationContext)
        // Nothing to do until paired; succeed (not retry) so the periodic
        // schedule stays alive and starts working once pairing happens.
        if (!prefs.isPaired) return Result.success()

        return try {
            val db = OmawriteDb.get(applicationContext)
            val report = SyncEngine(db, prefs).syncAll()

            // Clipboard needs the base URL syncAll actually reached; an
            // offline/failed pass has none worth trying.
            if (prefs.clipboardSyncEnabled && report.activeUrl.isNotBlank()) {
                val clipSync = ClipboardSyncManager(applicationContext, prefs)
                // Best-effort: background clipboard reads may return
                // null/empty (focused-app restriction) — a failed push or
                // pull must not fail or retry an otherwise-good notes sync.
                try {
                    clipSync.pushLocalClipboard(report.activeUrl)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Best-effort clipboard push; next periodic run retries.
                    Log.w(TAG, "clipboard push attempt failed", e)
                }
                try {
                    clipSync.pullRemoteClipboard(report.activeUrl)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Best-effort clipboard pull; next periodic run retries.
                    Log.w(TAG, "clipboard pull failed", e)
                }
            }

            if (report.ok) {
                // Best-effort: once Android 15's dataSync quota has reset,
                // bring the continuous FGS (2.5 s clipboard loop) back up
                // from the worker. Backs off if the platform refuses.
                tryRestartForegroundService(prefs)
                Result.success()
            } else {
                Result.retry()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Transient failure: let WorkManager retry with backoff.
            Log.w(TAG, "periodic sync pass failed; retrying", e)
            Result.retry()
        }
    }

    private fun tryRestartForegroundService(prefs: PrefsStore) {
        if (!prefs.isPaired) return
        if (!DataSyncQuota.canRestartFgs(System.currentTimeMillis(), prefs.dataSyncNextRestartAtMs)) return
        runCatching { BackgroundSyncService.ensureRunning(applicationContext) }
        if (BackgroundSyncService.lastStartError != null) {
            // Refused (quota exhausted / background restriction): back off
            // before the next attempt instead of retrying every run.
            val timeouts = prefs.dataSyncTimeoutCount + 1
            prefs.dataSyncTimeoutCount = timeouts
            prefs.dataSyncNextRestartAtMs =
                DataSyncQuota.nextRestartAtMs(System.currentTimeMillis(), timeouts)
        }
    }

    companion object {
        private const val TAG = "PeriodicSync"
        const val UNIQUE_WORK_NAME = "notesmax-periodic-sync"
        const val ONE_TIME_WORK_NAME = "notesmax-periodic-sync-once"

        private fun connectedConstraints(): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

        /**
         * Enqueues the 15-minute periodic sync (the minimum interval
         * WorkManager allows for periodic work) if not already scheduled.
         * Callers guard with `runCatching` — scheduling is best-effort and
         * must never crash app/service startup.
         */
        fun enqueue(context: Context) {
            val request = PeriodicWorkRequestBuilder<PeriodicSyncWorker>(
                15,
                TimeUnit.MINUTES
            )
                .setConstraints(connectedConstraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
        }

        /**
         * Enqueues one immediate-ish sync pass, replacing any pending
         * one-time pass. Used when the dataSync foreground service is
         * stopped by quota so the work is not lost; runs the same single
         * bounded pass as the periodic request. Deliberately not marked
         * expedited: the FGS quota has just been exhausted, so expedited
         * execution could be gated — a plain queued job with the CONNECTED
         * constraint is the reliable fallback. Callers guard with
         * `runCatching`.
         */
        fun enqueueOneTime(context: Context) {
            val request = OneTimeWorkRequestBuilder<PeriodicSyncWorker>()
                .setConstraints(connectedConstraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(
                    ONE_TIME_WORK_NAME,
                    ExistingWorkPolicy.REPLACE,
                    request
                )
        }
    }
}
