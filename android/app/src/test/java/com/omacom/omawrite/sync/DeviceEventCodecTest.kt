package com.omacom.omawrite.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM unit tests for the DeviceHub event-hub decoding (spec §4.1/§4.2). */
class DeviceEventCodecTest {

    @Test
    fun parsesEmptyPageThroughTimeout() {
        val page = DeviceEventCodec.parsePage("""{"events":[],"cursor":5}""")
        assertNotNull(page)
        assertEquals(0, page!!.events.size)
        assertEquals(5L, page.cursor)
        assertFalse(page.resync)

        val advance = DeviceEventCodec.advance(5L, page)
        assertEquals(5L, advance.cursor)
        assertFalse(advance.resync)
        assertTrue(advance.events.isEmpty())
    }

    @Test
    fun parsesEventFieldsAndAdvancesCursor() {
        val body = """
            {"events":[
              {"seq":6,"tsMs":1766700000000,"from":"desktop","to":"dev_ab12","type":"ping","data":{"message":"hi"}},
              {"seq":7,"tsMs":1766700001000,"from":"desktop","to":"dev_ab12","type":"clipboard.changed","data":{"sha256":"abc","kind":"text"}}
            ],"cursor":7}
        """.trimIndent()
        val page = DeviceEventCodec.parsePage(body)!!
        assertEquals(2, page.events.size)
        val first = page.events[0]
        assertEquals(6L, first.seq)
        assertEquals(1766700000000L, first.tsMs)
        assertEquals("desktop", first.from)
        assertEquals("dev_ab12", first.to)
        assertEquals("ping", first.type)
        assertEquals("hi", first.data.optString("message"))
        assertEquals("abc", page.events[1].data.optString("sha256"))

        val advance = DeviceEventCodec.advance(5L, page)
        assertEquals(7L, advance.cursor)
        assertFalse(advance.resync)
        assertEquals(2, advance.events.size)
    }

    @Test
    fun cursorBelowSinceTriggersResync() {
        val page = DeviceEventCodec.parsePage("""{"events":[],"cursor":4}""")!!
        val advance = DeviceEventCodec.advance(10L, page)
        assertTrue(advance.resync)
        assertEquals(4L, advance.cursor)
    }

    @Test
    fun daemonRestartEventSequenceTriggersResync() {
        val page = DeviceEventCodec.parsePage(
            """{"events":[{"seq":1,"type":"battery","data":{"level":50,"charging":false}}],"cursor":1}"""
        )!!
        val advance = DeviceEventCodec.advance(200L, page)
        assertTrue(advance.resync)
        assertEquals(1L, advance.cursor)
        assertEquals(1, advance.events.size)
    }

    @Test
    fun explicitResyncFlagFollowsNewCursor() {
        val page = DeviceEventCodec.parsePage("""{"events":[],"cursor":300,"resync":true}""")!!
        val advance = DeviceEventCodec.advance(5L, page)
        assertTrue(advance.resync)
        assertEquals(300L, advance.cursor)
    }

    @Test
    fun cursorRewindWithNoEventsTriggersResync() {
        val page = DeviceEventCodec.parsePage("""{"events":[],"cursor":0}""")!!
        val advance = DeviceEventCodec.advance(12L, page)
        assertTrue(advance.resync)
        assertEquals(0L, advance.cursor)
    }

    @Test
    fun freshStartFromZeroIsNotAResync() {
        val page = DeviceEventCodec.parsePage(
            """{"events":[{"seq":1,"type":"ping"},{"seq":2,"type":"ping"},{"seq":3,"type":"ping"}],"cursor":3}"""
        )!!
        val advance = DeviceEventCodec.advance(0L, page)
        assertFalse(advance.resync)
        assertEquals(3L, advance.cursor)
        assertEquals(3, advance.events.size)
    }

    @Test
    fun cursorTakesMaxEventSeqWhenServerCursorLags() {
        val page = DeviceEventCodec.parsePage(
            """{"events":[{"seq":9,"type":"ping"}],"cursor":7}"""
        )!!
        assertEquals(9L, page.cursor)
        val advance = DeviceEventCodec.advance(8L, page)
        assertFalse(advance.resync)
        assertEquals(9L, advance.cursor)
    }

    @Test
    fun skipsEventsWithoutSequenceButKeepsCursor() {
        val page = DeviceEventCodec.parsePage(
            """{"events":[{"type":"ping"},{"seq":"","type":"ping"},{"seq":4,"type":"ping"}],"cursor":4}"""
        )!!
        assertEquals(1, page.events.size)
        assertEquals(4L, page.events[0].seq)
        assertEquals(4L, page.cursor)
    }

    @Test
    fun missingDataBecomesEmptyObject() {
        val page = DeviceEventCodec.parsePage("""{"events":[{"seq":2,"type":"ping","data":"oops"}],"cursor":2}""")!!
        assertEquals(1, page.events.size)
        assertEquals(0, page.events[0].data.length())
    }

    @Test
    fun malformedBodiesReturnNull() {
        assertNull(DeviceEventCodec.parsePage(""))
        assertNull(DeviceEventCodec.parsePage("not json"))
        assertNull(DeviceEventCodec.parsePage("{\"events\":[],\"cursor\":"))
    }

    @Test
    fun outboundTypeWhitelistMatchesSpec() {
        for (type in listOf(
            "battery",
            "ping",
            "notification.posted",
            "notification.removed",
            "media.state",
            "share.text",
            "command.result",
        )) {
            assertTrue(type, DeviceEventCodec.canSend(type))
        }
        for (type in listOf(
            "clipboard.changed",
            "file.offer",
            "notification.reply",
            "notification.dismiss",
            "media.command",
            "command.run",
            "bogus",
            "",
        )) {
            assertFalse(type, DeviceEventCodec.canSend(type))
        }
    }

    @Test
    fun parsesDevicesSnapshot() {
        val snap = DeviceEventCodec.parseDevicesSnapshot(
            """
            {"host":{"name":"ThinkPad","deviceId":"desk_1"},
             "capabilities":["clipboard","files","notifications","media"],
             "battery":{"level":86,"charging":true},
             "media":null,
             "desktop":{"name":"ThinkPad","online":true}}
            """.trimIndent()
        )!!
        assertEquals("ThinkPad", snap.hostName)
        assertEquals("desk_1", snap.hostDeviceId)
        assertEquals(listOf("clipboard", "files", "notifications", "media"), snap.capabilities)
        assertEquals(86, snap.battery!!.level)
        assertTrue(snap.battery!!.charging)
        assertEquals("ThinkPad", snap.desktopName)
        assertTrue(snap.desktopOnline)
    }

    @Test
    fun handlesSparseDevicesSnapshot() {
        val snap = DeviceEventCodec.parseDevicesSnapshot("""{"desktop":{"online":false}}""")!!
        assertEquals("", snap.hostName)
        assertNull(snap.battery)
        assertFalse(snap.desktopOnline)
        assertTrue(snap.capabilities.isEmpty())

        val clamped = DeviceEventCodec.parseDevicesSnapshot("""{"battery":{"level":250,"charging":false}}""")!!
        assertEquals(100, clamped.battery!!.level)
        assertNull(DeviceEventCodec.parseDevicesSnapshot("{\"battery\":{}}")?.battery)
    }

    @Test
    fun malformedDevicesSnapshotReturnsNull() {
        assertNull(DeviceEventCodec.parseDevicesSnapshot(""))
        assertNull(DeviceEventCodec.parseDevicesSnapshot("<html>"))
    }
}
