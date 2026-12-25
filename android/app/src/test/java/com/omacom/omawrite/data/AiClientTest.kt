package com.omacom.omawrite.data

import org.junit.Assert.assertEquals
import org.junit.Test

class AiClientTest {
    @Test
    fun buildUserContentSplitsAtCursor() {
        assertEquals(
            "Complete at <CURSOR>:\nhello <CURSOR>world",
            AiClient.buildUserContent("hello ", "world"),
        )
        assertEquals(
            "Complete at <CURSOR>:\n<CURSOR>tail",
            AiClient.buildUserContent("", "tail"),
        )
        assertEquals(
            "Complete at <CURSOR>:\nhead<CURSOR>",
            AiClient.buildUserContent("head", ""),
        )
    }

    @Test
    fun resolveReasoningEffortPrecedence() {
        assertEquals("", AiClient.resolveReasoningEffort("none", "low"))
        assertEquals("high", AiClient.resolveReasoningEffort("high", "low"))
        assertEquals("xhigh", AiClient.resolveReasoningEffort("xhigh", "low"))
        assertEquals("minimal", AiClient.resolveReasoningEffort("auto", "minimal"))
        assertEquals("", AiClient.resolveReasoningEffort("auto", ""))
        assertEquals("low", AiClient.resolveReasoningEffort("bogus", "low"))
    }

    @Test
    fun modelsCacheFreshnessUsesAgeBoundaryAndRejectsUnsetOrFuture() {
        val maxAge = AiClient.MODELS_CACHE_MAX_AGE_MS
        val now = 10 * maxAge
        assertEquals(false, AiClient.isModelsCacheFresh(0L, now))
        assertEquals(false, AiClient.isModelsCacheFresh(-1L, now))
        assertEquals(true, AiClient.isModelsCacheFresh(now, now))
        assertEquals(true, AiClient.isModelsCacheFresh(now - maxAge + 1, now))
        assertEquals(false, AiClient.isModelsCacheFresh(now - maxAge, now))
        assertEquals(false, AiClient.isModelsCacheFresh(now + 1, now))
    }
}
