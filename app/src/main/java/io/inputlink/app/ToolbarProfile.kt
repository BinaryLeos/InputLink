package io.inputlink.app

import java.net.URLDecoder
import java.net.URLEncoder

// Accept the user's keyboard output as-is, except for ASCII letter case. Do not
// normalize full-width input or silently take the first character of a paste.
internal fun shortcutCharacter(text: CharSequence): String? =
    text.singleOrNull()?.takeIf { it in '!'..'~' }?.uppercaseChar()?.toString()

/** One receiver system, two independent main rows and one shared strip of function keys. */
internal data class ToolbarProfile(val current: ToolbarLayout, val alternate: List<ToolButton>) {
    fun switchMode() = ToolbarProfile(current.copy(paired = !current.paired, slots = alternate), current.slots)

    fun replace(expanded: Boolean, items: List<ToolButton>) = copy(
        current = if (expanded) current.copy(row = items) else current.copy(slots = items)
    )

    fun reset(platform: String, expanded: Boolean): ToolbarProfile {
        val defaults = ToolbarDefaults.layout(platform, current.paired)
        return replace(expanded, if (expanded) defaults.row else defaults.slots)
    }

    // Version, active mode, three slots, six slots and strip. Escape the key and
    // caption separately since even a separator can be the user's shortcut key.
    fun encode(platform: String): String {
        val three = if (current.paired) current.slots else alternate
        val six = if (current.paired) alternate else current.slots
        require(three.size == 3 && six.size == 6 && current.row.size in 1..MAX_KEYS)
        fun write(items: List<ToolButton>, expanded: Boolean = false) = items.joinToString("|") {
            require(it.valid(platform, expanded))
            val key = it.chord
            listOf(it.kind, key?.mods ?: 0, escape(key?.key.orEmpty()), escape(it.label)).joinToString(":")
        }
        return listOf("1", if (current.paired) "1" else "0",
            write(three), write(six), write(current.row, true)).joinToString(";")
    }

    companion object {
        const val MAX_KEYS = 32
        private fun escape(value: String) = URLEncoder.encode(value, "UTF-8")
        private fun unescape(value: String) = URLDecoder.decode(value, "UTF-8")

        private fun readButton(value: String, platform: String, expanded: Boolean): ToolButton? {
            val parts = value.split(':')
            if (parts.size != 4) return null
            val mods = parts[1].toIntOrNull() ?: return null
            return try {
                val key = unescape(parts[2])
                if (key.isEmpty() && mods != 0) return null
                val chord = if (key.isEmpty()) null else KeyChord(key, mods)
                ToolButton(parts[0], chord, unescape(parts[3])).takeIf { it.valid(platform, expanded) }
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        fun decode(platform: String, raw: String?): ToolbarProfile {
            val defaults = ToolbarDefaults.layout(platform, true)
            val full = ToolbarDefaults.layout(platform, false).slots
            val parts = raw?.takeIf { it.length <= 16_384 }?.split(';', limit = 6)
            if (parts == null || parts.size != 5 || parts[0] != "1") return ToolbarProfile(defaults, full)
            fun slots(value: String, fallback: List<ToolButton>): List<ToolButton> {
                val items = value.split('|', limit = fallback.size + 1)
                if (items.size != fallback.size) return fallback
                // A broken button must not shift neighbouring actions to a different finger.
                return items.map { readButton(it, platform, false) ?: ToolButton("empty") }
            }
            val row = parts[4].split('|', limit = MAX_KEYS + 1).takeIf { it.size <= MAX_KEYS }
                ?.mapNotNull { readButton(it, platform, true) }.orEmpty().ifEmpty { defaults.row }
            val profile = ToolbarProfile(defaults.copy(slots = slots(parts[2], defaults.slots), row = row),
                slots(parts[3], full))
            return if (parts[1] == "0") profile.switchMode() else profile
        }
    }
}
