package io.inputlink.app

import org.json.JSONArray
import org.json.JSONObject

/** Display-relative pixels, with exclusive right and bottom edges. No window identity. */
internal data class MouseWindow(
    val kind: String, val left: Int, val top: Int, val right: Int, val bottom: Int,
    val icon: MouseIcon? = null, val items: List<MouseBarItem> = emptyList()
) {
    fun clipped(screen: MousePosition): MouseWindow? {
        val l = maxOf(0, left)
        val t = maxOf(0, top)
        val r = minOf(screen.width, right)
        val b = minOf(screen.height, bottom)
        if (l >= r || t >= b) return null
        return copy(left = l, top = t, right = r, bottom = b)
    }

    fun valid(screen: MousePosition) = (kind == "active" || kind == "window" || kind == "bar") &&
        left >= 0 && top >= 0 && left < right && top < bottom && right <= screen.width && bottom <= screen.height &&
        (kind != "bar" || icon == null) && items.all { it.inside(this) }

    fun isEdgeBar(screen: MousePosition): Boolean {
        val w = right - left
        val h = bottom - top
        return (top == 0 || bottom == screen.height) && w >= screen.width / 2 && h <= screen.height / 4 ||
            (left == 0 || right == screen.width) && h >= screen.height / 2 && w <= screen.width / 4
    }

    fun json(): JSONObject = JSONObject().put("kind", kind).put("left", left).put("top", top)
        .put("right", right).put("bottom", bottom).apply {
            icon?.let { put("icon", it.key) }
            if (items.isNotEmpty()) {
                val buttons = JSONArray()
                for (item in items) buttons.put(JSONObject().put("left", item.left).put("top", item.top)
                    .put("right", item.right).put("bottom", item.bottom).put("icon", item.icon.key))
                put("items", buttons)
            }
        }

    companion object {
        const val LIMIT = 128

        private fun parse(entry: JSONObject, icons: Map<String, MouseIcon>, remaining: Int): MouseWindow? {
            val kind = entry.opt("kind") as? String ?: return null
            val image = if (entry.has("icon") && kind != "bar")
                icons[entry.opt("icon") as? String ?: return null] ?: return null else null
            val buttons = if (entry.has("items") && kind == "bar")
                entry.optJSONArray("items") ?: return null else null
            if (entry.length() != (if (image != null || buttons != null) 6 else 5)) return null
            val items = if (buttons == null) emptyList() else {
                if (buttons.length() > remaining) return null
                List(buttons.length()) { i ->
                    val b = buttons.optJSONObject(i) ?: return null
                    if (b.length() != 5) return null
                    MouseBarItem(b.opt("left") as? Int ?: return null, b.opt("top") as? Int ?: return null,
                        b.opt("right") as? Int ?: return null, b.opt("bottom") as? Int ?: return null,
                        icons[b.opt("icon") as? String ?: return null] ?: return null)
                }
            }
            return MouseWindow(kind, entry.opt("left") as? Int ?: return null, entry.opt("top") as? Int ?: return null,
                entry.opt("right") as? Int ?: return null, entry.opt("bottom") as? Int ?: return null, image, items)
        }

        // Reject a malformed snapshot as a whole. A valid empty list clears the desktop.
        fun read(entries: JSONArray, payloads: JSONArray?, previous: List<MouseWindow>): List<MouseWindow>? {
            if (entries.length() > LIMIT) return null
            val added = mutableMapOf<String, MouseIcon>()
            if (payloads != null) {
                if (payloads.length() > entries.length() + MouseBarItem.LIMIT) return null
                for (index in 0 until payloads.length()) {
                    val icon = MouseIcon.decode(payloads.opt(index) as? String ?: return null) ?: return null
                    if (added.put(icon.key, icon) != null) return null
                }
            }
            val available = previous.icons() + added
            val layout = ArrayList<MouseWindow>(entries.length())
            var remaining = MouseBarItem.LIMIT
            for (index in 0 until entries.length()) {
                val box = parse(entries.optJSONObject(index) ?: return null, available, remaining) ?: return null
                remaining -= box.items.size
                layout.add(box)
            }
            if (added.isNotEmpty() && !layout.icons().keys.containsAll(added.keys)) return null
            return layout
        }
    }
}
