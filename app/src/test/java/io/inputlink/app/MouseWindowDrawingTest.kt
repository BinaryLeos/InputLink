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
    private val icon = MouseIcon.fromPixels(IntArray(MouseIcon.SIDE * MouseIcon.SIDE) { 0xff263b83.toInt() })

    private fun checkInside(spot: MouseIconSpot, box: MouseWindowBox) {
        assertTrue(spot.size > 0 && spot.left >= box.left && spot.top >= box.top)
        assertTrue(spot.right <= box.right && spot.bottom <= box.bottom)
    }

    @Test fun windowsUseTheUpperLeftAndOldLayoutsDoNotInventIcons() {
        val desktop = MouseDesktop(map, listOf(window, active.copy(icon = icon), bar))
        assertTrue(desktop.iconSpots(0, 2f).isEmpty())
        assertTrue(desktop.iconSpots(2, 2f).isEmpty())
        val spot = desktop.iconSpots(1, 2f).single()
        checkInside(spot, desktop.layers[1])
        assertEquals(40f, spot.size, .001f)
        assertEquals(188f, spot.left, .001f)
        assertEquals(229.25f, spot.top, .001f)
    }

    @Test fun aCoveredCornerUsesTheNearestGapBetweenHigherWindows() {
        val desktop = MouseDesktop(map, listOf(window.copy(icon = icon),
            MouseWindow("active", 0, 0, 480, 120),
            MouseWindow("window", 0, 120, 240, 720), bar))
        val spot = desktop.iconSpots(0, 2f).single()
        checkInside(spot, desktop.layers.first())
        assertEquals(94f, spot.left, .001f)
        assertEquals(169f, spot.top, .001f)
        for (other in desktop.layers.drop(1)) {
            assertTrue(spot.left >= other.right || spot.right <= other.left ||
                spot.top >= other.bottom || spot.bottom <= other.top)
        }
    }

    @Test fun narrowExposedStripUsesASmallerIconAndFullyHiddenWindowsStayHidden() {
        val behind = window.copy(icon = icon)
        val desktop = MouseDesktop(map, listOf(behind, window.copy(right = 904)))
        val spot = desktop.iconSpots(0, 2f).single()
        checkInside(spot, desktop.layers.first())
        assertTrue(spot.left >= desktop.layers.last().right && spot.size < 21f)
        assertTrue(MouseDesktop(map, listOf(behind, window)).iconSpots(0, 2f).isEmpty())
        assertTrue(MouseDesktop(map, listOf(behind.copy(right = 3))).iconSpots(0, 2f).isEmpty())
    }

    @Test fun taskbarIconsStayCentredInTheirOwnHorizontalOrVerticalButtons() {
        val horizontal = bar.copy(items = listOf(MouseBarItem(128, 1032, 184, 1080, icon),
            MouseBarItem(640, 1032, 900, 1080, icon)))
        val vertical = MouseWindow("bar", 1856, 0, 1920, 1080,
            items = listOf(MouseBarItem(1856, 244, 1920, 340, icon)))
        for (strip in listOf(horizontal, vertical)) {
            val desktop = MouseDesktop(map, listOf(strip))
            val spots = desktop.iconSpots(0, 2f)
            assertEquals(strip.items.size, spots.size)
            for ((index, spot) in spots.withIndex()) {
                val item = strip.items[index]
                checkInside(spot, map.projectButton(item))
                assertEquals((item.left + item.right) * .375f, spot.left + spot.right, .001f)
                assertEquals(240f + (item.top + item.bottom) * .375f, spot.top + spot.bottom, .001f)
            }
        }
    }

    @Test fun transparentMarginsHaveNoEffectOnLightAndDarkIconContrast() {
        val pixels = IntArray(1024) { 0x00ffffff }
        assertEquals(0, mouseIconPlate(pixels))
        pixels[500] = 0x80ffffff.toInt()
        val light = mouseIconPlate(pixels)
        pixels[500] = 0x80000000.toInt()
        val dark = mouseIconPlate(pixels)
        assertTrue((light and 255) < (dark and 255))
    }

    @Test fun oneDecodedIconServesWindowAndTaskbarUntilRemovedOrTicketChanges() {
        val desktop = MouseDesktop(map, listOf(active.copy(icon = icon),
            bar.copy(items = listOf(MouseBarItem(0, 1032, 56, 1080, MouseIcon.fromPixels(icon.pixels()))))))
        val spots = desktop.layers.indices.map { desktop.iconSpots(it, 2f) }
        var decoded = 0
        val pool = MouseIconPool { ++decoded }
        assertEquals(1, pool.prepare(spots).size)
        pool.prepare(spots.reversed())
        assertEquals(1, decoded)
        pool.prepare(spots, reset = true)
        assertEquals(2, decoded)
        assertTrue(pool.prepare(emptyList()).isEmpty())
        pool.prepare(spots)
        assertEquals(3, decoded)
    }

    @Test fun iconChangesDoNotInterruptPositioningOrCarryOverToNextSession() {
        val gesture = MouseMapGesture { _, kind, _, _ -> kind == "position" }
        val withIcon = listOf(active.copy(icon = icon))
        assertTrue(gesture.bind("a", receiver, 720, 645, withIcon))
        val old = gesture.desktop
        assertTrue(gesture.down(1, 120f, 240f))
        gesture.bind("a", receiver.copy(x = 12), 720, 645, withIcon)
        assertSame(old, gesture.desktop)
        gesture.bind("a", receiver, 720, 645, listOf(active))
        assertTrue(requireNotNull(gesture.desktop).iconSpots(0, 2f).isEmpty())
        assertEquals(1, gesture.pointer)
        assertTrue(gesture.bind("b", receiver, 720, 645, listOf(active)))
        assertEquals(-1, gesture.pointer)
        assertTrue(requireNotNull(gesture.desktop).iconSpots(0, 2f).isEmpty())
    }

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
