package io.inputlink.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View

internal class DeviceIcon(context: Context, private val phone: Boolean) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(c: Canvas) {
        c.scale(width / 52f, height / 52f)
        p.style = Paint.Style.FILL
        p.color = if (phone) 0xffe6efff.toInt() else 0xffddf6f0.toInt()
        c.drawRoundRect(0f, 0f, 52f, 52f, 16f, 16f, p)
        p.style = Paint.Style.STROKE
        p.strokeCap = Paint.Cap.ROUND
        p.strokeWidth = 2.2f
        p.color = if (phone) 0xff1763d9.toInt() else 0xff00796b.toInt()
        if (phone) {
            c.drawRoundRect(17f, 11f, 35f, 41f, 4f, 4f, p)
            c.drawLine(24f, 36f, 28f, 36f, p)
        } else {
            c.drawRoundRect(10f, 14f, 42f, 38f, 4f, 4f, p)
            c.drawLine(23f, 33f, 29f, 33f, p)
        }
    }
}

internal class LinkDrawing(context: Context) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    override fun onDraw(c: Canvas) {
        val blue = 0xff1763d9.toInt()
        val green = 0xff048677.toInt()
        val scale = minOf(width / 340f, height / 166f)
        c.translate((width - 340 * scale) / 2, (height - 166 * scale) / 2)
        c.scale(scale, scale)
        fun rect(x: Int, y: Int, w: Int, h: Int, r: Int, color: Int) {
            p.color = color
            c.drawRoundRect(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat(),
                r.toFloat(), r.toFloat(), p)
        }
        rect(0, 0, 340, 166, 25, 0xffe5efff.toInt())
        rect(154, 31, 157, 107, 13, 0xffaacbf8.toInt())
        rect(150, 26, 157, 107, 13, 0xff183861.toInt())
        rect(156, 32, 145, 95, 8, Color.WHITE)
        rect(173, 51, 54, 6, 3, green)
        rect(173, 68, 111, 5, 2, 0xffbed5eb.toInt())
        rect(173, 81, 92, 5, 2, 0xffbed5eb.toInt())
        rect(173, 94, 55, 6, 2, blue)
        rect(233, 90, 2, 14, 1, blue)
        rect(218, 120, 21, 3, 2, 0xffcad9ec.toInt())
        rect(40, 35, 63, 109, 12, 0xffaacbf8.toInt())
        rect(36, 30, 63, 109, 12, blue)
        rect(40, 34, 55, 101, 9, Color.WHITE)
        rect(59, 37, 17, 3, 2, blue)
        rect(46, 53, 43, 19, 5, 0xffe3f7f3.toInt())
        rect(51, 61, 23, 3, 1, green)
        for (x in 0..4) for (y in 0..2)
            rect(46 + x * 9, 87 + y * 9, 7, 7, 2, if (x == 4 && y == 2) blue else 0xffc1d9ff.toInt())
        rect(54, 115, 27, 6, 3, 0xffc1d9ff.toInt())
        p.color = green
        for (x in 0..2) c.drawCircle(107f + 9 * x, 82f, 2.5f, p)
        p.strokeWidth = 3.5f
        c.drawLine(132f, 76f, 138f, 82f, p)
        c.drawLine(132f, 88f, 138f, 82f, p)
    }
}
