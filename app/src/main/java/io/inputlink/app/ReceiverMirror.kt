package io.inputlink.app

import android.os.Handler
import android.os.Looper
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection

private const val MIRROR_LIMIT = 256 * 1024

// Text updates delivered to the IME can describe just a changed section. Only a
// fresh, full extraction may be shared. Check the tail too, since some editors
// truncate an extraction at a size limit even when the start offset is zero.
internal fun completeMirror(
    text: CharSequence?, offset: Int, partialStart: Int, anchor: Int, head: Int,
    tail: (Int) -> CharSequence?
): Mirror? {
    if (offset != 0 || partialStart != -1 || text == null || text.length > MIRROR_LIMIT) return null
    val mirror = Mirror(text.toString(), anchor, head)
    if (!mirror.valid()) return null
    val start = maxOf(anchor, head)
    val count = text.length - start
    val suffix = tail(count + 1) ?: return null
    if (suffix.length != count || !mirror.text.regionMatches(start, suffix.toString(), 0, count)) return null
    return mirror
}

/** Only undo text that this session can prove it inserted into the same field. */
internal class ReceiverComposition(val shown: Mirror, val undo: Patch?) {
    companion object {
        fun track(
            previous: ReceiverComposition?, before: Mirror, patch: Patch, after: Mirror
        ): ReceiverComposition? {
            val start = patch.composingStart
            val end = patch.composingEnd
            if (start < 0) return null
            val prior = previous?.takeIf { it.shown == before }
            val base = prior?.undo?.let { before.after(it) } ?: before
            val left = minOf(base.anchor, base.head)
            val right = maxOf(base.anchor, base.head)
            val undo = when {
                // Includes repeated changes to the same word and replacement of a selection.
                start == left && base.text.length - right == after.text.length - end &&
                    base.text.regionMatches(0, after.text, 0, left) &&
                    base.text.regionMatches(right, after.text, end, base.text.length - right) ->
                    Patch(start, end, base.text.substring(left, right), base.anchor, base.head)
                // Some IMEs confirm a prefix and start composing the next word in one edit.
                start >= patch.start && end <= patch.start + patch.text.length &&
                    (patch.start == patch.end || prior?.undo != null) ->
                    Patch(start, end, "", start, start)
                else -> null // An IME may mark existing text for correction without inserting it.
            }
            return ReceiverComposition(after, undo)
        }
    }
}

// Do not implement a cursor-only change as commitText(""): that would erase
// an existing selection. Finishing the span matters even if the text is unchanged.
internal fun InputConnection.writePatch(before: Mirror, patch: Patch, after: Mirror): Boolean {
    if (!finishComposingText()) return false
    if (after.text != before.text) {
        if (!setSelection(patch.start, patch.end) || !commitText(patch.text, 1)) return false
    }
    if (patch.composingStart >= 0 && !setComposingRegion(patch.composingStart, patch.composingEnd)) return false
    return setSelection(after.anchor, after.head)
}

// The editor can change the text without moving its caret. Re-read inside the
// batch even when Link has already checked the peer's revision.
internal inline fun InputConnection.checkedBatch(
    before: Mirror, read: () -> Mirror?, edit: () -> Unit
) {
    if (!beginBatchEdit()) return
    try {
        if (read() == before) edit()
    } finally {
        endBatchEdit()
    }
}

/** Owned by one ReceiverIme. All reads, edits and lifecycle callbacks run on the IME thread. */
internal class ReceiverMirror(
    private val active: () -> InputConnection?,
    private val changed: () -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private var token = 0
    private var monitoring: InputConnection? = null
    private var observed: Mirror? = null
    private var preview: ReceiverComposition? = null
    private var scheduled = false
    val composing get() = preview != null

    private val check = Runnable {
        scheduled = false
        if (active() != null) {
            val old = observed
            if (read() != old) changed()
        }
    }

    fun signal(updateToken: Int? = null) {
        if (updateToken != null && updateToken != token) return
        if (scheduled || active() == null) return
        main.removeCallbacks(check)
        scheduled = true
        main.postDelayed(check, 24)
    }

    fun reset(current: InputConnection?) {
        main.removeCallbacks(check)
        scheduled = false
        val old = preview
        val undo = old?.undo
        val owned = current != null && current === monitoring
        preview = null
        observed = null
        monitoring = null
        token++
        if (current == null || !owned || undo == null) return
        runCatching {
            current.checkedBatch(old.shown, { extract(current, false) }) {
                val restored = old.shown.after(undo) ?: return
                current.writePatch(old.shown, undo, restored)
            }
        }
    }

    private fun extract(ic: InputConnection, monitor: Boolean): Mirror? {
        val request = ExtractedTextRequest().apply {
            token = this@ReceiverMirror.token
            hintMaxChars = MIRROR_LIMIT + 1
        }
        val flags = if (monitor) InputConnection.GET_EXTRACTED_TEXT_MONITOR else 0
        val text = ic.getExtractedText(request, flags) ?: return null
        return completeMirror(
            text.text, text.startOffset, text.partialStartOffset, text.selectionStart, text.selectionEnd
        ) { ic.getTextAfterCursor(it, 0) }
    }

    fun read(): Mirror? {
        val ic = active() ?: return null
        val monitor = monitoring !== ic
        if (monitor) {
            monitoring = ic
            token++
        }
        val next = runCatching { extract(ic, monitor) }.getOrNull()
        if (active() !== ic) return null
        if (preview?.shown != next) preview = null
        observed = next
        // A programmatic text change need not move the selection. Keep a slow
        // fallback for editors that don't implement extracted-text monitoring.
        main.removeCallbacks(check)
        scheduled = false
        main.postDelayed(check, if (next == null) 3000 else 1200)
        return next
    }

    fun apply(before: Mirror, patch: Patch) {
        val ic = active() ?: return
        val after = before.after(patch) ?: return
        runCatching {
            ic.checkedBatch(before, { extract(ic, false) }) {
                if (active() !== ic) return
                val pending = ReceiverComposition.track(preview, before, patch, after)
                preview = null
                if (ic.writePatch(before, patch, after)) preview = pending
            }
        }
    }
}
