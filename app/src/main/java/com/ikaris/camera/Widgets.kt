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

/** A spring: shoots past the target, swings back and settles. */
val SPRING = android.animation.TimeInterpolator { t ->
    if (t >= 1f) 1f else 1f - kotlin.math.exp(-6f * t) * kotlin.math.cos(11.5f * t)
}

/** Squashes while a finger is on the view and bounces back. Clicks still work. */
@android.annotation.SuppressLint("ClickableViewAccessibility")
fun View.pressable() {
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.84f).scaleY(0.84f)
                .setStartDelay(0).setDuration(90)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
                v.animate().scaleX(1f).scaleY(1f).setStartDelay(0).setDuration(520)
                    .setInterpolator(SPRING).start()
        }
        false
    }
}

/** Pops in: fades while springing up from a smaller size and an offset in pixels. */
fun View.appear(fromY: Float, delay: Long = 0) {
    alpha = 0f
    translationY = fromY
    scaleX = 0.82f
    scaleY = 0.82f
    android.animation.ObjectAnimator.ofFloat(this, View.ALPHA, 0f, 1f).apply {
        startDelay = delay
        duration = 160
        start()
    }
    animate().translationY(0f).scaleX(1f).scaleY(1f).setStartDelay(delay).setDuration(520)
        .setInterpolator(SPRING).start()
}

/** Record button whose ring stays still while the centre morphs between circle and square. */
class ShutterView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var square = 0f
    private var tint = -1

    fun show(color: Int, recording: Boolean, fromRecording: Boolean, fromColor: Int) {
        val end = if (recording) 1f else 0f
        val start = if (fromRecording) 1f else 0f
        square = start
        tint = fromColor
        android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 560
            interpolator = SPRING
            addUpdateListener {
                val t = it.animatedValue as Float
                square = (start + (end - start) * t).coerceIn(-0.08f, 1.2f)
                tint = android.animation.ArgbEvaluator().evaluate(t.coerceIn(0f, 1f), fromColor, color) as Int
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height).toFloat()
        val cx = width / 2f
        val cy = height / 2f
        paint.color = 0xFFFFFFFF.toInt()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = size * 0.045f
        canvas.drawCircle(cx, cy, size / 2 - paint.strokeWidth, paint)
        paint.style = Paint.Style.FILL
        paint.color = tint
        val half = size * (0.40f - 0.18f * square)
        val round = half * (1f - 0.75f * square)
        canvas.drawRoundRect(cx - half, cy - half, cx + half, cy + half, round, round, paint)
    }
}

/** A horizontal wheel of choices: drag or flick it, or tap a neighbour. */
class ModeWheel(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
    }
    private val density = resources.displayMetrics.density
    private val spacing = 82 * density
    private var items = emptyList<String>()
    private var accent = -1
    private var position = 0f
    private var selected = 0
    private var downX = 0f
    private var downPosition = 0f
    private var dragged = false
    private var speed: android.view.VelocityTracker? = null
    private var glide: android.animation.ValueAnimator? = null
    /** Degrees each word is turned so it reads upright. */
    var turn = 0f
        set(value) { field = value; invalidate() }
    var onPick: (Int) -> Unit = {}
    var allowed: () -> Boolean = { true }

    fun set(names: List<String>, index: Int, color: Int) {
        items = names
        accent = color
        selected = index
        if (glide?.isRunning != true) position = index.toFloat()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val middle = width / 2f
        items.forEachIndexed { i, name ->
            val distance = kotlin.math.abs(i - position)
            val near = (1f - distance).coerceIn(0f, 1f)
            paint.textSize = (11f + 3f * near) * density
            paint.color = if (near > 0.5f) accent else 0xFFFFFFFF.toInt()
            paint.alpha = (255 * (1f - 0.5f * distance.coerceAtMost(1f))).toInt()
            paint.setShadowLayer(3 * density, 0f, 0f, 0xFF000000.toInt())
            val x = middle + (i - position) * spacing
            val y = height / 2f - 2 * density
            canvas.save()
            canvas.rotate(turn, x, y)
            canvas.drawText(name, x, y + paint.textSize / 3, paint)
            canvas.restore()
        }
        paint.color = accent
        paint.clearShadowLayer()
        canvas.drawCircle(middle, height - 3 * density, 2.5f * density, paint)
    }

    private fun settle(target: Int) {
        glide?.cancel()
        glide = android.animation.ValueAnimator.ofFloat(position, target.toFloat()).apply {
            duration = 420
            interpolator = SPRING
            addUpdateListener { position = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (target != selected && position == target.toFloat()) {
                        selected = target
                        onPick(target)
                    }
                }
            })
            start()
        }
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        if (!allowed() || items.isEmpty()) return true
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                glide?.cancel()
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = e.x
                downPosition = position
                dragged = false
                speed = android.view.VelocityTracker.obtain()
                speed?.addMovement(e)
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                speed?.addMovement(e)
                if (kotlin.math.abs(e.x - downX) > 6 * density) dragged = true
                if (dragged) position = (downPosition - (e.x - downX) / spacing).coerceIn(0f, items.size - 1f)
                invalidate()
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                speed?.addMovement(e)
                speed?.computeCurrentVelocity(1000)
                val flick = -(speed?.xVelocity ?: 0f) / spacing * 0.12f
                speed?.recycle()
                speed = null
                val goal = if (dragged) position + flick else position + (e.x - width / 2f) / spacing
                settle(kotlin.math.round(goal).toInt().coerceIn(0, items.size - 1))
            }
        }
        return true
    }
}

/** Camera switch: two arrows chasing each other round a small lens. */
class FlipView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        val size = minOf(width, height).toFloat()
        val cx = width / 2f
        val cy = height / 2f
        val r = size * 0.24f
        val head = size * 0.085f
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = size * 0.042f
        for (half in 0..1) {
            canvas.save()
            canvas.rotate(half * 180f, cx, cy)
            canvas.drawArc(cx - r, cy - r, cx + r, cy + r, 200f, 130f, false, paint)
            // Arrow head at the end of the arc, pointing along it
            val angle = Math.toRadians(330.0)
            val x = cx + r * kotlin.math.cos(angle).toFloat()
            val y = cy + r * kotlin.math.sin(angle).toFloat()
            val tip = android.graphics.Path()
            tip.moveTo(x - head, y - head * 0.25f)
            tip.lineTo(x, y)
            tip.lineTo(x + head * 0.25f, y - head)
            canvas.drawPath(tip, paint)
            canvas.restore()
        }
        paint.style = Paint.Style.FILL
        canvas.drawCircle(cx, cy, size * 0.065f, paint)
    }
}
