package com.omacom.omawrite.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContentArrayTypeFilterTest {
    private fun stateAfter(vararg lines: String): AiClient.StreamState {
        val state = AiClient.StreamState()
        lines.forEach { AiClient.processStreamLine(it, state) }
        return state
    }

    private fun dataLine(payload: String): String = "data: $payload"

    private fun deltaState(deltaJson: String): AiClient.StreamState =
        stateAfter(dataLine("""{"choices":[{"delta":$deltaJson}]}"""))

    @Test
    fun thinkingPartBeforeTextPartIsFilteredFromDeltaContentArray() {
        val state = deltaState(
            """{"content":[{"type":"thinking","text":"LEAK"},{"type":"text","text":"keep"}]}""",
        )
        assertEquals("keep", state.rawText)
        assertTrue(state.sawDataPayload)
    }

    @Test
    fun processStreamPayloadFiltersThinkingPartFromDeltaContentArray() {
        val state = AiClient.StreamState()
        AiClient.processStreamPayload(
            """{"choices":[{"delta":{"content":""" +
                """[{"type":"thinking","text":"LEAK"},{"type":"text","text":"keep"}]}}]}""",
            state,
            fromDataLine = true,
        )
        assertEquals("keep", state.rawText)
        assertTrue(state.sawDataPayload)
        assertFalse(state.done)
    }

    @Test
    fun thinkingPartsBetweenTextPartsAreFiltered() {
        val state = deltaState(
            """{"content":[{"type":"text","text":"keep"},""" +
                """{"type":"thinking","text":"LEAK"},{"type":"text","text":" this"}]}""",
        )
        assertEquals("keep this", state.rawText)
    }

    @Test
    fun reasoningTypePartIsFilteredLikeThinking() {
        val state = deltaState(
            """{"content":[{"type":"reasoning","text":"LEAK"},{"type":"text","text":"keep"}]}""",
        )
        assertEquals("keep", state.rawText)
    }

    @Test
    fun untypedTextPartKeepsLegacyBehaviour() {
        // PC appendStreamContentArray: only a present non-"text" type is
        // skipped; parts without a type still contribute their text.
        val state = deltaState(
            """{"content":[{"type":"thinking","text":"LEAK"},{"text":"keep"}]}""",
        )
        assertEquals("keep", state.rawText)
    }
}
