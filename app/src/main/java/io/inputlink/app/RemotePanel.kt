package io.inputlink.app

import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.roundToInt

private val ink = 0xff15283f.toInt()
private val blue = 0xff1763d9.toInt()
private val gray = 0xff5e718a.toInt()
private val line = 0xffd6e0ed.toInt()
private fun View.px(dp: Int) = (dp * resources.displayMetrics.density).roundToInt()
private fun View.surface(radius: Int, fill: Int, border: Int = fill) = GradientDrawable().apply {
    cornerRadius = px(radius).toFloat()
    setColor(fill)
    setStroke(px(1), border)
}

class RemotePanel(private val activity: MainActivity, private val send: (Edit) -> Unit) : LinearLayout(activity) {
    private val keyboard = activity.getSystemService(InputMethodManager::class.java)
    private var target: Target? = null
    private var editor: RemoteEditor? = null
    private var disposed = false
    private var pendingKeyboard = false
    private val card = LinearLayout(activity)
    private val heading = LinearLayout(activity)
    private val pinned = PictureStrip(activity) { index, bitmap -> showPicture(null, bitmap, index) }
    private var preview: PicturePreview? = null
    private val caption = label("本段输入", 14f, blue)
    private val note = label("", 12f, gray)
    private val waiting = LinearLayout(activity)
    private val waitingTitle = label("", 20f, ink).apply { setTypeface(Typeface.DEFAULT, Typeface.BOLD) }
    private val waitingHint = label("", 14f, gray)
    private val mouseMap = MouseMapView(activity, Link::sendMouse).apply { visibility = GONE }
    private val mouse = MousePad(activity) { id, kind, x, y ->
        // Switching to fine motion or a button ends any remaining map gesture.
        mouseMap.cancel()
        Link.sendMouse(id, kind, x, y)
    }.apply { visibility = GONE }
    private val toolbar = RemoteToolbar(activity, ::pasteText, ::pickFile,
        move = { direction, select -> editor?.move(direction, select) },
        ready = {
            if (editor?.shortcutReady() == false) {
                Toast.makeText(context, "请先完成输入法选词", Toast.LENGTH_SHORT).show()
                false
            } else true
        })
    private val showKeyboard = Runnable {
        val field = editor ?: return@Runnable
        if (!pendingKeyboard || !hasWindowFocus() || !field.isAttachedToWindow) return@Runnable
        field.requestFocus()
        pendingKeyboard = false
        keyboard?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
    }

    init {
        orientation = VERTICAL
        gravity = Gravity.BOTTOM
        setBackgroundColor(0xfff5f7fa.toInt())
        isSaveEnabled = false
        waiting.orientation = VERTICAL
        waiting.gravity = Gravity.CENTER
        waiting.addView(object : View(context) {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: Canvas) {
                canvas.scale(width / 76f, height / 76f)
                paint.style = Paint.Style.FILL
                paint.color = 0xffe6efff.toInt()
                canvas.drawCircle(38f, 38f, 38f, paint)
                paint.style = Paint.Style.STROKE
                paint.color = blue
                paint.strokeWidth = 2.4f
                paint.strokeCap = Paint.Cap.ROUND
                canvas.drawRoundRect(17f, 22f, 59f, 54f, 5f, 5f, paint)
                canvas.drawLine(35f, 49f, 41f, 49f, paint)
                canvas.drawLine(38f, 30f, 38f, 42f, paint)
                canvas.drawLine(35f, 30f, 41f, 30f, paint)
                canvas.drawLine(35f, 42f, 41f, 42f, paint)
            }
        }, LayoutParams(px(76), px(76)))
        waiting.addView(waitingTitle, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = px(20) })
        waiting.addView(waitingHint, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = px(8) })
        addView(waiting, LayoutParams(MATCH_PARENT, 0, 1f))

        card.visibility = GONE
        card.orientation = VERTICAL
        card.background = surface(18, Color.WHITE, line)
        card.setPadding(px(17), px(12), px(17), px(12))
        heading.gravity = Gravity.CENTER_VERTICAL
        heading.addView(caption.apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        }, LayoutParams(0, WRAP_CONTENT, 1f))
        heading.addView(note)
        card.addView(heading, LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = px(12)
        })
        card.addView(pinned, LayoutParams(MATCH_PARENT, px(60)))
        addView(card, LayoutParams(MATCH_PARENT, 0, 1f).apply {
            setMargins(px(14), px(5), px(14), px(2))
        })

        addView(mouseMap, LayoutParams(MATCH_PARENT, 0, 1f))
        addView(mouse, LayoutParams(MATCH_PARENT, 0).apply {
            setMargins(px(14), 0, px(14), px(4))
        })
        addView(toolbar, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    private fun label(value: String, size: Float, color: Int) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val sizes = toolbarHeights(height, editor?.lineHeight ?: 0, toolbar.expanded,
            pinned.visibility == VISIBLE, ::px)
        val remaining = height - sizes.strip
        val compact = remaining < px(215)
        heading.visibility = if (compact) GONE else VISIBLE
        pinned.layoutParams.height = sizes.pictures
        toolbar.compact = compact
        toolbar.sizes = sizes
        if (mouse.visibility == VISIBLE) {
            val available = remaining - sizes.main - (mouse.layoutParams as LayoutParams).bottomMargin
            mouse.layoutParams.height = mouseHeight(resources.displayMetrics.heightPixels, available,
                MeasureSpec.getSize(widthMeasureSpec), Link.mousePosition)
        }
        waiting.getChildAt(0).visibility = if (compact) GONE else VISIBLE
        val inset = px(if (remaining < px(160)) 3 else 12)
        if (card.paddingTop != inset) card.setPadding(px(17), inset, px(17), inset)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun stopTouches() {
        mouseMap.cancel()
        mouse.cancel()
        toolbar.stopTouches()
    }

    // Position updates can arrive every frame. Leave the editor, toolbar and
    // ongoing trackpad gestures alone when only the cursor has moved.
    internal fun updateMouseMap() {
        val id = if (!disposed && target == null && mouse.visibility == VISIBLE) Link.mouseTicket else ""
        val point = if (id.isNotEmpty()) Link.mousePosition else null
        mouseMap.bind(id, point, if (point == null) emptyList() else Link.mouseWindows)
        mouseMap.visibility = if (point == null) GONE else VISIBLE
    }

    private fun openField(next: Target, mirror: Mirror? = null) {
        editor?.let {
            it.dispose()
            card.removeView(it)
        }
        val field = RemoteEditor(context, next, send, mirror, ::pasteText, { pos, image -> showPicture(pos, image) }) {
            // Force a new InputConnection. Old IME callbacks cannot replay the rejected edit.
            if (Link.remote?.id == next.id) {
                target = null
                bind(Link.remote, Link.mirror)
            } else bind(null)
        }
        editor = field
        card.addView(field, LayoutParams(MATCH_PARENT, 0, 1f))
        field.requestFocus()
        pendingKeyboard = true
        removeCallbacks(showKeyboard)
        post(showKeyboard)
    }

    fun bind(target: Target?, mirror: Mirror? = null) {
        if (disposed) return
        val previous = this.target
        this.target = target
        toolbar.bind(target)
        val mouseId = if (target == null) Link.mouseTicket else ""
        mouse.bind(Options.mouseLayout, mouseId)
        mouse.visibility = if (mouseId.isEmpty()) GONE else VISIBLE
        updateMouseMap()
        if (target == null) {
            waiting.visibility = if (mouseId.isEmpty()) VISIBLE else GONE
            val desktop = Link.keyPlatform == "windows" && toolbar.visibility == VISIBLE
            val active = desktop && Link.keyTicket.isNotEmpty()
            waitingTitle.text = when {
                !desktop -> "等待接收端就绪"
                !active -> "等待可用的 Windows 窗口"
                toolbar.hasShortcuts -> "可使用 Windows 快捷键"
                else -> "已连接 Windows"
            }
            waitingHint.text = when {
                Link.keyPlatform == "android" -> "在接收端点选输入框即可打字\n使用鼠标请在接收端开启服务并切到目标应用"
                !desktop -> "在接收端点选输入框，键盘会自动弹出"
                !active -> "请在电脑上切换到可操作的窗口"
                !toolbar.hasShortcuts -> "可在设置中的「功能栏」添加 Windows 功能键"
                else -> "点选电脑上的输入框后，可继续输入文字"
            }
            if (previous == null && editor == null) return
            closePreview()
            pinned.bind(emptyList())
            stopTouches()
            pendingKeyboard = false
            removeCallbacks(showKeyboard)
            keyboard?.hideSoftInputFromWindow(windowToken, 0)
            editor?.let {
                it.dispose()
                card.removeView(it)
            }
            editor = null
            card.visibility = GONE
            return
        }
        waiting.visibility = GONE
        card.visibility = VISIBLE
        val relayImage = target.canRelay && !target.directPicker(true)
        val relayFile = target.canRelay && !target.directPicker(false)
        val text = mirror?.takeIf { !target.secret && it.valid() }
        val strip = if (text != null) Link.pinnedPage else null
        val thumbnails = if (text != null) Link.pinnedImages else emptyList()
        val total = strip?.total ?: thumbnails.size
        pinned.bind(thumbnails, strip)
        preview?.let { dialog ->
            if (text == null || previous == null) return@let closePreview()
            if (previous.id != target.id || previous.fileKey != target.fileKey) {
                if (dialog.renewing || dialog.position != null || !dialog.identified ||
                    dialog.imageId.isEmpty() || target.resumePreview != dialog.imageId)
                    return@let closePreview()
                dialog.awaitRenewal()
            }
            if (dialog.renewing) {
                // The handoff marker can only keep a loading window alive.
                // A verified detail and fresh live ticket are still
                // required, and a miss must never trigger a desktop action.
                val pins = Link.pinnedImages
                val i = pins.indices.singleOrNull {
                    dialog.sameDetail(Link.pictureAccess(null, it))
                } ?: return@let
                if (!Link.canRestorePicture(i)) return@let
                dialog.renewed(Link.pictureAccess(null, i), pins[i], i)
                return@let
            }
            if (dialog.position == null && dialog.imageId.isNotEmpty()) {
                // A verified Chromium repaint can change the exact action
                // ID. Keep only the displayed picture, never a confirmation,
                // an in-flight command or a permission from the old frame.
                val pins = Link.pinnedImages
                val index = pinnedImageIndex(dialog.imageId, Link::pictureAccess)
                if (dialog.sourceAware && index != null) {
                    // An unchanged occurrence can repaint its thumbnail even
                    // during a read. Prefer that action over a duplicate.
                    val next = Link.pictureAccess(null, index)
                    if (dialog.sameDetail(next)) {
                        dialog.reindex(index)
                        dialog.refresh(next, Link.detailPicture(null, index))
                        return@let
                    }
                }
                val renewed = pins.indices.singleOrNull { dialog.sameRender(Link.pictureAccess(null, it)) }
                if (renewed != null && Link.pictureAccess(null, renewed).id != dialog.imageId &&
                    Link.canRestorePicture(renewed)) {
                    Link.pictureActions.cancel()
                    dialog.renewed(Link.pictureAccess(null, renewed), pins[renewed], renewed)
                    return@let
                }
                if (dialog.sourceAware || index == null || dialog.identified && !dialog.sameDetail(Link.pictureAccess(null, index)))
                    return@let closePreview()
                dialog.reindex(index)
            }
            val access = Link.pictureAccess(dialog.position, dialog.index)
            val same = (dialog.imageId.isEmpty() || dialog.imageId == access.id) &&
                currentPicture(dialog.position, dialog.index, dialog.bitmap)
            if (!same) closePreview()
            else dialog.refresh(access, Link.detailPicture(dialog.position, dialog.index))
        }
        caption.text = if (text == null) "本段输入" else "同步编辑"
        note.text = when {
            target.secret -> "密码已遮蔽"
            Link.mixed != null && text != null && PICTURE in text.text -> "退格选图，再按删除"
            total > 4 -> context.getString(R.string.pinned_scroll_hint, total)
            target.desktopDraft -> "点按定位，长按选字"
            target.canRelay && target.desktopFiles == "save" -> "文件可在电脑端拖动或另存"
            relayImage || relayFile -> "传到接收端后可手动分享"
            text != null -> "点按定位，长按选字"
            else -> "移动光标后仅清空本机显示"
        }
        val field = editor
        if (previous?.id != target.id || previous.secret != target.secret ||
            field == null || field.mirrored != (text != null) || (text != null && !field.receive(text))) {
            stopTouches()
            openField(target, text)
        } else field.configure(target)
    }

    /** A move has actually been accepted. Dropping the local field must not send a deletion. */
    fun moved() {
        val current = target ?: return
        if (editor?.mirrored == false && editor?.length() != 0) openField(current)
    }

    fun dispose() {
        bind(null)
        stopTouches()
        disposed = true
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) stopTouches()
        else if (pendingKeyboard) post(showKeyboard)
    }

    override fun onDetachedFromWindow() {
        closePreview()
        stopTouches()
        removeCallbacks(showKeyboard)
        super.onDetachedFromWindow()
    }

    private fun currentPicture(position: Int?, index: Int, bitmap: Bitmap): Boolean {
        val active = target ?: return false
        if (active.secret || active.id != Link.remote?.id || Link.mirror == null) return false
        return if (position == null) Link.pinnedImages.getOrNull(index) === bitmap && Link.hasPinnedImage(index)
            else Link.thumbnail(position) === bitmap
    }

    private fun showPicture(position: Int?, bitmap: Bitmap, index: Int = -1) {
        if (disposed || !hasWindowFocus() || !isAttachedToWindow || preview != null ||
            activity.isFinishing || activity.isDestroyed || !currentPicture(position, index, bitmap)) return
        stopTouches()
        val dialog = PicturePreview(activity, position, index, bitmap,
            Link.pictureAccess(position, index), Link.detailPicture(position, index))
        preview = dialog
        dialog.setOnDismissListener { if (preview === dialog) preview = null }
        dialog.show()
    }

    private fun closePreview() {
        preview?.dismiss()
        preview = null
    }

    private fun pickFile(image: Boolean) {
        val current = target ?: return
        if (disposed || Link.fileBusy || Link.remote?.id != current.id || !current.canPick(image)) return
        stopTouches()
        activity.pickFile(image)
    }

    private fun pasteText() {
        val field = editor ?: return
        val failure = "剪贴板中没有可粘贴的文字"
        // Only this deliberate tap reads the clipboard. coerceToText would also open URIs.
        val value = try {
            val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
            val first = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
            first?.takeIf { it.uri == null && it.intent == null }?.text?.toString()
        } catch (_: RuntimeException) {
            Toast.makeText(context, "无法读取剪贴板", Toast.LENGTH_SHORT).show()
            return
        }
        when {
            value.isNullOrEmpty() -> Toast.makeText(context, failure, Toast.LENGTH_SHORT).show()
            !value.fitsEdit() -> Toast.makeText(context, "内容过长，请分段粘贴", Toast.LENGTH_SHORT).show()
            else -> field.paste(value)
        }
    }
}

internal class DirectionPad(context: Context, private val step: (String) -> Unit) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
    }
    private val arrows = mapOf(
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id to "left",
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id to "right",
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id to "up",
        AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id to "down"
    )
    private val gesture = RemotePad()
    // Let the pad fill two slots without enlarging the thumb or changing the repeat threshold.
    var gestureWidth: Int = 0
    private val touchRadius get() = RemotePad.radius(width, gestureWidth)
    private val repeatMove = object : Runnable {
        override fun run() {
            val held = gesture.push ?: return
            step(held.direction)
            if (gesture.active) postDelayed(this, held.intervalMs)
        }
    }

    init {
        contentDescription = "光标方向盘"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isScrollable = true
        arrows.keys.zip(listOf("向左移动", "向右移动", "向上移动", "向下移动")).forEach {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(it.first, it.second))
        }
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        if (!isEnabled) return false
        val direction = arrows[action] ?: return super.performAccessibilityAction(action, arguments)
        step(direction)
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        val radius = touchRadius
        if (radius <= 0f) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stop()
                // Neither a press on an arrow nor touching the edge of the thumb is a move.
                val accepted = gesture.down(
                    event.getPointerId(0), (event.x - width / 2f) / radius,
                    (event.y - height / 2f) / radius
                )
                if (accepted) invalidate()
                return accepted
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> {
                stop()
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == gesture.pointer) stop()
                return true
            }
            MotionEvent.ACTION_MOVE -> Unit
            else -> return true
        }
        if (!gesture.active) return true
        val index = event.findPointerIndex(gesture.pointer)
        if (index < 0) {
            stop()
            return true
        }
        val x = (event.getX(index) - width / 2f) / radius
        val y = (event.getY(index) - height / 2f) / radius
        if (gesture.move(event.getPointerId(index), x, y, Options.padSpeed)) {
            removeCallbacks(repeatMove)
            val current = gesture.push
            if (current != null) {
                if (Options.haptic) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                step(current.direction)
                if (gesture.active) postDelayed(repeatMove, current.initialDelayMs)
            }
        }
        invalidate()
        return true
    }

    fun stop() {
        removeCallbacks(repeatMove)
        gesture.stop()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        stop()
    }

    override fun onDraw(canvas: Canvas) {
        // Fit a displaced ring above the keyboard without reducing the initial thumb
        // or changing the drag thresholds, centre of the gesture, or repeat speed.
        val radius = minOf(touchRadius, height / (2f * (1f + abs(gesture.originY))))
        canvas.translate(width / 2f + gesture.originX * radius, height / 2f + gesture.originY * radius)
        canvas.scale(radius, radius)
        paint.color = blue
        paint.alpha = if (gesture.active) 28 else 7
        canvas.drawCircle(0f, 0f, .97f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = .045f
        paint.alpha = if (gesture.active) 190 else 22
        canvas.drawCircle(0f, 0f, .97f, paint)
        paint.style = Paint.Style.FILL
        paint.strokeWidth = .075f
        paint.alpha = if (gesture.active) 255 else 40
        repeat(4) {
            canvas.drawLine(-.12f, -.75f, 0f, -.87f, paint)
            canvas.drawLine(.12f, -.75f, 0f, -.87f, paint)
            canvas.rotate(90f)
        }
        paint.alpha = 255
        canvas.drawCircle(gesture.thumbX, gesture.thumbY, RemotePad.THUMB, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(gesture.thumbX, gesture.thumbY, .095f, paint)
    }
}

internal fun toolbarPreview(context: Context, platform: String, button: ToolButton): TextView =
    ToolKey(context, button, platform)

/** Settings and the live toolbar use the same drawing and text sizing, but never share listeners. */
internal class ToolKey(
    context: Context, val button: ToolButton, platform: String, val inRow: Boolean = false
) : TextView(context) {
    private val icon = button.kind
    private val android = platform == "android"
    private val title = when (icon) {
        "shortcut" -> button.chord?.display().orEmpty()
        "keys" -> if (android) "安卓" else "Win"
        else -> ""
    }
    private val shortTitle = button.chord?.compact() ?: title
    private val subtitle = when (icon) {
        "select" -> "按住选中"
        "paste" -> "粘贴"
        "image" -> "图片"
        "attachment" -> "附件"
        "keys" -> "功能键"
        "smart" -> "智能操作"
        "action" -> ToolbarDefaults.actionLabel(button.label)
        "shortcut" -> button.label
        else -> "＋"
    }
    private val twoLines = icon in listOf("select", "paste", "image", "attachment", "keys") ||
        icon == "shortcut" && subtitle.isNotEmpty()
    var condensed = false
        set(value) {
            if (field == value || !twoLines) return
            field = value
            setPadding(px(2), if (value) 0 else px(25), px(2), if (value) 0 else px(3))
        }
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val maxGlyph = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f,
        resources.displayMetrics).coerceAtMost(px(17).toFloat())
    private val touch = ToolbarTouch(if (inRow) ViewConfiguration.get(context).scaledTouchSlop else null)
    private val shape = Path()
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    init {
        text = subtitle.ifEmpty { title }
        when (icon) {
            "keys" -> contentDescription = if (android) "安卓功能键" else "Windows 功能键"
            "shortcut" -> contentDescription = listOf(title, subtitle).filter(String::isNotEmpty).joinToString("，")
        }
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        includeFontPadding = false
        if (twoLines) setPadding(px(2), px(25), px(2), px(3))
        else {
            setPadding(px(3), 0, px(3), 0)
            typeface = Typeface.DEFAULT_BOLD
        }
        val max = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP,
            if (twoLines) 14f else 16f, resources.displayMetrics)
        setAutoSizeTextTypeUniformWithConfiguration(px(9), max.roundToInt().coerceAtLeast(px(10)),
            px(1), TypedValue.COMPLEX_UNIT_PX)
        if (inRow) {
            // Give long chords enough space before the horizontal scrollbar appears.
            glyph.textSize = maxGlyph
            minWidth = maxOf(px(54), (glyph.measureText(title) + px(20)).roundToInt(),
                (glyph.measureText(subtitle) + px(18)).roundToInt())
        }
        elevation = px(1).toFloat()
        paintKey()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (icon == "shortcut" && !twoLines && !inRow) {
            glyph.textSize = px(11).toFloat()
            val next = if (glyph.measureText(title) <= w - px(6)) title else shortTitle
            if (next != text.toString()) text = next
        }
    }

    fun cancelTouch() {
        touch.cancel()
        cancelPendingInputEvents()
        isPressed = false
    }

    // A focus transition can enable the same view for another target before ACTION_UP.
    // Drop the whole old gesture, including deferred TextView clicks and long presses.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> touch.down(event.x, event.y, isEnabled)
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (!touch.accepts(event.x, event.y, event.actionMasked == MotionEvent.ACTION_UP)) {
                    cancelTouch()
                    return false
                }
            }
            MotionEvent.ACTION_CANCEL -> touch.cancel()
        }
        return super.dispatchTouchEvent(event)
    }

    fun available(value: Boolean) {
        if (isEnabled == value) return
        if (!value) cancelTouch()
        isEnabled = value
        alpha = if (value) 1f else .42f
    }

    override fun setPressed(pressed: Boolean) {
        if (pressed == isPressed) return
        super.setPressed(pressed)
        paintKey()
    }

    override fun setSelected(selected: Boolean) {
        if (selected == isSelected) return
        super.setSelected(selected)
        paintKey()
    }

    @Suppress("DEPRECATION") // API 28–35 expose just the boolean checked property.
    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.Button"
        if (icon == "select" || icon == "keys" || inRow && isLongClickable) {
            info.isCheckable = true
            info.isChecked = isSelected || icon == "select" && isPressed
        }
    }

    private fun paintKey() {
        val active = isPressed || isSelected
        val accent = icon == "select" || icon == "keys"
        val fill = when {
            active -> blue
            accent -> 0xffe3eeff.toInt()
            else -> Color.WHITE
        }
        background = surface(14, fill, if (active || accent) fill else line)
        setTextColor(if (active) Color.WHITE else if (accent) blue else ink)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!twoLines || condensed) return
        if (title.isNotEmpty()) {
            glyph.color = if (isPressed || isSelected) Color.WHITE else blue
            glyph.textSize = maxGlyph
            val room = (width - px(4)).coerceAtLeast(1)
            val label = if (glyph.measureText(title) <= room || inRow) title else shortTitle
            val span = glyph.measureText(label)
            if (span > room) glyph.textSize *= room / span
            canvas.drawText(label, width / 2f, px(15) - (glyph.ascent() + glyph.descent()) / 2, glyph)
            return
        }
        val scale = resources.displayMetrics.density * (20f / 24f)
        outline.color = currentTextColor
        canvas.save()
        canvas.translate(width / 2f - 12 * scale, px(4).toFloat())
        canvas.scale(scale, scale)
        when (icon) {
            "select" -> {
                canvas.drawLine(5f, 5f, 5f, 18f, outline)
                canvas.drawLine(19f, 6f, 19f, 19f, outline)
                outline.style = Paint.Style.FILL
                canvas.drawCircle(5f, 4f, 2.5f, outline)
                canvas.drawCircle(19f, 20f, 2.5f, outline)
                outline.alpha = 54
                canvas.drawRect(6f, 6f, 18f, 18f, outline)
                outline.style = Paint.Style.STROKE
            }
            "image" -> {
                canvas.drawRoundRect(2f, 3f, 22f, 21f, 3f, 3f, outline)
                canvas.drawCircle(8f, 9f, 1.7f, outline)
                canvas.drawPath(shape.apply {
                    rewind()
                    moveTo(3f, 18f); lineTo(8f, 14f); lineTo(11f, 17f)
                    lineTo(17f, 10f); lineTo(22f, 15f)
                }, outline)
            }
            "attachment" -> {
                canvas.rotate(42f, 12f, 12f)
                canvas.drawPath(shape.apply {
                    rewind()
                    moveTo(18f, 9f); lineTo(18f, 15f)
                    arcTo(6f, 9f, 18f, 21f, 0f, 180f, false)
                    lineTo(6f, 6f)
                    arcTo(6f, 2f, 14f, 10f, 180f, 180f, false)
                    lineTo(14f, 15f)
                    arcTo(10f, 13f, 14f, 17f, 0f, 180f, false)
                    lineTo(10f, 7f)
                }, outline)
            }
            "paste" -> {
                canvas.drawPath(shape.apply {
                    rewind()
                    moveTo(8f, 5f); lineTo(4f, 5f); lineTo(4f, 22f)
                    lineTo(20f, 22f); lineTo(20f, 5f); lineTo(16f, 5f)
                }, outline)
                canvas.drawRoundRect(8f, 2f, 16f, 7f, 1.5f, 1.5f, outline)
                canvas.drawLine(8f, 12f, 16f, 12f, outline)
                canvas.drawLine(8f, 16f, 14f, 16f, outline)
            }
        }
        canvas.restore()
    }
}
