package io.inputlink.app

internal fun mouseHeight(screen: Int, available: Int, width: Int = 0, map: MousePosition? = null): Int {
    val space = available.coerceAtLeast(0)
    val pad = minOf(screen * 2 / 5, space)
    if (map == null) return pad
    // Give short phones some flexibility to fit a full-width 16:10 display.
    // Even with two toolbar rows, leave room to operate both surfaces.
    val desired = if (map.width >= map.height)
        (width.toLong() * map.height / map.width).toInt() else 0
    return minOf(pad, space - desired.coerceIn(space / 3, space / 2))
}

/** Physical pixels on the receiver's current display, including both edge pixels. */
internal data class MousePosition(val width: Int, val height: Int, val x: Int, val y: Int) {
    fun contains(px: Int, py: Int) = px in 0 until width && py in 0 until height
    val valid get() = width in 2..131072 && height in 2..131072 && contains(x, y)
}

// Use only the local window owner, never a window title or accessibility node.
internal fun mouseAppAllowed(app: String, own: String) =
    app.isNotBlank() && app != own && app != "android" && app != "com.android.systemui" &&
        app != "com.android.settings" && !app.endsWith(".permissioncontroller") &&
        !app.endsWith(".packageinstaller") && !app.endsWith(".credentialmanager") &&
        !app.endsWith(".securitycenter")

/** Window state stays local. The input window overlays the client without replacing it. */
internal class MouseForeground(private val own: String) {
    private var owner = ""
    private var windowId = -1

    fun clear() {
        owner = ""
        windowId = -1
    }

    fun window(app: String, id: Int, sourceClass: String?, imeClass: String?): Boolean {
        // Without window-content access Android can strip the source window id.
        // Match only our bound IME's actual Dialog, never all windows in our app.
        if (app == own && !imeClass.isNullOrBlank() && sourceClass == imeClass) return false
        if (app == owner && id == windowId) return false
        owner = app
        windowId = id
        return true
    }

    fun allowsMouse(imeVisible: Boolean) = !imeVisible && mouseAppAllowed(owner, own)
}

/** A mouse grant and an empty editor announcement can arrive in either order. */
internal class MouseSession {
    private var system = ""
    private var ticket = ""
    private var sequence = 0
    private var emptyEditor = false
    var position: MousePosition? = null
        private set
    var windows: List<MouseWindow> = emptyList()
        private set

    fun clear() {
        system = ""
        ticket = ""
        sequence = 0
        emptyEditor = false
        position = null
        windows = emptyList()
    }

    fun editor(empty: Boolean) {
        if (!empty) clear() else emptyEditor = true
    }

    fun bind(platform: String?, id: String?) {
        val next = if ((platform == "windows" || platform == "android") && id != null && id.length in 1..64) id else ""
        if (ticket != next || platform != system) {
            sequence = 0
            position = null
            windows = emptyList()
        }
        system = platform.orEmpty()
        ticket = next
    }

    fun available(platform: String) = if (platform == system && emptyEditor) ticket else ""

    // The first position may precede the empty editor or platform announcement.
    // It is only displayed when available() also grants the same ticket.
    fun locate(id: String?, next: MousePosition): Boolean {
        if (ticket.isEmpty() || id != ticket || !next.valid || next == position) return false
        if (position?.width != next.width || position?.height != next.height) windows = emptyList()
        position = next
        return true
    }

    fun layout(id: String?, width: Int, height: Int, next: List<MouseWindow>): Boolean {
        val screen = position ?: return false
        if (!matches(id, width, height) || windows == next ||
            next.size > MouseWindow.LIMIT || next.any { !it.valid(screen) } ||
            next.sumOf { it.items.size } > MouseBarItem.LIMIT ||
            next.count { it.kind == "active" } > 1) return false
        windows = next
        return true
    }

    fun matches(id: String?, width: Int, height: Int) =
        ticket.isNotEmpty() && ticket == id && width == position?.width && height == position?.height

    fun next(id: String): Int? {
        if (!emptyEditor || id.isEmpty() || id != ticket || sequence == Int.MAX_VALUE) return null
        return ++sequence
    }
}

/** The receiver spends a sequence number even when its payload is malformed. */
internal class MouseInput {
    var ticket = ""
        private set
    private var sequence = 0
    private var left = false
    private var right = false
    val held get() = left || right

    fun reset(id: String = "") {
        ticket = id
        sequence = 0
        left = false
        right = false
    }

    fun accept(id: String?, seq: Int?, kind: String, x: Int, y: Int, display: MousePosition? = null): Boolean {
        if (ticket.isEmpty() || ticket != id || sequence == Int.MAX_VALUE || seq != sequence + 1) return false
        sequence++
        if (kind == "position") return !held && display?.valid == true && display.contains(x, y)
        if (kind == "move") return x in -4096..4096 && y in -4096..4096 && (x != 0 || y != 0)
        if (kind == "wheel") return x == 0 && y in -12..12 && y != 0
        if (x != 0 || y != 0) return false
        when (kind) {
            "leftDown" -> if (!left) left = true else return false
            "leftUp" -> if (left) left = false else return false
            "rightDown" -> if (!right) right = true else return false
            "rightUp" -> if (right) right = false else return false
            "release" -> { left = false; right = false }
            "hold" -> return held
            else -> return false
        }
        return true
    }
}
