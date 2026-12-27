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
internal class PictureStrip(context: Context, private val open: (Int, Bitmap) -> Unit) : HorizontalScrollView(context) {
    private val row = LinearLayout(context)
    private val stride = dp(76)
    private var displayed = emptyList<Bitmap>()
    private var page: StripPage? = null
    private var touching = false
    private var dragStart: Int? = null
    private var initialOffset: Int? = null
    private var requested: StripSlot? = null
    private val release = Runnable { requested = null }
    private val settle = Runnable {
        if (touching || width <= 0) return@Runnable
        val from = dragStart ?: return@Runnable
        dragStart = null
        page?.afterDrag(from, scrollX, width, stride)?.let(::load)
    }

    init {
        visibility = GONE
        isSaveEnabled = false
        isFocusable = false
        layoutDirection = LAYOUT_DIRECTION_LTR
        isHorizontalScrollBarEnabled = true
        overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
        addView(row, WRAP_CONTENT, MATCH_PARENT)
    }

    private fun load(slot: StripSlot) {
        if (!isAttachedToWindow || !hasWindowFocus() || requested == slot ||
            page?.canRequest(slot) != true || !Link.requestPage(slot)) return
        requested = slot
        removeCallbacks(release)
        postDelayed(release, 1500)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touching = true
                dragStart = scrollX
                removeCallbacks(settle)
            }
            MotionEvent.ACTION_CANCEL -> {
                touching = false
                dragStart = null
                removeCallbacks(settle)
            }
            MotionEvent.ACTION_UP -> {
                touching = false
                removeCallbacks(settle)
                if (dragStart != null) postDelayed(settle, 130)
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onScrollChanged(x: Int, y: Int, oldX: Int, oldY: Int) {
        super.onScrollChanged(x, y, oldX, oldY)
        if (x == oldX || page == null || dragStart == null) return
        removeCallbacks(settle)
        if (!touching) postDelayed(settle, 130)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        initialOffset?.let {
            initialOffset = null
            if (!touching) scrollTo(it, 0)
        }
    }

    override fun onDetachedFromWindow() {
        stopPaging()
        super.onDetachedFromWindow()
    }

    private fun stopPaging() {
        dragStart = null
        touching = false
        requested = null
        removeCallbacks(settle)
        removeCallbacks(release)
    }

    // Keep the scroll container and its child widths stable across new
    // JPEGs. The list index addresses the current frame only. Never turn
    // a tap on a missing cell into a deferred tap on a different photo.
    fun bind(images: List<Bitmap>, next: StripPage? = null) {
        if (displayed == images && page === next) return
        if (next?.id != page?.id || next == null && images.isEmpty()) stopPaging()
        val total = next?.total ?: images.size
        if (row.childCount == 0 || total == 0) initialOffset = (next?.indices?.firstOrNull() ?: 0) * stride
        displayed = images.toList()
        page = next
        if (requested?.let { next?.canRequest(it) } != true) requested = null
        visibility = if (total == 0) GONE else VISIBLE
        if (row.childCount > total) row.removeViews(total, row.childCount - total)
        for (at in 0 until total) {
            val index = next?.row(at) ?: at
            val image = images.getOrNull(index)
            val current = row.getChildAt(at)
            val tile = when {
                image != null -> (current as? ImageView ?: ImageView(context)).apply {
                    contentDescription = "查看第${at + 1}张附件图片"
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    if (drawable == null || tag !== image) setImageBitmap(image)
                    tag = image
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                    setOnClickListener { open(index, image) }
                }
                else -> (current as? TextView ?: TextView(context)).apply {
                    text = context.getString(R.string.pinned_load_number, at + 1)
                    gravity = Gravity.CENTER
                    setTextColor(0xff3866a8.toInt())
                    textSize = 12f
                    contentDescription = "加载第${at + 1}张附件图片"
                    val slot = StripSlot(requireNotNull(next).id, total, at)
                    setOnClickListener { load(slot) }
                }
            }
            if (current !== tile) {
                if (current != null) row.removeViewAt(at)
                tile.background = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(0xfff1f6ff.toInt())
                    setStroke(dp(1), 0xffd6e0ed.toInt())
                }
                tile.isFocusable = false
                row.addView(tile, at, LinearLayout.LayoutParams(dp(68), MATCH_PARENT).apply {
                    marginEnd = stride - width
                    bottomMargin = dp(6)
                })
            }
        }
    }
}

// This modal window overlays the keyboard without becoming an input target.
// The panel owns its lifetime and dismisses it when the draft loses this image.
internal class PicturePreview(
    activity: Activity, val position: Int?, index: Int, bitmap: Bitmap,
    private var access: ImageAccess, local: Bitmap?
) :
    Dialog(activity, android.R.style.Theme_Material_NoActionBar) {
    var index = index
        private set
    var bitmap = bitmap
        private set
    private val title = TextView(context)
    val imageId get() = access.id
    val identified get() = (access.sourceId ?: access.detailId).isNotEmpty()
    val sourceAware get() = access.sourceId != null
    // A transient empty hint must not permit A -> missing -> B in an open viewer.
    private var lastSource = access
    // Once this source had siblings, losing the current action does not
    // establish which occurrence survived. Reopen it with a fresh tap.
    private var sharedSource = hasDuplicate()
    private fun hasDuplicate() = !access.sourceId.isNullOrEmpty() &&
        Link.pinnedImages.indices.count { Link.pictureAccess(null, it).sourceId == access.sourceId } > 1
    fun sameRender(next: ImageAccess) = lastSource.compatibleSource(next) && access.sameRender(next, sharedSource)
    fun sameDetail(next: ImageAccess) = if (sourceAware || access.renderId.isNotEmpty()) sameRender(next)
        else lastSource.compatibleSource(next) && identified && access.detailId == next.detailId && next.renderId.isEmpty()
    var renewing = false
        private set
    private val renewalTimeout = Runnable { if (renewing) dismiss() }
    private val picture = ZoomPicture(context, local ?: bitmap, local != null)
    private val hint = TextView(context)
    private val actions = LinearLayout(context)
    private var detail = local != null
    private var confirming = false
    private var busy = false
    private var diskRead = 0
    private var diskAttempted = false
    // Put confirmation on the opposite side, so a double-tap cannot remove a picture.
    private val left = action { request(confirming) }
    private val right = action {
        confirming = !confirming
        render()
    }

    private fun action(click: () -> Unit) = TextView(context).apply {
        gravity = Gravity.CENTER
        textSize = 16f
        isFocusable = true
        setOnClickListener { if (!busy && isShowing && hasWindowFocus()) click() }
        actions.addView(this, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
    }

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
            addView(title.apply {
                text = if (position == null) context.getString(R.string.pinned_picture_number, (access.strip?.index ?: index) + 1) else "图片预览"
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
        root.addView(picture.apply {
            contentDescription = "图片预览，点按关闭"
            setOnClickListener { dismiss() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        root.addView(hint.apply {
            setTextColor(0xffbbc8db.toInt())
            gravity = Gravity.CENTER
            textSize = 13f
            minimumHeight = dp(44)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }, MATCH_PARENT, WRAP_CONTENT)
        root.addView(actions, MATCH_PARENT, root.dp(52))
        render()
        setContentView(root)
    }

    override fun show() {
        super.show()
        restoreDetail()
    }

    private fun restoreDetail() {
        if (!isShowing || detail || busy || confirming) return
        val jpeg = Link.cachedPicture(position, index)
        if (jpeg != null) return request(remove = false, cached = jpeg)
        if (position != null || diskAttempted || access.diskId.isEmpty() || access.diskConflict) return
        val read = ++diskRead
        if (Link.restorePicture(index, access) { image ->
            if (!isShowing || renewing || read != diskRead) return@restorePicture
            busy = false
            if (!detail && image != null && sameDetail(Link.pictureAccess(null, index))) {
                picture.upgrade(image, true)
                detail = true
            }
            render()
        }) {
            diskAttempted = true
            busy = true
            render("正在读取本机清晰图…")
        }
    }

    fun reindex(next: Int) {
        if (position != null || next == index) return
        index = next
        title.text = context.getString(R.string.pinned_picture_number, (access.strip?.index ?: index) + 1)
        cancelConfirmation()
    }

    // Keep the modal window, never its previous actions, while a verified
    // viewer return reissues the editor ticket. An ordinary blur still closes.
    fun awaitRenewal() {
        diskRead++
        diskAttempted = false
        renewing = true
        confirming = false
        busy = true
        picture.visibility = View.INVISIBLE
        render("正在核对图片…")
        picture.postDelayed(renewalTimeout, 2500)
    }

    fun renewed(next: ImageAccess, nextBitmap: Bitmap, nextIndex: Int) {
        picture.removeCallbacks(renewalTimeout)
        diskRead++
        diskAttempted = false
        renewing = false
        confirming = false
        access = next
        if (next.transfer.isNotEmpty()) lastSource = next
        bitmap = nextBitmap
        busy = false
        reindex(nextIndex)
        picture.visibility = View.VISIBLE
        render()
        // A surviving phone upload can regain its verified binding in the
        // same frame as the new action token. It has no cached desktop JPEG.
        refresh(next, Link.detailPicture(position, index))
    }

    private fun cancelConfirmation() {
        if (!confirming) return
        confirming = false
        render()
    }

    fun refresh(next: ImageAccess, local: Bitmap?) {
        if (!isShowing) return
        if (!sharedSource && hasDuplicate()) sharedSource = true
        if (next != access) {
            if (position == null) title.text = context.getString(R.string.pinned_picture_number,
                (next.strip?.index ?: index) + 1)
            access = next
            if (next.transfer.isNotEmpty()) lastSource = next
            confirming = false
            if (!busy) render()
        }
        if (!detail && local != null) {
            picture.upgrade(local, true)
            detail = true
            if (!busy) render()
        }
        restoreDetail()
    }

    private fun render(message: String? = null) {
        val view = !detail && access.allows(false, position == null)
        val remove = access.allows(true, position == null)
        hint.text = message ?: when {
            confirming -> "仅从电脑草稿移除这张图片，不删除原文件"
            view && position != null -> "将用这张图片替换电脑剪贴板内容，可能保留在剪贴板历史中"
            view -> "查看清晰图时，电脑会短暂打开图片预览"
            detail -> "双击或双指缩放，拖动查看"
            else -> "电脑仅提供缩略图，可双指缩放查看"
        }
        actions.visibility = when {
            busy -> View.INVISIBLE
            view || remove -> View.VISIBLE
            else -> View.GONE
        }
        left.visibility = if (view || confirming) View.VISIBLE else View.INVISIBLE
        left.text = when {
            confirming -> "确认移除"
            position != null -> "复制并查看清晰图"
            else -> "查看清晰图"
        }
        left.setTextColor(if (confirming) 0xffffb9b4.toInt() else 0xffb8d4ff.toInt())
        right.visibility = if (remove) View.VISIBLE else View.GONE
        right.text = if (confirming) "取消" else "移除附件"
        right.setTextColor(if (confirming) 0xffb8d4ff.toInt() else 0xffffb9b4.toInt())
    }

    private fun request(remove: Boolean, cached: ByteArray? = null) {
        // A recycled action token is not permission to act on another source.
        if (sourceAware && !sameDetail(Link.pictureAccess(position, index))) return dismiss()
        busy = true
        confirming = false
        render(when {
            remove -> "正在核对并移除图片…"
            cached != null -> "正在显示清晰图…"
            else -> "正在获取清晰图…"
        })
        Link.pictureActions.request(position, index, imageId, remove, cached) result@ { status, image ->
            if (!isShowing) return@result
            busy = false
            when {
                status == "removed" -> dismiss() // Only the next receiver snapshot may update the strip.
                image != null -> {
                    detail = true
                    picture.upgrade(image, cached != null)
                    render()
                }
                status == "changed" -> render("草稿已变化，请重新打开图片")
                status == "timeout" -> render("电脑未及时响应，请检查草稿")
                remove -> render("未能确认移除，请检查电脑草稿")
                else -> render("暂时无法获取清晰图，可在电脑上查看")
            }
        }
    }

    override fun onStop() {
        diskRead++
        picture.removeCallbacks(renewalTimeout)
        Link.pictureActions.closePreview()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!isShowing) return
        // A transient system overlay is not an Activity pause. The panel
        // still closes immediately on a real pause or a changed target.
        Link.pictureActions.focusChanged(hasFocus)
        if (!hasFocus) cancelConfirmation()
    }
}

@SuppressLint("ViewConstructor") // Runtime-only bitmap, never inflated from XML.
private class ZoomPicture(context: Context, private var image: Bitmap, local: Boolean) : View(context) {
    private var source = if (local) "本机清晰图" else "缩略图"
    private var describeFrame = true
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bounds = RectF()
    private var fit = 1f
    private var zoom = 1f
    private var dx = 0f
    private var dy = 0f

    fun upgrade(next: Bitmap, local: Boolean) {
        source = if (local) "本机清晰图" else "电脑清晰图"
        describeFrame = true
        image = next
        fit = minOf(width.toFloat() / image.width, height.toFloat() / image.height)
        place()
    }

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

    override fun onDraw(canvas: Canvas) {
        canvas.drawBitmap(image, null, bounds, paint)
        // Describe only the bitmap actually drawn. An incoming reply or a
        // hidden action button alone says nothing about the displayed image.
        if (describeFrame && !bounds.isEmpty) {
            describeFrame = false
            contentDescription = "图片预览，$source，${image.width} × ${image.height} 像素，点按关闭"
        }
    }
}
