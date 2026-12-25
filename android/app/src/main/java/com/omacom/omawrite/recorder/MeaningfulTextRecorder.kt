package com.omacom.omawrite.recorder

/**
 * On-device typed-text recorder (record-everything mode).
 *
 * Every distinct text state typed in any app is kept:
 * - Each typing burst (text that keeps changing) becomes its own immutable
 *   snapshot entry once the user pauses, switches fields/apps, or opens
 *   notesmex — snapshots are never overwritten by later typing.
 * - Deletions are coalesced while they happen (consecutive backspaces) and
 *   then stored as their own recoverable entry, however short.
 * - Clearing a field (or sending, which empties the box) stores the cleared
 *   text as a CLEARED entry — never as a deletion, and never offered for
 *   restore into the focused field.
 *
 * Fields are identified by a caller-supplied `fieldId` (built by the
 * accessibility service from package + windowId + viewIdResourceName +
 * className + screenTitle, with a stable-extras/bounds disambiguator only
 * where viewIdResourceName is null — real bounds would split one field
 * into many as the keyboard resizes).
 * A different non-empty fieldId flushes the previous field and resets field
 * state, on top of the existing app/screen-title switches, so text from
 * different fields in the same app/screen no longer diffs against each
 * other. An empty fieldId is an unknown field and fails closed: the text
 * is never diffed against the previous field's text, no deletion span is
 * extracted across unknown fields, and any deletion flushed while the
 * field is unknown carries fieldId "" so it can never arm a restore.
 *
 * IME composing / autocorrect churn is handled via a per-field baseline:
 * the field text captured when the deletion buffer went empty -> non-empty
 * ([bufferBaselineText]). Buffered deletions are discarded silently only
 * when the text regrows to/past that baseline as a prefix (substitution
 * churn); a genuine replacement retyped to the same length does not have
 * the baseline as a prefix, so its buffer is kept. An equal-length
 * replacement in place extracts the removed span into the buffer like a
 * deletion.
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
    private val onRecoverableDelete: ((String, String) -> Unit)? = null,
) {
    private var appPackage: String = ""
    private var appLabel: String = ""
    private var screenTitle: String = ""

    /** Identity of the field currently being tracked ("" until one is reported). */
    var currentFieldId: String = ""
        private set

    /**
     * Longest field text seen since the last flush/reset for the current
     * field, kept as the string itself (see [bufferBaselineText] for the
     * churn rule). [peakTextLength] is its trimmed length, retained for
     * callers that only need the size.
     */
    var peakText: String = ""
        private set

    var peakTextLength: Int = 0
        private set

    /**
     * Field text captured when [deletedBuffer] went empty -> non-empty.
     * Buffered deletions are churn only if later text regrows to/past this
     * baseline as a prefix.
     */
    var bufferBaselineText: String = ""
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
        if (fieldId.isNotEmpty()) {
            val fieldSwitched = fieldId != currentFieldId
            if (contextSwitched || fieldSwitched) {
                // Flush first: a switch-flush emits the old field's pending
                // deletion with the OLD fieldId (see emitDeleted).
                flush(nowMs)
                appPackage = newAppPackage
                appLabel = newAppLabel.ifBlank { newAppPackage.substringAfterLast('.') }
                screenTitle = newScreenTitle
                resetFieldState()
                currentFieldId = fieldId
            }
        } else if (contextSwitched) {
            // Unknown field in a new context: flush the old context under
            // its own identity, then start clean with no field identity.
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
        fieldId: String = "",
    ) {
        if (isPassword) {
            flush(nowMs)
            resetFieldState()
            return
        }
        val contextSwitched = newAppPackage != appPackage || newScreenTitle != screenTitle
        val unknownField = fieldId.isEmpty()
        val fieldSwitched = !unknownField && fieldId != currentFieldId

        if (unknownField) {
            // Fail closed: unknown field — never diff against the previous
            // field's text and never extract a deletion span across it.
            val alreadyUnknownBurst = currentFieldId.isEmpty() &&
                appPackage == newAppPackage &&
                screenTitle == newScreenTitle &&
                lastActivityMs > 0L &&
                nowMs - lastActivityMs <= sessionGapMs &&
                (pendingText != null || lastText.isNotEmpty())
            if (alreadyUnknownBurst) {
                // Continuation of the same unknown-field burst: coalesce
                // exactly like a known field (buffer as pendingText; the
                // service's flushRunnable / tick emits it after the burst
                // pause) instead of flushing a snapshot per keystroke.
                // Still no diffing and no deletion extraction.
                if (currentText == lastText) {
                    lastActivityMs = nowMs
                    return
                }
                pendingText = currentText.takeIf { it.trim().isNotEmpty() }
                pendingSinceMs = nowMs
                lastText = currentText
                noteObservedText(currentText)
                lastActivityMs = nowMs
                return
            }
            // Transition INTO the unknown field (from a known field or a
            // different context): flush what came before under its own
            // context/identity, drop the baseline, and keep this text as
            // its own burst. lastEmittedText is preserved across the reset
            // so a repeated identical unknown text does not duplicate the
            // snapshot just flushed.
            flush(nowMs)
            val emitted = lastEmittedText
            appPackage = newAppPackage
            appLabel = newAppLabel.ifBlank { newAppPackage.substringAfterLast('.') }
            screenTitle = newScreenTitle
            resetFieldState()
            lastEmittedText = emitted
            currentFieldId = ""
            pendingText = currentText.takeIf { it.trim().isNotEmpty() }
            pendingSinceMs = nowMs
            lastText = currentText
            noteObservedText(currentText)
            lastActivityMs = nowMs
            return
        }

        when {
            contextSwitched || fieldSwitched -> {
                // Different field (or app/screen) in the same app: store the
                // previous field's pending text/deletions under its own
                // context and identity, then start clean so the two fields
                // never diff against each other.
                flush(nowMs)
                appPackage = newAppPackage
                appLabel = newAppLabel.ifBlank { newAppPackage.substringAfterLast('.') }
                screenTitle = newScreenTitle
                resetFieldState()
                currentFieldId = fieldId
            }
            lastActivityMs > 0L && nowMs - lastActivityMs > sessionGapMs -> flush(nowMs)
        }
        currentFieldId = fieldId

        val prev = lastText
        if (currentText == prev) {
            lastActivityMs = nowMs
            return
        }

        when {
            prev.length > currentText.length -> {
                val lost = extractRemovedSpan(prev, currentText)
                if (currentText.isBlank() && prev.trim().isNotEmpty() && deletedBuffer.isEmpty()) {
                    // Entire field cleared in ONE step (buffer empty: no
                    // backspace burst in flight) — or message sent: keep the
                    // whole text as CLEARED, not DELETED. When the buffer is
                    // non-empty the empty landing is the last step of a
                    // gradual backspace-to-empty burst, so it falls through
                    // to the deletion branch below and lands as DELETED (whole
                    // word restored), not as a CLEARED fragment of the last
                    // character(s).
                    flushDeleted(nowMs)
                    emitCleared(prev.trim(), nowMs)
                    pendingText = null
                    bufferBaselineText = ""
                    setPeakText("")
                } else {
                    if (lost.isNotEmpty()) {
                        // Backspace deletes backward, so prepend to
                        // reconstruct order (handled in addToDeletedBuffer).
                        addToDeletedBuffer(lost, prev, nowMs)
                    }
                    pendingText = currentText.takeIf { it.trim().isNotEmpty() }
                    pendingSinceMs = nowMs
                }
            }
            prev.length == currentText.length -> {
                // Equal-length replacement in place (prev != currentText is
                // guaranteed by the equality return above): the removed
                // span is a genuine deletion-like loss — buffer it.
                val lost = extractRemovedSpan(prev, currentText)
                if (lost.isNotEmpty()) addToDeletedBuffer(lost, prev, nowMs)
                pendingText = currentText.takeIf { it.trim().isNotEmpty() }
                pendingSinceMs = nowMs
            }
            else -> {
                // Text grew. Do NOT flush buffered deletions yet: IME
                // composing/autocorrect often shrinks then regrows the
                // field. Discard the buffer only if the text regrew to/past
                // the baseline captured when the buffer started filling;
                // otherwise keep it — it flushes on tick-pause/flush().
                discardBufferIfRegrownToBaseline(currentText)
                pendingText = currentText.takeIf { it.trim().isNotEmpty() }
                pendingSinceMs = nowMs
            }
        }
        lastText = currentText
        noteObservedText(currentText)
        lastActivityMs = nowMs
    }

    /**
     * Called when the user commits text from a keyboard (kept for tests/IME use).
     * Field-blind by signature: any deletion it buffers is emitted bound to
     * [currentFieldId] at emit time — "" while the field is unknown, so it
     * can never arm a restore for the wrong field. The accessibility
     * service does not call this API (it reports observed text with an
     * explicit fieldId via [onFieldTextObserved]).
     */
    @Synchronized
    fun onKeyboardCommitted(fullFieldText: String, nowMs: Long) {
        if (appPackage.isEmpty()) return
        val prev = lastText
        if (prev.isNotEmpty() && prev.length == fullFieldText.length && prev != fullFieldText) {
            // Equal-length replacement: buffer the removed span like a
            // deletion instead of silently losing it.
            val lost = extractRemovedSpan(prev, fullFieldText)
            if (lost.isNotEmpty()) addToDeletedBuffer(lost, prev, nowMs)
        } else {
            // Same churn rule as growth in onFieldTextObserved: a commit
            // that regrows to/past the buffer baseline as a prefix is
            // substitution churn and discards the buffer; otherwise the
            // buffered deletion flushes on tick-pause/flush().
            discardBufferIfRegrownToBaseline(fullFieldText)
        }
        pendingText = fullFieldText.takeIf { it.trim().isNotEmpty() }
        pendingSinceMs = nowMs
        lastText = fullFieldText
        noteObservedText(fullFieldText)
        lastActivityMs = nowMs
    }

    /**
     * Called when a keyboard reports a deletion chunk (kept for tests/IME use).
     * Field-blind by signature, with the same emit-time [currentFieldId]
     * binding as [onKeyboardCommitted]; gradual deletion to empty through
     * this API buffers (never CLEARED), matching backspace semantics.
     */
    @Synchronized
    fun onKeyboardDeleted(deletedChunk: String, remainingText: String, nowMs: Long) {
        if (appPackage.isEmpty() || deletedChunk.isEmpty()) return
        // Baseline for the churn rule is the field text before this deletion:
        // the last observed text if we have one, else a reconstruction.
        val baselineCandidate = lastText.ifEmpty { remainingText + deletedChunk }
        addToDeletedBuffer(deletedChunk, baselineCandidate, nowMs)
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
        // New burst baseline: text from before this flush no longer counts
        // toward the composing-churn peak.
        setPeakText(lastText)
    }

    private fun flushDeleted(nowMs: Long) {
        val text = deletedBuffer.toString().trim()
        deletedBuffer.setLength(0)
        bufferBaselineText = ""
        if (text.isNotEmpty()) emitDeleted(text, nowMs)
        setPeakText(lastText)
    }

    private fun emitDeleted(text: String, nowMs: Long) {
        sink.onDeletedSnapshot(freshKey(nowMs), appPackage, appLabel, screenTitle, text, nowMs)
        // Invoke with the fieldId at emit time: switch-flushes call this
        // before the recorder switches fields, so the old field's id is
        // passed. An unknown field passes "" — the service must never arm
        // a restore for an empty binding.
        onRecoverableDelete?.invoke(text, currentFieldId)
    }

    private fun emitCleared(text: String, nowMs: Long) {
        sink.onClearedSnapshot(freshKey(nowMs), appPackage, appLabel, screenTitle, text, nowMs)
        // Deliberately no onRecoverableDelete: cleared/sent text must not be
        // offered (or restorable) as if the user deleted it by backspace.
    }

    private fun addToDeletedBuffer(lost: String, baselineCandidate: String, nowMs: Long) {
        if (deletedBuffer.isEmpty()) bufferBaselineText = baselineCandidate
        // Backspace deletes backward, so prepend to reconstruct order.
        deletedBuffer.insert(0, lost)
        deletedLastMs = nowMs
    }

    private fun discardBufferIfRegrownToBaseline(currentText: String) {
        if (deletedBuffer.isEmpty()) return
        val original = bufferBaselineText.ifEmpty { peakText }
        if (original.isNotEmpty() && currentText.startsWith(original)) {
            deletedBuffer.setLength(0)
            bufferBaselineText = ""
        }
    }

    private fun noteObservedText(text: String) {
        val len = text.trim().length
        if (len > peakTextLength) setPeakText(text)
    }

    private fun setPeakText(text: String) {
        peakText = text
        peakTextLength = text.trim().length
    }

    private fun freshKey(nowMs: Long): String {
        snapshotCounter++
        return "$appPackage|$screenTitle|$nowMs|$snapshotCounter"
    }

    private fun resetFieldState() {
        lastText = ""
        pendingText = null
        pendingSinceMs = 0L
        lastEmittedText = null
        deletedBuffer.setLength(0)
        bufferBaselineText = ""
        deletedLastMs = 0L
        currentFieldId = ""
        peakText = ""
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
