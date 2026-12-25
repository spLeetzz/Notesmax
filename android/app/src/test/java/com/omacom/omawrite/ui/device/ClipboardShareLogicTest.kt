package com.omacom.omawrite.ui.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM unit tests for the Clipboard / Share / Ping pure logic. */
class ClipboardShareLogicTest {

    @Test
    fun parsesLatestTextClip() {
        val clip = ClipboardShareLogic.parseLatestClip(
            """{"changed":true,"item":{"kind":"text","mime":"text/plain","text":"hello  world\nline","sha256":"abc123","sourceDevice":"Pixel","updatedAtMs":1766700000000}}""",
        )
        assertNotNull(clip)
        assertEquals("text", clip!!.kind)
        assertEquals("hello  world\nline", clip.text)
        assertEquals("abc123", clip.sha256)
        assertEquals("Pixel", clip.sourceDevice)
        assertEquals(1766700000000L, clip.updatedAtMs)
        assertFalse(clip.isImage)
        assertEquals("hello world line", clip.preview())
    }

    @Test
    fun parsesLatestImageClipWithoutRequiringText() {
        val clip = ClipboardShareLogic.parseLatestClip(
            """{"changed":true,"item":{"kind":"image","mime":"image/png","dataBase64":"AAAA","sha256":"img","updatedAtMs":5}}""",
        )
        assertNotNull(clip)
        assertTrue(clip!!.isImage)
        assertEquals("", clip.text)
        assertEquals("Image · image/png", clip.preview())
    }

    @Test
    fun returnsNullWhenNothingChangedOrMalformed() {
        assertNull(ClipboardShareLogic.parseLatestClip(null))
        assertNull(ClipboardShareLogic.parseLatestClip(""))
        assertNull(ClipboardShareLogic.parseLatestClip("not json"))
        assertNull(ClipboardShareLogic.parseLatestClip("""{"changed":false,"item":{"kind":"text","text":"x"}}"""))
        assertNull(ClipboardShareLogic.parseLatestClip("""{"changed":true,"item":null}"""))
        assertNull(ClipboardShareLogic.parseLatestClip("""{"changed":true,"item":{"kind":"video","text":"x"}}"""))
        assertNull(ClipboardShareLogic.parseLatestClip("""{"changed":true}"""))
    }

    @Test
    fun previewTruncatesLongText() {
        val long = "a".repeat(200)
        val clip = LatestClip(kind = "text", mime = "text/plain", text = long, sha256 = "", sourceDevice = "", updatedAtMs = 0L)
        val preview = clip.preview(20)
        assertEquals(20, preview.length)
        assertTrue(preview.endsWith("…"))
    }

    @Test
    fun clipSubtitleFallsBackToActionText() {
        assertEquals("Send phone clipboard to PC", ClipboardShareLogic.clipSubtitle(null))
        val clip = LatestClip(kind = "text", mime = "text/plain", text = " copied note ", sha256 = "", sourceDevice = "", updatedAtMs = 0L)
        assertEquals("copied note", ClipboardShareLogic.clipSubtitle(clip))
    }

    @Test
    fun formatsClipAge() {
        val now = 1_000_000_000L
        assertEquals("", ClipboardShareLogic.clipAge(0L, now))
        assertEquals("just now", ClipboardShareLogic.clipAge(now - 4_000L, now))
        assertEquals("42s ago", ClipboardShareLogic.clipAge(now - 42_000L, now))
        assertEquals("5m ago", ClipboardShareLogic.clipAge(now - 5 * 60_000L, now))
        assertEquals("3h ago", ClipboardShareLogic.clipAge(now - 3 * 3_600_000L, now))
        assertEquals("2d ago", ClipboardShareLogic.clipAge(now - 2 * 86_400_000L, now))
        // Clock skew never renders a negative age.
        assertEquals("just now", ClipboardShareLogic.clipAge(now + 5_000L, now))
    }

    @Test
    fun recognisesUrls() {
        assertTrue(ClipboardShareLogic.isUrl("https://example.com"))
        assertTrue(ClipboardShareLogic.isUrl("http://192.168.1.10:47821/page"))
        assertTrue(ClipboardShareLogic.isUrl("HTTPS://Example.COM/path?q=1#top"))
        assertFalse(ClipboardShareLogic.isUrl("example.com"))
        assertFalse(ClipboardShareLogic.isUrl("https://"))
        assertFalse(ClipboardShareLogic.isUrl("https://localhost:47821"))
        assertFalse(ClipboardShareLogic.isUrl("https://example.com/has space"))
        assertFalse(ClipboardShareLogic.isUrl("see https://example.com"))
        assertFalse(ClipboardShareLogic.isUrl("just some text"))
    }

    @Test
    fun classifiesShareInput() {
        assertEquals(ShareInput.Empty, ClipboardShareLogic.classifyShare(""))
        assertEquals(ShareInput.Empty, ClipboardShareLogic.classifyShare("   \n\t "))
        assertEquals(ShareInput.TooLong, ClipboardShareLogic.classifyShare("x".repeat(8 * 1024 + 1)))

        val url = ClipboardShareLogic.classifyShare("  https://example.com/doc  ")
        assertTrue(url is ShareInput.Ready)
        url as ShareInput.Ready
        assertEquals("url", url.kind)
        assertEquals("https://example.com/doc", url.text)

        val text = ClipboardShareLogic.classifyShare("buy milk\nand eggs")
        assertTrue(text is ShareInput.Ready)
        text as ShareInput.Ready
        assertEquals("text", text.kind)
        assertEquals("buy milk\nand eggs", text.text)
    }

    @Test
    fun shareBoundaryIsEightKilobytes() {
        val exactly = "a".repeat(8 * 1024)
        assertTrue(ClipboardShareLogic.classifyShare(exactly) is ShareInput.Ready)
        // Multi-byte characters count by UTF-8 bytes, not chars.
        assertTrue(ClipboardShareLogic.classifyShare("é".repeat(4097)) is ShareInput.TooLong)
    }

    @Test
    fun statusMessages() {
        assertEquals("Sent to your PC", ClipboardShareLogic.pushStatusMessage(PushOutcome.PUSHED))
        assertEquals("Already on your PC", ClipboardShareLogic.pushStatusMessage(PushOutcome.ALREADY_SYNCED))
        assertTrue(ClipboardShareLogic.pushStatusMessage(PushOutcome.SKIPPED).contains("Nothing to send"))
        assertTrue(ClipboardShareLogic.pushStatusMessage(PushOutcome.FAILED).contains("Couldn't send"))
        assertEquals("Sent to your PC", ClipboardShareLogic.shareStatusMessage(true))
        assertTrue(ClipboardShareLogic.shareStatusMessage(false).startsWith("Couldn't send"))
        assertTrue(ClipboardShareLogic.pingStatusMessage(true).startsWith("Ping sent"))
        assertTrue(ClipboardShareLogic.pingStatusMessage(false).startsWith("Couldn't reach"))
    }

    @Test
    fun baseCandidatesTrimDedupesAndKeepsOrder() {
        assertEquals(
            listOf("http://192.168.1.10:47821", "http://10.0.0.5:47821"),
            ClipboardShareLogic.baseCandidates(
                listOf(" http://192.168.1.10:47821/ ", "", "http://10.0.0.5:47821", "http://192.168.1.10:47821"),
            ),
        )
        assertTrue(ClipboardShareLogic.baseCandidates(emptyList()).isEmpty())
    }
}
