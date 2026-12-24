package com.ubertracker.drivers.service

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import com.ubertracker.drivers.R

/** The artwork's rim light: cyan, violet, magenta and amber around a rounded rectangle. */
class GlowEdge(context: Context, private val radius: Float, density: Float) : Drawable() {
    private val colors = intArrayOf(
        context.getColor(R.color.art_cyan), context.getColor(R.color.art_violet),
        context.getColor(R.color.art_magenta), context.getColor(R.color.art_amber),
    )
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
        alpha = 0xCC
    }

    override fun onBoundsChange(bounds: Rect) {
        paint.shader = LinearGradient(
            bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(),
            colors, null, Shader.TileMode.CLAMP,
        )
    }

    override fun draw(canvas: Canvas) {
        val half = paint.strokeWidth / 2
        val b = bounds
        canvas.drawRoundRect(b.left + half, b.top + half, b.right - half, b.bottom - half, radius, radius, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
    }

    override fun setColorFilter(filter: ColorFilter?) {
        paint.colorFilter = filter
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
