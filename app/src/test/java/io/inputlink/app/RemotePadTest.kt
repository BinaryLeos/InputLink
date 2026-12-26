package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePadTest {
    private val pad = RemotePad()

    @Test fun onlyTheRoundThumbAcceptsATouch() {
        for ((x, y) in listOf(.4f to .4f, -.8f to 0f, 0f to .8f, 1f to 1f)) {
            assertFalse(pad.down(3, x, y))
            assertFalse(pad.move(3, 0f, 0f, 1f))
            assertFalse(pad.move(3, -1f, 0f, 1f))
            assertFalse(pad.active)
            assertNull(pad.push)
        }
        assertTrue(pad.down(3, RemotePad.THUMB, 0f))
        assertNull(pad.push)
    }

    @Test fun originIsTheFingerEvenNearTheEdgeAndDownDoesNotMove() {
        assertTrue(pad.down(7, .46f, -.15f))
        assertEquals(.46f, pad.originX, .0001f)
        assertEquals(-.15f, pad.originY, .0001f)
        assertNull(pad.push)
        assertFalse(pad.move(7, .45f, -.14f, 1f))
        // Still on the right of the idle centre, but left of the actual touch.
        assertTrue(pad.move(7, .14f, -.15f, 1f))
        assertEquals("left", pad.push?.direction)
        assertTrue(pad.move(7, .46f, -.15f, 1f))
        assertNull(pad.push)
        assertTrue(pad.active)
    }

    @Test fun onePointerControlsTheWholeGestureAndReleaseResetsIt() {
        pad.down(5, -.4f, 0f)
        assertFalse(pad.down(9, 0f, 0f))
        assertFalse(pad.move(9, 1f, 1f, 1f))
        assertNull(pad.push)
        assertTrue(pad.move(5, -.4f, -1f, 1f))
        assertFalse(pad.move(9, 1f, 1f, 1f))
        assertEquals("up", pad.push?.direction)
        pad.stop()
        assertFalse(pad.active)
        assertZero(pad.originX, pad.originY, pad.thumbX, pad.thumbY)
        assertNull(pad.push)
        assertFalse(pad.move(5, -.4f, -2f, 1f))
        assertTrue(pad.down(9, .2f, .14f))
        assertNull(pad.push)
    }

    @Test fun holdingFurtherAcceleratesWithoutAnExtraInitialStep() {
        pad.down(1, 0f, 0f)
        assertTrue(pad.move(1, .3f, 0f, 1f))
        val slow = requireNotNull(pad.push)
        assertFalse(pad.move(1, 2f, 0f, 1f))
        assertTrue(requireNotNull(pad.push).intervalMs < slow.intervalMs)
        assertTrue(pad.move(1, 0f, -1f, 1f))
        assertEquals("up", pad.push?.direction)
        assertTrue(pad.move(1, .01f, .02f, 1f))
        assertNull(pad.push)
    }

    @Test fun verticalPushesRepeatAtHalfRateIncludingAtTheSpeedLimit() {
        for (speed in listOf(.65f, 1f, 1.5f, 3f)) {
            for (radius in listOf(.25f, .5f, 1f, 1.8f)) {
                for (sign in listOf(-1f, 1f)) {
                    val horizontal = requireNotNull(remotePush(radius * sign, 0f, speed))
                    val vertical = requireNotNull(remotePush(0f, radius * sign, speed))
                    assertTrue(horizontal.intervalMs > 0L)
                    assertEquals(330L, horizontal.initialDelayMs)
                    assertEquals(2 * horizontal.initialDelayMs, vertical.initialDelayMs)
                    assertEquals(2 * horizontal.intervalMs, vertical.intervalMs)
                }
            }
        }
    }

    @Test fun holdingVerticallyUpdatesTheRateWithoutRetriggeringTheFirstStep() {
        pad.down(2, .3f, .2f)
        assertTrue(pad.move(2, .3f, .8f, 1f))
        val slow = requireNotNull(pad.push)
        repeat(15) { assertFalse(pad.move(2, .3f, 2f, 1.5f)) }
        assertTrue(requireNotNull(pad.push).intervalMs < slow.intervalMs)
        assertEquals("down", pad.push?.direction)
        assertTrue(pad.move(2, 1f, .4f, 1f))
        assertEquals("right", pad.push?.direction)
        assertTrue(pad.move(2, .3f, -1f, 1f))
        assertEquals("up", pad.push?.direction)
        assertTrue(pad.move(2, .3f, .2f, 1f))
        assertNull(pad.push)
        assertTrue(pad.move(2, .3f, -.8f, 1f))
        assertEquals("up", pad.push?.direction)
        pad.stop()
        assertTrue(pad.down(7, .2f, 0f))
        assertTrue(pad.move(7, .2f, -.6f, 1f))
    }

    @Test fun diagonalJitterDoesNotTriggerExtraStepsDuringVerticalRepeat() {
        pad.down(4, 0f, 0f)
        assertTrue(pad.move(4, .2f, .5f, 1f))
        for (x in listOf(.48f, .52f, .47f, .54f)) {
            assertFalse(pad.move(4, x, .5f, 1f))
            assertEquals("down", pad.push?.direction)
        }
        assertTrue(pad.move(4, .05f, .08f, 1f))
        assertNull(pad.push)
    }

    @Test fun shiftedOuterRingFitsCompactAndRegularToolbars() {
        for ((width, height) in listOf(64 to 68, 85 to 96, 96 to 96, 178 to 178, 253 to 252)) {
            val r = RemotePad.radius(width, height)
            val fullReach = r + RemotePad.THUMB * r
            assertTrue(fullReach <= width / 2f + .001f)
            assertTrue(fullReach <= height / 2f + .001f)
        }
    }

    private fun assertZero(vararg values: Float) {
        for (value in values) assertEquals(0f, value, 0f)
    }
}
