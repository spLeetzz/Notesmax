package com.omacom.omawrite.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecorderFieldIdentityTest {
    private data class Recorded(val kind: String, val appLabel: String, val text: String)

    // recovered pairs are (deletedText, fieldId) exactly as passed to
    // onRecoverableDelete. The VaultSink callbacks carry no fieldId, so the
    // callback pair is the observable field binding.
    private fun makeRecorder(
        events: MutableList<Recorded>,
        recovered: MutableList<Pair<String, String>>,
    ): MeaningfulTextRecorder {
        return MeaningfulTextRecorder(
            sink = object : VaultSink {
                override fun onTextSnapshot(
                    sessionKey: String,
                    appPackage: String,
                    appLabel: String,
                    screenTitle: String,
                    text: String,
                    timestampMs: Long,
                ) {
                    events += Recorded("DRAFT", appLabel, text)
                }

                override fun onDeletedSnapshot(
                    sessionKey: String,
                    appPackage: String,
                    appLabel: String,
                    screenTitle: String,
                    deletedText: String,
                    timestampMs: Long,
                ) {
                    events += Recorded("DELETED", appLabel, deletedText)
                }

                override fun onClearedSnapshot(
                    sessionKey: String,
                    appPackage: String,
                    appLabel: String,
                    screenTitle: String,
                    clearedText: String,
                    timestampMs: Long,
                ) {
                    events += Recorded("CLEARED", appLabel, clearedText)
                }
            },
            onRecoverableDelete = { text, fieldId -> recovered += text to fieldId },
        )
    }

    private fun observe(
        rec: MeaningfulTextRecorder,
        text: String,
        nowMs: Long,
        fieldId: String = "f1",
    ) {
        rec.onFieldTextObserved("com.chat", "Chat", "Room", text, nowMs, fieldId = fieldId)
    }

    private fun drafts(events: List<Recorded>): List<String> =
        events.filter { it.kind == "DRAFT" }.map { it.text }

    private fun deleted(events: List<Recorded>): List<String> =
        events.filter { it.kind == "DELETED" }.map { it.text }

    // ---- fieldId switch flushes the old field under its own binding -----------

    @Test
    fun fieldSwitchViaObservedTextFlushesPendingAndDeletedWithOldFieldId() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<Pair<String, String>>()
        val rec = makeRecorder(events, recovered)

        observe(rec, "hello brave world", 1_000L, fieldId = "f1")
        observe(rec, "hello ", 1_500L, fieldId = "f1")
        assertEquals("f1", rec.currentFieldId)
        assertEquals("hello brave world", rec.bufferBaselineText)
        assertTrue(recovered.isEmpty())
        assertTrue(events.isEmpty())

        // The switch call flushes the old field before rebinding to f2.
        observe(rec, "other field text", 2_000L, fieldId = "f2")

        assertEquals(listOf("brave world" to "f1"), recovered)
        assertEquals(listOf("brave world"), deleted(events))
        assertEquals(listOf("hello"), drafts(events))
        assertEquals("f2", rec.currentFieldId)

        rec.flush(3_000L)
        assertEquals(listOf("hello", "other field text"), drafts(events))
        assertEquals(listOf("brave world" to "f1"), recovered)
    }

    @Test
    fun contextChangeWithNewFieldIdFlushesPreviousFieldWithOldBinding() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<Pair<String, String>>()
        val rec = makeRecorder(events, recovered)

        observe(rec, "hello brave world", 1_000L, fieldId = "f1")
        observe(rec, "hello ", 1_500L, fieldId = "f1")

        // Same app/screen, new non-empty fieldId: still a switch-flush.
        rec.onContextChanged("com.chat", "Chat", "Room", 2_000L, fieldId = "f2")

        assertEquals(listOf("brave world" to "f1"), recovered)
        assertEquals(listOf("hello"), drafts(events))
        assertEquals("f2", rec.currentFieldId)
        assertEquals("", rec.bufferBaselineText)

        observe(rec, "fresh text", 2_500L, fieldId = "f2")
        rec.flush(3_000L)
        assertEquals(listOf("hello", "fresh text"), drafts(events))
        assertEquals(listOf("brave world" to "f1"), recovered)
    }

    @Test
    fun fieldSwitchNeverDiffsNewFieldTextAgainstPreviousFieldText() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<Pair<String, String>>()
        val rec = makeRecorder(events, recovered)

        observe(rec, "hello brave world", 1_000L, fieldId = "f1")
        rec.flush(2_000L)
        observe(rec, "hello ", 2_500L, fieldId = "f1")

        // Shorter, unrelated text in f2: the only deletion emitted is the
        // old field's own "brave world", never a span diffed f1 -> f2.
        observe(rec, "hi", 3_000L, fieldId = "f2")
        rec.flush(4_000L)

        assertEquals(listOf("brave world"), deleted(events))
        assertEquals(listOf("brave world" to "f1"), recovered)
        assertEquals(listOf("hello brave world", "hello", "hi"), drafts(events))
    }

    @Test
    fun sameFieldContextChangeDoesNotFlush() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<Pair<String, String>>()
        val rec = makeRecorder(events, recovered)

        observe(rec, "hello", 1_000L, fieldId = "f1")
        rec.onContextChanged("com.chat", "Chat", "Room", 1_200L, fieldId = "f1")
        observe(rec, "hello world", 1_500L, fieldId = "f1")

        assertTrue(events.isEmpty())
        assertEquals("f1", rec.currentFieldId)

        rec.flush(2_000L)
        assertEquals(listOf("hello world"), drafts(events))
        assertTrue(deleted(events).isEmpty())
        assertTrue(recovered.isEmpty())
    }

    // ---- unknown field (fieldId = "") fails closed -----------------------------

    @Test
    fun unknownFieldTextNeverExtractsDeletionAcrossFields() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<Pair<String, String>>()
        val rec = makeRecorder(events, recovered)

        observe(rec, "hello brave world", 1_000L, fieldId = "f1")
        // Unknown field, much shorter unrelated text: flushed as its own
        // burst, never diffed against f1's text to extract a deletion.
        observe(rec, "hi", 1_500L, fieldId = "")
        assertEquals("", rec.currentFieldId)
        assertTrue(recovered.isEmpty())
        assertTrue(deleted(events).isEmpty())
        assertEquals(listOf("hello brave world"), drafts(events))

        // Shrinking within the unknown field also extracts nothing. Unknown
        // observations now coalesce into one burst (like known fields), so
        // "hi" is superseded by "h" before the flush — no per-keystroke
        // snapshots, and still no deletion extracted across the field switch.
        observe(rec, "h", 2_000L, fieldId = "")
        rec.flush(3_000L)

        assertEquals(listOf("hello brave world", "h"), drafts(events))
        assertTrue(deleted(events).isEmpty())
        assertTrue(recovered.isEmpty())
    }

    @Test
    fun unknownToKnownSwitchExtractsNoCrossFieldDeletion() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<Pair<String, String>>()
        val rec = makeRecorder(events, recovered)

        observe(rec, "a long brave draft", 1_000L, fieldId = "")
        observe(rec, "hi", 2_000L, fieldId = "f1")
        rec.flush(3_000L)

        assertEquals(listOf("a long brave draft", "hi"), drafts(events))
        assertTrue(deleted(events).isEmpty())
        assertTrue(recovered.isEmpty())
        assertEquals("f1", rec.currentFieldId)
    }

    @Test
    fun unknownFieldDeletionViaKeyboardApiCarriesEmptyBinding() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<Pair<String, String>>()
        val rec = makeRecorder(events, recovered)

        observe(rec, "hello", 1_000L, fieldId = "")
        rec.onKeyboardDeleted("o", "hell", 1_500L)
        rec.flush(2_000L)

        // The keyboard-deletion API is field-blind, but the emit binding is
        // the current (unknown) fieldId "", so no restore can arm from it.
        assertEquals(listOf("o"), deleted(events))
        assertEquals(listOf("o" to ""), recovered)
        assertEquals("", rec.currentFieldId)
    }

    // ---- equal-length replacement -------------------------------------------------

    @Test
    fun equalLengthReplacementViaObservedTextRecordsDeletion() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<Pair<String, String>>()
        val rec = makeRecorder(events, recovered)

        observe(rec, "hello world", 1_000L, fieldId = "f1")
        observe(rec, "hello there", 1_500L, fieldId = "f1")
        // Same length (11), different suffix: "world" is buffered as a
        // deletion-like loss with the pre-replacement text as baseline.
        assertEquals("hello world", rec.bufferBaselineText)

        rec.flush(2_000L)
        assertEquals(listOf("hello there"), drafts(events))
        assertEquals(listOf("world"), deleted(events))
        assertEquals(listOf("world" to "f1"), recovered)
    }

    @Test
    fun equalLengthReplacementViaKeyboardCommitRecordsDeletion() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<Pair<String, String>>()
        val rec = makeRecorder(events, recovered)

        observe(rec, "hello world", 1_000L, fieldId = "f1")
        rec.onKeyboardCommitted("hello there", 1_500L)
        assertEquals("hello world", rec.bufferBaselineText)

        rec.flush(2_000L)
        assertEquals(listOf("hello there"), drafts(events))
        assertEquals(listOf("world"), deleted(events))
        assertEquals(listOf("world" to "f1"), recovered)
    }

    // ---- churn: prefix regrowth to/past the baseline discards --------------------------------

    @Test
    fun prefixRegrowthPastBaselineDiscardsBufferedDeletion() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<Pair<String, String>>()
        val rec = makeRecorder(events, recovered)

        observe(rec, "hello", 1_000L, fieldId = "f1")
        observe(rec, "hel", 1_500L, fieldId = "f1")
        assertEquals("hello", rec.bufferBaselineText)
        assertEquals("hello", rec.peakText)

        // Regrows to/past the baseline as a prefix: substitution churn.
        observe(rec, "hello!", 2_000L, fieldId = "f1")
        assertEquals("", rec.bufferBaselineText)
        assertEquals("hello!", rec.peakText)
        assertEquals(6, rec.peakTextLength)

        rec.flush(3_000L)
        assertEquals(listOf("hello!"), drafts(events))
        assertTrue(deleted(events).isEmpty())
        assertTrue(recovered.isEmpty())
    }

    @Test
    fun prefixRegrowthExactlyToBaselineDiscardsBufferedDeletion() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<Pair<String, String>>()
        val rec = makeRecorder(events, recovered)

        observe(rec, "hello", 1_000L, fieldId = "f1")
        observe(rec, "hel", 1_500L, fieldId = "f1")
        observe(rec, "hello", 2_000L, fieldId = "f1")

        rec.flush(3_000L)
        assertEquals(listOf("hello"), drafts(events))
        assertTrue(deleted(events).isEmpty())
        assertTrue(recovered.isEmpty())
    }

    @Test
    fun prefixRegrowthViaKeyboardCommitDiscardsBufferedDeletion() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<Pair<String, String>>()
        val rec = makeRecorder(events, recovered)

        observe(rec, "hello", 1_000L, fieldId = "f1")
        rec.onKeyboardDeleted("lo", "hel", 1_500L)
        rec.onKeyboardCommitted("hello!", 2_000L)

        rec.flush(3_000L)
        assertEquals(listOf("hello!"), drafts(events))
        assertTrue(deleted(events).isEmpty())
        assertTrue(recovered.isEmpty())
    }

    @Test
    fun partialRegrowthShortOfBaselineKeepsBufferedDeletion() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<Pair<String, String>>()
        val rec = makeRecorder(events, recovered)

        observe(rec, "hello", 1_000L, fieldId = "f1")
        observe(rec, "hel", 1_500L, fieldId = "f1")
        // Growth, but short of the baseline: the baseline is not a prefix
        // of the regrown text, so the buffer is kept.
        observe(rec, "hell", 2_000L, fieldId = "f1")
        assertEquals("hello", rec.bufferBaselineText)

        rec.flush(3_000L)
        assertEquals(listOf("hell"), drafts(events))
        assertEquals(listOf("lo"), deleted(events))
        assertEquals(listOf("lo" to "f1"), recovered)
        assertEquals("", rec.bufferBaselineText)
    }

    // ---- genuine replacement keeps the deletion ------------------------------------------

    @Test
    fun genuineReplacementKeepsBufferedDeletion() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<Pair<String, String>>()
        val rec = makeRecorder(events, recovered)

        observe(rec, "hello world", 1_000L, fieldId = "f1")
        observe(rec, "hello ", 1_500L, fieldId = "f1")
        assertEquals("hello world", rec.bufferBaselineText)

        // A different word retyped: regrown text does not restart with the
        // pre-deletion baseline, so the deletion survives.
        observe(rec, "hello there", 2_000L, fieldId = "f1")
        assertEquals("hello world", rec.bufferBaselineText)

        rec.flush(3_000L)
        assertEquals(listOf("hello there"), drafts(events))
        assertEquals(listOf("world"), deleted(events))
        assertEquals(listOf("world" to "f1"), recovered)
    }

    @Test
    fun genuineReplacementToBaselineLengthKeepsBufferedDeletion() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<Pair<String, String>>()
        val rec = makeRecorder(events, recovered)

        observe(rec, "hello world", 1_000L, fieldId = "f1")
        observe(rec, "hello ", 1_500L, fieldId = "f1")
        // Retyped to exactly the baseline length (11) but with a different
        // suffix: length equality does not discard, only prefix regrowth does.
        observe(rec, "hello brave", 2_000L, fieldId = "f1")

        rec.flush(3_000L)
        assertEquals(listOf("hello brave"), drafts(events))
        assertEquals(listOf("world"), deleted(events))
        assertEquals(listOf("world" to "f1"), recovered)
    }
}
