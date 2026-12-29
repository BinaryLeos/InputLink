package io.inputlink.app

// Some keyboards insert a clipboard item with commitText instead of invoking Paste.
// Never infer a paste from the accumulated editor contents or a composing candidate.
internal fun Target.pasteCandidate(
    platform: String, value: CharSequence, composing: Boolean, explicit: Boolean = false
): Boolean = platform == "windows" && !secret && !composing && value.isNotEmpty() &&
    !value.singleBreak() && (explicit || value.length >= 128 ||
        value.any { it == '\n' || it == '\r' || it == '\t' })

// Windows mirrors use LF offsets. Validate before rewriting even if CRLF would shrink
// an oversized input below the limit. Do not strip invalid characters and paste a prefix.
internal fun String.windowsPasteText(): String? {
    if (isEmpty() || !Mirror(this, 0, 0).valid() || any {
            it == PICTURE || it.isISOControl() && it != '\n' && it != '\r' && it != '\t'
        }) return null
    return if ('\r' in this) replace("\r\n", "\n").replace('\r', '\n') else this
}

/** Only the verified range survives until the IME batch ends. No clipboard text is retained. */
internal class PendingPaste {
    private var ticket = ""
    private var range: Range? = null

    fun clear() {
        ticket = ""
        range = null
    }

    fun confirm(id: String, before: Mirror, inserted: String, actual: CharSequence) {
        clear()
        val start = minOf(before.anchor, before.head)
        val end = maxOf(before.anchor, before.head)
        if (id.isEmpty() || inserted.isEmpty() || inserted.singleBreak() ||
            start < 0 || end > before.text.length ||
            !before.text.replaceRange(start, end, inserted).contentEquals(actual)) return
        ticket = id
        range = Range(start, end, inserted.length, start == before.text.length)
    }

    fun take(id: String, composing: Boolean, anchor: Int, head: Int): Range? {
        val match = range?.takeIf { ticket == id && !composing && it.caret == anchor && anchor == head }
        clear()
        return match
    }

    class Range(private val start: Int, private val end: Int, private val length: Int, private val append: Boolean) {
        val caret get() = start + length

        // The IME can reposition the selection and commit in the same batch. Windows
        // must see that selection before a clipboard operation may replace it.
        fun selectionChange(before: Mirror): Mirror? =
            if (minOf(before.anchor, before.head) == start && maxOf(before.anchor, before.head) == end)
                null else before.copy(anchor = start, head = end)

        fun matches(before: Mirror, patch: Patch) = selectionChange(before) == null &&
            patch.start == start && patch.end == end &&
            patch.text.length == length && patch.anchor == caret && patch.head == caret &&
            patch.composingStart == -1 && patch.composingEnd == -1

        fun segment(edits: List<Edit>): List<Edit> {
            val edit = edits.singleOrNull() ?: return edits
            return if (append && edit.kind == "commit" && edit.text.length == length)
                listOf(edit.copy(kind = "paste")) else edits
        }
    }
}
