package io.inputlink.app

import android.text.Layout

/** The input device alone knows its line breaks, glyph widths and bidi placement. */
internal interface RemoteRows {
    val count: Int
    fun line(offset: Int): Int
    fun start(line: Int): Int
    fun horizontal(offset: Int): Float
    fun offset(line: Int, x: Float): Int
}

internal class EditorRows(private val layout: Layout) : RemoteRows {
    override val count get() = layout.lineCount
    override fun line(offset: Int) = layout.getLineForOffset(offset)
    override fun start(line: Int) = layout.getLineStart(line)
    override fun horizontal(offset: Int) = layout.getPrimaryHorizontal(offset)
    override fun offset(line: Int, x: Float) = layout.getOffsetForHorizontal(line, x)
}

internal class RemoteColumn {
    // Preserve visual X across short/empty lines, including reversal onto a longer line.
    private var preferred: Float? = null

    fun reset() {
        preferred = null
    }

    fun step(value: Mirror, rows: RemoteRows, down: Boolean, select: Boolean): Mirror? {
        val destination = rows.line(value.head) + if (down) 1 else -1
        if (destination !in 0 until rows.count) return null
        val x = preferred ?: rows.horizontal(value.head)
        if (!x.isFinite()) return null
        val first = rows.start(destination)
        // The caret at a soft wrap belongs to the following row. Only the final
        // row can include the document's very last caret position.
        val last = if (destination + 1 == rows.count) value.text.length
            else rows.start(destination + 1) - 1
        if (first !in 0..value.text.length || last !in first..value.text.length) return null
        var at = rows.offset(destination, x).coerceIn(first, last)
        if (at != first && at < value.text.length) {
            // A clamped wrap can fall in the middle of a combined emoji or CRLF.
            val after = value.text.offsetByCodePoints(at, 1)
            val window = ReceiverWindow(value.text, 0, ReceiverSelection(at, at))
            at = window.previous(after) ?: return null
        }
        if (at !in first..last || rows.line(at) != destination) return null
        preferred = x
        return value.copy(anchor = if (select) value.anchor else at, head = at)
    }
}
