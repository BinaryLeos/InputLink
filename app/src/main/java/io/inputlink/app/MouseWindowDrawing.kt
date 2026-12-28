package io.inputlink.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader

internal data class MouseWindowBox(
    val kind: String, val left: Float, val top: Float, val right: Float, val bottom: Float
) {
    val width get() = right - left
    val height get() = bottom - top
    val horizontal get() = width >= height
}

/** Preserve the receiver's stacking order. Only the resolution label avoids edge bars. */
internal class MouseDesktop(val map: MouseMapFrame, val source: List<MouseWindow>) {
    val layers = source.map(map::project)
    val countLabel = "${source.count { it.kind != "bar" }} 个窗口"
    val caption = "${map.label}  ·  $countLabel"
    var labelLeft = map.left
        private set
    var labelRight = map.right
        private set
    var labelTop = map.top
        private set
    var labelBottom = map.bottom
        private set

    init {
        for (bar in layers) {
            if (bar.kind != "bar") continue
            if (bar.horizontal && bar.height <= map.height / 4f) {
                if (bar.top == map.top) labelTop = maxOf(labelTop, bar.bottom)
                if (bar.bottom == map.bottom) labelBottom = minOf(labelBottom, bar.top)
            } else if (!bar.horizontal && bar.width <= map.width / 4f) {
                if (bar.left == map.left) labelLeft = maxOf(labelLeft, bar.right)
                if (bar.right == map.right) labelRight = minOf(labelRight, bar.left)
            }
        }
    }
}

/** Cache the projection and brushes while the pointer moves over an unchanged desktop. */
internal class MouseWindowDrawing(private val density: Float) {
    private val outline = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val layers = mutableListOf<Layer>()
    private val images = MouseIconPool(::IconImage)
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val icons = mutableListOf<Glyph>()

    fun prepare(desktop: MouseDesktop?, newTicket: Boolean = false) {
        layers.clear()
        icons.clear()
        outline.rewind()
        val spots = desktop?.let { current ->
            current.layers.indices.map { current.iconSpots(it, density) }
        }.orEmpty()
        val cache = images.prepare(spots, newTicket)
        val map = desktop?.map ?: return
        outline.addRoundRect(map.left, map.top, map.right, map.bottom,
            density * 5, density * 5, Path.Direction.CW)
        for ((i, box) in desktop.layers.withIndex()) {
            if (box.width <= 0 || box.height <= 0) continue
            val layer = Layer(box, desktop.layers.lastIndex - i)
            layers += layer
            for (spot in spots[i]) {
                val image = cache.getValue(spot.icon.key)
                if (image.plate == 0) continue
                val glyph = Glyph(spot, image, box.kind == "bar")
                icons += glyph
                layer.glyphs += glyph
            }
        }
    }

    fun countIcons(left: Float, top: Float, right: Float, bottom: Float) =
        icons.count { it.bounds.intersects(left, top, right, bottom) }

    fun draw(canvas: Canvas) {
        canvas.save()
        canvas.clipPath(outline)
        for (layer in layers) layer.draw(canvas)
        canvas.restore()
    }

    private inner class Layer(private val box: MouseWindowBox, depth: Int) {
        val glyphs = mutableListOf<Glyph>()
        private val active = box.kind == "active"
        private val bar = box.kind == "bar"
        private val extent = minOf(box.width, box.height)
        private val line = minOf(extent / 2, density * if (active) 1.35f else .75f)
        private val radius = if (bar) 0f else minOf(4.5f * density, extent / 8)
        private val edge = when {
            active -> 0xff3278d7.toInt()
            bar -> 0xff6b87aa.toInt()
            else -> 0xff91aaca.toInt()
        }
        private val fill: LinearGradient

        init {
            val shade = depth.coerceAtMost(5) * 0x030201
            val start = when {
                active -> 0xffc8e1ff.toInt()
                bar -> 0xff9fb8d5.toInt()
                else -> 0xffd6e4f4.toInt() - shade
            }
            val end = when {
                active -> 0xfff4f9ff.toInt()
                bar -> 0xff809dbf.toInt()
                else -> 0xffe7eff9.toInt() - shade
            }
            val across = bar && !box.horizontal
            val reach = if (bar) extent else minOf(20 * density, box.height * .35f)
            fill = LinearGradient(box.left, box.top, if (across) box.right else box.left,
                if (across) box.top else box.top + reach, start, end, Shader.TileMode.CLAMP)
        }

        fun draw(canvas: Canvas) {
            paint.style = Paint.Style.FILL
            paint.shader = fill
            canvas.drawRoundRect(box.left, box.top, box.right, box.bottom, radius, radius, paint)
            paint.shader = null
            paint.color = edge
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = line
            val inset = line / 2
            val corner = (radius - inset).coerceAtLeast(0f)
            canvas.drawRoundRect(box.left + inset, box.top + inset, box.right - inset, box.bottom - inset,
                corner, corner, paint)
            for (glyph in glyphs) glyph.draw(canvas)
        }
    }

    private class IconImage(icon: MouseIcon) {
        val bitmap: Bitmap
        val plate: Int

        init {
            val pixels = icon.pixels()
            plate = mouseIconPlate(pixels)
            bitmap = Bitmap.createBitmap(pixels, MouseIcon.SIDE, MouseIcon.SIDE, Bitmap.Config.ARGB_8888)
        }
    }

    private inner class Glyph(spot: MouseIconSpot, private val image: IconImage, bar: Boolean) {
        val bounds = RectF(spot.left, spot.top, spot.right, spot.bottom)
        private val corner = spot.size * .22f
        private val padding = spot.size * if (bar) .045f else .10f
        private val content = RectF(bounds).apply { inset(padding, padding) }

        fun draw(canvas: Canvas) {
            paint.style = Paint.Style.FILL
            paint.color = image.plate
            canvas.drawRoundRect(bounds, corner, corner, paint)
            canvas.drawBitmap(image.bitmap, null, content, bitmapPaint)
        }
    }
}
