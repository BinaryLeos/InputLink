package io.inputlink.app

internal fun mouseHeight(screen: Int, available: Int) =
    minOf(screen * 2 / 5, available.coerceAtLeast(0))

// Use only the local window owner, never a window title or accessibility node.
internal fun mouseAppAllowed(app: String, own: String) =
    app.isNotBlank() && app != own && app != "android" && app != "com.android.systemui" &&
        app != "com.android.settings" && !app.endsWith(".permissioncontroller") &&
        !app.endsWith(".packageinstaller") && !app.endsWith(".credentialmanager") &&
        !app.endsWith(".securitycenter")

/** A mouse grant and an empty editor announcement can arrive in either order. */
internal class MouseSession {
    private var system = ""
    private var ticket = ""
    private var sequence = 0
    private var emptyEditor = false

    fun clear() {
        system = ""
        ticket = ""
        sequence = 0
        emptyEditor = false
    }

    fun editor(empty: Boolean) {
        if (!empty) clear() else emptyEditor = true
    }

    fun bind(platform: String?, id: String?) {
        val next = if ((platform == "windows" || platform == "android") && id != null && id.length in 1..64) id else ""
        if (ticket != next || platform != system) sequence = 0
        system = platform.orEmpty()
        ticket = next
    }

    fun available(platform: String) = if (platform == system && emptyEditor) ticket else ""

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

    fun accept(id: String?, seq: Int?, kind: String, x: Int, y: Int): Boolean {
        if (ticket.isEmpty() || ticket != id || sequence == Int.MAX_VALUE || seq != sequence + 1) return false
        sequence++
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
