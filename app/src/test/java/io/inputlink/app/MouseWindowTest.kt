package io.inputlink.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MouseWindowTest {
    private val screen = MousePosition(1600, 1000, 800, 500)
    private val back = MouseWindow("window", 40, 50, 600, 460)
    private val front = MouseWindow("active", 200, 200, 1500, 800)
    private val bar = MouseWindow("bar", 0, 950, 1600, 1000)
    private val scene = listOf(back, front, bar)
    private val session = MouseSession().apply { bind("windows", "a") }

    @Test fun layoutMayPrecedeEditorButRequiresCurrentScreen() {
        assertFalse(session.layout("a", 1600, 1000, scene))
        session.locate("a", screen)
        assertTrue(session.layout("a", 1600, 1000, scene))
        assertFalse(session.layout("a", 1600, 1000, scene))
        session.editor(true)
        assertEquals(scene, session.windows)
        assertEquals(1, session.next("a"))
        session.locate("a", screen.copy(x = 1500))
        assertEquals(scene, session.windows)
        assertTrue(session.layout("a", 1600, 1000, listOf(front, bar)))
        assertEquals(2, session.next("a"))
        assertTrue(session.layout("a", 1600, 1000, emptyList()))
        assertTrue(session.windows.isEmpty())
    }

    @Test fun staleOrMalformedSnapshotsNeverPartiallyReplaceTheMap() {
        session.locate("a", screen)
        session.layout("a", 1600, 1000, scene)
        assertFalse(session.layout("b", 1600, 1000, emptyList()))
        assertFalse(session.layout("a", 1000, 1600, emptyList()))
        for (invalid in listOf(back.copy(kind = "title"), back.copy(left = -1), back.copy(bottom = 1001),
            bar.copy(right = 1601), bar.copy(bottom = 950), back.copy(left = 780), front)) {
            assertFalse(session.layout("a", 1600, 1000, listOf(front, invalid)))
        }
        assertFalse(session.layout("a", 1600, 1000, List(129) { back }))
        assertEquals(scene, session.windows)
        assertTrue(session.layout("a", 1600, 1000, List(128) { back }))
    }

    @Test fun revokeResizeSwitchAndDisconnectForgetWindowGeometry() {
        session.locate("a", screen)
        session.layout("a", 1600, 1000, scene)
        session.locate("a", MousePosition(1000, 1600, 90, 300))
        assertTrue(session.windows.isEmpty())
        assertFalse(session.layout("a", 1600, 1000, scene))
        for (reset in listOf<() -> Unit>({ session.bind("windows", "b") }, { session.editor(false) },
            { session.bind("android", "a") }, { session.clear() })) {
            session.bind("windows", "a")
            session.locate("a", screen)
            session.layout("a", 1600, 1000, scene)
            reset()
            assertTrue(session.windows.isEmpty())
            assertFalse(session.layout("a", 1600, 1000, scene))
        }
    }

    @Test fun androidClipsOffscreenWindowsAndRejectsUnrelatedSystemOverlays() {
        assertEquals(back.copy(left = 0, top = 0), back.copy(left = -80, top = -120).clipped(screen))
        assertNull(back.copy(left = 1600, right = 2000).clipped(screen))
        assertTrue(bar.isEdgeBar(screen))
        assertTrue(bar.copy(top = 0, bottom = 48).isEdgeBar(screen))
        assertTrue(bar.copy(top = 0, left = 1540).isEdgeBar(screen))
        assertFalse(front.isEdgeBar(screen))
        assertFalse(bar.copy(top = 0).isEdgeBar(screen))
    }
}
