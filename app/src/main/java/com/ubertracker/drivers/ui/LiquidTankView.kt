package com.ubertracker.drivers.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import com.ubertracker.drivers.R
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * A glass tank that fills with water as the day's earnings approach the goal. Water pours in while the
 * level rises. Tapping the tank previews a full one. It only animates while it is on screen.
 */
class LiquidTankView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val glow = 7 * density
    private val radius = 18 * density
    private val glass = RectF()
    private val clip = Path()
    private val wave = Path()

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shine = Paint(Paint.ANTI_ALIAS_FLAG)
    private val markText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(0x99, 255, 255, 255)
        textAlign = Paint.Align.RIGHT
        textSize = 8 * density
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 21 * density
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
        setShadowLayer(4 * density, 0f, density, Color.argb(0xD0, 3, 12, 28))
    }

    /** Real progress, 0 to 100. */
    private var percent = 0f
    private var shown = 0f
    private var from = 0f
    private var target = 0f
    private var fillStart = 0L
    private var previewEnds = 0L

    /** 0 is calm, 1 is freshly pouring. Makes the waves taller while water is coming in. */
    private var energy = 0f
    private var lastFrame = 0L
    private var goldenShader = false

    init {
        isClickable = true
        setOnClickListener {
            previewEnds = now() + FILL_MS + PREVIEW_HOLD_MS
            moveTo(100f)
        }
    }

    fun setPercent(value: Float) {
        percent = value.coerceIn(0f, 100f)
        contentDescription = "Daily goal: ${percent.toInt()} percent"
        if (previewEnds == 0L) moveTo(percent)
    }

    private fun now() = System.nanoTime() / 1_000_000

    private fun moveTo(value: Float) {
        if (value == target) return
        from = shown
        target = value
        fillStart = now()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        glass.set(glow, glow, w - glow, h - glow)
        clip.reset()
        clip.addRoundRect(glass, radius, radius, Path.Direction.CW)
        shine.shader = LinearGradient(
            glass.left, 0f, glass.right, 0f,
            intArrayOf(Color.argb(0x38, 255, 255, 255), Color.TRANSPARENT, Color.argb(0x10, 255, 255, 255)),
            floatArrayOf(0f, 0.35f, 1f), Shader.TileMode.CLAMP,
        )
        body.shader = null
    }

    /** Height of the water line. 0% keeps a ripple and 100% leaves room for the waves. */
    private fun levelY(p: Float) = glass.bottom - glass.height() * (0.09f + p * 0.0082f)

    override fun onDraw(canvas: Canvas) {
        val animate = ValueAnimator.areAnimatorsEnabled()
        val now = now()
        advance(now, animate)
        val seconds = if (animate) (now % 3_600_000) / 1000f else 0f
        val goal = shown >= 100f
        val pouring = target > shown
        val rim = context.getColor(if (goal) R.color.neon_gold else R.color.neon_blue)

        // Soft light around the glass
        for (i in 1..4) {
            line.color = rim
            line.alpha = if (goal) 42 else 20
            line.strokeWidth = i * 3 * density
            canvas.drawRoundRect(glass, radius, radius, line)
        }

        canvas.save()
        canvas.clipPath(clip)
        canvas.drawColor(INSIDE)
        val y = levelY(shown)
        if (pouring) drawPour(canvas, y, seconds)

        prepareBody(goal)
        val swell = 1 + energy * 0.7f
        val tilt = sin(seconds * 2.1f) * (2.6f + energy * 2.2f) * density
        drawWave(canvas, y, tilt * 0.7f, 5.2f * swell, -seconds * 0.9f + 2.4f, BACK)
        drawWave(canvas, y, -tilt * 0.5f, 4.4f * swell, seconds * 1.35f + 4.4f, MIDDLE)
        canvas.save()
        canvas.translate(0f, y) // the gradient hangs from the surface, so light stays near the top
        drawWave(canvas, 0f, tilt, 3.8f * swell, -seconds * 1.85f, null)
        canvas.restore()

        drawBubbles(canvas, y, seconds, if (goal) BUBBLES.size else 2)
        drawMarks(canvas)
        canvas.drawRect(glass, shine)
        canvas.restore()

        line.color = if (goal) rim else Color.argb(0x4D, 255, 255, 255)
        line.strokeWidth = density
        canvas.drawRoundRect(glass, radius, radius, line)
        val middle = glass.centerY() - (label.ascent() + label.descent()) / 2
        canvas.drawText("${shown.toInt()}%", glass.centerX(), middle, label)

        if (animate) postInvalidateOnAnimation()
    }

    private fun advance(now: Long, animate: Boolean) {
        if (previewEnds != 0L && now >= previewEnds) {
            previewEnds = 0L
            moveTo(percent)
        } else if (previewEnds != 0L && !animate) {
            postInvalidateDelayed(previewEnds - now)
        }
        val t = if (animate) min((now - fillStart) / FILL_MS.toFloat(), 1f) else 1f
        val eased = if (t < 0.5f) 4 * t * t * t else 1 - (2 - 2 * t).let { it * it * it } / 2
        shown = if (t >= 1f) target else from + (target - from) * eased

        val dt = ((now - lastFrame).coerceIn(0, 50)) / 1000f
        lastFrame = now
        val goalEnergy = if (shown != target) 1f else 0f
        energy += (goalEnergy - energy) * (1 - exp(-dt * if (goalEnergy > energy) 4f else 1.1f))
    }

    private fun prepareBody(goal: Boolean) {
        if (body.shader != null && goldenShader == goal) return
        goldenShader = goal
        body.shader = LinearGradient(
            0f, -4 * density, 0f, glass.height() * (if (goal) 0.98f else 0.7f), if (goal) GOAL_WATER else WATER, null, Shader.TileMode.CLAMP,
        )
    }

    /** A sine surface with water all the way down. A null [color] uses the main gradient. */
    private fun drawWave(canvas: Canvas, y: Float, tilt: Float, amplitudeDp: Float, phase: Float, color: Int?) {
        val step = 3 * density
        val amplitude = amplitudeDp * density
        val half = glass.width() / 2
        wave.rewind()
        wave.moveTo(glass.left - step, y + glass.height() * 1.3f)
        var x = glass.left - step
        while (x <= glass.right + step) {
            val across = (x - glass.centerX()) / half
            wave.lineTo(x, y + tilt * across + amplitude * sin(across * PI.toFloat() * 0.75f + phase))
            x += step
        }
        wave.lineTo(glass.right + step, y + glass.height() * 1.3f)
        wave.close()
        if (color != null) fill.color = color
        canvas.drawPath(wave, if (color != null) fill else body)
    }

    private fun drawPour(canvas: Canvas, y: Float, seconds: Float) {
        val x = glass.left + glass.width() * 0.26f
        val wide = (2.3f + sin(seconds * 17) * 0.4f) * density * energy.coerceIn(0.2f, 1f)
        fill.color = POUR
        canvas.drawRoundRect(x - wide, glass.top - wide, x + wide, y + 8 * density, wide, wide, fill)
        fill.color = Color.argb(0xB0, 235, 253, 255)
        canvas.drawRect(x - wide * 0.45f, glass.top, x - wide * 0.05f, y, fill)
        fill.color = POUR
        for (i in 0 until 6) { // splash
            val t = (seconds * 2.2f + i / 6f) % 1f
            val side = if (i % 2 == 0) 1 else -1
            val dx = side * (4 + i * 1.6f) * t * density
            val dy = (-26 * t + 30 * t * t) * density
            fill.alpha = ((1 - t) * 255).toInt()
            canvas.drawCircle(x + dx, y + dy, 1.5f * density, fill)
        }
    }

    private fun drawBubbles(canvas: Canvas, surface: Float, seconds: Float, count: Int) {
        for (i in 0 until count) {
            val b = BUBBLES[i]
            val t = (seconds / b[2] + b[3]) % 1f
            val y = glass.bottom + (surface - glass.bottom) * t
            val x = glass.left + glass.width() * b[0] + sin(seconds * 2 + i) * 2 * density
            val fade = (sin(t * PI.toFloat()) * 150).toInt()
            fill.color = Color.argb(fade / 2, 255, 255, 255)
            canvas.drawCircle(x, y, b[1] * density, fill)
            line.color = Color.argb(fade, 255, 255, 255)
            line.strokeWidth = 0.7f * density
            canvas.drawCircle(x, y, b[1] * density, line)
        }
    }

    private fun drawMarks(canvas: Canvas) {
        line.color = Color.argb(0x73, 255, 255, 255)
        line.strokeWidth = density
        val end = glass.right - 6 * density
        for (mark in intArrayOf(25, 50, 75)) {
            val y = levelY(mark.toFloat())
            canvas.drawLine(end - 10 * density, y, end, y, line)
            // The big percentage sits over the middle, so the 50% mark is a line only.
            if (mark != 50) canvas.drawText("$mark%", end - 13 * density, y + 3 * density, markText)
        }
    }

    private companion object {
        const val FILL_MS = 2_200L
        const val PREVIEW_HOLD_MS = 1_800L
        val INSIDE = Color.argb(0xB3, 0x0A, 0x0C, 0x26)
        val BACK = Color.argb(0x99, 0x63, 0x66, 0xF1)
        val MIDDLE = Color.argb(0x99, 0x22, 0xB8, 0xE6)
        val POUR = Color.rgb(0x7D, 0xEB, 0xFA)
        val WATER = intArrayOf(POUR, Color.rgb(0x38, 0xBD, 0xF8), Color.rgb(0x3B, 0x82, 0xF6), Color.rgb(0x4F, 0x46, 0xE5))
        val GOAL_WATER = intArrayOf(Color.rgb(0xFD, 0xE6, 0x8A), Color.rgb(0x67, 0xE8, 0xF9), Color.rgb(0x38, 0xA3, 0xF8), Color.rgb(0x4F, 0x46, 0xE5))

        /** x across the tank, radius in dp, seconds to rise, starting point */
        val BUBBLES = arrayOf(
            floatArrayOf(0.34f, 1.6f, 3.4f, 0f), floatArrayOf(0.7f, 2.2f, 4.1f, 0.45f),
            floatArrayOf(0.18f, 2.2f, 2.6f, 0.2f), floatArrayOf(0.5f, 2.8f, 3.0f, 0.7f),
            floatArrayOf(0.62f, 1.5f, 2.3f, 0.35f), floatArrayOf(0.82f, 1.8f, 2.8f, 0.85f),
        )
    }
}
