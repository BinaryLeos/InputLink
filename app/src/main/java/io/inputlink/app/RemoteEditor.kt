package io.inputlink.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.TextAttribute
import android.view.textclassifier.TextClassifier
import android.widget.EditText
import android.widget.Toast

/** A new editor owns each remote focus. An old InputConnection can only edit its detached view. */
internal class RemoteEditor(
    context: Context,
    private var target: Target,
    private val send: (Edit) -> Unit,
    initial: Mirror?,
    private val requestPaste: () -> Unit,
    private val showPicture: (Int, Bitmap) -> Unit,
    private val rejected: () -> Unit
) : EditText(context) {
    private val keyboard = context.getSystemService(InputMethodManager::class.java)
    private val buffer = RemoteBuffer()
    private val pendingPaste = PendingPaste()
    private val column = RemoteColumn()
    private var document = initial?.let(::RemoteMirror)
    private var liveEpoch = Link.liveCompositionEpoch
    private var nextPreviewAt = 0L
    private var batchPreviewPending = false
    private val batchPreview = Runnable {
        batchPreviewPending = false
        val state = document ?: return@Runnable
        if (!closed && !applying && batches > 0 && editingWord() && liveEpoch != null &&
            liveEpoch == Link.liveCompositionEpoch) flushDocument(state, text ?: return@Runnable, null)
    }
    private var mixed = Link.mixed.takeIf { initial != null }
    private val pictureGuard = PictureGuard()
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var pressedPicture: Pair<Int, Bitmap>? = null
    private var pressX = 0f
    private var pressY = 0f
    private var replacedPictures: Mirror? = null
    private var composingOverPictures = false
    val mirrored get() = document != null
    private var applying = false
    private var configured = false
    private var fontSp = Options.fontSize
    private var spacing = Options.lineSpacing
    private var closed = false
    private var batches = 0
    private val publish = Runnable { flush() }

    init {
        isSaveEnabled = false
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        if (Build.VERSION.SDK_INT >= 30) {
            importantForContentCapture = IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        }
        setTextClassifier(TextClassifier.NO_OP)
        isLongClickable = mirrored
        background = null
        gravity = Gravity.TOP or Gravity.START
        setPadding(0, 0, 0, 0)
        setTextColor(0xff15283f.toInt())
        setHintTextColor(0xff8393a8.toInt())
        textSize = fontSp.toFloat()
        updateLineSpacing(initial?.text.orEmpty())
        hint = if (target.secret) "输入密码" else "在这里输入文字"
        configure(target)
        if (target.secret) {
            // The default transformation may briefly reveal the newest character.
            transformationMethod = object : PasswordTransformationMethod() {
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            }
        }
        typeface = Typeface.DEFAULT
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {
                // A second edit, even a same-length replacement, invalidates the confirmed range.
                pendingPaste.clear()
                if (applying || closed || mixed == null || count == 0 || s == null) return
                val current = document?.current ?: return
                val lo = minOf(selectionStart, selectionEnd)
                val hi = maxOf(selectionStart, selectionEnd)
                // Some IMEs batch changing the selection and replacing it in one callback.
                // Capture the actual selection before the Editable collapses it.
                if (lo == start && hi == start + count && !pictureGuard.selected(lo, hi) &&
                    s.indexOf(PICTURE, start) in lo until hi && current.text.contentEquals(s)) {
                    replacedPictures = current.copy(anchor = selectionStart, head = selectionEnd)
                }
            }
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = schedule()
        })
        if (initial != null) display(initial)
    }

    fun configure(next: Target) {
        if (fontSp != Options.fontSize) {
            column.reset()
            fontSp = Options.fontSize
            textSize = fontSp.toFloat()
        }
        if (spacing != Options.lineSpacing) {
            spacing = Options.lineSpacing
            updateLineSpacing(document?.current?.text.orEmpty())
        }
        if (configured && next == target) return
        pendingPaste.clear()
        configured = true
        val restart = target.action != next.action || target.multiline != next.multiline ||
            target.kind != next.kind || target.secretKeys != next.secretKeys
        target = next
        // Advertise the appropriate keyboard layout without applying local input filters
        // that would rewrite pasted URLs, line breaks or punctuation.
        setRawInputType(when (next.kind) {
            "password" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            "pin" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            "number" -> InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or
                InputType.TYPE_NUMBER_FLAG_SIGNED
            "phone" -> InputType.TYPE_CLASS_PHONE
            "email" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
            "url" -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            else -> InputType.TYPE_CLASS_TEXT or
                (if (next.multiline) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0)
        })
        imeOptions = next.imeAction() or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or
            EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        if (restart) keyboard?.restartInput(this)
        if (restart && isAttachedToWindow) schedule()
    }

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        if (mirrored) {
            if (!applying) pictureGuard.selectionChanged(minOf(selStart, selEnd), maxOf(selStart, selEnd))
            schedule()
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) pendingPaste.clear()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw) column.reset()
    }

    override fun onTextContextMenuItem(id: Int): Boolean {
        if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
            if (!closed) requestPaste()
            return true
        }
        return super.onTextContextMenuItem(id)
    }

    // Retain native scrolling, long-press selection and handles. Only cancel
    // the usual caret placement if a tap finishes on the very same picture.
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressX = event.x
                pressY = event.y
                pressedPicture = if (!closed && mixed != null) pictureAt(pressX, pressY) else null
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (kotlin.math.abs(event.x - pressX) > slop || kotlin.math.abs(event.y - pressY) > slop ||
                    event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()) pressedPicture = null
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    val hit = pressedPicture
                    pressedPicture = null
                    if (!closed && hit != null && pictureAt(event.x, event.y) == hit) {
                        val cancel = MotionEvent.obtain(event)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        try { super.onTouchEvent(cancel) } finally { cancel.recycle() }
                        showPicture(hit.first, hit.second)
                        return true
                    }
                }
            }
            else -> pressedPicture = null
        }
        return super.onTouchEvent(event)
    }

    private fun updateLineSpacing(body: String) {
        val multiplier = remoteLineSpacing(mixed, body, spacing)
        if (lineSpacingMultiplier == multiplier && lineSpacingExtra == 0f) return
        column.reset()
        setLineSpacing(0f, multiplier)
    }

    /** A divergent remote update invalidates an unfinished local batch. */
    fun receive(value: Mirror): Boolean {
        pendingPaste.clear()
        val state = document ?: return false
        if (liveEpoch != Link.liveCompositionEpoch) {
            // A correction may restore exactly the last visible text. Invalidate
            // the old InputConnection and any queued hypothesis even then.
            if (state.composing || editingWord() || batches > 0) return false
            liveEpoch = Link.liveCompositionEpoch
        }
        val previous = mixed
        mixed = Link.mixed
        if (value == state.current) {
            if ((previous == null) != (mixed == null)) updateLineSpacing(value.text)
            if (previous?.epoch != mixed?.epoch) pictureGuard.reset()
            // The pixels can arrive after the text, without changing its revision.
            if ((previous != null || mixed != null) && value.text.contentEquals(text))
                text?.showPictures(mixed, refreshOnly = previous == mixed)
            return true
        }
        if (batches > 0) return false
        if (state.receive(value)) {
            column.reset()
            updateLineSpacing(value.text)
            display(value)
        }
        return true
    }

    private fun display(value: Mirror) {
        removeCallbacks(publish)
        cancelBatchPreview()
        pictureGuard.reset()
        replacedPictures = null
        composingOverPictures = false
        val newText = !value.text.contentEquals(text)
        val composing = editingWord()
        applying = true
        try {
            if (composing) BaseInputConnection.removeComposingSpans(text)
            if (newText) setText(value.text)
            if (mixed != null || !newText) text?.showPictures(mixed)
            // LatinIME treats a negative selection length as an empty deletion.
            // Give it an ordered span while retaining the active end on the wire.
            setSelection(minOf(value.anchor, value.head), maxOf(value.anchor, value.head))
            if (isAttachedToWindow) bringPointIntoView(value.head)
        } finally {
            applying = false
        }
        if ((composing || newText) && isFocused) keyboard?.restartInput(this)
    }

    private fun schedule() {
        // TextWatcher runs before the composing spans have necessarily settled.
        if (closed || applying) return
        if (batches > 0) {
            // Some IMEs keep a batch open across pauses in dictation. Only
            // inspect a stable composing span, never publish unrelated edits.
            if (liveEpoch != null && !batchPreviewPending) {
                batchPreviewPending = true
                postDelayed(batchPreview, 150L)
            }
            return
        }
        cancelBatchPreview()
        removeCallbacks(publish)
        // The deadline belongs to the previous update. Continuous changes
        // cannot push it back until the microphone is switched off.
        val delay = if (liveEpoch != null && editingWord()) nextPreviewAt - SystemClock.uptimeMillis() else 0L
        if (delay > 0L) postDelayed(publish, delay) else post(publish)
    }

    private fun cancelBatchPreview() {
        if (batchPreviewPending) removeCallbacks(batchPreview)
        batchPreviewPending = false
    }

    private fun editingWord() = BaseInputConnection.getComposingSpanStart(text) >= 0

    fun shortcutReady(): Boolean {
        if (closed || applying || batches > 0) return false
        if (editingWord()) {
            // Some keyboards mark an existing word for correction just by placing
            // the caret. End only that span. Never commit a pending candidate.
            if (!canEndSuggestion(text ?: return false, document, buffer)) return false
            BaseInputConnection.removeComposingSpans(text)
            keyboard?.restartInput(this)
        }
        flush()
        return !closed && !editingWord()
    }

    private fun emit(edits: List<Edit>) {
        for (edit in edits) if (!closed) send(edit)
    }

    private fun flushDocument(state: RemoteMirror, field: Editable, paste: PendingPaste.Range?) {
        if (selectionStart < 0 || selectionEnd < 0) return
        val from = BaseInputConnection.getComposingSpanStart(field)
        val to = BaseInputConnection.getComposingSpanEnd(field)
        val composing = from in 0 until to
        val local = state.fromEditor(field.toString(), selectionStart, selectionEnd)
        if (composing && !target.preview) {
            if (replacedPictures != null) composingOverPictures = true
            if (liveEpoch == null || liveEpoch != Link.liveCompositionEpoch ||
                !state.canPreview(local, from, to)) return
            if (batches > 0 && (local.anchor != to || local.head != to)) return
        }
        val selection = replacedPictures
        replacedPictures = null
        val cancelledWord = composingOverPictures
        composingOverPictures = false
        if (selection != null && state.current.text == selection.text) {
            if (cancelledWord && local.text == selection.replaceSelection("").text) {
                // Cancelling pinyin must not erase the objects it temporarily covered.
                display(state.current)
                return
            }
            if (local.text != selection.text && !publishMovement(state, selection)) return
        }
        val moved = paste?.selectionChange(state.current)
        if (moved != null && moved.text != local.text && local.valid() && !publishMovement(state, moved)) return
        val prior = state.current
        if (local != prior || composing) column.reset()
        if (!composing && !target.multiline && local.text.getOrNull(local.head - 1) == '\n' &&
            prior.replaceSelection("\n") == local) {
            display(prior)
            return
        }
        // An IME that explicitly finished the word may also move the caret in the
        // same batch. Its confirmed text remains in the document.
        val restored = if (composing) state.movedOutside(local) else state.cancelledSelection(local)
        if (restored != null) display(restored)
        val preview = restored == null && composing
        val accepted = state.publish(restored ?: local,
            if (preview) from else -1, if (preview) to else -1
        ) { before, patch ->
            if (mixed != null && patch.start < patch.end &&
                before.text.indexOf(PICTURE, patch.start) in patch.start until patch.end &&
                selection == null) false
            else Link.patch(target.id, before, patch,
                paste = restored == null && paste?.matches(before, patch) == true)
        }
        if (accepted) {
            nextPreviewAt = if (preview && liveEpoch != null) SystemClock.uptimeMillis() + 100L else 0L
            mixed = Link.mixed
            // Only an accepted replacement of an explicit picture selection can remove an
            // inline picture locally. Ignore transient IME text and ordinary keystrokes.
            if (selection != null) updateLineSpacing(state.current.text)
        }
        if (!accepted && !closed) {
            if (!local.text.fitsEdit()) {
                Toast.makeText(context, "内容过长，请分段输入", Toast.LENGTH_SHORT).show()
            }
            // Never replay an edit against a different selection or another field.
            rejected()
        }
    }

    private fun flush() {
        removeCallbacks(publish)
        if (closed || applying || batches > 0) return
        val ticket = if (Link.keyPlatform == "windows" && !target.secret && target == Link.remote) target.id else ""
        val paste = pendingPaste.take(ticket, editingWord(), selectionStart, selectionEnd)
        val field = text ?: return
        document?.let { return flushDocument(it, field, paste) }
        // A few IMEs use commitText("\n") for Enter even in a single-line field.
        // The receiver ignores it. Do not leave a phantom newline for Backspace.
        if (!target.multiline && !editingWord() && field.length == buffer.committed.length + 1 &&
            field.last() == '\n' && field.startsWith(buffer.committed)) {
            emit(buffer.cancel())
            restore()
            return
        }
        val edits = buffer.update(
            field.toString(), BaseInputConnection.getComposingSpanStart(field),
            BaseInputConnection.getComposingSpanEnd(field), target.preview && !target.secret
        )
        if (edits == null) {
            emit(buffer.cancel())
            restore()
            Toast.makeText(context, "内容过长，请分段输入", Toast.LENGTH_SHORT).show()
        } else emit(paste?.segment(edits) ?: edits)
    }

    private fun restore() {
        if (closed) return
        setText(buffer.committed)
        setSelection(length())
        removeCallbacks(publish)
        keyboard?.restartInput(this)
    }

    private fun prepareRemoteTool(): Boolean {
        // A batch may have simultaneously committed a prefix and started the next
        // word. Keep its committed portion before cancelling any outstanding preview.
        flush()
        val state = document ?: return false
        val composing = editingWord()
        if (composing) display(state.cancel())
        return composing
    }

    private fun windowsPaste(value: String): String? {
        val plain = value.windowsPasteText()
        if (plain == null) {
            val message = if (!value.fitsEdit()) "内容过长，请分段粘贴" else "文字包含无法粘贴的字符"
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
        return plain
    }

    private fun confirmPaste(value: String, write: () -> Boolean): Boolean {
        val base = document?.current?.text ?: buffer.committed
        val before = if (base.contentEquals(text)) Mirror(base, selectionStart, selectionEnd) else null
        if (!write()) return false
        if (before != null && !closed && !editingWord() && target == Link.remote)
            pendingPaste.confirm(target.id, before, value, text ?: return false)
        return true
    }

    fun paste(value: String) {
        if (closed || batches > 0) return
        val plain = if (Link.keyPlatform == "windows" && !target.secret) {
            windowsPaste(value) ?: return
        } else value
        if (mirrored) {
            val cancelled = prepareRemoteTool()
            if (closed) return
            val state = document ?: return
            // A marked paste must replace the restored selection and Windows
            // must have left composition before it can accept the clipboard.
            if (cancelled && liveEpoch != null && !publishMovement(state, state.cancel())) return
            prepareReplacement()
            if (target.pasteCandidate(Link.keyPlatform, plain, editingWord(), explicit = true)) {
                confirmPaste(plain) { replaceHere(plain); true }
            } else replaceHere(plain)
            flush()
            return
        }
        flush()
        if (closed) return
        emit(buffer.paste(plain))
        restore()
    }

    fun move(direction: String, select: Boolean) {
        if (closed || batches > 0) return
        pictureGuard.reset()
        val vertical = direction == "up" || direction == "down"
        if (!vertical) column.reset()
        val state = document
        if (state != null) {
            val cancelled = prepareRemoteTool()
            if (closed) return
            // Publish the original anchor directly. Reading back the sorted local
            // selection here would reverse a backwards selection on cancellation.
            if (cancelled && !publishMovement(state, state.cancel())) return
            if (vertical) {
                val lines = layout ?: return
                if (!state.current.text.contentEquals(lines.text)) return
                val next = column.step(state.current, EditorRows(lines), direction == "down", select)
                    ?: return
                if (publishMovement(state, next)) display(next)
                return
            }
        } else if (editingWord()) {
            emit(buffer.cancel())
            restore()
        } else flush()
        if (!closed) send(Edit(direction, select = select))
    }

    private fun publishMovement(state: RemoteMirror, next: Mirror): Boolean {
        val accepted = state.publish(next) { before, patch -> Link.patch(target.id, before, patch) }
        if (!accepted && !closed) rejected()
        return accepted && !closed
    }

    private fun enter(lineKey: String = Link.keyTicket) {
        // Raw Enter (including Shift+Enter) is never permission to submit a message.
        if (closed || !target.multiline) return
        if (!target.usesShiftEnter(Link.keyPlatform)) {
            if (!editingWord()) {
                prepareReplacement()
                if (mirrored) replaceHere("\n") else text?.append('\n')
            }
            return
        }
        if (!Link.lineReady(target, lineKey) || !shortcutReady()) return
        // An automatically highlighted picture is not permission to replace it.
        if (autoSelected()) {
            setSelection(maxOf(selectionStart, selectionEnd))
            flush()
        }
        if (closed || !Link.lineReady(target, lineKey)) return
        val state = document
        val field = text ?: return
        if (state == null) {
            if (buffer.committed.contentEquals(field) &&
                Link.send(target.id, Edit("commit", "\n"), lineKey)) {
                field.append('\n')
                buffer.update(field.toString())
                setSelection(field.length)
            }
            return
        }
        val before = state.current
        if (before != state.fromEditor(field.toString(), selectionStart, selectionEnd)) return
        val next = before.replaceSelection("\n")
        // Selecting an existing LF and replacing it by LF only moves the caret.
        if (!state.publish(next) { original, patch ->
                Link.patch(target.id, original, patch, lineKey.takeIf { before.text != next.text })
            }) {
            if (!closed) rejected()
            return
        }
        column.reset()
        pictureGuard.reset()
        mixed = Link.mixed
        replaceHere("\n")
        updateLineSpacing(next.text)
    }

    private fun replaceHere(value: String, backspace: Boolean = false) {
        val field = text ?: return
        val here = Mirror(field.toString(), selectionStart, selectionEnd)
        if (!here.valid()) return
        val next = here.replaceSelection(value, backspace)
        if (next == here) return
        field.replace(next.head - value.length, maxOf(here.anchor, here.head), value)
        setSelection(next.head)
    }

    private fun autoSelected() = mixed != null &&
        pictureGuard.selected(minOf(selectionStart, selectionEnd), maxOf(selectionStart, selectionEnd))

    private fun prepareReplacement() {
        if (mixed == null) return
        val lo = minOf(selectionStart, selectionEnd)
        val hi = maxOf(selectionStart, selectionEnd)
        if (lo < 0 || lo == hi) return
        // Typing after a single Backspace keeps the automatically highlighted image.
        if (autoSelected()) return setSelection(hi)
        // BaseInputConnection collapses the selection BEFORE Editable.replace().
        // A TextWatcher alone cannot recognize an intentional cross-picture edit.
        val current = document?.current ?: return
        if (current.text.contentEquals(text) && current.text.indexOf(PICTURE, lo) in lo until hi)
            replacedPictures = current.copy(anchor = selectionStart, head = selectionEnd)
    }

    private fun eraseAtEnd(key: KeyEvent? = null): Boolean {
        if (mirrored && !editingWord()) {
            if (mixed != null) {
                val here = Mirror(text.toString(), selectionStart, selectionEnd)
                if (!here.valid()) return true
                val physical = key != null && key.deviceId >= 0 && key.flags and KeyEvent.FLAG_SOFT_KEYBOARD == 0
                when (pictureGuard.backspace(here, SystemClock.uptimeMillis(),
                    (key?.repeatCount ?: 0) > 0, physical)) {
                    Backspace.HOLD -> return true
                    Backspace.SELECT -> {
                        setSelection(here.head - 1, here.head)
                        flush()
                        return true
                    }
                    Backspace.ERASE -> Unit
                }
            }
            replaceHere("", true)
            return true
        }
        val field = text ?: return false
        val end = field.length
        if (editingWord() || selectionStart != end || selectionEnd != end) return false
        if (end == 0) {
            flush()
            if (!closed && buffer.committed.isEmpty()) send(Edit("backspace"))
            return true
        }
        // Some keyboards request a single UTF-16 code unit even after a complex emoji.
        // Delete the same complete grapheme the receiver would erase.
        val from = ReceiverWindow(field.toString(), 0, ReceiverSelection(end, end))
            .previous(end) ?: return false
        field.delete(from, end)
        return true
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (closed) return true
        if (target.acceptsSecretKeys && isControlKey(keyCode)) {
            secretKeyEvent(keyCode, event.hasNoModifiers(), event.repeatCount)?.let(::sendControl)
            return true
        }
        when (keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> enter()
            KeyEvent.KEYCODE_DEL -> if (!event.hasNoModifiers() || !eraseAtEnd(event)) {
                return super.onKeyDown(keyCode, event)
            }
            else -> {
                if (event.isPrintingKey) prepareReplacement()
                return super.onKeyDown(keyCode, event)
            }
        }
        return true
    }

    private fun isControlKey(code: Int) = code == KeyEvent.KEYCODE_ENTER ||
        code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_ESCAPE

    private fun sendControl(edit: Edit) {
        if (closed || batches != 0 || editingWord() || !hasWindowFocus() || !isFocused) return
        flush()
        if (!closed && target.permits(edit) && (!edit.secretControl || Link.remote == target)) send(edit)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        closed || keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
            target.acceptsSecretKeys && keyCode == KeyEvent.KEYCODE_ESCAPE ||
            super.onKeyUp(keyCode, event)

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (closed) return null
        val base = super.onCreateInputConnection(outAttrs) ?: return null
        // TextView can otherwise infer "next" from neighbouring views or disable an
        // explicitly supported action for a multiline editor.
        outAttrs.imeOptions = imeOptions
        return object : InputConnectionWrapper(base, false) {
            private var depth = 0
            private var pendingAction: Edit? = null
            private var pendingLine: PendingLine? = null
            private var ended = false
            private var fold: FoldedPictures? = null

            private fun here() = Mirror(text.toString(), selectionStart, selectionEnd)

            private fun control(edit: Edit) {
                if (closed || ended || editingWord() || !target.permits(edit)) return
                // Coalesce the control with the IME's last commit, never store password text.
                if (depth > 0) pendingAction = edit else sendControl(edit)
            }

            private fun requestLine() {
                if (target.acceptsSecretKeys) return control(Edit("enter"))
                if (depth == 0 || !target.usesShiftEnter(Link.keyPlatform)) return enter()
                if (!editingWord() || canEndSuggestion(text ?: return, document, buffer)) {
                    pendingLine = PendingLine(Link.keyTicket, here())
                }
            }

            override fun beginBatchEdit(): Boolean {
                if (closed || !super.beginBatchEdit()) return false
                depth++
                batches++
                return true
            }

            override fun endBatchEdit(): Boolean {
                if (depth == 0) return false
                depth--
                batches--
                if (depth == 0) fold = null
                val result = super.endBatchEdit()
                if (depth == 0) {
                    val line = pendingLine
                    pendingLine = null
                    if (!closed && line != null && batches == 0 &&
                        target.usesShiftEnter(Link.keyPlatform) && line.matches(here(), Link.keyTicket)) {
                        enter(line.key)
                    }
                }
                if (depth == 0 && pendingAction != null) {
                    val action = pendingAction
                    pendingAction = null
                    if (action != null && !closed && batches == 0 && !editingWord()) {
                        sendControl(action)
                    } else schedule()
                } else schedule()
                return result
            }

            override fun closeConnection() {
                pendingPaste.clear()
                ended = true
                batches -= depth
                depth = 0
                fold = null
                pendingAction = null
                pendingLine = null
                super.closeConnection()
                schedule()
            }

            override fun finishComposingText(): Boolean {
                if (closed) return false
                return super.finishComposingText().also { schedule() }
            }

            private fun commit(value: CharSequence?, write: (CharSequence?) -> Boolean): Boolean {
                if (closed || ended) return false
                pendingPaste.clear()
                if ((target.acceptsSecretKeys || target.usesShiftEnter(Link.keyPlatform)) && value.singleBreak()) {
                    requestLine()
                    return true
                }
                if (autoSelected() && value.isNullOrEmpty()) return eraseAtEnd()
                if (value != null && target.pasteCandidate(Link.keyPlatform, value, editingWord())) {
                    val plain = windowsPaste(value.toString()) ?: return false
                    prepareReplacement()
                    return confirmPaste(plain) { write(plain) }
                }
                prepareReplacement()
                return write(value)
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean =
                commit(text) { super.commitText(it, newCursorPosition) }

            private fun compose(value: CharSequence?, write: () -> Boolean): Boolean {
                if (closed || ended) return false
                pendingPaste.clear()
                prepareReplacement()
                val selection = if (liveEpoch != null && !value.isNullOrEmpty() &&
                    selectionStart != selectionEnd && !editingWord())
                    document?.fromEditor(text.toString(), selectionStart, selectionEnd) else null
                val ok = write()
                if (ok && selection != null && editingWord()) document?.beginReplacement(selection)
                return ok
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean =
                compose(text) { super.setComposingText(text, newCursorPosition) }

            @android.annotation.TargetApi(33)
            override fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
                commit(text) { super.commitText(it ?: text, newCursorPosition, textAttribute) }

            @android.annotation.TargetApi(33)
            override fun setComposingText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?): Boolean =
                compose(text) { super.setComposingText(text, newCursorPosition, textAttribute) }

            override fun setComposingRegion(start: Int, end: Int): Boolean {
                if (closed) return false
                pendingPaste.clear()
                return super.setComposingRegion(start, end).also { schedule() }
            }

            override fun setSelection(start: Int, end: Int): Boolean {
                if (closed) return false
                val draft = mixed
                val prior = if (depth > 0 && draft != null && start == end &&
                    selectionStart != selectionEnd && !editingWord()) {
                    FoldedPictures.capture(Mirror(text.toString(), selectionStart, selectionEnd),
                        draft.epoch, start, end, autoSelected())
                } else null
                val ok = super.setSelection(start, end)
                fold = if (ok) prior else null
                return ok
            }

            private fun eraseFolded(before: Int, after: Int, codePoints: Boolean): Boolean {
                val old = fold ?: return false
                fold = null
                if (depth == 0 || editingWord() || !old.matches(
                        Mirror(text.toString(), selectionStart, selectionEnd),
                        mixed?.epoch, before, after, codePoints)) return false
                this@RemoteEditor.setSelection(old.original.anchor, old.original.head)
                pictureGuard.restore(old)
                return eraseAtEnd()
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (closed) return false
                if (eraseFolded(beforeLength, afterLength, false)) return true
                if (beforeLength == 1 && afterLength == 0 && eraseAtEnd()) return true
                return super.deleteSurroundingText(beforeLength, afterLength)
            }

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
                if (closed) return false
                if (eraseFolded(beforeLength, afterLength, true)) return true
                if (beforeLength == 1 && afterLength == 0 && eraseAtEnd()) return true
                return super.deleteSurroundingTextInCodePoints(beforeLength, afterLength)
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (closed || ended) return false
                if (target.acceptsSecretKeys && isControlKey(event.keyCode)) {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        secretKeyEvent(event.keyCode, event.hasNoModifiers(), event.repeatCount)?.let(::control)
                    }
                    return true
                }
                if (target.usesShiftEnter(Link.keyPlatform) &&
                    (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
                    if (event.action == KeyEvent.ACTION_DOWN) requestLine()
                    return true
                }
                // Do not queue IME keys to whichever view might have focus later.
                return dispatchKeyEvent(event)
            }

            override fun performEditorAction(editorAction: Int): Boolean {
                if (closed || ended) return false
                if (!target.secret && (editorAction == EditorInfo.IME_ACTION_NONE ||
                        editorAction == EditorInfo.IME_ACTION_UNSPECIFIED)) {
                    requestLine()
                    return true
                }
                if (editingWord()) return false
                target.requestedAction(editorAction, false)?.let(::control)
                return true
            }
        }
    }

    fun dispose() {
        closed = true
        cancelBatchPreview()
        pendingPaste.clear()
        pressedPicture = null
        removeCallbacks(publish)
        buffer.reset()
        document = null
        clearFocus()
        text?.clear()
        setText("")
    }
}
