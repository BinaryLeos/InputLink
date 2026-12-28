package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test

class DesktopVideoTest {
    @Test fun headerRejectsOversizeReplayAndInvalidAspectBeforeAllocation() {
        fun frame(seq: Int = 2, width: Int = 960, height: Int = 540, size: Int = 1200) =
            DesktopHeader.valid(1, seq, width, height, size, 1920, 1080)
        assertTrue(frame())
        assertTrue(frame(width = 640, height = 360))
        assertTrue(DesktopHeader.valid(0, 1, 960, 600, 210, 1920, 1200))
        assertTrue(DesktopHeader.valid(5, 6, 540, 960, 1024, 1080, 1920))
        assertFalse(frame(seq = 1))
        assertFalse(frame(seq = 3))
        assertFalse(frame(width = 959))
        assertFalse(frame(width = 1920, height = 1080))
        assertFalse(frame(height = 600))
        assertFalse(frame(size = 1_048_577))
        assertFalse(frame(size = -1))
    }
    @Test fun decoderConfigOnlyContainsNormalisedParameterSets() {
        val frame = byteArrayOf(
            0, 0, 0, 1, 9, 16, // AUD
            0, 0, 1, 103, 100, 9, 0, 0, 3, 1, // SPS with emulation prevention
            0, 0, 0, 1, 104, 66, 2,
            0, 0, 1, 6, 5, // SEI
            0, 0, 0, 1, 101, 5, 6
        )
        val expected = byteArrayOf(0, 0, 0, 1, 103, 100, 9, 0, 0, 3, 1, 0, 0, 0, 1, 104, 66, 2)
        assertArrayEquals(expected, desktopVideoConfig(frame))
        val slices = frame + byteArrayOf(0, 0, 1, 101, 1, 2, 0, 0, 1, 101, 3, 4)
        assertArrayEquals(expected, desktopVideoConfig(slices))
        assertNull(desktopVideoConfig(byteArrayOf(0, 0, 1, 65, 1) + slices))
        for (size in 0..frame.size - 2) assertNull(desktopVideoConfig(frame.copyOf(size)))
        for (missing in listOf(9, 20, 32)) {
            val broken = frame.copyOf()
            broken[missing] = 1
            assertNull(desktopVideoConfig(broken))
        }
        assertNull(desktopVideoConfig(byteArrayOf(0, 0, 1, 103, 0, 0, 1, 104, 1, 0, 0, 1, 101, 1)))
    }

    @Test fun rejectsStaleGenerationMissingFrameAndOversizedAccessUnit() {
        val queue = DesktopVideoFrames(8)
        val data = byteArrayOf(1)
        assertFalse(queue.offer(7, 1, data))
        assertFalse(queue.offer(8, 0, data))
        assertFalse(queue.offer(8, 1, byteArrayOf()))
        assertFalse(queue.offer(8, 1, ByteArray(DesktopVideoFrames.MAX_BYTES + 1)))
        assertTrue(queue.offer(8, 1, ByteArray(DesktopVideoFrames.MAX_BYTES)))
        assertFalse(queue.offer(8, 1, data))
        assertFalse(queue.offer(8, 3, data))
        assertEquals(1, queue.poll()?.seq)
        assertNull(queue.poll())
    }

    @Test fun overloadCannotDiscardAnEarlierReferenceAndCloseDropsPendingFrames() {
        val queue = DesktopVideoFrames(15)
        val max = DesktopVideoFrames.CAPACITY
        for (seq in 1..max) assertTrue(queue.offer(15, seq, byteArrayOf(seq.toByte())))
        assertFalse(queue.offer(15, max + 1, byteArrayOf(88)))
        for (seq in 1..max) {
            val item = queue.poll()!!
            assertEquals(seq, item.seq)
            assertEquals(seq, item.bytes[0].toInt())
        }
        assertTrue(queue.offer(15, max + 1, byteArrayOf(88)))
        queue.close()
        assertNull(queue.poll())
        assertFalse(queue.offer(15, max + 2, byteArrayOf(90)))
        val replacement = DesktopVideoFrames(16)
        assertFalse(replacement.offer(15, 1, byteArrayOf(88)))
        assertTrue(replacement.offer(16, 81, byteArrayOf(90)))
        assertFalse(replacement.offer(16, 83, byteArrayOf(91)))
        assertTrue(replacement.offer(16, 82, byteArrayOf(91)))
    }

    @Test fun presentationTimestampsPreserveSequenceAfterLongRuns() {
        for (seq in listOf(1, 2, 3, 29, 30, 31, 1000000, Int.MAX_VALUE))
            assertEquals(seq, DesktopVideoFrames.sequence(DesktopVideoFrames.pts(seq)))
    }

    @Test fun videoStaysInsideMapAndAlignedWithTheOriginalCursorGrid() {
        for (left in listOf(false, true)) for (phoneWidth in listOf(1201, 1600, 1999))
            for ((w, h) in listOf(1920 to 1080, 1920 to 1200, 900 to 1600, 1000 to 1000, 5120 to 1440)) {
                val point = MousePosition(w, h, w - 1, h - 1)
                val areas = mouseAreas(phoneWidth, 720, 720, 1.875f, MouseLayout.SINGLE, point, true, true, left)
                val area = areas.display
                val rect = desktopVideoBounds(area, point)!!
                val map = MouseMapFrame(area.width, area.height, w, h)
                assertEquals(map.left, (rect.x - area.x).toFloat(), .5f)
                assertEquals(map.top, (rect.y - area.y).toFloat(), .5f)
                assertEquals(map.right, (rect.x + rect.width - area.x).toFloat(), .5f)
                assertEquals(map.bottom, (rect.y + rect.height - area.y).toFloat(), .5f)
                assertEquals(rect, desktopVideoBounds(area, point.copy(x = 0, y = 0)))
                assertTrue(rect.x >= area.x && rect.x + rect.width <= area.x + area.width)
                assertTrue(rect.y >= area.y && rect.y + rect.height <= area.y + area.height)
            }
        val area = MouseBounds(5, 20, 100, 200)
        assertNull(desktopVideoBounds(area, null))
        assertNull(desktopVideoBounds(area, MousePosition(1080, 720, 1080, 0)))
        assertNull(desktopVideoBounds(area.copy(width = 0), MousePosition(1080, 720, 0, 0)))
    }
}
