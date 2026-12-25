package com.omacom.omawrite.data

import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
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
            val pin = TlsPin.fingerprintFromJson(obj)
            require(urls.none { TlsPin.isHttps(it) } || TlsPin.isValid(pin)) {
                "QR code is missing the desktop certificate fingerprint — regenerate the QR code on desktop."
            }
            performPair(urls, JSONObject().apply {
                put("pairToken", pairToken)
                put("deviceName", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            }, pin)
        }
    }

    suspend fun pairManually(serverUrlInput: String, shortCode: String): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                var url = serverUrlInput.trim().trimEnd('/')
                require(url.isNotBlank()) { "Enter a LAN or Tailscale server URL." }
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    url = "https://$url"
                }
                // Plaintext is only ever honored for loopback; a LAN/Tailscale
                // address is always upgraded to the pinned HTTPS transport.
                if (url.startsWith("http://") && !TlsPin.isLoopbackUrl(url)) {
                    url = "https://" + url.removePrefix("http://")
                }
                if (!Regex(":\\d+$").containsMatchIn(url)) {
                    url = "$url:47821"
                }
                val cleanCode = shortCode.trim().uppercase()
                require(cleanCode.replace("-", "").length == 6) {
                    "Enter the 6-character pairing code shown on desktop."
                }
                // First-contact pin for the manual flow: the daemon's own cert
                // fingerprint is read from the TLS handshake and verified
                // against GET /api/cert-fingerprint, then pinned for pairing.
                val pin = if (TlsPin.isHttps(url)) {
                    TlsPin.probeFingerprint(url) ?: error(
                        "Could not read the desktop certificate at $url. Check the URL and that the sync daemon is running, or scan the desktop QR code."
                    )
                } else ""
                performPair(listOf(url), JSONObject().apply {
                    put("shortCode", cleanCode)
                    put("deviceName", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
                }, pin)
            }
        }

    private fun performPair(candidateUrls: List<String>, body: JSONObject, pin: String): String {
        var lastError = "Could not reach desktop sync daemon."
        for (base in candidateUrls) {
            val https = TlsPin.isHttps(base)
            val effectivePin = if (https) TlsPin.normalize(pin) else ""
            if (https && !TlsPin.isValid(effectivePin)) {
                lastError = "Desktop certificate pin is missing — re-scan the desktop QR code."
                continue
            }
            val pinHeaders =
                if (https) mapOf(TlsPin.PIN_HEADER to effectivePin) else emptyMap()
            val res = httpRequest(
                "POST",
                "$base/api/pair",
                body.toString(),
                token = null,
                timeoutMs = 4500,
                extraHeaders = pinHeaders,
                certPin = effectivePin,
            )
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
                if (https) {
                    val serverPin = TlsPin.fingerprintFromJson(resp)
                    if (TlsPin.isValid(serverPin) && !TlsPin.matches(serverPin, effectivePin)) {
                        lastError = "Desktop certificate changed during pairing — pairing refused."
                        continue
                    }
                    // Only advertise URLs this transport can actually satisfy:
                    // pinned https, or loopback plaintext.
                    val safeUrls = returnedUrls.filter { TlsPin.isHttps(it) || TlsPin.isLoopbackUrl(it) }
                    prefs.certPin = effectivePin
                    prefs.serverUrls = (listOf(base) + safeUrls).distinct()
                } else {
                    prefs.certPin = ""
                    prefs.serverUrls = (listOf(base) + returnedUrls).distinct()
                }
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
                lastError = errMsg?.takeIf { it.isNotBlank() }
                    ?: res.body.trim().takeIf { res.code == 0 && it.isNotBlank() }
                    ?: "HTTP ${res.code} from $base"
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
        val rawRemoteCols = mutableListOf<String>()
        vaultObj.optJSONArray("collections")?.let { arr ->
            for (i in 0 until arr.length()) {
                rawRemoteCols += arr.optString(i)
            }
        }

        // Any failed push (page PUT, page DELETE, collection POST) or pull
        // fetch (page GET returning null) makes the report not-ok below;
        // never report a false success.
        var pushFailures = 0
        var pullFailures = 0

        // Server-tombstoned collections (absent field = empty, defensively:
        // older daemons do not send it) must be honoured locally and never
        // re-POSTed, or the collection would resurrect on the server.
        val remoteCollectionTombstones = mutableSetOf<String>()
        vaultObj.optJSONArray("collectionTombstones")?.let { arr ->
            for (i in 0 until arr.length()) {
                val name = arr.optString(i)
                if (name.isNotBlank()) {
                    OmawriteDb.sanitizeSegment(name)?.let { remoteCollectionTombstones += it }
                }
            }
        }
        val sanitizedColTombstones = remoteCollectionTombstones.toList()
        // Ensures/deletes execute first; posts are decided from a re-read
        // afterwards. ensureCollection sanitizes the raw name, so it can
        // insert a local name absent from the RAW remote set (daemon
        // "Foo:Bar" -> local "Foo-Bar"); the pre-extraction code read
        // listCollections() after ensuring and POSTed such names in the same
        // sync (C92 claim 4) — a pre-execution read defers that POST, and
        // its pushFailures timing, to the next sync. The re-read stays after
        // deletes: an ensure-inserted tombstoned name (raw "Ideas " -> local
        // "Ideas", tombstone "Ideas" — C04 raw/sanitized miss) is deleted
        // again before posts are decided, and is tombSet-excluded regardless.
        // A name also listed in `collections` is live (stale tombstone
        // loses); tombstoned collections are deleted before any POST and
        // excluded from posts, so they can never be re-POSTed.
        val collectionPlan = SyncDecide.decideCollections(
            rawRemoteCols,
            sanitizedColTombstones,
            emptyList(),
        )
        for (d in collectionPlan.decisions) {
            when (d) {
                is CollectionDecision.EnsureCollection -> db.ensureCollection(d.rawName)
                is CollectionDecision.DeleteCollection -> db.deleteCollection(d.name)
                is CollectionDecision.PushCollection -> Unit // none: posts decided post-ensure below
            }
        }
        val postCollectionPlan = SyncDecide.decideCollections(
            rawRemoteCols,
            sanitizedColTombstones,
            db.listCollections(),
        )
        for (d in postCollectionPlan.decisions.filterIsInstance<CollectionDecision.PushCollection>()) {
            val colRes = httpRequest(
                "POST",
                "$activeBase/api/collection",
                JSONObject().put("name", d.name).toString(),
                token
            )
            if (colRes.code != 200) pushFailures++
        }
        val vault = VaultIndex(collectionPlan.remoteCollectionNames, sanitizedColTombstones.toSet())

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
            val localPage = localPages[path]
            val remoteMeta = remotePages[path]
            val tombstoneMs = remoteTombstones[path] ?: 0L
            val localSha =
                if (localPage != null && remoteMeta != null) OmawriteDb.sha256Hex(localPage.content) else ""
            val decision = SyncDecide.decidePage(
                path,
                localPage?.let { LocalPageSnap.fromPage(it) },
                remoteMeta?.let { RemotePageSnap(it.path, it.collection, it.sha256) },
                tombstoneMs,
                vault,
                localSha,
            )
            val (effective, freshPage) = if (decision is PageDecision.NeedsFreshLocalRead) {
                // `localPages` is a snapshot from the top of the loop; earlier
                // iterations may have taken seconds, during which a Keep-mine
                // upsert or an edit could land. Re-read the fresh row so the
                // gate/mark/push below act on current state, not the snapshot.
                val cur = db.getPage(path)
                SyncDecide.decideLocalOnlyFresh(
                    path,
                    cur?.let { LocalPageSnap.fromPage(it) },
                    tombstoneMs,
                ) to cur
            } else decision to null
            val delta = executePageDecision(effective, localPage, freshPage, activeBase, token)
            pulled += delta.pulled
            pushed += delta.pushed
            conflicts += delta.conflicts
            pushFailures += delta.pushFailures
            pullFailures += delta.pullFailures
        }

        // AI config arrives once, in the pair response. There is deliberately
        // no polling endpoint: a paired token must not be able to re-read the
        // desktop key forever.

        prefs.lastSyncMs = System.currentTimeMillis()
        val ok = pushFailures == 0 && pullFailures == 0
        val summary = buildString {
            append(if (ok) "Synced (↓$pulled ↑$pushed" else "Sync incomplete (↓$pulled ↑$pushed")
            if (conflicts > 0) append(" · ⚠ $conflicts conflict${if (conflicts == 1) "" else "s"}")
            if (pushFailures > 0) append(" · ✕ $pushFailures push failure${if (pushFailures == 1) "" else "s"}")
            if (pullFailures > 0) append(" · ✕ $pullFailures pull failure${if (pullFailures == 1) "" else "s"}")
            append(")")
        }
        SyncReport(ok, summary, pulled, pushed, conflicts, activeBase)
    }

    private data class CounterDelta(
        val pulled: Int = 0,
        val pushed: Int = 0,
        val conflicts: Int = 0,
        val pushFailures: Int = 0,
        val pullFailures: Int = 0,
    )

    private fun executePageDecision(
        decision: PageDecision,
        snapshotPage: NotePage?,
        freshPage: NotePage?,
        baseUrl: String,
        token: String,
    ): CounterDelta = when (decision) {
        is PageDecision.Push -> {
            val row = when (decision.reason) {
                PushReason.FAST_FORWARD -> snapshotPage ?: return CounterDelta()
                PushReason.LOCAL_ONLY_FRESH -> freshPage ?: return CounterDelta()
            }
            when (pushLocalPage(baseUrl, token, row, force = false)) {
                PushOutcome.PUSHED -> CounterDelta(pushed = 1)
                PushOutcome.CONFLICT -> CounterDelta(conflicts = 1)
                PushOutcome.ERROR -> CounterDelta(pushFailures = 1)
            }
        }
        is PageDecision.RecreatePush -> {
            val row = freshPage ?: return CounterDelta()
            when (pushLocalPage(baseUrl, token, row, force = decision.forcePayload)) {
                PushOutcome.PUSHED -> CounterDelta(pushed = 1)
                PushOutcome.CONFLICT -> CounterDelta(conflicts = 1)
                PushOutcome.ERROR -> CounterDelta(pushFailures = 1)
            }
        }
        is PageDecision.Pull -> {
            val fetched = fetchRemotePage(baseUrl, token, decision.path)
            if (fetched != null) {
                db.upsertPage(fetched)
                CounterDelta(pulled = 1)
            } else {
                CounterDelta(pullFailures = 1)
            }
        }
        is PageDecision.FetchConflict -> {
            val local = snapshotPage ?: return CounterDelta()
            val fetched = fetchRemotePage(baseUrl, token, decision.path)
            when (decision.kind) {
                ConflictKind.DELETE_VS_EDIT -> {
                    // Undelete locally (deleted=false, dirty=true) with the
                    // pre-delete text as the phone side and the current
                    // desktop content as conflictRemoteContent, so the
                    // resolver stays usable; leaving deleted=true would loop
                    // forever or hard-delete. Fetch failure leaves the row
                    // untouched so the next sync retries, and counts as a
                    // pull failure so the report is not-ok.
                    if (fetched != null) {
                        db.upsertPage(
                            local.copy(
                                deleted = false,
                                dirty = true,
                                conflictRemoteContent = fetched.content,
                                conflictRemoteSha256 = fetched.baseSha256,
                                deletedRemote = false,
                                forceRecreate = false,
                            )
                        )
                        CounterDelta(conflicts = 1)
                    } else {
                        CounterDelta(conflicts = 1, pullFailures = 1)
                    }
                }
                ConflictKind.BOTH_EDITED -> {
                    if (fetched != null) {
                        db.upsertPage(
                            local.copy(
                                conflictRemoteContent = fetched.content,
                                conflictRemoteSha256 = fetched.baseSha256,
                                deletedRemote = false,
                                forceRecreate = false,
                            )
                        )
                        CounterDelta(conflicts = 1)
                    } else {
                        CounterDelta(pullFailures = 1)
                    }
                }
            }
        }
        is PageDecision.DeleteRemote -> {
            val enc = URLEncoder.encode(decision.path, "UTF-8")
            val delRes = httpRequest("DELETE", "$baseUrl/api/page?path=$enc", null, token)
            if (delRes.code == 200) {
                db.hardDeletePage(decision.path)
                CounterDelta(pushed = 1)
            } else {
                CounterDelta(pushFailures = 1)
            }
        }
        is PageDecision.DeleteLocal -> {
            db.hardDeletePage(decision.path)
            CounterDelta()
        }
        is PageDecision.MarkDeletedRemote -> {
            // Dedicated deletedRemote column: conflictRemoteContent stays
            // null (hasConflict stays false), so this re-evaluates every sync
            // until the page is deleted locally, pushed, or recreated.
            val cur = freshPage ?: return CounterDelta()
            if (decision.write) {
                db.upsertPage(
                    cur.copy(
                        deletedRemote = true,
                        conflictRemoteContent = null,
                        conflictRemoteSha256 = null,
                        forceRecreate = false,
                    )
                )
            }
            CounterDelta(conflicts = 1)
        }
        is PageDecision.MarkCleanSynced -> {
            val local = snapshotPage ?: return CounterDelta()
            db.upsertPage(
                local.copy(
                    baseContent = local.content,
                    baseSha256 = decision.remoteSha256,
                    dirty = false,
                    conflictRemoteContent = null,
                    conflictRemoteSha256 = null,
                    deletedRemote = false,
                    forceRecreate = false,
                )
            )
            CounterDelta()
        }
        is PageDecision.SkipPendingConflict -> CounterDelta(conflicts = 1)
        is PageDecision.Noop -> CounterDelta()
        is PageDecision.NeedsFreshLocalRead -> CounterDelta()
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
                deletedRemote = false,
                forceRecreate = false,
            )
            db.upsertPage(updated)

            val activeBase = findReachableBaseUrl()
                ?: return@withContext SyncReport(true, "Conflict resolved locally — will push when online.")

            val outcome = pushLocalPage(activeBase, prefs.deviceToken, updated, force = true)
            if (outcome == PushOutcome.PUSHED) {
                SyncReport(true, "Conflict resolved & synced.", pushed = 1, activeUrl = activeBase)
            } else {
                SyncReport(false, "Saved locally; push failed (1 failure).", activeUrl = activeBase)
            }
        }

    suspend fun listPageHistory(path: String): HistoryOutcome<List<PageVersion>> =
        withContext(Dispatchers.IO) {
            if (!prefs.isPaired) return@withContext HistoryOutcome.Unpaired
            val base = findReachableBaseUrl() ?: return@withContext HistoryOutcome.Offline
            val enc = URLEncoder.encode(path, "UTF-8")
            val res = httpRequest("GET", "$base/api/page/history?path=$enc", null, prefs.deviceToken)
            HistoryPayload.mapList(res.code, res.body)
        }

    suspend fun restorePageVersion(path: String, versionId: String): HistoryOutcome<RestoredPage> =
        withContext(Dispatchers.IO) {
            if (!prefs.isPaired) return@withContext HistoryOutcome.Unpaired
            if (!HistoryPayload.VERSION_ID.matches(versionId)) {
                return@withContext HistoryOutcome.Error("Invalid version.")
            }
            val cur = db.getPage(path)
                ?: return@withContext HistoryOutcome.Error("Page not found on this phone.")
            if (cur.hasConflict) {
                return@withContext HistoryOutcome.Error("Resolve the sync conflict first.")
            }
            val baseSha = cur.baseSha256
            val base = findReachableBaseUrl() ?: return@withContext HistoryOutcome.Offline
            val token = prefs.deviceToken
            val res = httpRequest(
                "POST",
                "$base/api/page/restore",
                HistoryPayload.restoreRequestBody(path, versionId, baseSha),
                token,
            )
            val mapped = HistoryPayload.mapRestore(res.code, res.body, versionId)
            val restored = when (mapped) {
                is HistoryOutcome.Ok -> mapped.value
                else -> return@withContext mapped
            }
            var fetched: NotePage? = null
            for (attempt in 0 until 3) {
                fetched = runCatching { fetchRemotePage(base, token, path) }.getOrNull()
                if (fetched != null) break
                if (attempt < 2) delay(300)
            }
            if (fetched != null) {
                db.upsertPage(fetched)
                HistoryOutcome.Ok(
                    RestoredPage(
                        sha256 = fetched.baseSha256,
                        updatedAtMs = fetched.updatedAtMs,
                        fetched = true,
                    )
                )
            } else {
                HistoryOutcome.Ok(
                    RestoredPage(
                        sha256 = restored.sha256,
                        updatedAtMs = restored.updatedAtMs,
                        fetched = false,
                    )
                )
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
                    deletedRemote = false,
                    forceRecreate = false,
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
                    deletedRemote = false,
                    forceRecreate = false,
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
            deletedRemote = false,
            forceRecreate = false,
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

    /**
     * Opens a connection that honors the transport policy: HTTPS connections
     * are pinned to the paired desktop certificate, plaintext is only allowed
     * to loopback, and anything else throws before a byte is sent.
     */
    private fun openConnection(urlStr: String, certPin: String? = null): HttpURLConnection {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        val pin = certPin?.takeIf { it.isNotBlank() } ?: prefs.certPin
        val policyError = TlsPin.prepare(conn, urlStr, pin)
        if (policyError != null) throw java.io.IOException(policyError)
        return conn
    }

    private fun httpRequest(
        method: String,
        urlStr: String,
        jsonBody: String?,
        token: String?,
        timeoutMs: Int = 8000,
        extraHeaders: Map<String, String> = emptyMap(),
        certPin: String? = null,
    ): HttpRes {
        return try {
            val conn = openConnection(urlStr, certPin).apply {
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
