package io.inputlink.app

import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteLinesTest {
    private val column = RemoteColumn()

    // A device layout's row breaks and per-row glyph widths. The deliberately
    // unclamped hit test also exercises the guard at the end of a soft wrap.
    private class Rows(vararg val starts: Int) : RemoteRows {
        var advances = FloatArray(starts.size) { 10f }
        override val count get() = starts.size
        override fun line(offset: Int) = starts.indexOfLast { it <= offset }
        override fun start(line: Int) = starts[line]
        override fun horizontal(offset: Int) = (offset - start(line(offset))) * advances[line(offset)]
        override fun offset(line: Int, x: Float) = start(line) + (x / advances[line]).roundToInt()
    }

    @Test fun usePhoneRowsAndPixelColumnInsteadOfCharacterCount() {
        val phone = Rows(0, 6, 10, 16).apply { advances = floatArrayOf(10f, 20f, 10f, 10f) }
        val text = "abcdefghij0123456789"
        val before = Mirror(text, 4, 4)
        val next = requireNotNull(column.step(before, phone, down = true, select = false))
        assertEquals(Mirror(text, 8, 8), next)
        assertEquals(Mirror(text, 14, 14), column.step(next, phone, down = true, select = false))
        assertEquals(before, column.step(next, phone, down = false, select = false))
    }

    @Test fun shortAndEmptyLinesPreservePreferredPixelOnReversal() {
        val rows = Rows(0, 7, 9, 10)
        val initial = Mirror("123456\nx\n\nabcdef", 5, 5)
        fun advance(value: Mirror, down: Boolean) = requireNotNull(column.step(value, rows, down, false))
        val short = advance(initial, true)
        assertEquals(8, short.head)
        val blank = advance(short, true)
        assertEquals(9, blank.head)
        val last = advance(blank, true)
        assertEquals(15, last.head)
        assertEquals(blank, advance(last, false))
        assertEquals(short, advance(blank, false))
        assertEquals(initial, advance(short, false))
        column.reset()
        assertEquals(1, advance(short, false).head)
    }

    @Test fun dragExpandsAndContractsPastTheAnchorWithoutEchoingSortedImeHandles() {
        val rows = Rows(0, 4, 8, 12)
        val initial = Mirror("abcdefghijklmnop", 9, 9)
        val session = RemoteMirror(initial)
        val sent = mutableListOf<Patch>()
        for ((down, expected) in listOf(false to 5, false to 1, true to 5, true to 9, true to 13)) {
            val next = requireNotNull(column.step(session.current, rows, down, true))
            assertTrue(session.publish(next) { _, patch -> sent.add(patch) })
            assertEquals(Patch(0, 0, "", 9, expected), sent.last())
            val local = session.fromEditor(initial.text, minOf(9, expected), maxOf(9, expected))
            assertEquals(next, local)
            assertTrue(session.publish(local) { _, _ -> error("unexpected echo") })
        }
        assertEquals(5, sent.size)
        assertEquals(initial, column.step(session.current, rows, down = false, select = false))
    }

    @Test fun shortSoftWrapClampsBeforeTheNextLineAndPreservesEmoji() {
        val value = Mirror("012345👩🏽‍💻xyz", 5, 5)
        val nextStart = value.text.indexOf('x')
        val rows = Rows(0, 6, nextStart).apply { advances[1] = 2f }
        val next = requireNotNull(column.step(value, rows, down = true, select = true))
        assertEquals(6, next.head)
        assertEquals(1, rows.line(next.head))
        assertEquals(value, column.step(next, rows, down = false, select = true))
    }

    @Test fun firstAndLastLineDoNotMoveOrCollapseAnExistingSelection() {
        val value = Mirror("abc\n", 2, 1)
        val rows = Rows(0, 4)
        assertNull(column.step(value, rows, down = false, select = false))
        val last = requireNotNull(column.step(value, rows, down = true, select = true))
        assertEquals(Mirror(value.text, 2, 4), last)
        assertNull(column.step(last, rows, down = true, select = true))
        assertNull(column.step(Mirror("one", 1, 1), Rows(0), down = true, select = false))
    }
}
