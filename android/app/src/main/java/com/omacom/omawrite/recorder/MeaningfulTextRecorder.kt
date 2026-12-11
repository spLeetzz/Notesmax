package com.omacom.omawrite.recorder

/**
 * Meaningful on-device text recorder.
 *
 * Groups typing into clean sessions by (app, screen/field, time window) instead of raw
 * per-keystroke spam, and detects meaningful deletions (coalesced backspaces, word deletes,
 * select-all clears, or bulk edits) so deleted thoughts can always be restored in 1 tap.
 */
interface VaultSink {
    fun onUpsertDraft(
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
    private val sessionGapMs: Long = 3 * 60 * 1000L,
    private val minDraftChars: Int = 4,
    private val minDeletedChars: Int = 5,
    private val onRecoverableDelete: ((String) -> Unit)? = null,
) {
    private var appPackage: String = ""
    private var appLabel: String = ""
    private var screenTitle: String = ""
    private var sessionCounter: Long = 0L
    private var sessionKey: String = ""
    private var lastActivityMs: Long = 0L

    private var lastText: String = ""
    private var peakText: String = ""
    // Coalesces consecutive backspaces/word deletes in reading order.
    private val backspaceDeleted = StringBuilder()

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
            resetState()
            return
        }
        val contextSwitched = newAppPackage != appPackage || newScreenTitle != screenTitle
        val timedOut = lastActivityMs > 0L && (nowMs - lastActivityMs) > sessionGapMs
        if (contextSwitched || timedOut || sessionKey.isEmpty()) {
            flush(nowMs)
            appPackage = newAppPackage
            appLabel = newAppLabel.ifBlank { newAppPackage.substringAfterLast('.') }
            screenTitle = newScreenTitle
            sessionCounter++
            sessionKey = "$appPackage|$screenTitle|$sessionCounter"
            lastText = ""
            peakText = ""
            backspaceDeleted.setLength(0)
        }
        lastActivityMs = nowMs
    }

    /**
     * Called by Omawrite Keyboard when the user deletes text (single backspace, word swipe-delete,
     * or deleting a highlighted selection).
     */
    @Synchronized
    fun onKeyboardDeleted(deletedChunk: String, remainingText: String, nowMs: Long) {
        if (sessionKey.isEmpty() || deletedChunk.isEmpty()) return
        ensureSessionFresh(nowMs)
        // Backspace deletes backward, so prepend to reconstruct forward reading order.
        backspaceDeleted.insert(0, deletedChunk)
        lastText = remainingText
        lastActivityMs = nowMs
    }

    /**
     * Called when the user commits text from the keyboard (typing, paste, AI insert).
     */
    @Synchronized
    fun onKeyboardCommitted(fullFieldText: String, nowMs: Long) {
        if (sessionKey.isEmpty()) return
        ensureSessionFresh(nowMs)
        flushDeletedBuffer(nowMs)
        updateDraftState(fullFieldText, nowMs)
    }

    /**
     * Called by AccessibilityService (or keyboard full-text sync) whenever a text field changes.
     */
    @Synchronized
    fun onFieldTextObserved(
        newAppPackage: String,
        newAppLabel: String,
        newScreenTitle: String,
        currentText: String,
        nowMs: Long,
        isPassword: Boolean = false,
    ) {
        if (isPassword) return
        onContextChanged(newAppPackage, newAppLabel, newScreenTitle, nowMs, isPassword = false)

        val prev = lastText
        if (currentText == prev) return

        // Detect meaningful shrinkage (e.g. select-all & delete, clear field, or big backspace drop)
        if (prev.length > currentText.length) {
            val lost = extractRemovedSpan(prev, currentText)
            val delta = prev.length - currentText.length
            if (currentText.isBlank() && prev.trim().length >= minDeletedChars) {
                // Entire field cleared!
                flushDeletedBuffer(nowMs)
                emitDeleted(prev.trim(), nowMs)
            } else if (delta >= 8 && lost.trim().length >= minDeletedChars) {
                // Large bulk deletion (selection delete / cut / swipe-delete)
                flushDeletedBuffer(nowMs)
                emitDeleted(lost.trim(), nowMs)
            } else if (lost.isNotEmpty() && delta <= 6) {
                // Incremental backspacing observed via Accessibility
                backspaceDeleted.insert(0, lost)
            }
            lastText = currentText
            lastActivityMs = nowMs
            return
        }

        // Text grew or was replaced — flush any accumulated backspace deletions first
        flushDeletedBuffer(nowMs)
        updateDraftState(currentText, nowMs)
    }

    @Synchronized
    fun flush(nowMs: Long) {
        if (sessionKey.isEmpty()) return
        flushDeletedBuffer(nowMs)
        val trimmed = lastText.trim()
        if (trimmed.length >= minDraftChars) {
            sink.onUpsertDraft(sessionKey, appPackage, appLabel, screenTitle, trimmed, nowMs)
        } else if (peakText.trim().length >= minDeletedChars && trimmed.isEmpty()) {
            emitDeleted(peakText.trim(), nowMs)
        }
    }

    private fun ensureSessionFresh(nowMs: Long) {
        if (lastActivityMs > 0L && (nowMs - lastActivityMs) > sessionGapMs) {
            onContextChanged(appPackage, appLabel, screenTitle, nowMs)
        }
    }

    private fun updateDraftState(fullText: String, nowMs: Long) {
        lastText = fullText
        if (fullText.trim().length >= peakText.trim().length) {
            peakText = fullText
        }
        lastActivityMs = nowMs
        val trimmed = fullText.trim()
        if (trimmed.length >= minDraftChars) {
            sink.onUpsertDraft(sessionKey, appPackage, appLabel, screenTitle, trimmed, nowMs)
        }
    }

    private fun flushDeletedBuffer(nowMs: Long) {
        if (backspaceDeleted.isEmpty()) return
        val text = backspaceDeleted.toString().trim()
        backspaceDeleted.setLength(0)
        val wordCount = text.split(Regex("\\s+")).count { it.isNotBlank() }
        if (text.length >= minDeletedChars || wordCount >= 2) {
            emitDeleted(text, nowMs)
        }
    }

    private fun emitDeleted(text: String, nowMs: Long) {
        sink.onDeletedSnapshot(sessionKey, appPackage, appLabel, screenTitle, text, nowMs)
        onRecoverableDelete?.invoke(text)
    }

    private fun resetState() {
        appPackage = ""
        appLabel = ""
        screenTitle = ""
        sessionKey = ""
        lastText = ""
        peakText = ""
        backspaceDeleted.setLength(0)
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
