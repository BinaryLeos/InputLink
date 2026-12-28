package io.inputlink.app

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.UUID
import kotlin.math.roundToInt

class ReceiverIme : InputMethodService(), ReceiverPort {
    private var label: TextView? = null
    private var connectionButton: Button? = null
    private var handleFile: Button? = null
    private var lastFile: Uri? = null
    private var lastPackage: String? = null
    private val expireFile = Runnable {
        lastFile = null
        lastPackage = null
        handleFile?.visibility = View.GONE
    }
    private var field: Target? = null
    private var published: Target? = null
    private var fieldPackage: String? = null
    private var fieldId = 0
    override val imeWindowClass get() = window?.javaClass?.name
    override var imeWindowVisible = false
        private set
    private var viewStarted = false
    private val mirror = ReceiverMirror(::mirrorConnection) { Link.receiverChanged() }
    private val editor = ReceiverEditor(
        connection = { currentInputConnection.takeIf { receiving() } },
        moved = { Link.moved() },
        viewport = {
            val display = resources.displayMetrics
            val margin = dp(100).toFloat()
            RectF(0f, -margin, display.widthPixels.toFloat(), display.heightPixels + margin)
        }
    )

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) pause() else refreshBar()
        }
    }

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screen, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(screen, filter)
        Link.attach(this)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(expireFile)
        pause()
        Link.detach(this)
        unregisterReceiver(screen)
        super.onDestroy()
    }

    override fun onEvaluateFullscreenMode() = false

    // This is a remote input control, useful even on tablets with a physical keyboard.
    override fun onEvaluateInputViewShown() = super.onEvaluateInputViewShown() || Link.isReceiver

    override fun onCreateInputView(): View {
        val bar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.rgb(245, 247, 250))
            setPadding(dp(12), dp(6), dp(8), dp(6))
        }
        if (Build.VERSION.SDK_INT >= 30) {
            val location = IntArray(2)
            val edges = WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout()
            fun fitControls() {
                val safe = bar.rootWindowInsets?.getInsets(edges) ?: return
                val root = bar.rootView
                bar.getLocationInWindow(location)
                // Some IME windows already position the input frame above the navigation
                // bar. Only pad the actual overlap, including a side bar in landscape.
                val left = (safe.left - location[0]).coerceIn(0, safe.left)
                val right = (safe.right - (root.width - location[0] - bar.width)).coerceIn(0, safe.right)
                val bottom = (safe.bottom - (root.height - location[1] - bar.height)).coerceIn(0, safe.bottom)
                bar.setPadding(dp(12) + left, dp(6), dp(8) + right, dp(6) + bottom)
            }
            // First layout can already have a fixed input-frame height. Re-measure
            // after traversal rather than consuming that height with padding.
            bar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> bar.post { fitControls() } }
            bar.setOnApplyWindowInsetsListener { view, insets ->
                view.post { fitControls() }
                insets
            }
        }
        label = TextView(this).apply {
            setTextColor(Color.rgb(21, 40, 63))
            textSize = 14f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, 0, dp(6), 0)
            bar.addView(this, LinearLayout.LayoutParams(0, -2, 1f))
        }
        handleFile = barButton("处理附件") {
            val uri = lastFile ?: return@barButton
            if (!unlocked() || !mayShare() || fieldPackage != lastPackage) return@barButton
            startActivity(Intent(this, ReceivedFileActivity::class.java)
                .setData(uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.also { bar.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) }) }
        bar.addView(barButton("切回本机键盘") {
            if (!runCatching { switchToPreviousInputMethod() }.getOrDefault(false)) {
                getSystemService(InputMethodManager::class.java)?.showInputMethodPicker()
            }
        })
        connectionButton = barButton("") {
            when {
                !Link.isReceiver -> openSettings()
                Link.peerPaused -> Unit
                Link.paused -> Link.resume()
                Link.connectedName != null -> Link.disconnect()
                else -> openSettings()
            }
        }.also { bar.addView(it, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(6) }) }
        refreshBar()
        return bar
    }

    private fun openSettings() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun dp(n: Int) = (resources.displayMetrics.density * n).roundToInt()
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun barButton(caption: String, onClick: () -> Unit) = Button(this).apply {
        text = caption
        textSize = 14f
        minWidth = dp(56)
        minHeight = dp(48)
        setPadding(dp(10), 0, dp(10), 0)
        setTextColor(Color.rgb(23, 99, 217))
        background = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(12).toFloat()
        }
        setOnClickListener { onClick() }
    }

    private fun unlocked(): Boolean =
        getSystemService(PowerManager::class.java)?.isInteractive == true &&
            getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

    private fun available() = imeWindowVisible && viewStarted && currentInputStarted &&
        currentInputConnection != null && unlocked() && Link.isReceiver

    private fun receiving() = published != null && published == field && available() &&
        isInputViewShown && !Link.paused && !Link.peerPaused && Link.connectedName != null

    private fun matchesField(): Boolean {
        val target = published ?: return false
        val info = currentInputEditorInfo ?: return false
        return info.packageName == fieldPackage && info.fieldId == fieldId &&
            receiverKind(info.inputType) == target.kind
    }

    private fun mayShare() = published?.secret == false && !fieldPackage.isNullOrBlank() &&
        fieldPackage != packageName && matchesField()

    private fun mirrorConnection(): InputConnection? {
        if (!Link.mirroring || !receiving() || !mayShare()) return null
        return currentInputConnection
    }

    override fun refreshBar() {
        field = field?.let {
            val relay = supportsRelay(fieldPackage, it.kind, Options.relayOthers)
            if (relay == it.relay) it else it.copy(relay = relay)
        }
        val next = field.takeIf { available() }
        if (next != published) {
            if (next == null) pause()
            else {
                published = next
                Link.target(next)
            }
        }
        val peer = Link.connectedName
        handleFile?.visibility = if (lastFile != null && lastPackage == fieldPackage &&
            published?.canRelay == true && mayShare() && unlocked()) View.VISIBLE else View.GONE
        label?.text = when {
            !Link.isReceiver -> "请先设置为接收端"
            Link.peerPaused -> "等待对端重新连接"
            Link.paused -> "已断开"
            peer == null -> Link.status
            field == null -> "当前输入框不支持遥控"
            Link.sharingText && mayShare() -> "双向同步 · $peer"
            else -> "已连接 $peer"
        }
        connectionButton?.apply {
            visibility = if (Link.isReceiver && Link.peerPaused) View.GONE else View.VISIBLE
            text = when {
                !Link.isReceiver -> "设置"
                Link.paused -> "重新连接"
                peer != null -> "断开"
                else -> "设置"
            }
        }
    }

    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        val type = attribute.inputType
        val kind = receiverKind(type)
        val same = restarting && field != null && fieldPackage == attribute.packageName &&
            fieldId == attribute.fieldId && field?.kind == kind
        // A restart may arrive without onFinishInput. Never clean up an old
        // preview through the connection Android has just given a new editor.
        editor.restart(same)
        if (!same) mirror.reset(null)
        fieldPackage = attribute.packageName
        fieldId = attribute.fieldId
        field = kind?.let {
            val multiline = type and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
                type and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
            // An IME restart may replace the connection without changing the field metadata.
            val secret = it == "password" || it == "pin"
            val id = if (same && !secret) field!!.id else UUID.randomUUID().toString()
            Target(
                id = id,
                fileKey = if (!fieldPackage.isNullOrBlank() && fieldPackage != packageName) id else "",
                contentTypes = fileTypes(attribute.contentMimeTypes),
                kind = it,
                action = if (attribute.actionLabel != null) "none" else receiverAction(attribute.imeOptions),
                multiline = multiline,
                preview = it == "text" || it == "email" || it == "url",
                secretKeys = secret && !fieldPackage.isNullOrBlank() && fieldPackage != packageName
            )
        }
        if (!same) viewStarted = false
        val old = published
        refreshBar()
        if (same) {
            // A restarted InputConnection can reuse the same editor metadata.
            if (old != null && published == old) Link.renewKeys()
            mirror.signal()
        }
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        viewStarted = true
        refreshBar()
        label?.post { mirror.signal() }
    }

    override fun onWindowShown() {
        super.onWindowShown()
        imeWindowVisible = true
        refreshBar()
        if (published == null) Link.refreshMouse()
        label?.post { mirror.signal() }
    }

    override fun onWindowHidden() {
        imeWindowVisible = false
        // onFinishInputView may already have cleared the editor. Recheck the
        // current window even when there is no further target change to publish.
        if (published == null) Link.refreshMouse() else pause()
        super.onWindowHidden()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        viewStarted = false
        pause()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        viewStarted = false
        pause()
        field = null
        super.onFinishInput()
    }

    override fun onUnbindInput() {
        viewStarted = false
        pause()
        field = null
        super.onUnbindInput()
    }

    private fun pause() {
        if (published == null) return
        connectionReset()
        published = null
        field = field?.let {
            // Hiding then reopening the bar can reuse the same InputConnection.
            // The old picker result must expire even without a new onStartInput.
            val next = UUID.randomUUID().toString()
            it.copy(id = next, fileKey = if (it.fileKey.isEmpty()) "" else next)
        }
        Link.target(null)
    }

    override fun connectionReset() {
        val current = currentInputConnection.takeIf { unlocked() && matchesField() }
        mirror.reset(current.takeIf { mayShare() })
        editor.reset(current)
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        mirror.signal()
    }

    override fun onUpdateExtractedText(token: Int, text: ExtractedText?) {
        super.onUpdateExtractedText(token, text)
        // The callback may be a delta for an old connection. Only use it as a hint.
        mirror.signal(token)
    }

    override fun readMirror(): Mirror? = mirror.read()

    override fun insertFile(file: java.io.File, name: String, mime: String, allowRelay: Boolean): FileResult {
        if (!receiving() || !mayShare()) return FileResult.REFUSED
        val info = currentInputEditorInfo ?: return FileResult.REFUSED
        val target = published?.copy(contentTypes = fileTypes(info.contentMimeTypes)) ?: return FileResult.REFUSED
        val relay = allowRelay && target.canRelay && supportsRelay(fieldPackage, target.kind, Options.relayOthers)
        val direct = target.acceptsFile(mime) && !mirror.composing && !editor.composing
        val input = currentInputConnection ?: return FileResult.REFUSED
        if (direct) editor.restart(false)
        val result = ContentDepot.offer(this, input.takeIf { direct }, file, name, mime, relay)
        if (relay && (result == FileResult.STORED || result == FileResult.INSERTED)) {
            lastFile = ContentDepot.uri(this, file.name)
            lastPackage = fieldPackage
            mainHandler.removeCallbacks(expireFile)
            mainHandler.postDelayed(expireFile, AttachmentCache.LIFETIME)
            refreshBar()
        }
        return result
    }

    override fun applyPatch(before: Mirror, patch: Patch) {
        if (mirrorConnection() == null) return
        editor.restart(false) // Invalidate asynchronous cursor movements.
        mirror.apply(before, patch)
    }

    override fun applyShortcut(key: String, mods: Int) {
        if (!receiving() || !mayShare() || mirror.composing || editor.composing) return
        val connection = currentInputConnection ?: return
        editor.restart(false)
        try {
            AndroidShortcuts.send(connection, KeyChord(key, mods))
        } catch (_: RuntimeException) {
            // Never try a second time on a different input connection.
        }
    }

    override fun applyEdit(edit: Edit) {
        if (!receiving() || !matchesField() || mirror.composing) return
        val target = published ?: return
        val info = currentInputEditorInfo ?: return
        if (edit.secretControl) {
            if (!target.permits(edit) || editor.composing || Link.fileBusy) return
            val input = currentInputConnection ?: return
            editor.restart(false)
            try {
                AndroidShortcuts.send(input, KeyChord(if (edit.kind == "enter") "Enter" else "Esc"))
            } catch (_: RuntimeException) {
                // The target may have disappeared. Never retry against another field.
            }
            return
        }
        if (edit.kind == "action" && (info.actionLabel != null ||
            receiverAction(info.imeOptions) != edit.text)) return
        editor.apply(target, edit)
    }
}
