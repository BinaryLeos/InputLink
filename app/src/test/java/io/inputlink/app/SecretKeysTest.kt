package io.inputlink.app

import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import org.junit.Assert.*
import org.junit.Test

class SecretKeysTest {
    private val password = Target("p", "password", preview = false, secretKeys = true)
    private val pin = password.copy(kind = "pin")

    @Test fun onlyNegotiatedSecretTargetsAcceptBareControls() {
        for (control in listOf(Edit("enter"), Edit("escape"))) {
            assertTrue(password.permits(control))
            assertTrue(pin.permits(control))
            assertFalse(password.copy(secretKeys = false).permits(control))
            assertFalse(password.copy(kind = "text").permits(control))
            assertFalse(pin.copy(kind = "number").permits(control))
            assertFalse(password.permits(control.copy(count = 2)))
            assertFalse(password.permits(control.copy(text = "x")))
            assertFalse(password.permits(control.copy(select = true)))
        }
        assertFalse(password.permits(Edit("shortcut")))
        assertFalse(password.permits(Edit("compose", "x")))
        assertFalse(pin.canPick(true))
        assertFalse(password.canPick(false))
    }

    @Test fun noModifiersOtherKeysOrHardwareRepeats() {
        for (platform in listOf("windows", "android")) {
            for (key in ToolbarDefaults.keys(platform)) for (mods in 0..15) {
                val expected = when {
                    mods != 0 -> null
                    key == "Enter" -> Edit("enter")
                    key == "Esc" -> Edit("escape")
                    else -> null
                }
                assertEquals(expected, KeyChord(key, mods).secretEdit())
            }
        }
        for (code in listOf(KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_ESCAPE)) {
            assertEquals(Edit(if (code == KeyEvent.KEYCODE_ESCAPE) "escape" else "enter"),
                secretKeyEvent(code, true, 0))
            assertNull(secretKeyEvent(code, false, 0))
            assertNull(secretKeyEvent(code, true, 1))
        }
        assertNull(secretKeyEvent(KeyEvent.KEYCODE_TAB, true, 0))
    }

    @Test fun imeDoneMeansEnterOnlyIfNoActionWasAdvertised() {
        for (target in listOf(pin, password)) {
            assertEquals(EditorInfo.IME_ACTION_DONE, target.imeAction())
            for (code in listOf(EditorInfo.IME_ACTION_DONE, EditorInfo.IME_ACTION_NONE,
                    EditorInfo.IME_ACTION_UNSPECIFIED)) {
                assertEquals(Edit("enter"), target.requestedAction(code, false))
                assertNull(target.requestedAction(code, true))
                assertNull(target.copy(secretKeys = false).requestedAction(code, false))
            }
            assertNull(target.requestedAction(EditorInfo.IME_ACTION_SEND, false))
            for ((code, name) in receiverActions) {
                val field = target.copy(action = name)
                assertEquals(code, field.imeAction())
                assertEquals(Edit("action", name), field.requestedAction(code, false))
                if (name != "done") assertNull(field.requestedAction(EditorInfo.IME_ACTION_DONE, false))
            }
        }
    }

    @Test fun borrowedSlotsNeverOverwriteTheSavedLayoutOrCustomControls() {
        for (platform in listOf("android", "windows")) for (paired in listOf(false, true)) {
            val saved = ToolbarDefaults.layout(platform, paired)
            val view = saved.forSecretField()
            assertEquals(saved, ToolbarDefaults.layout(platform, paired))
            assertEquals(saved.paired, view.paired)
            assertEquals(saved.row, view.row)
            assertEquals(saved.slots.size, view.slots.size)
            assertEquals(saved.slots.first(), view.slots.first())
            assertEquals(listOf("enter", "escape"), view.slots.mapNotNull { it.chord?.secretEdit()?.kind }.sorted())
            assertEquals(view, view.forSecretField())
        }
        val enter = ToolButton("shortcut", KeyChord("Enter"), "确认")
        val layout = ToolbarLayout(true, listOf(enter, ToolButton("keys"), ToolButton("empty")), emptyList())
        assertEquals(enter, layout.forSecretField().slots.first())
        assertEquals(KeyChord("Esc"), layout.forSecretField().slots.last().chord)
    }

    @Test fun customizedThreeSlotsAlwaysOfferBothControls() {
        val paste = ToolButton("paste")
        val keys = ToolButton("keys")
        val custom = ToolButton("shortcut", KeyChord("Tab"))
        val choices = listOf(paste, keys, custom, ToolButton("shortcut", KeyChord("Enter")),
            ToolButton("shortcut", KeyChord("Esc")))
        for (a in choices) for (b in choices) for (c in choices) {
            val saved = ToolbarLayout(true, listOf(a, b, c), listOf(custom))
            val view = saved.forSecretField()
            assertEquals(3, view.slots.size)
            for (button in listOf(paste, keys)) if (button in saved.slots) assertTrue(button in view.slots)
            val available = view.slots + if (keys in view.slots) view.row else emptyList()
            assertEquals(setOf("enter", "escape"), available.mapNotNull { it.chord?.secretEdit()?.kind }.toSet())
            assertEquals(view, view.forSecretField())
        }
    }
}
