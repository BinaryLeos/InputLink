package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test

class RemotePasteTest {
    private val target = Target("field", multiline = true, preview = false)

    @Test fun onlyDeliberateWindowsPasteOrASingleBulkCommitQualifies() {
        fun ime(s: String) = target.pasteCandidate("windows", s, composing = false)
        for (value in listOf("", "a", "a".repeat(127), "\r", "\n", "\r\n")) assertFalse(ime(value))
        for (value in listOf("x".repeat(128), "🙂".repeat(64), "\t", "a\tb", "\n\n",
            "x\ry", "x\r\ny", "x\n")) assertTrue(ime(value))
        assertTrue(target.pasteCandidate("windows", "短", composing = false, explicit = true))
        assertFalse(target.pasteCandidate("windows", "\r\n", composing = false, explicit = true))
        for (explicit in listOf(true, false)) {
            assertFalse(target.pasteCandidate("android", "a\rb", false, explicit))
            assertFalse(target.pasteCandidate("", "a\rb", false, explicit))
            assertFalse(target.pasteCandidate("windows", "a\rb", true, explicit))
            for (kind in listOf("password", "pin"))
                assertFalse(target.copy(kind = kind).pasteCandidate("windows", "a\rb", false, explicit))
        }
    }

    @Test fun normalizeBeforeCalculatingWindowsOffsetsWithoutTruncation() {
        assertEquals(" a\n\t中\n🙂\n ", " a\r\n\t中\r🙂\n ".windowsPasteText())
        val maximum = "x".repeat(256 * 1024)
        assertEquals(maximum.length, maximum.windowsPasteText()?.length)
        // Even if normalizing CRLF would make the replacement fit, reject the whole source.
        assertNull((maximum.dropLast(1) + "\r\n").windowsPasteText())
        assertNull("字".repeat(87382).windowsPasteText())
        for (invalid in listOf("", "a\u0000b", "\u0007", "\uD800x", "x\uDC00", "a${PICTURE}b"))
            assertNull(invalid.windowsPasteText())
    }

    @Test fun exactReplacementMarksOnlyOnePatchIncludingReversedSelections() {
        val input = "甲\r\n🙂\t乙".windowsPasteText()!!
        for (before in listOf(Mirror("", 0, 0), Mirror("abc", 3, 1),
            Mirror("abc", 1, 1), Mirror("a${PICTURE}b", 1, 2))) {
            val next = before.replaceSelection(input)
            val pending = PendingPaste()
            pending.confirm(target.id, before, input, StringBuilder(next.text))
            val range = pending.take(target.id, false, next.anchor, next.head)!!
            val document = RemoteMirror(before)
            var marked = 0
            assertTrue(document.publish(next) { prior, patch ->
                assertNull(range.selectionChange(prior))
                if (range.matches(prior, patch)) marked++
                assertTrue(prior.permitsMixed(patch))
                assertEquals(next, prior.after(patch))
                assertFalse(range.matches(prior, patch.copy(end = patch.end + 1)))
                assertFalse(range.matches(prior, patch.copy(text = "x")))
                assertFalse(range.matches(prior, patch.copy(head = patch.head - 1)))
                assertFalse(range.matches(prior, patch.copy(composingStart = 0, composingEnd = 1)))
                true
            })
            assertEquals(1, marked)
            assertNull(pending.take(target.id, false, next.anchor, next.head))
        }
    }

    @Test fun movingBeforePastePublishesTheSelectionSeparatelyAndKeepsAutoSelectedImages() {
        val previous = Mirror("a${PICTURE}b", 1, 2)
        val real = previous.copy(anchor = 2, head = 2)
        val next = real.replaceSelection("x\ny")
        val pending = PendingPaste()
        pending.confirm(target.id, real, "x\ny", next.text)
        val range = pending.take(target.id, false, next.anchor, next.head)!!
        val document = RemoteMirror(previous)
        assertTrue(document.publish(range.selectionChange(previous)!!) { before, patch ->
            assertFalse(range.matches(before, patch))
            assertEquals("", patch.text)
            true
        })
        assertEquals(real, document.current)
        assertTrue(document.publish(next) { before, patch ->
            assertFalse(range.matches(previous, patch))
            assertTrue(range.matches(before, patch))
            assertTrue(before.permitsMixed(patch))
            true
        })
        assertEquals("a${PICTURE}x\nyb", document.current.text)
    }

    @Test fun changedFieldBatchCompositionAndInterruptedConnectionDropTheMark() {
        val pending = PendingPaste()
        val before = Mirror("ab", 1, 1)
        fun record() = pending.confirm(target.id, before, "x\ny", "ax\nyb")
        fun take() = pending.take(target.id, false, 4, 4)
        record()
        assertNull(pending.take("other", false, 4, 4))
        assertNull(take())
        record()
        assertNull(pending.take(target.id, true, 4, 4))
        assertNull(take())
        record()
        assertNull(pending.take(target.id, false, 3, 4))
        assertNull(take())
        record()
        pending.clear()
        assertNull(take())
        for (actual in listOf("ax\nz b", "ax\nzb", "ax\nb", "ax\nyb!")) {
            record()
            pending.confirm(target.id, before, "x\ny", actual)
            assertNull(take())
        }
    }

    @Test fun segmentMarksOnlyTheSingleConfirmedAppend() {
        val input = "a\nb"
        val pending = PendingPaste()
        pending.confirm(target.id, Mirror("x", 1, 1), input, "x$input")
        val range = pending.take(target.id, false, 4, 4)!!
        val buffer = RemoteBuffer()
        buffer.update("x")
        val edits = buffer.update("x$input")!!
        assertEquals(listOf(Edit("paste", input)), range.segment(edits))
        for (other in listOf(edits + Edit("commit", "y"), listOf(Edit("commit", "y")),
            listOf(Edit("compose", input)), listOf(Edit("backspace")) + edits))
            assertSame(other, range.segment(other))
        // Equal repeated content can look like an append to the segment diff.
        pending.confirm(target.id, Mirror(input, 0, 0), input, input + input)
        val middle = pending.take(target.id, false, input.length, input.length)!!
        assertSame(edits, middle.segment(edits))
    }
}
