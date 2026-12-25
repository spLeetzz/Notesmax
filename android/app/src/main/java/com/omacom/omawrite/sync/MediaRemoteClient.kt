package com.omacom.omawrite.sync

import com.omacom.omawrite.data.PrefsStore
import com.omacom.omawrite.ui.device.FeatureStatus
import com.omacom.omawrite.ui.device.MediaCodec
import com.omacom.omawrite.ui.device.PcMedia
import com.omacom.omawrite.ui.device.RemoteInput
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Result of one device-feature API call (media control, PC media state, remote input). */
sealed class FeatureResult<out T> {
    data class Ok<T>(val value: T) : FeatureResult<T>()
    data class HttpError(val status: Int, val body: String, val message: String) : FeatureResult<Nothing>()
    data class Offline(val detail: String) : FeatureResult<Nothing>()
}

/**
 * HTTP calls for the Media and Remote tiles:
 * `POST /api/media/command`, `GET /api/devices` (PC `media`), `POST /api/remote/input`.
 *
 * [openConnection] is the single connection seam, so the certificate pin (TLS
 * builder) only has to be applied in one place here.
 */
class MediaRemoteClient(private val prefs: PrefsStore) {
    @Volatile
    private var cachedBase: String? = null

    private data class RawResponse(val status: Int, val body: String)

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

    private fun rawRequest(method: String, path: String, payload: String?, readTimeoutMs: Int): RawResponse? {
        if (!prefs.isPaired) return null
        val token = prefs.deviceToken
        if (token.isBlank()) return null
        val bases = buildList {
            cachedBase?.let { add(it) }
            for (u in prefs.serverUrls) if (u !in this) add(u)
        }
        for (base in bases) {
            val conn = try {
                openConnection("$base$path", method, token, CONNECT_TIMEOUT_MS, readTimeoutMs)
            } catch (e: Exception) {
                continue
            }
            try {
                if (payload != null) {
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                cachedBase = base
                return RawResponse(code, body)
            } catch (e: IOException) {
                cachedBase = null
            } finally {
                runCatching { conn.disconnect() }
            }
        }
        return null
    }

    suspend fun mediaCommand(action: String): FeatureResult<PcMedia?> = withContext(Dispatchers.IO) {
        val body = MediaCodec.commandBody(action).toString()
        val resp = rawRequest("POST", "/api/media/command", body, MEDIA_TIMEOUT_MS)
            ?: return@withContext FeatureResult.Offline("Can't reach your PC")
        if (resp.status in 200..299) {
            FeatureResult.Ok(MediaCodec.parseCommandResponse(resp.body))
        } else {
            FeatureResult.HttpError(resp.status, resp.body, FeatureStatus.mediaError(resp.status, resp.body))
        }
    }

    suspend fun fetchMedia(): FeatureResult<PcMedia?> = withContext(Dispatchers.IO) {
        val resp = rawRequest("GET", "/api/devices", null, SNAPSHOT_TIMEOUT_MS)
            ?: return@withContext FeatureResult.Offline("Can't reach your PC")
        if (resp.status in 200..299) {
            FeatureResult.Ok(MediaCodec.parseDevicesMedia(resp.body))
        } else {
            FeatureResult.HttpError(resp.status, resp.body, FeatureStatus.mediaError(resp.status, resp.body))
        }
    }

    suspend fun sendRemote(input: RemoteInput): FeatureResult<Unit> = withContext(Dispatchers.IO) {
        val resp = rawRequest("POST", "/api/remote/input", input.toJson().toString(), REMOTE_TIMEOUT_MS)
            ?: return@withContext FeatureResult.Offline("Can't reach your PC")
        if (resp.status in 200..299) {
            FeatureResult.Ok(Unit)
        } else {
            FeatureResult.HttpError(resp.status, resp.body, FeatureStatus.remoteError(resp.status, resp.body))
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 2500
        private const val SNAPSHOT_TIMEOUT_MS = 4000
        private const val MEDIA_TIMEOUT_MS = 4000
        private const val REMOTE_TIMEOUT_MS = 3500
    }
}
