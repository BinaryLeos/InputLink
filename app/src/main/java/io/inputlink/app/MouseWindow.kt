package io.inputlink.app

import org.json.JSONArray
import org.json.JSONObject

/** Display-relative pixels, with exclusive right and bottom edges. No window identity. */
internal data class MouseWindow(
    val kind: String, val left: Int, val top: Int, val right: Int, val bottom: Int
) {
    fun clipped(screen: MousePosition): MouseWindow? {
        val l = maxOf(0, left)
        val t = maxOf(0, top)
        val r = minOf(screen.width, right)
        val b = minOf(screen.height, bottom)
        if (l >= r || t >= b) return null
        return MouseWindow(kind, l, t, r, b)
    }

    fun valid(screen: MousePosition) = (kind == "active" || kind == "window" || kind == "bar") &&
        left >= 0 && top >= 0 && left < right && top < bottom && right <= screen.width && bottom <= screen.height

    fun isEdgeBar(screen: MousePosition): Boolean {
        val w = right - left
        val h = bottom - top
        return (top == 0 || bottom == screen.height) && w >= screen.width / 2 && h <= screen.height / 4 ||
            (left == 0 || right == screen.width) && h >= screen.height / 2 && w <= screen.width / 4
    }

    fun json(): JSONObject = JSONObject().put("kind", kind).put("left", left).put("top", top)
        .put("right", right).put("bottom", bottom)

    companion object {
        const val LIMIT = 128

        private fun parse(entry: JSONObject): MouseWindow? {
            if (entry.length() != 5) return null
            return MouseWindow(entry.opt("kind") as? String ?: return null,
                entry.opt("left") as? Int ?: return null, entry.opt("top") as? Int ?: return null,
                entry.opt("right") as? Int ?: return null, entry.opt("bottom") as? Int ?: return null)
        }

        // Reject a malformed snapshot as a whole. A valid empty list clears the desktop.
        fun read(entries: JSONArray): List<MouseWindow>? {
            if (entries.length() > LIMIT) return null
            val layout = ArrayList<MouseWindow>(entries.length())
            for (index in 0 until entries.length()) {
                val box = parse(entries.optJSONObject(index) ?: return null) ?: return null
                layout.add(box)
            }
            return layout
        }
    }
}
