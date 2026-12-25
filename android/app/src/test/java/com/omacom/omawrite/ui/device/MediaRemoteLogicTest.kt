package com.omacom.omawrite.ui.device

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM unit tests for the Media / Remote tile pure logic (no Android framework types). */
class MediaRemoteLogicTest {

    // ---- Media state / command encoding ----

    @Test
    fun parsesPcMediaFromDevicesSnapshot() {
        val body = """
            {"host":{"name":"ThinkPad","deviceId":"desktop"},
             "capabilities":["media","remote"],
             "battery":{"level":80,"charging":false},
             "media":{"title":"Windowlicker","artist":"Aphex Twin","album":"Windowlicker","playing":true,"positionMs":45000},
             "desktop":{"name":"ThinkPad","online":true}}
        """.trimIndent()
        val media = MediaCodec.parseDevicesMedia(body)
        assertNotNull(media)
        assertEquals("Windowlicker", media!!.title)
        assertEquals("Aphex Twin", media.artist)
        assertEquals("Windowlicker", media.album)
        assertTrue(media.playing)
        assertEquals(45000L, media.positionMs)
        assertEquals("Windowlicker — Aphex Twin", media.label)
    }

    @Test
    fun nullOrMalformedMediaIsAbsent() {
        assertNull(MediaCodec.parseDevicesMedia("""{"media":null}"""))
        assertNull(MediaCodec.parseDevicesMedia("""{"capabilities":[]}"""))
        assertNull(MediaCodec.parseDevicesMedia("not json"))
        assertNull(MediaCodec.parseDevicesMedia("""{"media":{"title":"","artist":""}}"""))
    }

    @Test
    fun playingWithoutTitleKeepsLabelEmpty() {
        val media = MediaCodec.parseDevicesMedia("""{"media":{"playing":true}}""")
        assertNotNull(media)
        assertTrue(media!!.playing)
        assertEquals("", media.label)
    }

    @Test
    fun parsesCommandResponseMedia() {
        val body = """{"ok":true,"media":{"title":"Song","artist":"Band","playing":false}}"""
        val media = MediaCodec.parseCommandResponse(body)
        assertNotNull(media)
        assertEquals("Song", media!!.title)
        assertFalse(media.playing)
        assertNull(MediaCodec.parseCommandResponse("""{"ok":true,"media":null}"""))
    }

    @Test
    fun commandBodyCarriesOnlyAction() {
        val body = MediaCodec.commandBody("playPause")
        assertEquals(1, body.length())
        assertEquals("playPause", body.getString("action"))
        for (a in MediaCodec.ACTIONS) {
            assertEquals(a, MediaCodec.commandBody(a).getString("action"))
        }
        assertEquals(listOf("playPause", "next", "prev", "stop"), MediaCodec.ACTIONS)
    }

    @Test
    fun mediaErrorsAreActionable() {
        assertTrue(FeatureStatus.mediaError(503, """{"error":"playerctl not available"}""").contains("playerctl"))
        assertTrue(FeatureStatus.mediaError(401, "").contains("re-pair"))
        assertTrue(FeatureStatus.mediaError(502, """{"error":"playerctl exited 1"}""").contains("playerctl exited 1"))
        assertEquals("", FeatureStatus.mediaError(200, ""))
    }

    // ---- Remote input encoding ----

    @Test
    fun remoteInputJsonMatchesDaemonWhitelist() {
        val move = RemoteInput.Move(12, -4).toJson()
        assertEquals(3, move.length())
        assertEquals("move", move.getString("kind"))
        assertEquals(12, move.getInt("dx"))
        assertEquals(-4, move.getInt("dy"))

        val click = RemoteInput.Click("right").toJson()
        assertEquals("click", click.getString("kind"))
        assertEquals("right", click.getString("button"))

        val scroll = RemoteInput.Scroll(0, 2).toJson()
        assertEquals("scroll", scroll.getString("kind"))
        assertEquals(2, scroll.getInt("dy"))

        val key = RemoteInput.Key("BackSpace").toJson()
        assertEquals("key", key.getString("kind"))
        assertEquals("BackSpace", key.getString("key"))

        val text = RemoteInput.Text("hello ; rm -rf ~").toJson()
        assertEquals("text", text.getString("kind"))
        assertEquals("hello ; rm -rf ~", text.getString("text"))
    }

    @Test
    fun keyRowKeysymsAreAcceptedByDaemonWhitelist() {
        val re = Regex("^[A-Za-z][A-Za-z0-9_+]{0,31}$")
        assertEquals(8, RemoteKeys.ROW.size)
        for ((_, key) in RemoteKeys.ROW) {
            assertTrue("keysym ${key.key}", re.matches(key.key))
        }
        assertEquals("Escape", RemoteKeys.ESCAPE.key)
        assertEquals("BackSpace", RemoteKeys.BACKSPACE.key)
        assertEquals("Tab", RemoteKeys.TAB.key)
        assertEquals("Return", RemoteKeys.ENTER.key)
        assertEquals(setOf("Left", "Right", "Up", "Down"), setOf(RemoteKeys.LEFT.key, RemoteKeys.RIGHT.key, RemoteKeys.UP.key, RemoteKeys.DOWN.key))
    }

    @Test
    fun textValidationMirrorsDaemon() {
        assertNull(RemoteText.validate("hello"))
        assertNotNull(RemoteText.validate(""))
        assertNotNull(RemoteText.validate("-leading dash"))
        assertNotNull(RemoteText.validate("nul\u0000byte"))
        assertNotNull(RemoteText.validate("a".repeat(4097)))
        assertNull(RemoteText.validate("a".repeat(4096)))
        assertNull(RemoteText.toInput("ok"))
        assertNull(RemoteText.toInput("-no"))
        assertEquals("ok", (RemoteText.toInput("ok") as RemoteInput.Text).text)
    }

    @Test
    fun remoteStatusMapping() {
        assertTrue(FeatureStatus.remoteError(409, "").contains("Not armed"))
        assertTrue(FeatureStatus.remoteError(503, """{"error":"Pointer unavailable"}""").contains("Pointer unavailable"))
        assertTrue(FeatureStatus.remoteError(401, "").contains("re-pair"))
        assertEquals(RemoteResultSummary.Sent, remoteSummaryForStatus(204, ""))
        assertTrue(remoteSummaryForStatus(409, "") is RemoteResultSummary.NotArmed)
        assertEquals(RemoteResultSummary.Throttled, remoteSummaryForStatus(429, ""))
        assertTrue(remoteSummaryForStatus(503, """{"error":"ydotool missing"}""") is RemoteResultSummary.Failed)
    }

    // ---- Coalescing ----

    @Test
    fun coalescerMergesAdjacentContinuousInputs() {
        val merged = RemoteCoalescer.coalesce(
            listOf(
                RemoteInput.Move(3, 1),
                RemoteInput.Move(4, -2),
                RemoteInput.Click("left"),
                RemoteInput.Scroll(0, 1),
                RemoteInput.Scroll(0, 2),
            ),
        )
        assertEquals(3, merged.size)
        assertEquals(RemoteInput.Move(7, -1), merged[0])
        assertEquals(RemoteInput.Click("left"), merged[1])
        assertEquals(RemoteInput.Scroll(0, 3), merged[2])
    }

    @Test
    fun coalescerClampsMovesAndScrolls() {
        val merged = RemoteCoalescer.coalesce(
            listOf(RemoteInput.Move(1500, -1500), RemoteInput.Move(1500, 1500), RemoteInput.Scroll(0, 20)),
        )
        assertEquals(RemoteInput.Move(2000, 0), merged[0])
        assertEquals(RemoteInput.Scroll(0, 10), merged[1])
    }

    @Test
    fun coalescerKeepsDiscreteInputsInOrder() {
        val merged = RemoteCoalescer.coalesce(
            listOf(
                RemoteInput.Key("Tab"),
                RemoteInput.Move(1, 0),
                RemoteInput.Text("hi"),
                RemoteInput.Move(2, 0),
                RemoteInput.Click("left"),
            ),
        )
        assertEquals(5, merged.size)
        assertEquals(RemoteInput.Key("Tab"), merged[0])
        assertEquals(RemoteInput.Move(1, 0), merged[1])
        assertEquals(RemoteInput.Text("hi"), merged[2])
        assertEquals(RemoteInput.Move(2, 0), merged[3])
        assertEquals(RemoteInput.Click("left"), merged[4])
    }

    // ---- Gesture tracker ----

    @Test
    fun singleTapIsLeftClick() {
        val t = RemoteGestureTracker()
        t.down(1, 100f, 100f, 0L)
        val out = t.up(1, 100f, 100f, 80L)
        assertEquals(listOf<RemoteInput>(RemoteInput.Click("left")), out)
        assertTrue(t.drain().isEmpty())
    }

    @Test
    fun tapWithTinyJitterIsLeftClick() {
        val t = RemoteGestureTracker(tapSlopPx = 24f)
        t.down(1, 100f, 100f, 0L)
        t.move(1, 104f, 103f, 20L)
        val out = t.up(1, 105f, 104f, 60L)
        assertEquals(listOf<RemoteInput>(RemoteInput.Click("left")), out)
        assertTrue(t.drain().isEmpty())
    }

    @Test
    fun twoFingerTapIsRightClick() {
        val t = RemoteGestureTracker()
        t.down(1, 100f, 100f, 0L)
        t.down(2, 140f, 100f, 15L)
        assertTrue(t.up(1, 100f, 100f, 70L).isEmpty())
        val out = t.up(2, 140f, 100f, 90L)
        assertEquals(listOf<RemoteInput>(RemoteInput.Click("right")), out)
        assertTrue(t.drain().isEmpty())
    }

    @Test
    fun longPressWithoutMovingIsNotAClick() {
        val t = RemoteGestureTracker(tapMaxMs = 320L)
        t.down(1, 50f, 50f, 0L)
        val out = t.up(1, 50f, 50f, 500L)
        assertTrue(out.isEmpty())
    }

    @Test
    fun singleFingerDragEmitsAccumulatedMoveAndNoClick() {
        val t = RemoteGestureTracker()
        t.down(1, 100f, 100f, 0L)
        t.move(1, 110f, 100f, 10L) // still inside tap slop
        t.move(1, 140f, 100f, 20L) // crosses slop -> move mode
        t.move(1, 150f, 105f, 30L)
        t.move(1, 160f, 115f, 40L)
        val out = t.up(1, 160f, 115f, 50L)
        assertTrue(out.isEmpty())
        val drained = t.drain()
        assertEquals(listOf<RemoteInput>(RemoteInput.Move(20, 15)), drained)
        assertEquals(RemoteInput.Move(20, 15), drained[0])
    }

    @Test
    fun dragDrainBetweenMovesSplitsDeltas() {
        val t = RemoteGestureTracker()
        t.down(1, 0f, 0f, 0L)
        t.move(1, 30f, 0f, 10L) // switches to move mode, nothing pending yet
        t.move(1, 40f, 5f, 20L)
        assertEquals(listOf<RemoteInput>(RemoteInput.Move(10, 5)), t.drain())
        t.move(1, 70f, 25f, 30L)
        assertEquals(listOf<RemoteInput>(RemoteInput.Move(30, 20)), t.drain())
        assertTrue(t.drain().isEmpty())
    }

    @Test
    fun moveIsClampedPerDrainAndRemainderKept() {
        val t = RemoteGestureTracker(maxMovePerEvent = 400)
        t.down(1, 0f, 0f, 0L)
        t.move(1, 30f, 0f, 10L) // enter move mode
        t.move(1, 1030f, 0f, 20L) // 1000 px pending
        val first = t.drain()
        assertEquals(listOf<RemoteInput>(RemoteInput.Move(400, 0)), first)
        val second = t.drain()
        assertEquals(listOf<RemoteInput>(RemoteInput.Move(400, 0)), second)
        val third = t.drain()
        assertEquals(listOf<RemoteInput>(RemoteInput.Move(200, 0)), third)
        t.cancel()
    }

    @Test
    fun twoFingerDragScrollsWithFingerDirection() {
        val t = RemoteGestureTracker(scrollStepPx = 40f)
        t.down(1, 100f, 100f, 0L)
        t.down(2, 120f, 100f, 10L)
        t.move(1, 100f, 130f, 20L) // crosses slop -> scroll mode
        t.move(1, 100f, 170f, 30L) // centroid +20
        t.move(1, 100f, 210f, 40L) // centroid +20 => 40 px => 1 step
        val out = t.up(1, 100f, 210f, 50L)
        assertTrue(out.isEmpty())
        assertTrue(t.up(2, 120f, 210f, 60L).isEmpty())
        assertEquals(listOf<RemoteInput>(RemoteInput.Scroll(0, 1)), t.drain())
    }

    @Test
    fun twoFingerDragUpScrollsNegative() {
        val t = RemoteGestureTracker(scrollStepPx = 40f)
        t.down(1, 100f, 200f, 0L)
        t.down(2, 120f, 200f, 10L)
        t.move(1, 100f, 160f, 20L) // enters scroll mode
        t.move(2, 120f, 160f, 30L) // centroid moves up by 20
        t.move(1, 100f, 120f, 40L) // and up by 20 => -40 px
        t.up(1, 100f, 120f, 50L)
        t.up(2, 120f, 160f, 60L)
        assertEquals(listOf<RemoteInput>(RemoteInput.Scroll(0, -1)), t.drain())
    }

    @Test
    fun addingSecondFingerDuringDragSwitchesToScroll() {
        val t = RemoteGestureTracker(scrollStepPx = 40f)
        t.down(1, 100f, 100f, 0L)
        t.move(1, 130f, 100f, 10L) // move mode
        t.move(1, 150f, 100f, 20L) // pending move 20
        t.down(2, 170f, 100f, 25L) // switches to scroll, drops pending move
        t.move(1, 150f, 140f, 30L) // centroid +20
        t.move(1, 150f, 180f, 40L) // centroid +20 => 40 px
        t.up(1, 150f, 180f, 50L)
        t.up(2, 170f, 100f, 60L)
        assertEquals(listOf<RemoteInput>(RemoteInput.Scroll(0, 1)), t.drain())
    }

    @Test
    fun pendingDeltasSurviveFingerLift() {
        val t = RemoteGestureTracker()
        t.down(1, 0f, 0f, 0L)
        t.move(1, 30f, 0f, 10L)
        t.move(1, 60f, 10f, 20L)
        t.up(1, 60f, 10f, 30L)
        assertEquals(listOf<RemoteInput>(RemoteInput.Move(30, 10)), t.drain())
    }

    @Test
    fun cancelClearsPendingAndPointers() {
        val t = RemoteGestureTracker()
        t.down(1, 0f, 0f, 0L)
        t.move(1, 30f, 0f, 10L)
        t.move(1, 60f, 0f, 20L)
        t.cancel()
        assertTrue(t.drain().isEmpty())
        assertTrue(t.up(1, 60f, 0f, 30L).isEmpty())
        // a fresh gesture still works
        t.down(2, 10f, 10f, 100L)
        assertEquals(listOf<RemoteInput>(RemoteInput.Click("left")), t.up(2, 10f, 10f, 140L))
    }

    @Test
    fun sequentialGesturesDoNotLeakState() {
        val t = RemoteGestureTracker()
        t.down(1, 0f, 0f, 0L)
        t.move(1, 30f, 0f, 10L)
        t.move(1, 50f, 0f, 20L)
        t.up(1, 50f, 0f, 30L)
        assertEquals(listOf<RemoteInput>(RemoteInput.Move(20, 0)), t.drain())

        t.down(1, 200f, 200f, 1000L)
        assertEquals(listOf<RemoteInput>(RemoteInput.Click("left")), t.up(1, 200f, 200f, 1040L))
        t.down(1, 200f, 200f, 2000L)
        t.down(2, 240f, 200f, 2010L)
        t.up(1, 200f, 200f, 2050L)
        assertEquals(listOf<RemoteInput>(RemoteInput.Click("right")), t.up(2, 240f, 200f, 2060L))
    }
}
