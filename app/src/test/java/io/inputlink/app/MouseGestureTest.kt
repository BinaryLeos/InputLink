package io.inputlink.app

import io.inputlink.app.MousePart.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MouseGestureTest {
    private val events = mutableListOf<String>()
    private var connected = true
    private val mouse = MouseGesture { ticket, kind, x, y ->
        if (connected) events.add("$ticket $kind $x $y")
        connected
    }.apply { bind("a") }

    @Test fun everyLayoutKeepsATrackAndThreeSeparateControls() {
        for ((w, h) in listOf(292 to 220, 364 to 336, 790 to 128, 1550 to 800)) {
            for (mode in MouseLayout.entries) {
                val areas = mouseBounds(mode, w, h, 1f)
                val pad = areas.getValue(PAD)
                val wheel = areas.getValue(WHEEL)
                val left = areas.getValue(LEFT)
                val right = areas.getValue(RIGHT)
                for (a in areas.values) {
                    assertTrue(a.width > 0 && a.height > 0 && a.x >= 0 && a.y >= 0)
                    assertTrue(a.x + a.width <= w && a.y + a.height <= h)
                    for (b in areas.values) if (a !== b)
                        assertTrue(a.x + a.width <= b.x || b.x + b.width <= a.x ||
                            a.y + a.height <= b.y || b.y + b.height <= a.y)
                }
                if (mode == MouseLayout.SINGLE || mode == MouseLayout.SINGLE_SWAPPED) {
                    assertEquals(w, pad.width)
                    assertTrue(pad.y + pad.height < wheel.y && left.y == wheel.y && right.y == wheel.y)
                    assertEquals(mode == MouseLayout.SINGLE, left.x < wheel.x && wheel.x < right.x)
                    assertEquals(mode == MouseLayout.SINGLE_SWAPPED, right.x < wheel.x && wheel.x < left.x)
                    assertEquals(w, wheel.x * 2 + wheel.width)
                } else {
                    assertTrue(pad.width > 2 * wheel.width && pad.height == h)
                    assertEquals(mode == MouseLayout.BUTTONS_LEFT, wheel.x < pad.x)
                    assertTrue(left.x == wheel.x && wheel.x == right.x && left.y < wheel.y && wheel.y < right.y)
                }
            }
        }
    }

    @Test fun draggingTracksOnlyOriginalFingerEvenWhenButtonFingerLiftsFirst() {
        assertTrue(mouse.down(LEFT, 7, 0f, 0f, 100))
        assertTrue(mouse.down(PAD, 1, 24f, 72f, 110))
        assertFalse(mouse.down(PAD, 2, 6f, 3f, 115))
        assertFalse(mouse.down(WHEEL, 1, 0f, 0f, 120))
        mouse.move(PAD, 2, 200f, 100f)
        mouse.up(PAD, 2)
        mouse.move(PAD, 1, 27f, 68f)
        mouse.up(LEFT, 7)
        mouse.move(PAD, 1, 30f, 66f)
        mouse.up(PAD, 1)
        mouse.move(PAD, 1, 45f, 11f)
        assertEquals(listOf("a leftDown 0 0", "a move 6 -8", "a leftUp 0 0", "a move 6 -4"), events)
    }

    @Test fun tinyMotionAccumulatesAndTouchingAgainDoesNotJump() {
        mouse.down(PAD, 0, 0f, 0f, 0)
        for (i in 1..10) mouse.move(PAD, 0, i * .1f, -i * .1f)
        mouse.up(PAD, 0)
        mouse.down(PAD, 0, 100f, 200f, 50)
        mouse.move(PAD, 0, 100f, 200f)
        mouse.move(PAD, 0, 2100f, -2000f)
        mouse.move(PAD, 0, 2100f, -2000f)
        assertEquals(listOf("a move 1 -1", "a move 1 -1", "a move 2048 -2048"), events)
    }

    @Test fun wheelUsesOnlyVerticalTravelAndNeverCatchesUpMissedTicks() {
        mouse.down(WHEEL, 0, 28f, 53f, 0)
        mouse.move(WHEEL, 0, 320f, 51f)
        mouse.pulse(25)
        assertTrue(events.isEmpty())
        mouse.move(WHEEL, 0, 322f, 47f)
        mouse.pulse(40)
        val slow = mouse.nextPulse - 40
        mouse.move(WHEEL, 0, 1f, 49f)
        mouse.pulse(50)
        assertEquals(1, events.size)
        mouse.move(WHEEL, 0, 24f, -20f)
        mouse.pulse(90)
        assertTrue(slow > mouse.nextPulse - 90)
        mouse.pulse(3000)
        mouse.move(WHEEL, 0, 25f, 70f)
        mouse.pulse(3001)
        mouse.move(WHEEL, 0, 29f, 53f)
        mouse.pulse(6000)
        assertEquals(Long.MAX_VALUE, mouse.nextPulse)
        mouse.move(WHEEL, 0, 29f, 65f)
        mouse.pulse(6010)
        mouse.up(WHEEL, 0)
        mouse.pulse(8000)
        assertEquals(0f, mouse.wheel, 0f)
        assertEquals(List(3) { "a wheel 0 1" } + List(2) { "a wheel 0 -1" }, events)
    }

    @Test fun twoButtonsShareHeartbeatAndRefreshDoesNotBreakADrag() {
        mouse.down(RIGHT, 3, 0f, 0f, 100)
        mouse.bind("a")
        mouse.down(LEFT, 8, 0f, 0f, 450)
        mouse.pulse(499)
        mouse.pulse(500)
        mouse.up(RIGHT, 3)
        mouse.pulse(900)
        mouse.up(LEFT, 8)
        mouse.pulse(1500)
        assertEquals(listOf("rightDown", "leftDown", "hold", "rightUp", "hold", "leftUp")
            .map { "a $it 0 0" }, events)
        assertEquals(Long.MAX_VALUE, mouse.nextPulse)
    }

    @Test fun newTicketOrCancellationDropsAllOldContacts() {
        mouse.down(LEFT, 1, 0f, 0f, 0)
        mouse.down(PAD, 2, 0f, 0f, 0)
        mouse.down(WHEEL, 3, 0f, 0f, 0)
        mouse.move(WHEEL, 3, 0f, 50f)
        mouse.bind("b")
        mouse.move(PAD, 2, 5f, 60f)
        mouse.up(LEFT, 1)
        mouse.pulse(1000)
        mouse.down(RIGHT, 1, 0f, 0f, 1010)
        mouse.cancel()
        mouse.cancel()
        mouse.up(RIGHT, 1)
        mouse.bind("")
        assertFalse(mouse.down(LEFT, 3, 0f, 0f, 1200))
        assertEquals(listOf("a leftDown 0 0", "a release 0 0", "b rightDown 0 0", "b release 0 0"), events)
    }

    @Test fun interruptedSendStopsTimersAndDoesNotReplayAfterRecovery() {
        mouse.down(LEFT, 1, 0f, 0f, 0)
        mouse.down(WHEEL, 3, 0f, 0f, 0)
        mouse.move(WHEEL, 3, 0f, -30f)
        connected = false
        mouse.pulse(400)
        assertEquals(Long.MAX_VALUE, mouse.nextPulse)
        connected = true
        mouse.pulse(1000)
        mouse.up(LEFT, 1)
        mouse.down(RIGHT, 2, 0f, 0f, 1050)
        mouse.up(RIGHT, 2)
        assertEquals(listOf("a leftDown 0 0", "a rightDown 0 0", "a rightUp 0 0"), events)
    }

    @Test fun failedButtonUpAttemptsAnImmediateReleaseAndEndsTheDrag() {
        val attempts = mutableListOf<String>()
        val pad = MouseGesture { _, kind, _, _ ->
            attempts += kind
            kind != "leftUp"
        }
        pad.bind("a")
        pad.down(LEFT, 1, 0f, 0f, 0)
        pad.down(PAD, 2, 0f, 0f, 1)
        pad.up(LEFT, 1)
        pad.move(PAD, 2, 10f, 10f)
        pad.pulse(500)
        assertEquals(listOf("leftDown", "leftUp", "release"), attempts)
    }
}
