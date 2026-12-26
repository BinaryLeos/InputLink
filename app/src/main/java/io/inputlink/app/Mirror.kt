package io.inputlink.app

// Android InputConnection and EditText both express offsets in UTF-16 code units.
// Keep the direction of the selection, including a backwards drag.
data class Mirror(val text: String, val anchor: Int, val head: Int) {
    override fun toString() = "Mirror(redacted)"

    fun valid(): Boolean = text.boundary(anchor) && text.boundary(head) &&
        text.fitsEdit() && text.wellFormed()

    fun after(patch: Patch): Mirror? {
        if (patch.start > patch.end || !text.boundary(patch.start) || !text.boundary(patch.end) ||
            !patch.text.fitsEdit() || !patch.text.wellFormed()) return null
        val result = if (patch.start == patch.end && patch.text.isEmpty()) text
            else text.replaceRange(patch.start, patch.end, patch.text)
        if (!result.boundary(patch.anchor) || !result.boundary(patch.head)) return null
        if (result !== text && !result.fitsEdit()) return null
        if (patch.composingStart != -1 || patch.composingEnd != -1) {
            if (patch.composingStart >= patch.composingEnd ||
                !result.boundary(patch.composingStart) || !result.boundary(patch.composingEnd)) return null
        }
        return Mirror(result, patch.anchor, patch.head)
    }
}

data class Patch(
    val start: Int, val end: Int, val text: String, val anchor: Int, val head: Int,
    val composingStart: Int = -1, val composingEnd: Int = -1
) {
    override fun toString() = "Patch(redacted)"
}

private fun String.boundary(i: Int) = i in 0..length &&
    (i == 0 || i == length || !this[i].isLowSurrogate() || !this[i - 1].isHighSurrogate())

private fun String.wellFormed(): Boolean {
    var i = 0
    while (i < length) {
        val c = this[i++]
        if (c.isHighSurrogate()) {
            if (i >= length || !this[i++].isLowSurrogate()) return false
        } else if (c.isLowSurrogate()) return false
    }
    return true
}

/** A receiver-side change starts a new epoch. Queued phone edits cannot be
 * accidentally applied even when both endpoints have advanced by one change. */
internal class MirrorState {
    var value: Mirror? = null
        private set
    var epoch = ""
        private set
    var revision = 0L
        private set

    fun reset(next: Mirror? = null, token: String = "", index: Long = 0L) {
        value = next
        epoch = if (next == null) "" else token
        revision = index
    }

    fun accepts(token: String, index: Long) =
        value != null && token.isNotEmpty() && token == epoch && revision == index

    fun advance(next: Mirror) {
        value = next
        revision++
    }
}
