package com.omacom.omawrite.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import org.json.JSONArray
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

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
        get() = readSecret("device_token")
        set(value) = writeSecret("device_token", value)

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
        get() = readSecret("ai_api_key")
        set(value) = writeSecret("ai_api_key", value)

    var aiModel: String
        get() = prefs.getString("ai_model", "") ?: ""
        set(value) = prefs.edit().putString("ai_model", value.trim()).apply()

    var aiContextTokens: Int
        get() = prefs.getInt("ai_context_tokens", 400).coerceIn(50, 4000)
        set(value) = prefs.edit().putInt("ai_context_tokens", value.coerceIn(50, 4000)).apply()

    var lastModelsFetchMs: Long
        get() = prefs.getLong("ai_last_models_fetch_ms", 0L)
        set(value) = prefs.edit().putLong("ai_last_models_fetch_ms", value).apply()

    /** Last successful `/models` list, persisted so the picker works offline and across restarts. */
    var cachedModels: List<String>
        get() {
            val raw = prefs.getString("ai_models_cache", "[]") ?: "[]"
            return runCatching {
                val arr = JSONArray(raw)
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            }.getOrDefault(emptyList())
        }
        set(value) {
            val arr = JSONArray()
            value.map { it.trim() }.filter { it.isNotBlank() }.distinct().forEach { arr.put(it) }
            prefs.edit().putString("ai_models_cache", arr.toString()).apply()
        }

    /** Base URL the cached `/models` list came from (the cache is per-provider). */
    var modelsCacheBaseUrl: String
        get() = prefs.getString("ai_models_cache_base_url", "") ?: ""
        set(value) = prefs.edit().putString("ai_models_cache_base_url", value.trim().trimEnd('/')).apply()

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

    /**
     * Durable mirror of BackgroundSyncService's in-memory pending-clip-push
     * flag, so a local copy awaiting push survives process death and is
     * retried when the service next starts. Set true when a push becomes
     * pending, false when it is pushed / already synced / skipped.
     */
    var pendingClipPush: Boolean
        get() = prefs.getBoolean("pending_clip_push", false)
        set(value) = prefs.edit().putBoolean("pending_clip_push", value).apply()

    var themeId: String
        get() = prefs.getString("appearance_theme_id", "swirl-buck") ?: "swirl-buck"
        set(value) = prefs.edit().putString("appearance_theme_id", value.trim()).apply()

    var themeWallpaper: Boolean
        get() = prefs.getBoolean("appearance_theme_wallpaper", true)
        set(value) = prefs.edit().putBoolean("appearance_theme_wallpaper", value).apply()

    /** Consecutive Android 15 dataSync FGS quota timeouts (drives restart backoff). */
    var dataSyncTimeoutCount: Int
        get() = prefs.getInt("data_sync_timeout_count", 0).coerceAtLeast(0)
        set(value) = prefs.edit().putInt("data_sync_timeout_count", value.coerceAtLeast(0)).apply()

    /** Earliest wall-clock ms at which a Worker may try to restart the dataSync FGS. */
    var dataSyncNextRestartAtMs: Long
        get() = prefs.getLong("data_sync_next_restart_at_ms", 0L)
        set(value) = prefs.edit().putLong("data_sync_next_restart_at_ms", value).apply()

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
            .remove("ai_api_key")
            .remove("pending_clip_push")
            .apply()
    }

    private fun readSecret(prefsKey: String): String {
        val raw = prefs.getString(prefsKey, "") ?: ""
        if (raw.isBlank()) return ""
        if (isEncryptedFormat(raw)) {
            return decryptSecret(prefsKey, raw) ?: ""
        }
        // Legacy plaintext: read-through upgrade. Return the raw value either
        // way so pairing survives an upgrade-encryption failure; the next read
        // retries. A failed upgrade is logged by encryptSecret.
        val upgraded = encryptSecret(prefsKey, raw)
        if (upgraded != null) {
            prefs.edit().putString(prefsKey, upgraded).apply()
        }
        return raw
    }

    private fun writeSecret(prefsKey: String, value: String) {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            prefs.edit().remove(prefsKey).apply()
            return
        }
        val encrypted = encryptSecret(prefsKey, trimmed)
        if (encrypted != null) {
            prefs.edit().putString(prefsKey, encrypted).apply()
        } else {
            // Fail closed: never fall back to plaintext. encryptSecret logged.
            prefs.edit().remove(prefsKey).apply()
        }
    }

    companion object {
        private const val TAG = "PrefsStore"
        private const val KEY_ALIAS = "omawrite_secret_v1"
        private const val FORMAT_PREFIX = "v1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val GCM_IV_BYTES = 12
        private val KEY_LOCK = Any()

        private fun isEncryptedFormat(stored: String): Boolean =
            stored.startsWith(FORMAT_PREFIX)

        private fun fetchKey(): SecretKey? {
            val keyStore = KeyStore.getInstance("AndroidKeyStore")
            keyStore.load(null)
            val entry = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
            return entry?.secretKey
        }

        private fun getOrCreateKey(): SecretKey? {
            synchronized(KEY_LOCK) {
                // Absent entry (null, no throw) is the only safe signal to
                // generate. A throwing fetch may mean a valid key exists but
                // failed to load; generating then could overwrite it.
                val existing = try {
                    fetchKey()
                } catch (fetchError: Exception) {
                    try {
                        fetchKey()
                    } catch (retryError: Exception) {
                        Log.w(TAG, "key fetch failed: ${retryError.javaClass.simpleName}")
                        return null
                    }
                }
                if (existing != null) return existing
                return try {
                    val generator = KeyGenerator.getInstance(
                        KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
                    )
                    val spec = KeyGenParameterSpec.Builder(
                        KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                    )
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .setRandomizedEncryptionRequired(true)
                        .build()
                    generator.init(spec)
                    (generator.generateKey() as? SecretKey) ?: fetchKey()
                } catch (generateError: Exception) {
                    // Generation race or transient failure: re-fetch once.
                    try {
                        fetchKey()
                    } catch (refetchError: Exception) {
                        null
                    }
                }
            }
        }

        private fun encryptSecret(label: String, plaintext: String): String? {
            try {
                val key = getOrCreateKey()
                if (key == null) {
                    Log.w(TAG, "encrypt failed for $label: key unavailable")
                    return null
                }
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, key)
                cipher.updateAAD(label.toByteArray(Charsets.UTF_8))
                val iv = cipher.iv
                // Decrypt hardcodes a GCM_IV_BYTES split, so any other IV
                // length would store a value it cannot decrypt.
                if (iv == null || iv.size != GCM_IV_BYTES) {
                    Log.w(TAG, "encrypt failed for $label: invalid IV")
                    return null
                }
                val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
                val payload = ByteArray(iv.size + ciphertext.size)
                iv.copyInto(payload)
                ciphertext.copyInto(payload, iv.size)
                return FORMAT_PREFIX + Base64.getEncoder().encodeToString(payload)
            } catch (e: Exception) {
                Log.w(TAG, "encrypt failed for $label: ${e.javaClass.simpleName}")
                return null
            }
        }

        private fun decryptSecret(label: String, stored: String): String? {
            try {
                if (!isEncryptedFormat(stored)) return null
                val key = getOrCreateKey()
                if (key == null) {
                    Log.w(TAG, "decrypt failed for $label: key unavailable")
                    return null
                }
                val payload = Base64.getDecoder().decode(
                    stored.substring(FORMAT_PREFIX.length)
                )
                if (payload.size <= GCM_IV_BYTES) {
                    Log.w(TAG, "decrypt failed for $label: malformed payload")
                    return null
                }
                val iv = payload.copyOfRange(0, GCM_IV_BYTES)
                val ciphertext = payload.copyOfRange(GCM_IV_BYTES, payload.size)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(label.toByteArray(Charsets.UTF_8))
                return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
            } catch (e: Exception) {
                Log.w(TAG, "decrypt failed for $label: ${e.javaClass.simpleName}")
                return null
            }
        }
    }
}
