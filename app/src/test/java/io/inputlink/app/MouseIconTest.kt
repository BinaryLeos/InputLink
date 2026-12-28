package io.inputlink.app

import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class MouseIconTest {
    private val colors = IntArray(1024) { 0x80aa12fe.toInt() xor it }
    private val icon = MouseIcon.fromPixels(colors)
    private val other = MouseIcon.fromPixels(IntArray(1024) { 0xff801000.toInt() })
    private val app = MouseWindow("active", 20, 30, 680, 570, icon)
    private val dock = MouseWindow("bar", 0, 740, 1200, 800, items = listOf(
        MouseBarItem(201, 740, 263, 800, icon), MouseBarItem(412, 740, 474, 800, other)))
    private val session = MouseSession().apply {
        bind("windows", "current")
        locate("current", MousePosition(1200, 800, 240, 300))
    }

    @Test fun straightArgbHasFixedNetworkOrderAndCanonicalEncoding() {
        val encoded = icon.encode()
        val raw = Base64.getDecoder().decode(encoded)
        assertEquals(4096, raw.size)
        assertEquals(listOf(128, 170, 18, 254), raw.take(4).map { it.toInt() and 255 })
        assertEquals(LanWire.fingerprint(raw), icon.key)
        assertNotEquals(icon.key, other.key)
        assertArrayEquals(colors, MouseIcon.decode(encoded)!!.pixels())
        colors.fill(0)
        assertNotEquals(0, icon.pixels()[0])
        assertNull(MouseIcon.decode(encoded.dropLast(1)))
        assertNull(MouseIcon.decode("!" + encoded.drop(1)))
        assertNull(MouseIcon.decode(Base64.getEncoder().encodeToString(ByteArray(4097))))
        assertNull(MouseIcon.decode(encoded + encoded))
    }

    @Test fun oneCopyPerIconEvenWhenSharedWithTaskbarAndMovingWindows() {
        val first = listOf(app, dock)
        assertEquals(listOf(icon.encode(), other.encode()), first.newIcons(emptyList()))
        val moved = listOf(app.copy(left = 120), dock.copy(items = dock.items.reversed()))
        assertEquals(emptyList<String>(), moved.newIcons(first))
        assertEquals(listOf(other.encode()), moved.newIcons(listOf(app)))
        assertTrue(session.layout("current", 1200, 800, first))
        assertTrue(session.layout("current", 1200, 800, moved))
        assertTrue(session.layout("current", 1200, 800, emptyList()))
        assertEquals(2, first.newIcons(session.windows).size)
    }

    @Test fun invalidButtonsDoNotReplaceTheLastGoodFrame() {
        val good = listOf(app, dock)
        assertTrue(session.layout("current", 1200, 800, good))
        val button = dock.items.first()
        for (bad in listOf(dock.copy(items = listOf(button.copy(top = 739))),
                dock.copy(items = listOf(button.copy(right = 201))),
                dock.copy(items = List(65) { button }), dock.copy(icon = icon),
                app.copy(kind = "window", items = listOf(button)))) {
            assertFalse(session.layout("current", 1200, 800, listOf(bad)))
            assertEquals(good, session.windows)
        }
        assertFalse(session.matches("old", 1200, 800))
        assertFalse(session.matches("current", 800, 1200))
        session.bind("windows", "next")
        assertTrue(session.windows.icons().isEmpty())
        assertFalse(session.matches("next", 1200, 800))
    }
}
