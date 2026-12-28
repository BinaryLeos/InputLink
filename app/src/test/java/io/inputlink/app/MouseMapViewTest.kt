package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MouseMapViewTest {
    private val remote = MousePosition(1920, 1080, 50, 80)
    private val events = mutableListOf<String>()
    private var connected = true
    private val map = MouseMapGesture { ticket, kind, x, y ->
        events += "$ticket $kind $x $y"
        connected
    }.apply { bind("first", remote, 720, 645) }

    @Test fun landscapeUsesTheWholeWidthAndPortraitUsesTheWholeHeight() {
        val wide = requireNotNull(map.frame)
        assertEquals("1920 × 1080", wide.label)
        assertEquals(0f, wide.left, 0f)
        assertEquals(720f, wide.right, 0f)
        assertEquals(120f, wide.top, 0f)
        assertEquals(405f, wide.height, 0f)
        assertEquals(525f, wide.bottom, 0f)
        val tall = MouseMapFrame(720, 900, 1080, 2400)
        assertEquals(0f, tall.top, 0f)
        assertEquals(900f, tall.bottom, 0f)
        assertEquals(405f, tall.width, 0f)
        assertEquals(157.5f, tall.left, 0f)
        assertEquals(562.5f, tall.right, 0f)
    }

    @Test fun everyDisplayFitsTheLargestCentredRectangleWithoutStretchingEitherAxis() {
        for ((w, h) in listOf(1382 to 161, 161 to 1382, 2130 to 980, 800 to 800, 639 to 480)) {
            for ((columns, rows) in listOf(1920 to 1080, 1920 to 1200, 1080 to 2400, 800 to 800)) {
                val frame = MouseMapFrame(w, h, columns, rows)
                assertEquals(w.toFloat(), frame.left + frame.right, .001f)
                assertEquals(h.toFloat(), frame.top + frame.bottom, .001f)
                assertTrue(frame.left >= 0f && frame.top >= 0f)
                assertTrue(frame.left == 0f || frame.top == 0f)
                assertEquals(frame.width / columns, frame.height / rows, .000001f)
            }
        }
    }

    @Test fun letterboxedDisplaysKeepAllFourCornersAndTheCentre() {
        for ((columns, rows) in listOf(1920 to 1080, 1080 to 1920)) {
            val frame = if (columns > rows) MouseMapFrame(1382, 161, columns, rows)
                else MouseMapFrame(161, 1382, columns, rows)
            val maxX = columns - 1
            val maxY = rows - 1
            for (x in listOf(0, 1, maxX - 1, maxX)) for (y in listOf(0, 1, maxY - 1, maxY)) {
                assertTrue(frame.contains(frame.cursorX(x), frame.cursorY(y)))
            }
            assertEquals(0, frame.column(frame.left))
            assertEquals(0, frame.row(frame.top))
            assertEquals(maxX, frame.column(frame.right - 1))
            assertEquals(maxY, frame.row(frame.bottom - 1))
            assertEquals(columns / 2, frame.column((frame.left + frame.right) / 2f))
            assertEquals(rows / 2, frame.row((frame.top + frame.bottom) / 2f))
        }
    }

    @Test fun aTapOnlyPositionsAndDoesNotPretendTheCursorAlreadyMoved() {
        assertTrue(map.down(2, 360f, 322.5f))
        map.up(2, 360f, 322.5f)
        assertEquals(listOf("first position 960 540"), events)
        assertEquals(remote, map.position)
        assertEquals(-1, map.pointer)
    }

    @Test fun onlyTouchesStartingInsideCanPositionIncludingDragsPastTheEdges() {
        assertFalse(map.down(5, 100f, 119f))
        map.move(5, 200f, 250f)
        map.up(5, 200f, 250f)
        assertFalse(map.down(0, 45f, 525f))
        assertFalse(map.down(1, 720f, 200f))
        assertTrue(events.isEmpty())
        assertTrue(map.down(0, 0f, 120f))
        map.move(0, 721f, 550f)
        map.move(0, 900f, 640f)
        map.up(0, -100f, 580f)
        assertEquals(listOf("first position 0 0", "first position 1919 1079", "first position 0 1079"), events)
    }

    @Test fun coordinateReportsPreserveTheOriginalPointerAndIgnoreOtherFingers() {
        val frame = map.frame
        map.down(6, 100f, 150f)
        val actual = remote.copy(x = 860, y = 950)
        map.bind("first", actual, 720, 645)
        assertSame(frame, map.frame)
        assertEquals(actual, map.position)
        assertFalse(map.down(2, 719f, 524f))
        map.move(2, 719f, 524f)
        map.up(2, 719f, 524f)
        assertEquals(6, map.pointer)
        map.move(6, 360f, 322.5f)
        map.up(6, 719f, 524f)
        assertEquals(3, events.size)
        assertEquals("first position 1919 1079", events.last())
    }

    @Test fun replacingTicketOrScreenOrLosingFocusCancelsWithoutReplaying() {
        map.down(5, 300f, 300f)
        map.bind("second", remote, 720, 645)
        map.up(5, 719f, 524f)
        map.down(6, 0f, 120f)
        map.bind("second", MousePosition(1080, 1920, 0, 0), 720, 645)
        map.move(6, 450f, 350f)
        map.down(7, 360f, 200f)
        map.resize(500, 800)
        map.up(7, 400f, 750f)
        map.down(9, 400f, 750f)
        map.cancel()
        map.up(9, 320f, 450f)
        assertEquals(4, events.size)
        assertEquals("second position 0 0", events[1])
    }

    @Test fun noPositionOrRejectedSendLeavesNoPendingGesture() {
        map.bind("", remote, 720, 645)
        assertNull(map.frame)
        assertFalse(map.down(1, 100f, 120f))
        map.bind("first", null, 720, 645)
        assertFalse(map.down(1, 100f, 120f))
        map.bind("first", remote, 720, 645)
        connected = false
        assertFalse(map.down(1, 360f, 322.5f))
        connected = true
        map.up(1, 180f, 200f)
        assertEquals(1, events.size)
        assertTrue(map.down(2, 360f, 322.5f))
        assertEquals(2, events.size)
    }

    @Test fun landscapeLetterboxesAreInertAndTheTaskbarAndPointerShareOneProjection() {
        val icon = MouseIcon.fromPixels(IntArray(1024) { 0xff223344.toInt() })
        val button = MouseBarItem(1620, 1032, 1680, 1080, icon)
        val bar = MouseWindow("bar", 0, 1032, 1920, 1080, items = listOf(button))
        map.resize(1800, 720)
        map.bind("first", remote, 1800, 720, listOf(bar))
        val frame = requireNotNull(map.frame)
        assertEquals(260f, frame.left, 0f)
        assertEquals(1540f, frame.right, 0f)
        for (x in listOf(0f, 259.99f, 1540f, 1799f)) {
            assertFalse(map.down(1, x, 300f))
            map.move(1, 800f, 300f)
            map.up(1, 1200f, 300f)
        }
        assertTrue(events.isEmpty())
        val spot = requireNotNull(map.desktop).iconSpots(0, 2f).single()
        val centreX = (spot.left + spot.right) / 2
        val centreY = (spot.top + spot.bottom) / 2
        assertTrue(map.down(2, centreX, centreY))
        map.up(2, centreX, centreY)
        assertEquals(listOf("first position 1650 1056"), events)
        assertEquals(centreX, frame.cursorX(1650), .5f)
        assertEquals(centreY, frame.cursorY(1056), .5f)
    }

    @Test fun pressDuringPositioningContinuesFromTheCurrentContactUntilRelease() {
        assertTrue(map.down(3, 180f, 255f))
        map.setDragMode(true)
        map.move(3, 180f, 255f)
        map.move(3, 270f, 210f)
        map.setDragMode(true)
        map.bind("first", remote.copy(x = 900, y = 80), 720, 645,
            listOf(MouseWindow("active", 400, 10, 900, 400)))
        map.move(3, 360f, 300f)
        map.setDragMode(false)
        map.move(3, 400f, 310f)
        map.up(3, 719f, 524f)
        assertEquals(-1, map.pointer)
        assertEquals(listOf("first position 480 360", "first move 240 -120", "first move 240 240"), events)
        assertTrue(map.down(5, 360f, 322.5f))
        map.setDragMode(false)
        map.up(5, 450f, 390f)
        assertEquals("first position 1200 720", events.last())
    }

    @Test fun pressingFirstMakesEachContactAnAnchorAndNeverClicksOrJumps() {
        map.setDragMode(true)
        assertFalse(map.down(9, 10f, 0f))
        assertTrue(map.down(6, 135f, 240f))
        assertFalse(map.down(8, 600f, 240f))
        map.up(8, 620f, 260f)
        map.up(6, 135f, 240f)
        assertTrue(events.isEmpty())
        assertTrue(map.down(1, 585f, 240f))
        map.move(1, 495f, 255f)
        map.up(1, 495f, 255f)
        assertTrue(map.down(4, 45f, 210f))
        map.up(4, 135f, 300f)
        map.setDragMode(false)
        assertEquals(listOf("first move -240 40", "first move 240 240"), events)
    }

    @Test fun largeReceiverDragsStayWithinProtocolLimitsAndPreserveTheDistance() {
        map.bind("first", MousePosition(15360, 8640, 0, 0), 720, 645)
        map.setDragMode(true)
        assertTrue(map.down(7, 0f, 524f))
        map.up(7, 719f, 120f)
        val deltas = events.map { event ->
            val parts = event.split(" ")
            assertEquals("move", parts[1])
            val x = parts[2].toInt()
            val y = parts[3].toInt()
            assertTrue(x in 1..4096 && y in -4096..-1)
            x to y
        }
        assertEquals(15359, deltas.sumOf { it.first })
        assertEquals(-8639, deltas.sumOf { it.second })
    }

    @Test fun draggingAcrossMonitorsReanchorsAndCancelledContactsNeverSendAnAbsolutePosition() {
        map.setDragMode(true)
        assertTrue(map.down(2, 150f, 200f))
        map.bind("first", MousePosition(1440, 900, 10, 30), 720, 645)
        map.resize(1440, 900)
        map.move(2, 600f, 300f)
        assertTrue(events.isEmpty())
        map.move(2, 650f, 310f)
        map.finishStroke()
        map.up(2, 820f, 390f)
        assertTrue(map.down(4, 700f, 420f))
        map.up(4, 625f, 390f)
        assertEquals(listOf("first move 50 10", "first move -75 -30"), events)
    }

    @Test fun interruptionOrFailedDragDoesNotRepeatOrLeakIntoTheNextTicket() {
        map.setDragMode(true)
        map.down(1, 90f, 180f)
        map.cancel()
        map.up(1, 180f, 225f)
        map.setDragMode(true)
        map.down(2, 90f, 180f)
        map.resize(1500, 600)
        map.move(2, 350f, 200f)
        map.cancel()
        map.setDragMode(true)
        map.down(3, 650f, 100f)
        map.bind("second", remote, 1500, 600)
        map.up(3, 700f, 300f)
        assertTrue(events.isEmpty())
        map.down(1, 750f, 300f)
        map.setDragMode(true)
        connected = false
        map.move(1, 850f, 300f)
        connected = true
        map.up(1, 900f, 360f)
        assertEquals(listOf("second position 960 540", "second move 180 0"), events)
        assertEquals(-1, map.pointer)
    }
}
