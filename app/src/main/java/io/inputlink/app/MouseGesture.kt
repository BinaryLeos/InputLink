package io.inputlink.app

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

internal enum class MousePart(val label: String) {
    PAD("单指滑动"), LEFT("左键"), WHEEL("滚轮"), RIGHT("右键")
}

internal data class MouseBounds(val x: Int, val y: Int, val width: Int, val height: Int)

internal fun mouseBounds(layout: MouseLayout, w: Int, h: Int, density: Float): Map<MousePart, MouseBounds> {
    fun dp(n: Int) = (n * density).roundToInt()
    val gap = minOf(dp(if (h < dp(190)) 5 else 8), h / 8, w / 8)
    if (layout == MouseLayout.SINGLE || layout == MouseLayout.SINGLE_SWAPPED) {
        val row = (h * .29f).roundToInt().coerceIn(dp(64), dp(104)).coerceAtMost(h / 2)
        val key = (w - minOf(dp(96), w / 4)) / 2 - gap
        val first = MouseBounds(0, h - row, key, row)
        val last = first.copy(x = w - key)
        val swap = layout == MouseLayout.SINGLE_SWAPPED
        return mapOf(
            MousePart.PAD to MouseBounds(0, 0, w, h - row - gap),
            MousePart.LEFT to if (swap) last else first,
            MousePart.WHEEL to MouseBounds(key + gap, h - row, w - 2 * (key + gap), row),
            MousePart.RIGHT to if (swap) first else last
        )
    }
    val column = minOf(dp(108), w / 4)
    val key = (h - 2 * gap) * 3 / 10
    val left = layout == MouseLayout.BUTTONS_LEFT
    val x = if (left) 0 else w - column
    return mapOf(
        MousePart.PAD to MouseBounds(if (left) column + gap else 0, 0, w - column - gap, h),
        MousePart.LEFT to MouseBounds(x, 0, column, key),
        MousePart.WHEEL to MouseBounds(x, key + gap, column, h - 2 * (key + gap)),
        MousePart.RIGHT to MouseBounds(x, h - key, column, key)
    )
}

/** Coordinates are in dp. Each part keeps the pointer that originally touched it. */
internal class MouseGesture(private val send: (String, String, Int, Int) -> Boolean) {
    private val pointers = IntArray(MousePart.entries.size) { -1 }
    private var ticket = ""
    private var anchorX = 0f
    private var anchorY = 0f
    private var wheelOrigin = 0f
    private var lastScroll: Long? = null
    private var nextHold = Long.MAX_VALUE
    var wheel = 0f
        private set

    fun pointer(part: MousePart) = pointers[part.ordinal]
    fun pressed(part: MousePart) = pointer(part) >= 0
    private val holding get() = pressed(MousePart.LEFT) || pressed(MousePart.RIGHT)
    private val nextScroll get() = if (wheel == 0f) Long.MAX_VALUE
        else lastScroll?.plus((340 - abs(wheel) * 290).toLong()) ?: 0L
    val nextPulse get() = minOf(nextHold, nextScroll)

    fun bind(id: String) {
        if (id == ticket) return
        cancel()
        ticket = id
    }

    fun cancel() {
        val release = holding
        pointers.fill(-1)
        wheel = 0f
        nextHold = Long.MAX_VALUE
        if (release) send(ticket, "release", 0, 0)
    }

    private fun emit(kind: String, x: Int = 0, y: Int = 0): Boolean {
        if (ticket.isNotEmpty() && send(ticket, kind, x, y)) return true
        cancel()
        return false
    }

    fun step(part: MousePart, x: Int, y: Int) = when (part) {
        MousePart.PAD -> emit("move", x * 12, y * 12)
        MousePart.WHEEL -> emit("wheel", y = -y)
        else -> false
    }

    fun down(part: MousePart, id: Int, x: Float, y: Float, now: Long): Boolean {
        if (ticket.isEmpty() || id < 0 || pressed(part) || id in pointers) return false
        when (part) {
            MousePart.PAD -> {
                anchorX = x
                anchorY = y
            }
            MousePart.WHEEL -> wheelOrigin = y
            MousePart.LEFT, MousePart.RIGHT -> {
                if (!emit(if (part == MousePart.LEFT) "leftDown" else "rightDown")) return false
                nextHold = minOf(nextHold, now + 400)
            }
        }
        pointers[part.ordinal] = id
        return true
    }

    fun move(part: MousePart, id: Int, x: Float, y: Float) {
        if (id < 0 || pointer(part) != id) return
        when (part) {
            MousePart.PAD -> {
                // Keep the fractional remainder so fine, slow movements accumulate.
                val dx = ((x - anchorX) * 2).roundToInt()
                val dy = ((y - anchorY) * 2).roundToInt()
                if (dx == 0 && dy == 0) return
                anchorX += dx / 2f
                anchorY += dy / 2f
                emit("move", dx.coerceIn(-2048, 2048), dy.coerceIn(-2048, 2048))
            }
            MousePart.WHEEL -> {
                val distance = wheelOrigin - y
                // Hysteresis at rest prevents jitter from triggering repeated first ticks.
                val deadZone = if (wheel * distance > 0f) 3f else 5f
                val next = if (abs(distance) < deadZone) 0f else (distance / 42f).coerceIn(-1f, 1f)
                if (wheel.sign != next.sign) lastScroll = null
                wheel = next
            }
            else -> Unit
        }
    }

    fun up(part: MousePart, id: Int) {
        if (id < 0 || pointer(part) != id) return
        when (part) {
            MousePart.LEFT -> emit("leftUp")
            MousePart.RIGHT -> emit("rightUp")
            MousePart.WHEEL -> wheel = 0f
            MousePart.PAD -> Unit
        }
        pointers[part.ordinal] = -1
        if (!holding) nextHold = Long.MAX_VALUE
    }

    /** A late callback sends one tick, never a burst of overdue operations. */
    fun pulse(now: Long) {
        if (now >= nextHold && emit("hold")) nextHold = now + 400
        if (now >= nextScroll && emit("wheel", y = wheel.sign.toInt())) lastScroll = now
    }
}
