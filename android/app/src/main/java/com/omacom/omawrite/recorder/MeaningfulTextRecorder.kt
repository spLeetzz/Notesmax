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
 * - Clearing a field (or sending, which empties the box) stores the cleared
 *   text as a CLEARED entry — never as a deletion, and never offered for
 *   restore into the focused field.
 *
 * Fields are identified by a caller-supplied `fieldId` (package + view id +
 * class + on-screen bounds, built by the accessibility service). A different
 * non-empty fieldId flushes the previous field and resets field state, on top
 * of the existing app/screen-title switches, so text from different fields in
 * the same app/screen no longer diffs against each other.
 *
 * IME composing / autocorrect churn is handled via a per-field peak length:
 * deletions buffered during a shrink are discarded silently if the text
 * grows back to (or beyond) the peak trimmed length seen since the last
 * flush/reset — that pattern is a substitution, not a user deletion. If the
 * text regrows to less than the peak, the buffered deletion is kept and
 * flushes on the usual tick-pause/flush().
 *
 * Password fields are always skipped. State is tracked per field; switching
 * field/app/screen flushes the previous field.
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

    /**
     * A field was cleared wholesale (select-all delete, or the message was
     * sent and the box emptied). Stored as its own kind; must never be
     * treated as a recoverable deletion. Default no-op so existing sink
     * implementations (e.g. tests) keep compiling until they record it.
     */
    fun onClearedSnapshot(
        sessionKey: String,
        appPackage: String,
        appLabel: String,
        screenTitle: String,
        clearedText: String,
        timestampMs: Long,
    ) {
    }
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

    /** Identity of the field currently being tracked ("" until one is reported). */
    var currentFieldId: String = ""
        private set

    /**
     * Max trimmed text length seen since the last flush/reset for the current
     * field. Used to tell IME substitution churn apart from real deletions.
     */
    var peakTextLength: Int = 0
        private set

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
        fieldId: String = "",
    ) {
        if (isPassword) {
            flush(nowMs)
            resetFieldState()
            return
        }
        val contextSwitched = newAppPackage != appPackage || newScreenTitle != screenTitle
        val fieldSwitched = fieldId.isNotEmpty() && fieldId != currentFieldId
        if (contextSwitched || fieldSwitched) {
            flush(nowMs)
            appPackage = newAppPackage
            appLabel = newAppLabel.ifBlank { newAppPackage.substringAfterLast('.') }
            screenTitle = newScreenTitle
            resetFieldState()
            currentFieldId = fieldId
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
        fieldId: String = "",
    ) {
        if (isPassword) {
            flush(nowMs)
            resetFieldState()
            return
        }
        val contextSwitched = newAppPackage != appPackage || newScreenTitle != screenTitle
        val fieldSwitched = fieldId.isNotEmpty() && fieldId != currentFieldId
        when {
            contextSwitched -> onContextChanged(
                newAppPackage, newAppLabel, newScreenTitle, nowMs, fieldId = fieldId
            )
            fieldSwitched -> {
                // Different field in the same app/screen: store the previous
                // field's pending text/deletions under its own context, then
                // start clean so the two fields never diff against each other.
                flush(nowMs)
                appPackage = newAppPackage
                appLabel = newAppLabel.ifBlank { newAppPackage.substringAfterLast('.') }
                screenTitle = newScreenTitle
                resetFieldState()
                currentFieldId = fieldId
            }
            lastActivityMs > 0L && nowMs - lastActivityMs > sessionGapMs -> flush(nowMs)
        }
        if (fieldId.isNotEmpty()) currentFieldId = fieldId

        val prev = lastText
        if (currentText == prev) {
            lastActivityMs = nowMs
            return
        }

        if (prev.length > currentText.length) {
            val lost = extractRemovedSpan(prev, currentText)
            if (currentText.isBlank() && prev.trim().isNotEmpty()) {
                // Entire field cleared (or message sent): keep the whole text
                // as CLEARED, not DELETED — it is not restorable deletion text.
                flushDeleted(nowMs)
                emitCleared(prev.trim(), nowMs)
                pendingText = null
                peakTextLength = 0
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
            // Text grew or was replaced. Do NOT flush buffered deletions yet:
            // IME composing/autocorrect often shrinks then regrows the field.
            // Regrowth to/exceeding the peak length means substitution churn —
            // discard the buffer silently. Regrowth short of the peak keeps
            // the buffer; it flushes on tick-pause/flush() as before.
            if (deletedBuffer.isNotEmpty() && peakTextLength > 0 &&
                currentText.trim().length >= peakTextLength
            ) {
                deletedBuffer.setLength(0)
            }
            pendingText = currentText.takeIf { it.trim().isNotEmpty() }
            pendingSinceMs = nowMs
        }
        lastText = currentText
        noteObservedText(currentText)
        lastActivityMs = nowMs
    }

    /** Called when the user commits text from a keyboard (kept for tests/IME use). */
    @Synchronized
    fun onKeyboardCommitted(fullFieldText: String, nowMs: Long) {
        if (appPackage.isEmpty()) return
        // Same composing-churn rule as growth in onFieldTextObserved: a commit
        // that regrows to/exceeding the peak discards buffered deletions as
        // substitution churn; otherwise they flush on tick-pause/flush().
        if (deletedBuffer.isNotEmpty() && peakTextLength > 0 &&
            fullFieldText.trim().length >= peakTextLength
        ) {
            deletedBuffer.setLength(0)
        }
        pendingText = fullFieldText.takeIf { it.trim().isNotEmpty() }
        pendingSinceMs = nowMs
        lastText = fullFieldText
        noteObservedText(fullFieldText)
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
        noteObservedText(remainingText)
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
        if (text.isNotEmpty() && text != lastEmittedText) {
            sink.onTextSnapshot(freshKey(nowMs), appPackage, appLabel, screenTitle, text, nowMs)
            lastEmittedText = text
        }
        // New burst baseline: lengths from before this flush no longer count
        // toward the composing-churn peak.
        peakTextLength = lastText.trim().length
    }

    private fun flushDeleted(nowMs: Long) {
        val text = deletedBuffer.toString().trim()
        deletedBuffer.setLength(0)
        if (text.isNotEmpty()) emitDeleted(text, nowMs)
        peakTextLength = lastText.trim().length
    }

    private fun emitDeleted(text: String, nowMs: Long) {
        sink.onDeletedSnapshot(freshKey(nowMs), appPackage, appLabel, screenTitle, text, nowMs)
        onRecoverableDelete?.invoke(text)
    }

    private fun emitCleared(text: String, nowMs: Long) {
        sink.onClearedSnapshot(freshKey(nowMs), appPackage, appLabel, screenTitle, text, nowMs)
        // Deliberately no onRecoverableDelete: cleared/sent text must not be
        // offered (or restorable) as if the user deleted it by backspace.
    }

    private fun noteObservedText(text: String) {
        val len = text.trim().length
        if (len > peakTextLength) peakTextLength = len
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
        currentFieldId = ""
        peakTextLength = 0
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
