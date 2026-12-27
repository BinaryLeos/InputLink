package io.inputlink.app

import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.inputmethod.InputConnection

/** Explicit shortcuts only. Ordinary text and IME actions stay on their existing paths. */
internal object AndroidShortcuts {
    private val codes = mapOf(
        "Ctrl" to KeyEvent.KEYCODE_CTRL_LEFT, "Shift" to KeyEvent.KEYCODE_SHIFT_LEFT,
        "Alt" to KeyEvent.KEYCODE_ALT_LEFT, "Tab" to KeyEvent.KEYCODE_TAB,
        "Esc" to KeyEvent.KEYCODE_ESCAPE, "Enter" to KeyEvent.KEYCODE_ENTER,
        "Delete" to KeyEvent.KEYCODE_FORWARD_DEL, "Backspace" to KeyEvent.KEYCODE_DEL,
        "Space" to KeyEvent.KEYCODE_SPACE, "Home" to KeyEvent.KEYCODE_MOVE_HOME,
        "End" to KeyEvent.KEYCODE_MOVE_END, "Up" to KeyEvent.KEYCODE_DPAD_UP,
        "Down" to KeyEvent.KEYCODE_DPAD_DOWN, "Left" to KeyEvent.KEYCODE_DPAD_LEFT,
        "Right" to KeyEvent.KEYCODE_DPAD_RIGHT
    )
    private const val plain = "`1234567890-=[]\\;',./"
    private const val shifted = "~!@#\$%^&*()_+{}|:\"<>?"
    private val punctuation = intArrayOf(KeyEvent.KEYCODE_GRAVE, KeyEvent.KEYCODE_1,
        KeyEvent.KEYCODE_2, KeyEvent.KEYCODE_3, KeyEvent.KEYCODE_4, KeyEvent.KEYCODE_5,
        KeyEvent.KEYCODE_6, KeyEvent.KEYCODE_7, KeyEvent.KEYCODE_8, KeyEvent.KEYCODE_9,
        KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_EQUALS,
        KeyEvent.KEYCODE_LEFT_BRACKET, KeyEvent.KEYCODE_RIGHT_BRACKET, KeyEvent.KEYCODE_BACKSLASH,
        KeyEvent.KEYCODE_SEMICOLON, KeyEvent.KEYCODE_APOSTROPHE, KeyEvent.KEYCODE_COMMA,
        KeyEvent.KEYCODE_PERIOD, KeyEvent.KEYCODE_SLASH)

    internal fun map(chord: KeyChord): Pair<Int, Int>? {
        if (!chord.valid("android")) return null
        var mask = chord.mods
        val code = codes[chord.key] ?: run {
            val c = chord.key.singleOrNull() ?: return null
            when (c) {
                in 'A'..'Z' -> KeyEvent.KEYCODE_A + (c - 'A')
                in plain -> punctuation[plain.indexOf(c)]
                in shifted -> {
                    mask = mask or 4
                    punctuation[shifted.indexOf(c)]
                }
                else -> return null
            }
        }
        var meta = 0
        if (mask and 1 != 0) meta = meta or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (mask and 2 != 0) meta = meta or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        if (mask and 4 != 0) meta = meta or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        return code to meta
    }

    // Keep modifiers on the primary event. No remotely held key can survive an IME switch.
    fun send(connection: InputConnection, chord: KeyChord) {
        val (code, meta) = map(chord) ?: return
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0, meta,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_SOFT_KEYBOARD or
                KeyEvent.FLAG_KEEP_TOUCH_MODE, InputDevice.SOURCE_KEYBOARD)
        if (connection.sendKeyEvent(down)) {
            connection.sendKeyEvent(KeyEvent.changeAction(down, KeyEvent.ACTION_UP))
        }
    }
}
