package com.omacom.omawrite.sync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class ClipboardLimitsTest {

    @Test
    fun readCappedReturnsDataWithinLimit() {
        val bytes = ByteArray(1024) { it.toByte() }
        val outcome = ClipboardLimits.readCapped(ByteArrayInputStream(bytes), 1024)
        assertTrue(outcome is ClipboardLimits.ReadOutcome.Data)
        assertArrayEquals(bytes, (outcome as ClipboardLimits.ReadOutcome.Data).bytes)
    }

    @Test
    fun readCappedFlagsOversizedWithoutBufferingAll() {
        val bytes = ByteArray(2048) { 1 }
        val outcome = ClipboardLimits.readCapped(ByteArrayInputStream(bytes), 1024)
        assertEquals(ClipboardLimits.ReadOutcome.Oversized, outcome)
    }

    @Test
    fun readCappedFlagsEmptyInput() {
        val outcome = ClipboardLimits.readCapped(ByteArrayInputStream(ByteArray(0)), 1024)
        assertEquals(ClipboardLimits.ReadOutcome.Empty, outcome)
    }

    @Test
    fun base64DecodedByteLengthMatchesDecodedForms() {
        assertEquals(0L, ClipboardLimits.base64DecodedByteLength(""))
        assertEquals(1L, ClipboardLimits.base64DecodedByteLength("YQ=="))
        assertEquals(2L, ClipboardLimits.base64DecodedByteLength("YWI="))
        assertEquals(3L, ClipboardLimits.base64DecodedByteLength("YWJj"))
        assertEquals(4L, ClipboardLimits.base64DecodedByteLength("YWJjZA=="))
        // 12 MiB image base64-encodes to 16 MiB of base64 text.
        val b64Len = ((12 * 1024 * 1024 + 2) / 3) * 4
        val estimate = ClipboardLimits.base64DecodedByteLength("A".repeat(b64Len))
        assertTrue(estimate in (12L * 1024 * 1024 - 2)..(12L * 1024 * 1024))
    }
}
