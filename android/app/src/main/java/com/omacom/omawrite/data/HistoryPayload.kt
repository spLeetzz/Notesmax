package com.omacom.omawrite.data

import org.json.JSONObject

data class PageVersion(
    val id: String,
    val updatedAtMs: Long,
    val sha256: String,
    val sizeBytes: Long,
)

data class RestoredPage(
    val sha256: String,
    val updatedAtMs: Long,
    val fetched: Boolean,
)

sealed interface HistoryOutcome<out T> {
    data class Ok<T>(val value: T) : HistoryOutcome<T>
    data object Offline : HistoryOutcome<Nothing>
    data object Unpaired : HistoryOutcome<Nothing>
    data object Unauthorized : HistoryOutcome<Nothing>
    data object NotFound : HistoryOutcome<Nothing>
    data class Conflict(val serverSha256: String, val serverUpdatedAtMs: Long) : HistoryOutcome<Nothing>
    data class Http(val code: Int) : HistoryOutcome<Nothing>
    data class Error(val message: String) : HistoryOutcome<Nothing>
}

object HistoryPayload {
    val VERSION_ID = Regex("^\\d+-[0-9a-f]{64}$")

    fun parseVersions(body: String): List<PageVersion>? {
        val obj = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val arr = obj.optJSONArray("versions") ?: return emptyList()
        val out = mutableListOf<PageVersion>()
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            val id = entry.optString("id")
            val sha256 = entry.optString("sha256")
            if (!VERSION_ID.matches(id) || sha256.isBlank()) continue
            out += PageVersion(
                id = id,
                updatedAtMs = entry.optLong("updatedAtMs", 0L),
                sha256 = sha256,
                sizeBytes = entry.optLong("sizeBytes", 0L),
            )
        }
        return out
    }

    fun restoreRequestBody(path: String, versionId: String, baseSha256: String): String =
        JSONObject()
            .put("path", path)
            .put("versionId", versionId)
            .put("baseSha256", baseSha256)
            .toString()

    fun parseRestoreOk(body: String, versionId: String): RestoredPage {
        val obj = runCatching { JSONObject(body) }.getOrNull()
        val sha256 = obj?.optString("sha256")?.takeIf { it.isNotBlank() }
            ?: versionId.substringAfter('-')
        val updatedAtMs = obj?.optLong("updatedAtMs", 0L) ?: 0L
        return RestoredPage(sha256 = sha256, updatedAtMs = updatedAtMs, fetched = false)
    }

    fun parseConflict(body: String): Pair<String, Long> {
        val obj = runCatching { JSONObject(body) }.getOrNull() ?: return "" to 0L
        return obj.optString("serverSha256") to obj.optLong("serverUpdatedAtMs", 0L)
    }

    fun errorField(body: String): String =
        runCatching { JSONObject(body).optString("error") }.getOrNull() ?: ""

    fun mapList(code: Int, body: String): HistoryOutcome<List<PageVersion>> = when (code) {
        200 -> parseVersions(body)?.let { HistoryOutcome.Ok(it) }
            ?: HistoryOutcome.Error("Bad server response from desktop.")
        401 -> HistoryOutcome.Unauthorized
        400 -> HistoryOutcome.Error(errorField(body).ifBlank { "Invalid page path" })
        404 -> HistoryOutcome.NotFound
        0 -> HistoryOutcome.Offline
        else -> HistoryOutcome.Http(code)
    }

    fun mapRestore(code: Int, body: String, versionId: String): HistoryOutcome<RestoredPage> =
        when (code) {
            200 -> HistoryOutcome.Ok(parseRestoreOk(body, versionId))
            401 -> HistoryOutcome.Unauthorized
            400 -> HistoryOutcome.Error(errorField(body).ifBlank { "Invalid page path" })
            404 -> HistoryOutcome.NotFound
            409 -> parseConflict(body).let { (sha, ms) -> HistoryOutcome.Conflict(sha, ms) }
            0 -> HistoryOutcome.Offline
            else -> HistoryOutcome.Http(code)
        }
}
