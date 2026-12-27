package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolbarGestureTest {
    private val gesture = ToolbarGesture()
    private val ctrl = KeyChord("Ctrl")
    private val shift = KeyChord("Shift")
    private val tab = KeyChord("Tab")
    private val esc = KeyChord("Esc")

    @Test fun swipeCannotReenterAKeyAndReleaseIt() {
        val touch = ToolbarTouch(8)
        touch.down(12f, 20f, true)
        assertTrue(touch.accepts(13f, 21f, false))
        assertFalse(touch.accepts(26f, 22f, false))
        assertFalse(touch.accepts(12f, 20f, true))
        touch.down(12f, 20f, true)
        assertFalse(touch.accepts(12f, 5f, true))
        touch.down(12f, 20f, true)
        assertTrue(touch.accepts(14f, 15f, true))
        assertFalse(touch.accepts(14f, 15f, true))
    }

    @Test fun cancelledOrDisabledTouchesCannotLandOnNewTarget() {
        for (slop in listOf(8, null)) {
            val touch = ToolbarTouch(slop)
            touch.down(0f, 0f, true)
            touch.cancel()
            assertFalse(touch.accepts(0f, 0f, true))
            touch.down(0f, 0f, false)
            assertFalse(touch.accepts(0f, 0f, true))
            touch.down(0f, 0f, true)
            assertTrue(touch.accepts(0f, 0f, true))
        }
    }

    @Test fun tappingModifierSendsItAndNeverModifiesTheNextKey() {
        for (name in listOf("Ctrl", "Shift", "Alt", "Win")) {
            val key = KeyChord(name)
            assertEquals(key, gesture.tap(key, true))
            assertEquals(tab, gesture.tap(tab, true))
            assertEquals(0, gesture.modifiers)
        }
    }

    @Test fun severalHoldsArmExactlyOneCombination() {
        gesture.hold(ctrl)
        gesture.hold(shift)
        assertTrue(gesture.selected(ctrl))
        assertTrue(gesture.selected(shift))
        assertFalse(gesture.selected(tab))
        assertEquals(KeyChord("Esc", 5), gesture.tap(esc, true))
        assertFalse(gesture.selected(shift))
        assertEquals(esc, gesture.tap(esc, true))
    }

    @Test fun tappingAnArmedModifierCancelsOnlyThatModifier() {
        gesture.hold(ctrl)
        gesture.hold(shift)
        assertNull(gesture.tap(ctrl, true))
        assertTrue(gesture.selected(shift))
        assertEquals(KeyChord("Tab", 4), gesture.tap(tab, true))
        gesture.hold(shift)
        gesture.hold(shift)
        assertEquals(tab, gesture.tap(tab, true))
    }

    @Test fun presetAndMainRowButtonsExecuteTheirOwnBinding() {
        val newline = KeyChord("Enter", 4)
        for (inRow in listOf(true, false)) {
            gesture.hold(ctrl)
            assertEquals(newline, gesture.tap(newline, inRow))
            assertEquals(tab, gesture.tap(tab, true))
        }
        gesture.hold(shift)
        assertEquals(esc, gesture.tap(esc, false))
        assertEquals(0, gesture.modifiers)
    }

    @Test fun interruptionDropsPendingKeysWithoutSendingThem() {
        gesture.hold(KeyChord("Win"))
        gesture.hold(shift)
        gesture.clear()
        assertEquals(tab, gesture.tap(tab, true))
        assertEquals(0, gesture.modifiers)
    }

    @Test fun smartAndFixedKeysFollowTheActualNonSecretEditor() {
        val smart = ToolButton("smart")
        val send = ToolButton("action", label = "send")
        assertNull(smart.editorAction(null))
        assertNull(send.editorAction(null))
        for (action in receiverActions.values) {
            val field = Target("id", action = action)
            assertEquals(action, smart.editorAction(field))
            assertEquals(action.takeIf { it == "send" }, send.editorAction(field))
            assertNull(smart.editorAction(field.copy(kind = "password")))
            assertNull(send.editorAction(field.copy(kind = "pin")))
        }
        for (action in listOf("", "none", "custom")) {
            assertNull(smart.editorAction(Target("id", action = action)))
        }
    }
}
