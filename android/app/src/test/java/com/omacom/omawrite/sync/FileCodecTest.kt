package com.omacom.omawrite.sync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM unit tests for file-transfer helpers and share classification (spec §4.2, §4.5). */
class FileCodecTest {

    @Test
    fun sanitizeNameStripsPathsAndDangerousParts() {
        assertEquals("passwd", FileCodec.sanitizeName("../../etc/passwd"))
        assertEquals("photo.jpg", FileCodec.sanitizeName("DCIM/Camera/photo.jpg"))
        assertEquals("photo.jpg", FileCodec.sanitizeName("C:\\Users\\rani\\photo.jpg"))
        assertEquals("hidden.txt", FileCodec.sanitizeName("...hidden.txt"))
        assertEquals("a_b.txt", FileCodec.sanitizeName("a..b.txt"))
        assertEquals("report.pdf", FileCodec.sanitizeName("report.pdf\u0000"))
        assertEquals("file", FileCodec.sanitizeName(""))
        assertEquals("file", FileCodec.sanitizeName("   "))
    }

    @Test
    fun sanitizeNameCapsUtf8BytesAndKeepsExtension() {
        val long = "a".repeat(400) + ".png"
        val out = FileCodec.sanitizeName(long)
        assertTrue(out.toByteArray(Charsets.UTF_8).size <= FileCodec.MAX_NAME_BYTES)
        assertTrue(out.endsWith(".png"))
    }

    @Test
    fun sanitizeMimeFallsBackForGarbage() {
        assertEquals("image/jpeg", FileCodec.sanitizeMime(" Image/JPEG "))
        assertEquals(FileCodec.DEFAULT_MIME, FileCodec.sanitizeMime("not a mime"))
        assertEquals(FileCodec.DEFAULT_MIME, FileCodec.sanitizeMime(null))
    }

    @Test
    fun parsesValidFileOfferAndRejectsBadOnes() {
        val id = "123e4567-e89b-12d3-a456-426614174000"
        val data = JSONObject()
            .put("id", id)
            .put("name", "holiday.jpg")
            .put("size", 2048L)
            .put("mime", "image/jpeg")
            .put("expiresAtMs", 1766800000000L)
        val parsed = FileCodec.parseOffer(data)
        assertNotNull(parsed)
        val offer = parsed!!
        assertEquals(id, offer.id)
        assertEquals("holiday.jpg", offer.name)
        assertEquals(2048L, offer.size)
        assertEquals("image/jpeg", offer.mime)
        assertEquals(1766800000000L, offer.expiresAtMs)

        assertNull(FileCodec.parseOffer(JSONObject().put("id", "../etc/passwd").put("name", "x").put("size", 1)))
        assertNull(FileCodec.parseOffer(JSONObject().put("id", id).put("name", "x").put("size", -5)))
        assertNull(FileCodec.parseOffer(JSONObject().put("id", id).put("name", "x")))
    }

    @Test
    fun uploadUrlEncodesNameAndMime() {
        val url = FileCodec.uploadUrl("http://192.168.1.10:47821/", "my photo (1).jpg", "image/jpeg")
        assertEquals(
            "http://192.168.1.10:47821/api/files?name=my%20photo%20%281%29.jpg&mime=image%2Fjpeg",
            url,
        )
        assertTrue(url.startsWith("http://192.168.1.10:47821/api/files?"))
        assertEquals("http://pc:47821/api/files/abc", FileCodec.fileUrl("http://pc:47821/", "abc"))
    }

    @Test
    fun decodesXNotesmexNameHeader() {
        assertEquals("photo.jpg", FileCodec.decodeHeaderName("photo.jpg"))
        assertEquals("foto ñ.jpg", FileCodec.decodeHeaderName("foto%20%C3%B1.jpg"))
        assertNull(FileCodec.decodeHeaderName(null))
        assertNull(FileCodec.decodeHeaderName("  "))
    }

    @Test
    fun classifiesShareTextAndUrls() {
        assertEquals("url", ShareTextCodec.classify("https://example.com/page"))
        assertEquals("url", ShareTextCodec.classify("  HTTP://example.com  "))
        assertEquals("text", ShareTextCodec.classify("see https://example.com today"))
        assertEquals("text", ShareTextCodec.classify("example.com"))
        assertEquals("text", ShareTextCodec.classify("ftp://example.com/file"))
        assertEquals("text", ShareTextCodec.classify("https://"))
        assertEquals("text", ShareTextCodec.classify("hello world"))
    }

    @Test
    fun sharePayloadRejectsEmptyAndCapsBytes() {
        assertNull(ShareTextCodec.payload("   "))
        val payload = ShareTextCodec.payload("  https://example.com  ")
        assertNotNull(payload)
        val urlPayload = payload!!
        assertEquals("url", urlPayload.kind)
        assertEquals("https://example.com", urlPayload.text)
        val json = ShareTextCodec.toJson(urlPayload)
        assertEquals("url", json.getString("kind"))

        val big = ShareTextCodec.payload("a".repeat(20000))
        assertNotNull(big)
        val capped = big!!
        assertTrue(capped.text.toByteArray(Charsets.UTF_8).size <= FileCodec.SHARE_TEXT_MAX_BYTES)
        assertFalse(capped.text.isEmpty())
    }

    @Test
    fun formatsBytesAndProgress() {
        assertEquals("512 B", FileCodec.formatBytes(512))
        assertEquals("4 KB", FileCodec.formatBytes(4096))
        assertEquals("1.5 MB", FileCodec.formatBytes(1572864))
        assertEquals(50, FileCodec.progressPercent(500, 1000))
        assertEquals(100, FileCodec.progressPercent(5000, 1000))
        assertEquals(0, FileCodec.progressPercent(0, 0))
        assertEquals(-1, FileCodec.progressPercent(0, -1))
    }
}
