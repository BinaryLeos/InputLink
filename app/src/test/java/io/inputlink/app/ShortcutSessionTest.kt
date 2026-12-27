package io.inputlink.app

import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test

class ShortcutSessionTest {
    private val enter = KeyChord("Enter")
    private val shiftEnter = KeyChord("Enter", 4)

    @Test fun subscriptionsDoNotShareTicketsOrSequences() {
        val channel = ShortcutSession()
        assertNull(channel.next("", enter))
        channel.bind("windows", "first")
        assertEquals(1L, channel.next("first", enter))
        channel.bind("windows", "first")
        assertNull(channel.next("first", KeyChord("Shift", 4)))
        assertEquals(2L, channel.next("first", shiftEnter))
        channel.bind("windows", "")
        assertEquals("windows", channel.platform)
        assertNull(channel.next("first", enter))
        channel.bind("windows", "second")
        assertNull(channel.next("first", shiftEnter))
        assertEquals(1L, channel.next("second", enter))
        channel.clear()
        assertNull(channel.next("second", enter))
        channel.bind("unknown", "third")
        assertEquals("", channel.platform)
        assertNull(channel.next("third", enter))
    }

    @Test fun refusedKeysAreConsumedButStaleOrRepeatedKeysAreNotDelivered() {
        val channel = ShortcutSession()
        channel.bind("android", "one")
        assertFalse(channel.receive("one", 1, KeyChord("Win")))
        assertFalse(channel.receive("one", 1, enter))
        assertFalse(channel.receive("one", 3, enter))
        assertTrue(channel.receive("one", 2, shiftEnter))
        assertFalse(channel.receive("one", 2, shiftEnter))
        channel.bind("android", "two")
        assertFalse(channel.receive("one", 3, enter))
        assertTrue(channel.receive("two", 1, enter))
        channel.clear()
        assertFalse(channel.receive("two", 2, enter))
    }

    @Test fun characterKeysRequireModifiersAndMapWithoutTransmittingText() {
        for (char in '!'..'~') {
            val name = char.uppercase()
            assertFalse(KeyChord(name).valid("android"))
            assertFalse(KeyChord(name).valid("windows"))
            val key = KeyChord(name, 1)
            assertTrue(key.valid("windows"))
            assertNotNull(AndroidShortcuts.map(key))
        }
        assertEquals(KeyEvent.KEYCODE_C, AndroidShortcuts.map(KeyChord("C", 1))!!.first)
        assertEquals(KeyEvent.KEYCODE_1, AndroidShortcuts.map(KeyChord("!", 2))!!.first)
        assertTrue(AndroidShortcuts.map(KeyChord("!", 2))!!.second and KeyEvent.META_SHIFT_ON != 0)
        for (name in listOf("", "a", "ab", " ", "\n", "中", "F13", "Enter+Tab", "A;")) {
            assertNull(AndroidShortcuts.map(KeyChord(name, 1)))
            assertFalse(KeyChord(name, 1).valid("windows"))
        }
    }

    @Test fun noPlatformMixupsOrRawCharacterEntries() {
        for (name in ToolbarDefaults.keys("android")) {
            assertNotNull(AndroidShortcuts.map(KeyChord(name)))
        }
        for (name in listOf("Win", "Insert", "PageUp", "PageDown", "F1", "F12")) {
            assertFalse(KeyChord(name).valid("android"))
            assertTrue(KeyChord(name).valid("windows"))
        }
        assertFalse(KeyChord("C", 8).valid("android"))
        assertFalse(KeyChord("Tab", 16).valid("windows"))
        assertFalse(KeyChord("Ctrl", 2).valid("android"))
        assertTrue(KeyChord("Esc", 5).valid("android"))
        assertFalse(ToolButton("smart").valid("windows", true))
        assertFalse(ToolButton("keys").valid("windows", true))
        assertFalse(ToolButton("shortcut", enter, "a\nb").valid("android", true))
        for (system in listOf("android","windows")) for (paired in listOf(true, false)) {
            val layout = ToolbarDefaults.layout(system, paired)
            assertEquals(6, layout.slots.size + if (paired) 3 else 0)
            assertTrue(layout.slots.all { it.valid(system, false) })
            assertTrue(layout.row.all { it.valid(system, true) })
        }
    }
}
