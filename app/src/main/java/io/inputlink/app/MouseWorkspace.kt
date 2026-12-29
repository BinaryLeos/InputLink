package io.inputlink.app

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.TextView
import kotlin.math.roundToInt

internal data class MouseAreas(
    val display: MouseBounds, val pad: MouseBounds, val originalHeight: Int,
    val rotate: MouseBounds? = null, val caption: MouseBounds? = null
)

internal data class MouseEdges(val left: Int = 0, val right: Int = 0,
                               val aboveLeft: Int = 0, val aboveRight: Int = 0)

/** Portrait bounds exclude the connection header and the bottom toolbar. */
internal fun mouseAreas(w: Int, h: Int, screen: Int, density: Float, layout: MouseLayout,
                        point: MousePosition?, phone: Boolean, wide: Boolean, left: Boolean,
                        edges: MouseEdges = MouseEdges()): MouseAreas {
    fun dp(n: Int) = (n * density).roundToInt()
    val toggle = minOf(dp(48), w / 6, h / 3)
    if (wide) {
        val low = edges.left.coerceAtMost(w / 3)
        val high = w - edges.right.coerceAtMost(w / 3)
        val gap = minOf(dp(6), (high - low) / 20, h / 10)
        val rail = minOf(dp(78), (high - low) / 5)
        val pad = MouseBounds(if (left) low + gap else high - gap - rail, gap, rail, h - 2 * gap)
        val start = if (left) low + rail + 2 * gap else low
        val space = high - low - rail - 2 * gap
        // Keep both the map and the keys clear of the camera, using only an unobscured corner.
        val corner = when {
            minOf(low, edges.aboveLeft) >= toggle -> (low - toggle) / 2
            minOf(w - high, edges.aboveRight) >= toggle -> high + (w - high - toggle) / 2
            else -> null
        }
        if (corner != null) return MouseAreas(MouseBounds(start, 0, space, h), pad, 0,
            MouseBounds(corner, 0, toggle, toggle))
        // Use letterbox space for the return button where possible, outside all pointer targets.
        val spareHeight = if (point == null) 0 else h - (space.toDouble() * point.height / point.width).roundToInt()
        val above = spareHeight >= toggle
        val display = if (above) MouseBounds(start, toggle, space, h - toggle)
            else MouseBounds(start + if (left) 0 else toggle, 0, space - toggle, h)
        val rotate = MouseBounds(if (left) high - toggle else low, 0, toggle, toggle)
        return MouseAreas(display, pad, 0, rotate)
    }

    val margin = minOf(dp(14), w / 8)
    val available = (h - dp(4)).coerceAtLeast(0)
    val old = mouseHeight(screen, available, w, point)
    val padWidth = w - margin * 2
    val height = old - mouseRowSaving(layout, padWidth, old, density)
    val top = available - height
    val pad = MouseBounds(margin, top, padWidth, height)
    val full = MouseBounds(0, 0, w, top)
    if (!phone || point == null || top <= 1) return MouseAreas(full, pad, old)

    val action = minOf(toggle, top / 2)
    val column = minOf(dp(76), w / 4)
    val inset = minOf(dp(6), w / 20)
    val frame = MouseMapFrame(w, top, point.width, point.height)
    if (frame.left >= column + inset) {
        return MouseAreas(full, pad, old, MouseBounds(inset, 0, column, action))
    }
    val header = maxOf(action, frame.top.roundToInt())
    val bottom = minOf(inset, (top - header) / 8)
    val mapHeight = frame.height.roundToInt().coerceIn(1, top - header - bottom)
    val titleStart = column + inset
    return MouseAreas(MouseBounds(0, header, w, mapHeight), pad, old,
        MouseBounds(inset, (header - action) / 2, column, action),
        MouseBounds(titleStart, 0, w - 2 * titleStart, header))
}

/** This parent owns the entire mouse area so touches never pass through a layout switch. */
@SuppressLint("ViewConstructor")
internal class MouseWorkspace(private val activity: MainActivity) : ViewGroup(activity) {
    private val density = resources.displayMetrics.density
    private var layout = Options.mouseLayout
    private var left = layout.buttonsOnLeft(Options.mouseLeftHand)
    private var wide = false
    private var ticket = ""
    private var heldButtons = 0
    private var edges = MouseEdges()
    private var point: MousePosition? = null
    private lateinit var areas: MouseAreas
    private val map = MouseMapView(activity, Link::sendMouse)
    private val video = DesktopVideo(activity, map, ::canShowVideo)
    private var videoArea: MouseBounds? = null
    private var videoAttached = false
    private val pad = MousePad(activity, ::sendPad)
    private val rotate = RotateControl()
    private val caption = TextView(context).apply {
        setTextColor(0xff506880.toInt())
        gravity = Gravity.CENTER
        isSingleLine = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setAutoSizeTextTypeUniformWithConfiguration(9, 12, 1, TypedValue.COMPLEX_UNIT_SP)
    }

    init {
        layoutDirection = LAYOUT_DIRECTION_LTR
        isMotionEventSplittingEnabled = true
        if (Build.VERSION.SDK_INT >= 30) setOnApplyWindowInsetsListener { _, insets ->
            val cutout = insets.displayCutout
            val next = if (cutout == null) MouseEdges() else MouseEdges(
                cutout.safeInsetLeft, cutout.safeInsetRight,
                cutout.boundingRectLeft.top - cutout.safeInsetTop,
                cutout.boundingRectRight.top - cutout.safeInsetTop)
            if (next != edges) {
                edges = next
                requestLayout()
            }
            insets
        }
        addView(video)
        addView(map)
        addView(pad)
        addView(caption)
        addView(rotate)
        pad.onSwitchHand = {
            if (ticket.isNotEmpty() && ticket == Link.mouseTicket && hasWindowFocus()) {
                cancel()
                if (layout.single) Options.mouseLeftHand = !left
                else Options.mouseLayout = if (left) MouseLayout.BUTTONS_RIGHT else MouseLayout.BUTTONS_LEFT
                bind(ticket, wide)
            }
        }
    }

    private fun sendPad(id: String, kind: String, x: Int, y: Int): Boolean {
        if (!wide) map.cancel()
        val sent = Link.sendMouse(id, kind, x, y)
        if (wide) {
            heldButtons = if (!sent) 0 else when (kind) {
                "leftDown", "rightDown" -> heldButtons + 1
                "leftUp", "rightUp" -> (heldButtons - 1).coerceAtLeast(0)
                "release" -> 0
                else -> heldButtons
            }
            map.setDragMode(heldButtons > 0)
        }
        return sent
    }

    fun cancel() {
        pad.cancel()
        heldButtons = 0
        map.cancel()
        rotate.cancelTouch()
    }

    fun bind(id: String, landscape: Boolean) {
        val nextLayout = Options.mouseLayout
        val nextLeft = nextLayout.buttonsOnLeft(Options.mouseLeftHand)
        if (id != ticket || wide != landscape || layout != nextLayout || left != nextLeft) {
            cancel()
            wide = landscape
            ticket = id
            layout = nextLayout
            left = nextLeft
            rotate.contentDescription = if (wide) "切换到竖屏" else "切换到横屏"
            rotate.invalidate()
            requestLayout()
        }
        pad.bind(layout, id, left, wide)
        visibility = if (id.isEmpty()) GONE else VISIBLE
        updateMap()
    }

    fun updateMap() {
        val id = if (ticket == Link.mouseTicket) ticket else ""
        val next = if (id.isEmpty()) null else Link.mousePosition
        val windows = if (next == null) emptyList() else Link.mouseWindows
        if (point?.width != next?.width || point?.height != next?.height) requestLayout()
        point = next
        map.bind(id, next, windows)
        map.visibility = if (next == null) GONE else VISIBLE
        syncVideo()
        if (next != null) {
            val size = "${next.width} × ${next.height}"
            val label = if (windows.isEmpty()) size else "$size  ·  ${windows.count { it.kind != "bar" }} 个窗口"
            if (caption.text != label) caption.text = label
        }
    }

    private fun canShowVideo(): Boolean = wide && activity.mouseLandscape && width > height && height > 0 &&
        isAttachedToWindow && isHardwareAccelerated && video.isShown && videoArea != null &&
        windowVisibility == VISIBLE &&
        hasWindowFocus() && !activity.isFinishing && !activity.isDestroyed &&
        Link.desktopPlatform && ticket.isNotEmpty() && ticket == Link.mouseTicket &&
        point?.valid == true && point == Link.mousePosition

    private fun syncVideo() {
        val current = point
        if (current == null || !canShowVideo()) return detachVideo()
        videoAttached = true
        DesktopStream.attach(video, ticket, current)
    }

    private fun detachVideo() {
        if (!videoAttached) return
        videoAttached = false
        DesktopStream.detach(video)
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus) syncVideo() else detachVideo()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) syncVideo() else detachVideo()
    }

    override fun onDetachedFromWindow() {
        detachVideo()
        super.onDetachedFromWindow()
    }

    private fun measureChildAt(view: View, area: MouseBounds?) {
        view.visibility = if (area == null) GONE else VISIBLE
        if (area != null) view.measure(MeasureSpec.makeMeasureSpec(area.width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(area.height, MeasureSpec.EXACTLY))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        areas = mouseAreas(w, h, resources.displayMetrics.heightPixels, density, layout,
            point, activity.phoneSender, wide, left, edges)
        pad.originalHeight = areas.originalHeight
        map.hideCaption = wide || areas.caption != null
        videoArea = if (wide) desktopVideoBounds(areas.display, point) else null
        measureChildAt(video, videoArea)
        measureChildAt(map, areas.display.takeIf { point != null })
        measureChildAt(pad, areas.pad)
        measureChildAt(rotate, areas.rotate)
        measureChildAt(caption, areas.caption)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        if (changed) cancel()
        fun place(view: View, area: MouseBounds?) {
            if (area != null && view.visibility == VISIBLE)
                view.layout(area.x, area.y, area.x + area.width, area.y + area.height)
        }
        place(video, videoArea)
        place(map, areas.display)
        place(pad, areas.pad)
        place(rotate, areas.rotate)
        place(caption, areas.caption)
        syncVideo()
    }

    private inner class RotateControl : View(activity) {
        private val touch = ToolbarTouch(ViewConfiguration.get(context).scaledTouchSlop)

        fun cancelTouch() {
            touch.cancel()
            cancelPendingInputEvents()
            isPressed = false
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> touch.down(event.x, event.y, isEnabled)
                MotionEvent.ACTION_CANCEL -> cancelTouch()
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    if (!touch.accepts(event.x, event.y, event.actionMasked == MotionEvent.ACTION_UP) ||
                        Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0) {
                        cancelTouch()
                        return false
                    }
                }
            }
            return super.dispatchTouchEvent(event)
        }

        private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xff1763d9.toInt()
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            strokeWidth = 1.7f
            textSize = 13f
            isFakeBoldText = true
        }
        private val arrow = Path().apply {
            moveTo(-11f, -6f)
            quadTo(-10f, -11f, -4f, -11f)
            lineTo(1f, -11f)
            moveTo(-2f, -14f)
            lineTo(1f, -11f)
            lineTo(-2f, -8f)
        }

        init {
            isFocusable = true
            background = RippleDrawable(ColorStateList.valueOf(0x261763d9),
                null, GradientDrawable().apply { setColor(0xffffffff.toInt()); cornerRadius = density * 13f })
            setOnClickListener {
                if (ticket.isNotEmpty() && ticket == Link.mouseTicket && hasWindowFocus()) {
                    if (Options.haptic) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    cancel()
                    activity.toggleMouseOrientation()
                }
            }
        }

        override fun onDraw(canvas: Canvas) {
            val full = !wide && width >= 60 * density
            val scale = minOf(density, height / 36f, width / if (full) 67f else 36f)
            canvas.translate(width / 2f, height / 2f)
            canvas.scale(scale, scale)
            ink.style = Paint.Style.FILL
            ink.color = 0xffe6efff.toInt()
            val radius = if (full) 33f else 18f
            canvas.drawRoundRect(-radius, -17f, radius, 17f, 11f, 11f, ink)
            ink.color = 0xff1763d9.toInt()
            if (full) canvas.drawText("横屏", 0f, 4.5f, ink)
            canvas.translate(if (full) -15f else 0f, 1f)
            if (wide) canvas.rotate(-90f)
            ink.style = Paint.Style.STROKE
            canvas.drawRoundRect(-9f, -4f, 9f, 7f, 2f, 2f, ink)
            canvas.drawPoint(6f, 1.5f, ink)
            canvas.drawPath(arrow, ink)
        }
    }
}
