package com.ikaris.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import kotlin.math.pow

/** Rule-of-thirds guide lines. */
class Guides(context: Context) : View(context) {
    private val paint = Paint().apply { color = 0x66FFFFFF; strokeWidth = 2f }
    override fun onDraw(canvas: Canvas) {
        for (i in 1..2) {
            canvas.drawLine(width * i / 3f, 0f, width * i / 3f, height.toFloat(), paint)
            canvas.drawLine(0f, height * i / 3f, width.toFloat(), height * i / 3f, paint)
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
