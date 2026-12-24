package com.ubertracker.drivers.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.ubertracker.drivers.R
import com.ubertracker.drivers.data.CropFractions
import kotlin.math.abs
import kotlin.math.min

/** An image with a draggable, resizable box over it. The box is stored as fractions of the image. */
class CropBoxView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val grip = 28 * density
    private val shade = Paint().apply { color = Color.argb(150, 0, 0, 0) }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.neon_green)
        style = Paint.Style.STROKE
        strokeWidth = 3 * density
    }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.neon_green) }
    private val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
    private val shown = RectF()

    var bitmap: Bitmap? = null
        set(value) {
            field = value
            place()
            invalidate()
        }

    var crop: CropFractions = CropFractions.DEFAULT
        set(value) {
            field = value
            invalidate()
        }

    private var moveLeft = false
    private var moveTop = false
    private var moveRight = false
    private var moveBottom = false
    private var lastX = 0f
    private var lastY = 0f

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = place()

    private fun place() {
        val b = bitmap ?: return
        if (width == 0 || height == 0) return
        val scale = min(width / b.width.toFloat(), height / b.height.toFloat())
        val w = b.width * scale
        val h = b.height * scale
        shown.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
    }

    private fun box() = RectF(
        shown.left + crop.left * shown.width(), shown.top + crop.top * shown.height(),
        shown.left + crop.right * shown.width(), shown.top + crop.bottom * shown.height(),
    )

    override fun onDraw(canvas: Canvas) {
        val b = bitmap ?: return
        canvas.drawBitmap(b, null, shown, smooth)
        val r = box()
        canvas.drawRect(shown.left, shown.top, shown.right, r.top, shade)
        canvas.drawRect(shown.left, r.bottom, shown.right, shown.bottom, shade)
        canvas.drawRect(shown.left, r.top, r.left, r.bottom, shade)
        canvas.drawRect(r.right, r.top, shown.right, r.bottom, shade)
        canvas.drawRect(r, border)
        for (x in listOf(r.left, r.right)) for (y in listOf(r.top, r.bottom)) canvas.drawCircle(x, y, 9 * density, knob)
    }

    @SuppressLint("ClickableViewAccessibility") // Dragging has no click equivalent.
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (bitmap == null || shown.isEmpty) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val r = box()
                if (e.x !in r.left - grip..r.right + grip || e.y !in r.top - grip..r.bottom + grip) return false
                moveLeft = abs(e.x - r.left) < grip
                moveRight = !moveLeft && abs(e.x - r.right) < grip
                moveTop = abs(e.y - r.top) < grip
                moveBottom = !moveTop && abs(e.y - r.bottom) < grip
                if (!moveLeft && !moveRight && !moveTop && !moveBottom) {
                    moveLeft = true; moveRight = true; moveTop = true; moveBottom = true
                }
                lastX = e.x
                lastY = e.y
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                drag((e.x - lastX) / shown.width(), (e.y - lastY) / shown.height())
                lastX = e.x
                lastY = e.y
            }
        }
        return true
    }

    private fun drag(dx: Float, dy: Float) {
        val c = crop
        crop = if (moveLeft && moveRight) {
            val x = dx.coerceIn(-c.left, 1 - c.right)
            val y = dy.coerceIn(-c.top, 1 - c.bottom)
            CropFractions(c.left + x, c.top + y, c.right + x, c.bottom + y)
        } else CropFractions(
            if (moveLeft) (c.left + dx).coerceIn(0f, c.right - MIN) else c.left,
            if (moveTop) (c.top + dy).coerceIn(0f, c.bottom - MIN) else c.top,
            if (moveRight) (c.right + dx).coerceIn(c.left + MIN, 1f) else c.right,
            if (moveBottom) (c.bottom + dy).coerceIn(c.top + MIN, 1f) else c.bottom,
        )
    }

    private companion object {
        const val MIN = 0.1f
    }
}
