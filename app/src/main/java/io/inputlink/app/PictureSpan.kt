package io.inputlink.app

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.text.Editable
import android.text.NoCopySpan
import android.text.Selection
import android.text.Spanned
import android.text.style.ReplacementSpan
import java.nio.ByteBuffer
import kotlin.math.ceil
import kotlin.math.roundToInt

// File transfer must succeed even if the optional thumbnail cannot be decoded.
internal fun decodeThumbnail(bytes: ByteArray): Bitmap? = runCatching {
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
        val size = info.size
        val longest = maxOf(size.width, size.height)
        require(longest in 1..32768)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        if (longest > 144) decoder.setTargetSize(
            maxOf(1, 144 * size.width / longest), maxOf(1, 144 * size.height / longest))
    }
}.getOrNull()

// Keep the image a single caret stop, including when we only know its position.
private class PictureSpan(val image: Bitmap?) : ReplacementSpan(), NoCopySpan {
    init {
        if (Build.VERSION.SDK_INT >= 30) contentDescription = "图片"
    }

    private fun height(paint: Paint) = paint.textSize * if (image == null) 1.25f else 2.2f

    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int,
                         fm: Paint.FontMetricsInt?): Int {
        val h = height(paint)
        if (fm != null) {
            paint.getFontMetricsInt(fm)
            fm.ascent = minOf(fm.ascent, fm.descent - ceil(h).toInt())
            fm.top = minOf(fm.top, fm.ascent)
        }
        return (paint.textSize * if (image == null) 3.5f else 2.45f).roundToInt()
    }

    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int,
                      x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        val a = Selection.getSelectionStart(text)
        val h = Selection.getSelectionEnd(text)
        val active = minOf(a, h) <= start && end <= maxOf(a, h)
        val em = paint.textSize
        val width = getSize(paint, text, start, end, null)
        val baseline = y + paint.descent()
        val box = RectF(x + em * .08f, baseline - height(paint), x + width - em * .08f, baseline)
        val ink = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            color = if (active) 0xff1763d9.toInt() else 0xffe6efff.toInt()
        }
        canvas.drawRoundRect(box, em * .27f, em * .27f, ink)
        if (image == null) {
            ink.textSize = em * .82f
            ink.textAlign = Paint.Align.CENTER
            ink.color = if (active) 0xffffffff.toInt() else 0xff185bb9.toInt()
            canvas.drawText("〔图片〕", box.centerX(), box.centerY() - (ink.ascent() + ink.descent()) / 2, ink)
        } else {
            val scale = minOf(box.width() / image.width, box.height() / image.height) * .86f
            box.inset((box.width() - image.width * scale) / 2, (box.height() - image.height * scale) / 2)
            canvas.drawBitmap(image, null, box, ink)
        }
    }
}

internal fun Editable.showPictures(mixed: MixedDraft?) {
    val spans = getSpans(0, length, PictureSpan::class.java)
    for (span in spans) {
        val pos = getSpanStart(span)
        if (mixed == null || getOrNull(pos) != PICTURE ||
            pos + 1 != getSpanEnd(span) || span.image !== Link.thumbnail(pos)) removeSpan(span)
    }
    if (mixed == null) return
    for (pos in indices) {
        if (this[pos] == PICTURE && getSpans(pos, pos + 1, PictureSpan::class.java).isEmpty()) {
            setSpan(PictureSpan(Link.thumbnail(pos)), pos, pos + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}
