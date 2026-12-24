package com.ubertracker.drivers.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import com.ubertracker.drivers.R
import com.ubertracker.drivers.engine.HudText
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * The HUD's goal bar: a glass tube that fills with moving liquid from left to right, with
 * "$10 out of $198" on top. New earnings count up while the liquid flows forward.
 *
 * Each frame is painted into one small bitmap. Sending this many changing curves straight to the
 * graphics chip was slow enough to delay reading the screen, and the HUD stays up for a whole shift.
 */
class LiquidBarView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val tube = RectF()
    private val clip = Path()
    private val path = Path()
    private val edge = Path()

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gloss = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shimmer = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shimmerMove = Matrix()
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 14.5f * resources.displayMetrics.scaledDensity
        typeface = Typeface.create("sans-serif", Typeface.BOLD)
    }
    private val shadow = Paint(label).apply { setShadowLayer(3 * density, 0f, density, Color.argb(0xE6, 2, 10, 20)) }
    /** A thin dark rim, so white stays crisp over bright liquid. */
    private val rim = Paint(label).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
        strokeJoin = Paint.Join.ROUND
        color = Color.argb(0x8C, 2, 14, 26)
    }

    /** True while the phone needs its power for something more important than moving water. */
    var holdStill: () -> Boolean = { false }

    /** Seconds the water has been moving. Stands still with it, so it never jumps. */
    private var flowed = 0f
    private val nextFrame = Runnable { requestFrame() }

    private var goal = 0.0
    private var target = 0.0
    private var from = 0.0
    private var shown = 0.0
    private var startMs = 0L
    private var lastFrame = 0L
    /** 0 is calm, 1 is flowing. */
    private var energy = 0f
    private var goldenShader: Boolean? = null

    private var frame: Bitmap? = null
    private var frameCanvas = Canvas()
    private var words: Bitmap? = null
    private var wordsCanvas = Canvas()
    private var wordsShown = ""

    fun setEarnings(earned: Double, dailyGoal: Double) {
        contentDescription = HudText.outOf(earned, dailyGoal)
        if (earned == target && dailyGoal == goal) return
        goal = dailyGoal
        if (earned != target) {
            from = shown
            target = earned
            startMs = now()
        }
        invalidate()
    }

    private fun now() = System.nanoTime() / 1_000_000

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val inset = density
        tube.set(inset, inset, w - inset, h - inset)
        clip.reset()
        clip.addRoundRect(tube, tube.height() / 2, tube.height() / 2, Path.Direction.CW)
        gloss.shader = LinearGradient(
            0f, tube.top, 0f, tube.bottom,
            intArrayOf(Color.argb(0x5C, 255, 255, 255), Color.argb(0x0F, 255, 255, 255), Color.TRANSPARENT, Color.argb(0x40, 0, 0, 0)),
            floatArrayOf(0f, 0.42f, 0.6f, 1f), Shader.TileMode.CLAMP,
        )
        shimmer.shader = LinearGradient(
            0f, 0f, tube.width() * 0.45f, tube.height(),
            intArrayOf(Color.TRANSPARENT, Color.argb(0xB3, 255, 244, 200), Color.TRANSPARENT), null, Shader.TileMode.CLAMP,
        )
        goldenShader = null
        frame = if (w > 0 && h > 0) Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { frameCanvas = Canvas(it) } else null
        words = if (w > 0 && h > 0) Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { wordsCanvas = Canvas(it) } else null
        wordsShown = ""
    }

    override fun onDraw(canvas: Canvas) {
        val picture = frame ?: return
        picture.eraseColor(Color.TRANSPARENT)
        paintBar(frameCanvas)
        canvas.drawBitmap(picture, 0f, 0f, null)
    }

    private fun paintBar(canvas: Canvas) {
        val moving = ValueAnimator.areAnimatorsEnabled()
        val now = now()
        advance(now, moving)
        val seconds = if (moving) flowed else 0f
        val fraction = if (goal > 0) (shown / goal).coerceIn(0.0, 1.0).toFloat() else 1f
        val reached = fraction >= 1f

        canvas.save()
        canvas.clipPath(clip)
        canvas.drawColor(INSIDE)
        prepareBody(reached)

        // An empty bar keeps a small pool, so it still looks alive.
        val pool = tube.height() * 0.45f
        val front = if (reached) tube.right + tube.height() else tube.left + pool + (tube.width() - pool) * fraction
        val swell = 1 + energy * 0.9f
        drawLiquid(canvas, front + 5 * density * swell, seconds * 1.7f + 1.9f, 3.4f * swell, 0.10f, BACK)
        drawLiquid(canvas, front + 1.5f * density, -seconds * 2.3f + 4f, 2.8f * swell, 0.13f, MIDDLE)
        drawLiquid(canvas, front, seconds * 2.9f, 2.4f * swell, 0.17f, null)

        if (!reached) { // meniscus: light catching the curved front of the liquid
            line.color = Color.argb(0xE6, 224, 255, 250)
            line.strokeWidth = 1.6f * density
            canvas.drawPath(edge, line)
            line.color = Color.argb(0x4D, 34, 211, 238)
            line.strokeWidth = 5 * density
            canvas.drawPath(edge, line)
        }
        drawBubbles(canvas, min(front, tube.right), seconds)
        if (reached && moving) {
            val travel = tube.width() * 1.45f
            shimmerMove.setTranslate(tube.left - tube.width() * 0.45f + travel * ((seconds / 2.6f) % 1f), 0f)
            shimmer.shader.setLocalMatrix(shimmerMove)
            canvas.drawRect(tube, shimmer)
        }
        canvas.drawRect(tube, gloss)
        canvas.restore()

        line.color = if (reached) Color.argb(0xE6, 0xFF, 0xD1, 0x66) else Color.argb(0x66, 0xA5, 0xB4, 0xFC)
        line.strokeWidth = density
        canvas.drawRoundRect(tube, tube.height() / 2, tube.height() / 2, line)

        drawWords(HudText.outOf(shown, goal))
        words?.let { canvas.drawBitmap(it, 0f, 0f, null) }

        // Smooth while the liquid flows, gentler when it only sways, to save battery on a long shift.
        removeCallbacks(nextFrame)
        if (moving && isShown) postDelayed(nextFrame, if (energy > 0.05f) FLOW_FRAME_MS else CALM_FRAME_MS)
    }

    private fun requestFrame() {
        if (holdStill()) postDelayed(nextFrame, HOLD_MS) else invalidate()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(nextFrame)
        super.onDetachedFromWindow()
    }

    /** The shadow is a blur, so the text is only painted again when it changes. */
    private fun drawWords(text: String) {
        if (text == wordsShown) return
        val picture = words ?: return
        wordsShown = text
        picture.eraseColor(Color.TRANSPARENT)
        val y = tube.centerY() - (label.ascent() + label.descent()) / 2
        wordsCanvas.drawText(text, tube.centerX(), y, shadow)
        wordsCanvas.drawText(text, tube.centerX(), y, rim)
        wordsCanvas.drawText(text, tube.centerX(), y, label)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) invalidate()
    }

    private fun advance(now: Long, moving: Boolean) {
        val t = if (moving) min((now - startMs) / FILL_MS, 1f) else 1f
        val eased = if (t < 0.5f) 4 * t * t * t else 1 - (2 - 2 * t).let { it * it * it } / 2
        shown = if (t >= 1f) target else from + (target - from) * eased
        val dt = (now - lastFrame).coerceIn(0, 80) / 1000f
        lastFrame = now
        flowed = (flowed + dt) % 3_600f
        val pull = if (shown != target) 1f else 0f
        energy += (pull - energy) * (1 - exp(-dt * if (pull > energy) 5f else 1.2f))
    }

    private fun prepareBody(reached: Boolean) {
        if (goldenShader == reached) return
        goldenShader = reached
        body.shader = LinearGradient(
            tube.left, tube.top, tube.right, tube.bottom, if (reached) GOAL else LIQUID, null, Shader.TileMode.CLAMP,
        )
    }

    /** Liquid from the left end to [front], with ripples along the top and a swaying curved front. */
    private fun drawLiquid(canvas: Canvas, front: Float, phase: Float, amplitudeDp: Float, headroom: Float, color: Int?) {
        val step = 4 * density
        val amplitude = amplitudeDp * density
        val h = tube.height()
        fun top(x: Float) = tube.top + h * headroom + amplitude * 0.55f * sin((x - tube.left) / h * 1.5f - phase)
        fun frontAt(y: Float): Float {
            val v = (y - tube.top) / h // 0 at the top, 1 at the bottom
            val bulge = sin(v * PI.toFloat()) * h * 0.10f
            return front + bulge + amplitude * sin(v * 3.4f + phase) - h * 0.12f * (1 - v)
        }

        path.rewind()
        path.moveTo(tube.left, tube.bottom)
        var x = tube.left
        val corner = frontAt(tube.top + h * headroom)
        while (x < corner) {
            path.lineTo(x, top(x))
            x += step
        }
        edge.rewind()
        var y = top(corner)
        edge.moveTo(frontAt(y), y)
        while (y < tube.bottom + step) {
            val fx = frontAt(y)
            path.lineTo(fx, y)
            edge.lineTo(fx, y)
            y += step * 0.7f
        }
        path.lineTo(tube.left, tube.bottom + step)
        path.close()
        if (color != null) fill.color = color
        canvas.drawPath(path, if (color != null) fill else body)
    }

    private fun drawBubbles(canvas: Canvas, front: Float, seconds: Float) {
        val room = front - tube.left - 8 * density
        if (room < 14 * density) return
        for ((i, b) in BUBBLES.withIndex()) {
            val t = (seconds / b[2] + b[3]) % 1f
            val x = tube.left + 6 * density + room * ((b[0] + t * 0.12f) % 1f)
            val y = tube.bottom - tube.height() * (0.08f + 0.7f * t)
            val fade = sin(t * PI.toFloat())
            fill.color = Color.argb((fade * 60).toInt(), 190, 255, 240) // glow
            canvas.drawCircle(x, y, b[1] * 2 * density, fill)
            fill.color = Color.argb((fade * 170).toInt(), 255, 255, 255)
            canvas.drawCircle(x + sin(seconds * 2 + i) * density, y, b[1] * density, fill)
        }
    }

    private companion object {
        const val FILL_MS = 1_800f
        const val FLOW_FRAME_MS = 33L
        const val CALM_FRAME_MS = 66L
        const val HOLD_MS = 150L
        val INSIDE = Color.argb(0xB3, 0x0D, 0x0E, 0x2C)
        val BACK = Color.argb(0x80, 0x22, 0xD3, 0xEE)
        val MIDDLE = Color.argb(0x99, 0x2D, 0xD4, 0xBF)
        val LIQUID = intArrayOf(Color.rgb(0x10, 0xB9, 0x81), Color.rgb(0x34, 0xD3, 0x99))
        val GOAL = intArrayOf(
            Color.rgb(0x10, 0xB9, 0x81), Color.rgb(0xF5, 0xC5, 0x4B), Color.rgb(0x34, 0xD3, 0x99), Color.rgb(0xFF, 0xD1, 0x66),
        )

        /** place along the bar, radius in dp, seconds to rise, starting point */
        val BUBBLES = arrayOf(
            floatArrayOf(0.08f, 1.2f, 2.6f, 0.1f), floatArrayOf(0.27f, 1.7f, 3.3f, 0.55f), floatArrayOf(0.44f, 1.0f, 2.2f, 0.8f),
            floatArrayOf(0.60f, 1.5f, 3.0f, 0.3f), floatArrayOf(0.74f, 1.1f, 2.4f, 0.65f), floatArrayOf(0.86f, 1.6f, 2.9f, 0.0f),
        )
    }
}
