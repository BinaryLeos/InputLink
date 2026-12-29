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

    @Test fun expandedPositionsShowCurrentKeysAndOnlyOfferAppendWhenAdding() {
        val layout = ToolbarDefaults.layout("windows")
        val adding = layout.positionLabels("windows", expanded = true, adding = true)
        assertEquals(11, adding.size)
        assertEquals("第 1 个 · Shift", adding.first())
        assertEquals("第 8 个 · Shift+Enter（换行）", adding[7])
        assertEquals("第 10 个 · Backspace", adding[9])
        assertEquals("第 11 个 · 追加到末尾", adding.last())
        assertEquals(adding.dropLast(1), layout.positionLabels("windows", expanded = true, adding = false))

        val draft = layout.copy(row = listOf(key("V", 1, "粘贴"), key("V", 1), key("Backspace", 15, "删除")))
        assertEquals(listOf("第 1 个 · Ctrl+V（粘贴）", "第 2 个 · Ctrl+V",
            "第 3 个 · Ctrl+Alt+Shift+Win+Backspace（删除）"),
            draft.positionLabels("windows", expanded = true, adding = false))
        val moved = draft.copy(row = draft.row.reversed())
        assertEquals("第 3 个 · Ctrl+V（粘贴）", moved.positionLabels("windows", true, true)[2])
    }

    @Test fun mainPositionsRespectFixedSlotsAndReceiverActions() {
        val paired = ToolbarDefaults.layout("android")
        assertEquals(listOf("第 2 格 · 粘贴", "第 3 格 · 图片", "第 4 格 · 附件"),
            paired.positionLabels("android", expanded = false, adding = false))
        val six = ToolbarDefaults.layout("android", paired = false).copy(slots = listOf(
            ToolButton("empty"), key("Space"), ToolButton("keys"), ToolButton("smart"),
            ToolButton("action", label = "send"), ToolButton("action", label = "search")))
        assertEquals(listOf("第 1 格 · 未配置", "第 2 格 · Space", "第 3 格 · 安卓功能键",
            "第 4 格 · 智能操作", "第 5 格 · 发送", "第 6 格 · 搜索"),
            six.positionLabels("android", expanded = false, adding = false))
        assertEquals("第 4 格 · Windows 功能键",
            ToolbarDefaults.layout("windows", false).positionLabels("windows", false, false)[3])
    }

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
