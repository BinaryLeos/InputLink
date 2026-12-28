package io.inputlink.app

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

internal enum class MousePart(val label: String) {
    PAD("单指滑动"), HAND("换手"), LEFT("左键"), WHEEL("滚轮"), RIGHT("右键")
}

internal data class MouseBounds(val x: Int, val y: Int, val width: Int, val height: Int)

internal const val MOUSE_ROW_SCALE = 2f / 3f
private fun scaled(px: Int) = (px * MOUSE_ROW_SCALE).roundToInt()

private fun padGap(w: Int, h: Int, density: Float) =
    minOf(((if (h < (190 * density).roundToInt()) 5 else 8) * density).roundToInt(), h / 8, w / 8)

private fun originalRow(h: Int, density: Float) = (h * .29f).roundToInt()
    .coerceIn((64 * density).roundToInt(), (104 * density).roundToInt()).coerceAtMost(h / 2)

/** Calculate the savings from the old height so the touchpad itself keeps its original size. */
internal fun mouseRowSaving(layout: MouseLayout, w: Int, h: Int, density: Float): Int {
    if (!layout.single) return 0
    val gap = padGap(w, h, density)
    val row = originalRow(h, density)
    return row + gap - scaled(row) - scaled(gap)
}

internal fun mouseBounds(
    layout: MouseLayout, w: Int, h: Int, density: Float,
    leftHand: Boolean = false, landscape: Boolean = false, originalHeight: Int = h
): Map<MousePart, MouseBounds> {
    fun dp(n: Int) = (n * density).roundToInt()
    val gap = padGap(w, h, density)
    if (landscape) {
        val hand = minOf(dp(62), h / 5)
        val top = hand + 2 * gap
        val key = (h - top - 2 * gap) * 3 / 10
        return mapOf(
            MousePart.HAND to MouseBounds(0, 0, w, hand),
            MousePart.LEFT to MouseBounds(0, top, w, key),
            MousePart.WHEEL to MouseBounds(0, top + key + gap, w, h - top - 2 * (key + gap)),
            MousePart.RIGHT to MouseBounds(0, h - key, w, key)
        )
    }
    if (layout.single) {
        val oldGap = padGap(w, originalHeight, density)
        val row = minOf(h, scaled(originalRow(originalHeight, density)))
        val oldKey = (w - minOf(dp(96), w / 4)) / 2 - oldGap
        val group = scaled(w)
        val key = scaled(oldKey)
        val wheel = scaled(w - 2 * (oldKey + oldGap))
        val start = if (leftHand) 0 else w - group
        val first = MouseBounds(start, h - row, key, row)
        val last = first.copy(x = start + group - key)
        val switch = MouseBounds(if (leftHand) group + scaled(oldGap) else 0, h - row,
            (w - group - scaled(oldGap)).coerceAtLeast(0), row)
        val swap = layout == MouseLayout.SINGLE_SWAPPED
        return mapOf(
            MousePart.PAD to MouseBounds(0, 0, w, (h - row - scaled(oldGap)).coerceAtLeast(0)),
            MousePart.HAND to switch,
            MousePart.LEFT to if (swap) last else first,
            MousePart.WHEEL to MouseBounds(start + (group - wheel) / 2, h - row, wheel, row),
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

    fun step(part: MousePart, x: Int, y: Int) = !pressed(MousePart.HAND) && when (part) {
        MousePart.PAD -> emit("move", x * 12, y * 12)
        MousePart.WHEEL -> emit("wheel", y = -y)
        else -> false
    }

    fun down(part: MousePart, id: Int, x: Float, y: Float, now: Long): Boolean {
        if (ticket.isEmpty() || id < 0 || pressed(MousePart.HAND) || pressed(part) || id in pointers) return false
        when (part) {
            // A switch is local. End drags and wheel repeats before changing the controls' positions.
            MousePart.HAND -> cancel()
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

    /** True only for a completed tap on the local hand switch. */
    fun up(part: MousePart, id: Int): Boolean {
        if (id < 0 || pointer(part) != id) return false
        when (part) {
            MousePart.LEFT -> emit("leftUp")
            MousePart.RIGHT -> emit("rightUp")
            MousePart.WHEEL -> wheel = 0f
            MousePart.PAD, MousePart.HAND -> Unit
        }
        pointers[part.ordinal] = -1
        if (!holding) nextHold = Long.MAX_VALUE
        return part == MousePart.HAND
    }

    /** A late callback sends one tick, never a burst of overdue operations. */
    fun pulse(now: Long) {
        if (now >= nextHold && emit("hold")) nextHold = now + 400
        if (now >= nextScroll && emit("wheel", y = wheel.sign.toInt())) lastScroll = now
    }
}
