package com.omacom.omawrite.sync

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

data class MirroredApp(val packageName: String, val appName: String)

data class NotificationMirrorState(
    val listenerConnected: Boolean = false,
    val activeCount: Int = 0,
    val mirroredTotal: Int = 0,
    val recentApps: List<MirroredApp> = emptyList(),
)

/**
 * Shared state + preferences for notification mirroring (toggles, blocklist
 * and the live listener status the Device-tab tile renders).
 */
object NotificationMirror {
    private const val PREFS_NAME = "notesmex_notifications"
    private const val KEY_ENABLED = "mirror_enabled"
    private const val KEY_PREVIEWS = "include_previews"
    private const val KEY_BLOCKED = "blocked_packages"
    private const val MAX_RECENT_APPS = 5

    private val _state = MutableStateFlow(NotificationMirrorState())
    val state: StateFlow<NotificationMirrorState> = _state

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun includePreviews(context: Context): Boolean = prefs(context).getBoolean(KEY_PREVIEWS, true)

    fun setIncludePreviews(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_PREVIEWS, enabled).apply()
    }

    fun blockedPackages(context: Context): Set<String> =
        prefs(context).getStringSet(KEY_BLOCKED, emptySet())
            ?.filter { it.isNotBlank() }
            ?.toSet()
            ?: emptySet()

    fun addBlockedPackage(context: Context, packageName: String) {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return
        val next = blockedPackages(context) + pkg
        prefs(context).edit().putStringSet(KEY_BLOCKED, next).apply()
        _state.update { s -> s.copy(recentApps = s.recentApps.filter { it.packageName != pkg }) }
    }

    fun options(context: Context): NotificationCodec.MirrorOptions = NotificationCodec.MirrorOptions(
        enabled = isEnabled(context),
        includePreviews = includePreviews(context),
        blockedPackages = blockedPackages(context),
        ownPackage = context.packageName,
    )

    fun setListenerConnected(connected: Boolean) {
        _state.update { it.copy(listenerConnected = connected) }
    }

    fun setActiveCount(count: Int) {
        _state.update { it.copy(activeCount = count.coerceAtLeast(0)) }
    }

    fun recordMirrored(packageName: String, appName: String) {
        val entry = MirroredApp(packageName, appName.ifBlank { packageName })
        _state.update { s ->
            val others = s.recentApps.filter { it.packageName != entry.packageName }
            s.copy(
                mirroredTotal = s.mirroredTotal + 1,
                recentApps = (listOf(entry) + others).take(MAX_RECENT_APPS),
            )
        }
    }
}
