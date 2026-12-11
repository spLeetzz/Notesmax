package com.omacom.omawrite.recorder

/**
 * On-device typed-text recorder (record-everything mode).
 *
 * Every distinct text state typed in any app is kept:
 * - Each typing burst (text that keeps changing) becomes its own immutable
 *   snapshot entry once the user pauses, switches fields/apps, or opens
 *   Notesmax — snapshots are never overwritten by later typing.
 * - Deletions are coalesced while they happen (consecutive backspaces) and
 *   then stored as their own recoverable entry, however short.
 * - Clearing a field stores the cleared text as a deleted entry immediately.
 *
 * Password fields are always skipped. State is tracked per field from the
 * (app, screen) context; switching context flushes the previous field.
 */
interface VaultSink {
    fun onTextSnapshot(
        sessionKey: String,
        appPackage: String,
        appLabel: String,
        screenTitle: String,
        text: String,
        timestampMs: Long,
    )

    fun onDeletedSnapshot(
        sessionKey: String,
        appPackage: String,
        appLabel: String,
        screenTitle: String,
        deletedText: String,
        timestampMs: Long,
    )
}

class MeaningfulTextRecorder(
    private val sink: VaultSink,
    private val burstPauseMs: Long = 1200L,
    private val sessionGapMs: Long = 3 * 60 * 1000L,
    private val onRecoverableDelete: ((String) -> Unit)? = null,
) {
    private var appPackage: String = ""
    private var appLabel: String = ""
    private var screenTitle: String = ""
    private var snapshotCounter: Long = 0L

    private var lastText: String = ""
    private var pendingText: String? = null
    private var pendingSinceMs: Long = 0L
    private var lastEmittedText: String? = null
    private var lastActivityMs: Long = 0L

    // Coalesces consecutive backspaces/word deletes in reading order.
    private val deletedBuffer = StringBuilder()
    private var deletedLastMs: Long = 0L

    @Synchronized
    fun onContextChanged(
        newAppPackage: String,
        newAppLabel: String,
        newScreenTitle: String,
        nowMs: Long,
        isPassword: Boolean = false,
    ) {
        if (isPassword) {
            flush(nowMs)
            resetFieldState()
            return
        }
        val contextSwitched = newAppPackage != appPackage || newScreenTitle != screenTitle
        if (contextSwitched) {
            flush(nowMs)
            appPackage = newAppPackage
            appLabel = newAppLabel.ifBlank { newAppPackage.substringAfterLast('.') }
            screenTitle = newScreenTitle
            resetFieldState()
        }
        lastActivityMs = nowMs
    }

    @Synchronized
    fun onFieldTextObserved(
        newAppPackage: String,
        newAppLabel: String,
        newScreenTitle: String,
        currentText: String,
        nowMs: Long,
        isPassword: Boolean = false,
    ) {
        if (isPassword) {
            flush(nowMs)
            resetFieldState()
            return
        }
        if (newAppPackage != appPackage || newScreenTitle != screenTitle) {
            onContextChanged(newAppPackage, newAppLabel, newScreenTitle, nowMs)
        } else if (lastActivityMs > 0L && nowMs - lastActivityMs > sessionGapMs) {
            flush(nowMs)
        }

        val prev = lastText
        if (currentText == prev) {
            lastActivityMs = nowMs
            return
        }

        if (prev.length > currentText.length) {
            val lost = extractRemovedSpan(prev, currentText)
            if (currentText.isBlank() && prev.trim().isNotEmpty()) {
                // Entire field cleared (or message sent): keep the whole text.
                flushDeleted(nowMs)
                emitDeleted(prev.trim(), nowMs)
                pendingText = null
            } else {
                if (lost.isNotEmpty()) {
                    // Backspace deletes backward, so prepend to reconstruct order.
                    deletedBuffer.insert(0, lost)
                    deletedLastMs = nowMs
                }
                pendingText = currentText.takeIf { it.trim().isNotEmpty() }
                pendingSinceMs = nowMs
            }
        } else {
            // Text grew or was replaced: any pending deletion happened first.
            flushDeleted(nowMs)
            pendingText = currentText.takeIf { it.trim().isNotEmpty() }
            pendingSinceMs = nowMs
        }
        lastText = currentText
        lastActivityMs = nowMs
    }

    /** Called when the user commits text from a keyboard (kept for tests/IME use). */
    @Synchronized
    fun onKeyboardCommitted(fullFieldText: String, nowMs: Long) {
        if (appPackage.isEmpty()) return
        flushDeleted(nowMs)
        pendingText = fullFieldText.takeIf { it.trim().isNotEmpty() }
        pendingSinceMs = nowMs
        lastText = fullFieldText
        lastActivityMs = nowMs
    }

    /** Called when a keyboard reports a deletion chunk (kept for tests/IME use). */
    @Synchronized
    fun onKeyboardDeleted(deletedChunk: String, remainingText: String, nowMs: Long) {
        if (appPackage.isEmpty() || deletedChunk.isEmpty()) return
        deletedBuffer.insert(0, deletedChunk)
        deletedLastMs = nowMs
        pendingText = remainingText.takeIf { it.trim().isNotEmpty() }
        pendingSinceMs = nowMs
        lastText = remainingText
        lastActivityMs = nowMs
    }

    /** Emit pending items whose pause has elapsed. */
    @Synchronized
    fun tick(nowMs: Long) {
        if (pendingText != null && nowMs - pendingSinceMs >= burstPauseMs) {
            flushPending(nowMs)
        }
        if (deletedBuffer.isNotEmpty() && nowMs - deletedLastMs >= burstPauseMs) {
            flushDeleted(nowMs)
        }
    }

    /** Emit everything pending right now (field/app switch, opening the vault). */
    @Synchronized
    fun flush(nowMs: Long) {
        flushPending(nowMs)
        flushDeleted(nowMs)
    }

    private fun flushPending(nowMs: Long) {
        val text = pendingText?.trim().orEmpty()
        pendingText = null
        if (text.isEmpty() || text == lastEmittedText) return
        sink.onTextSnapshot(freshKey(nowMs), appPackage, appLabel, screenTitle, text, nowMs)
        lastEmittedText = text
    }

    private fun flushDeleted(nowMs: Long) {
        val text = deletedBuffer.toString().trim()
        deletedBuffer.setLength(0)
        if (text.isNotEmpty()) emitDeleted(text, nowMs)
    }

    private fun emitDeleted(text: String, nowMs: Long) {
        sink.onDeletedSnapshot(freshKey(nowMs), appPackage, appLabel, screenTitle, text, nowMs)
        onRecoverableDelete?.invoke(text)
    }

    private fun freshKey(nowMs: Long): String {
        snapshotCounter++
        return "$appPackage|$screenTitle|$nowMs|$snapshotCounter"
    }

    private fun resetFieldState() {
        lastText = ""
        pendingText = null
        lastEmittedText = null
        deletedBuffer.setLength(0)
    }

    companion object {
        fun extractRemovedSpan(before: String, after: String): String {
            if (before.isEmpty() || before == after) return ""
            var prefixLen = 0
            val minLen = minOf(before.length, after.length)
            while (prefixLen < minLen && before[prefixLen] == after[prefixLen]) {
                prefixLen++
            }
            var suffixLen = 0
            while (
                suffixLen < (minLen - prefixLen) &&
                before[before.length - 1 - suffixLen] == after[after.length - 1 - suffixLen]
            ) {
                suffixLen++
            }
            val end = before.length - suffixLen
            return if (end > prefixLen) before.substring(prefixLen, end) else ""
        }
    }
}
