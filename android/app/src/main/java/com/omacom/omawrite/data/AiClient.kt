package com.omacom.omawrite.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicReference

class AiClient(private val prefs: PrefsStore) {

    // Latency latch (PC parity) + single-slot negative cache are
    // process-wide companion state (below): the editor and the
    // accessibility service each own an AiClient, so per-instance state
    // would let one surface trip the latch while the other keeps firing.
    // These instance accessors delegate to the shared state, so existing
    // call sites (`lastLatencyMs`, `isAutoLatencyLimited()`) are unchanged.
    // Latch rule: set when recorded latency exceeds LATENCY_LIMIT_MS;
    // auto suggest() then short-circuits to "" until a manual (or
    // retry-leg) fast success clears it. See updatedAutoLatencyLimited.
    // Recorded latency is time-to-first-content-token (first non-blank
    // cleaned streaming preview) for streamed successes, and total
    // elapsed for every other outcome (see requestSuggestion).
    // Negative cache: negativeCacheSignature of the last final
    // empty/error request; auto suggest() short-circuits on a match.
    val lastLatencyMs: Long
        get() = sharedLastLatencyMs

    val autoLatencyLimited: Boolean
        get() = sharedAutoLatencyLimited

    fun isAutoLatencyLimited(): Boolean = sharedAutoLatencyLimited

    /**
     * Clear the shared latency latch (PC parity: model/endpoint/effort/
     * context/enabled changes). Only the latch flag is cleared;
     * [lastLatencyMs] keeps the last measured value until the next
     * completed request overwrites it. Companion-backed, so calling this
     * on either surface's AiClient clears the latch for both. Not called
     * from inside AiClient; wired at AI-settings save and on the editor
     * aiEnabled false->true toggle in OmawriteApp.
     */
    fun clearLatencyLatch() = AiClient.clearLatencyLatch()

    /** Clear the shared single-slot negative cache for both surfaces. */
    fun clearNegativeCache() = AiClient.clearNegativeCache()

    // Caller must hold sharedStateLock. Pure latch update, no I/O.
    private fun applyLatencyLocked(
        elapsedMs: Long,
        manual: Boolean,
        success: Boolean,
        isRetry: Boolean,
    ) {
        sharedLastLatencyMs = elapsedMs
        sharedAutoLatencyLimited = updatedAutoLatencyLimited(
            sharedAutoLatencyLimited, elapsedMs, manual, success, isRetry,
        )
    }

    private fun recordLatency(
        elapsedMs: Long,
        manual: Boolean,
        success: Boolean,
        isRetry: Boolean = false,
    ) {
        val elapsed = elapsedMs.coerceAtLeast(0L)
        synchronized(sharedStateLock) {
            applyLatencyLocked(elapsed, manual, success, isRetry)
        }
    }

    // Final empty/error outcome: latch update + negative-cache store in
    // one locked section, so a concurrent gate check on the other
    // surface never observes one without the other.
    private fun recordLatencyAndSetNegativeCache(
        elapsedMs: Long,
        manual: Boolean,
        isRetry: Boolean,
        signature: String,
    ) {
        val elapsed = elapsedMs.coerceAtLeast(0L)
        synchronized(sharedStateLock) {
            applyLatencyLocked(elapsed, manual, false, isRetry)
            sharedNegativeCacheSlot = signature
        }
    }

    // Non-empty success: latch update + conditional negative-cache clear
    // (only when the slot still holds this request's signature) atomically.
    private fun recordLatencyAndClearNegativeCacheIfMatches(
        elapsedMs: Long,
        manual: Boolean,
        isRetry: Boolean,
        signature: String,
    ) {
        val elapsed = elapsedMs.coerceAtLeast(0L)
        synchronized(sharedStateLock) {
            applyLatencyLocked(elapsed, manual, true, isRetry)
            if (sharedNegativeCacheSlot == signature) sharedNegativeCacheSlot = null
        }
    }

    // Auto gate: latch and negative-cache slot read as one consistent
    // snapshot under the same lock the record* helpers write under. The
    // signature itself is computed by the caller from its (immutable)
    // clipped prefix/suffix before this runs.
    private fun isAutoBlocked(signature: String): Boolean =
        synchronized(sharedStateLock) {
            sharedAutoLatencyLimited ||
                (sharedNegativeCacheSlot != null && sharedNegativeCacheSlot == signature)
        }

    /** Accumulator for one streamed completion (see processStreamLine). */
    class StreamState {
        private val rawBuilder = StringBuilder()
        val rawText: String get() = rawBuilder.toString()
        var errorMessage: String = ""
        var sawDataPayload: Boolean = false
        var done: Boolean = false

        internal fun appendRawText(text: String) {
            rawBuilder.append(text)
        }

        internal fun isRawEmpty(): Boolean = rawBuilder.isEmpty()
    }

    /**
     * Models from the last successful `/models` fetch for [baseUrl], or empty
     * when the cache belongs to a different provider.
     */
    fun cachedModels(baseUrl: String): List<String> {
        val base = baseUrl.trim().trimEnd('/')
        if (base.isEmpty() || prefs.modelsCacheBaseUrl != base) return emptyList()
        return prefs.cachedModels
    }

    /**
     * True when the cached model list for [baseUrl] is missing or older than
     * [MODELS_CACHE_MAX_AGE_MS] (the periodic-refresh trigger).
     */
    fun modelsCacheStale(baseUrl: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val base = baseUrl.trim().trimEnd('/')
        if (base.isEmpty()) return true
        if (prefs.modelsCacheBaseUrl != base) return true
        return !isModelsCacheFresh(prefs.lastModelsFetchMs, nowMs)
    }

    /**
     * Fetches `/models`. With [force] false a fresh cached list for the same
     * base URL is returned without any network request (periodic refresh
     * path); force true always re-fetches and replaces the cache.
     */
    suspend fun fetchModels(baseUrl: String, apiKey: String, force: Boolean = true): Result<List<String>> =
        withContext(Dispatchers.IO) {
            val base = baseUrl.trim().trimEnd('/')
            if (!force) {
                val cached = cachedModels(base)
                if (cached.isNotEmpty() && !modelsCacheStale(base)) {
                    return@withContext Result.success(cached)
                }
            }
            runCatching {
                require(base.startsWith("http://") || base.startsWith("https://")) {
                    "Base URL must start with http:// or https://"
                }
                val conn = (URL("$base/models").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 10_000
                    readTimeout = 12_000
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "notesmax-android/ai")
                    if (apiKey.isNotBlank()) {
                        setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
                    }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } } ?: ""
                conn.disconnect()
                require(code in 200..299) { extractError(body, "HTTP $code") }

                val root = JSONObject(body)
                val arr = root.optJSONArray("data") ?: root.optJSONArray("models") ?: JSONArray()
                val seen = linkedSetOf<String>()
                val reasoningMap = mutableMapOf<String, String>()
                for (i in 0 until arr.length()) {
                    val item = arr.opt(i)
                    val id = when (item) {
                        is String -> item.trim()
                        is JSONObject -> {
                            val mid = item.optString("id").ifBlank { item.optString("name") }.trim()
                            if (mid.isNotBlank() && !isNonChatModelId(mid)) {
                                val effort = extractLowestReasoningEffort(item)
                                if (effort.isNotBlank()) reasoningMap[mid] = effort
                            }
                            mid
                        }
                        else -> ""
                    }
                    if (id.isNotBlank() && !isNonChatModelId(id)) seen += id
                }
                val sorted = seen.sortedBy { it.lowercase() }
                prefs.saveModelReasoningEfforts(reasoningMap)
                prefs.cachedModels = sorted
                prefs.modelsCacheBaseUrl = base
                prefs.lastModelsFetchMs = System.currentTimeMillis()
                sorted
            }
        }

    suspend fun suggest(
        prefix: String,
        suffix: String = "",
        manual: Boolean = false,
        onPartial: ((String) -> Unit)? = null,
    ): String = withContext(Dispatchers.IO) {
        if (!prefs.isAiConfigured) return@withContext ""
        if (prefix.count { !it.isWhitespace() } < 2) return@withContext ""
        val totalChars = prefs.aiContextTokens.coerceIn(50, 4000) * 4
        val maxPrefix = maxOf(120, (totalChars * 85) / 100)
        val maxSuffix = maxOf(40, totalChars - maxPrefix)
        val clippedPrefix = prefix.takeLast(maxPrefix)
        val clippedSuffix = suffix.take(maxSuffix)
        if (!manual && isAutoBlocked(negativeCacheSignature(clippedPrefix, clippedSuffix))) {
            return@withContext ""
        }
        requestSuggestion(
            clippedPrefix,
            clippedSuffix,
            allowRetry = true,
            manual = manual,
            onPartial = onPartial,
        )
    }

    private suspend fun requestSuggestion(
        prefix: String,
        suffix: String,
        allowRetry: Boolean,
        omitReasoningEffort: Boolean = false,
        manual: Boolean = false,
        onPartial: ((String) -> Unit)? = null,
        isRetry: Boolean = false,
    ): String {
        val startNs = System.nanoTime()
        fun elapsedMs(): Long = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        val base = prefs.aiBaseUrl.trim().trimEnd('/')
        val model = prefs.aiModel.trim()
        val key = prefs.aiApiKey.trim()

        val messages = JSONArray().apply {
            put(JSONObject().apply {
                put("role", "system")
                put(
                    "content",
                    "Inline autocomplete engine. Output ONLY the text to insert at <CURSOR> (no quotes, fences, commentary, or repeated text).\n" +
                        "Use ASD-STE100 (Simplified Technical English): simple everyday approved words with one clear meaning and one part of speech, active voice, clear grammar, consistent technical nouns/verbs, and NEVER use em dashes (—) or en dashes (–).\n" +
                        "Suggest the next 1-4 natural words, or finish the current sentence if obvious. Always output a natural continuation.\n" +
                        "Start with a leading space if <CURSOR> follows a completed word with no trailing space. Stay on one line."
                )
            })
            put(JSONObject().apply {
                put("role", "user")
                put("content", buildUserContent(prefix, suffix))
            })
        }

        val effort = if (omitReasoningEffort) {
            ""
        } else {
            resolveReasoningEffort(prefs.aiReasoningMode, prefs.getModelReasoningEffort(model))
        }
        val hadEffort = effort.isNotBlank()
        val payload = JSONObject().apply {
            put("model", model)
            put("messages", messages)
            put("stream", true)
            if (hadEffort) put("reasoning_effort", effort)
        }
        val signature = negativeCacheSignature(prefix, suffix)

        // TTFT (PC streamState->firstPreviewElapsedMs): elapsed at the first
        // non-blank cleaned streaming preview, null until then. Declared
        // before the HTTP call/try so every recordLatency* exit — HTTP-400
        // retry, stream-error, cleaned-empty (retry + final), success, and
        // the catch-all — records firstContentTokenMs ?: totalElapsed,
        // mirroring PC's single elapsedMs for all finished-handler outcomes
        // (aicompleter.cpp:1530-1532). Per-invocation: a retry leg starts
        // at null again. Only the recorded VALUE changes; retry gating and
        // negative-cache behaviour are untouched.
        var firstContentTokenMs: Long? = null

        val connRef = AtomicReference<HttpURLConnection?>()
        val cancelHandler = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause is CancellationException) connRef.get()?.disconnect()
        }
        return try {
            currentCoroutineContext().ensureActive()
            val conn = (URL("$base/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8_000
                readTimeout = 20_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "notesex-android/ai")
                if (key.isNotBlank()) setRequestProperty("Authorization", "Bearer $key")
            }.also { connRef.set(it) }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode

            if (code !in 200..299) {
                val body = conn.errorStream?.let {
                    BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() }
                } ?: ""
                conn.disconnect()
                val elapsed = firstContentTokenMs ?: elapsedMs()
                if (shouldRetryOnHttp400(code, body, allowRetry, hadEffort)) {
                    recordLatency(elapsed, manual, false, isRetry)
                    return requestSuggestion(
                        prefix,
                        suffix,
                        allowRetry = false,
                        omitReasoningEffort = true,
                        manual = manual,
                        onPartial = onPartial,
                        isRetry = true,
                    )
                }
                recordLatencyAndSetNegativeCache(elapsed, manual, isRetry, signature)
                return ""
            }

            val state = StreamState()
            val fullBody = StringBuilder()
            var lastPartial = ""
            // Preview coalescing (PC m_lastPreviewEmitMs): 0 = no preview
            // emitted this request. Local to this dispatch, so each new
            // request (incl. the omit-effort retry leg) starts unthrottled.
            var lastPartialEmitMs = 0L
            // firstContentTokenMs is declared before the HTTP call (above):
            // the first non-blank cleaned preview below sets it (before the
            // throttle check, PC order); it stays null when nothing was
            // ever previewed (plain-JSON fallback / empty / early error).
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    fullBody.append(line).append('\n')
                    processStreamLine(line, state)
                    currentCoroutineContext().ensureActive()
                    if (!state.isRawEmpty()) {
                        val preview = sanitizeSuggestion(streamingPreviewRaw(state.rawText), prefix, suffix)
                        if (firstContentTokenMs == null && preview.isNotBlank()) {
                            firstContentTokenMs = elapsedMs()
                        }
                        // Unchanged-skip BEFORE the timestamp check (PC
                        // order): an identical preview neither emits nor
                        // consumes the throttle window. Throttled chunks
                        // still accumulate in state; the next line picks
                        // up the latest preview, and the final cleaned
                        // result below is returned regardless.
                        if (preview.isNotEmpty() && preview != lastPartial) {
                            val nowMs = elapsedMs()
                            if (lastPartialEmitMs <= 0L || nowMs - lastPartialEmitMs >= 40L) {
                                lastPartialEmitMs = nowMs
                                lastPartial = preview
                                runCatching { onPartial?.invoke(preview) }
                            }
                        }
                    }
                    if (state.done) break
                }
            }
            conn.disconnect()
            currentCoroutineContext().ensureActive()
            // PC finished-handler elapsedMs: firstPreview if previewed,
            // else total — this one value feeds every outcome below.
            val elapsed = firstContentTokenMs ?: elapsedMs()

            // Mid-stream error payload (HTTP 200): ANY recorded stream
            // error makes the completion incomplete, even if content
            // already streamed — drop the content (PC parity: ghost path
            // discards the preview, records failure latency, sets the
            // negative cache, and never clears it). Retry once without
            // reasoning_effort only when the error names it; that retry
            // leg's outcome is then final.
            if (state.errorMessage.isNotEmpty()) {
                if (shouldRetryOnStreamError(state.errorMessage, allowRetry, hadEffort)) {
                    recordLatency(elapsed, manual, false, isRetry)
                    return requestSuggestion(
                        prefix,
                        suffix,
                        allowRetry = false,
                        omitReasoningEffort = true,
                        manual = manual,
                        onPartial = onPartial,
                        isRetry = true,
                    )
                }
                recordLatencyAndSetNegativeCache(elapsed, manual, isRetry, signature)
                return ""
            }

            val raw = when {
                !state.isRawEmpty() -> state.rawText
                state.sawDataPayload -> ""
                // Provider ignored stream:true: fall back to the plain-JSON
                // body accumulated over the whole response.
                else -> extractCompletionText(fullBody.toString())
            }
            val cleaned = sanitizeSuggestion(raw, prefix, suffix)
            if (cleaned.isNotEmpty()) {
                // elapsed already carries firstContentTokenMs ?: total (PC).
                recordLatencyAndClearNegativeCacheIfMatches(elapsed, manual, isRetry, signature)
                cleaned
            } else if (shouldRetryCleanedEmpty(allowRetry, hadEffort)) {
                recordLatency(elapsed, manual, false, isRetry)
                return requestSuggestion(
                    prefix,
                    suffix,
                    allowRetry = false,
                    omitReasoningEffort = true,
                    manual = manual,
                    onPartial = onPartial,
                    isRetry = true,
                )
            } else {
                recordLatencyAndSetNegativeCache(elapsed, manual, isRetry, signature)
                ""
            }
        } catch (e: CancellationException) {
            connRef.get()?.disconnect()
            throw e
        } catch (_: Exception) {
            connRef.get()?.disconnect()
            currentCoroutineContext().ensureActive()
            recordLatencyAndSetNegativeCache(firstContentTokenMs ?: elapsedMs(), manual, isRetry, signature)
            ""
        } finally {
            connRef.get()?.disconnect()
            cancelHandler?.dispose()
        }
    }

    private fun extractError(body: String, fallback: String): String = runCatching {
        val root = JSONObject(body)
        root.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
            ?: root.optString("message").takeIf { it.isNotBlank() }
            ?: fallback
    }.getOrDefault(fallback)

    companion object {
        const val LATENCY_LIMIT_MS: Long = 1500L
        const val NEGATIVE_CACHE_PREFIX_CHARS: Int = 200
        const val NEGATIVE_CACHE_SUFFIX_CHARS: Int = 8000

        /** How long a fetched `/models` list is served from cache before refetching. */
        const val MODELS_CACHE_MAX_AGE_MS: Long = 24L * 60 * 60 * 1000L

        /** True when [lastFetchMs] is set, not in the future, and within [maxAgeMs] of [nowMs]. */
        fun isModelsCacheFresh(
            lastFetchMs: Long,
            nowMs: Long,
            maxAgeMs: Long = MODELS_CACHE_MAX_AGE_MS,
        ): Boolean = lastFetchMs > 0L && nowMs >= lastFetchMs && nowMs - lastFetchMs < maxAgeMs

        // Process-wide latch + negative-cache state, shared by every
        // AiClient instance (editor + accessibility service run in the
        // same process; no android:process split). @Volatile makes
        // single-field reads (instance getters, isAutoLatencyLimited())
        // visible across editor/service coroutines without locking;
        // every compound read-modify-write (record*, the auto gate,
        // clears) is synchronized on sharedStateLock.
        // In-memory only: resets when the process dies, as before.
        @Volatile private var sharedLastLatencyMs: Long = 0L
        @Volatile private var sharedAutoLatencyLimited: Boolean = false
        @Volatile private var sharedNegativeCacheSlot: String? = null
        private val sharedStateLock = Any()

        /**
         * Clear the shared latency latch for all AiClient instances.
         * Call on AI-settings save when model/endpoint/effort/context/
         * enabled changed (PC parity). Only the latch flag is cleared;
         * the shared last-latency value is retained until the next
         * completed request overwrites it.
         */
        fun clearLatencyLatch() {
            synchronized(sharedStateLock) { sharedAutoLatencyLimited = false }
        }

        /** Clear the shared single-slot negative cache for all instances. */
        fun clearNegativeCache() {
            synchronized(sharedStateLock) { sharedNegativeCacheSlot = null }
        }

        private val REASONING_ORDER = listOf("none", "minimal", "low", "medium", "high", "xhigh")
        private val NON_CHAT_TOKENS = listOf(
            "embedding", "tts", "whisper", "moderation", "image", "dall-e",
            "stable-diffusion", "realtime", "audio", "translate",
        )

        fun buildUserContent(prefix: String, suffix: String): String =
            "Complete at <CURSOR>:\n$prefix<CURSOR>$suffix"

        fun isNonChatModelId(id: String): Boolean {
            val lower = id.lowercase()
            return NON_CHAT_TOKENS.any { lower.contains(it) }
        }

        fun resolveReasoningEffort(mode: String, discovered: String): String =
            when (mode.trim().lowercase()) {
                "none" -> ""
                "minimal", "low", "medium", "high", "xhigh" -> mode.trim().lowercase()
                else -> discovered
            }

        fun pickLowestReasoningEffort(efforts: List<String>): String {
            val set = efforts.map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
            return REASONING_ORDER.firstOrNull { it in set } ?: ""
        }

        fun extractLowestReasoningEffort(item: JSONObject): String {
            fun arrayStrings(arr: JSONArray?): List<String> {
                if (arr == null) return emptyList()
                return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }
            for (k in listOf("reasoning_efforts", "supported_reasoning_efforts", "reasoning_effort_levels")) {
                val lowest = pickLowestReasoningEffort(arrayStrings(item.optJSONArray(k)))
                if (lowest.isNotBlank()) return lowest
            }
            item.optJSONObject("reasoning")?.let { r ->
                for (k in listOf("efforts", "supported_efforts", "levels", "allowed")) {
                    val lowest = pickLowestReasoningEffort(arrayStrings(r.optJSONArray(k)))
                    if (lowest.isNotBlank()) return lowest
                }
                val def = r.optString("default_effort").trim().lowercase()
                if (def.isNotBlank()) return def
            }
            item.optJSONObject("capabilities")?.let { cap ->
                for (k in listOf("reasoning_efforts", "supported_reasoning_efforts", "reasoning_effort_levels")) {
                    val lowest = pickLowestReasoningEffort(arrayStrings(cap.optJSONArray(k)))
                    if (lowest.isNotBlank()) return lowest
                }
            }
            return item.optString("reasoning_effort").trim().lowercase()
        }

        // PC isWordChar: letters/digits plus '_' count as word characters.
        private fun isWordChar(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_'

        // PC isSentenceTerminator: ASCII . ! ? plus CJK 。！？ (U+3002/U+FF01/U+FF1F).
        private fun isSentenceTerminator(ch: Char): Boolean =
            ch == '.' || ch == '!' || ch == '?' ||
                ch == '\u3002' || ch == '\uFF01' || ch == '\uFF1F'

        // PC thinkOpenTagRegex / thinkCloseTagRegex / thinkBlock /
        // trailingPartialTag (aicompleter.cpp), all case-insensitive.
        // [^>]* after \b admits attribute variants ("<think type=...>").
        private val THINK_OPEN_TAG_REGEX =
            Regex("<think(?:ing)?\\b[^>]*>", RegexOption.IGNORE_CASE)
        private val THINK_CLOSE_TAG_REGEX =
            Regex("</think(?:ing)?\\b[^>]*>", RegexOption.IGNORE_CASE)
        private val THINK_BLOCK_REGEX =
            Regex("<think(?:ing)?\\b[^>]*>[\\s\\S]*?</think(?:ing)?\\b[^>]*>", RegexOption.IGNORE_CASE)
        private val TRAILING_PARTIAL_THINK_TAG_REGEX =
            Regex("</?(?:think|thinking)\\b[^>]*$", RegexOption.IGNORE_CASE)

        fun sanitizeSuggestion(raw: String, prefix: String, suffix: String): String {
            if (raw.isEmpty()) return ""
            // PC order (aicompleter.cpp sanitizeSuggestion): stripReasoningTags
            // FIRST (closed-block removal AND unclosed truncation), then CRLF
            // normalization, fence strip, and only then <CURSOR> deletion.
            // Truncating before <CURSOR> deletion matters: deletion can join
            // letters into a tag ("<thi<CURSOR>nk>") or supply a tag's
            // terminating '>' ("<think<CURSOR>"), and PC decides on the raw
            // text. Monotonic rule: drop everything from the first unclosed
            // open (no blank-line tail salvage), so settled text never
            // resurrects text the preview held back.
            var out = raw.replace(THINK_BLOCK_REGEX, "")
            THINK_OPEN_TAG_REGEX.find(out)?.let { open ->
                out = out.substring(0, open.range.first)
            }
            out = out
                .replace("\r\n", "\n")
                .replace('\r', '\n')
            if (out.startsWith("```")) {
                val nl = out.indexOf('\n')
                if (nl >= 0) out = out.substring(nl + 1)
                if (out.endsWith("```")) out = out.dropLast(3)
            }
            out = out.replace("<CURSOR>", "")
            out = out.trimStart('\n')
            val nlIdx = out.indexOf('\n')
            if (nlIdx >= 0) out = out.substring(0, nlIdx)
            if (out.length >= 2 && out.startsWith('"') && out.endsWith('"') && !prefix.endsWith('"')) {
                out = out.substring(1, out.length - 1)
            }

            // Strip echoed prefix tail
            val maxOverlap = minOf(prefix.length, out.length, 80)
            for (len in maxOverlap downTo 2) {
                val startInPrefix = prefix.length - len
                val boundary = startInPrefix == 0 ||
                    !isWordChar(prefix[startInPrefix - 1]) ||
                    !isWordChar(prefix[startInPrefix])
                if (boundary && prefix.endsWith(out.substring(0, len))) {
                    out = out.substring(len)
                    break
                }
            }
            // Never allow em dashes or en dashes (ASD-STE100 plain style)
            out = out.replace(Regex("\\s*[\\u2014\\u2013]\\s*"), ", ")
            // PC parity fixup (redundant after the dash rule above, kept as in PC):
            // normalize a leading comma's whitespace run to ", ".
            out = out.replace(Regex("^,\\s+"), ", ")

            if (prefix.isNotEmpty() && prefix.last().isWhitespace()) {
                out = out.trimStart(' ')
            } else if (prefix.isNotEmpty() && out.isNotEmpty() && !out.first().isWhitespace()) {
                val prevCh = prefix.last()
                val firstCh = out.first()
                if (prevCh in ".,!?:;)]" && isWordChar(firstCh)) {
                    out = " $out"
                } else if (isWordChar(prevCh) && firstCh.isLetter()) {
                    val firstToken = out.takeWhile { it.isLetter() || it == '\'' }.lowercase()
                    val boundary = firstToken.length == out.length || !isWordChar(out[firstToken.length])
                    if (firstCh.isUpperCase() || (boundary && firstToken in STANDALONE_STARTERS)) {
                        out = " $out"
                    }
                }
            }
            // Cap to at most one sentence so chatty models never flood the
            // editor (PC parity). Terminators are . ! ? and CJK 。！？.
            for (i in out.indices) {
                val ch = out[i]
                if (!isSentenceTerminator(ch)) continue
                // Skip decimals like "3.14" or ellipses "...".
                if (ch == '.' && i + 1 < out.length &&
                    (out[i + 1].isDigit() || out[i + 1] == '.')
                ) {
                    continue
                }
                // Only terminate when followed by whitespace (a second sentence begins).
                if (i + 1 < out.length && out[i + 1].isWhitespace()) {
                    // Abbreviation guard (PC parity, deliberately simplified):
                    // a '.' after fewer than 3 letters (e.g. "e.g. ", "Mr. ")
                    // does not end the sentence. No abbreviation list is
                    // consulted, so e.g. "Mrs. " (3 letters) still cuts.
                    var wordLen = 0
                    for (j in i - 1 downTo 0) {
                        if (!out[j].isLetter()) break
                        ++wordLen
                    }
                    if (wordLen >= 3 || ch != '.') {
                        out = out.substring(0, i + 1)
                        break
                    }
                }
            }
            // Strip suffix overlap
            if (suffix.isNotEmpty() && out.isNotEmpty()) {
                val maxSuf = minOf(suffix.length, out.length, 60)
                for (len in maxSuf downTo 2) {
                    if (out.endsWith(suffix.substring(0, len))) {
                        out = out.dropLast(len)
                        break
                    }
                }
            }
            out = out.trimEnd()
            // PC maxSuggestionChars = 240, with last-space backtrack when
            // the cut point is past index 20 (PC uses ' ' only).
            if (out.length > 240) {
                var capped = out.substring(0, 240)
                val lastSpace = capped.lastIndexOf(' ')
                if (lastSpace > 20) capped = capped.substring(0, lastSpace)
                out = capped
            }
            return if (out.isBlank()) "" else out
        }

        /**
         * Raw text safe to preview mid-stream (PC streamingPreviewRaw): hold
         * back a trailing fragment that may be a think/thinking tag split
         * across chunks (including split inside attributes), and truncate
         * at the first unclosed think-family open tag so reasoning is
         * never shown. Closed think blocks pass through untouched;
         * sanitizeSuggestion removes them.
         */
        fun streamingPreviewRaw(raw: String): String {
            var out = raw
            var holdback = 0
            for (tag in listOf("<think>", "</think>", "<thinking>", "</thinking>")) {
                val maxLen = minOf(tag.length - 1, out.length)
                for (len in maxLen downTo holdback + 1) {
                    val suffix = out.substring(out.length - len)
                    if (tag.startsWith(suffix, ignoreCase = true)) {
                        holdback = len
                        break
                    }
                }
            }
            // Also hold back a think-family tag split inside its attributes
            // ("<think attr=" with no closing '>' yet).
            TRAILING_PARTIAL_THINK_TAG_REGEX.find(out)?.let { partial ->
                holdback = maxOf(holdback, out.length - partial.range.first)
            }
            if (holdback > 0) out = out.dropLast(holdback)

            var searchFrom = 0
            while (searchFrom <= out.length) {
                val open = THINK_OPEN_TAG_REGEX.find(out, searchFrom) ?: break
                val close = THINK_CLOSE_TAG_REGEX.find(out, open.range.last + 1)
                    ?: return out.substring(0, open.range.first)
                searchFrom = close.range.last + 1
            }
            return out
        }

        /**
         * Single-slot negative-cache signature over the (clipped) pair a
         * request was made with: prefix tail + anchor (prefix length) +
         * suffix head, NUL-separated. Any edit to the tail, the cursor
         * position, or the head of the suffix changes the signature.
         */
        fun negativeCacheSignature(prefix: String, suffix: String): String =
            prefix.takeLast(NEGATIVE_CACHE_PREFIX_CHARS) + "\u0000" +
                prefix.length.toString() + "\u0000" +
                suffix.take(NEGATIVE_CACHE_SUFFIX_CHARS)

        /** Next latch state (PC recordLatency rules, strict inequalities). */
        fun updatedAutoLatencyLimited(
            current: Boolean,
            elapsedMs: Long,
            manual: Boolean,
            success: Boolean,
            isRetry: Boolean,
        ): Boolean = when {
            elapsedMs > LATENCY_LIMIT_MS -> true
            (manual || isRetry) && success && elapsedMs < LATENCY_LIMIT_MS -> false
            else -> current
        }

        fun mentionsReasoningEffort(text: String): Boolean = text.contains("reasoning_effort")

        /** Cleaned-empty retry: once, only if the first leg sent an effort. */
        fun shouldRetryCleanedEmpty(allowRetry: Boolean, hadEffort: Boolean): Boolean =
            allowRetry && hadEffort

        fun shouldRetryOnHttp400(
            statusCode: Int,
            body: String,
            allowRetry: Boolean,
            hadEffort: Boolean,
        ): Boolean =
            statusCode == 400 && allowRetry && hadEffort && mentionsReasoningEffort(body)

        fun shouldRetryOnStreamError(
            errorMessage: String,
            allowRetry: Boolean,
            hadEffort: Boolean,
        ): Boolean =
            allowRetry && hadEffort && mentionsReasoningEffort(errorMessage)

        /**
         * One SSE line into [state]: comments (":..."), blanks, and
         * event:/id:/retry: lines carry no content. "data:" payloads are
         * parsed as streamed chunks; a bare line starting with "{" is
         * tolerated as an NDJSON payload (never marks sawDataPayload).
         */
        fun processStreamLine(line: String, state: AiClient.StreamState) {
            val stripped = line.trimEnd('\r', '\n')
            if (stripped.startsWith(":")) return
            if (stripped.startsWith("data:")) {
                processStreamPayload(stripped.substring(5), state, fromDataLine = true)
            } else if (stripped.trim().startsWith("{")) {
                processStreamPayload(stripped, state, fromDataLine = false)
            }
        }

        /**
         * One payload into [state]. "[DONE]" ends the stream. Only a
         * successfully parsed object from a data: line sets sawDataPayload.
         * The first mid-stream error message is recorded. Content
         * precedence mirrors PC: delta.content (string or array parts),
         * then delta.text, then choices[0].text, then message.content
         * (string or array parts). Reasoning fields are never read.
         * A handled-but-empty chunk appends nothing but still blocks the
         * fallbacks below it.
         */
        fun processStreamPayload(payloadText: String, state: AiClient.StreamState, fromDataLine: Boolean) {
            val payload = payloadText.trim()
            if (payload.isEmpty()) return
            if (payload == "[DONE]") {
                if (fromDataLine) state.sawDataPayload = true
                state.done = true
                return
            }
            val root = try {
                JSONObject(payload)
            } catch (_: Exception) {
                return
            }
            if (fromDataLine) state.sawDataPayload = true
            streamErrorMessage(root)?.let { message ->
                if (state.errorMessage.isEmpty()) state.errorMessage = message
                return
            }
            val choices = root.optJSONArray("choices") ?: return
            if (choices.length() == 0) return
            val first = choices.optJSONObject(0) ?: return
            streamChunkText(first)?.let { state.appendRawText(it) }
        }

        /**
         * Plain-JSON (non-streamed) completion body: message.content
         * (string or array parts) when present, else choices[0].text.
         * "" on unparseable bodies, missing/empty choices, or error-only
         * bodies (which carry no choices).
         */
        fun extractCompletionText(body: String): String {
            val root = try {
                JSONObject(body)
            } catch (_: Exception) {
                return ""
            }
            val choices = root.optJSONArray("choices") ?: return ""
            if (choices.length() == 0) return ""
            val first = choices.optJSONObject(0) ?: return ""
            first.optJSONObject("message")?.let { message ->
                streamContentText(message.opt("content"))?.let { return it }
            }
            val text = first.opt("text")
            return if (text is String) text else ""
        }

        private fun streamErrorMessage(root: JSONObject): String? {
            if (!root.has("error") || root.isNull("error")) return null
            return when (val err = root.opt("error")) {
                is JSONObject -> err.optString("message", "").trim().ifEmpty { "Completion error." }
                is String -> err.trim().takeIf { it.isNotEmpty() }
                else -> null
            }
        }

        private fun streamChunkText(choice: JSONObject): String? {
            choice.optJSONObject("delta")?.let { delta ->
                streamContentText(delta.opt("content"))?.let { return it }
                val deltaText = delta.opt("text")
                if (deltaText is String) return deltaText
            }
            val choiceText = choice.opt("text")
            if (choiceText is String) return choiceText
            choice.optJSONObject("message")?.let { message ->
                return streamContentText(message.opt("content"))
            }
            return null
        }

        private fun streamContentText(value: Any?): String? = when (value) {
            is String -> value
            is JSONArray -> {
                val sb = StringBuilder()
                for (i in 0 until value.length()) {
                    value.optJSONObject(i)?.let { part ->
                        // PC appendStreamContentArray parity: a present
                        // non-"text" type (e.g. "thinking") is not completion
                        // text; parts without a type keep legacy behaviour.
                        // Covers both delta.content and message.content,
                        // which both route through here.
                        if (!(part.has("type") && part.optString("type") != "text")) {
                            // PC strict typing: QJsonValue.toString() yields
                            // "" for any non-String text (42 -> "", not
                            // "42"); org.json optString would coerce, so
                            // take the value only if it actually is a
                            // String. Missing/null/non-string contributes
                            // "" — the array still returns non-null, so
                            // handled/fallthrough semantics are unchanged.
                            sb.append(part.opt("text") as? String ?: "")
                        }
                    }
                }
                sb.toString()
            }
            else -> null
        }

        private val STANDALONE_STARTERS = setOf(
            "the", "a", "an", "and", "or", "but", "is", "are", "was", "were", "be", "been",
            "being", "to", "of", "in", "on", "at", "for", "with", "from", "by", "about", "as",
            "into", "that", "this", "these", "those", "it", "it's", "you", "you're", "we", "we're",
            "they", "they're", "he", "she", "i", "i'm", "my", "your", "our", "their", "not", "no",
            "do", "does", "did", "don't", "can", "can't", "could", "will", "won't", "would",
            "should", "must", "may", "have", "has", "had", "if", "when", "where", "what", "why",
            "how", "who", "which", "so", "then", "than", "just", "very", "more", "most", "all",
            "some", "any", "now", "here", "there", "also", "still", "even", "only", "because",
            "while", "before", "after", "use", "make", "get", "go", "take", "give", "need",
            "want", "know", "think", "see", "work", "works", "help", "keep", "show",
        )
    }
}
