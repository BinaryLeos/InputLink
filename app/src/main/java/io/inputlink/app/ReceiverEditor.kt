package io.inputlink.app

import android.annotation.TargetApi
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.TextBoundsInfo

/** Local editing operations. Only ReceiverMirror may expose an eligible field to the peer. */
internal class ReceiverEditor(
    private val connection: () -> InputConnection?,
    private val moved: () -> Unit,
    private val viewport: () -> RectF
) {
    private class Preview(val start: Int, val text: String)
    private var preview: Preview? = null
    val composing get() = preview != null
    private var revision = 0L
    private var lastSelection: ReceiverSelection? = null
    private var preferredColumn: Int? = null
    private var preferredX: Float? = null
    private val main = Handler(Looper.getMainLooper())

    // Editors can normalize a backwards selection into increasing order when
    // reporting it. Keep the fixed endpoint across successive joystick steps.
    private fun selection(start: Int, end: Int): ReceiverSelection {
        val current = ReceiverSelection(start, end)
        return lastSelection?.takeIf { it.low == current.low && it.high == current.high } ?: current
    }

    fun restart(same: Boolean) {
        revision++
        if (!same) preview = null
        lastSelection = null
        preferredColumn = null
        preferredX = null
    }

    fun reset(ic: InputConnection?) {
        if (ic != null && preview != null) runCatching { cancel(ic) }
        restart(false)
    }

    private fun snapshot(ic: InputConnection): ReceiverWindow? {
        if (Build.VERSION.SDK_INT >= 31) {
            val view = ic.getSurroundingText(CONTEXT, CONTEXT, 0)
            if (view != null && view.offset >= 0) {
                val start = view.offset + view.selectionStart
                val end = view.offset + view.selectionEnd
                val window = ReceiverWindow(view.text.toString(), view.offset, selection(start, end))
                if (window.valid) return window
            }
        }
        // Older editors may ignore the size hint. Keep only the region being edited.
        val request = ExtractedTextRequest().apply { hintMaxChars = CONTEXT * 2 }
        val view = ic.getExtractedText(request, 0) ?: return null
        val text = view.text ?: return null
        val caret = ReceiverSelection(view.selectionStart, view.selectionEnd)
        if (caret.low < 0 || caret.high > text.length || view.startOffset < 0) return null
        val start = maxOf(0, caret.low - CONTEXT)
        val end = minOf(text.length, caret.high + CONTEXT)
        return ReceiverWindow(
            text.subSequence(start, end).toString(), view.startOffset + start,
            selection(caret.anchor + view.startOffset, caret.head + view.startOffset)
        ).takeIf { it.valid }
    }

    fun apply(target: Target, edit: Edit) {
        val ic = connection() ?: return
        revision++
        if (edit.kind != "up" && edit.kind != "down") {
            preferredColumn = null
            preferredX = null
        }
        try {
            when (edit.kind) {
                "compose" -> if (target.preview && !target.secret) compose(ic, edit.text)
                "cancel" -> cancel(ic)
                "commit", "paste" -> {
                    if (edit.text.isEmpty()) return
                    if (edit.kind == "commit" && !target.multiline && edit.text == "\n") return
                    if (preview == null || restoreComposition(ic)) ic.commitText(edit.text, 1)
                    preview = null
                }
                "backspace" -> {
                    if (preview != null) cancel(ic) else backspace(ic, edit.count)
                }
                "left", "right", "up", "down" -> {
                    if (preview != null) return
                    move(ic, target, edit)
                }
                "action" -> {
                    if (preview != null || edit.text != target.action) return
                    val action = receiverActions.entries.firstOrNull { it.value == edit.text } ?: return
                    ic.performEditorAction(action.key)
                }
            }
        } catch (_: RuntimeException) {
            // An editor can disappear during an IPC. Never retry against a different field.
            restart(false)
        }
    }

    private fun compose(ic: InputConnection, text: String) {
        if (text.isEmpty() || text.length >= CONTEXT) return cancel(ic)
        val start = preview?.start ?: run {
            val caret = snapshot(ic)?.selection ?: return
            // Replacing a real selection during preview would lose it on cancellation.
            if (!caret.collapsed) return
            caret.head
        }
        if (preview != null && !restoreComposition(ic)) return
        if (ic.setComposingText(text, 1)) preview = Preview(start, text)
    }

    // Some editors discard composing spans. Re-mark only our exact last preview at
    // the same caret. Never delete an arbitrary selection to clean up a lost span.
    private fun restoreComposition(ic: InputConnection): Boolean {
        val old = preview ?: return false
        val current = snapshot(ic) ?: return false
        if (!current.endsWithPreview(old.start, old.text)) {
            return current.selection == ReceiverSelection(old.start, old.start)
        }
        return ic.setComposingRegion(old.start, current.selection.head)
    }

    private fun cancel(ic: InputConnection) {
        val old = preview ?: return
        preview = null
        val current = snapshot(ic) ?: return
        if (current.endsWithPreview(old.start, old.text) &&
            ic.setComposingRegion(old.start, current.selection.head)) {
            ic.commitText("", 1)
        }
    }

    private fun backspace(ic: InputConnection, count: Int) {
        if (count !in 1..256) return
        val window = snapshot(ic) ?: return
        if (!window.selection.collapsed) {
            // deleteSurroundingText would delete text OUTSIDE the selection.
            ic.commitText("", 1)
        } else {
            val length = window.deleteLength(count) ?: return
            ic.deleteSurroundingText(length, 0)
        }
        lastSelection = null
    }

    private fun move(ic: InputConnection, target: Target, edit: Edit) {
        val vertical = edit.kind == "up" || edit.kind == "down"
        if (vertical && !target.multiline) return
        val window = snapshot(ic) ?: return
        if (window.selection != lastSelection) {
            preferredColumn = null
            preferredX = null
        }
        if (!vertical) {
            val next = window.horizontal(edit.kind == "right", edit.select) ?: return
            setSelection(ic, window.selection, next)
        } else if (Build.VERSION.SDK_INT >= 34) {
            moveVisualLine(ic, window.selection, edit)
        } else {
            moveLogicalLine(ic, window, edit)
        }
    }

    private fun setSelection(ic: InputConnection, before: ReceiverSelection, next: ReceiverSelection) {
        if (before == next || connection() !== ic || !ic.setSelection(next.anchor, next.head)) return
        val actual = snapshot(ic)?.selection ?: return
        // setSelection's boolean only confirms dispatch. Clear the phone's buffer
        // after the editor itself confirms that the selection really changed.
        if (actual != before && actual.low == next.low && actual.high == next.high && connection() === ic) {
            lastSelection = next
            moved()
        }
    }

    private fun moveLogicalLine(ic: InputConnection, window: ReceiverWindow, edit: Edit) {
        val (next, column) = window.vertical(edit.kind == "down", edit.select, preferredColumn) ?: return
        preferredColumn = column
        setSelection(ic, window.selection, next)
    }

    @TargetApi(34)
    private fun moveVisualLine(ic: InputConnection, caret: ReceiverSelection, edit: Edit) {
        // An editor can decline the request or ignore it. Late replies, including
        // those arriving after another key, must never move the next editor.
        val request = revision
        fun finish(layout: TextBoundsInfo?) {
            if (request != revision || connection() !== ic) return
            revision++
            runCatching {
                val current = snapshot(ic) ?: return
                if (current.selection != caret) return
                val destination = layout?.let { visualDestination(it, caret.head, edit.kind == "down") }
                if (destination != null) {
                    setSelection(ic, caret, caret.move(destination, edit.select))
                } else {
                    moveLogicalLine(ic, current, edit)
                }
            }
        }
        val timeout = Runnable { finish(null) }
        main.postDelayed(timeout, 160)
        ic.requestTextBoundsInfo(viewport(), { main.post(it) }) { result ->
            main.removeCallbacks(timeout)
            finish(result.textBoundsInfo)
        }
    }

    @TargetApi(34)
    private fun visualDestination(layout: TextBoundsInfo, at: Int, down: Boolean): Int? {
        val start = layout.startIndex
        val end = layout.endIndex
        if (end <= start || at !in start..end) return null
        val index = minOf(at, end - 1)
        val lines = layout.lineSegmentFinder
        val other = if (down) lines.nextEndBoundary(index) else lines.previousStartBoundary(index + 1) - 1
        if (other !in start until end) return null
        val rect = RectF()
        layout.getCharacterBounds(index, rect)
        val rtl = layout.getCharacterBidiLevel(index) % 2 != 0
        val x = preferredX ?: if ((at == end) xor rtl) rect.right else rect.left
        layout.getCharacterBounds(other, rect)
        val to = layout.getOffsetForPosition(x, rect.centerY())
        if (to !in start..end) return null
        preferredX = x
        return to
    }

    private companion object {
        const val CONTEXT = 2048
    }
}
