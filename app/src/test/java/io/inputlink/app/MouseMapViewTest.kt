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
        assertEquals(405, wide.height)
        assertEquals(525f, wide.bottom, 0f)
        val tall = MouseMapFrame(720, 900, 1080, 2400)
        assertEquals(0f, tall.top, 0f)
        assertEquals(900f, tall.bottom, 0f)
        assertEquals(405, tall.width)
        assertEquals(157.5f, tall.left, 0f)
        assertEquals(562.5f, tall.right, 0f)
    }

    @Test fun evenCompressedAxesKeepAllFourCornersAndTheCentre() {
        for (frame in listOf(MouseMapFrame(1382, 161, 1920, 1080),
            MouseMapFrame(161, 1382, 1080, 1920))) {
            assertEquals(0f, frame.left, 0f)
            assertEquals(0f, frame.top, 0f)
            val wide = frame.width > frame.height
            val maxX = if (wide) 1919 else 1079
            val maxY = if (wide) 1079 else 1919
            for (x in listOf(0, 1, maxX - 1, maxX)) for (y in listOf(0, 1, maxY - 1, maxY)) {
                assertTrue(frame.contains(frame.cursorX(x), frame.cursorY(y)))
            }
            assertEquals(0, frame.column(0f))
            assertEquals(0, frame.row(0f))
            assertEquals(maxX, frame.column(frame.right - 1))
            assertEquals(maxY, frame.row(frame.bottom - 1))
            assertEquals((maxX + 1) / 2, frame.column(frame.right / 2))
            assertEquals((maxY + 1) / 2, frame.row(frame.bottom / 2))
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
}
