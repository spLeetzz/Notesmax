package com.omacom.omawrite.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiClientSanitizeParityTest {
    // PC AiCompleter::sanitizeSuggestion parity (aicompleter.cpp):
    // cap to one sentence, 240-char cap with last-space backtrack, and
    // '_' counting as a word character for overlap boundaries.

    @Test
    fun sentenceCapKeepsOnlyFirstSentence() {
        assertEquals(
            "going to the store.",
            AiClient.sanitizeSuggestion(
                "<think>hmm</think> going to the store. Then we walked home.",
                "I was ",
                "",
            ),
        )
        assertEquals(
            "First sentence here.",
            AiClient.sanitizeSuggestion(
                "First sentence here. Second sentence follows.",
                "Say ",
                "",
            ),
        )
    }

    @Test
    fun sentenceCapAppliesToExclamationAndQuestionTerminators() {
        assertEquals(
            "Stop now!",
            AiClient.sanitizeSuggestion("Stop now! Go on to the next part.", "Say ", ""),
        )
        assertEquals(
            "Is this ready?",
            AiClient.sanitizeSuggestion("Is this ready? Yes it is ready now.", "Say ", ""),
        )
    }

    @Test
    fun decimalPointIsNotASentenceSplit() {
        // The '.' in "3.5" is followed by a digit, so the cap lands on the
        // real sentence end instead of cutting the suggestion to "3.".
        assertEquals(
            "3.5 is the value.",
            AiClient.sanitizeSuggestion("3.5 is the value. Then we continue.", "Say ", ""),
        )
        assertEquals(
            "The rate is 3.5 percent today.",
            AiClient.sanitizeSuggestion(
                "The rate is 3.5 percent today. Tomorrow it changes.",
                "Say ",
                "",
            ),
        )
    }

    @Test
    fun ellipsisIsNotASentenceSplit() {
        // Dots inside "..." never split (followed by '.' or preceded by '.'
        // with wordLen < 3); the cap lands after "home.".
        assertEquals(
            "Wait... then we walked home.",
            AiClient.sanitizeSuggestion(
                "Wait... then we walked home. Next sentence follows.",
                "Say ",
                "",
            ),
        )
    }

    @Test
    fun over240CharsBacktracksToLastSpaceWithin240() {
        // take(240) would end mid-word ("...a " + 9 b's); PC backtracks to
        // the last space at or before 240 (index 230 here).
        val raw = "a".repeat(230) + " " + "b".repeat(50)
        val cleaned = AiClient.sanitizeSuggestion(raw, "Say ", "")
        assertEquals("a".repeat(230), cleaned)
        assertEquals(230, cleaned.length)
        assertTrue(cleaned.length <= 240)
        assertFalse(cleaned.endsWith(" "))
        assertFalse(cleaned.contains("b"))
    }

    @Test
    fun over240CharWordSequenceBacktracksToWordBoundary() {
        // 240 chars cut the 35th "abcdef" after "ab"; backtrack drops the
        // partial word entirely, ending at the previous complete word.
        val raw = "abcdef ".repeat(40)
        val cleaned = AiClient.sanitizeSuggestion(raw, "Say ", "")
        assertEquals("abcdef ".repeat(33) + "abcdef", cleaned)
        assertEquals(237, cleaned.length)
        assertTrue(cleaned.length <= 240)
        assertTrue(cleaned.endsWith("abcdef"))
        assertFalse(cleaned.endsWith(" "))
    }

    @Test
    fun underscoreCountsAsWordCharForPrefixOverlapBoundary() {
        // In "hello_world" the overlap "world" starts right after '_'.
        // PC isWordChar('_') is true, so that start is mid-word, not a
        // boundary, and the echoed-prefix strip must not eat "world".
        assertEquals(
            "worldpeace is wide",
            AiClient.sanitizeSuggestion("worldpeace is wide", "hello_world", ""),
        )
        // Control: with a space before "world" it is a real boundary and
        // the echoed prefix tail is still stripped.
        assertEquals(
            "peace is wide",
            AiClient.sanitizeSuggestion("worldpeace is wide", "hello_ world", ""),
        )
    }
}
