package io.inputlink.app

import io.inputlink.app.MousePart.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

class MouseGestureTest {
    private val events = mutableListOf<String>()
    private var connected = true
    private val mouse = MouseGesture { ticket, kind, x, y ->
        if (connected) events.add("$ticket $kind $x $y")
        connected
    }.apply { bind("a") }

    private fun checkBounds(areas: Map<MousePart, MouseBounds>, w: Int, h: Int) {
        for (a in areas.values) {
            assertTrue(a.width > 0 && a.height > 0 && a.x >= 0 && a.y >= 0)
            assertTrue(a.x + a.width <= w && a.y + a.height <= h)
            for (b in areas.values) if (a !== b)
                assertTrue(a.x + a.width <= b.x || b.x + b.width <= a.x ||
                    a.y + a.height <= b.y || b.y + b.height <= a.y)
        }
    }

    private fun checkHandAboveKeys(areas: Map<MousePart, MouseBounds>) {
        val hand = areas.getValue(HAND)
        val left = areas.getValue(LEFT)
        val wheel = areas.getValue(WHEEL)
        assertEquals(0, hand.y)
        assertEquals(hand.width, hand.height)
        assertTrue(hand.width <= 48)
        assertTrue(abs(hand.x * 2 + hand.width - (left.x * 2 + left.width)) <= 1)
        assertTrue(left.y - hand.height > wheel.y - left.y - left.height)
    }

    @Test fun everyPortraitLayoutKeepsATrackAndThreeSeparateControls() {
        for ((w, h) in listOf(292 to 220, 364 to 336, 790 to 128, 1550 to 800)) {
            for (mode in MouseLayout.entries) {
                val areas = mouseBounds(mode, w, h, 1f)
                val pad = areas.getValue(PAD)
                val wheel = areas.getValue(WHEEL)
                val left = areas.getValue(LEFT)
                val right = areas.getValue(RIGHT)
                checkBounds(areas, w, h)
                if (mode == MouseLayout.SINGLE || mode == MouseLayout.SINGLE_SWAPPED) {
                    assertEquals(w, pad.width)
                    assertTrue(pad.y + pad.height < wheel.y && left.y == wheel.y && right.y == wheel.y)
                    assertEquals(mode == MouseLayout.SINGLE, left.x < wheel.x && wheel.x < right.x)
                    assertEquals(mode == MouseLayout.SINGLE_SWAPPED, right.x < wheel.x && wheel.x < left.x)
                    assertTrue(areas.getValue(HAND).x > 0)
                    assertEquals(w, maxOf(left.x, right.x) + right.width)
                } else {
                    checkHandAboveKeys(areas)
                    assertEquals(0, mouseRowSaving(mode, w, h, 1f))
                    assertEquals(areas, mouseBounds(mode, w, h, 1f, leftHand = true))
                    assertTrue(pad.width > 2 * wheel.width && pad.height == h)
                    assertEquals(mode == MouseLayout.BUTTONS_LEFT, wheel.x < pad.x)
                    assertTrue(left.x == wheel.x && wheel.x == right.x && left.y < wheel.y && wheel.y < right.y)
                }
            }
        }
    }

    @Test fun singleRowScalesFromTheOriginalHeightExactlyOnceOnEitherSide() {
        for ((w, h, density) in listOf(Triple(668, 640, 2f), Triple(311, 220, 1f), Triple(392, 190, 1f),
            Triple(292, 189, 1f), Triple(582, 158, 2.5f), Triple(1363, 975, 2.625f), Triple(802, 642, 1.5f))) {
            fun dp(n: Int) = (n * density).roundToInt()
            fun scaled(n: Int) = (n * 2.0 / 3).roundToInt()
            val gap = minOf(dp(if (h < dp(190)) 5 else 8), h / 8, w / 8)
            val row = (h * .29f).roundToInt().coerceIn(dp(64), dp(104)).coerceAtMost(h / 2)
            val oldKey = (w - minOf(dp(96), w / 4)) / 2 - gap
            for (layout in listOf(MouseLayout.SINGLE, MouseLayout.SINGLE_SWAPPED)) {
                val saved = mouseRowSaving(layout, w, h, density)
                assertEquals(row + gap - scaled(row) - scaled(gap), saved)
                for (leftHand in listOf(false, true)) {
                    val areas = mouseBounds(layout, w, h - saved, density, leftHand, originalHeight = h)
                    checkBounds(areas, w, h - saved)
                    assertEquals(MouseBounds(0, 0, w, h - row - gap), areas.getValue(PAD))
                    val start = if (leftHand) 0 else w - scaled(w)
                    val first = areas.getValue(if (layout == MouseLayout.SINGLE) LEFT else RIGHT)
                    val last = areas.getValue(if (layout == MouseLayout.SINGLE) RIGHT else LEFT)
                    val wheel = areas.getValue(WHEEL)
                    assertEquals(start, first.x)
                    assertEquals(start + scaled(w), last.x + last.width)
                    assertEquals(scaled(oldKey), first.width)
                    assertEquals(first.width, last.width)
                    assertEquals(scaled(w - 2 * (oldKey + gap)), wheel.width)
                    assertTrue(kotlin.math.abs(wheel.x * 2 + wheel.width - (start * 2 + scaled(w))) <= 1)
                    for (button in listOf(LEFT, RIGHT, WHEEL)) {
                        val box = areas.getValue(button)
                        assertEquals(scaled(row), box.height)
                        assertEquals(h - saved, box.y + box.height)
                    }
                    val hand = areas.getValue(HAND)
                    val slot = w - scaled(w)
                    val origin = if (leftHand) scaled(w) else 0
                    assertEquals(minOf(dp(48), scaled(row), slot - 2 * scaled(gap)), hand.width)
                    assertEquals(hand.width, hand.height)
                    assertTrue(abs(hand.x * 2 + hand.width - (origin * 2 + slot)) <= 1)
                    assertTrue(abs(hand.y * 2 + hand.height - (first.y * 2 + first.height)) <= 1)
                    assertTrue(hand.x >= origin + scaled(gap))
                    assertTrue(hand.x + hand.width <= origin + slot - scaled(gap))
                }
            }
        }
    }

    @Test fun landscapeShowsOneFixedStripRegardlessOfSavedOrderOrHand() {
        for ((w, h) in listOf(52 to 142, 64 to 216, 80 to 420, 128 to 640)) {
            val strip = mouseBounds(MouseLayout.SINGLE, w, h, 1f, landscape = true)
            checkBounds(strip, w, h)
            assertEquals(listOf(HAND, LEFT, WHEEL, RIGHT), strip.keys.sortedBy { strip.getValue(it).y })
            assertTrue(strip.filterKeys { it != HAND }.values.all { it.x == 0 && it.width == w })
            checkHandAboveKeys(strip)
            assertEquals(h, strip.getValue(RIGHT).y + strip.getValue(RIGHT).height)
            for (layout in MouseLayout.entries) for (hand in listOf(false, true)) {
                assertEquals(strip, mouseBounds(layout, w, h, 1f, hand, landscape = true, originalHeight = 1000))
            }
        }
    }

    @Test fun switchingHandsIsLocalAndInterruptsDragsWheelAndTimers() {
        mouse.down(LEFT, 1, 0f, 0f, 0)
        mouse.down(PAD, 2, 20f, 40f, 0)
        mouse.down(WHEEL, 3, 0f, 0f, 0)
        mouse.move(WHEEL, 3, 0f, -25f)
        assertTrue(mouse.down(HAND, 4, 0f, 0f, 10))
        assertFalse(mouse.down(RIGHT, 5, 0f, 0f, 20))
        assertFalse(mouse.step(WHEEL, 0, -1))
        assertFalse(mouse.up(HAND, 5))
        assertTrue(mouse.up(HAND, 4))
        assertFalse(mouse.up(HAND, 4))
        mouse.move(PAD, 2, 21f, 43f)
        mouse.move(WHEEL, 3, 0f, -60f)
        mouse.up(LEFT, 1)
        mouse.pulse(600)
        assertEquals(Long.MAX_VALUE, mouse.nextPulse)
        assertEquals(listOf("a leftDown 0 0", "a release 0 0"), events)
    }

    @Test fun onlyAnUninterruptedSwitchTapCanChangeSides() {
        mouse.down(HAND, 3, 0f, 0f, 0)
        mouse.cancel()
        assertFalse(mouse.up(HAND, 3))
        mouse.down(HAND, 4, 0f, 0f, 100)
        mouse.bind("b")
        assertFalse(mouse.up(HAND, 4))
        repeat(3) {
            assertTrue(mouse.down(HAND, 0, 0f, 0f, 200))
            assertTrue(mouse.up(HAND, 0))
        }
        mouse.bind("")
        assertFalse(mouse.down(HAND, 1, 0f, 0f, 300))
        assertTrue(events.isEmpty())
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
