package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MouseWindowDrawingTest {
    private val receiver = MousePosition(1920, 1080, 0, 0)
    private val map = MouseMapFrame(720, 645, receiver.width, receiver.height)
    private val active = MouseWindow("active", 480, 270, 1440, 810)
    private val window = MouseWindow("window", 0, 0, 960, 1080)
    private val bar = MouseWindow("bar", 0, 1032, 1920, 1080)

    @Test fun overlappingWindowsAndTaskbarKeepTheirOrderAndExclusiveEdges() {
        val desktop = MouseDesktop(map, listOf(window, active, bar))
        assertEquals("1920 × 1080  ·  2 个窗口", desktop.caption)
        assertEquals(listOf(
            MouseWindowBox("window", 0f, 120f, 360f, 525f),
            MouseWindowBox("active", 180f, 221.25f, 540f, 423.75f),
            MouseWindowBox("bar", 0f, 507f, 720f, 525f)
        ), desktop.layers)
        assertEquals(507f, desktop.labelBottom, .001f)
        val pixel = map.project(MouseWindow("window", 1919, 1079, 1920, 1080))
        assertEquals(.375f, pixel.width, .001f)
        assertEquals(.375f, pixel.height, .001f)
        assertEquals(map.right, pixel.right, 0f)
        assertEquals(map.bottom, pixel.bottom, 0f)
    }

    @Test fun portraitAndSideBarsLeaveTheResolutionClearWithoutShrinkingWindows() {
        val frame = MouseMapFrame(720, 900, 1080, 2400)
        val desktop = MouseDesktop(frame, listOf(
            MouseWindow("active", 0, 0, 1080, 2400),
            MouseWindow("bar", 0, 0, 1080, 80),
            MouseWindow("bar", 0, 80, 48, 2400),
            MouseWindow("bar", 0, 2304, 1080, 2400)
        ))
        assertEquals(MouseWindowBox("active", 157.5f, 0f, 562.5f, 900f), desktop.layers.first())
        assertEquals(175.5f, desktop.labelLeft, .001f)
        assertEquals(30f, desktop.labelTop, .001f)
        assertEquals(864f, desktop.labelBottom, .001f)
    }

    @Test fun compressedDesktopPreservesSharedEdgesAndThePositioningCentre() {
        val frame = MouseMapFrame(1382, 161, 1920, 1080)
        val left = frame.project(window)
        val right = frame.project(MouseWindow("active", 960, 0, 1920, 1080))
        assertEquals(left.right, right.left, 0f)
        assertEquals(960, frame.column(right.left))
        assertEquals(540, frame.row(right.height / 2))
        assertEquals(frame.bottom, right.bottom, 0f)
    }

    @Test fun movingWindowsDoNotCancelOrSendExtraPositionsAndDisconnectClearsTheLayout() {
        val positions = mutableListOf<Pair<Int, Int>>()
        val gesture = MouseMapGesture { _, kind, x, y ->
            assertEquals("position", kind)
            positions.add(x to y)
        }
        gesture.bind("id", receiver, 720, 645, listOf(window))
        assertTrue(gesture.down(2, 360f, 322.5f))
        gesture.bind("id", receiver, 720, 645, listOf(active, window))
        val desktop = requireNotNull(gesture.desktop)
        assertEquals(listOf("active", "window"), desktop.layers.map { it.kind })
        gesture.bind("id", receiver.copy(x = 960, y = 540), 720, 645, listOf(active, window))
        assertSame(desktop, gesture.desktop)
        gesture.bind("id", receiver, 720, 645, emptyList())
        assertNull(gesture.desktop)
        gesture.move(2, 719f, 524f)
        gesture.bind("id", receiver, 720, 645, listOf(active))
        gesture.bind("", null, 720, 645, listOf(active))
        assertNull(gesture.desktop)
        gesture.bind("next", receiver, 720, 645)
        gesture.up(2, 50f, 200f)
        assertNull(gesture.desktop)
        assertEquals(listOf(960 to 540, 1919 to 1079), positions)
    }

    @Test fun layoutBeforeMeasurementIsProjectedOnceTheViewHasSpace() {
        val gesture = MouseMapGesture { _, _, _, _ -> false }
        val windows = List(128) { i -> MouseWindow("window", i, i, i + 1, i + 1) }
        gesture.bind("id", receiver, 0, 0, windows)
        assertNull(gesture.desktop)
        gesture.resize(720, 645)
        assertEquals(windows.map(map::project), gesture.desktop?.layers)
        gesture.resize(1440, 1290)
        assertEquals(.75f, requireNotNull(gesture.desktop).layers.first().width, .001f)
    }
}
