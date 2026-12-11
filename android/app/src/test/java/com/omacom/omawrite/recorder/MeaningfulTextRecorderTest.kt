package com.omacom.omawrite.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MeaningfulTextRecorderTest {
    private data class Recorded(val kind: String, val session: String, val app: String, val text: String)

    private fun makeRecorder(events: MutableList<Recorded>, recovered: MutableList<String>): MeaningfulTextRecorder {
        return MeaningfulTextRecorder(
            sink = object : VaultSink {
                override fun onUpsertDraft(
                    sessionKey: String,
                    appPackage: String,
                    appLabel: String,
                    screenTitle: String,
                    text: String,
                    timestampMs: Long,
                ) {
                    events.removeAll { it.kind == "DRAFT" && it.session == sessionKey }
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
            },
            onRecoverableDelete = { recovered += it },
        )
    }

    @Test
    fun coalescesTypingIntoSingleSessionDraftAndCapturesDeletedParagraph() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<String>()
        val rec = makeRecorder(events, recovered)

        rec.onContextChanged("com.whatsapp", "WhatsApp", "Chat", 1_000L)
        rec.onKeyboardCommitted("Hey I wanted to tell you", 1_100L)
        rec.onKeyboardCommitted("Hey I wanted to tell you something important", 1_400L)

        // User backspaces "something important" word by word
        rec.onKeyboardDeleted("important", "Hey I wanted to tell you something ", 2_000L)
        rec.onKeyboardDeleted("something ", "Hey I wanted to tell you ", 2_200L)

        // User starts typing something else -> deleted phrase is flushed cleanly
        rec.onKeyboardCommitted("Hey I wanted to tell you never mind", 3_000L)

        val deleted = events.filter { it.kind == "DELETED" }
        assertEquals(1, deleted.size)
        assertEquals("something important", deleted.first().text)
        assertEquals(listOf("something important"), recovered)

        val drafts = events.filter { it.kind == "DRAFT" }
        assertEquals(1, drafts.size)
        assertEquals("Hey I wanted to tell you never mind", drafts.first().text)
    }

    @Test
    fun capturesBulkClearAndSplitsSessionsByTimeAndApp() {
        val events = mutableListOf<Recorded>()
        val recovered = mutableListOf<String>()
        val rec = makeRecorder(events, recovered)

        rec.onFieldTextObserved("com.twitter.android", "X", "Compose", "Drafting a hot take about keyboards", 1_000L)
        // User selects all and clears the box
        rec.onFieldTextObserved("com.twitter.android", "X", "Compose", "", 2_000L)

        assertTrue(events.any { it.kind == "DELETED" && it.text == "Drafting a hot take about keyboards" })

        // 5 minutes later -> starts a fresh session
        rec.onFieldTextObserved("com.twitter.android", "X", "Compose", "Fresh thought later", 400_000L)
        val drafts = events.filter { it.kind == "DRAFT" }
        assertEquals(2, drafts.size)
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
