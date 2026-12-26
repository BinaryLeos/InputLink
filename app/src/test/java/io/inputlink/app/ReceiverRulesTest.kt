package io.inputlink.app

import android.text.InputType
import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverRulesTest {
    private fun window(text: String, anchor: Int, head: Int = anchor, offset: Int = 0) =
        ReceiverWindow(text, offset, ReceiverSelection(anchor, head))

    @Test fun passwordVariationsRespectClassAndFlags() {
        for (variation in listOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        )) {
            val type = InputType.TYPE_CLASS_TEXT or variation or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            assertEquals("password", receiverKind(type))
        }
        assertEquals("pin", receiverKind(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
        assertEquals("number", receiverKind(InputType.TYPE_CLASS_NUMBER))
        assertEquals("url", receiverKind(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI))
        assertNull(receiverKind(InputType.TYPE_NULL))
    }

    @Test fun onlyExplicitActionsAreAdvertised() {
        assertEquals("send", receiverAction(EditorInfo.IME_ACTION_SEND))
        assertEquals("none", receiverAction(EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_ENTER_ACTION))
        assertEquals("none", receiverAction(EditorInfo.IME_ACTION_UNSPECIFIED))
        assertEquals("search", receiverAction(EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_FULLSCREEN))
        assertEquals("next", receiverAction(EditorInfo.IME_ACTION_NEXT))
    }

    @Test fun twoLeftStepsExtendThenShrinkTheSelectionWithoutLosingItsAnchor() {
        val text = "明天上午十点在车站见面"
        val one = window(text, 6).horizontal(false, true)!!
        val two = ReceiverWindow(text, 0, one).horizontal(false, true)!!
        assertEquals(ReceiverSelection(6, 4), two)
        assertEquals("十点", text.substring(two.low, two.high))
        assertEquals(one, ReceiverWindow(text, 0, two).horizontal(true, true))
        assertEquals(ReceiverSelection(4, 4), ReceiverWindow(text, 0, two).horizontal(false, false))
        assertNull(ReceiverWindow(text, 0, two).deleteLength(1))
    }

    @Test fun movementAndBackspaceTreatCombinationsAsOneCharacter() {
        for (glyph in listOf("你", "☕️", "🇨🇳", "👍🏽", "👩‍💻", "👩‍👩‍👦‍👦", "e\u0301", "\r\n")) {
            val text = "甲" + glyph + "乙"
            val at = text.length - 1
            assertEquals(glyph, glyph.length, window(text, at).deleteLength(1))
            assertEquals(glyph, 1, window(text, at).horizontal(false, false)?.head)
            assertEquals(glyph, at, window(text, 1).horizontal(true, false)?.head)
        }
        assertEquals(4, window("🇨🇳🇬🇧", 8).deleteLength(1))
        assertNull(window("😃", 1).deleteLength(1))
        assertNull(window("", 0).horizontal(true, false))
    }

    @Test fun visualColumnIsPreservedAcrossShortLogicalLines() {
        val text = "ab😀c\nx\n\n12345"
        val (first, col) = window(text, 4).vertical(true, true, null)!!
        assertEquals(3, col)
        assertEquals(ReceiverSelection(4, 7), first)
        val second = ReceiverWindow(text, 0, first).vertical(true, true, col)!!.first
        assertEquals(ReceiverSelection(4, 8), second)
        val third = ReceiverWindow(text, 0, second).vertical(true, true, col)!!.first
        assertEquals(ReceiverSelection(4, 12), third)
        assertEquals(second, ReceiverWindow(text, 0, third).vertical(false, true, col)?.first)
        assertNull(window(text, 0).vertical(false, false, null))
        assertNull(window(text, text.length).vertical(true, false, null))
    }

    @Test fun cancellationNeedsTheSameTextAndCaret() {
        assertTrue(window("abcnihao", 108, offset = 100).endsWithPreview(103, "nihao"))
        assertFalse(window("abcnihao", 107, offset = 100).endsWithPreview(103, "nihao"))
        assertFalse(window("abcnihao", 108, 103, 100).endsWithPreview(103, "nihao"))
        assertFalse(window("abcnihao", 108, offset = 100).endsWithPreview(103, "other"))
        assertNull(window("a", -1).deleteLength(1))
        assertNull(window("abc", 101, offset = 100).deleteLength(1))
        assertNull(window("abc", 3).deleteLength(257))
    }
}
