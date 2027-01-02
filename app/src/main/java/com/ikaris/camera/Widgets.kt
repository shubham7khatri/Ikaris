package com.ikaris.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.drawable.GradientDrawable
import android.graphics.RectF
import android.graphics.Matrix
import android.graphics.Bitmap
import android.graphics.Paint
import android.view.View
import kotlin.math.pow

/** Black bars for the chosen aspect ratio, plus optional rule-of-thirds lines. */
class Guides(context: Context) : View(context) {
    var style = "Off"
    var matte = 0f // long side / short side, 0 for none
    private val paint = Paint()

    override fun onDraw(canvas: Canvas) {
        var w = width.toFloat()
        var h = height.toFloat()
        if (matte > 0f) {
            val wanted = if (width >= height) matte else 1f / matte
            if (w / h > wanted) w = h * wanted else h = w / wanted
        }
        val left = (width - w) / 2
        val top = (height - h) / 2
        paint.color = 0xFF000000.toInt()
        if (top > 0.5f) {
            canvas.drawRect(0f, 0f, width.toFloat(), top, paint)
            canvas.drawRect(0f, top + h, width.toFloat(), height.toFloat(), paint)
        }
        if (left > 0.5f) {
            canvas.drawRect(0f, 0f, left, height.toFloat(), paint)
            canvas.drawRect(left + w, 0f, width.toFloat(), height.toFloat(), paint)
        }
        if (style == "Off") return
        paint.color = 0x80FFFFFF.toInt()
        paint.strokeWidth = 2f
        fun down(f: Float) = canvas.drawLine(left + w * f, top, left + w * f, top + h, paint)
        fun across(f: Float) = canvas.drawLine(left, top + h * f, left + w, top + h * f, paint)
        fun both(vararg at: Float) = at.forEach { down(it); across(it) }
        when (style) {
            "3x3" -> both(1f / 3, 2f / 3)
            "4x4" -> both(0.25f, 0.5f, 0.75f)
            "Golden" -> both(0.382f, 0.618f)
            "Diagonal" -> {
                canvas.drawLine(left, top, left + w, top + h, paint)
                canvas.drawLine(left + w, top, left, top + h, paint)
            }
            "Center" -> {
                val arm = minOf(w, h) / 14
                canvas.drawLine(left + w / 2 - arm, top + h / 2, left + w / 2 + arm, top + h / 2, paint)
                canvas.drawLine(left + w / 2, top + h / 2 - arm, left + w / 2, top + h / 2 + arm, paint)
            }
            "Safe area" -> {
                paint.style = Paint.Style.STROKE
                canvas.drawRect(left + w * 0.05f, top + h * 0.05f, left + w * 0.95f, top + h * 0.95f, paint)
                canvas.drawRect(left + w * 0.1f, top + h * 0.1f, left + w * 0.9f, top + h * 0.9f, paint)
                paint.style = Paint.Style.FILL
            }
        }
    }
}

/** Horizon line that tilts with the phone and turns amber when level. */
class Level(context: Context) : View(context) {
    var tilt = 0
        set(value) { if (field != value) { field = value; invalidate() } }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        paint.color = if (tilt == 0) 0xFFFFB300.toInt() else 0xCCFFFFFF.toInt()
        paint.strokeWidth = height / 40f
        canvas.drawLine(cx, cy - height / 6f, cx, cy + height / 6f, paint)
        canvas.rotate(-tilt.toFloat(), cx, cy)
        canvas.drawLine(0f, cy, cx - 20f, cy, paint)
        canvas.drawLine(cx + 20f, cy, width.toFloat(), cy, paint)
    }
}

class Histogram(context: Context) : View(context) {
    var bins = IntArray(64)
        set(value) { field = value; invalidate() }
    private val paint = Paint().apply { color = 0xDDFFFFFF.toInt() }
    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(0x88000000.toInt())
        val top = (bins.maxOrNull() ?: 0).coerceAtLeast(1)
        val step = width / bins.size.toFloat()
        bins.forEachIndexed { i, n ->
            canvas.drawRect(i * step, height - height * (n / top.toFloat()), (i + 1) * step, height.toFloat(), paint)
        }
    }
}

/** Log-style tone curve and its inverse. Input and output are 0..1. */
object LogCurve {
    private const val K = 60f
    fun encode(linear: Float) = (kotlin.math.ln(1f + K * linear) / kotlin.math.ln(1f + K))
    fun decode(value: Float) = ((1f + K).pow(value) - 1f) / K
}

/** Red marks on sharp edges, drawn over the preview. */
class Peaking(context: Context, private val rotate: Matrix) : View(context) {
    var image: Bitmap? = null
        set(value) { field = value; invalidate() }
    private val paint = Paint()
    override fun onDraw(canvas: Canvas) {
        val marks = image ?: return
        canvas.concat(rotate)
        canvas.drawBitmap(marks, null, RectF(0f, 0f, width.toFloat(), height.toFloat()), paint)
    }
}

/** Marks pixels whose brightness differs sharply from their neighbours. */
fun edges(source: IntArray, size: Int): IntArray {
    val marks = IntArray(source.size)
    fun green(i: Int) = source[i] shr 8 and 255
    for (y in 1 until size - 1) for (x in 1 until size - 1) {
        val i = y * size + x
        val strength = 4 * green(i) - green(i - 1) - green(i + 1) - green(i - size) - green(i + size)
        if (kotlin.math.abs(strength) > 36) marks[i] = 0xFFFF2D2D.toInt()
    }
    return marks
}

/** Solid colour themes. */
class Theme(val title: String, val accent: Int, val panel: Int, val line: Int) {
    fun shape(context: Context, radius: Int, fill: Int): GradientDrawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radius * density
            setStroke(density.toInt().coerceAtLeast(1), line)
        }
    }

    companion object {
        private fun theme(title: String, accent: Long, panel: Long, line: Long) =
            Theme(title, accent.toInt(), panel.toInt(), line.toInt())

        val all = listOf(
            theme("Amber", 0xFFFFB300, 0xE6121418, 0x33FFFFFF),
            theme("Cyan", 0xFF22D3EE, 0xE6081C24, 0x5522D3EE),
            theme("Lime", 0xFFA3E635, 0xE60F1A0A, 0x55A3E635),
            theme("Rose", 0xFFFB7185, 0xE6220D14, 0x55FB7185),
            theme("Cobalt", 0xFF60A5FA, 0xF20B1533, 0x6660A5FA),
            theme("Contrast", 0xFFFFFF00, 0xFF000000, 0xFFFFFFFF))

        fun load(context: Context): Theme {
            val name = context.getSharedPreferences("ikaris", Context.MODE_PRIVATE).getString("theme", null)
            return all.firstOrNull { it.title == name } ?: all[0]
        }

        fun save(context: Context, theme: Theme) {
            context.getSharedPreferences("ikaris", Context.MODE_PRIVATE).edit().putString("theme", theme.title).apply()
        }
    }
}
