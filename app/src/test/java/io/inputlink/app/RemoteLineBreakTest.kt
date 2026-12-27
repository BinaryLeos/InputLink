package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test

class RemoteLineBreakTest {
    private val chat = Target("draft", multiline = true, preview = false, shiftEnter = true)

    @Test fun onlyAnOptedInWindowsMultilineEditorCanRequestTheKey() {
        assertTrue(chat.usesShiftEnter("windows"))
        assertFalse(chat.usesShiftEnter("android"))
        assertFalse(chat.usesShiftEnter(""))
        for (field in listOf(chat.copy(shiftEnter = false), chat.copy(kind = "password"),
            chat.copy(kind = "pin"), chat.copy(multiline = false), chat.copy(action = "send"),
            chat.copy(preview = true))) assertFalse(field.usesShiftEnter("windows"))
    }

    @Test fun onlyOneExplicitLineEndingQualifies() {
        for (value in listOf("\n", "\r", "\r\n")) assertTrue(StringBuilder(value).singleBreak())
        for (value in listOf(null, "", " \n", "\t", "\n\n", "\n\r", "a\nb", "a\n", "\n\u0000"))
            assertFalse(value.singleBreak())
    }

    @Test fun linePatchExactlyReplacesTheSelectionEvenWhenReversedOrRepeated() {
        for (before in listOf(Mirror("a\n\nb", 2, 2), Mirror("abcd", 3, 1),
            Mirror("", 0, 0), Mirror("甲${PICTURE}乙", 1, 2))) {
            val next = before.replaceSelection("\n")
            val document = RemoteMirror(before)
            var sent = 0
            assertTrue(document.publish(next) { original, patch ->
                sent++
                assertTrue(original.isLineBreak(patch))
                assertTrue(original.permitsMixed(patch))
                assertEquals(next, original.after(patch))
                true
            })
            assertTrue(document.publish(next) { _, _ -> fail("duplicate"); false })
            assertEquals(1, sent)
        }
    }

    @Test fun rejectWrongRangeCaretCompositionAndOtherText() {
        val before = Mirror("a\nbc", 3, 1)
        val line = Patch(1, 3, "\n", 2, 2)
        assertTrue(before.isLineBreak(line))
        for (wrong in listOf(line.copy(end = 2), line.copy(start = 2), line.copy(anchor = 1),
            line.copy(head = 1), line.copy(text = "a\n"), line.copy(text = "\n\n"),
            line.copy(composingStart = 1, composingEnd = 2))) assertFalse(before.isLineBreak(wrong))
    }

    @Test fun lateBatchMustStillMatchTheOriginalSelectionTextAndKeyTarget() {
        val before = Mirror("a", 1, 1)
        val pending = PendingLine("key", before)
        assertTrue(pending.matches(before, "key"))
        assertFalse(pending.matches(before.copy(text = "b"), "key"))
        assertFalse(pending.matches(before.copy(anchor = 0), "key"))
        assertFalse(pending.matches(before, "changed"))
        assertFalse(PendingLine("", before).matches(before, ""))
    }

    @Test fun onlyAlreadyCommittedTextCanLoseTheCorrectionUnderline() {
        val segment = RemoteBuffer()
        segment.update("abc")
        assertTrue(canEndSuggestion("abc", null, segment))
        assertFalse(canEndSuggestion("abcni", null, segment))
        assertFalse(canEndSuggestion("axc", null, segment))
        val mirror = RemoteMirror(Mirror("甲", 1, 1))
        assertTrue(canEndSuggestion("甲", mirror, segment))
        assertTrue(mirror.publish(Mirror("甲ni", 3, 3), 1, 3) { _, _ -> true })
        assertFalse(canEndSuggestion("甲ni", mirror, segment))
        assertFalse(canEndSuggestion("abc", mirror, segment))
    }
}
