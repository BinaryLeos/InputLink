package io.inputlink.app

/** The wire format never contains the button caption, a macro or a native key code. */
internal data class KeyChord(val key: String, val mods: Int = 0) {
    val modifier get() = when (key) {
        "Ctrl" -> 1
        "Alt" -> 2
        "Shift" -> 4
        "Win" -> 8
        else -> 0
    }

    fun valid(platform: String): Boolean {
        val mask = when (platform) {
            "windows" -> 15
            "android" -> 7
            else -> return false
        }
        if (mods !in 0..mask || modifier != 0 && mods != 0) return false
        if (key.length == 1) return mods != 0 && key[0] in '!'..'~' && key[0] !in 'a'..'z'
        return key in ToolbarDefaults.keys(platform)
    }

    fun display(): String = buildString {
        if (mods and 1 != 0) append("Ctrl+")
        if (mods and 2 != 0) append("Alt+")
        if (mods and 4 != 0) append("Shift+")
        if (mods and 8 != 0) append("Win+")
        append(key)
    }

    fun compact(): String = buildString {
        if (mods and 1 != 0) append("⌃")
        if (mods and 2 != 0) append("Alt+")
        if (mods and 4 != 0) append("⇧")
        if (mods and 8 != 0) append("Win+")
        append(when (key) {
            "Enter" -> "↵"
            "Backspace" -> "⌫"
            "Delete" -> "Del"
            "Insert" -> "Ins"
            "PageUp" -> "PgUp"
            "PageDown" -> "PgDn"
            "Left" -> "←"
            "Right" -> "→"
            "Up" -> "↑"
            "Down" -> "↓"
            else -> key
        })
    }
}

internal data class ToolButton(val kind: String, val chord: KeyChord? = null, val label: String = "") {
    fun configurationName(platform: String): String = when (kind) {
        "paste" -> "粘贴"
        "image" -> "图片"
        "attachment" -> "附件"
        "keys" -> if (platform == "windows") "Windows 功能键" else "安卓功能键"
        "smart", "action" -> ToolbarDefaults.actionLabel(label)
        "shortcut" -> requireNotNull(chord).display() + if (label.isBlank()) "" else "（$label）"
        else -> "未配置"
    }

    fun valid(platform: String, inRow: Boolean): Boolean {
        if (platform != "android" && platform != "windows") return false
        if (kind == "shortcut") return chord?.valid(platform) == true &&
            label.length <= 12 && label.none { it.isISOControl() || it in '\u202a'..'\u202e' }
        if (chord != null) return false
        if (kind == "action") return platform == "android" && label in receiverActions.values
        if (label.isNotEmpty()) return false
        return when (kind) {
            "smart" -> platform == "android"
            "empty", "paste", "image", "attachment", "keys" -> !inRow
            else -> false
        }
    }
}

internal data class ToolbarLayout(val paired: Boolean, val slots: List<ToolButton>, val row: List<ToolButton>) {
    fun positionName(expanded: Boolean, index: Int): String =
        if (expanded) "第 ${index + 1} 个" else "第 ${index + if (paired) 2 else 1} 格"

    fun positionLabels(platform: String, expanded: Boolean, adding: Boolean): List<String> = buildList {
        val items = if (expanded) row else slots
        items.forEachIndexed { index, button ->
            add("${positionName(expanded, index)} · ${button.configurationName(platform)}")
        }
        if (expanded && adding) add("${positionName(true, items.size)} · 追加到末尾")
    }
}

/** Allocate short windows in pixels, including the space for a readable line of text. */
internal data class ToolbarHeights(val main: Int, val strip: Int, val pictures: Int)

internal fun toolbarHeights(
    height: Int, line: Int, expanded: Boolean, pictures: Boolean, dp: (Int) -> Int
): ToolbarHeights {
    val rows = if (expanded) 2 else 1
    val compact = height < dp(if (expanded) 267 else 215)
    val main = dp(if (compact) 56 else 68)
    val strip = if (expanded) dp(52) else 0
    val available = (height - maxOf(line, dp(30)) - dp(14)).coerceAtLeast(0)
    val photos = if (pictures) minOf(dp(if (compact) 38 else 60),
        (available - rows * dp(34)).coerceAtLeast(0)) else 0
    if (main + strip + photos <= available) return ToolbarHeights(main, strip, photos)
    val row = ((available - photos) / rows).coerceAtLeast(minOf(dp(24), height / (rows + 1)))
    return ToolbarHeights(row, if (expanded) row else 0, photos)
}

internal object ToolbarDefaults {
    private val common = listOf("Ctrl", "Alt", "Shift", "Enter", "Tab", "Esc", "Backspace",
        "Delete", "Space", "Left", "Right", "Up", "Down", "Home", "End")
    private val desktop = common + listOf("Win", "Insert", "PageUp", "PageDown") + (1..12).map { "F$it" }

    fun keys(platform: String): List<String> = when (platform) {
        "android" -> common
        "windows" -> desktop
        else -> emptyList()
    }

    fun actionLabel(action: String): String = when (action) {
        "send" -> "发送"
        "search" -> "搜索"
        "next" -> "下一项"
        "previous" -> "上一项"
        "go" -> "前往"
        "done" -> "完成"
        else -> "智能操作"
    }

    private fun key(name: String, mods: Int = 0, label: String = "") =
        ToolButton("shortcut", KeyChord(name, mods), label)

    fun layout(platform: String, paired: Boolean = true): ToolbarLayout {
        val windows = platform == "windows"
        val basic = listOf(ToolButton("paste"), ToolButton("image"), ToolButton("attachment"))
        if (!windows && platform != "android") return ToolbarLayout(true, basic, emptyList())
        val entries = if (windows) listOf("Shift", "Delete", "Ctrl", "Win", "Esc", "Tab", "Enter")
            else listOf("Shift", "Delete", "Ctrl", "Esc", "Tab", "Enter")
        val newline = key("Enter", 4, "换行")
        val row = entries.map { key(it) } + listOf(newline, key("Alt"), key("Backspace"))
        val action = if (windows) key("Enter", label = "回车") else ToolButton("smart")
        val slots = if (paired) basic else basic + listOf(ToolButton("keys"), action, newline)
        return ToolbarLayout(paired, slots, if (windows) row else listOf(action) + row)
    }
}
