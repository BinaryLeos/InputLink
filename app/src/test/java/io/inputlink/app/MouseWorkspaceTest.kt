package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test

class MouseWorkspaceTest {
    private val monitor = MousePosition(1920, 1080, 0, 0)
    private val density = 1.875f

    @Test fun phoneKeepsOriginalPadHeightAndMovesTheDisplayAndPadDown() {
        val area = mouseAreas(720, 1164, 1600, density, MouseLayout.SINGLE, monitor, true, false, false)
        assertEquals(640, area.originalHeight)
        val pad = area.pad
        assertEquals(668, pad.width)
        assertEquals(516 + 67, pad.y)
        val parts = mouseBounds(MouseLayout.SINGLE, pad.width, pad.height, density, originalHeight = 640)
        assertEquals(439, parts.getValue(MousePart.PAD).height)
        assertEquals(124, parts.getValue(MousePart.LEFT).height)
        assertEquals(157, parts.getValue(MousePart.LEFT).width)
        assertEquals(720, area.display.width)
        assertEquals(405, area.display.height)
        assertTrue(area.display.y > 56)
        assertTrue(area.display.y + area.display.height <= pad.y)
    }

    @Test fun onlyPhonesWithCoordinatesOfferRotation() {
        for (phone in listOf(false, true)) for (point in listOf(null, monitor)) {
            val area = mouseAreas(720, 1164, 1600, density, MouseLayout.BUTTONS_LEFT, point, phone, false, true)
            assertEquals(phone && point != null, area.rotate != null)
            assertEquals(640, area.pad.height)
        }
    }

    @Test fun landscapeRailHasFourKeysAndNeverCoversTheDisplay() {
        for (left in listOf(false, true)) {
            val area = mouseAreas(1600, 720, 720, density, MouseLayout.SINGLE_SWAPPED, monitor, true, true, left)
            val parts = mouseBounds(MouseLayout.SINGLE_SWAPPED, area.pad.width, area.pad.height, density, left, true)
            assertEquals(listOf(MousePart.HAND, MousePart.LEFT, MousePart.WHEEL, MousePart.RIGHT),
                parts.keys.sortedBy { parts.getValue(it).y })
            assertEquals(left, area.pad.x < area.display.x)
            val frame = MouseMapFrame(area.display.width, area.display.height, 1920, 1080)
            assertEquals(720f, frame.height, .01f)
            assertEquals(1280f, frame.width, .01f)
        }
    }

    @Test fun cameraStripCanFitReturnButtonOnlyIfTheCornerIsClear() {
        for (left in listOf(false, true)) for (notchLeft in listOf(false, true)) {
            fun layout(free: Int): MouseAreas {
                val edges = if (notchLeft) MouseEdges(128, 0, free, 0) else MouseEdges(0, 128, 0, free)
                return mouseAreas(1600, 720, 720, density, MouseLayout.SINGLE,
                    monitor, true, true, left, edges)
            }
            val safe = layout(110)
            val button = safe.rotate!!
            assertTrue(if (notchLeft) button.x + button.width <= 128 else button.x >= 1472)
            assertEquals(720f, MouseMapFrame(safe.display.width, 720, 1920, 1080).height, .01f)
            for (box in listOf(safe.display, safe.pad, layout(24).rotate!!)) {
                assertTrue(if (notchLeft) box.x >= 128 else box.x + box.width <= 1472)
            }
        }
    }

    @Test fun controlsNeverBlockPointerTargetsEvenWithShortOrTallDisplays() {
        for (wide in listOf(false, true)) for (left in listOf(false, true))
            for (d in listOf(1f, 1.875f, 3.5f)) for (w in listOf(240, 720, 1280, 1600))
                for (h in listOf(0, 105, 360, 580, 720, 1036, 1600))
                    for ((cols, rows) in listOf(1920 to 1080, 1920 to 1200, 900 to 1600, 1000 to 1000)) {
                        val point = MousePosition(cols, rows, 0, 0)
                        val area = mouseAreas(w, h, h, d, MouseLayout.SINGLE, point, true, wide, left)
                        val rect = area.display
                        val frame = MouseMapFrame(rect.width, rect.height, cols, rows)
                        for (control in listOfNotNull(area.pad, area.rotate, area.caption)) {
                            assertTrue(control.x >= 0 && control.y >= 0 && control.height >= 0 && control.width >= 0)
                            assertTrue(control.x + control.width <= w && control.y + control.height <= h)
                            assertTrue(control.x + control.width <= rect.x + frame.left ||
                                control.x >= rect.x + frame.right || control.y + control.height <= rect.y + frame.top ||
                                control.y >= rect.y + frame.bottom)
                        }
                    }
    }
}
