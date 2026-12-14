package com.omacom.omawrite.data

import com.omacom.omawrite.ui.EDITOR_AI_ACCEPT_UNDO_WINDOW_MS
import com.omacom.omawrite.ui.EditorUndoDecision
import com.omacom.omawrite.ui.editorUndoCursor
import com.omacom.omawrite.ui.editorUndoDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EditorUndoGateTest {
    private companion object {
        // Canonical caret accept: caret at 6 in BEFORE, "brave " inserted.
        const val BEFORE = "hello "
        const val AFTER = "hello brave "
        const val AT_MS = 1_000L
    }

    private fun decision(
        beforeText: String? = BEFORE,
        afterText: String? = AFTER,
        acceptStart: Int = 6,
        acceptedAtMs: Long = AT_MS,
        currentText: String = AFTER,
        nowMs: Long = AT_MS,
    ): EditorUndoDecision = editorUndoDecision(
        beforeText = beforeText,
        afterText = afterText,
        acceptStart = acceptStart,
        acceptedAtMs = acceptedAtMs,
        currentText = currentText,
        nowMs = nowMs,
    )

    // ---- window constant / boundary ----------------------------------------

    @Test
    fun undoWindowConstantIsEightSeconds() {
        assertEquals(8_000L, EDITOR_AI_ACCEPT_UNDO_WINDOW_MS)
    }

    @Test
    fun freshInsideWindowUndoes() {
        assertEquals(EditorUndoDecision.UNDO, decision(nowMs = AT_MS))
        assertEquals(EditorUndoDecision.UNDO, decision(nowMs = AT_MS + 7_999L))
    }

    @Test
    fun freshAtExactWindowBoundaryStillUndoes() {
        // diff == 8_000 is inclusive: expired only when diff > 8_000.
        assertEquals(EditorUndoDecision.UNDO, decision(nowMs = AT_MS + 8_000L))
    }

    @Test
    fun freshOneMsPastWindowExpires() {
        assertEquals(EditorUndoDecision.EXPIRED, decision(nowMs = AT_MS + 8_001L))
    }

    @Test
    fun expiredDespiteFreshTextAfterWindow() {
        // Execution-time re-check: current == after is not enough once the
        // window has passed.
        assertEquals(
            EditorUndoDecision.EXPIRED,
            decision(currentText = AFTER, nowMs = AT_MS + 60_000L),
        )
    }

    // ---- freshness gate interplay ------------------------------------------

    @Test
    fun staleTextInsideWindowDoesNotUndo() {
        // User typed after the accept: current no longer equals after-text.
        assertEquals(
            EditorUndoDecision.STALE_TEXT,
            decision(currentText = AFTER + "!", nowMs = AT_MS + 100L),
        )
    }

    @Test
    fun staleTextAtExactWindowBoundaryIsStaleNotExpired() {
        // diff == 8_000 passes the window, so the freshness gate decides.
        assertEquals(
            EditorUndoDecision.STALE_TEXT,
            decision(currentText = AFTER + "!", nowMs = AT_MS + 8_000L),
        )
    }

    @Test
    fun expiredAndStaleReportsExpired() {
        // Expiry is checked before freshness, so the verdict is EXPIRED
        // even though the text is also stale.
        assertEquals(
            EditorUndoDecision.EXPIRED,
            decision(currentText = AFTER + "!", nowMs = AT_MS + 9_000L),
        )
    }

    @Test
    fun staleTextBeforeAcceptTextDoesNotUndo() {
        // Whole-text freshness: reverting to the before-text by hand is
        // still not the after-text, so no undo rewrite happens.
        assertEquals(
            EditorUndoDecision.STALE_TEXT,
            decision(currentText = BEFORE, nowMs = AT_MS + 100L),
        )
    }

    // ---- no binding ---------------------------------------------------------

    @Test
    fun missingBindingPartsAreNoBinding() {
        assertEquals(EditorUndoDecision.NO_BINDING, decision(beforeText = null))
        assertEquals(EditorUndoDecision.NO_BINDING, decision(afterText = null))
        assertEquals(EditorUndoDecision.NO_BINDING, decision(acceptStart = -1))
        assertEquals(EditorUndoDecision.NO_BINDING, decision(acceptedAtMs = 0L))
    }

    @Test
    fun noBindingTakesPrecedenceOverExpiryAndStale() {
        // Binding check is first: even far past the window with stale text,
        // a missing/stamp-less binding reports NO_BINDING, never EXPIRED.
        assertEquals(
            EditorUndoDecision.NO_BINDING,
            decision(beforeText = null, currentText = "garbage", nowMs = AT_MS + 3_600_000L),
        )
        assertEquals(
            EditorUndoDecision.NO_BINDING,
            decision(acceptedAtMs = 0L, currentText = AFTER, nowMs = AT_MS + 3_600_000L),
        )
    }

    // ---- clock skew ----------------------------------------------------------

    @Test
    fun backwardClockSkewStillUndoesWhenFresh() {
        // Negative diff passes the window (only diff > 8_000 expires),
        // mirroring the service's <= 8_000L check.
        assertEquals(EditorUndoDecision.UNDO, decision(nowMs = AT_MS - 500L))
        assertEquals(EditorUndoDecision.UNDO, decision(nowMs = AT_MS - 60_000L))
    }

    @Test
    fun backwardClockSkewDoesNotBypassFreshnessGate() {
        assertEquals(
            EditorUndoDecision.STALE_TEXT,
            decision(currentText = AFTER + "!", nowMs = AT_MS - 500L),
        )
    }

    // ---- cursor restore -------------------------------------------------------

    @Test
    fun cursorRestoresToAcceptStartNotDocumentEnd() {
        // Regression pin: caret accept at offset 5 in "hello world";
        // " brave" inserted there gives "hello brave world".
        val before = "hello world"
        val after = "hello brave world"
        assertEquals(
            EditorUndoDecision.UNDO,
            decision(
                beforeText = before,
                afterText = after,
                acceptStart = 5,
                currentText = after,
                nowMs = AT_MS + 500L,
            ),
        )
        val cursor = editorUndoCursor(before, 5)
        assertEquals(5, cursor)
        assertTrue(cursor != before.length)
    }

    @Test
    fun cursorAtDocumentEndOnlyWhenAcceptStartWasAtEnd() {
        // Canonical fixture: accept-start 6 == BEFORE.length, so the
        // restored cursor legitimately lands at the end.
        assertEquals(BEFORE.length, editorUndoCursor(BEFORE, 6))
        assertEquals(
            EditorUndoDecision.UNDO,
            decision(currentText = AFTER, nowMs = AT_MS + 1_000L),
        )
    }

    @Test
    fun replacedRangeAcceptRestoresCursorToRangeStart() {
        // Defensive characterization (caret-only snapshot in production):
        // replacing [5, 11) " world" with " there" still restores the
        // cursor collapsed at the accept-start, 5.
        val before = "hello world"
        val after = "hello there"
        assertEquals(
            EditorUndoDecision.UNDO,
            decision(
                beforeText = before,
                afterText = after,
                acceptStart = 5,
                currentText = after,
                nowMs = AT_MS + 100L,
            ),
        )
        assertEquals(5, editorUndoCursor(before, 5))
    }

    @Test
    fun cursorClampsIntoBeforeTextRange() {
        assertEquals(5, editorUndoCursor("hello", 99))
        assertEquals(5, editorUndoCursor("hello", 5))
        assertEquals(0, editorUndoCursor("hello", 0))
        assertEquals(0, editorUndoCursor("hello", -3))
        assertEquals(0, editorUndoCursor("", 3))
        assertEquals(0, editorUndoCursor("", 0))
    }

    @Test
    fun emptyBeforeTextAcceptUndoesToCursorZero() {
        assertEquals(
            EditorUndoDecision.UNDO,
            decision(
                beforeText = "",
                afterText = "brave ",
                acceptStart = 0,
                currentText = "brave ",
                nowMs = AT_MS + 2_000L,
            ),
        )
        assertEquals(0, editorUndoCursor("", 0))
    }
}
