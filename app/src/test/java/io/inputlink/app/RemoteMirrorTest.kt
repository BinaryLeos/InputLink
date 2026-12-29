package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteMirrorTest {
    private val initial = Mirror("明天上午十点在车站见面", 6, 6)
    private val session = RemoteMirror(initial)
    private val patches = mutableListOf<Patch>()
    private var actual = initial

    private fun send(before: Mirror, change: Patch): Boolean {
        assertEquals(actual, before)
        actual = requireNotNull(actual.after(change))
        patches += change
        return true
    }

    @Test fun reversedSelectionAndLiteralPasteReplaceOnlyTheSelectedText() {
        val selected = initial.copy(head = 4)
        assertTrue(session.publish(selected, send = ::send))
        assertEquals(Patch(0, 0, "", 6, 4), patches.single())
        assertTrue(session.publish(selected.replaceSelection("九点"), send = ::send))
        assertEquals(Patch(4, 6, "九点", 6, 6), patches.last())
        assertEquals("明天上午九点在车站见面", actual.text)
        assertEquals("明天上午在车站见面", selected.replaceSelection("", true).text)
    }

    @Test fun sortedPhoneHandlesKeepJoystickAnchorUntilRealEdit() {
        val backward = initial.copy(head = 4)
        session.publish(backward, send = ::send)
        val normalized = session.fromEditor(initial.text, 4, 6)
        assertEquals(backward, normalized)
        assertTrue(session.publish(normalized, send = ::send))
        assertEquals(1, patches.size)
        assertEquals(initial.copy(anchor = 4, head = 5), session.fromEditor(initial.text, 4, 5))
        assertTrue(session.publish(session.fromEditor("明天上午在车站见面", 4, 4), send = ::send))
        assertEquals(Patch(4, 6, "", 4, 4), patches.last())
    }

    @Test fun cursorCanMoveIndependentlyAndNewRemoteTextDoesNotEcho() {
        val outOfBand = Mirror("接收端修改", 2, 3)
        assertTrue(session.receive(outOfBand))
        assertFalse(session.receive(outOfBand))
        assertTrue(session.publish(outOfBand, send = ::send))
        assertTrue(patches.isEmpty())
        actual = outOfBand
        assertTrue(session.publish(outOfBand.copy(anchor = 1, head = 1), send = ::send))
        assertEquals(Patch(0, 0, "", 1, 1), patches.single())
    }

    @Test fun dictationRevisesOneSpanAndFinishesWithoutDuplicatingText() {
        val selection = initial.copy(head = 4)
        session.publish(selection, send = ::send)
        for (word in listOf("明天", "明天去公元", "明天去公园", "明天去公园。")) {
            val next = selection.replaceSelection(word)
            assertTrue(session.canPreview(next, 4, next.head))
            assertTrue(session.publish(next, 4, next.head, ::send))
            assertEquals(next, actual)
            assertEquals(selection, session.cancel())
            assertFalse(session.receive(next))
        }
        assertEquals(selection, session.cancelledSelection(selection.replaceSelection("")))
        assertTrue(session.publish(actual, send = ::send))
        assertEquals(Patch(0, 0, "", actual.head, actual.head), patches.last())
        assertFalse(session.composing)
        assertTrue(session.publish(actual, send = ::send))
        assertEquals(6, patches.size)
    }

    @Test fun previewSkipsExistingSuggestionsUnrelatedChangesAndNonRestorableSelections() {
        assertFalse(session.canPreview(initial, 0, 6))
        assertFalse(session.canPreview(initial.replaceSelection("临时\n句子"), 6, 11))
        assertFalse(session.canPreview(initial.replaceSelection("临时\t句子"), 6, 11))
        assertFalse(session.canPreview(initial.replaceSelection("新字"), 6, 7))
        assertFalse(session.canPreview(initial.copy(text = "错" + initial.text).replaceSelection("新"), 6, 7))
        for (separator in listOf("\n", "\t", PICTURE.toString())) {
            val selection = Mirror("前$separator 后", 3, 1)
            assertFalse(RemoteMirror(selection).canPreview(selection.replaceSelection("新"), 1, 2))
        }
    }

    @Test fun confirmedPrefixSurvivesAnotherDictationSegmentAndCancellation() {
        val first = initial.replaceSelection("明")
        assertTrue(session.canPreview(first, 6, 7))
        session.publish(first, 6, 7, ::send)
        val next = initial.replaceSelection("明天出发")
        assertTrue(session.canPreview(next, 8, 10))
        session.publish(next, 8, 10, ::send)
        assertEquals(initial.replaceSelection("明天"), session.cancel())
        session.publish(session.cancel(), send = ::send)
        assertEquals(initial.replaceSelection("明天"), actual)
    }

    @Test fun cancellationBeforeFirstPreviewRestoresOnlyTheCoveredSelection() {
        val selected = Mirror("A\nB", 3, 0)
        val editor = RemoteMirror(selected)
        val deleted = selected.replaceSelection("")
        assertNull(editor.cancelledSelection(deleted))
        editor.beginReplacement(selected)
        assertFalse(editor.canPreview(selected.replaceSelection("临时"), 0, 2))
        assertEquals(selected, editor.cancelledSelection(deleted))
        assertNull(editor.cancelledSelection(selected.replaceSelection("确认")))
        assertTrue(editor.publish(selected) { _, _ -> error("Nothing changed") })
        assertNull(editor.cancelledSelection(deleted))
        editor.beginReplacement(selected)
        editor.receive(Mirror("新", 1, 0))
        assertNull(editor.cancelledSelection(deleted))
    }

    @Test fun repeatedPreviewWithMatchingEchoAndSameTextConfirmation() {
        val original = initial.copy(head = 4)
        session.publish(original, send = ::send)
        val first = original.replaceSelection("ni")
        val second = original.replaceSelection("nihao")
        session.publish(first, 4, 6, ::send)
        assertFalse(session.receive(first))
        session.publish(second, 4, 9, ::send)
        assertEquals(Patch(4, 6, "nihao", 9, 9, 4, 9), patches.last())
        assertEquals(original, session.cancel())
        assertEquals(original, session.cancelledSelection(original.replaceSelection("")))
        session.publish(second, send = ::send)
        assertEquals(Patch(0, 0, "", 9, 9), patches.last())
        assertEquals(second, session.cancel())
        assertNull(session.cancelledSelection(original.replaceSelection("")))
        assertEquals(4, patches.size)
    }

    @Test fun confirmChineseWordOrCancelWithoutAffectingItsNeighbours() {
        session.publish(initial.replaceSelection("nihao"), 6, 11, ::send)
        session.publish(session.cancel(), send = ::send)
        assertEquals(initial, actual)
        session.publish(initial.replaceSelection("nihao"), 6, 11, ::send)
        session.publish(initial.replaceSelection("你好"), send = ::send)
        assertEquals(Patch(6, 11, "你好", 8, 8), patches.last())
        assertEquals("明天上午十点你好在车站见面", actual.text)
    }

    @Test fun batchCanCommitPrefixAndBeginAnotherWord() {
        session.publish(initial.replaceSelection("ming"), 6, 10, ::send)
        session.publish(initial.replaceSelection("明tian"), 7, 11, ::send)
        assertEquals(initial.replaceSelection("明"), session.cancel())
        session.publish(session.cancel(), send = ::send)
        assertEquals("明天上午十点明在车站见面", actual.text)
    }

    @Test fun tapOrBackwardsDragBeyondUnfinishedWordRestoresTheRightOffsets() {
        val word = initial.replaceSelection("nihao")
        session.publish(word, 6, 11, ::send)
        assertNull(session.movedOutside(word.copy(anchor = 8, head = 8)))
        val tap = session.movedOutside(word.copy(anchor = 13, head = 13))
        assertEquals(initial.copy(anchor = 8, head = 8), tap)
        val drag = requireNotNull(session.movedOutside(word.copy(anchor = 13, head = 2)))
        assertEquals(initial.copy(anchor = 8, head = 2), drag)
        session.publish(drag, send = ::send)
        assertEquals(Patch(6, 11, "", 8, 2), patches.last())
        assertNull(session.movedOutside(drag))
        session.publish(drag.replaceSelection("！"), send = ::send)
        assertEquals("明天！站见面", actual.text)
    }

    @Test fun tapAfterRevisingAnExistingWordDoesNotDeleteThatWord() {
        val first = Mirror("hello world", 5, 5)
        val edit = RemoteMirror(first)
        actual = first
        edit.publish(first, 0, 5, ::send)
        val revision = Mirror("hi world", 2, 2)
        edit.publish(revision, 0, 2, ::send)
        assertEquals(first.copy(anchor = 11, head = 11),
            edit.movedOutside(revision.copy(anchor = 8, head = 8)))
    }

    @Test fun failedPatchNeverAdvancesOrReplays() {
        assertFalse(session.publish(initial.replaceSelection("错")) { _, _ -> false })
        assertEquals(initial, session.current)
        val replacement = Mirror("另一个输入框", 2, 2)
        session.receive(replacement)
        session.publish(replacement, send = ::send)
        assertTrue(patches.isEmpty())
    }

    @Test fun repeatedCharactersPreferActualCursorAndMiddleCorrectionsKeepUtf16Boundaries() {
        val before = Mirror("aaaa🙂x", 1, 1)
        val edit = RemoteMirror(before)
        actual = before
        edit.publish(before.replaceSelection("a"), send = ::send)
        assertEquals(Patch(1, 1, "a", 2, 2), patches.last())
        edit.publish(Mirror("aaaaa😄x", 7, 7), send = ::send)
        assertEquals(Patch(5, 7, "😄", 7, 7), patches.last())
    }

    @Test fun deletesOnlyPreviousGraphemeEvenInTheMiddle() {
        val prefix = "甲👩🏽‍💻"
        val text = Mirror(prefix + "乙", prefix.length, prefix.length)
        assertEquals(Mirror("甲乙", 1, 1), text.replaceSelection("", true))
        val atStart = text.copy(anchor = 0, head = 0)
        assertEquals(atStart, atStart.replaceSelection("", true))
        assertEquals("甲👩🏽‍💻\n🇨🇳乙", text.replaceSelection("\n🇨🇳").text)
    }

    @Test fun speedOptionChangesRepeatDelayWithoutMovingTheDeadZone() {
        assertTrue(requireNotNull(remotePush(.8f, 0f, 1.4f)?.intervalMs) <
            requireNotNull(remotePush(.8f, 0f, .7f)?.intervalMs))
        assertNull(remotePush(.15f, 0f, 1.4f))
    }

    @Test fun diagonalJitterDoesNotCreateAnotherStepButDeliberateTurnsWork() {
        assertEquals("left", remotePush(-.7f, .72f, previous = "left")?.direction)
        assertEquals("down", remotePush(-.7f, .72f, previous = "down")?.direction)
        assertEquals("down", remotePush(-.4f, .72f, previous = "left")?.direction)
        assertNull(remotePush(.1f, .1f, previous = "left"))
    }
}
