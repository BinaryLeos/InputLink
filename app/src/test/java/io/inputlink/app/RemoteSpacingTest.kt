package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteSpacingTest {
    private val capable = MixedDraft("draft", emptyMap())
    private val image = "甲" + PICTURE + "乙"

    @Test fun plainTextUsesNaturalSpacingEvenInAMixedCapableField() {
        for (text in listOf("", "甲\n乙\n\n丙", "🙂\r\n中文", "〔图片〕")) {
            assertEquals(1f, remoteLineSpacing(null, text), 0f)
            assertEquals(1f, remoteLineSpacing(capable, text), 0f)
        }
        assertEquals(1f, remoteLineSpacing(MixedDraft("draft", mapOf(1 to "hint")), "纯文字"), 0f)
    }

    @Test fun onlyInlinePicturesInAMixedMirrorNeedExtraSpace() {
        assertEquals(1f, remoteLineSpacing(null, image), 0f)
        assertEquals(1.22f, remoteLineSpacing(capable, image), 0f)
        val mapped = MixedDraft.read("draft", image, listOf(1 to "known"))
        assertEquals(1.22f, remoteLineSpacing(mapped, image), 0f)
        val ambiguous = MixedDraft.read("draft", image, listOf(1 to "a", 1 to "b"))
        assertTrue(ambiguous.objects.isEmpty())
        assertEquals(1.22f, remoteLineSpacing(ambiguous, image), 0f)
        assertEquals(1f, remoteLineSpacing(null, image), 0f)
    }

    @Test fun firstAndLastPictureChangeSpacingWithAndWithoutTransferIds() {
        val two = image + PICTURE
        for (hints in listOf(emptyList(), listOf(1 to "one", 3 to "two"))) {
            val state = RemoteMirror(Mirror("甲乙", 1, 1))
            var mixed = MixedDraft.read("draft", two, hints)
            fun spacing() = remoteLineSpacing(mixed, state.current.text)
            fun publish(next: Mirror) = state.publish(next) { before, patch ->
                if (!before.permitsMixed(patch)) false else {
                    mixed = mixed.after(patch)
                    true
                }
            }
            assertEquals(1f, spacing(), 0f)
            assertTrue(state.receive(Mirror(two, 2, 1)))
            assertEquals(1.22f, spacing(), 0f)
            assertTrue(publish(state.current.replaceSelection("")))
            assertEquals(1.22f, spacing(), 0f)
            assertTrue(publish(state.current.copy(anchor = 2, head = 3)))
            assertTrue(publish(state.current.replaceSelection("好")))
            assertEquals(1f, spacing(), 0f)
            assertTrue(state.receive(Mirror(image, 2, 2)))
            assertEquals(1.22f, spacing(), 0f)
            assertTrue(state.receive(Mirror("", 0, 0)))
            assertEquals(1f, spacing(), 0f)
        }
    }

    @Test fun rejectedCompositionDoesNotChangeSpacingOrBackwardsSelection() {
        val original = Mirror(image, 2, 1)
        val state = RemoteMirror(original)
        assertFalse(state.publish(original.replaceSelection("zh"), 1, 3) { before, patch ->
            before.permitsMixed(patch)
        })
        assertEquals(1.22f, remoteLineSpacing(capable, state.current.text), 0f)
        assertEquals(original, state.current)
    }
}
