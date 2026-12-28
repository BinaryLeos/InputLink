package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MouseTouchTest {
    private var time = 10L
    private var delay: Long? = null
    private var reject = false
    private val paths = mutableListOf<TouchStroke>()
    private val callbacks = mutableListOf<((Boolean) -> Unit)?>()
    private val touch = MouseTouchQueue(580L, { time }, { delay = it }) { path, done ->
        paths += path
        callbacks += done
        !reject.also { reject = false }
    }

    private fun input(kind: String, x: Int = 200, y: Int = 400, wheel: Int = 0) =
        touch.accept(kind, x, y, wheel, 600, 840)

    private fun finish(index: Int = callbacks.lastIndex, success: Boolean = true) =
        requireNotNull(callbacks[index])(success)

    @Test fun aTapAndAnImmediateSecondTapWaitForThePrecedingUp() {
        input("move")
        repeat(2) {
            input("leftDown")
            input("leftUp")
        }
        assertEquals(1, paths.size)
        repeat(4) { finish() }
        val down = TouchStroke(200, 400, open = true)
        assertEquals(listOf(down, down.lift(), down, down.lift()), paths)
        assertNull(delay)
    }

    @Test fun aDragJoinsExactEndpointsAndCombinesMoveBursts() {
        input("leftDown")
        repeat(200) { input("move", it, 0) }
        input("hold")
        finish()
        assertEquals(TouchStroke(200, 400, 199, 0, continued = true, open = true), paths.last())
        finish()
        input("move", 199, 0)
        input("wheel", wheel = 1)
        input("rightDown")
        input("rightUp")
        assertEquals(2, paths.size)
        input("move", 300, 300)
        input("move", 570, 800)
        input("leftUp", 599, 839)
        finish()
        assertEquals(TouchStroke(300, 300, 599, 839, continued = true), paths.last())
        finish()
        input("move")
        assertEquals(4, paths.size)
    }

    @Test fun rightClickCompletesOneLongPressAtItsOriginalPosition() {
        input("rightDown", 5, 6)
        input("rightUp")
        finish()
        input("move")
        input("hold")
        input("leftDown")
        input("leftUp")
        assertEquals(580L, delay)
        assertEquals(1, paths.size)
        touch.wake()
        assertEquals(TouchStroke(5, 6, continued = true), paths.last())
        finish()
        assertNull(delay)
        touch.wake()
        assertEquals(2, paths.size)
    }

    @Test fun fastWheelKeepsOneBoundedSwipeAndReversesWithoutBacklog() {
        input("wheel", 10, 839, 1)
        repeat(120) { input("wheel", 10, 839, 1) }
        assertEquals(1, paths.size)
        finish()
        assertEquals(2, paths.size)
        assertEquals(60, paths[0].toY - paths[0].y)
        assertEquals(240, paths[1].toY - paths[1].y)
        input("wheel", 10, 0, 1)
        input("wheel", 10, 0, -1)
        finish()
        finish()
        assertEquals(3, paths.size)
        assertEquals(-60, paths.last().toY - paths.last().y)
        paths.forEach {
            assertTrue(it.x == 10 && it.toX == 10 && it.y in 1..838 && it.toY in 1..838)
            assertFalse(it.continued || it.open)
        }
    }

    @Test fun releaseEndsOnlyTheCurrentTouchAndOldCallbacksCannotAffectANewOne() {
        input("leftDown")
        input("move", 320, 321)
        input("release")
        touch.cancel()
        assertEquals(listOf(TouchStroke(200, 400, open = true), TouchStroke(200, 400, continued = true)), paths)
        input("leftDown")
        input("leftUp")
        finish(0)
        assertEquals(3, paths.size)
        finish()
        finish()
        assertEquals(4, paths.size)
    }

    @Test fun interruptedRightClickAndExpiredDispatchNeverLeaveADelayedClick() {
        input("rightDown")
        finish()
        touch.cancel()
        touch.wake()
        assertEquals(2, paths.size)
        input("leftDown")
        touch.wake()
        finish(2)
        input("leftUp")
        assertEquals(4, paths.size)
        input("wheel", wheel = -1)
        input("leftDown")
        input("leftUp")
        time += 501
        finish()
        assertEquals(5, paths.size)
        assertNull(delay)
    }

    @Test fun aRejectedContinuationCanOnlyReleaseTheLastAcceptedEndpoint() {
        input("leftDown")
        finish()
        reject = true
        input("move", 300, 301)
        assertEquals(TouchStroke(200, 400, continued = true), paths.last())
        input("move")
        input("leftUp")
        assertEquals(3, paths.size)
        input("leftDown")
        input("leftUp")
        finish(success = false)
        assertEquals(4, paths.size)
        assertNull(delay)
    }
}
