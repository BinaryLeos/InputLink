package io.inputlink.app

import kotlin.math.abs

/** An interrupted or scrolled tap stays cancelled even when the finger returns to its origin. */
internal class ToolbarTouch(private val slop: Int?) {
    private var active = false
    private var startX = 0f
    private var startY = 0f

    fun down(x: Float, y: Float, enabled: Boolean) {
        active = enabled
        startX = x
        startY = y
    }

    fun cancel() {
        active = false
    }

    fun accepts(x: Float, y: Float, release: Boolean): Boolean {
        val tap = active && (slop == null || abs(x - startX) <= slop && abs(y - startY) <= slop)
        active = tap && !release
        return tap
    }
}

/** Staged modifiers never become remote key-down events. They apply to one tap in the strip. */
internal class ToolbarGesture {
    var modifiers = 0
        private set

    fun clear() {
        modifiers = 0
    }

    fun hold(key: KeyChord) {
        modifiers = modifiers xor key.modifier
    }

    fun selected(key: KeyChord) = modifiers and key.modifier != 0

    fun tap(key: KeyChord, inRow: Boolean): KeyChord? {
        if (inRow && selected(key)) {
            hold(key)
            return null
        }
        val plain = inRow && key.modifier == 0 && key.mods == 0
        val result = if (plain && modifiers != 0) key.copy(mods = modifiers) else key
        clear()
        return result
    }
}

/** A stale action must not turn into the new editor's action when the finger lifts. */
internal fun ToolButton.editorAction(target: Target?): String? {
    val current = target?.takeUnless { it.secret }?.action ?: return null
    if (current !in receiverActions.values) return null
    return current.takeIf { kind == "smart" || kind == "action" && label == current }
}
