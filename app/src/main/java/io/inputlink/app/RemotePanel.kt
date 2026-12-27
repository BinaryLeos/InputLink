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
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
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

@SuppressLint("ClickableViewAccessibility")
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
    private val tools = LinearLayout(activity)
    private val select = ToolKey(activity, "按住选中", ToolIcon.SELECT)
    private val paste = ToolKey(activity, "粘贴", ToolIcon.PASTE)
    private val image = ToolKey(activity, "图片", ToolIcon.IMAGE)
    private val attachment = ToolKey(activity, "附件", ToolIcon.ATTACHMENT)
    private val keys = listOf(select, paste, image, attachment)
    private var selectionPointer = -1
    private val pad = DirectionPad(activity) { direction ->
        editor?.move(direction, select.isPressed || select.isSelected)
    }
    private val showKeyboard = Runnable {
        val field = editor ?: return@Runnable
        if (!pendingKeyboard || !hasWindowFocus() || !field.isAttachedToWindow) return@Runnable
        field.requestFocus()
        pendingKeyboard = false
        keyboard?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
    }

    init {
        orientation = VERTICAL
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
        waiting.addView(label("等待接收端就绪", 20f, ink).apply {
            setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = px(20) })
        waiting.addView(label("在接收端点选输入框，键盘会自动弹出", 14f, gray),
            LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = px(8) })
        addView(waiting, LayoutParams(MATCH_PARENT, MATCH_PARENT))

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

        tools.visibility = GONE
        tools.gravity = Gravity.CENTER
        tools.isMotionEventSplittingEnabled = true
        select.setOnTouchListener { key, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    selectionPointer = event.getPointerId(0)
                    key.isSelected = false
                    key.isPressed = true
                    if (Options.haptic) key.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                }
                MotionEvent.ACTION_POINTER_UP -> if (event.getPointerId(event.actionIndex) == selectionPointer) {
                    selectionPointer = -1
                    key.isPressed = false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    selectionPointer = -1
                    key.isPressed = false
                }
            }
            true
        }
        // Accessibility and keyboard users can toggle selection instead of holding two fingers.
        select.setOnClickListener { it.isSelected = !it.isSelected }
        paste.setOnClickListener { pasteText() }
        image.setOnClickListener { pickFile(true) }
        attachment.setOnClickListener { pickFile(false) }
        keys.forEachIndexed { index, key ->
            tools.addView(key, LayoutParams(0, px(48), if (index == 0) 1.32f else 1f))
        }
        tools.addView(pad, LayoutParams(px(96), MATCH_PARENT))
        addView(tools, LayoutParams(MATCH_PARENT, px(68)))
    }

    private fun label(value: String, size: Float, color: Int) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val compact = MeasureSpec.getSize(heightMeasureSpec) < px(215)
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val gap = px(when {
            width < px(300) -> 3
            width < px(360) -> 5
            else -> 7
        })
        tools.setPadding(gap * 2, 0, gap / 2, 0)
        for (key in keys) {
            (key.layoutParams as LayoutParams).marginEnd = if (key === attachment) 0 else gap
        }
        heading.visibility = if (compact) GONE else VISIBLE
        pinned.layoutParams.height = px(if (compact) 38 else 60)
        // Keep the original horizontal span as the gesture scale, even in the shorter row.
        pad.layoutParams.width = minOf(px(if (compact) 68 else 96), (width * .265f).roundToInt())
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun stopTouches() {
        selectionPointer = -1
        for (index in 0 until tools.childCount) tools.getChildAt(index).isPressed = false
        select.isSelected = false
        pad.stop()
        tools.cancelPendingInputEvents()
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
        if (disposed || target == null && this.target == null) return
        val previous = this.target
        this.target = target
        image.available(target?.canPick(true) == true && !Link.fileBusy)
        attachment.available(target?.canPick(false) == true && !Link.fileBusy)
        if (target == null) {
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
            tools.visibility = GONE
            card.visibility = GONE
            waiting.visibility = VISIBLE
            return
        }
        waiting.visibility = GONE
        card.visibility = VISIBLE
        tools.visibility = VISIBLE
        val relayImage = target.canRelay && !target.directPicker(true)
        val relayFile = target.canRelay && !target.directPicker(false)
        image.text = if (relayImage && !target.desktopDraft) "传图片" else "图片"
        attachment.text = if (relayFile && !target.desktopDraft) "传文件" else "附件"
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

private class DirectionPad(context: Context, private val step: (String) -> Unit) : View(context) {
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
    private val touchRadius get() = RemotePad.radius(width, width)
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
        val direction = arrows[action] ?: return super.performAccessibilityAction(action, arguments)
        step(direction)
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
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

private enum class ToolIcon { SELECT, PASTE, IMAGE, ATTACHMENT }

private class ToolKey(context: Context, label: String, private val icon: ToolIcon) : TextView(context) {
    private val shape = Path()
    private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    init {
        text = label
        gravity = Gravity.CENTER
        maxLines = 1
        includeFontPadding = false
        setPadding(px(2), px(25), px(2), px(3))
        val max = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 14f, resources.displayMetrics)
        setAutoSizeTextTypeUniformWithConfiguration(px(9), max.roundToInt(), px(1), TypedValue.COMPLEX_UNIT_PX)
        isClickable = true
        elevation = px(1).toFloat()
        paintKey()
    }

    fun available(value: Boolean) {
        if (isEnabled == value) return
        if (!value) {
            cancelPendingInputEvents()
            isPressed = false
        }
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
        if (icon == ToolIcon.SELECT) {
            info.isCheckable = true
            info.isChecked = isSelected || isPressed
        }
    }

    private fun paintKey() {
        val active = isPressed || isSelected
        val fill = when {
            active -> blue
            icon == ToolIcon.SELECT -> 0xffe3eeff.toInt()
            else -> Color.WHITE
        }
        background = surface(14, fill, if (active || icon == ToolIcon.SELECT) fill else line)
        setTextColor(if (active) Color.WHITE else if (icon == ToolIcon.SELECT) blue else ink)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val scale = resources.displayMetrics.density * (20f / 24f)
        outline.color = currentTextColor
        canvas.save()
        canvas.translate(width / 2f - 12 * scale, px(4).toFloat())
        canvas.scale(scale, scale)
        when (icon) {
            ToolIcon.SELECT -> {
                canvas.drawLine(5f, 5f, 5f, 18f, outline)
                canvas.drawLine(19f, 6f, 19f, 19f, outline)
                outline.style = Paint.Style.FILL
                canvas.drawCircle(5f, 4f, 2.5f, outline)
                canvas.drawCircle(19f, 20f, 2.5f, outline)
                outline.alpha = 54
                canvas.drawRect(6f, 6f, 18f, 18f, outline)
                outline.style = Paint.Style.STROKE
            }
            ToolIcon.IMAGE -> {
                canvas.drawRoundRect(2f, 3f, 22f, 21f, 3f, 3f, outline)
                canvas.drawCircle(8f, 9f, 1.7f, outline)
                canvas.drawPath(shape.apply {
                    rewind()
                    moveTo(3f, 18f); lineTo(8f, 14f); lineTo(11f, 17f)
                    lineTo(17f, 10f); lineTo(22f, 15f)
                }, outline)
            }
            ToolIcon.ATTACHMENT -> {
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
            ToolIcon.PASTE -> {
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
