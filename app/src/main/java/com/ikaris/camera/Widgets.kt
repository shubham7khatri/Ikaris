package com.ikaris.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.graphics.RectF
import android.graphics.PixelFormat
import android.graphics.BitmapShader
import android.graphics.Shader
import android.graphics.Matrix
import android.graphics.ColorFilter
import android.graphics.Bitmap
import android.graphics.Paint
import android.view.View
import kotlin.math.pow

/** Black bars for the chosen aspect ratio, plus optional rule-of-thirds lines. */
class Guides(context: Context) : View(context) {
    var lines = false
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
        if (!lines) return
        paint.color = 0x66FFFFFF
        paint.strokeWidth = 2f
        for (i in 1..2) {
            canvas.drawLine(left + w * i / 3, top, left + w * i / 3, top + h, paint)
            canvas.drawLine(left, top + h * i / 3, left + w, top + h * i / 3, paint)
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

class FrostDrawable(private val host: View, private val behind: View, private val image: () -> Bitmap?,
                    private val rotate: Matrix, private val radius: Float, private val tintColor: Int,
                    private val line: Float) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val area = RectF()
    private val here = IntArray(2)
    private val there = IntArray(2)

    override fun draw(canvas: Canvas) {
        area.set(bounds)
        val round = minOf(radius, area.height() / 2, area.width() / 2)
        paint.style = Paint.Style.FILL
        paint.shader = null
        paint.color = 0xFF15181C.toInt()
        canvas.drawRoundRect(area, round, round, paint)
        val picture = image()
        if (picture != null && behind.width > 0) {
            host.getLocationInWindow(here)
            behind.getLocationInWindow(there)
            // Edge pixels repeat beyond the preview, so a panel half outside it looks even
            val shader = BitmapShader(picture, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val place = Matrix()
            place.setScale(behind.width / picture.width.toFloat(), behind.height / picture.height.toFloat())
            place.postConcat(rotate)
            place.postTranslate((there[0] - here[0]).toFloat(), (there[1] - here[1]).toFloat())
            shader.setLocalMatrix(place)
            paint.color = 0xFF000000.toInt()
            paint.shader = shader
            canvas.drawRoundRect(area, round, round, paint)
            paint.shader = null
        }
        paint.color = tintColor
        canvas.drawRoundRect(area, round, round, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = line
        paint.color = 0x40FFFFFF
        canvas.drawRoundRect(area, round, round, paint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(filter: ColorFilter?) {}
    @Deprecated("Required by Drawable")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Simple two-pass box blur of a small ARGB image. */
fun boxBlur(source: IntArray, width: Int, height: Int, reach: Int): IntArray {
    fun pass(input: IntArray, dx: Int, dy: Int) = IntArray(input.size) { index ->
        val x = index % width
        val y = index / width
        var r = 0
        var g = 0
        var b = 0
        for (k in -reach..reach) {
            val p = input[(y + k * dy).coerceIn(0, height - 1) * width + (x + k * dx).coerceIn(0, width - 1)]
            r += p shr 16 and 255
            g += p shr 8 and 255
            b += p and 255
        }
        val n = reach * 2 + 1
        (255 shl 24) or (r / n shl 16) or (g / n shl 8) or (b / n)
    }
    return pass(pass(source, 1, 0), 0, 1)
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
