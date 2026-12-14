package com.omacom.omawrite.data

import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class SyncReport(
    val ok: Boolean,
    val message: String,
    val pulled: Int = 0,
    val pushed: Int = 0,
    val conflicts: Int = 0,
    val activeUrl: String = "",
)

object ConflictHelper {
    fun buildGitConflictText(localContent: String, remoteContent: String): String = buildString {
        appendLine("<<<<<<< Phone (This Device)")
        appendLine(localContent.trimEnd())
        appendLine("=======")
        appendLine(remoteContent.trimEnd())
        append(">>>>>>> Desktop")
    }
}

class SyncEngine(
    private val db: OmawriteDb,
    private val prefs: PrefsStore,
) {
    suspend fun pairWithQrPayload(qrJson: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val obj = JSONObject(qrJson.trim())
            val pairToken = obj.optString("pairToken").trim()
            val urlsArr = obj.optJSONArray("urls")
            val urls = mutableListOf<String>()
            if (urlsArr != null) {
                for (i in 0 until urlsArr.length()) {
                    val u = urlsArr.optString(i).trim().trimEnd('/')
                    if (u.isNotBlank()) urls += u
                }
            }
            require(pairToken.isNotBlank() && urls.isNotEmpty()) {
                "QR code is missing pairing token or server URLs."
            }
            performPair(urls, JSONObject().apply {
                put("pairToken", pairToken)
                put("deviceName", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            })
        }
    }

    suspend fun pairManually(serverUrlInput: String, shortCode: String): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                var url = serverUrlInput.trim().trimEnd('/')
                require(url.isNotBlank()) { "Enter a LAN or Tailscale server URL." }
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    url = "http://$url"
                }
                if (!Regex(":\\d+$").containsMatchIn(url)) {
                    url = "$url:47821"
                }
                val cleanCode = shortCode.trim().uppercase()
                require(cleanCode.replace("-", "").length == 6) {
                    "Enter the 6-character pairing code shown on desktop."
                }
                performPair(listOf(url), JSONObject().apply {
                    put("shortCode", cleanCode)
                    put("deviceName", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                })
            }
        }

    private fun performPair(candidateUrls: List<String>, body: JSONObject): String {
        var lastError = "Could not reach desktop sync daemon."
        for (base in candidateUrls) {
            val res = httpRequest("POST", "$base/api/pair", body.toString(), token = null, timeoutMs = 4500)
            if (res.code == 200) {
                val resp = JSONObject(res.body)
                val deviceToken = resp.getString("deviceToken")
                val deviceId = resp.optString("deviceId")
                val host = resp.optString("host", "Desktop")
                val returnedUrls = mutableListOf<String>()
                val arr = resp.optJSONArray("urls")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val u = arr.optString(i).trim().trimEnd('/')
                        if (u.isNotBlank()) returnedUrls += u
                    }
                }
                if (returnedUrls.isEmpty()) returnedUrls += base
                prefs.serverUrls = (listOf(base) + returnedUrls).distinct()
                prefs.deviceToken = deviceToken
                prefs.deviceId = deviceId
                prefs.desktopHost = host
                // A new pairing supersedes any manifest cached for the old one.
                prefs.vaultManifestJson = ""
                prefs.vaultEtag = ""

                resp.optJSONObject("aiConfig")?.let { ai ->
                    val bUrl = ai.optString("baseUrl").trim()
                    val model = ai.optString("model").trim()
                    val key = ai.optString("apiKey").trim()
                    if (bUrl.isNotBlank()) prefs.aiBaseUrl = bUrl
                    if (model.isNotBlank()) prefs.aiModel = model
                    if (key.isNotBlank()) prefs.aiApiKey = key
                    prefs.aiEnabled = ai.optBoolean("enabled", true)
                }
                return "Paired with $host via $base"
            } else {
                val errMsg = runCatching { JSONObject(res.body).optString("error") }.getOrNull()
                lastError = errMsg?.takeIf { it.isNotBlank() } ?: "HTTP ${res.code} from $base"
                if (res.code == 401 || res.code == 400) break
            }
        }
        error(lastError)
    }

    suspend fun syncAll(): SyncReport = withContext(Dispatchers.IO) {
        if (!prefs.isPaired) {
            return@withContext SyncReport(false, "Not paired with desktop yet.")
        }

        val activeBase = findReachableBaseUrl()
            ?: return@withContext SyncReport(
                false,
                "Offline — edits stay saved on phone and will sync when desktop is reachable."
            )

        val token = prefs.deviceToken
        val cachedEtag = prefs.vaultEtag.trim()
        val cachedManifestJson = prefs.vaultManifestJson.takeIf { it.isNotBlank() }
        // Unparseable (or missing) cached manifest is a miss: do not send
        // its ETag, or a 304 would leave us diffing against garbage.
        val usableCachedEtag = if (
            cachedEtag.isNotBlank() &&
            cachedManifestJson != null &&
            runCatching { JSONObject(cachedManifestJson) }.isSuccess
        ) {
            cachedEtag
        } else {
            ""
        }
        val vaultRes = httpRequest(
            "GET",
            "$activeBase/api/vault",
            null,
            token,
            extraHeaders = if (usableCachedEtag.isNotBlank()) {
                mapOf("If-None-Match" to usableCachedEtag)
            } else {
                emptyMap()
            },
        )
        val manifestJson: String = when (vaultRes.code) {
            200 -> vaultRes.body.also { body ->
                prefs.vaultManifestJson = body
                prefs.vaultEtag = vaultRes.etag?.trim().orEmpty()
            }
            304 -> {
                if (
                    cachedManifestJson != null &&
                    runCatching { JSONObject(cachedManifestJson) }.isSuccess
                ) {
                    vaultRes.etag?.trim()?.takeIf { it.isNotBlank() }?.let { prefs.vaultEtag = it }
                    cachedManifestJson
                } else {
                    // 304 without a usable cached manifest is a miss:
                    // refetch unconditionally (no If-None-Match).
                    val retry = httpRequest("GET", "$activeBase/api/vault", null, token)
                    if (retry.code != 200) {
                        return@withContext SyncReport(
                            false,
                            if (retry.code == 401) "Device token revoked — re-pair with desktop." else "Sync failed (HTTP ${retry.code}).",
                            activeUrl = activeBase,
                        )
                    }
                    prefs.vaultManifestJson = retry.body
                    prefs.vaultEtag = retry.etag?.trim().orEmpty()
                    retry.body
                }
            }
            else -> return@withContext SyncReport(
                false,
                if (vaultRes.code == 401) "Device token revoked — re-pair with desktop." else "Sync failed (HTTP ${vaultRes.code}).",
                activeUrl = activeBase,
            )
        }

        val vaultObj = JSONObject(manifestJson)
        val remoteCols = mutableSetOf<String>()
        vaultObj.optJSONArray("collections")?.let { arr ->
            for (i in 0 until arr.length()) {
                val name = arr.optString(i)
                if (name.isNotBlank()) {
                    remoteCols += name
                    db.ensureCollection(name)
                }
            }
        }

        // Push local-only collections
        for (localCol in db.listCollections()) {
            if (localCol !in remoteCols) {
                httpRequest(
                    "POST",
                    "$activeBase/api/collection",
                    JSONObject().put("name", localCol).toString(),
                    token
                )
            }
        }

        data class RemoteMeta(
            val path: String,
            val collection: String,
            val name: String,
            val title: String,
            val updatedAtMs: Long,
            val sha256: String,
        )

        val remotePages = mutableMapOf<String, RemoteMeta>()
        vaultObj.optJSONArray("pages")?.let { arr ->
            for (i in 0 until arr.length()) {
                val p = arr.getJSONObject(i)
                val path = p.getString("path")
                remotePages[path] = RemoteMeta(
                    path = path,
                    collection = p.getString("collection"),
                    name = p.getString("name"),
                    title = p.optString("title", p.getString("name").removeSuffix(".md")),
                    updatedAtMs = p.optLong("updatedAtMs", 0L),
                    sha256 = p.getString("sha256"),
                )
            }
        }

        val remoteTombstones = mutableMapOf<String, Long>()
        vaultObj.optJSONObject("tombstones")?.let { ts ->
            val keys = ts.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                remoteTombstones[k] = ts.optLong(k, 0L)
            }
        }

        val localPages = db.listPages(includeDeleted = true).associateBy { it.path }
        val allPaths = (remotePages.keys + localPages.keys).toSet()

        var pulled = 0
        var pushed = 0
        var conflicts = 0

        for (path in allPaths) {
            val local = localPages[path]
            val remote = remotePages[path]
            val tombstoneMs = remoteTombstones[path] ?: 0L

            // Skip pages already waiting on user conflict resolution
            if (local != null && local.hasConflict) {
                conflicts++
                continue
            }

            // Local deletion -> delete on desktop, unless desktop edited since base
            if (local != null && local.deleted) {
                if (remote != null && remote.sha256 != local.baseSha256) {
                    // Delete-vs-edit: this page was deleted on the phone while
                    // desktop changed it since the last synced base. Deleting
                    // blindly would destroy the desktop edits, so convert the
                    // deletion to a user-visible conflict instead: undelete
                    // locally (deleted=false, dirty=true) with the pre-delete
                    // text as the phone side and the current desktop content
                    // as conflictRemoteContent. Resolver semantics then stay
                    // usable, though murky for a deletion: Keep Phone re-pushes
                    // the pre-delete text (undoing the phone deletion), Keep
                    // Desktop pushes the desktop text back (discarding the
                    // deletion), and Edit Merged writes a merged text. Either
                    // way the user decides and no edit is lost silently;
                    // leaving deleted=true would loop forever or hard-delete.
                    val fetched = fetchRemotePage(activeBase, token, path)
                    if (fetched != null) {
                        db.upsertPage(
                            local.copy(
                                deleted = false,
                                dirty = true,
                                conflictRemoteContent = fetched.content,
                                conflictRemoteSha256 = fetched.baseSha256,
                            )
                        )
                    }
                    // Fetch failed (page vanished, or a transient error we
                    // cannot distinguish from it here): leave deleted+dirty
                    // untouched so the next sync retries, rather than deleting
                    // a remote page that may have changed.
                    conflicts++
                } else if (remote != null) {
                    val enc = URLEncoder.encode(path, "UTF-8")
                    val delRes = httpRequest("DELETE", "$activeBase/api/page?path=$enc", null, token)
                    if (delRes.code == 200) {
                        db.hardDeletePage(path)
                        pushed++
                    }
                } else {
                    db.hardDeletePage(path)
                }
                continue
            }

            // Remote deleted cleanly while local wasn't edited
            if (remote == null && local != null && !local.dirty && tombstoneMs > 0L) {
                db.hardDeletePage(path)
                continue
            }

            // Only exists on desktop -> pull
            if (local == null && remote != null) {
                val fetched = fetchRemotePage(activeBase, token, path)
                if (fetched != null) {
                    db.upsertPage(fetched)
                    pulled++
                }
                continue
            }

            // Only exists locally (created offline) -> push, unless tombstoned
            if (local != null && remote == null) {
                if (tombstoneMs > 0L) {
                    // Desktop deleted this path. The clean case is handled by
                    // the remote-deleted branch above (remote==null && !dirty
                    // && tombstone -> hard-delete), so a tombstone reaching
                    // here means the local page is dirty (edited/created since
                    // base): pushing would resurrect a desktop-deleted page.
                    // Do not push. No deleted-remote marker exists in the local
                    // schema (hasConflict is conflictRemoteContent != null), so
                    // keep the page dirty with no conflict content and count a
                    // conflict on this sync; the same guard re-counts (and
                    // still does not push) on later syncs until the user
                    // deletes the page locally (next sync hard-deletes it,
                    // remote being null) or desktop recreates the path (the
                    // both-present branch then pushes/pulls/conflicts
                    // normally). Using conflictRemoteContent="" as a marker
                    // instead would conflate "deleted" with an empty remote
                    // file, break Keep Desktop (it would push "" and recreate
                    // an empty page), and strand the page in the resolver even
                    // after desktop recreates it.
                    if (local.dirty) {
                        conflicts++
                    } else {
                        db.hardDeletePage(path)
                    }
                    continue
                }
                val pushResult = pushLocalPage(activeBase, token, local, force = false)
                when (pushResult) {
                    PushOutcome.PUSHED -> pushed++
                    PushOutcome.CONFLICT -> conflicts++
                    PushOutcome.ERROR -> Unit
                }
                continue
            }

            if (local != null && remote != null) {
                val localSha = OmawriteDb.sha256Hex(local.content)
                if (localSha == remote.sha256) {
                    // Already identical — mark clean & synced
                    if (local.dirty || local.baseSha256 != remote.sha256) {
                        db.upsertPage(
                            local.copy(
                                baseContent = local.content,
                                baseSha256 = remote.sha256,
                                dirty = false,
                                conflictRemoteContent = null,
                                conflictRemoteSha256 = null,
                            )
                        )
                    }
                    continue
                }

                if (!local.dirty) {
                    // Clean locally, changed on desktop -> fast-forward pull
                    val fetched = fetchRemotePage(activeBase, token, path)
                    if (fetched != null) {
                        db.upsertPage(fetched)
                        pulled++
                    }
                } else if (remote.sha256 == local.baseSha256) {
                    // Edited locally, unchanged on desktop -> fast-forward push
                    when (pushLocalPage(activeBase, token, local, force = false)) {
                        PushOutcome.PUSHED -> pushed++
                        PushOutcome.CONFLICT -> conflicts++
                        PushOutcome.ERROR -> Unit
                    }
                } else {
                    // BOTH devices edited offline -> Git-like conflict! Keep both for user resolution.
                    val fetched = fetchRemotePage(activeBase, token, path)
                    if (fetched != null) {
                        db.upsertPage(
                            local.copy(
                                conflictRemoteContent = fetched.content,
                                conflictRemoteSha256 = fetched.baseSha256,
                            )
                        )
                        conflicts++
                    }
                }
            }
        }

        // AI config arrives once, in the pair response. There is deliberately
        // no polling endpoint: a paired token must not be able to re-read the
        // desktop key forever.

        prefs.lastSyncMs = System.currentTimeMillis()
        val summary = buildString {
            append("Synced (↓$pulled ↑$pushed")
            if (conflicts > 0) append(" · ⚠ $conflicts conflict${if (conflicts == 1) "" else "s"}")
            append(")")
        }
        SyncReport(true, summary, pulled, pushed, conflicts, activeBase)
    }

    suspend fun resolveConflict(path: String, resolvedContent: String): SyncReport =
        withContext(Dispatchers.IO) {
            val page = db.getPage(path)
                ?: return@withContext SyncReport(false, "Page not found.")
            val updated = page.copy(
                content = resolvedContent,
                title = OmawriteDb.extractTitle(page.name, resolvedContent),
                baseSha256 = page.conflictRemoteSha256 ?: page.baseSha256,
                updatedAtMs = System.currentTimeMillis(),
                dirty = true,
                conflictRemoteContent = null,
                conflictRemoteSha256 = null,
            )
            db.upsertPage(updated)

            val activeBase = findReachableBaseUrl()
                ?: return@withContext SyncReport(true, "Conflict resolved locally — will push when online.")

            val outcome = pushLocalPage(activeBase, prefs.deviceToken, updated, force = true)
            if (outcome == PushOutcome.PUSHED) {
                SyncReport(true, "Conflict resolved & synced.", pushed = 1, activeUrl = activeBase)
            } else {
                SyncReport(false, "Saved locally; push failed.", activeUrl = activeBase)
            }
        }

    private enum class PushOutcome { PUSHED, CONFLICT, ERROR }

    private fun pushLocalPage(baseUrl: String, token: String, page: NotePage, force: Boolean): PushOutcome {
        val payload = JSONObject().apply {
            put("path", page.path)
            put("content", page.content)
            put("baseSha256", page.baseSha256)
            put("force", force)
        }
        val res = httpRequest("PUT", "$baseUrl/api/page", payload.toString(), token)
        if (res.code == 200) {
            val obj = JSONObject(res.body)
            val newSha = obj.optString("sha256", OmawriteDb.sha256Hex(page.content))
            val updatedMs = obj.optLong("updatedAtMs", System.currentTimeMillis())
            db.upsertPage(
                page.copy(
                    baseContent = page.content,
                    baseSha256 = newSha,
                    updatedAtMs = updatedMs,
                    dirty = false,
                    conflictRemoteContent = null,
                    conflictRemoteSha256 = null,
                )
            )
            return PushOutcome.PUSHED
        }
        if (res.code == 409) {
            val obj = JSONObject(res.body)
            db.upsertPage(
                page.copy(
                    conflictRemoteContent = obj.optString("serverContent"),
                    conflictRemoteSha256 = obj.optString("serverSha256"),
                )
            )
            return PushOutcome.CONFLICT
        }
        return PushOutcome.ERROR
    }

    private fun fetchRemotePage(baseUrl: String, token: String, path: String): NotePage? {
        val enc = URLEncoder.encode(path, "UTF-8")
        val res = httpRequest("GET", "$baseUrl/api/page?path=$enc", null, token)
        if (res.code != 200) return null
        val obj = JSONObject(res.body)
        val content = obj.getString("content")
        val sha = obj.optString("sha256", OmawriteDb.sha256Hex(content))
        val name = obj.getString("name")
        return NotePage(
            path = obj.getString("path"),
            collection = obj.getString("collection"),
            name = name,
            title = obj.optString("title", OmawriteDb.extractTitle(name, content)),
            content = content,
            baseContent = content,
            baseSha256 = sha,
            updatedAtMs = obj.optLong("updatedAtMs", System.currentTimeMillis()),
            dirty = false,
            deleted = false,
        )
    }

    private fun findReachableBaseUrl(): String? {
        val token = prefs.deviceToken
        for (base in prefs.serverUrls) {
            val res = httpRequest("GET", "$base/api/ping", null, token, timeoutMs = 2200)
            if (res.code == 200) return base
        }
        return null
    }

    private data class HttpRes(val code: Int, val body: String, val etag: String? = null)

    private fun httpRequest(
        method: String,
        urlStr: String,
        jsonBody: String?,
        token: String?,
        timeoutMs: Int = 8000,
        extraHeaders: Map<String, String> = emptyMap(),
    ): HttpRes {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "omawrite-android/0.1")
                if (!token.isNullOrBlank()) {
                    setRequestProperty("Authorization", "Bearer $token")
                }
                for ((name, value) in extraHeaders) {
                    if (name.isNotBlank() && value.isNotBlank()) {
                        setRequestProperty(name, value)
                    }
                }
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setFixedLengthStreamingMode(jsonBody.toByteArray(Charsets.UTF_8).size)
                }
            }
            if (jsonBody != null) {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val etag = conn.headerFields.entries
                .firstOrNull { it.key?.equals("ETag", ignoreCase = true) == true }
                ?.value
                ?.firstOrNull()
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } } ?: ""
            conn.disconnect()
            HttpRes(code, text, etag)
        } catch (e: Exception) {
            HttpRes(0, e.message ?: "Network error")
        }
    }
}
