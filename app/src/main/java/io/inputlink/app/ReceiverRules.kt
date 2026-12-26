package io.inputlink.app

import android.text.InputType
import android.view.inputmethod.EditorInfo
import java.text.BreakIterator
import java.util.Locale

internal fun receiverKind(type: Int): String? {
    val variant = type and InputType.TYPE_MASK_VARIATION
    return when (type and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_TEXT -> when (variant) {
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> "password"
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> "email"
            InputType.TYPE_TEXT_VARIATION_URI -> "url"
            else -> "text"
        }
        InputType.TYPE_CLASS_NUMBER ->
            if (variant == InputType.TYPE_NUMBER_VARIATION_PASSWORD) "pin" else "number"
        InputType.TYPE_CLASS_PHONE -> "phone"
        InputType.TYPE_CLASS_DATETIME -> "number"
        else -> null // TYPE_NULL editors can accept raw key events only.
    }
}

internal val receiverActions = mapOf(
    EditorInfo.IME_ACTION_SEND to "send",
    EditorInfo.IME_ACTION_SEARCH to "search",
    EditorInfo.IME_ACTION_NEXT to "next",
    EditorInfo.IME_ACTION_PREVIOUS to "previous",
    EditorInfo.IME_ACTION_GO to "go",
    EditorInfo.IME_ACTION_DONE to "done"
)

internal fun receiverAction(options: Int): String =
    if (options and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) "none"
    else receiverActions[options and EditorInfo.IME_MASK_ACTION] ?: "none"

internal data class ReceiverSelection(val anchor: Int, val head: Int) {
    val collapsed get() = anchor == head
    val low get() = minOf(anchor, head)
    val high get() = maxOf(anchor, head)

    fun move(to: Int, select: Boolean) = ReceiverSelection(if (select) anchor else to, to)
}

/**
 * A short-lived, receiver-only editor snapshot. Positions are absolute UTF-16 offsets.
 * Never store text in the session or send it to the other device.
 */
internal class ReceiverWindow(
    val text: String,
    val offset: Int,
    val selection: ReceiverSelection
) {
    private val breaks by lazy {
        BreakIterator.getCharacterInstance(Locale.ROOT).also { it.setText(text) }
    }

    val valid get() = offset >= 0 && selection.low >= offset && selection.high - offset <= text.length

    fun endsWithPreview(start: Int, preview: String): Boolean =
        valid && selection.collapsed && start >= offset && selection.head - start == preview.length &&
            text.regionMatches(start - offset, preview, 0, preview.length)

    // Older Android/JVM break iterators may split newer emoji sequences.
    private fun boundary(i: Int): Boolean {
        if (i == 0 || i == text.length) return true
        val before = text.codePointBefore(i)
        val after = text.codePointAt(i)
        if (before == 0x200D || after == 0x200D || after in 0x1F3FB..0x1F3FF ||
            after in 0xFE00..0xFE0F || after in 0xE0020..0xE007F) return false
        if (before in 0x1F1E6..0x1F1FF && after in 0x1F1E6..0x1F1FF) {
            var p = i
            while (p >= 2 && text.codePointBefore(p) in 0x1F1E6..0x1F1FF) p -= 2
            if ((i - p) % 4 != 0) return false
        }
        return true
    }

    private fun step(i: Int, forward: Boolean): Int? {
        var next = if (forward) breaks.following(i) else breaks.preceding(i)
        while (next != BreakIterator.DONE && !boundary(next)) {
            next = if (forward) breaks.next() else breaks.previous()
        }
        // The first code unit of a clipped snapshot need not start a complete character.
        if (next < 0 || next == 0 && offset > 0) return null
        return next
    }

    /** Previous grapheme boundary, relative to this snapshot. */
    fun previous(index: Int): Int? = if (index in 1..text.length) step(index, false) else null

    fun horizontal(forward: Boolean, select: Boolean): ReceiverSelection? {
        if (!valid) return null
        if (!select && !selection.collapsed) {
            return selection.move(if (forward) selection.high else selection.low, false)
        }
        val next = step(selection.head - offset, forward) ?: return null
        return selection.move(next + offset, select)
    }

    fun deleteLength(count: Int): Int? {
        if (!valid || !selection.collapsed || count !in 1..256) return null
        val from = selection.head - offset
        if (from == 0 || !breaks.isBoundary(from) || !boundary(from)) return null
        var at = from
        repeat(count) {
            if (at > 0) at = previous(at) ?: return null
        }
        return from - at
    }

    // Use explicit line breaks only when the target can't supply visual layout.
    // Keep the preferred column when crossing a shorter line or an empty line.
    fun vertical(down: Boolean, select: Boolean, preferred: Int?): Pair<ReceiverSelection, Int>? {
        if (!valid) return null
        val at = selection.head - offset
        val here = text.lastIndexOf('\n', at - 1) + 1
        val start = if (down) {
            val end = text.indexOf('\n', at)
            if (end < 0) return null
            end + 1
        } else {
            if (here == 0) return null
            text.lastIndexOf('\n', here - 2) + 1
        }
        if (offset > 0 && (start == 0 || here == 0)) return null
        val column = preferred ?: run {
            var col = 0
            var pos = here
            while (pos < at) {
                pos = step(pos, true) ?: return null
                col++
            }
            col
        }
        var destination = start
        var remaining = column
        while (remaining-- > 0 && destination < text.length && text[destination] !in "\r\n") {
            destination = step(destination, true) ?: return null
        }
        return selection.move(destination + offset, select) to column
    }
}
