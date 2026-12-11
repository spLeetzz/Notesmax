package com.omacom.omawrite.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

class AiClient(private val prefs: PrefsStore) {
    // 0 = minimal, 1 = low, 2 = omit reasoning_effort
    private val reasoningFallback = ConcurrentHashMap<String, Int>()

    suspend fun fetchModels(baseUrl: String, apiKey: String): Result<List<String>> =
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
                    setRequestProperty("User-Agent", "omawrite-android/ai")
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
                for (i in 0 until arr.length()) {
                    val item = arr.opt(i)
                    val id = when (item) {
                        is String -> item.trim()
                        is JSONObject -> item.optString("id").ifBlank { item.optString("name") }.trim()
                        else -> ""
                    }
                    if (id.isNotBlank()) seen += id
                }
                seen.sortedBy { it.lowercase() }
            }
        }

    suspend fun suggest(prefix: String, suffix: String = ""): String = withContext(Dispatchers.IO) {
        if (!prefs.isAiConfigured) return@withContext ""
        if (prefix.count { !it.isWhitespace() } < 3) return@withContext ""
        requestSuggestion(prefix.takeLast(1800), suffix.take(320), allowRetry = true)
    }

    private fun requestSuggestion(prefix: String, suffix: String, allowRetry: Boolean): String {
        val base = prefs.aiBaseUrl.trim().trimEnd('/')
        val model = prefs.aiModel.trim()
        val key = prefs.aiApiKey.trim()
        val cacheKey = "$base|$model"
        val level = reasoningFallback[cacheKey] ?: 0

        val messages = JSONArray().apply {
            put(JSONObject().apply {
                put("role", "system")
                put(
                    "content",
                    "You are a fast inline autocomplete engine in a writing editor.\n" +
                        "Output ONLY the exact continuation text to insert directly at <CURSOR> — no quotes, no markdown fences, no commentary, never repeat text before or after <CURSOR>.\n" +
                        "Normally suggest the next 1 to 4 natural words. Only when the continuation is very clear or idiomatic, finish the current sentence.\n" +
                        "Match spacing (include a leading space only when needed). Stay on one line."
                )
            })
            put(JSONObject().apply {
                put("role", "user")
                put("content", "Complete from <CURSOR>:\n\n$prefix<CURSOR>$suffix")
            })
        }

        val payload = JSONObject().apply {
            put("model", model)
            put("messages", messages)
            put("max_tokens", 1024)
            put("stream", false)
            if (level == 0) put("reasoning_effort", "minimal")
            else if (level == 1) put("reasoning_effort", "low")
        }

        return try {
            val conn = (URL("$base/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8_000
                readTimeout = 14_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "omawrite-android/ai")
                if (key.isNotBlank()) setRequestProperty("Authorization", "Bearer $key")
            }
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { r -> r.readText() } } ?: ""
            conn.disconnect()

            if (code == 400 && allowRetry && level < 2) {
                val lower = body.lowercase()
                if (lower.contains("reasoning") || lower.contains("unsupported") || lower.contains("unknown") || lower.contains("unexpected")) {
                    val next = if (level == 0 && lower.contains("minimal") && lower.contains("low")) 1 else 2
                    reasoningFallback[cacheKey] = next
                    return requestSuggestion(prefix, suffix, allowRetry = false)
                }
            }
            if (code !in 200..299) return ""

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
            sanitizeSuggestion(raw, prefix, suffix)
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractError(body: String, fallback: String): String = runCatching {
        val root = JSONObject(body)
        root.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
            ?: root.optString("message").takeIf { it.isNotBlank() }
            ?: fallback
    }.getOrDefault(fallback)

    companion object {
        fun sanitizeSuggestion(raw: String, prefix: String, suffix: String): String {
            if (raw.isEmpty()) return ""
            var out = raw
                .replace(Regex("<think>[\\s\\S]*?</think>", RegexOption.IGNORE_CASE), "")
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace("<CURSOR>", "")
            if (out.startsWith("```")) {
                val nl = out.indexOf('\n')
                if (nl >= 0) out = out.substring(nl + 1)
                if (out.endsWith("```")) out = out.dropLast(3)
            }
            if (prefix.endsWith('\n')) {
                out = out.trimStart('\n')
            }
            if (out.startsWith('\n')) return ""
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
            if (prefix.isNotEmpty() && prefix.last().isWhitespace()) {
                out = out.trimStart(' ')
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
    }
}
