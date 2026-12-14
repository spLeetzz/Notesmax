package com.omacom.omawrite.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiClientStreamingTest {
    private fun stateAfter(vararg lines: String): AiClient.StreamState {
        val state = AiClient.StreamState()
        lines.forEach { AiClient.processStreamLine(it, state) }
        return state
    }

    private fun dataLine(payload: String): String = "data: $payload"

    private fun deltaState(deltaJson: String): AiClient.StreamState =
        stateAfter(dataLine("""{"choices":[{"delta":$deltaJson}]}"""))

    // ---- processStreamLine / StreamState ---------------------------------

    @Test
    fun contentSplitAcrossCompleteDataLinesConcatenates() {
        val state = stateAfter(
            dataLine("""{"choices":[{"delta":{"content":"hel"}}]}"""),
            dataLine("""{"choices":[{"delta":{"content":"lo "}}]}"""),
            dataLine("""{"choices":[{"delta":{"content":"world"}}]}"""),
        )
        assertEquals("hello world", state.rawText)
        assertTrue(state.sawDataPayload)
        assertFalse(state.done)
        assertEquals("", state.errorMessage)

        AiClient.processStreamLine("data: [DONE]", state)
        assertTrue(state.done)
        assertTrue(state.sawDataPayload)
        assertEquals("hello world", state.rawText)
    }

    @Test
    fun singleDataLineSplitMidPayloadAcrossCallsIsNotBuffered() {
        // processStreamLine has no reassembly buffer: a payload cut in half
        // fails JSON parsing on the first call and the remainder line is not
        // a data:/{ line on the second. Production relies on readLine()
        // delivering whole lines, so this pins the current contract.
        val state = AiClient.StreamState()
        AiClient.processStreamLine("data: {\"choices\":[{\"delta\":{\"content\":\"hel", state)
        AiClient.processStreamLine("lo\"}}]}", state)
        assertEquals("", state.rawText)
        assertFalse(state.sawDataPayload)
        assertFalse(state.done)
    }

    @Test
    fun doneMarkerSetsDoneAndSawDataPayload() {
        val state = stateAfter("data:   [DONE]  ")
        assertTrue(state.done)
        assertTrue(state.sawDataPayload)
        assertEquals("", state.rawText)

        val noSpace = stateAfter("data:[DONE]")
        assertTrue(noSpace.done)
        assertTrue(noSpace.sawDataPayload)
    }

    @Test
    fun bareDoneLineIsIgnoredAtLineLevelButHonouredByPayloadApi() {
        val viaLine = stateAfter("[DONE]")
        assertFalse(viaLine.done)
        assertFalse(viaLine.sawDataPayload)

        val viaPayload = AiClient.StreamState()
        AiClient.processStreamPayload("[DONE]", viaPayload, fromDataLine = false)
        assertTrue(viaPayload.done)
        assertFalse(viaPayload.sawDataPayload)
    }

    @Test
    fun commentBlankAndEventLinesAreIgnored() {
        val state = stateAfter(
            ": keep-alive",
            ":",
            "",
            "   ",
            "event: message",
            "id: 42",
            "retry: 100",
            "event: done",
            "data",
            "garbage line",
        )
        assertEquals("", state.rawText)
        assertFalse(state.sawDataPayload)
        assertFalse(state.done)
        assertEquals("", state.errorMessage)
    }

    @Test
    fun bareJsonNdjsonIsToleratedWithoutSawDataPayload() {
        val state = stateAfter(
            """{"choices":[{"delta":{"content":"nd "}}]}""",
            """   {"choices":[{"delta":{"content":"json"}}]}""",
        )
        assertEquals("nd json", state.rawText)
        assertFalse(state.sawDataPayload)
        assertFalse(state.done)
    }

    @Test
    fun deltaContentArrayPartsConcatenateTextFieldsOnly() {
        val state = deltaState(
            """{"content":[{"type":"text","text":"hel"},{"type":"text","text":"lo"},""" +
                """{"type":"other","text":"!? "},{"text":"?"},{"nope":1},"plain",42]}""",
        )
        // Type-filter parity (PC appendStreamContentArray): a present
        // non-"text" type such as "other" is skipped; untyped text parts stay.
        assertEquals("hello?", state.rawText)
        assertTrue(state.sawDataPayload)
    }

    @Test
    fun deltaContentArrayPartsIgnoreContentField() {
        // Array parts are read via their "text" field only, never "content".
        val state = deltaState("""{"content":[{"content":"ignored"},{"text":"kept"}]}""")
        assertEquals("kept", state.rawText)
    }

    @Test
    fun reasoningContentIsNeverRead() {
        val state = stateAfter(
            dataLine("""{"choices":[{"delta":{"reasoning_content":"secret thought","content":"visible"}}]}"""),
            dataLine("""{"choices":[{"delta":{"reasoning_content":"more secret"}}]}"""),
            dataLine("""{"choices":[{"reasoning_content":"secret","delta":{"content":"!"}}]}"""),
        )
        assertEquals("visible!", state.rawText)
        assertTrue(state.sawDataPayload)
        assertEquals("", state.errorMessage)
    }

    @Test
    fun midStreamErrorIsRecordedFirstWins() {
        val state = stateAfter(
            dataLine("""{"error":{"message":" first boom "}}"""),
            dataLine("""{"error":{"message":"second boom"}}"""),
            dataLine("""{"error":"third boom"}"""),
        )
        assertEquals("first boom", state.errorMessage)
        assertEquals("", state.rawText)
        // A parsed object from a data: line sets sawDataPayload before the
        // error check, even when the payload is error-only.
        assertTrue(state.sawDataPayload)
    }

    @Test
    fun errorMessageForms() {
        assertEquals(
            "Completion error.",
            stateAfter(dataLine("""{"error":{"message":""}}""")).errorMessage,
        )
        assertEquals(
            "Completion error.",
            stateAfter(dataLine("""{"error":{"message":"   "}}""")).errorMessage,
        )
        assertEquals(
            "Completion error.",
            stateAfter(dataLine("""{"error":{}}""")).errorMessage,
        )
        assertEquals(
            "plain failure",
            stateAfter(dataLine("""{"error":" plain failure "}""")).errorMessage,
        )
        // Whitespace string errors and non-string/object errors record nothing.
        val blankString = stateAfter(dataLine("""{"error":"   "}"""))
        assertEquals("", blankString.errorMessage)
        assertTrue(blankString.sawDataPayload)
        assertEquals(
            "",
            stateAfter(dataLine("""{"error":123}""")).errorMessage,
        )
    }

    @Test
    fun errorNullFallsThroughToChoicesAndErrorWithChoicesWinsWithinPayload() {
        val nullError = stateAfter(
            dataLine("""{"error":null,"choices":[{"delta":{"content":"ok"}}]}"""),
        )
        assertEquals("ok", nullError.rawText)
        assertEquals("", nullError.errorMessage)

        // Error present in the same payload: content in that payload is not
        // appended, because the error return happens before choices parsing.
        val errorAndChoices = stateAfter(
            dataLine("""{"error":{"message":"e"},"choices":[{"delta":{"content":"nope"}}]}"""),
        )
        assertEquals("", errorAndChoices.rawText)
        assertEquals("e", errorAndChoices.errorMessage)
    }

    @Test
    fun errorAfterContentKeepsAccumulatedRawText() {
        val state = stateAfter(
            dataLine("""{"choices":[{"delta":{"content":"hello"}}]}"""),
            dataLine("""{"error":{"message":"late failure"}}"""),
            dataLine("""{"choices":[{"delta":{"content":" world"}}]}"""),
        )
        // Content already streamed wins: requestSuggestion only takes its
        // error branch when the raw text is empty, and later chunks still
        // append. extractCompletionText is for non-streamed JSON bodies,
        // not for this accumulator, so plain text extracts to "".
        assertEquals("hello world", state.rawText)
        assertEquals("late failure", state.errorMessage)
        assertEquals("", AiClient.extractCompletionText(state.rawText))
    }

    @Test
    fun chunkTextPrecedenceDeltaContentThenDeltaTextThenChoiceTextThenMessage() {
        val all = stateAfter(
            dataLine(
                """{"choices":[{"delta":{"content":"A","text":"B"},""" +
                    """"text":"C","message":{"content":"D"}}]}""",
            ),
        )
        assertEquals("A", all.rawText)

        val deltaText = stateAfter(
            dataLine(
                """{"choices":[{"delta":{"text":"B"},"text":"C","message":{"content":"D"}}]}""",
            ),
        )
        assertEquals("B", deltaText.rawText)

        val choiceText = stateAfter(
            dataLine("""{"choices":[{"text":"C","message":{"content":"D"}}]}"""),
        )
        assertEquals("C", choiceText.rawText)

        val messageOnly = stateAfter(
            dataLine("""{"choices":[{"message":{"content":"D"}}]}"""),
        )
        assertEquals("D", messageOnly.rawText)
    }

    @Test
    fun handledEmptyDeltaContentBlocksFallbacksButNonStringContentDoesNot() {
        // delta.content "" is handled (non-null) and blocks delta.text.
        assertEquals(
            "",
            deltaState("""{"content":"","text":"B"}""").rawText,
        )
        // Empty array likewise returns "" and blocks choice.text below.
        val emptyArray = stateAfter(
            dataLine("""{"choices":[{"delta":{"content":[]},"text":"C"}]}"""),
        )
        assertEquals("", emptyArray.rawText)
        assertTrue(emptyArray.sawDataPayload)
        // Non-string/non-array content falls through to delta.text.
        assertEquals(
            "B",
            deltaState("""{"content":42,"text":"B"}""").rawText,
        )
        assertEquals(
            "B",
            deltaState("""{"content":null,"text":"B"}""").rawText,
        )
    }

    @Test
    fun invalidOrEmptyPayloadsDoNotSetSawDataPayload() {
        assertFalse(stateAfter("data: not-json").sawDataPayload)
        assertFalse(stateAfter("data: ").sawDataPayload)
        assertFalse(stateAfter("data:").sawDataPayload)
        assertFalse(stateAfter("data: [1,2]").sawDataPayload)
        // Uppercase prefix is not recognised; leading space before data: is not.
        assertFalse(
            stateAfter("""DATA: {"choices":[{"delta":{"content":"x"}}]}""").sawDataPayload,
        )
        assertEquals(
            "",
            stateAfter("""DATA: {"choices":[{"delta":{"content":"x"}}]}""").rawText,
        )
        assertEquals(
            "",
            stateAfter(""" data: {"choices":[{"delta":{"content":"x"}}]}""").rawText,
        )
    }

    @Test
    fun parsedEmptyPayloadsSetSawDataPayloadWithoutContent() {
        val emptyObject = stateAfter("data: {}")
        assertTrue(emptyObject.sawDataPayload)
        assertEquals("", emptyObject.rawText)

        val emptyChoices = stateAfter(dataLine("""{"choices":[]}"""))
        assertTrue(emptyChoices.sawDataPayload)
        assertEquals("", emptyChoices.rawText)

        val nonObjectChoice = stateAfter(dataLine("""{"choices":["x"]}"""))
        assertTrue(nonObjectChoice.sawDataPayload)
        assertEquals("", nonObjectChoice.rawText)

        val tight = stateAfter("""data:{"choices":[{"delta":{"content":"tight"}}]}""")
        assertTrue(tight.sawDataPayload)
        assertEquals("tight", tight.rawText)
    }

    @Test
    fun processStreamPayloadFromDataLineFlagControlsSawDataPayload() {
        val bare = AiClient.StreamState()
        AiClient.processStreamPayload(
            """{"choices":[{"delta":{"content":"bare"}}]}""",
            bare,
            fromDataLine = false,
        )
        assertEquals("bare", bare.rawText)
        assertFalse(bare.sawDataPayload)

        val fromData = AiClient.StreamState()
        AiClient.processStreamPayload(
            """{"choices":[{"delta":{"content":"bare"}}]}""",
            fromData,
            fromDataLine = true,
        )
        assertTrue(fromData.sawDataPayload)

        val invalid = AiClient.StreamState()
        AiClient.processStreamPayload("not json", invalid, fromDataLine = true)
        assertFalse(invalid.sawDataPayload)
        assertFalse(invalid.done)
    }

    // ---- streamingPreviewRaw ----------------------------------------------

    @Test
    fun streamingPreviewRawTruncatesAtUnclosedThink() {
        assertEquals("hello ", AiClient.streamingPreviewRaw("hello <think>secret reasoning"))
        assertEquals("", AiClient.streamingPreviewRaw("<think>only reasoning"))
        assertEquals(
            "a <think>x</think> b ",
            AiClient.streamingPreviewRaw("a <think>x</think> b <think>y"),
        )
        assertEquals("hi ", AiClient.streamingPreviewRaw("hi <THINK>secret"))
        assertEquals("a ", AiClient.streamingPreviewRaw("a <think>"))
    }

    @Test
    fun streamingPreviewRawHoldsBackSplitThinkTags() {
        assertEquals("hello ", AiClient.streamingPreviewRaw("hello <thi"))
        assertEquals("hello ", AiClient.streamingPreviewRaw("hello <t"))
        assertEquals("hello ", AiClient.streamingPreviewRaw("hello <"))
        assertEquals("hello ", AiClient.streamingPreviewRaw("hello </thi"))
        assertEquals("hello ", AiClient.streamingPreviewRaw("hello </think"))
        assertEquals("hello ", AiClient.streamingPreviewRaw("hello <THI"))
        // Split closing tag is held back, then the still-open think truncates.
        assertEquals("a ", AiClient.streamingPreviewRaw("a <think>reason</thi"))
        assertEquals("a ", AiClient.streamingPreviewRaw("a <think>reason</think"))
    }

    @Test
    fun streamingPreviewRawPassesThroughNormalAndClosedThinkText() {
        assertEquals("hello world", AiClient.streamingPreviewRaw("hello world"))
        assertEquals("", AiClient.streamingPreviewRaw(""))
        assertEquals("a < b and c <3 d", AiClient.streamingPreviewRaw("a < b and c <3 d"))
        assertEquals("I think so", AiClient.streamingPreviewRaw("I think so"))
        assertEquals(
            "closed <think>reasoning</think> visible",
            AiClient.streamingPreviewRaw("closed <think>reasoning</think> visible"),
        )
        assertEquals("trailing </think>", AiClient.streamingPreviewRaw("trailing </think>"))
    }

    // ---- updatedAutoLatencyLimited -----------------------------------------

    @Test
    fun latencyLatchSetsAboveLimit() {
        assertEquals(1500L, AiClient.LATENCY_LIMIT_MS)
        assertTrue(AiClient.updatedAutoLatencyLimited(false, 1501L, false, true, false))
        assertTrue(AiClient.updatedAutoLatencyLimited(false, 1501L, true, true, false))
        assertTrue(AiClient.updatedAutoLatencyLimited(false, 2000L, false, false, false))
        assertTrue(AiClient.updatedAutoLatencyLimited(true, 1501L, false, false, true))
    }

    @Test
    fun latencyLatchManualOrRetryFastSuccessClears() {
        assertFalse(AiClient.updatedAutoLatencyLimited(true, 1499L, manual = true, success = true, isRetry = false))
        assertFalse(AiClient.updatedAutoLatencyLimited(true, 1499L, manual = false, success = true, isRetry = true))
        assertFalse(AiClient.updatedAutoLatencyLimited(true, 0L, manual = true, success = true, isRetry = false))
        assertFalse(AiClient.updatedAutoLatencyLimited(true, 1499L, manual = true, success = true, isRetry = true))
    }

    @Test
    fun latencyLatchAutoFastSuccessAndFastFailuresDoNotClear() {
        // Auto (non-manual, non-retry) fast success leaves the latch alone.
        assertTrue(AiClient.updatedAutoLatencyLimited(true, 1499L, manual = false, success = true, isRetry = false))
        assertFalse(AiClient.updatedAutoLatencyLimited(false, 1499L, manual = false, success = true, isRetry = false))
        // Manual/retry clears require success.
        assertTrue(AiClient.updatedAutoLatencyLimited(true, 1499L, manual = true, success = false, isRetry = false))
        assertTrue(AiClient.updatedAutoLatencyLimited(true, 1499L, manual = false, success = false, isRetry = true))
        assertTrue(AiClient.updatedAutoLatencyLimited(true, 1499L, manual = false, success = false, isRetry = false))
    }

    @Test
    fun latencyLatchExactlyAtLimitIsUnchangedBothWays() {
        for (current in listOf(true, false)) {
            assertEquals(
                current,
                AiClient.updatedAutoLatencyLimited(current, 1500L, manual = true, success = true, isRetry = false),
            )
            assertEquals(
                current,
                AiClient.updatedAutoLatencyLimited(current, 1500L, manual = false, success = true, isRetry = false),
            )
            assertEquals(
                current,
                AiClient.updatedAutoLatencyLimited(current, 1500L, manual = false, success = true, isRetry = true),
            )
            assertEquals(
                current,
                AiClient.updatedAutoLatencyLimited(current, 1500L, manual = true, success = false, isRetry = false),
            )
        }
    }

    // ---- retry gating -------------------------------------------------------

    @Test
    fun mentionsReasoningEffortIsCaseSensitiveSubstring() {
        assertTrue(AiClient.mentionsReasoningEffort("bad reasoning_effort value"))
        assertTrue(AiClient.mentionsReasoningEffort("xreasoning_efforty"))
        assertFalse(AiClient.mentionsReasoningEffort("Reasoning_Effort"))
        assertFalse(AiClient.mentionsReasoningEffort(""))
        assertFalse(AiClient.mentionsReasoningEffort("reasoning effort"))
    }

    @Test
    fun shouldRetryCleanedEmptyGating() {
        assertTrue(AiClient.shouldRetryCleanedEmpty(allowRetry = true, hadEffort = true))
        assertFalse(AiClient.shouldRetryCleanedEmpty(allowRetry = true, hadEffort = false))
        assertFalse(AiClient.shouldRetryCleanedEmpty(allowRetry = false, hadEffort = true))
        assertFalse(AiClient.shouldRetryCleanedEmpty(allowRetry = false, hadEffort = false))
    }

    @Test
    fun shouldRetryOnHttp400Gating() {
        val effortBody = """{"error":{"message":"reasoning_effort is not supported"}}"""
        assertTrue(AiClient.shouldRetryOnHttp400(400, effortBody, allowRetry = true, hadEffort = true))
        // 400 whose body never mentions reasoning_effort: no retry.
        assertFalse(
            AiClient.shouldRetryOnHttp400(400, """{"error":{"message":"model not found"}}""", true, true),
        )
        // Non-400 statuses never retry, even when the body mentions it.
        assertFalse(AiClient.shouldRetryOnHttp400(401, effortBody, allowRetry = true, hadEffort = true))
        assertFalse(AiClient.shouldRetryOnHttp400(500, effortBody, allowRetry = true, hadEffort = true))
        assertFalse(AiClient.shouldRetryOnHttp400(399, effortBody, allowRetry = true, hadEffort = true))
        // Had no effort to omit, or retry already used: no retry.
        assertFalse(AiClient.shouldRetryOnHttp400(400, effortBody, allowRetry = true, hadEffort = false))
        assertFalse(AiClient.shouldRetryOnHttp400(400, effortBody, allowRetry = false, hadEffort = true))
        // Mention check is case-sensitive.
        assertFalse(AiClient.shouldRetryOnHttp400(400, "Reasoning_Effort", allowRetry = true, hadEffort = true))
    }

    @Test
    fun shouldRetryOnStreamErrorGating() {
        assertTrue(
            AiClient.shouldRetryOnStreamError("reasoning_effort unsupported", allowRetry = true, hadEffort = true),
        )
        assertFalse(
            AiClient.shouldRetryOnStreamError("reasoning_effort unsupported", allowRetry = true, hadEffort = false),
        )
        assertFalse(
            AiClient.shouldRetryOnStreamError("reasoning_effort unsupported", allowRetry = false, hadEffort = true),
        )
        assertFalse(AiClient.shouldRetryOnStreamError("network timeout", allowRetry = true, hadEffort = true))
        assertFalse(AiClient.shouldRetryOnStreamError("", allowRetry = true, hadEffort = true))
    }

    // ---- negativeCacheSignature ----------------------------------------------

    @Test
    fun negativeCacheSignatureFormatAndSamePairEquality() {
        assertEquals(
            "hello \u00006\u0000world",
            AiClient.negativeCacheSignature("hello ", "world"),
        )
        assertEquals("\u00000\u0000", AiClient.negativeCacheSignature("", ""))
        assertEquals(
            AiClient.negativeCacheSignature("some prefix", "some suffix"),
            AiClient.negativeCacheSignature("some prefix", "some suffix"),
        )
        assertEquals(200, AiClient.NEGATIVE_CACHE_PREFIX_CHARS)
        assertEquals(8000, AiClient.NEGATIVE_CACHE_SUFFIX_CHARS)
    }

    @Test
    fun negativeCacheSignatureChangesOnPrefixTailAndSuffixHeadEdits() {
        val base = AiClient.negativeCacheSignature("the quick brown fox", " jumps")
        assertFalse(
            base == AiClient.negativeCacheSignature("the quick brown fix", " jumps"),
        )
        assertFalse(
            base == AiClient.negativeCacheSignature("the quick brown fox", " leaps"),
        )
    }

    @Test
    fun negativeCacheSignatureChangesOnCursorMoveViaEmbeddedPrefixLength() {
        // Same last-200 tail and same suffix; only the embedded full prefix
        // length differs (204 vs 205), so the signature must differ. This is
        // the cursor-move term: moving the cursor right grows prefix.length
        // even when the visible tail is unchanged.
        val prefix204 = "a".repeat(200) + "tail"
        val prefix205 = "a".repeat(201) + "tail"
        assertEquals(prefix204.takeLast(200), prefix205.takeLast(200))
        val sig204 = AiClient.negativeCacheSignature(prefix204, "suf")
        val sig205 = AiClient.negativeCacheSignature(prefix205, "suf")
        assertFalse(sig204 == sig205)
        assertTrue(sig204.contains("\u0000204\u0000"))
        assertTrue(sig205.contains("\u0000205\u0000"))

        // Ordinary cursor move by one character also changes prefix/suffix split.
        assertFalse(
            AiClient.negativeCacheSignature("hello ", "world") ==
                AiClient.negativeCacheSignature("hello w", "orld"),
        )
    }

    @Test
    fun negativeCacheSignatureIgnoresEditsOutsideTailAndSuffixHead() {
        // Same-length edit before the last 200 prefix chars: tail and length
        // are unchanged, so the signature is unchanged (current semantics).
        val prefix1 = "a".repeat(250) + "tail"
        val prefix2 = "b" + "a".repeat(249) + "tail"
        assertEquals(
            AiClient.negativeCacheSignature(prefix1, "suf"),
            AiClient.negativeCacheSignature(prefix2, "suf"),
        )
        // Edit beyond the first 8000 suffix chars is likewise invisible.
        assertEquals(
            AiClient.negativeCacheSignature("pre", "s".repeat(8000) + "A"),
            AiClient.negativeCacheSignature("pre", "s".repeat(8000) + "B"),
        )
    }

    // ---- extractCompletionText ------------------------------------------------

    @Test
    fun extractCompletionTextReadsMessageContentString() {
        assertEquals(
            "hello",
            AiClient.extractCompletionText(
                """{"choices":[{"message":{"content":"hello"},"finish_reason":"stop"}]}""",
            ),
        )
    }

    @Test
    fun extractCompletionTextReadsMessageContentArrayParts() {
        assertEquals(
            "hello",
            AiClient.extractCompletionText(
                """{"choices":[{"message":{"content":""" +
                    """[{"type":"text","text":"hel"},{"text":"lo"},{"nope":1},"str",42]}}]}""",
            ),
        )
        // Parts are read via "text" only (see streaming array handling).
        assertEquals(
            "kept",
            AiClient.extractCompletionText(
                """{"choices":[{"message":{"content":[{"content":"ignored"},{"text":"kept"}]}}]}""",
            ),
        )
    }

    @Test
    fun extractCompletionTextFallsBackToChoiceTextWhenMessageContentAbsentOrNonString() {
        assertEquals(
            "plain text",
            AiClient.extractCompletionText("""{"choices":[{"text":"plain text"}]}"""),
        )
        assertEquals(
            "fallback",
            AiClient.extractCompletionText(
                """{"choices":[{"message":{"role":"assistant"},"text":"fallback"}]}""",
            ),
        )
        assertEquals(
            "fallback",
            AiClient.extractCompletionText(
                """{"choices":[{"message":{"content":42},"text":"fallback"}]}""",
            ),
        )
        assertEquals(
            "fallback",
            AiClient.extractCompletionText(
                """{"choices":[{"message":{"content":null},"text":"fallback"}]}""",
            ),
        )
    }

    @Test
    fun extractCompletionTextEmptyMessageContentBlocksFallbackAndFinishReasonIsIgnored() {
        // finish_reason is never read: a length-truncated body with empty
        // message content returns "" even though choice.text is present,
        // because a present string/array message.content wins outright.
        assertEquals(
            "",
            AiClient.extractCompletionText(
                """{"choices":[{"message":{"content":""},"text":"fallback","finish_reason":"length"}]}""",
            ),
        )
        assertEquals(
            "",
            AiClient.extractCompletionText(
                """{"choices":[{"message":{"content":[]},"text":"fallback","finish_reason":"length"}]}""",
            ),
        )
        // And length bodies with real content are returned untruncated.
        assertEquals(
            "truncated text",
            AiClient.extractCompletionText(
                """{"choices":[{"message":{"content":"truncated text"},"text":"fallback","finish_reason":"length"}]}""",
            ),
        )
        assertEquals(
            "abc",
            AiClient.extractCompletionText(
                """{"choices":[{"text":"abc","finish_reason":"length"}]}""",
            ),
        )
    }

    @Test
    fun extractCompletionTextReturnsEmptyForUnparseableMissingOrErrorOnlyBodies() {
        assertEquals("", AiClient.extractCompletionText(""))
        assertEquals("", AiClient.extractCompletionText("not json"))
        assertEquals("", AiClient.extractCompletionText("{}"))
        assertEquals("", AiClient.extractCompletionText("""{"choices":[]}"""))
        assertEquals("", AiClient.extractCompletionText("""{"choices":["x"]}"""))
        assertEquals("", AiClient.extractCompletionText("""{"error":{"message":"boom"}}"""))
        assertEquals("", AiClient.extractCompletionText("""{"choices":[{"text":42}]}"""))
    }
}
