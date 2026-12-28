package io.inputlink.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.os.Build
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.abs

/** Fit one physical display into the available space, including when the phone is wider. */
internal class MouseMapFrame(w: Int, h: Int, private val columns: Int, private val rows: Int) {
    private val scale = minOf(w.toDouble() / columns, h.toDouble() / rows)
    val width = (columns * scale).toFloat()
    val height = (rows * scale).toFloat()
    val left = (w - width) / 2f
    val top = (h - height) / 2f
    val right = left + width
    val bottom = top + height
    val label = "$columns × $rows"

    fun contains(x: Float, y: Float) = x >= left && x < right && y >= top && y < bottom

    // Use receiver pixel cells for both hit-testing and drawing. Keep both
    // outermost pixels reachable when several cells fit under one phone pixel.
    private fun pixel(value: Float, start: Float, end: Float, count: Int): Int {
        val extent = end - start
        val edge = minOf(1f, extent / 3)
        if (value < start + edge) return 0
        if (value >= end - edge) return count - 1
        val fromCentre = value - (start + end) / 2f
        return (count * .5f + fromCentre * count / extent).toInt().coerceIn(0, count - 1)
    }

    fun column(x: Float) = pixel(x, left, right, columns)
    fun row(y: Float) = pixel(y, top, bottom, rows)
    fun cursorX(column: Int) = minOf(left + (column + .5f) / columns * width, Math.nextDown(right))
    fun cursorY(row: Int) = minOf(top + (row + .5f) / rows * height, Math.nextDown(bottom))

    // Window bounds are edges between pixels. The exclusive end can reach the far border.
    fun project(window: MouseWindow) = MouseWindowBox(window.kind,
        left + window.left.toFloat() / columns * width, top + window.top.toFloat() / rows * height,
        left + window.right.toFloat() / columns * width, top + window.bottom.toFloat() / rows * height)

    fun projectButton(item: MouseBarItem) = MouseWindowBox("bar",
        left + item.left.toFloat() / columns * width, top + item.top.toFloat() / rows * height,
        left + item.right.toFloat() / columns * width, top + item.bottom.toFloat() / rows * height)
}

internal class MouseMapGesture(private val send: (String, String, Int, Int) -> Boolean) {
    private var ticket = ""
    private var lastX = -1
    private var lastY = -1
    private var dragging = false
    var position: MousePosition? = null
        private set
    var frame: MouseMapFrame? = null
        private set
    var pointer = -1
        private set
    private var source = emptyList<MouseWindow>()
    var desktop: MouseDesktop? = null
        private set

    fun bind(id: String, next: MousePosition?, width: Int, height: Int, windows: List<MouseWindow> = emptyList()): Boolean {
        val current = next?.takeIf { id.isNotEmpty() && it.valid }
        val dimensionsChanged = current?.width != position?.width || current?.height != position?.height
        val layout = if (current == null) emptyList() else windows
        val newTicket = id != ticket
        val layoutChanged = newTicket || source != layout
        if (layoutChanged) source = layout.toList()
        if (newTicket) cancel()
        ticket = id
        position = current
        if (dimensionsChanged) resize(width, height)
        else if (layoutChanged) projectWindows()
        return newTicket
    }

    private fun projectWindows() {
        desktop = frame?.takeIf { source.isNotEmpty() }?.let { MouseDesktop(it, source) }
    }

    fun resize(width: Int, height: Int) {
        frame = position?.takeIf { width > 0 && height > 0 }?.let {
            MouseMapFrame(width, height, it.width, it.height)
        }
        // A held drag may cross onto a different monitor under the same mouse ticket.
        // Never subtract coordinates measured on two different displays.
        if (dragging && frame != null) {
            lastX = -1
            lastY = -1
        } else cancel()
        projectWindows()
    }

    fun setDragMode(held: Boolean) {
        if (held == dragging) return
        dragging = held
        // Reuse the current contact as the anchor. On release, the same
        // finger must not immediately issue a fresh absolute position.
        if (!held) finishStroke()
    }

    fun cancel() {
        dragging = false
        finishStroke()
    }

    fun finishStroke() {
        pointer = -1
        lastX = -1
        lastY = -1
    }

    fun down(id: Int, x: Float, y: Float): Boolean {
        if (id < 0 || pointer >= 0 || frame?.contains(x, y) != true) return false
        pointer = id
        move(id, x, y)
        return pointer == id
    }

    fun move(id: Int, x: Float, y: Float) {
        val map = frame ?: return
        if (pointer < 0 || id != pointer) return
        if (!x.isFinite() || !y.isFinite()) return cancel()
        val column = map.column(x)
        val row = map.row(y)
        if (column == lastX && row == lastY) return
        val anchored = lastX >= 0
        var dx = column - lastX
        var dy = row - lastY
        lastX = column
        lastY = row
        if (!dragging) {
            if (!send(ticket, "position", column, row)) cancel()
            return
        }
        if (!anchored) return
        // Consecutive projected positions retain subpixel movements. Split
        // a large 5K+ display sweep into legal relative frames without loss.
        val parts = (maxOf(abs(dx), abs(dy)) + 4095) / 4096
        for (remaining in parts downTo 1) {
            val xStep = dx / remaining
            val yStep = dy / remaining
            if (!dragging || pointer != id) return
            if (!send(ticket, "move", xStep, yStep)) return cancel()
            dx -= xStep
            dy -= yStep
        }
    }

    fun up(id: Int, x: Float, y: Float) {
        if (id != pointer) return
        move(id, x, y)
        finishStroke()
    }
}

@SuppressLint("ViewConstructor")
internal class MouseMapView(
    context: Context, send: (String, String, Int, Int) -> Boolean
) : View(context) {
    private val gesture = MouseMapGesture(send)
    var videoVisible = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    var hideCaption = false
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }
    private val density = resources.displayMetrics.density
    private val desktopDrawing = MouseWindowDrawing(density)
    private val font = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeJoin = Paint.Join.ROUND }
    private val arrow = Path().apply {
        moveTo(0f, 0f)
        lineTo(22f, 15f)
        lineTo(13f, 16f)
        lineTo(19f, 27f)
        lineTo(14f, 30f)
        lineTo(8f, 19f)
        lineTo(1f, 26f)
        close()
    }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setOnClickListener {
            if (isEnabled && isShown && hasWindowFocus() && gesture.down(Int.MAX_VALUE, width / 2f, height / 2f))
                gesture.cancel()
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        val map = gesture.frame ?: return
        info.contentDescription = "模拟显示器，${gesture.desktop?.caption ?: map.label}"
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "定位到屏幕中心"))
    }

    fun bind(ticket: String, position: MousePosition?, windows: List<MouseWindow> = emptyList()) {
        val previous = gesture.position
        val before = gesture.desktop
        val newTicket = gesture.bind(ticket, position, width, height, windows)
        isEnabled = gesture.position != null
        if (previous?.width != position?.width || previous?.height != position?.height) requestLayout()
        if (before !== gesture.desktop || newTicket) desktopDrawing.prepare(gesture.desktop, newTicket)
        if (previous != gesture.position || before !== gesture.desktop) invalidate()
    }

    fun cancel() = gesture.cancel()
    fun setDragMode(held: Boolean) = gesture.setDragMode(held)

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        gesture.resize(w, h)
        desktopDrawing.prepare(gesture.desktop)
    }

    override fun onDetachedFromWindow() {
        cancel()
        super.onDetachedFromWindow()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancel()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || !isShown || !hasWindowFocus()) {
            cancel()
            return false
        }
        val id = gesture.pointer
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return gesture.down(event.getPointerId(0), event.x, event.y)
            MotionEvent.ACTION_MOVE -> if (id >= 0) {
                val i = event.findPointerIndex(id)
                if (i < 0) gesture.finishStroke() else gesture.move(id, event.getX(i), event.getY(i))
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val i = event.actionIndex
                val cancelled = Build.VERSION.SDK_INT >= 33 && event.flags and MotionEvent.FLAG_CANCELED != 0
                if (event.getPointerId(i) == id && !cancelled) gesture.up(id, event.getX(i), event.getY(i))
                else if (event.getPointerId(i) == id || event.actionMasked == MotionEvent.ACTION_UP)
                    gesture.finishStroke()
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> gesture.finishStroke()
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val map = gesture.frame ?: return
        val actual = gesture.position ?: return
        val desktop = gesture.desktop
        if (!videoVisible) drawMap(canvas, map, desktop)
        // MediaProjection already includes the receiver's accessibility cursor.
        // Windows captures the desktop without its pointer, so it still needs our overlay.
        else if (Link.keyPlatform == "android") return

        val x = map.cursorX(actual.x)
        val y = map.cursorY(actual.y)
        val scale = minOf(.72f * density, map.width / 48f, map.height / 64f)
        if (!hideCaption) drawCaption(canvas, map, desktop, x, y, scale)

        // Keep the tip on the reported pixel, including at the two far edges.
        canvas.translate(x, y)
        canvas.scale(if (x + 24 * scale > map.right) -scale else scale,
            if (y + 32 * scale > map.bottom) -scale else scale)
        paint.style = Paint.Style.STROKE
        paint.color = Color.WHITE
        paint.strokeWidth = 3.5f
        canvas.drawPath(arrow, paint)
        paint.style = Paint.Style.FILL
        paint.color = 0xff1055bf.toInt()
        canvas.drawPath(arrow, paint)
    }

    private fun drawMap(canvas: Canvas, map: MouseMapFrame, desktop: MouseDesktop?) {
        val inset = density / 2
        val radius = density * 5
        paint.style = Paint.Style.FILL
        paint.color = if (desktop == null) 0xfffafdff.toInt() else 0xffedf4fc.toInt()
        canvas.drawRoundRect(map.left, map.top, map.right, map.bottom, radius, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = density

        // Quarter marks give the user reference points without a screen capture.
        if (minOf(map.width, map.height) >= 112 * density) {
            paint.color = 0xffcedded.toInt()
            val tick = 3 * density
            for (i in 1..3) for (j in 1..3) {
                val u = map.left + map.width * i / 4f
                val v = map.top + map.height * j / 4f
                canvas.drawLine(u - tick, v, u + tick, v, paint)
                canvas.drawLine(u, v - tick, u, v + tick, paint)
            }
        }
        if (desktop != null) desktopDrawing.draw(canvas)
        paint.color = if (desktop == null) 0xff96afcd.toInt() else 0x665679a7
        canvas.drawRoundRect(map.left + inset, map.top + inset, map.right - inset, map.bottom - inset,
            radius, radius, paint)
    }

    private fun drawCaption(canvas: Canvas, map: MouseMapFrame, desktop: MouseDesktop?,
                            x: Float, y: Float, scale: Float) {
        val caption = desktop?.caption ?: map.label
        paint.style = Paint.Style.FILL
        paint.color = 0xff506880.toInt()
        paint.textSize = font
        // Use spare space outside the display first so the label doesn't cover a window.
        if (map.top >= paint.fontSpacing && paint.measureText(caption) < width) {
            canvas.drawText(caption, (width - paint.measureText(caption)) / 2,
                (map.top - paint.ascent() - paint.descent()) / 2, paint)
            return
        }
        if (map.left >= maxOf(paint.measureText(map.label),
                paint.measureText(desktop?.countLabel.orEmpty())) + font && height >= paint.fontSpacing * 3) {
            val middle = (height - paint.ascent() - paint.descent()) / 2
            val offset = if (desktop == null) 0f else paint.fontSpacing * .62f
            canvas.drawText(map.label, (map.left - paint.measureText(map.label)) / 2,
                middle - offset, paint)
            if (desktop != null) canvas.drawText(desktop.countLabel,
                (map.left - paint.measureText(desktop.countLabel)) / 2, middle + offset, paint)
            return
        }
        val labelLeft = desktop?.labelLeft ?: map.left
        val labelRight = desktop?.labelRight ?: map.right
        val labelTop = desktop?.labelTop ?: map.top
        val labelBottom = desktop?.labelBottom ?: map.bottom
        paint.textSize = minOf(font, (labelBottom - labelTop) / 4f,
            font * (labelRight - labelLeft) / (paint.measureText(caption) + 1.6f * font))
        val margin = paint.textSize * .8f
        val textWidth = paint.measureText(caption)
        val ascent = paint.ascent()
        val descent = paint.descent()
        var labelX = labelLeft + margin
        var labelY = labelTop + margin - ascent
        var best = Int.MAX_VALUE
        for (corner in 0..3) {
            val left = if (corner < 2) labelLeft + margin else labelRight - margin - textWidth
            val baseline = if (corner % 2 == 0) labelTop + margin - ascent else labelBottom - margin - descent
            val nearCursor = x >= left - 24 * scale && x < left + textWidth + 24 * scale &&
                y >= baseline + ascent - 32 * scale && y < baseline + descent + 32 * scale
            val hits = desktopDrawing.countIcons(left, baseline + ascent, left + textWidth, baseline + descent)
            val cost = 2 * hits + if (nearCursor) 1 else 0
            if (cost < best) {
                labelX = left
                labelY = baseline
                best = cost
                if (cost == 0) break
            }
        }
        if (desktop != null) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = density * 2
            paint.color = 0xe6ffffff.toInt()
            canvas.drawText(caption, labelX, labelY, paint)
        }
        paint.style = Paint.Style.FILL
        paint.color = 0xff506880.toInt()
        canvas.drawText(caption, labelX, labelY, paint)
    }
}
