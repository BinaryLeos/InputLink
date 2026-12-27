package io.inputlink.app

// A line break is an explicit IME operation. Never infer one from a text diff or pasted draft.
internal fun Target.usesShiftEnter(platform: String): Boolean =
    shiftEnter && platform == "windows" && kind == "text" && multiline && action == "none" && !preview

internal fun CharSequence?.singleBreak(): Boolean =
    this != null && (length == 1 && (this[0] == '\n' || this[0] == '\r') ||
        length == 2 && this[0] == '\r' && this[1] == '\n')

internal fun Mirror.isLineBreak(patch: Patch): Boolean {
    val start = minOf(anchor, head)
    return patch == Patch(start, maxOf(anchor, head), "\n", start + 1, start + 1)
}

// IMEs can enclose a final word and the return key in one batch. Only act after
// that batch completes, on the same target, text, selection and keyboard focus.
internal class PendingLine(val key: String, private val field: Mirror) {
    fun matches(current: Mirror, ticket: String) = key.isNotEmpty() && key == ticket && field == current
}

internal fun canEndSuggestion(text: CharSequence, document: RemoteMirror?, buffer: RemoteBuffer) =
    (document?.cancel()?.text ?: buffer.committed).contentEquals(text)
