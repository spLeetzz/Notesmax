package com.omacom.omawrite.sync

import org.json.JSONObject

/**
 * One notification as read off `StatusBarNotification`, stripped down to plain
 * values so the redaction and payload rules can be unit-tested on the JVM.
 */
data class NotificationSnapshot(
    val packageName: String,
    val appName: String,
    val tag: String?,
    val id: Int,
    val title: String = "",
    val text: String = "",
    val isSensitive: Boolean = false,
    val secureFlag: Boolean = false,
    val ongoing: Boolean = false,
    val groupSummary: Boolean = false,
    val hasReply: Boolean = false,
    val tsMs: Long = 0L,
)

/**
 * Pure notification-mirroring rules (spec §4.1 `notification.posted` /
 * `notification.removed`, §5.4 redaction). Shared by [NotificationsListener]
 * and the Device-tab Notifications tile.
 */
object NotificationCodec {
    const val KEY_MAX_CHARS = 256
    const val APP_NAME_MAX_CHARS = 128
    const val APP_PACKAGE_MAX_CHARS = 128
    const val TITLE_MAX_CHARS = 256
    const val TEXT_MAX_CHARS = 2048
    const val REPLY_MAX_BYTES = 4 * 1024
    private const val TAG_MAX_CHARS = 96

    /** Lowercase substrings matched against package name and app label. */
    val BUILTIN_BLOCKED_TERMS: List<String> = listOf(
        "authenticator",
        "password",
        "passcode",
        "keepass",
        "bitwarden",
        "1password",
        "onepassword",
        "lastpass",
        "dashlane",
        "protonpass",
        "enpass",
        "authy",
        "okta",
        "totp",
        "2fa",
        "bank",
        "banking",
        "wallet",
        "paytm",
        "phonepe",
        "gpay",
        "google pay",
        "upi",
        "zelle",
        "venmo",
        "cashapp",
        "revolut",
        "paypal",
        "hdfc",
        "icici",
        "sbi",
        "keyguard",
        "credential",
    )

    data class MirrorOptions(
        val enabled: Boolean = true,
        val includePreviews: Boolean = true,
        val blockedPackages: Set<String> = emptySet(),
        val ownPackage: String = "",
    )

    sealed interface Decision {
        data class Mirror(val payload: JSONObject) : Decision
        data class Drop(val reason: String) : Decision
    }

    sealed interface DesktopCommand {
        data class Reply(val key: String, val text: String) : DesktopCommand
        data class Dismiss(val key: String) : DesktopCommand
    }

    /** Stable per-notification key: `package|tag|id`, capped for the daemon. */
    fun keyFor(packageName: String, tag: String?, id: Int): String {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return ""
        val safeTag = (tag ?: "").replace('|', '_').take(TAG_MAX_CHARS)
        return "$pkg|$safeTag|$id".take(KEY_MAX_CHARS)
    }

    fun isBlocked(packageName: String, appName: String, userBlocked: Set<String>): Boolean {
        val pkg = packageName.trim().lowercase()
        val label = appName.trim().lowercase()
        for (entry in userBlocked) {
            val blocked = entry.trim().lowercase()
            if (blocked.isNotEmpty() && (pkg == blocked || label == blocked)) return true
        }
        for (term in BUILTIN_BLOCKED_TERMS) {
            if (pkg.contains(term)) return true
            if (label.isNotEmpty() && label.contains(term)) return true
        }
        return false
    }

    /** Single-line cleanup for titles, app names and labels. */
    fun cleanLine(raw: String): String =
        raw.replace('\r', ' ')
            .replace('\n', ' ')
            .replace(Regex("\\p{Cntrl}"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

    /** Multi-line cleanup for notification bodies (keeps single newlines). */
    fun cleanBody(raw: String): String =
        raw.replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace(Regex("[\\p{Cntrl}&&[^\\n]]"), "")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()

    /**
     * Apply the redaction rules and shape the `notification.posted` payload.
     * Drops the notification for: mirroring off, our own app, sensitive or
     * secure-flag notifications, ongoing/group-summary noise, the built-in +
     * user blocklist, and notifications with no title and no text.
     */
    fun decide(snap: NotificationSnapshot, options: MirrorOptions): Decision {
        if (!options.enabled) return Decision.Drop("disabled")
        val pkg = snap.packageName.trim()
        if (pkg.isEmpty()) return Decision.Drop("invalid")
        if (options.ownPackage.isNotEmpty() && pkg == options.ownPackage) return Decision.Drop("own_app")
        if (snap.isSensitive) return Decision.Drop("sensitive")
        if (snap.secureFlag) return Decision.Drop("secure")
        if (snap.ongoing) return Decision.Drop("ongoing")
        if (snap.groupSummary) return Decision.Drop("group_summary")
        val appName = cleanLine(snap.appName).ifEmpty { pkg }.take(APP_NAME_MAX_CHARS)
        if (isBlocked(pkg, appName, options.blockedPackages)) return Decision.Drop("blocked")
        val title = cleanLine(snap.title).take(TITLE_MAX_CHARS)
        val text = cleanBody(snap.text).take(TEXT_MAX_CHARS)
        if (title.isEmpty() && text.isEmpty()) return Decision.Drop("no_text")
        val key = keyFor(pkg, snap.tag, snap.id)
        if (key.isEmpty()) return Decision.Drop("invalid")
        val payload = JSONObject().apply {
            put("key", key)
            put("appName", appName)
            put("appPackage", pkg.take(APP_PACKAGE_MAX_CHARS))
            put("title", if (options.includePreviews) title else "")
            put("text", if (options.includePreviews) text else "")
            put("tsMs", if (snap.tsMs > 0L) snap.tsMs else System.currentTimeMillis())
            put("hasReply", snap.hasReply)
            put("isSensitive", false)
        }
        return Decision.Mirror(payload)
    }

    fun removedPayload(key: String): JSONObject = JSONObject().put("key", key)

    /** Parse a desktop -> phone `notification.reply` / `notification.dismiss`. */
    fun parseCommand(type: String, data: JSONObject): DesktopCommand? {
        val key = data.optString("key", "").trim()
        if (key.isEmpty() || key.length > KEY_MAX_CHARS) return null
        return when (type) {
            "notification.reply" -> {
                val raw = data.optString("text", "").trim()
                if (raw.isEmpty()) return null
                val text = truncateUtf8(raw, REPLY_MAX_BYTES)
                if (text.isBlank()) return null
                DesktopCommand.Reply(key, text)
            }
            "notification.dismiss" -> DesktopCommand.Dismiss(key)
            else -> null
        }
    }

    /** Longest prefix of [value] whose UTF-8 encoding fits in [maxBytes]. */
    fun truncateUtf8(value: String, maxBytes: Int): String {
        if (maxBytes <= 0 || value.isEmpty()) return ""
        if (value.toByteArray(Charsets.UTF_8).size <= maxBytes) return value
        var i = 0
        var used = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            val chars = Character.charCount(cp)
            val size = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
            if (used + size > maxBytes) break
            used += size
            i += chars
        }
        return value.substring(0, i)
    }
}
