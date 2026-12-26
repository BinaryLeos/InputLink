package io.inputlink.app

import android.view.inputmethod.InputConnection
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReceiverMirrorTest {
    @Test fun acceptsOnlyTheFullTextWithValidOffsetsAndTail() {
        val value = "A🚆车站"
        assertEquals(Mirror(value, 3, 1), completeMirror(value, 0, -1, 3, 1) { "车站" })
        assertEquals(Mirror("", 0, 0), completeMirror("", 0, -1, 0, 0) { "" })
        assertNull(completeMirror(value, 4, -1, 0, 0) { value })
        assertNull(completeMirror(value, 0, 0, 0, 0) { value })
        assertNull(completeMirror(value, 0, -1, 2, 3) { "车站" })
        assertNull(completeMirror(value, 0, -1, -1, 1) { "🚆车站" })
        assertNull(completeMirror("A", 0, -1, 1, 1) { "后" })
        assertNull(completeMirror("Ab", 0, -1, 1, 1) { "c" })
        assertNull(completeMirror("", 0, -1, 0, 0) { null })
    }

    @Test fun enforcesUtf8SizeEvenIfCodeUnitCountIsSmaller() {
        val fits = "🚆".repeat(65536)
        assertEquals(Mirror(fits, 0, 0), completeMirror(fits, 0, -1, 0, 0) { fits })
        assertNull(completeMirror(fits + "a", 0, -1, 0, 0) { error("must refuse before IPC") })
    }

    @Test fun cancellingARevisedPreviewRestoresOnlyTheOriginalSelection() {
        val before = Mirror("明天十点集合", 4, 2)
        val first = Patch(2, 4, "j", 3, 3, 2, 3)
        val one = before.after(first)!!
        val previous = ReceiverComposition.track(null, before, first, one)
        val extend = Patch(3, 3, "iu", 5, 5, 2, 5)
        val two = one.after(extend)!!
        val preview = ReceiverComposition.track(previous, one, extend, two)!!
        assertEquals(before, two.after(preview.undo!!))
        assertNull(ReceiverComposition.track(preview, two, Patch(0, 0, "", 5, 5), two))
    }

    @Test fun composingOverExistingContentDoesNotOwnThatText() {
        val before = Mirror("已写入", 3, 3)
        val mark = Patch(0, 0, "", 3, 3, 0, 3)
        assertNull(ReceiverComposition.track(null, before, mark, before)!!.undo)
        val mixed = Patch(3, 3, "你hao", 7, 7, 4, 7)
        val next = before.after(mixed)!!
        val preview = ReceiverComposition.track(null, before, mixed, next)!!
        assertEquals(Mirror("已写入你", 4, 4), next.after(preview.undo!!))
    }

    private val calls = mutableListOf<String>()

    private fun recordingConnection(fail: String = "") = Proxy.newProxyInstance(
        javaClass.classLoader, arrayOf(InputConnection::class.java)
    ) { _, method, args ->
        calls.add(method.name + "(" + args.orEmpty().joinToString(",") + ")")
        method.name != fail
    } as InputConnection

    @Test fun checksTheActualSelectionAndTextBeforeReplacingOrRollingBack() {
        val before = Mirror("明天十点", 2, 4)
        val ic = recordingConnection()
        for (other in listOf(null, before.copy(text = "明天九点"), before.copy(head = 3))) {
            calls.clear()
            ic.checkedBatch(before, { other }) { error("stale edit") }
            assertEquals(listOf("beginBatchEdit()", "endBatchEdit()"), calls)
        }
        calls.clear()
        ic.checkedBatch(before, { before }) { ic.setSelection(0, 0) }
        assertEquals(listOf("beginBatchEdit()", "setSelection(0,0)", "endBatchEdit()"), calls)
        calls.clear()
        val rejected = recordingConnection("beginBatchEdit")
        rejected.checkedBatch(before, { before }) { error("should not write") }
        assertEquals(listOf("beginBatchEdit()"), calls)
    }

    @Test fun selectionAndCompositionOnlyNeverRewriteExistingText() {
        val before = Mirror("明天十点", 2, 4)
        val mark = Patch(0, 0, "", 4, 2, 2, 4)
        val marked = before.after(mark)!!
        val ic = recordingConnection()
        assertTrue(ic.writePatch(before, mark, marked))
        assertEquals(listOf("finishComposingText()", "setComposingRegion(2,4)", "setSelection(4,2)"), calls)
        calls.clear()
        assertTrue(ic.writePatch(marked, Patch(0, 0, "", 4, 2), marked))
        assertEquals(listOf("finishComposingText()", "setSelection(4,2)"), calls)
    }

    @Test fun onlyWritesTheReplacementAndStopsOnRejectedSelection() {
        val before = Mirror("明天十点见", 2, 4)
        val patch = Patch(2, 3, "九", 3, 3)
        val after = before.after(patch)!!
        assertTrue(recordingConnection().writePatch(before, patch, after))
        assertEquals(listOf("finishComposingText()", "setSelection(2,3)",
            "commitText(九,1)", "setSelection(3,3)"), calls)
        calls.clear()
        assertFalse(recordingConnection("setSelection").writePatch(before, patch, after))
        assertEquals(listOf("finishComposingText()", "setSelection(2,3)"), calls)
    }
}
