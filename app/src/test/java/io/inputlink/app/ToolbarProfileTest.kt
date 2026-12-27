package io.inputlink.app

import org.junit.Assert.*
import org.junit.Test

class ToolbarProfileTest {
    @Test fun shortLandscapeReservesAnEditorLineAndBothToolbarRows() {
        val density = 1.875f
        fun dp(value: Int) = kotlin.math.round(value * density).toInt()
        for (height in listOf(185, 275, 335, 420, 650)) {
            for (expanded in listOf(false, true)) for (pinned in listOf(false, true)) {
                val layout = toolbarHeights(height, dp(28), expanded, pinned, ::dp)
                assertTrue(layout.main >= dp(24))
                assertEquals(expanded, layout.strip > 0)
                if (expanded) assertTrue(layout.strip >= dp(24))
                if (!pinned) assertEquals(0, layout.pictures)
                assertTrue(height - layout.main - layout.strip - layout.pictures >= dp(28) + dp(13))
            }
        }
        val fit = toolbarHeights(275, dp(28), true, false, ::dp)
        assertTrue(fit.main >= dp(48) && fit.strip >= dp(48))
        assertEquals(ToolbarHeights(68, 52, 60), toolbarHeights(350, 32, true, true) { it })
    }

    private fun key(name: String, mods: Int = 0, label: String = "") =
        ToolButton("shortcut", KeyChord(name, mods), label)

    @Test fun upgradeKeepsTheThreeOriginalToolsAndTwoFixedControls() {
        for (system in listOf("android", "windows")) {
            val profile = ToolbarProfile.decode(system, null)
            assertTrue(profile.current.paired)
            assertEquals(listOf("paste", "image", "attachment"), profile.current.slots.map { it.kind })
            assertEquals(ToolbarDefaults.layout(system, false), profile.switchMode().current)
            assertEquals(profile, profile.switchMode().switchMode())
            assertEquals(profile, ToolbarProfile.decode(system, profile.encode(system)))
        }
    }

    @Test fun independentMainRowsShareOnlyTheirOwnSystemsStrip() {
        val records = mutableMapOf<String, String>()
        for (system in listOf("android", "windows")) {
            val special = if (system == "windows") key("F10", 8) else ToolButton("action", label = "search")
            val start = ToolbarProfile.decode(system, null)
            val three = listOf(special, ToolButton("empty"), ToolButton("keys"))
            val six = start.alternate.reversed().dropLast(1) + special
            val strip = listOf(key("C", 1, "复制"), special, key("Enter", 4, "换行"))
            val first = start.replace(false, three).switchMode().replace(false, six)
            records[system] = first.replace(true, strip).encode(system)
            assertEquals(start, ToolbarProfile.decode(system, null))
        }
        for ((system, record) in records) {
            val saved = ToolbarProfile.decode(system, record)
            assertFalse(saved.current.paired)
            assertEquals(ToolButton("keys"), saved.alternate[2])
            assertEquals(ToolButton("empty"), saved.alternate[1])
            assertEquals(saved.alternate[0], saved.current.slots.last())
            assertEquals(saved.alternate[0], saved.current.row[1])
            assertEquals(if (system == "windows") "shortcut" else "action", saved.current.row[1].kind)
            val withoutEntry = saved.switchMode().replace(false, List(3) { ToolButton("empty") })
            val reopened = ToolbarProfile.decode(system, withoutEntry.encode(system))
            assertEquals(saved.current.row, reopened.current.row)
            assertEquals(saved.current, reopened.switchMode().current)
            assertEquals(saved.current.row, reopened.reset(system, false).current.row)
            assertEquals(saved.current.slots, reopened.reset(system, false).alternate)
            assertEquals(reopened.current.slots, reopened.reset(system, true).current.slots)
            assertEquals(ToolbarDefaults.layout(system).row, reopened.reset(system, true).current.row)
        }
    }

    @Test fun asciiSeparatorsAndChineseLabelsRoundTrip() {
        for (c in '!'..'~') {
            assertEquals(c.uppercaseChar().toString(), shortcutCharacter(c.toString()))
            val item = key(c.uppercaseChar().toString(), 3, "中;文:|% +")
            val profile = ToolbarProfile.decode("windows", null).replace(true, listOf(item))
            assertEquals(profile, ToolbarProfile.decode("windows", profile.encode("windows")))
        }
        for (text in listOf("", " ", " C", "CC", "Ｃ", "中", "？", "🙂", "\n", "\t", "ı")) {
            assertNull(shortcutCharacter(text))
        }
    }

    @Test fun corruptionDoesNotMoveNeighboursOrEraseTheOtherMode() {
        val start = ToolbarProfile.decode("windows", null).replace(true, listOf(key("Win"), key("Ctrl")))
        val data = start.encode("windows")
        val broken = data.replace("image:0::", "image:0::%XX").replace("Win", "invalid")
        val recovered = ToolbarProfile.decode("windows", broken)
        assertEquals(listOf("paste", "empty", "attachment"), recovered.current.slots.map { it.kind })
        assertEquals(listOf(key("Ctrl")), recovered.current.row)
        assertEquals(start.alternate.drop(2), recovered.alternate.drop(2))
        assertEquals(listOf(key("Ctrl")), ToolbarProfile.decode("android", data).current.row)
        val basic = ToolbarProfile.decode("android", null)
        for (raw in listOf("", "2;1;a;b;c", "1;0;partial", "x".repeat(20_000))) {
            assertEquals(basic, ToolbarProfile.decode("android", raw))
        }
    }

    @Test fun invalidDraftsCannotBeCommitted() {
        val start = ToolbarProfile.decode("android", null)
        for (buttons in listOf(emptyList(), List(33) { key("Ctrl") }, listOf(key("Win")),
            listOf(key("Q")), listOf(key("Ctrl", 2)), listOf(ToolButton("keys")))) {
            assertThrows(IllegalArgumentException::class.java) {
                start.replace(true, buttons).encode("android")
            }
        }
    }
}
