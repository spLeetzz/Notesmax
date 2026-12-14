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

    /** Raw body of the last 200 GET /api/vault response, verbatim. */
    var vaultManifestJson: String
        get() = prefs.getString("vault_manifest_json", "") ?: ""
        set(value) = prefs.edit().putString("vault_manifest_json", value).apply()

    /** ETag returned with that vault response; sent back as If-None-Match. */
    var vaultEtag: String
        get() = prefs.getString("vault_etag", "") ?: ""
        set(value) = prefs.edit().putString("vault_etag", value.trim()).apply()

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

    var aiContextTokens: Int
        get() = prefs.getInt("ai_context_tokens", 400).coerceIn(50, 4000)
        set(value) = prefs.edit().putInt("ai_context_tokens", value.coerceIn(50, 4000)).apply()

    var lastModelsFetchMs: Long
        get() = prefs.getLong("ai_last_models_fetch_ms", 0L)
        set(value) = prefs.edit().putLong("ai_last_models_fetch_ms", value).apply()

    var aiReasoningMode: String
        get() {
            val raw = (prefs.getString("ai_reasoning_mode", "auto") ?: "auto").trim().lowercase()
            return when (raw) {
                "none", "minimal", "low", "medium", "high", "xhigh" -> raw
                else -> "auto"
            }
        }
        set(value) {
            val normalized = when (value.trim().lowercase()) {
                "none", "minimal", "low", "medium", "high", "xhigh" -> value.trim().lowercase()
                else -> "auto"
            }
            prefs.edit().putString("ai_reasoning_mode", normalized).apply()
        }

    fun getModelReasoningEffort(modelId: String): String {
        val raw = prefs.getString("ai_model_reasoning_map", "{}") ?: "{}"
        return runCatching {
            org.json.JSONObject(raw).optString(modelId.trim(), "")
        }.getOrDefault("")
    }

    fun saveModelReasoningEfforts(map: Map<String, String>) {
        val obj = org.json.JSONObject()
        map.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) obj.put(k, v) }
        prefs.edit().putString("ai_model_reasoning_map", obj.toString()).apply()
    }

    var floatingPillEnabled: Boolean
        get() = prefs.getBoolean("floating_pill_enabled", true)
        set(value) = prefs.edit().putBoolean("floating_pill_enabled", value).apply()

    /**
     * Exact package names excluded from the typed-text vault and pill, on
     * top of the service's built-in substring defaults. Stored as a string
     * set under "vault_excluded_packages"; values are normalised to trimmed
     * lowercase on read/write. Lead UI wiring reads/writes this property.
     */
    var vaultExcludedPackages: Set<String>
        get() = prefs.getStringSet("vault_excluded_packages", emptySet<String>())
            ?.map { it.trim().lowercase() }
            ?.filter { it.isNotBlank() }
            ?.toSet()
            ?: emptySet<String>()
        set(value) {
            val normalized = value.map { it.trim().lowercase() }.filter { it.isNotBlank() }.toSet()
            prefs.edit().putStringSet("vault_excluded_packages", normalized).apply()
        }

    var clipboardSyncEnabled: Boolean
        get() = prefs.getBoolean("clipboard_sync_enabled", true)
        set(value) = prefs.edit().putBoolean("clipboard_sync_enabled", value).apply()

    var pillYOffsetPx: Int
        get() = prefs.getInt("pill_y_offset_px", -1)
        set(value) = prefs.edit().putInt("pill_y_offset_px", value).apply()

    var lastClipboardSha: String
        get() = prefs.getString("last_clipboard_sha", "") ?: ""
        set(value) = prefs.edit().putString("last_clipboard_sha", value).apply()

    var themeId: String
        get() = prefs.getString("appearance_theme_id", "swirl-buck") ?: "swirl-buck"
        set(value) = prefs.edit().putString("appearance_theme_id", value.trim()).apply()

    var themeWallpaper: Boolean
        get() = prefs.getBoolean("appearance_theme_wallpaper", true)
        set(value) = prefs.edit().putBoolean("appearance_theme_wallpaper", value).apply()

    val isPaired: Boolean
        get() = deviceToken.isNotBlank() && serverUrls.isNotEmpty()

    /** Provider is fully set up, regardless of the on/off switch. */
    val isAiConfigurable: Boolean
        get() = aiBaseUrl.isNotBlank() && aiModel.isNotBlank() &&
            (aiApiKey.isNotBlank() || aiBaseUrl.contains("localhost") || aiBaseUrl.contains("127.0.0.1"))

    val isAiConfigured: Boolean
        get() = aiEnabled && isAiConfigurable

    fun clearPairing() {
        prefs.edit()
            .remove("sync_urls")
            .remove("device_token")
            .remove("device_id")
            .remove("desktop_host")
            .remove("last_sync_ms")
            .remove("vault_manifest_json")
            .remove("vault_etag")
            .apply()
    }
}
