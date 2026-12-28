package io.inputlink.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MouseForegroundTest {
    private val own = "io.inputlink.app"
    private val client = "io.inputlink.fixture"
    private val keyboard = "test.BoundInputWindow"
    private val foreground = MouseForeground(own)

    private fun window(app: String, id: Int = -1, source: String? = "test.Activity") =
        foreground.window(app, id, source, keyboard)

    @Test fun closingTheImeRestoresTheSameClientWithoutAnotherWindowEvent() {
        assertTrue(window(client))
        repeat(3) {
            assertTrue(foreground.allowsMouse(imeVisible = false))
            // With no window-content access, both windows can have id -1.
            assertFalse(window(own, source = keyboard))
            assertFalse(foreground.allowsMouse(imeVisible = true))
            // The editor can finish or restart while the keyboard is still on screen.
            assertFalse(window(client))
            assertFalse(foreground.allowsMouse(imeVisible = true))
            assertTrue(foreground.allowsMouse(imeVisible = false))
        }
    }

    @Test fun aRealWindowChangeDuringEditingTakesPrecedenceOverTheIme() {
        for (blocked in listOf(own, "com.android.settings", "com.android.systemui",
            "com.android.permissioncontroller", "android", "")) {
            assertTrue(window(client))
            assertFalse(window(own, source = keyboard))
            assertTrue(window(blocked))
            assertFalse(window(own, source = keyboard))
            assertFalse(foreground.allowsMouse(imeVisible = false))
        }
    }

    @Test fun noKeyboardClassGuessingOrMatchingByPackageAlone() {
        assertFalse(window(own, source = keyboard))
        assertFalse(foreground.allowsMouse(imeVisible = false))
        assertTrue(window(client))
        assertTrue(foreground.window(own, -1, keyboard, null))
        assertFalse(foreground.allowsMouse(imeVisible = false))
        assertTrue(window(client))
        assertTrue(window(own, source = null))
        assertFalse(foreground.allowsMouse(imeVisible = false))
        assertTrue(window(client))
        assertTrue(window("com.android.settings", source = keyboard))
        assertFalse(foreground.allowsMouse(imeVisible = false))
    }

    @Test fun onlyNewRealWindowsInterruptTheCurrentGrant() {
        assertTrue(window(client, 10))
        assertFalse(window(own, 11, keyboard))
        assertFalse(window(client, 10))
        assertTrue(window(client, 12))
        assertTrue(window("other.app", 12))
        assertTrue(foreground.allowsMouse(imeVisible = false))
    }

    @Test fun interruptOrRevocationRequiresFreshWindowEvidence() {
        assertTrue(window(client))
        foreground.clear()
        assertFalse(window(own, source = keyboard))
        assertFalse(foreground.allowsMouse(imeVisible = false))
        assertTrue(window(client))
        assertTrue(foreground.allowsMouse(imeVisible = false))
    }
}
