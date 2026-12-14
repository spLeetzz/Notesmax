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
    private val refreshIntervalMs = 30 * 60 * 1000L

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

    suspend fun refreshModelsIfStale() {
        if (!prefs.isAiConfigured) return
        val now = System.currentTimeMillis()
        if (prefs.lastModelsFetchMs > 0L && (now - prefs.lastModelsFetchMs) < refreshIntervalMs) return
        fetchModels(prefs.aiBaseUrl, prefs.aiApiKey, force = false)
    }

    suspend fun fetchModels(baseUrl: String, apiKey: String, force: Boolean = true): Result<List<String>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val base = baseUrl.trim().trimEnd('/')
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
                prefs.saveModelReasoningEfforts(reasoningMap)
                prefs.lastModelsFetchMs = System.currentTimeMillis()
                seen.sortedBy { it.lowercase() }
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
                val elapsed = elapsedMs()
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
            // TTFT: elapsed at the first non-blank cleaned streaming
            // preview. Stays null when nothing was ever previewed
            // (plain-JSON fallback / empty / error), where the total
            // elapsed below remains the recorded latency.
            var firstContentTokenMs: Long? = null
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
                        if (preview.isNotEmpty() && preview != lastPartial) {
                            lastPartial = preview
                            runCatching { onPartial?.invoke(preview) }
                        }
                    }
                    if (state.done) break
                }
            }
            conn.disconnect()
            currentCoroutineContext().ensureActive()
            val elapsed = elapsedMs()

            // Mid-stream error payload (HTTP 200): content already streamed
            // wins; with no content this is a failure, retrying once without
            // reasoning_effort only when the error names it (PC parity).
            if (state.isRawEmpty() && state.errorMessage.isNotEmpty()) {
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
                // Streamed success records TTFT (time to first non-blank
                // cleaned preview), not total stream time; with no preview
                // token (plain-JSON fallback) this is still the total.
                // Error/empty outcomes above and below keep total elapsed.
                val successLatencyMs = firstContentTokenMs ?: elapsed
                recordLatencyAndClearNegativeCacheIfMatches(successLatencyMs, manual, isRetry, signature)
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
            recordLatencyAndSetNegativeCache(elapsedMs(), manual, isRetry, signature)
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

        fun sanitizeSuggestion(raw: String, prefix: String, suffix: String): String {
            if (raw.isEmpty()) return ""
            var out = raw
                .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace("<CURSOR>", "")
            val thinkIdx = out.indexOf("<think>", ignoreCase = true)
            if (thinkIdx >= 0) {
                val before = out.substring(0, thinkIdx)
                val after = out.substring(thinkIdx + "<think>".length)
                val matches = Regex("\n[ \t]*\n").findAll(after).toList()
                val tail = if (matches.isEmpty()) "" else after.substring(matches.last().range.last + 1)
                out = if (tail.isNotBlank()) before + tail else before
            }
            if (out.startsWith("```")) {
                val nl = out.indexOf('\n')
                if (nl >= 0) out = out.substring(nl + 1)
                if (out.endsWith("```")) out = out.dropLast(3)
            }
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
                    !prefix[startInPrefix - 1].isLetterOrDigit() ||
                    !prefix[startInPrefix].isLetterOrDigit()
                if (boundary && prefix.endsWith(out.substring(0, len))) {
                    out = out.substring(len)
                    break
                }
            }
            // Never allow em dashes or en dashes (ASD-STE100 plain style)
            out = out.replace(Regex("\\s*[\\u2014\\u2013]\\s*"), ", ")

            if (prefix.isNotEmpty() && prefix.last().isWhitespace()) {
                out = out.trimStart(' ')
            } else if (prefix.isNotEmpty() && out.isNotEmpty() && !out.first().isWhitespace()) {
                val prevCh = prefix.last()
                val firstCh = out.first()
                if (prevCh in ".,!?:;)]" && firstCh.isLetterOrDigit()) {
                    out = " $out"
                } else if (prevCh.isLetterOrDigit() && firstCh.isLetter()) {
                    val firstToken = out.takeWhile { it.isLetter() || it == '\'' }.lowercase()
                    val boundary = firstToken.length == out.length || !out[firstToken.length].isLetterOrDigit()
                    if (firstCh.isUpperCase() || (boundary && firstToken in STANDALONE_STARTERS)) {
                        out = " $out"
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
            return if (out.isBlank()) "" else out.take(240)
        }

        /**
         * Raw text safe to preview mid-stream (PC streamingPreviewRaw): hold
         * back a trailing fragment that may be a think tag split across
         * chunks, and truncate at the first unclosed <think> so reasoning
         * is never shown. Closed think blocks pass through untouched;
         * sanitizeSuggestion removes them.
         */
        fun streamingPreviewRaw(raw: String): String {
            var out = raw
            var holdback = 0
            for (tag in listOf("<think>", "</think>")) {
                val maxLen = minOf(tag.length - 1, out.length)
                for (len in maxLen downTo holdback + 1) {
                    val suffix = out.substring(out.length - len)
                    if (tag.startsWith(suffix, ignoreCase = true)) {
                        holdback = len
                        break
                    }
                }
            }
            if (holdback > 0) out = out.dropLast(holdback)

            val lower = out.lowercase()
            var searchFrom = 0
            while (true) {
                val open = lower.indexOf("<think>", searchFrom)
                if (open < 0) break
                val close = lower.indexOf("</think>", open + 7)
                if (close < 0) return out.substring(0, open)
                searchFrom = close + 8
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
                        sb.append(part.optString("text", ""))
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
