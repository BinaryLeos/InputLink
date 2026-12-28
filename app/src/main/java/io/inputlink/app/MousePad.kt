package io.inputlink.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction

@SuppressLint("ViewConstructor")
internal class MousePad(
    context: Context, send: (ticket: String, kind: String, x: Int, y: Int) -> Boolean
) : ViewGroup(context) {
    private val density = resources.displayMetrics.density
    private val gesture = MouseGesture(send)
    private var mode = MouseLayout.SINGLE
    private var leftHand = false
    private var landscape = false
    private val handLabel get() = if (leftHand) "换右手" else "换左手"
    private val separator = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xffc6d6eb.toInt()
        strokeWidth = density
        strokeCap = Paint.Cap.ROUND
    }
    var onSwitchHand: () -> Unit = {}
    var originalHeight = 0
        set(value) {
            if (field == value) return
            field = value
            forceLayout()
        }
    private val controls = MousePart.entries.associateWith { Control(context, it) }
    private var bounds = emptyMap<MousePart, MouseBounds>()
    private val timer = Runnable { update() }

    init {
        layoutDirection = LAYOUT_DIRECTION_LTR
        // Android keeps each finger with its original control even when it crosses a boundary.
        isMotionEventSplittingEnabled = true
        controls.values.forEach { addView(it) }
    }

    fun bind(layout: MouseLayout, ticket: String, leftHand: Boolean = false, landscape: Boolean = false) {
        if (mode != layout || this.leftHand != leftHand || this.landscape != landscape) {
            cancel()
            mode = layout
            this.leftHand = leftHand
            this.landscape = landscape
            controls.getValue(MousePart.PAD).visibility = if (landscape) GONE else VISIBLE
            controls.getValue(MousePart.HAND).apply {
                visibility = if (landscape || mode.single) VISIBLE else GONE
                contentDescription = handLabel
            }
            for (view in controls.values) view.invalidate()
            requestLayout()
        }
        gesture.bind(ticket)
        isEnabled = ticket.isNotEmpty()
        for (view in controls.values) view.isEnabled = isEnabled
        alpha = if (isEnabled) 1f else .42f
        update()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        bounds = mouseBounds(mode, w, h, density, leftHand, landscape, originalHeight.takeIf { it > 0 } ?: h)
        for ((part, view) in controls) {
            val box = bounds[part] ?: continue
            view.measure(MeasureSpec.makeMeasureSpec(box.width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(box.height, MeasureSpec.EXACTLY))
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        if (changed) cancel()
        for ((part, view) in controls) {
            val box = bounds[part] ?: continue
            view.layout(box.x, box.y, box.x + box.width, box.y + box.height)
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (!landscape) return
        val hand = bounds[MousePart.HAND] ?: return
        val left = bounds[MousePart.LEFT] ?: return
        val middle = (hand.y + hand.height + left.y) / 2f
        val inset = minOf(width / 5f, 8 * density)
        canvas.drawLine(inset, middle, width - inset, middle, separator)
    }

    fun cancel() {
        removeCallbacks(timer)
        gesture.cancel()
        for (view in controls.values) view.isPressed = false
    }

    override fun onDetachedFromWindow() {
        cancel()
        super.onDetachedFromWindow()
    }

    private fun active() = isEnabled && isShown && hasWindowFocus()

    private fun update() {
        if (!active()) return cancel()
        val now = SystemClock.uptimeMillis()
        removeCallbacks(timer)
        gesture.pulse(now)
        for ((part, view) in controls) view.isPressed = gesture.pressed(part)
        if (gesture.nextPulse != Long.MAX_VALUE) postDelayed(timer, gesture.nextPulse - now)
    }

    private inner class Control(context: Context, private val part: MousePart) : View(context) {
        private val hand = part == MousePart.HAND
        private val button = hand || part == MousePart.LEFT || part == MousePart.RIGHT
        private val unit get() = if (mode.single && !landscape && !hand && part != MousePart.PAD)
            density * MOUSE_ROW_SCALE else density
        private val blue = 0xff1763d9.toInt()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val labelSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 15f,
            resources.displayMetrics) / density
        private val arrow = Path().apply {
            moveTo(-8f, -11f)
            lineTo(10f, 2f)
            lineTo(2f, 3f)
            lineTo(-2f, 10f)
            close()
        }
        private var fingerX = 0f
        private var fingerY = 0f

        init {
            contentDescription = if (hand) handLabel else part.label
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            if (button) setOnClickListener {
                if (!active() || !isShown) return@setOnClickListener
                if (hand) {
                    cancel()
                    onSwitchHand()
                } else if (gesture.down(part, Int.MAX_VALUE, 0f, 0f, SystemClock.uptimeMillis())) {
                    gesture.up(part, Int.MAX_VALUE)
                    update()
                }
            }
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            if (button) {
                info.className = "android.widget.Button"
                return
            }
            info.isScrollable = true
            info.addAction(AccessibilityAction.ACTION_SCROLL_UP)
            info.addAction(AccessibilityAction.ACTION_SCROLL_DOWN)
            if (part == MousePart.PAD) {
                info.addAction(AccessibilityAction.ACTION_SCROLL_LEFT)
                info.addAction(AccessibilityAction.ACTION_SCROLL_RIGHT)
            }
        }

        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
            if (!active() || !isShown) return false
            val result = when {
                !button && action == AccessibilityAction.ACTION_SCROLL_UP.id -> gesture.step(part, 0, -1)
                !button && action == AccessibilityAction.ACTION_SCROLL_DOWN.id -> gesture.step(part, 0, 1)
                part == MousePart.PAD && action == AccessibilityAction.ACTION_SCROLL_LEFT.id -> gesture.step(part, -1, 0)
                part == MousePart.PAD && action == AccessibilityAction.ACTION_SCROLL_RIGHT.id -> gesture.step(part, 1, 0)
                else -> return super.performAccessibilityAction(action, arguments)
            }
            update()
            return result
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!active() || !isShown) {
                cancel()
                return false
            }
            val pointer = gesture.pointer(part)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    fingerX = event.x / unit
                    fingerY = event.y / unit
                    if (!gesture.down(part, event.getPointerId(0), fingerX, fingerY, SystemClock.uptimeMillis())) {
                        update()
                        return false
                    }
                    if (button && Options.haptic) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (pointer < 0) return true
                    val index = event.findPointerIndex(pointer)
                    if (index < 0 || hand && !inside(event, index)) cancel() else if (!button) {
                        fingerX = event.getX(index) / unit
                        fingerY = event.getY(index) / unit
                        gesture.move(part, pointer, fingerX, fingerY)
                        invalidate()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    if (pointer < 0) return true
                    val i = event.actionIndex
                    val id = event.getPointerId(i)
                    val cancelled = Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0
                    if (id != pointer) {
                        if (event.actionMasked == MotionEvent.ACTION_UP) cancel()
                    } else if (cancelled || hand && !inside(event, i)) {
                        cancel()
                    } else {
                        if (part == MousePart.PAD)
                            gesture.move(part, id, event.getX(i) / density, event.getY(i) / density)
                        if (gesture.up(part, id)) performClick()
                    }
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> cancel()
                else -> return true
            }
            update()
            return true
        }

        private fun inside(event: MotionEvent, i: Int) = event.getX(i) >= 0 && event.getX(i) < width &&
            event.getY(i) >= 0 && event.getY(i) < height

        override fun setPressed(pressed: Boolean) {
            if (pressed == isPressed) return
            super.setPressed(pressed)
            invalidate()
        }

        private fun fill(color: Int) = paint.apply {
            style = Paint.Style.FILL
            this.color = color
        }

        private fun stroke(color: Int, size: Float) = paint.apply {
            style = Paint.Style.STROKE
            strokeWidth = size
            this.color = color
        }

        override fun onDraw(canvas: Canvas) {
            canvas.scale(unit, unit)
            val w = width / unit
            val h = height / unit
            val radius = minOf(16f, h / 3, w / 3)
            val background = when {
                button && isPressed -> blue
                hand -> 0xffe6efff.toInt()
                button -> Color.WHITE
                part == MousePart.WHEEL -> 0xffe6efff.toInt()
                else -> 0xfffbfdff.toInt()
            }
            canvas.drawRoundRect(0f, 0f, w, h, radius, radius, fill(background))
            canvas.drawRoundRect(.5f, .5f, w - .5f, h - .5f, radius, radius,
                stroke(if (isPressed) blue else 0xffd6e0ed.toInt(), 1f))
            canvas.translate(w / 2, h / 2)
            when (part) {
                MousePart.PAD -> drawPad(canvas, w, h)
                MousePart.HAND -> drawHand(canvas, w, h)
                MousePart.WHEEL -> drawWheel(canvas, w, h)
                else -> drawButton(canvas, w, h)
            }
        }

        private fun label(canvas: Canvas, y: Float, size: Float, color: Int, text: String = part.label) {
            paint.textSize = size
            canvas.drawText(text, 0f, y - (paint.ascent() + paint.descent()) / 2, fill(color))
        }

        private fun drawHand(canvas: Canvas, w: Float, h: Float) {
            val color = if (isPressed) Color.WHITE else blue
            val size = minOf(labelSize, 14f, w / 3.7f, h / 2)
            if (h >= 41f && w >= 32f) {
                canvas.save()
                canvas.translate(0f, -h * .17f)
                val scale = minOf(1f, h / 49f, w / 38f)
                canvas.scale(scale, scale)
                for (i in 0..1) {
                    canvas.drawLine(-9f, -3f, 9f, -3f, stroke(color, 1.9f))
                    canvas.drawLine(5f, -7f, 9f, -3f, paint)
                    canvas.rotate(180f)
                }
                canvas.restore()
                label(canvas, h * .2f, size, color, handLabel)
            } else label(canvas, 0f, size, color, handLabel)
        }

        private fun drawPad(canvas: Canvas, w: Float, h: Float) {
            if (isPressed) {
                val x = (fingerX - w / 2).coerceIn(-w / 2, w / 2)
                val y = (fingerY - h / 2).coerceIn(-h / 2, h / 2)
                canvas.drawCircle(x, y, 28f, fill(0x151763d9))
                canvas.drawCircle(x, y, 16f, fill(0x401763d9))
                return
            }
            if (h >= 62f) {
                canvas.translate(0f, -13f)
                canvas.drawPath(arrow, stroke(blue, 2f))
                canvas.translate(0f, 27f)
            }
            label(canvas, 0f, minOf(16f, labelSize, w / 5, h / 2), 0xff5e718a.toInt())
        }

        private fun drawButton(canvas: Canvas, w: Float, h: Float) {
            val color = if (isPressed) Color.WHITE else blue
            if ((h >= 62f || landscape && h >= 40f) && w >= 32f) {
                val scale = minOf(1f, h / 62f)
                canvas.save()
                canvas.scale(scale, scale)
                canvas.translate(0f, -12f)
                canvas.drawRoundRect(-8f, -11f, 8f, 11f, 8f, 8f, stroke(color, 1.8f))
                canvas.drawLine(-8f, -1f, 8f, -1f, paint)
                canvas.drawLine(0f, -11f, 0f, -1f, paint)
                val side = if (part == MousePart.LEFT) -4f else 4f
                canvas.drawLine(side, -7f, side, -4f, stroke(color, 3f))
                canvas.restore()
                canvas.translate(0f, 14f * scale)
            }
            label(canvas, 0f, minOf(18f, labelSize, w / 3, h * if (landscape) .35f else .5f),
                if (isPressed) Color.WHITE else 0xff15283f.toInt())
        }

        private fun drawWheel(canvas: Canvas, w: Float, h: Float) {
            val scale = minOf(1f, h / 68f, w / 56f)
            if (scale <= 0f) return
            canvas.scale(scale, scale)
            val edge = h / scale / 2 - 9f
            canvas.drawLine(0f, -edge + 9f, 0f, edge - 9f, stroke(0xffb4cef6.toInt(), 6f))
            for (sign in -1..1 step 2) {
                val tip = sign * edge
                canvas.drawLine(-5f, tip - sign * 4, 0f, tip, stroke(blue, 2f))
                canvas.drawLine(5f, tip - sign * 4, 0f, tip, paint)
            }
            canvas.translate(0f, -gesture.wheel * (edge - 17f))
            canvas.drawRoundRect(-19f, -11f, 19f, 11f, 10f, 10f, fill(if (isPressed) 0xff104ba7.toInt() else blue))
            canvas.drawLine(-7f, -2f, 7f, -2f, stroke(Color.WHITE, 1.6f))
            canvas.drawLine(-7f, 2f, 7f, 2f, paint)
        }
    }
}
