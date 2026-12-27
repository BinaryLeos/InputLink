package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MixedDraftTest {
    private val raw = "🙂甲" + PICTURE + PICTURE + "乙"
    private val caret = Mirror(raw, 4, 4)

    @Test fun onlyKnownObjectPositionsCanDisplayAPreview() {
        val draft = MixedDraft.read("first", raw, listOf(3 to "a", 4 to "b"))
        assertEquals(mapOf(3 to "a", 4 to "b"), draft.objects)
        for (bad in listOf(listOf(2 to "a"), listOf(-1 to "a"), listOf(5 to "a"),
            listOf(3 to ""), listOf(3 to "a", 3 to "b"), listOf(3 to "a", 4 to "a"))) {
            assertTrue(MixedDraft.read("first", raw, bad).objects.isEmpty())
        }
        assertTrue(MixedDraft.read("second", raw, emptyList()).objects.isEmpty())
        assertFalse(MixedDraft.supports(PICTURE.toString().repeat(MixedDraft.LIMIT + 1)))
    }

    @Test fun adjacentImagesStayMappedAsTextIsEditedAroundThem() {
        val initial = MixedDraft.read("e", raw, listOf(3 to "a", 4 to "b"))
        val inserted = initial.after(Patch(4, 4, "乙🍵", 7, 7))
        assertEquals(mapOf(3 to "a", 7 to "b"), inserted.objects)
        assertEquals(inserted, inserted.after(Patch(0, 0, "", 2, 4)))
        val replaced = inserted.after(Patch(2, 4, "好", 3, 3))
        assertEquals(mapOf(6 to "b"), replaced.objects)
        assertEquals("e", replaced.epoch)
        assertEquals(mapOf(3 to "b"), initial.after(Patch(3, 4, "", 3, 3)).objects)
    }

    @Test fun injectedObjectsAndImplicitImageDeletionAreRefused() {
        assertFalse(caret.permitsMixed(Patch(3, 4, "", 3, 3)))
        assertFalse(caret.permitsMixed(Patch(4, 4, PICTURE.toString(), 5, 5)))
        assertTrue(caret.permitsMixed(Patch(2, 3, "好", 3, 3)))
        assertTrue(caret.permitsMixed(Patch(0, 0, "", 2, 5)))
        val selection = caret.copy(anchor = 5, head = 2)
        assertFalse(selection.permitsMixed(Patch(3, 5, "", 3, 3)))
        assertFalse(selection.permitsMixed(Patch(2, 5, "zh", 4, 4, 2, 4)))
        assertTrue(selection.permitsMixed(Patch(2, 5, "周五", 4, 4)))
        assertEquals("🙂周五乙", selection.after(Patch(2, 5, "周五", 4, 4))?.text)
    }

    @Test fun secondBackspaceDeletesTheSelectedImageAndOnlyThatImage() {
        val guard = PictureGuard()
        assertEquals(Backspace.SELECT, guard.backspace(caret, 0, false, false))
        val selected = caret.copy(anchor = 3)
        assertTrue(guard.selected(3, 4))
        for (time in 40L..600L step 40L) {
            assertEquals(Backspace.HOLD, guard.backspace(selected, time, false, false))
        }
        assertEquals(Backspace.ERASE, guard.backspace(selected, 980L, false, false))
        val patches = mutableListOf<Patch>()
        val session = RemoteMirror(caret)
        fun send(before: Mirror, change: Patch): Boolean {
            assertTrue(before.permitsMixed(change))
            patches.add(change)
            return true
        }
        session.publish(selected, send = ::send)
        session.publish(selected.replaceSelection("", true), send = ::send)
        assertEquals(listOf(Patch(0, 0, "", 3, 4), Patch(3, 4, "", 3, 3)), patches)
        assertEquals("🙂甲" + PICTURE + "乙", session.current.text)
    }

    @Test fun realKeyRepeatNeverConfirmsButANewTapCanBeFast() {
        val guard = PictureGuard()
        assertEquals(Backspace.SELECT, guard.backspace(caret, 60L, false, true))
        val selected = caret.copy(anchor = 3)
        assertEquals(Backspace.HOLD, guard.backspace(selected, 580L, true, true))
        assertEquals(Backspace.ERASE, guard.backspace(selected, 610L, false, true))
        assertFalse(guard.selected(3, 4))
    }

    @Test fun changingSelectionCancelsTheGuardAndManualSelectionIsEditable() {
        val guard = PictureGuard()
        guard.backspace(caret, 0, false, false)
        guard.selectionChanged(2, 2)
        assertFalse(guard.selected(3, 4))
        val manual = caret.copy(head = 3)
        assertEquals(Backspace.ERASE, guard.backspace(manual, 10L, false, false))
        assertEquals(Backspace.ERASE, guard.backspace(caret.copy(anchor = 3, head = 3), 20L, false, false))
    }

    @Test fun latinImeRepeatingFoldMustHoldUntilAnotherPress() {
        val guard = PictureGuard()
        assertEquals(Backspace.SELECT, guard.backspace(caret, 0, false, false))
        val selected = caret.copy(anchor = 3)
        fun press(time: Long): Backspace {
            val fold = requireNotNull(FoldedPictures.capture(selected, "epoch", 4, 4, guard.selected(3, 4)))
            guard.selectionChanged(4, 4)
            assertTrue(fold.matches(caret, "epoch", 1, 0, false))
            guard.restore(fold)
            return guard.backspace(fold.original, time, false, false)
        }
        for (t in 40L..1600L step 40L) assertEquals(Backspace.HOLD, press(t))
        assertEquals(Backspace.ERASE, press(2050L))
    }

    @Test fun latinImeManualRangeCanUseUtf16OrCodePointsButOnlyOnTheSameDraft() {
        val manual = Mirror(raw, 5, 0)
        val collapsed = Mirror(raw, 5, 5)
        val fold = requireNotNull(FoldedPictures.capture(manual, "e", 5, 5, false))
        assertTrue(fold.matches(collapsed, "e", 5, 0, false))
        assertTrue(fold.matches(collapsed, "e", 4, 0, true))
        assertFalse(fold.matches(collapsed, "e", 4, 0, false))
        assertFalse(fold.matches(collapsed, "e", 5, 1, false))
        assertFalse(fold.matches(collapsed, "changed", 5, 0, false))
        assertFalse(fold.matches(collapsed.copy(text = raw + "x"), "e", 5, 0, false))
        assertFalse(fold.matches(caret, "e", 5, 0, false))
        assertEquals(null, FoldedPictures.capture(manual, "e", 0, 0, false))
        assertEquals(null, FoldedPictures.capture(Mirror(raw, 0, 3), "e", 3, 3, false))
        val guard = PictureGuard()
        guard.restore(fold)
        assertEquals(Backspace.ERASE, guard.backspace(fold.original, 1, false, false))
        assertEquals("乙", fold.original.replaceSelection("", true).text)
    }

    @Test fun captureUsesExactlyTheBytesSentEvenForPartialLastBlock() {
        val source = ByteArray(BLOCK + 137) { it.toByte() }
        val capture = UploadCapture(source.size.toLong())
        val stream = source.inputStream()
        var offset = 0
        while (true) {
            val (count, encoded) = readBlock(stream, offset, capture)
            if (count == 0) break
            assertTrue(blockBytes(encoded, offset).contentEquals(source.copyOfRange(offset, offset + count)))
            offset += count
        }
        assertTrue(source.contentEquals(capture.data()))
    }
}
