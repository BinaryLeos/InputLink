package io.inputlink.app

import android.view.inputmethod.EditorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteBufferTest {
    private val buffer = RemoteBuffer()

    @Test fun pinyinPreviewChangesThenCommitsOnce() {
        assertEquals(listOf(Edit("compose", "ni")), buffer.update("ni", 0, 2))
        assertEquals(listOf(Edit("compose", "nihao")), buffer.update("nihao", 0, 5))
        assertEquals(emptyList<Edit>(), buffer.update("nihao", 0, 5))
        assertEquals(listOf(Edit("commit", "你好")), buffer.update("你好"))
        assertEquals(listOf(Edit("commit", "！")), buffer.update("你好！"))
        assertEquals(emptyList<Edit>(), buffer.update("你好！"))
    }

    @Test fun noPreviewAlsoWorksForDirectCommitAndPassword() {
        assertEquals(emptyList<Edit>(), buffer.update("nihao", 0, 5, false))
        assertEquals(listOf(Edit("commit", "你好")), buffer.update("你好"))
        assertEquals(listOf(Edit("commit", "🌈")), buffer.update("你好🌈"))
        buffer.reset()
        assertEquals("", buffer.committed)
        assertEquals(listOf(Edit("commit", "好")), buffer.update("好"))
    }

    @Test fun cancellationAndDowngradeLeaveNoPreview() {
        buffer.update("明天")
        buffer.update("明天kai", 2, 5)
        assertEquals(listOf(Edit("cancel")), buffer.update("明天"))
        buffer.update("明天kai", 2, 5)
        assertEquals(listOf(Edit("cancel")), buffer.update("明天kai", 2, 5, false))
        assertEquals(listOf(Edit("commit", "开会")), buffer.update("明天开会"))
    }

    @Test fun eachBatchCanCommitAndStartAnotherWord() {
        buffer.update("hel", 0, 3)
        assertEquals(listOf(Edit("commit", "hello "), Edit("compose", "wo")),
            buffer.update("hello wo", 6, 8))
        assertEquals(listOf(Edit("commit", "wo")), buffer.update("hello wo"))
        assertEquals(emptyList<Edit>(), buffer.update("hello wo", 6, 8))
        assertEquals(listOf(Edit("backspace"), Edit("commit", "as")), buffer.update("hello was"))
    }

    @Test fun wholeGraphemesAndBoundedBackspaces() {
        buffer.update("A👩🏾‍💻🇨🇳e\u0301")
        assertEquals(listOf(Edit("backspace", count = 3)), buffer.update("A"))
        buffer.update("A👍🏽")
        assertEquals(listOf(Edit("backspace"), Edit("commit", "👍🏻")), buffer.update("A👍🏻"))
        buffer.update("A👍🏻" + "字".repeat(257))
        assertEquals(listOf(Edit("backspace", count = 256), Edit("backspace")), buffer.update("A👍🏻"))
    }

    @Test fun pasteIsLiteralAndMovementResetDoesNotDelete() {
        buffer.update("早")
        buffer.update("早ni", 1, 3)
        val content = "https://example.com/\n  x++\n🤝"
        assertEquals(listOf(Edit("cancel"), Edit("paste", content)), buffer.paste(content))
        assertEquals("早$content", buffer.committed)
        buffer.reset()
        assertEquals(emptyList<Edit>(), buffer.update(""))
        assertEquals(listOf(Edit("commit", "九点")), buffer.update("九点"))
    }

    @Test fun noPartialDestructiveEditsOnOversize() {
        buffer.update("原文")
        assertTrue("a".repeat(256 * 1024).fitsEdit())
        val value = "甲".repeat(90_000)
        assertFalse(value.fitsEdit())
        assertNull(buffer.update(value))
        assertEquals("原文", buffer.committed)
    }

    @Test fun onlyExactActionWhenNotComposing() {
        val target = Target("chat", action = "send")
        assertEquals(EditorInfo.IME_ACTION_SEND, target.imeAction())
        assertEquals(Edit("action", "send"), target.requestedAction(EditorInfo.IME_ACTION_SEND, false))
        assertNull(target.requestedAction(EditorInfo.IME_ACTION_SEND, true))
        assertNull(target.requestedAction(EditorInfo.IME_ACTION_UNSPECIFIED, false))
        assertNull(target.requestedAction(EditorInfo.IME_ACTION_DONE, false))
        assertNull(Target("note").requestedAction(EditorInfo.IME_ACTION_SEND, false))
    }

    @Test fun padHasDeadZoneDirectionsAndFasterOuterRing() {
        assertNull(remotePush(.1f, .1f))
        assertEquals("left", remotePush(-.9f, .1f)?.direction)
        assertEquals("right", remotePush(.9f, -.2f)?.direction)
        assertEquals("up", remotePush(.1f, -.8f)?.direction)
        assertEquals("down", remotePush(.2f, .9f)?.direction)
        assertTrue(requireNotNull(remotePush(1f, 0f)?.intervalMs) <
            requireNotNull(remotePush(.3f, 0f)?.intervalMs))
    }
}
