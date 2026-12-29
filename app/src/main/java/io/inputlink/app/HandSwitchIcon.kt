package io.inputlink.app

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path

/** Shared by the mouse controls and the smaller layout previews. */
internal class HandSwitchIcon {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    // Open palm between two outward chevrons, in a 40-unit circle.
    private val glyph = Path().apply {
        moveTo(-3.8f, 1f)
        lineTo(-3.8f, -6f)
        rCubicTo(0f, -2.1f, 3.2f, -2.1f, 3.2f, 0f)
        lineTo(-.6f, -1.5f)
        lineTo(-.6f, -8.2f)
        rCubicTo(0f, -2.1f, 3.2f, -2.1f, 3.2f, 0f)
        lineTo(2.6f, -1.5f)
        lineTo(2.6f, -6.4f)
        rCubicTo(0f, -2.1f, 3.2f, -2.1f, 3.2f, 0f)
        lineTo(5.8f, -.5f)
        lineTo(5.8f, -3.4f)
        rCubicTo(0f, -2f, 3f, -2f, 3f, 0f)
        lineTo(8.8f, 2f)
        cubicTo(8.8f, 12f, -1.6f, 12f, -5.3f, 6.1f)
        lineTo(-8.8f, .8f)
        cubicTo(-10f, -1.3f, -7.8f, -2.7f, -6.3f, -1.2f)
        close()
        for (side in listOf(-1f, 1f)) {
            moveTo(side * 12f, -3.5f)
            lineTo(side * 15.5f, 0f)
            lineTo(side * 12f, 3.5f)
        }
    }

    fun draw(canvas: Canvas, cx: Float, cy: Float, diameter: Float, pressed: Boolean = false) {
        if (diameter <= 0f) return
        canvas.save()
        canvas.translate(cx, cy)
        canvas.scale(diameter / 40f, diameter / 40f)
        paint.style = Paint.Style.FILL
        paint.color = if (pressed) 0xff1763d9.toInt() else 0xffe8f0fb.toInt()
        canvas.drawCircle(0f, 0f, 20f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.65f
        paint.color = if (pressed) Color.WHITE else 0xff3869aa.toInt()
        canvas.drawPath(glyph, paint)
        canvas.restore()
    }
}
