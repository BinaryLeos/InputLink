package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MouseSessionTest {
    @Test fun androidMouseIsIndependentOfEditAndShortcutCounters() {
        val session = MouseSession()
        session.editor(true)
        session.bind("android", "a")
        assertEquals("a", session.available("android"))
        assertEquals("", session.available("windows"))
        session.editor(false)
        assertNull(session.next("a"))
        session.bind("android", "b")
        session.editor(true)
        assertEquals(1, session.next("b"))
    }

    @Test fun androidPressReleaseAndReplay() {
        val input = MouseInput()
        input.reset("first")
        assertFalse(input.accept("stale", 1, "leftDown", 0, 0))
        assertTrue(input.accept("first", 1, "leftDown", 0, 0))
        assertFalse(input.accept("first", 1, "leftDown", 0, 0))
        assertFalse(input.accept("first", 2, "leftDown", 0, 0))
        assertTrue(input.accept("first", 3, "hold", 0, 0))
        assertTrue(input.accept("first", 4, "move", -34, 90))
        assertTrue(input.held)
        assertTrue(input.accept("first", 5, "release", 0, 0))
        assertFalse(input.held)
        assertFalse(input.accept("first", 6, "leftUp", 0, 0))
        assertFalse(input.accept("first", 7, "wheel", 1, 0))
        assertFalse(input.accept("first", 8, "move", 4097, 0))
        assertTrue(input.accept("first", 9, "wheel", 0, -1))
        assertTrue(input.accept("first", 10, "rightDown", 0, 0))
        input.reset("second")
        assertFalse(input.held)
        assertFalse(input.accept("first", 11, "rightUp", 0, 0))
        assertFalse(input.accept("second", 1, "hold", 0, 0))
        assertTrue(input.accept("second", 2, "move", 1, 0))
    }

    @Test fun skipUnknownAndSensitiveWindows() {
        for (app in listOf("", "io.inputlink.app", "android", "com.android.systemui", "com.android.settings",
            "com.google.android.permissioncontroller", "com.android.packageinstaller", "com.miui.securitycenter"))
            assertFalse(mouseAppAllowed(app, "io.inputlink.app"))
        assertTrue(mouseAppAllowed("io.inputlink.fixture", "io.inputlink.app"))
    }
    @Test fun requiresBothAnnouncementsInEitherOrder() {
        val session = MouseSession()
        session.bind("windows", "a")
        assertEquals("", session.available("windows"))
        assertNull(session.next("a"))
        session.editor(true)
        assertEquals("a", session.available("windows"))
        assertEquals("", session.available("android"))
        assertEquals(1, session.next("a"))
        session.bind("windows", "a")
        session.editor(true)
        assertEquals(2, session.next("a"))
        session.editor(false)
        session.editor(true)
        assertNull(session.next("a"))
        session.bind("windows", "b")
        assertNull(session.next("a"))
        assertEquals(1, session.next("b"))
    }

    @Test fun idleRevocationAndBadGrantsNeverRestoreAButton() {
        val session = MouseSession()
        session.editor(true)
        assertEquals("", session.available("windows")) // legacy receiver
        for ((platform, ticket) in listOf("windows" to "", "unknown" to "a",
            "windows" to "x".repeat(65), "windows" to null, null to null)) {
            session.bind("windows", "old")
            session.bind(platform, ticket)
            assertNull(session.next("old"))
            assertNull(session.next(""))
            assertEquals("", session.available("windows"))
        }
        session.bind("windows", "old")
        session.clear()
        session.bind("windows", "new")
        assertNull(session.next("new"))
        session.editor(true)
        assertEquals(1, session.next("new"))
    }

    @Test fun controlAreaFitsAboveBothToolbarRows() {
        assertEquals(640, mouseHeight(1600, 1200))
        assertEquals(288, mouseHeight(720, 335))
        assertEquals(167, mouseHeight(720, 167))
        assertEquals(0, mouseHeight(720, -12))
        val wide = MousePosition(1920, 1200, 0, 0)
        assertEquals(640, mouseHeight(1600, 1156, 720, wide))
        assertEquals(490, mouseHeight(1280, 940, 720, wide))
        assertEquals(200, mouseHeight(1280, 400, 720, wide))
        assertEquals(640, mouseHeight(1600, 1156, 720, MousePosition(1000, 1600, 0, 0)))
    }

    @Test fun positionCanPrecedeEditorButCannotCrossTicketsOrResume() {
        val m = MouseSession()
        val initial = MousePosition(1920, 1080, 0, 0)
        assertFalse(m.locate("", initial))
        m.bind("windows", "a")
        assertTrue(m.locate("a", initial))
        assertEquals("", m.available("windows"))
        m.editor(true)
        assertEquals("a", m.available("windows"))
        assertEquals(initial, m.position)
        assertFalse(m.locate("a", initial))
        assertTrue(m.locate("a", initial.copy(x = 100)))
        assertEquals(1, m.next("a"))
        m.bind("windows", "b")
        assertNull(m.position)
        assertFalse(m.locate("a", initial))
        assertTrue(m.locate("b", initial))
        m.editor(false)
        assertNull(m.position)
        assertFalse(m.locate("b", initial))
        m.bind("android", "c")
        m.editor(true)
        assertTrue(m.locate("c", initial))
        m.clear()
        assertNull(m.position)
        assertFalse(m.locate("c", initial))
    }

    @Test fun rejectInvalidScreenReportsWithoutReplacingLastPoint() {
        val m = MouseSession()
        m.bind("android", "a")
        val valid = MousePosition(1600, 1000, 1599, 999)
        assertTrue(m.locate("a", valid))
        for (point in listOf(valid.copy(width = 1, x = 0), valid.copy(height = 131073),
            valid.copy(width = Int.MAX_VALUE), valid.copy(x = -1), valid.copy(y = -1),
            valid.copy(x = 1600), valid.copy(y = 1000))) {
            assertFalse(m.locate("a", point))
            assertEquals(valid, m.position)
        }
    }

    @Test fun jumpsAreNegotiatedBoundedAndNeverPressOrDrag() {
        val input = MouseInput()
        input.reset("a")
        val screen = MousePosition(7680, 4320, 1, 1)
        assertFalse(input.accept("a", 1, "position", 12, 30))
        assertFalse(input.accept("a", 1, "position", 0, 0, screen))
        assertTrue(input.accept("a", 2, "position", 0, 0, screen))
        assertTrue(input.accept("a", 3, "position", 7679, 4319, screen))
        assertFalse(input.held)
        assertFalse(input.accept("a", 4, "position", 0, 4320, screen))
        assertFalse(input.accept("a", 5, "position", 7680, 0, screen))
        assertTrue(input.accept("a", 6, "leftDown", 0, 0))
        assertFalse(input.accept("a", 7, "position", 1, 2, screen))
        assertTrue(input.held)
        assertTrue(input.accept("a", 8, "leftUp", 0, 0))
        assertTrue(input.accept("a", 9, "position", 1, 2, screen))
    }
}
