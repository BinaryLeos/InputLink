package io.inputlink.app

data class Peer(val id: String, val name: String, val host: String, val port: Int)

data class Target(
    val id: String,
    val kind: String = "text",
    val action: String = "none",
    val multiline: Boolean = false,
    val preview: Boolean = true,
    val fileKey: String = "",
    val contentTypes: List<String>? = emptyList(),
    val relay: Boolean = false,
    val desktopFiles: String = "",
    val resumePreview: String = "",
    val shiftEnter: Boolean = false,
    val secretKeys: Boolean = false,
) {
    val secret: Boolean get() = kind == "password" || kind == "pin"
    val acceptsSecretKeys: Boolean get() = secret && secretKeys
}

data class Edit(
    val kind: String,
    val text: String = "",
    val count: Int = 1,
    val select: Boolean = false,
) {
    override fun toString() = "Edit($kind)"
}

enum class FileResult(val wire: String) {
    INSERTED("ok"), STORED("stored"), REFUSED("unsupported"), FAILED("failed")
}

interface ReceiverPort {
    val imeWindowClass: String?
    val imeWindowVisible: Boolean
    fun insertFile(file: java.io.File, name: String, mime: String, allowRelay: Boolean): FileResult
    fun readMirror(): Mirror?
    fun applyPatch(before: Mirror, patch: Patch)
    fun applyEdit(edit: Edit)
    fun applyShortcut(key: String, mods: Int)
    fun refreshBar()
    fun connectionReset()
}

internal fun Target.permits(edit: Edit): Boolean {
    if (edit.count != 1 && edit.kind != "backspace") return false
    return when (edit.kind) {
        "compose" -> preview && !secret && edit.text.isNotEmpty() && edit.text.fitsEdit()
        "commit", "paste" -> edit.text.isNotEmpty() && edit.text.fitsEdit()
        "backspace" -> edit.count in 1..256
        "enter", "escape" -> acceptsSecretKeys && edit.text.isEmpty() && !edit.select
        "left", "right", "cancel" -> true
        "up", "down" -> multiline
        "action" -> edit.text == action && action in receiverActions.values
        else -> false
    }
}
