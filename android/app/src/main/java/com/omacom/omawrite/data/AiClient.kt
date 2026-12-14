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

    suspend fun suggest(prefix: String, suffix: String = ""): String = withContext(Dispatchers.IO) {
        if (!prefs.isAiConfigured) return@withContext ""
        if (prefix.count { !it.isWhitespace() } < 2) return@withContext ""
        val totalChars = prefs.aiContextTokens.coerceIn(50, 4000) * 4
        val maxPrefix = maxOf(120, (totalChars * 85) / 100)
        val maxSuffix = maxOf(40, totalChars - maxPrefix)
        requestSuggestion(prefix.takeLast(maxPrefix), suffix.take(maxSuffix), allowRetry = true)
    }

    private suspend fun requestSuggestion(
        prefix: String,
        suffix: String,
        allowRetry: Boolean,
        omitReasoningEffort: Boolean = false,
    ): String {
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
                put("content", "Complete at <CURSOR>:\n$prefix<CURSOR>$suffix")
            })
        }

        val payload = JSONObject().apply {
            put("model", model)
            put("messages", messages)
            put("stream", false)
            val effort = if (omitReasoningEffort) {
                ""
            } else {
                resolveReasoningEffort(prefs.aiReasoningMode, prefs.getModelReasoningEffort(model))
            }
            if (effort.isNotBlank()) put("reasoning_effort", effort)
        }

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
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } } ?: ""
            conn.disconnect()

            if (code !in 200..299) return ""
            currentCoroutineContext().ensureActive()

            val root = JSONObject(body)
            val choices = root.optJSONArray("choices") ?: return ""
            if (choices.length() == 0) return ""
            val first = choices.getJSONObject(0)
            val msg = first.optJSONObject("message")
            val raw = when {
                msg != null && !msg.isNull("content") -> msg.optString("content", "")
                !first.isNull("text") -> first.optString("text", "")
                else -> ""
            }
            val cleaned = sanitizeSuggestion(raw, prefix, suffix)
            if (cleaned.isEmpty() && allowRetry) {
                return requestSuggestion(prefix, suffix, allowRetry = false, omitReasoningEffort = true)
            }
            cleaned
        } catch (e: CancellationException) {
            connRef.get()?.disconnect()
            throw e
        } catch (_: Exception) {
            connRef.get()?.disconnect()
            currentCoroutineContext().ensureActive()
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
        private val REASONING_ORDER = listOf("none", "minimal", "low", "medium", "high", "xhigh")
        private val NON_CHAT_TOKENS = listOf(
            "embedding", "tts", "whisper", "moderation", "image", "dall-e",
            "stable-diffusion", "realtime", "audio", "translate",
        )

        fun isNonChatModelId(id: String): Boolean {
            val lower = id.lowercase()
            return NON_CHAT_TOKENS.any { lower.contains(it) }
        }

        fun resolveReasoningEffort(mode: String, discovered: String): String =
            when (mode.trim().lowercase()) {
                "none" -> ""
                "minimal", "low", "medium", "high" -> mode.trim().lowercase()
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
