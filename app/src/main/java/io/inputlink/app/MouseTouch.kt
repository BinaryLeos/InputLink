package io.inputlink.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewConfiguration
import kotlin.math.abs

/** Only the receiver service's main thread touches this state. */
internal class MouseTouch(private val service: AccessibilityService) {
    private val handler = Handler(Looper.getMainLooper())
    private var stroke: StrokeDescription? = null
    private val timer = Runnable { wake() }
    private val touches = MouseTouchQueue(ViewConfiguration.getLongPressTimeout() + 80L,
        SystemClock::uptimeMillis, ::schedule, ::dispatch)

    fun accept(kind: String, x: Int, y: Int, wheel: Int, width: Int, height: Int) =
        touches.accept(kind, x, y, wheel, width, height)

    fun cancel() {
        touches.cancel()
        stroke = null
    }

    private fun wake() = touches.wake()

    private fun schedule(delay: Long?) {
        handler.removeCallbacks(timer)
        if (delay != null) handler.postDelayed(timer, delay)
    }

    private fun dispatch(step: TouchStroke, done: ((Boolean) -> Unit)?): Boolean {
        return try {
            val path = Path().apply {
                moveTo(step.x.toFloat(), step.y.toFloat())
                if (step.toX != step.x || step.toY != step.y) lineTo(step.toX.toFloat(), step.toY.toFloat())
            }
            val next = if (step.continued) {
                stroke?.continueStroke(path, 0, step.ms, step.open) ?: return false
            } else StrokeDescription(path, 0, step.ms, step.open)
            val gesture = GestureDescription.Builder().addStroke(next).build()
            val callback = if (done == null) null else object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription) = done(true)
                override fun onCancelled(gestureDescription: GestureDescription) = done(false)
            }
            if (!service.dispatchGesture(gesture, callback, handler)) return false
            stroke = if (step.open) next else null
            true
        } catch (_: RuntimeException) {
            // The accessibility connection may have closed during dispatch.
            false
        }
    }
}

internal data class TouchStroke(
    val x: Int, val y: Int, val toX: Int = x, val toY: Int = y,
    val continued: Boolean = false, val open: Boolean = false, val ms: Long = 16
) {
    fun lift() = TouchStroke(toX, toY, continued = true)
}

/** Android has one injected finger. Queue button transitions, collapse motion and wheel bursts. */
internal class MouseTouchQueue(
    private val longPress: Long,
    private val now: () -> Long,
    private val schedule: (Long?) -> Unit,
    private val dispatch: (TouchStroke, ((Boolean) -> Unit)?) -> Boolean
) {
    private data class Action(val kind: String, val x: Int, val y: Int, val height: Int,
        val wheel: Int, val at: Long)
    private val pending = ArrayDeque<Action>()
    private var left = false
    private var right = false
    private var held: TouchStroke? = null
    private var flight: TouchStroke? = null
    private var longPressing = false

    fun accept(kind: String, x: Int, y: Int, wheel: Int, width: Int, height: Int) {
        if (kind == "release" || width < 1 || height < 16) return cancel()
        if (kind == "rightUp") {
            right = false
            return
        }
        val last = pending.lastOrNull()
        if (longPressing || right || last?.kind == "rightDown") return
        var ticks = wheel.coerceIn(-4, 4)
        when (kind) {
            "leftDown", "rightDown" -> {
                if (left || pending.size >= 5) return
                left = kind == "leftDown"
                right = !left
            }
            "move", "leftUp" -> {
                if (!left) return
                if (kind == "leftUp") left = false
                if (last?.kind == "move") pending.removeLast()
            }
            "wheel" -> {
                if (left || ticks == 0) return
                if (last?.kind == "wheel") {
                    pending.removeLast()
                    if (last.wheel * ticks > 0) ticks = (ticks + last.wheel).coerceIn(-4, 4)
                } else if (pending.size >= 5) return
            }
            else -> return // The enclosing link owns the hold timeout.
        }
        pending.addLast(Action(kind, x.coerceIn(0, width - 1), y.coerceIn(0, height - 1), height, ticks, now()))
        pump()
    }

    private fun swipe(a: Action): TouchStroke {
        // Scroll up by moving the finger down. Keep both endpoints clear of the system bars.
        val inset = a.height / 24
        val distance = (a.height / 14) * abs(a.wheel)
        val top = (if (a.wheel > 0) a.y else a.y - distance)
            .coerceIn(inset, a.height - 1 - inset - distance)
        val bottom = top + distance
        return if (a.wheel > 0) TouchStroke(a.x, top, toY = bottom, ms = 140)
            else TouchStroke(a.x, bottom, toY = top, ms = 140)
    }

    private fun pump() {
        if (flight != null || longPressing) return
        while (pending.isNotEmpty()) {
            val a = pending.removeFirst()
            if (now() - a.at !in 0..500L) return cancel()
            val step = when (a.kind) {
                "wheel" -> swipe(a)
                "leftDown", "rightDown" -> {
                    longPressing = a.kind == "rightDown"
                    TouchStroke(a.x, a.y, open = true)
                }
                else -> {
                    val previous = held ?: return cancel()
                    val moving = a.kind == "move"
                    if (moving && previous.toX == a.x && previous.toY == a.y) continue
                    TouchStroke(previous.toX, previous.toY, a.x, a.y, continued = true, open = moving)
                }
            }
            return start(step)
        }
    }

    private fun start(step: TouchStroke) {
        val previous = held
        flight = step
        held = if (step.open) step else null
        schedule(600)
        val accepted = dispatch(step) { ok ->
            if (flight !== step) return@dispatch
            flight = null
            schedule(null)
            if (!ok) {
                held = null // Android cancelled the touch. Never substitute a new tap.
                cancel()
            } else if (longPressing) schedule(longPress) else pump()
        }
        if (!accepted) {
            held = previous
            cancel()
        }
    }

    fun wake() {
        if (flight != null) return cancel()
        if (!longPressing) return
        longPressing = false
        start(held?.lift() ?: return cancel())
    }

    fun cancel() {
        schedule(null)
        pending.clear()
        left = false
        right = false
        longPressing = false
        flight = null
        val release = held?.lift()
        held = null
        if (release != null) dispatch(release, null)
    }
}
