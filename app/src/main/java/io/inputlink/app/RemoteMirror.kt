package io.inputlink.app

/** One phone-side document. A successful patch immediately becomes the next baseline. */
internal class RemoteMirror(initial: Mirror) {
    var current = initial
        private set
    private var composingStart = -1
    private var composingEnd = -1
    private var original: Mirror? = null
    private var coveredSelection = false

    // Sorting for the local IME must not flip the anchor of the next joystick step.
    fun fromEditor(text: String, start: Int, end: Int): Mirror {
        if (current.anchor > current.head && start == current.head && end == current.anchor &&
            text == current.text) return current
        return Mirror(text, start, end)
    }

    // An echo of our optimistic update must not reset an in-progress IME or a newer keystroke.
    fun receive(value: Mirror): Boolean {
        if (value == current) return false
        current = value
        composingStart = -1
        composingEnd = -1
        original = null
        coveredSelection = false
        return true
    }

    fun cancel(): Mirror = original ?: current

    val composing get() = composingStart >= 0

    // Capture before the IME collapses the selection. It may cancel in
    // the same batch, or the preview may be withheld for a multiline range.
    fun beginReplacement(before: Mirror) {
        coveredSelection = before.anchor != before.head && before == current
    }

    // Windows writes real draft text. Only preview a replacement at the known
    // selection, with both neighbours intact. A rich editor cannot restore a
    // selected newline or tab through ordinary typing if the IME cancels.
    fun canPreview(value: Mirror, start: Int, end: Int): Boolean {
        val base = cancel()
        val left = minOf(base.anchor, base.head)
        val right = maxOf(base.anchor, base.head)
        if (start !in left until end || end > value.text.length ||
            !composing && value.text == current.text ||
            base.text.length - right != value.text.length - end ||
            !value.text.regionMatches(0, base.text, 0, left) ||
            !value.text.regionMatches(end, base.text, right, base.text.length - right)) return false
        return (left until right).none { base.text[it].isISOControl() || base.text[it] == PICTURE } &&
            (left until end).none { value.text[it].isISOControl() || value.text[it] == PICTURE }
    }

    // Not every keyboard ends composition on a tap or a long-press selection. If the
    // user has left the temporary word, cancel it and map both handles into the
    // restored document before accepting another keystroke.
    fun movedOutside(value: Mirror): Mirror? {
        val base = original ?: return null
        if (value == current || value.text != current.text ||
            (value.anchor in composingStart..composingEnd && value.head in composingStart..composingEnd)) {
            return null
        }
        val shift = base.text.length - current.text.length
        fun restore(index: Int) = when {
            index <= composingStart -> index
            index >= composingEnd -> index + shift
            else -> minOf(index, composingEnd + shift)
        }
        return base.copy(anchor = restore(value.anchor), head = restore(value.head))
    }

    // If the IME replaces a real selection with pinyin, cancelling the preview restores
    // the selected text, including the direction of the original selection.
    fun cancelledSelection(value: Mirror): Mirror? {
        val prior = original ?: return current.takeIf {
            coveredSelection && value == it.replaceSelection("")
        }
        if (prior.anchor == prior.head || value.anchor != composingStart ||
            value.head != composingStart) return null
        return prior.takeIf { value.text == current.text.removeRange(composingStart, composingEnd) }
    }

    fun publish(
        value: Mirror, start: Int = -1, end: Int = -1,
        send: (Mirror, Patch) -> Boolean
    ): Boolean {
        coveredSelection = false
        if (value == current && start == composingStart && end == composingEnd) return true
        val patch = delta(value, start, end)
        if (current.after(patch) != value || !send(current, patch)) return false
        original = if (start < 0) null else {
            val prior = original ?: current
            val base = value.text.removeRange(start, end)
            val low = minOf(prior.anchor, prior.head)
            val high = maxOf(prior.anchor, prior.head)
            when {
                prior.text == value.text && composingStart < 0 -> prior
                composingStart == start && current.text.removeRange(start, composingEnd) == base -> prior
                low == start && prior.text.removeRange(low, high) == base -> prior
                else -> Mirror(base, start, start)
            }
        }
        current = value
        composingStart = start
        composingEnd = end
        return true
    }

    private fun delta(next: Mirror, start: Int, end: Int): Patch {
        val old = current.text
        val new = next.text
        if (old == new) return Patch(0, 0, "", next.anchor, next.head, start, end)
        // Prefer the active span or selection in repeated text (typing 'a' inside 'aaaa').
        // This keeps the operation at the user's caret, even in a rich text editor.
        var from = if (composingStart >= 0) composingStart else minOf(current.anchor, current.head)
        var to = if (composingEnd >= 0) composingEnd else maxOf(current.anchor, current.head)
        var after = to + new.length - old.length
        if (after < from || !old.regionMatches(0, new, 0, from) ||
            !old.regionMatches(to, new, after, old.length - to)) {
            // Autocorrection, batch edits, undo or a tap followed immediately by input.
            // Do not split a surrogate pair at either boundary of the edit.
            val limit = minOf(old.length, new.length)
            from = 0
            while (from < limit && old[from] == new[from]) from++
            if (from > 0 && old[from - 1].isHighSurrogate()) from--
            to = old.length
            after = new.length
            while (to > from && after > from && old[to - 1] == new[after - 1]) {
                to--
                after--
            }
            if (to < old.length && old[to].isLowSurrogate()) {
                to++
                after++
            }
        }
        return Patch(from, to, new.substring(from, after), next.anchor, next.head, start, end)
    }
}

internal fun Mirror.replaceSelection(value: String, backspace: Boolean = false): Mirror {
    val to = maxOf(anchor, head)
    var from = minOf(anchor, head)
    if (backspace && from == to) {
        from = ReceiverWindow(text, 0, ReceiverSelection(from, to)).previous(from) ?: return this
    }
    val caret = from + value.length
    return Mirror(text.replaceRange(from, to, value), caret, caret)
}
