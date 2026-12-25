package com.omacom.omawrite.ui.device

import android.content.Context
import com.omacom.omawrite.data.PrefsStore
import com.omacom.omawrite.sync.ClipboardSyncManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Small HTTP helpers for the Device-tab tiles that talk to existing daemon
 * routes outside `POST /api/events` (clipboard push/pull). Same Bearer auth
 * and base-URL order as the rest of the Android sync code.
 */
internal object DeviceTileNet {
    private const val PROBE_TIMEOUT_MS = 2_500
    private const val READ_TIMEOUT_MS = 4_000

    suspend fun resolveBase(prefs: PrefsStore): String? = withContext(Dispatchers.IO) {
        if (!prefs.isPaired) return@withContext null
        val token = prefs.deviceToken
        if (token.isBlank()) return@withContext null
        for (base in ClipboardShareLogic.baseCandidates(prefs.serverUrls)) {
            val ok = runCatching {
                val c = (URL("$base/api/ping").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = PROBE_TIMEOUT_MS
                    readTimeout = PROBE_TIMEOUT_MS
                    useCaches = false
                    setRequestProperty("Authorization", "Bearer $token")
                }
                try {
                    c.responseCode == 200
                } finally {
                    c.disconnect()
                }
            }.getOrDefault(false)
            if (ok) return@withContext base
        }
        null
    }

    suspend fun fetchLatestClip(base: String, token: String): LatestClip? = withContext(Dispatchers.IO) {
        val body = runCatching {
            val c = (URL("$base/api/clipboard").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = PROBE_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", "Bearer $token")
            }
            try {
                if (c.responseCode == 200) {
                    c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                } else {
                    null
                }
            } finally {
                c.disconnect()
            }
        }.getOrNull()
        ClipboardShareLogic.parseLatestClip(body)
    }

    suspend fun pushClipboard(context: Context, prefs: PrefsStore): PushOutcome = withContext(Dispatchers.IO) {
        if (!prefs.isPaired) return@withContext PushOutcome.SKIPPED
        val base = resolveBase(prefs) ?: return@withContext PushOutcome.FAILED
        val manager = ClipboardSyncManager(context.applicationContext, prefs)
        when (manager.pushLocalClipboardResult(base)) {
            ClipboardSyncManager.PushResult.PUSHED -> PushOutcome.PUSHED
            ClipboardSyncManager.PushResult.ALREADY_SYNCED -> PushOutcome.ALREADY_SYNCED
            ClipboardSyncManager.PushResult.SKIPPED -> PushOutcome.SKIPPED
            ClipboardSyncManager.PushResult.FAILED -> PushOutcome.FAILED
        }
    }
}
