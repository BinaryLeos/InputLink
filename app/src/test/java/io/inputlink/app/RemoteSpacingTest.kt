package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteSpacingTest {
    private val capable = MixedDraft("draft", emptyMap())
    private val image = "甲" + PICTURE + "乙"

    @Test fun eachSpacingKeepsItsOwnValueAndCanBeResetIndependently() {
        val defaults = RemoteSpacing.defaults
        val custom = defaults.changed(false, 173).changed(true, 104)
        assertEquals(1.73f, remoteLineSpacing(capable, "甲乙", custom), 0f)
        assertEquals(1.73f, remoteLineSpacing(null, image, custom), 0f)
        assertEquals(1.04f, remoteLineSpacing(capable, image, custom), 0f)
        val resetPlain = custom.changed(false, defaults.percent(false))
        assertEquals(1f, remoteLineSpacing(null, "文本", resetPlain), 0f)
        assertEquals(1.04f, remoteLineSpacing(capable, image, resetPlain), 0f)
        assertEquals(defaults, resetPlain.changed(true, defaults.percent(true)))
    }

    @Test fun persistedValuesRoundTripInHundredthsIncludingBothEnds() {
        val saved = mutableMapOf<String, Int>()
        fun restore() = RemoteSpacing.read { key, fallback -> saved[key] ?: fallback }
        assertEquals(RemoteSpacing(100, 122), restore())
        for (percent in 100..200) {
            val custom = RemoteSpacing(percent, 300 - percent)
            custom.write { key, value -> saved[key] = value }
            assertEquals(custom, restore())
            assertEquals(percent / 100f, remoteLineSpacing(null, "", restore()), 0f)
            assertEquals((300 - percent) / 100f, remoteLineSpacing(capable, image, restore()), 0f)
        }
        RemoteSpacing.defaults.write { key, value -> saved[key] = value }
        assertEquals(RemoteSpacing(100, 122), restore())
    }

    @Test fun brokenPreferencesRecoverOnlyTheBadSetting() {
        val saved = mutableMapOf<String, Any>()
        fun restore() = RemoteSpacing.read { key, fallback -> (saved[key] ?: fallback) as Int }
        for (bad in listOf(Int.MIN_VALUE, 99, 201, Int.MAX_VALUE, "1.50", 1.5f, true)) {
            saved["lineSpacing.plain"] = bad
            saved["lineSpacing.mixed"] = 200
            assertEquals(RemoteSpacing(100, 200), restore())
            saved["lineSpacing.plain"] = 151
            saved["lineSpacing.mixed"] = bad
            assertEquals(RemoteSpacing(151, 122), restore())
        }
        assertTrue(runCatching { RemoteSpacing(99, 122) }.isFailure)
        assertTrue(runCatching { RemoteSpacing(100, 201) }.isFailure)
    }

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
