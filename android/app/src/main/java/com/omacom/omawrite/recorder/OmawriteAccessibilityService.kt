package com.omacom.omawrite.recorder

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import com.omacom.omawrite.data.OmawriteDb

/**
 * Optional on-device watcher so typed drafts and deleted text are meaningfully captured
 * even when typing with Gboard or another keyboard. Strictly local SQLite, skips passwords.
 */
class OmawriteAccessibilityService : AccessibilityService() {
    private lateinit var db: OmawriteDb
    private lateinit var recorder: MeaningfulTextRecorder
    private var currentScreenTitle: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        db = OmawriteDb.get(this)
        recorder = MeaningfulTextRecorder(
            sink = object : VaultSink {
                override fun onUpsertDraft(
                    sessionKey: String,
                    appPackage: String,
                    appLabel: String,
                    screenTitle: String,
                    text: String,
                    timestampMs: Long,
                ) {
                    db.upsertSessionDraft(sessionKey, appPackage, appLabel, screenTitle, text, timestampMs)
                }

                override fun onDeletedSnapshot(
                    sessionKey: String,
                    appPackage: String,
                    appLabel: String,
                    screenTitle: String,
                    text: String,
                    timestampMs: Long,
                ) {
                    db.insertDeletedSnapshot(sessionKey, appPackage, appLabel, screenTitle, text, timestampMs)
                }
            }
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !::recorder.isInitialized) return
        val pkg = event.packageName?.toString().orEmpty()
        if (pkg.isBlank() || pkg == packageName) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val title = event.text?.firstOrNull()?.toString()?.trim().orEmpty()
                if (title.isNotBlank()) currentScreenTitle = title.take(64)
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                val isPwd = event.isPassword || (event.source?.isPassword == true)
                if (isPwd) return
                val text = event.text?.joinToString("") ?: return
                val label = resolveAppLabel(pkg)
                val screen = currentScreenTitle.ifBlank { label }
                recorder.onFieldTextObserved(
                    newAppPackage = pkg,
                    newAppLabel = label,
                    newScreenTitle = screen,
                    currentText = text,
                    nowMs = System.currentTimeMillis(),
                    isPassword = false,
                )
            }
        }
    }

    override fun onInterrupt() {
        if (::recorder.isInitialized) {
            recorder.flush(System.currentTimeMillis())
        }
    }

    private fun resolveAppLabel(pkg: String): String = runCatching {
        val info = packageManager.getApplicationInfo(pkg, 0)
        packageManager.getApplicationLabel(info).toString()
    }.getOrDefault(pkg.substringAfterLast('.'))
}
