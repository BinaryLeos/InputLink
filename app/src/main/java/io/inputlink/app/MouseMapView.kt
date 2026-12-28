package io.inputlink.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.roundToInt

/** Fill the receiver's long axis. Constrain the other axis to the space above the pad. */
internal class MouseMapFrame(w: Int, h: Int, private val columns: Int, private val rows: Int) {
    val width = if (columns > rows) w else (h * (columns.toDouble() / rows)).roundToInt().coerceIn(1, w)
    val height = if (rows > columns) h else (w * (rows.toDouble() / columns)).roundToInt().coerceIn(1, h)
    val left = (w - width) / 2f
    val top = (h - height) / 2f
    val right = left + width
    val bottom = top + height
    val label = "$columns × $rows"

    fun contains(x: Float, y: Float) = x >= left && x < right && y >= top && y < bottom

    // Both endpoints must be reachable, even if the receiver has more pixels than the map.
    private fun pixel(offset: Float, span: Int, count: Int) = when {
        offset < 1f -> 0
        offset >= span - 1f -> count - 1
        else -> (offset / span * (count - 1)).roundToInt()
    }

    fun column(x: Float) = pixel(x - left, width, columns)
    fun row(y: Float) = pixel(y - top, height, rows)
    fun cursorX(column: Int) = left + minOf(width - 1f, column.toFloat() / (columns - 1) * width)
    fun cursorY(row: Int) = top + minOf(height - 1f, row.toFloat() / (rows - 1) * height)
}

internal class MouseMapGesture(private val send: (String, String, Int, Int) -> Boolean) {
    private var ticket = ""
    private var lastX = -1
    private var lastY = -1
    var position: MousePosition? = null
        private set
    var frame: MouseMapFrame? = null
        private set
    var pointer = -1
        private set

    fun bind(id: String, next: MousePosition?, width: Int, height: Int) {
        val current = next?.takeIf { id.isNotEmpty() && it.valid }
        val dimensionsChanged = current?.width != position?.width || current?.height != position?.height
        if (id != ticket) cancel()
        ticket = id
        position = current
        if (dimensionsChanged) resize(width, height)
    }

    fun resize(width: Int, height: Int) {
        cancel()
        frame = position?.takeIf { width > 0 && height > 0 }?.let {
            MouseMapFrame(width, height, it.width, it.height)
        }
    }

    fun cancel() {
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
        lastX = column
        lastY = row
        if (!send(ticket, "position", column, row)) cancel()
    }

    fun up(id: Int, x: Float, y: Float) {
        if (id != pointer) return
        move(id, x, y)
        cancel()
    }
}

@SuppressLint("ViewConstructor")
internal class MouseMapView(
    context: Context, send: (String, String, Int, Int) -> Boolean
) : View(context) {
    private val gesture = MouseMapGesture(send)
    private val density = resources.displayMetrics.density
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
        info.contentDescription = "模拟显示器，${map.label}"
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, "定位到屏幕中心"))
    }

    fun bind(ticket: String, position: MousePosition?) {
        val previous = gesture.position
        gesture.bind(ticket, position, width, height)
        isEnabled = gesture.position != null
        if (previous?.width != position?.width || previous?.height != position?.height) requestLayout()
        if (previous != gesture.position) invalidate()
    }

    fun cancel() = gesture.cancel()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        gesture.resize(w, h)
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
                if (i < 0) cancel() else gesture.move(id, event.getX(i), event.getY(i))
            }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val i = event.actionIndex
                if (event.getPointerId(i) == id) gesture.up(id, event.getX(i), event.getY(i))
                else if (event.actionMasked == MotionEvent.ACTION_UP) cancel()
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> cancel()
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val map = gesture.frame ?: return
        val actual = gesture.position ?: return
        val inset = density / 2
        val radius = density * 5
        paint.style = Paint.Style.FILL
        paint.color = 0xfffafdff.toInt()
        canvas.drawRoundRect(map.left, map.top, map.right, map.bottom, radius, radius, paint)
        paint.style = Paint.Style.STROKE
        paint.color = 0xff96afcd.toInt()
        paint.strokeWidth = density
        canvas.drawRoundRect(map.left + inset, map.top + inset, map.right - inset, map.bottom - inset,
            radius, radius, paint)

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

        val x = map.cursorX(actual.x)
        val y = map.cursorY(actual.y)
        paint.style = Paint.Style.FILL
        paint.color = 0xff5e718a.toInt()
        paint.textSize = minOf(font, map.height / 4f, map.width / 9f)
        val margin = paint.textSize * .8f
        val scale = minOf(.72f * density, map.width / 48f, map.height / 64f)
        val nearLabel = x < map.left + margin + paint.measureText(map.label) + 24 * scale &&
            y < map.top + margin + paint.fontSpacing + 32 * scale
        val labelY = if (nearLabel) map.bottom - margin - paint.descent()
            else map.top + margin - paint.ascent()
        canvas.drawText(map.label, map.left + margin, labelY, paint)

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
}
