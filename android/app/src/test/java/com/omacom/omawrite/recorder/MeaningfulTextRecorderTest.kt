package com.omacom.omawrite.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MeaningfulTextRecorderTest {
    private data class Recorded(val kind: String, val session: String, val app: String, val text: String)

    private fun makeRecorder(events: MutableList<Recorded>, recovered: MutableList<String>): MeaningfulTextRecorder {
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
                    events += Recorded("DRAFT", sessionKey, appLabel, text)
                }

                override fun onDeletedSnapshot(
                    sessionKey: String,
                    appPackage: String,
                    appLabel: String,
                    screenTitle: String,
                    deletedText: String,
                    timestampMs: Long,
                ) {
                    events += Recorded("DELETED", sessionKey, appLabel, deletedText)
                }

                override fun onClearedSnapshot(
                    sessionKey: String,
                    appPackage: String,
                    appLabel: String,
                    screenTitle: String,
                    clearedText: String,
                    timestampMs: Long,
                ) {
                    events += Recorded("CLEARED", sessionKey, appLabel, clearedText)
                }
            },
            onRecoverableDelete = { text, _ -> recovered += text },
        )
    }

    @Test
    fun recordsEveryTypingBurstSeparatelyAndCapturesDeletedPhrase() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<String>()
        val rec = makeRecorder(events, recovered)

        rec.onContextChanged("com.whatsapp", "WhatsApp", "Chat", 1_000L)
        rec.onKeyboardCommitted("Hey I wanted to tell you something important", 1_100L)
        // Pause long enough: first burst is stored as its own entry.
        rec.tick(2_500L)

        // User backspaces "something important" word by word
        rec.onKeyboardDeleted("important", "Hey I wanted to tell you something ", 3_000L)
        rec.onKeyboardDeleted("something ", "Hey I wanted to tell you ", 3_200L)

        // User starts typing something else -> deleted phrase is flushed cleanly
        rec.onKeyboardCommitted("Hey I wanted to tell you never mind", 4_000L)
        rec.flush(5_000L)

        val deleted = events.filter { it.kind == "DELETED" }
        assertEquals(1, deleted.size)
        assertEquals("something important", deleted.first().text)
        assertEquals(listOf("something important"), recovered)

        // Both bursts survive as separate entries; nothing is overwritten.
        val drafts = events.filter { it.kind == "DRAFT" }.map { it.text }
        assertEquals(
            listOf(
                "Hey I wanted to tell you something important",
                "Hey I wanted to tell you never mind",
            ),
            drafts,
        )
    }

    @Test
    fun recordsTinyTextsAndTinyDeletions() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<String>()
        val rec = makeRecorder(events, recovered)

        rec.onFieldTextObserved("com.example.chat", "ChatApp", "Room", "hi", 1_000L, fieldId = "f1")
        rec.flush(2_000L)
        rec.onFieldTextObserved("com.example.chat", "ChatApp", "Room", "hello", 3_000L, fieldId = "f1")
        rec.flush(4_000L)
        // Single-character backspace is recorded too, in record-everything mode.
        rec.onFieldTextObserved("com.example.chat", "ChatApp", "Room", "hell", 5_000L, fieldId = "f1")
        rec.flush(6_000L)

        val drafts = events.filter { it.kind == "DRAFT" }.map { it.text }
        assertEquals(listOf("hi", "hello", "hell"), drafts)
        val deleted = events.filter { it.kind == "DELETED" }.map { it.text }
        assertEquals(listOf("o"), deleted)
    }

    @Test
    fun capturesBulkClearAndKeepsLaterTexts() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<String>()
        val rec = makeRecorder(events, recovered)

        rec.onFieldTextObserved("com.twitter.android", "X", "Compose", "Drafting a hot take about keyboards", 1_000L, fieldId = "f1")
        rec.tick(2_500L)
        // User selects all and clears the box
        rec.onFieldTextObserved("com.twitter.android", "X", "Compose", "", 3_000L, fieldId = "f1")

        // Clearing/sending is CLEARED, not DELETED, and never arms restore.
        assertTrue(events.any { it.kind == "CLEARED" && it.text == "Drafting a hot take about keyboards" })
        assertTrue(events.none { it.kind == "DELETED" })
        assertTrue(recovered.isEmpty())
        assertTrue(events.any { it.kind == "DRAFT" && it.text == "Drafting a hot take about keyboards" })

        // 5 minutes later -> the later text is recorded as well
        rec.onFieldTextObserved("com.twitter.android", "X", "Compose", "Fresh thought later", 400_000L, fieldId = "f1")
        rec.flush(401_000L)
        val drafts = events.filter { it.kind == "DRAFT" }
        assertEquals(2, drafts.size)
    }

    @Test
    fun fieldSwitchFlushesAndComposingChurnIsDiscarded() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<String>()
        val rec = makeRecorder(events, recovered)

        // True prefix regrowth (composing/autocorrect reverting to the
        // original text) discards the deletion buffer.
        rec.onFieldTextObserved("com.chat", "Chat", "Room", "hello", 1_000L, fieldId = "f1")
        rec.onFieldTextObserved("com.chat", "Chat", "Room", "hel", 1_500L, fieldId = "f1")
        rec.onFieldTextObserved("com.chat", "Chat", "Room", "hello!", 2_000L, fieldId = "f1")
        rec.flush(3_000L)
        assertTrue(events.none { it.kind == "DELETED" })
        assertTrue(events.any { it.kind == "DRAFT" && it.text == "hello!" })

        // Genuine replacement: delete a word, type a different one. The
        // regrown text does not restart with the pre-deletion text, so the
        // deletion is kept.
        rec.onFieldTextObserved("com.chat", "Chat", "Room", "hello world", 4_000L, fieldId = "f1")
        rec.onFieldTextObserved("com.chat", "Chat", "Room", "hello ", 4_500L, fieldId = "f1")
        rec.onFieldTextObserved("com.chat", "Chat", "Room", "hello there", 5_000L, fieldId = "f1")
        rec.flush(6_000L)
        assertTrue(events.any { it.kind == "DELETED" && it.text == "world" })

        // Genuine deletion in f1 flushes when the field switches to f2.
        rec.onFieldTextObserved("com.chat", "Chat", "Room", "hello brave world", 7_000L, fieldId = "f1")
        rec.onFieldTextObserved("com.chat", "Chat", "Room", "hello ", 7_500L, fieldId = "f1")
        rec.onFieldTextObserved("com.chat", "Chat", "Room", "other field text", 8_000L, fieldId = "f2")
        assertEquals(listOf("world", "brave world"), recovered)
        assertTrue(events.any { it.kind == "DELETED" && it.text == "brave world" })
    }

    @Test
    fun ignoresPasswordFieldsCompletely() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<String>()
        val rec = makeRecorder(events, recovered)

        rec.onFieldTextObserved("com.bank.app", "Bank", "Login", "super-secret-password", 1_000L, isPassword = true)
        rec.onFieldTextObserved("com.bank.app", "Bank", "Login", "", 2_000L, isPassword = true)
        rec.flush(3_000L)

        assertTrue(events.isEmpty())
        assertTrue(recovered.isEmpty())
    }
}
