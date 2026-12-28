package io.inputlink.app

import android.view.KeyEvent
import org.json.JSONObject

// Never issue a general shortcut ticket for a password field. These two controls
// use the same target and sequence as the preceding character input.
internal val Edit.secretControl get() = kind == "enter" || kind == "escape"

internal fun KeyChord.secretEdit(): Edit? = when {
    mods != 0 -> null
    key == "Enter" -> Edit("enter")
    key == "Esc" -> Edit("escape")
    else -> null
}

internal fun secretKeyEvent(code: Int, bare: Boolean, repeat: Int): Edit? =
    if (!bare || repeat != 0) null else when (code) {
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> Edit("enter")
        KeyEvent.KEYCODE_ESCAPE -> Edit("escape")
        else -> null
    }

internal fun validSecretFrame(message: JSONObject, age: Long): Boolean =
    age in 0..1500 && message.length() == 7 && message.opt("type") == "edit" &&
        message.opt("id") is String && (message.opt("seq") is Int || message.opt("seq") is Long) &&
        (message.opt("kind") == "enter" || message.opt("kind") == "escape") &&
        message.opt("text") == "" && message.opt("count") == 1 && message.opt("select") == false

// Borrow otherwise unavailable slots for this field only. Preserve user-defined
// Enter/Esc positions, the keys expander, paste and the paired controls.
internal fun ToolbarLayout.forSecretField(): ToolbarLayout {
    val result = slots.toMutableList()
    var expanded = row
    for ((name, label) in listOf("Esc" to "取消", "Enter" to "回车")) {
        val key = KeyChord(name)
        if (result.any { it.chord == key }) continue
        val button = ToolButton("shortcut", key, label)
        var index = result.indexOfFirst { it.kind in listOf("image", "attachment", "empty") }
            .takeIf { it >= 0 } ?: result.indexOfFirst {
                it.kind in listOf("action", "smart") ||
                    it.kind == "shortcut" && it.chord?.secretEdit() == null
            }
        // Even a fully customized three-slot bar may contain duplicate actions
        // or have just paste, a keys expander and one dedicated control.
        if (index < 0) {
            val seen = mutableSetOf<Pair<String, KeyChord?>>()
            index = result.indexOfFirst { !seen.add(it.kind to it.chord) }
        }
        if (index >= 0) result[index] = button
        else if (result.any { it.kind == "keys" } && expanded.none { it.chord == key })
            expanded = listOf(button) + expanded
    }
    return copy(slots = result, row = expanded)
}
