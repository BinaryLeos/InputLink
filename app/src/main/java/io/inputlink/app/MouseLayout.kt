package io.inputlink.app

internal enum class MouseLayout(val code: String) {
    SINGLE("single"),
    SINGLE_SWAPPED("singleSwapped"),
    BUTTONS_LEFT("buttonsLeft"),
    BUTTONS_RIGHT("buttonsRight");

    val single get() = this == SINGLE || this == SINGLE_SWAPPED

    fun buttonsOnLeft(singleLeft: Boolean) = if (single) singleLeft else this == BUTTONS_LEFT

    companion object {
        fun read(load: () -> String?): MouseLayout {
            val code = try { load() } catch (_: ClassCastException) { null }
            return entries.firstOrNull { it.code == code } ?: SINGLE
        }
    }
}
