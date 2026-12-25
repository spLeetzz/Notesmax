package com.omacom.omawrite.sync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM unit tests for notification redaction, key building and command parsing (spec §4.1, §5.4). */
class NotificationCodecTest {

    private fun snap(
        pkg: String = "com.whatsapp",
        app: String = "WhatsApp",
        title: String = "Asha",
        text: String = "See you at 7",
        sensitive: Boolean = false,
        secure: Boolean = false,
        ongoing: Boolean = false,
        summary: Boolean = false,
        hasReply: Boolean = true,
        tag: String? = null,
        id: Int = 42,
        tsMs: Long = 1766700000000L,
    ) = NotificationSnapshot(
        packageName = pkg,
        appName = app,
        tag = tag,
        id = id,
        title = title,
        text = text,
        isSensitive = sensitive,
        secureFlag = secure,
        ongoing = ongoing,
        groupSummary = summary,
        hasReply = hasReply,
        tsMs = tsMs,
    )

    private val defaults = NotificationCodec.MirrorOptions(ownPackage = "com.omacom.omawrite")

    @Test
    fun keyIsStableAndBounded() {
        assertEquals("com.whatsapp||42", NotificationCodec.keyFor("com.whatsapp", null, 42))
        assertEquals("com.whatsapp|chat|42", NotificationCodec.keyFor("com.whatsapp", "chat", 42))
        assertEquals("com.whatsapp|a_b|1", NotificationCodec.keyFor("com.whatsapp", "a|b", 1))
        assertEquals("", NotificationCodec.keyFor("  ", null, 1))
        val long = NotificationCodec.keyFor("com.example.app", "t".repeat(500), 9)
        assertTrue(long.length <= NotificationCodec.KEY_MAX_CHARS)
        assertEquals(long, NotificationCodec.keyFor("com.example.app", "t".repeat(500), 9))
    }

    @Test
    fun mirrorsNormalNotificationWithSpecFields() {
        val decision = NotificationCodec.decide(snap(), defaults)
        assertTrue(decision is NotificationCodec.Decision.Mirror)
        val payload = (decision as NotificationCodec.Decision.Mirror).payload
        assertEquals("com.whatsapp||42", payload.getString("key"))
        assertEquals("WhatsApp", payload.getString("appName"))
        assertEquals("com.whatsapp", payload.getString("appPackage"))
        assertEquals("Asha", payload.getString("title"))
        assertEquals("See you at 7", payload.getString("text"))
        assertEquals(1766700000000L, payload.getLong("tsMs"))
        assertTrue(payload.getBoolean("hasReply"))
        assertFalse(payload.getBoolean("isSensitive"))
    }

    @Test
    fun dropsSensitiveAndSecureNotifications() {
        assertTrue(NotificationCodec.decide(snap(sensitive = true), defaults) is NotificationCodec.Decision.Drop)
        assertTrue(NotificationCodec.decide(snap(secure = true), defaults) is NotificationCodec.Decision.Drop)
    }

    @Test
    fun dropsBlockedPackagesAndLabels() {
        assertTrue(NotificationCodec.decide(snap(pkg = "com.sbi.lotusintouch", app = "SBI"), defaults) is NotificationCodec.Decision.Drop)
        assertTrue(NotificationCodec.decide(snap(pkg = "com.x8bit.bitwarden", app = "Bitwarden"), defaults) is NotificationCodec.Decision.Drop)
        assertTrue(NotificationCodec.decide(snap(pkg = "com.google.android.apps.authenticator2", app = "Authenticator"), defaults) is NotificationCodec.Decision.Drop)
        assertTrue(NotificationCodec.decide(snap(pkg = "com.acme.app", app = "HDFC Bank"), defaults) is NotificationCodec.Decision.Drop)
        val userBlocked = defaults.copy(blockedPackages = setOf("com.acme.chat"))
        assertTrue(NotificationCodec.decide(snap(pkg = "com.acme.chat", app = "Chat"), userBlocked) is NotificationCodec.Decision.Drop)
        assertTrue(NotificationCodec.decide(snap(pkg = "com.whatsapp", app = "WhatsApp"), userBlocked) is NotificationCodec.Decision.Mirror)
    }

    @Test
    fun dropsEmptyOwnNoiseAndDisabled() {
        assertTrue(NotificationCodec.decide(snap(title = " ", text = ""), defaults) is NotificationCodec.Decision.Drop)
        assertTrue(NotificationCodec.decide(snap(pkg = "com.omacom.omawrite"), defaults) is NotificationCodec.Decision.Drop)
        assertTrue(NotificationCodec.decide(snap(ongoing = true), defaults) is NotificationCodec.Decision.Drop)
        assertTrue(NotificationCodec.decide(snap(summary = true), defaults) is NotificationCodec.Decision.Drop)
        assertTrue(NotificationCodec.decide(snap(), defaults.copy(enabled = false)) is NotificationCodec.Decision.Drop)
    }

    @Test
    fun previewsOffSendsEmptyContentButKeepsMirror() {
        val decision = NotificationCodec.decide(snap(), defaults.copy(includePreviews = false))
        assertTrue(decision is NotificationCodec.Decision.Mirror)
        val payload = (decision as NotificationCodec.Decision.Mirror).payload
        assertEquals("", payload.getString("title"))
        assertEquals("", payload.getString("text"))
        assertEquals("WhatsApp", payload.getString("appName"))
    }

    @Test
    fun cleansAndCapsFields() {
        val decision = NotificationCodec.decide(
            snap(title = "A\nB", text = "x".repeat(5000)),
            defaults,
        ) as NotificationCodec.Decision.Mirror
        assertEquals("A B", decision.payload.getString("title"))
        assertEquals(NotificationCodec.TEXT_MAX_CHARS, decision.payload.getString("text").length)
    }

    @Test
    fun removedPayloadCarriesKey() {
        val payload = NotificationCodec.removedPayload("com.whatsapp||42")
        assertEquals("com.whatsapp||42", payload.getString("key"))
        assertEquals(1, payload.length())
    }

    @Test
    fun parsesDesktopReplyAndDismiss() {
        val reply = NotificationCodec.parseCommand(
            "notification.reply",
            JSONObject().put("key", "com.whatsapp||42").put("text", "  On my way  "),
        )
        assertTrue(reply is NotificationCodec.DesktopCommand.Reply)
        assertEquals("com.whatsapp||42", (reply as NotificationCodec.DesktopCommand.Reply).key)
        assertEquals("On my way", reply.text)

        val dismiss = NotificationCodec.parseCommand(
            "notification.dismiss",
            JSONObject().put("key", "com.whatsapp||42"),
        )
        assertTrue(dismiss is NotificationCodec.DesktopCommand.Dismiss)

        assertNull(NotificationCodec.parseCommand("notification.reply", JSONObject().put("key", "k").put("text", "   ")))
        assertNull(NotificationCodec.parseCommand("notification.reply", JSONObject().put("text", "hi")))
        assertNull(NotificationCodec.parseCommand("notification.dismiss", JSONObject()))
        assertNull(NotificationCodec.parseCommand("ping", JSONObject().put("key", "k")))
    }

    @Test
    fun replyTextIsCappedToFourKilobytes() {
        val big = "é".repeat(5000)
        val reply = NotificationCodec.parseCommand(
            "notification.reply",
            JSONObject().put("key", "k").put("text", big),
        ) as NotificationCodec.DesktopCommand.Reply
        assertNotNull(reply)
        assertTrue(reply.text.toByteArray(Charsets.UTF_8).size <= NotificationCodec.REPLY_MAX_BYTES)
        assertTrue(reply.text.isNotEmpty())
        assertFalse(reply.text.contains('\uFFFD'))
    }

    @Test
    fun truncateUtf8KeepsCodePointsIntact() {
        assertEquals("", NotificationCodec.truncateUtf8("abc", 0))
        assertEquals("abc", NotificationCodec.truncateUtf8("abc", 3))
        assertEquals("ab", NotificationCodec.truncateUtf8("abc", 2))
        assertEquals("a₹", NotificationCodec.truncateUtf8("a₹", 4))
        assertEquals("a", NotificationCodec.truncateUtf8("a₹", 3))
    }
}
