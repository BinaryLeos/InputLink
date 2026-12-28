package io.inputlink.app

import android.view.inputmethod.EditorInfo
import kotlin.math.abs
import kotlin.math.hypot

internal fun Target.imeAction(): Int =
    receiverActions.entries.firstOrNull { it.value == action }?.key ?:
        if (acceptsSecretKeys) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NONE

internal fun Target.requestedAction(code: Int, composing: Boolean): Edit? = when {
    composing -> null
    receiverActions[code] == action -> Edit("action", action)
    acceptsSecretKeys && (code == EditorInfo.IME_ACTION_NONE || code == EditorInfo.IME_ACTION_UNSPECIFIED ||
        code == EditorInfo.IME_ACTION_DONE && action == "none") -> Edit("enter")
    else -> null
}

private const val EDIT_BYTES = 256 * 1024

// Each UTF-16 code unit needs at most three UTF-8 bytes. Avoid making a second,
// temporary copy for normal input (in particular, password characters).
internal fun String.fitsEdit(): Boolean = length <= EDIT_BYTES / 3 ||
    (length <= EDIT_BYTES && toByteArray().size <= EDIT_BYTES)

/**
 * Only text entered here, never text from the other device. Android IMEs may replace a
 * composing span several times or write the final string without ever exposing a span.
 * Read the result of each complete local edit, so either route produces one commit.
 */
internal class RemoteBuffer {
    var committed = ""
        private set
    private var preview = ""

    fun reset() {
        committed = ""
        preview = ""
    }

    fun cancel(): List<Edit> {
        if (preview.isEmpty()) return emptyList()
        preview = ""
        return listOf(Edit("cancel"))
    }

    fun paste(value: String): List<Edit> {
        committed += value
        return cancel() + Edit("paste", value)
    }

    // A null result means the single incoming replacement was too large, so nothing changed.
    fun update(
        text: String, start: Int = -1, end: Int = -1, allowPreview: Boolean = true
    ): List<Edit>? {
        val composing = start in 0 until end && end <= text.length
        val edits = mutableListOf<Edit>()
        if (composing) {
            // An IME can mark an existing word for correction. Leave the original in place
            // until it supplies a final replacement, even if the user cancels the correction.
            if (end != text.length || start < committed.length || !text.startsWith(committed)) {
                return cancel()
            }
            if (start > committed.length) {
                val part = text.substring(committed.length, start)
                if (!part.fitsEdit()) return null
                edits += Edit("commit", part)
                committed = text.substring(0, start)
                preview = ""
            }
            val pending = if (allowPreview) text.substring(start) else ""
            if (pending.isEmpty() || !pending.fitsEdit()) edits += cancel()
            else if (pending != preview) {
                edits += Edit("compose", pending)
                preview = pending
            }
            return edits
        }

        var keep = committed.length
        var remove = 0
        if (!text.startsWith(committed)) {
            // Walk back in whole visible characters. A common UTF-16 prefix can stop
            // inside a surrogate pair, a flag or an emoji with a skin-tone modifier.
            val common = committed.commonPrefixWith(text).length
            val window = ReceiverWindow(committed, 0, ReceiverSelection(keep, keep))
            while (keep > common) {
                keep = window.previous(keep) ?: return null
                remove++
            }
        }
        val addition = text.substring(keep)
        if (!addition.fitsEdit()) return null
        if (remove > 0 || addition.isEmpty()) edits += cancel()
        while (remove > 0) {
            val n = minOf(256, remove)
            edits += Edit("backspace", count = n)
            remove -= n
        }
        if (addition.isNotEmpty()) edits += Edit("commit", addition)
        preview = ""
        committed = text
        return edits
    }
}

internal data class RemotePush(val direction: String, val intervalMs: Long, val initialDelayMs: Long)

// x and y are relative to the radius. Returning to the centre stops the repeat timer.
internal fun remotePush(x: Float, y: Float, speed: Float = 1f, previous: String? = null): RemotePush? {
    val distance = hypot(x, y).coerceAtMost(1f)
    if (distance < .22f) return null
    // A small amount of finger jitter around a diagonal must not keep generating
    // fresh single steps or switching the cursor back and forth between axes.
    val horizontal = if (previous != null && abs(abs(x) - abs(y)) < .09f)
        previous == "left" || previous == "right" else abs(x) > abs(y)
    val direction = if (horizontal) {
        if (x < 0) "left" else "right"
    } else if (y < 0) "up" else "down"
    val interval = ((240f - 182f * distance) / speed.coerceIn(.25f, 3f)).toLong().coerceAtLeast(32L)
    // Double the delay after rounding and clamping so even the fastest setting keeps the ratio.
    val scale = if (horizontal) 1L else 2L
    return RemotePush(direction, interval * scale, 330L * scale)
}

/** All coordinates are measured from the original centre, in units of the outer radius. */
internal class RemotePad {
    companion object {
        const val THUMB = .52f

        // The outer ring can shift by up to one full thumb radius in any direction.
        fun radius(width: Int, height: Int): Float = minOf(width, height) / (2f * (1f + THUMB))
    }

    var pointer = -1
        private set
    var originX = 0f
        private set
    var originY = 0f
        private set
    var thumbX = 0f
        private set
    var thumbY = 0f
        private set
    var push: RemotePush? = null
        private set
    val active get() = pointer >= 0

    fun down(id: Int, x: Float, y: Float): Boolean {
        if (id < 0 || active || hypot(x, y) > THUMB) return false
        pointer = id
        originX = x
        originY = y
        return true
    }

    /** True only when entering a new direction or returning to neutral. */
    fun move(id: Int, x: Float, y: Float, speed: Float): Boolean {
        if (!active || id != pointer) return false
        val dx = x - originX
        val dy = y - originY
        // Even at full travel, the thumb stays inside the four direction marks.
        val scale = .18f / hypot(dx, dy).coerceAtLeast(1f)
        thumbX = dx * scale
        thumbY = dy * scale
        val previous = push?.direction
        push = remotePush(dx, dy, speed, previous)
        return push?.direction != previous
    }

    fun stop() {
        pointer = -1
        originX = 0f
        originY = 0f
        thumbX = 0f
        thumbY = 0f
        push = null
    }
}
