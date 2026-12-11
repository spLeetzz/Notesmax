package com.omacom.omawrite.data

import android.content.Context
import org.json.JSONArray

class PrefsStore(context: Context) {
    private val prefs = context.getSharedPreferences("omawrite_prefs", Context.MODE_PRIVATE)

    var serverUrls: List<String>
        get() {
            val raw = prefs.getString("sync_urls", "[]") ?: "[]"
            return runCatching {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }.getOrDefault(emptyList())
        }
        set(value) {
            val arr = JSONArray()
            value.map { it.trim().trimEnd('/') }.filter { it.isNotBlank() }.distinct().forEach { arr.put(it) }
            prefs.edit().putString("sync_urls", arr.toString()).apply()
        }

    var deviceToken: String
        get() = prefs.getString("device_token", "") ?: ""
        set(value) = prefs.edit().putString("device_token", value.trim()).apply()

    var deviceId: String
        get() = prefs.getString("device_id", "") ?: ""
        set(value) = prefs.edit().putString("device_id", value.trim()).apply()

    var desktopHost: String
        get() = prefs.getString("desktop_host", "") ?: ""
        set(value) = prefs.edit().putString("desktop_host", value.trim()).apply()

    var lastSyncMs: Long
        get() = prefs.getLong("last_sync_ms", 0L)
        set(value) = prefs.edit().putLong("last_sync_ms", value).apply()

    var aiEnabled: Boolean
        get() = prefs.getBoolean("ai_enabled", true)
        set(value) = prefs.edit().putBoolean("ai_enabled", value).apply()

    var aiBaseUrl: String
        get() = prefs.getString("ai_base_url", "https://api.openai.com/v1") ?: "https://api.openai.com/v1"
        set(value) = prefs.edit().putString("ai_base_url", value.trim().trimEnd('/')).apply()

    var aiApiKey: String
        get() = prefs.getString("ai_api_key", "") ?: ""
        set(value) = prefs.edit().putString("ai_api_key", value.trim()).apply()

    var aiModel: String
        get() = prefs.getString("ai_model", "") ?: ""
        set(value) = prefs.edit().putString("ai_model", value.trim()).apply()

    val isPaired: Boolean
        get() = deviceToken.isNotBlank() && serverUrls.isNotEmpty()

    val isAiConfigured: Boolean
        get() = aiEnabled && aiBaseUrl.isNotBlank() && aiModel.isNotBlank() &&
            (aiApiKey.isNotBlank() || aiBaseUrl.contains("localhost") || aiBaseUrl.contains("127.0.0.1"))

    fun clearPairing() {
        prefs.edit()
            .remove("sync_urls")
            .remove("device_token")
            .remove("device_id")
            .remove("desktop_host")
            .remove("last_sync_ms")
            .apply()
    }
}
