package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test

class DesktopVideoTest {
    @Test fun waitingForRecoveryDoesNotRefillTheRetryBudget() {
        val progress = DesktopProgress()
        assertFalse(progress.started)
        repeat(4) { n ->
            val time = n * 10_100L
            assertFalse(progress.stableAtDisplay(time))
            assertTrue(progress.started)
            assertFalse(progress.stableAtDisplay(time + 100))
        }
        repeat(50) { assertFalse(progress.stableAtDisplay(40_400L + it * 200)) }
        assertTrue(progress.stableAtDisplay(50_400))
        assertFalse(progress.stableAtDisplay(51_600))
    }

    @Test fun resyncIsAndroidOnlyAndRequiresAnExplicitReply() {
        assertTrue(DesktopRecovery.supported("android", "readySync"))
        assertFalse(DesktopRecovery.supported("android", "ready"))
        assertFalse(DesktopRecovery.supported("windows", "readySync"))
        assertFalse(DesktopRecovery.supported(null, "readySync"))
        val legacy = DesktopBarrier(false)
        assertThrows(IllegalStateException::class.java) { legacy.receive(0, 5) }
        val barrier = DesktopBarrier(true)
        assertThrows(IllegalStateException::class.java) { barrier.receive(0, 0) }
        assertThrows(IllegalStateException::class.java) { barrier.receive(-1, 5) }
        assertThrows(IllegalStateException::class.java) { barrier.receive(-2, 5) }
        repeat(3) {
            val sent = 5 + 6 * it
            barrier.receive(0, sent)
            assertTrue(barrier.requested)
            assertThrows(IllegalStateException::class.java) { barrier.receive(0, sent) }
            assertThrows(IllegalStateException::class.java) { barrier.receive(-1, sent) }
            barrier.draining(sent + 1) // A write already in progress finishes before the marker.
            assertFalse(barrier.resumed)
            assertThrows(IllegalStateException::class.java) { barrier.restart() }
            barrier.receive(-1, sent + 1)
            assertTrue(barrier.resumed)
            barrier.restart()
            assertFalse(barrier.requested)
            assertThrows(IllegalStateException::class.java) { barrier.receive(0, sent + 1) }
        }
    }

    @Test fun entireWindowOfLateFramesCannotRevealCoveredTextureOrExtendRecovery() {
        val display = DesktopPresentation(true, 0, true)
        assertTrue(display.present(100, 50, 50))
        assertTrue(display.checkTime(1299, 50))
        assertFalse(display.covered)
        assertTrue(display.checkTime(1300, 50))
        assertTrue(display.covered)
        for (seq in 51..55) {
            assertFalse(display.present(8910L + seq, seq, seq))
            assertEquals(50, display.displayed)
        }
        assertTrue(display.checkTime(10_099, 55))
        assertFalse(display.checkTime(10_100, 55))
        assertFalse(display.present(10_101, 56, 56))
        val fresh = DesktopPresentation(true, 9000, true)
        assertFalse(fresh.present(9040, 56, 55))
        assertTrue(fresh.present(9075, 56, 56))
        assertFalse(DesktopPresentation(true, 0, true).checkTime(3000, 0))
    }

    @Test fun androidStallCoversOldImageThenResumesOnlyOnANewRenderedFrame() {
        val display = DesktopPresentation(true, 0)
        assertTrue(display.present(100, 943, 943))
        assertTrue(display.checkTime(1299, 944))
        assertFalse(display.covered)
        assertTrue(display.checkTime(1300, 944))
        assertTrue(display.covered)
        assertFalse(display.present(1450, 944, 944)) // queued before the stall
        assertFalse(display.present(1500, 945, 944)) // decoder has not released it
        assertEquals(943, display.displayed)
        assertTrue(display.present(1550, 945, 945))
        assertFalse(display.covered)
        assertEquals(2750L, display.deadline)
        assertTrue(display.checkTime(2751, 945))
        assertTrue(display.checkTime(4549, 945))
        assertFalse(display.checkTime(4550, 945))
        assertFalse(display.present(4551, 946, 946))
    }

    @Test fun delayedTimeoutCannotExtendTheLimitOrReviveAFirstPicture() {
        val display = DesktopPresentation(true, 500)
        assertFalse(display.checkTime(3500, 5))
        assertFalse(display.present(3500, 5, 5))
        val stalled = DesktopPresentation(true, 0)
        assertTrue(stalled.present(55, 1, 1))
        assertFalse(stalled.checkTime(3056, 2))
        val windows = DesktopPresentation(false, 0)
        assertTrue(windows.present(55, 1, 1))
        assertFalse(windows.checkTime(1255, 2))
    }

    @Test fun textureLatchAndReleaseCanArriveInEitherOrderWithoutInventingAcks() {
        val display = DesktopPresentation(true, 0)
        display.updated()
        repeat(3) {
            assertFalse(display.present(100L + 17 * it, 0, 5))
            assertTrue(display.recheck())
        }
        assertTrue(display.present(160, 5, 5))
        assertFalse(display.recheck())
        display.updated()
        assertFalse(display.present(190, 6, 5))
        assertTrue(display.recheck())
        assertTrue(display.present(207, 6, 6))
        assertFalse(display.present(208, 6, 6))
        display.updated()
        repeat(6) { assertTrue(display.recheck()) }
        assertFalse(display.recheck())
        assertEquals(1407L, display.deadline)
    }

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
