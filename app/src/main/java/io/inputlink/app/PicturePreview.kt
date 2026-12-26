package io.inputlink.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

private fun View.dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()

// Attachments above the composer are not caret stops. Keep them outside the
// Editable and preserve scroll position across cursor and selection echoes.
@SuppressLint("ViewConstructor") // Built only by RemotePanel with a live preview callback.
internal class PictureStrip(context: Context, private val open: (Bitmap) -> Unit) : HorizontalScrollView(context) {
    private val row = LinearLayout(context)
    private var displayed = emptyList<Bitmap>()

    init {
        visibility = GONE
        isSaveEnabled = false
        isFocusable = false
        isHorizontalScrollBarEnabled = false
        addView(row, WRAP_CONTENT, MATCH_PARENT)
    }

    fun bind(images: List<Bitmap>) {
        if (displayed == images) return
        displayed = images.toList()
        row.removeAllViews()
        visibility = if (images.isEmpty()) GONE else VISIBLE
        scrollTo(0, 0)
        for ((index, image) in images.withIndex()) {
            val tile = ImageView(context).apply {
                contentDescription = "查看第${index + 1}张附件图片"
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageBitmap(image)
                background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(0xfff1f6ff.toInt())
                    setStroke(dp(1), 0xffd6e0ed.toInt())
                }
                setPadding(dp(4), dp(4), dp(4), dp(4))
                setOnClickListener { open(image) }
                isFocusable = false
            }
            row.addView(tile, LinearLayout.LayoutParams(dp(68), MATCH_PARENT).apply {
                marginEnd = dp(8)
                bottomMargin = dp(6)
            })
        }
    }
}

// This modal window overlays the keyboard without becoming an input target.
// The panel owns its lifetime and dismisses it when the draft loses this image.
internal class PicturePreview(activity: Activity, val position: Int?, val bitmap: Bitmap) :
    Dialog(activity, android.R.style.Theme_Material_NoActionBar) {
    init {
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE or
            WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xff101722.toInt())
            isSaveEnabled = false
            if (Build.VERSION.SDK_INT >= 30) {
                window?.setDecorFitsSystemWindows(false)
                setOnApplyWindowInsetsListener { view, insets ->
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                    insets
                }
            } else fitsSystemWindows = true
        }
        val header = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(18), 0, dp(4), 0)
            addView(TextView(context).apply {
                text = "图片预览"
                textSize = 17f
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(TextView(context).apply {
                text = "关闭"
                textSize = 16f
                gravity = Gravity.CENTER
                setTextColor(0xffb8d4ff.toInt())
                isFocusable = true
                setOnClickListener { dismiss() }
            }, dp(68), MATCH_PARENT)
        }
        root.addView(header, MATCH_PARENT, root.dp(52))
        root.addView(ZoomPicture(context, bitmap).apply {
            contentDescription = "图片预览，点按关闭"
            setOnClickListener { dismiss() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(TextView(context).apply {
            text = "双击或双指缩放，拖动查看"
            setTextColor(0xffbbc8db.toInt())
            gravity = Gravity.CENTER
            textSize = 13f
        }, MATCH_PARENT, root.dp(48))
        setContentView(root)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus && isShowing) dismiss()
    }
}

@SuppressLint("ViewConstructor") // Runtime-only bitmap, never inflated from XML.
private class ZoomPicture(context: Context, private val image: Bitmap) : View(context) {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bounds = RectF()
    private var fit = 1f
    private var zoom = 1f
    private var dx = 0f
    private var dy = 0f

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoomAt(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent) = true
        override fun onSingleTapConfirmed(event: MotionEvent) = performClick()

        override fun onDoubleTap(event: MotionEvent): Boolean {
            zoomAt(if (zoom > 1f) 1f else 2.5f, event.x, event.y)
            return true
        }

        override fun onScroll(first: MotionEvent?, event: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            if (zoom > 1f && !pinch.isInProgress && event.pointerCount == 1) {
                dx -= distanceX
                dy -= distanceY
                place()
            }
            return true
        }
    })

    // GestureDetector delays performClick() until a double tap is ruled out.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        gestures.onTouchEvent(event)
        return true
    }

    private fun zoomAt(factor: Float, focusX: Float, focusY: Float) {
        if (!factor.isFinite()) return
        val next = factor.coerceIn(1f, 6f)
        dx += (focusX - width / 2f - dx) * (1f - next / zoom)
        dy += (focusY - height / 2f - dy) * (1f - next / zoom)
        zoom = next
        place()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        fit = minOf(w.toFloat() / image.width, h.toFloat() / image.height)
        zoom = 1f
        place()
    }

    private fun place() {
        val w = image.width * fit * zoom
        val h = image.height * fit * zoom
        val limitX = maxOf(0f, (w - width) / 2f)
        val limitY = maxOf(0f, (h - height) / 2f)
        dx = dx.coerceIn(-limitX, limitX)
        dy = dy.coerceIn(-limitY, limitY)
        bounds.set(0f, 0f, w, h)
        bounds.offset((width - w) / 2f + dx, (height - h) / 2f + dy)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) = canvas.drawBitmap(image, null, bounds, paint)
}
