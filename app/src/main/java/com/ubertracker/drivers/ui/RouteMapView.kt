package com.ubertracker.drivers.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.ubertracker.drivers.R
import com.ubertracker.drivers.engine.GeoPoint
import com.ubertracker.drivers.engine.LegKind
import com.ubertracker.drivers.engine.RideRecord
import com.ubertracker.drivers.engine.RouteLeg
import com.ubertracker.drivers.engine.ShiftRoute
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Draws a shift from its recorded positions. There are no street tiles, because those need the internet.
 * Drag to move, pinch to zoom, double-tap to see everything.
 */
class RouteMapView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val rideColor = context.getColor(R.color.neon_green)
    private val cruiseColor = context.getColor(R.color.art_violet)
    private val pickupColor = context.getColor(R.color.neon_blue)
    private val dropoffColor = context.getColor(R.color.art_magenta)
    private val offerColor = context.getColor(R.color.neon_gold)

    private var route: ShiftRoute? = null
    private var chosen: RideRecord? = null
    private var chosenDropoff: GeoPoint? = null
    /** Positions in meters east and south of the first one. */
    private var xs = FloatArray(0)
    private var ys = FloatArray(0)
    private var origin: GeoPoint? = null

    // Screen = meters * scale + offset
    private var scale = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private var movedByHand = false
    private var animator: ValueAnimator? = null

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 12 * density
        setShadowLayer(3 * density, 0f, 0f, Color.BLACK)
    }
    private val path = Path()

    fun setRoute(value: ShiftRoute, keepView: Boolean) {
        route = value
        val first = value.points.firstOrNull()?.at
        origin = first ?: origin
        xs = FloatArray(value.points.size) { x(value.points[it].at) }
        ys = FloatArray(value.points.size) { y(value.points[it].at) }
        if (!keepView) movedByHand = false
        if (!movedByHand) fit(false)
        invalidate()
    }

    /** Highlights one ride, or shows the whole shift again when [ride] is null. */
    fun choose(ride: RideRecord?, knownDropoff: GeoPoint?, animate: Boolean) {
        chosen = ride
        chosenDropoff = knownDropoff
        if (origin == null) origin = ride?.seenAt
        movedByHand = false
        fit(animate)
        invalidate()
    }

    private fun x(p: GeoPoint): Float {
        val o = origin ?: p
        return ((p.lon - o.lon) * 111_320 * cos(Math.toRadians(o.lat))).toFloat()
    }

    private fun y(p: GeoPoint): Float = (((origin ?: p).lat - p.lat) * 110_540).toFloat()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = fit(false)

    // ---- View window ----

    private fun fit(animate: Boolean) {
        if (width == 0 || height == 0) return
        val area = RectF()
        var any = false
        fun add(px: Float, py: Float) {
            if (any) area.union(px, py) else area.set(px, py, px, py)
            any = true
        }
        val ride = chosen
        val stops = ride?.let { route?.stops?.get(it.id) }
        when {
            stops != null -> for (i in stops.accepted..stops.dropoff) add(xs[i], ys[i])
            ride?.seenAt != null -> {
                add(x(ride.seenAt), y(ride.seenAt))
                chosenDropoff?.let { add(x(it), y(it)) }
            }
            else -> for (i in xs.indices) add(xs[i], ys[i])
        }
        if (!any) return
        val least = 400f // meters, so a parked car is not zoomed to the pavement
        if (area.width() < least) area.inset(-(least - area.width()) / 2, 0f)
        if (area.height() < least) area.inset(0f, -(least - area.height()) / 2)
        val pad = 34 * density
        val toScale = min((width - 2 * pad) / area.width(), (height - 2 * pad) / area.height())
        val toX = width / 2f - area.centerX() * toScale
        val toY = height / 2f - area.centerY() * toScale
        animator?.cancel()
        if (!animate || !ValueAnimator.areAnimatorsEnabled()) {
            scale = toScale; offsetX = toX; offsetY = toY
            invalidate()
            return
        }
        val fromScale = scale
        val centerX = (width / 2f - offsetX) / scale
        val centerY = (height / 2f - offsetY) / scale
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 450
            addUpdateListener {
                val t = it.animatedValue as Float
                scale = fromScale * (toScale / fromScale).pow(t)
                offsetX = width / 2f - (centerX + (area.centerX() - centerX) * t) * scale
                offsetY = height / 2f - (centerY + (area.centerY() - centerY) * t) * scale
                invalidate()
            }
            start()
        }
    }

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val next = (scale * d.scaleFactor).coerceIn(0.0005f, 20f)
            val by = next / scale
            offsetX = d.focusX - (d.focusX - offsetX) * by
            offsetY = d.focusY - (d.focusY - offsetY) * by
            scale = next
            touched()
            return true
        }
    })

    private val drag = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            offsetX -= distanceX
            offsetY -= distanceY
            touched()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            movedByHand = false
            fit(true)
            return true
        }
    })

    private fun touched() {
        animator?.cancel()
        movedByHand = true
        invalidate()
    }

    @SuppressLint("ClickableViewAccessibility") // The ride list offers the same choices without gestures.
    override fun onTouchEvent(e: MotionEvent): Boolean {
        pinch.onTouchEvent(e)
        drag.onTouchEvent(e)
        return true
    }

    // ---- Drawing ----

    override fun onDraw(canvas: Canvas) {
        drawGrid(canvas)
        val r = route
        val ride = chosen
        val stops = ride?.let { r?.stops?.get(it.id) }
        if (r != null) {
            val dim = ride != null
            for (kind in listOf(LegKind.OFFLINE, LegKind.CRUISE, LegKind.RIDE)) {
                r.legs.filter { it.kind == kind }.forEach { drawLeg(canvas, it, dim) }
            }
            if (stops != null) {
                drawPath(canvas, stops.accepted, stops.pickup, pickupColor, 4f, 255, dashed = true)
                drawPath(canvas, stops.pickup, stops.dropoff, rideColor, 12f, 70)
                drawPath(canvas, stops.pickup, stops.dropoff, rideColor, 5.5f, 255)
                drawPath(canvas, stops.pickup, stops.dropoff, Color.WHITE, 1.5f, 220)
            }
            if (r.points.size > 1) {
                dot(canvas, 0, Color.WHITE)
                dot(canvas, r.points.lastIndex, context.getColor(R.color.art_amber))
            }
            for ((id, s) in r.stops) if (id != ride?.id) {
                pin(canvas, xs[s.pickup], ys[s.pickup], pickupColor, null, if (dim) 90 else 255)
                pin(canvas, xs[s.dropoff], ys[s.dropoff], dropoffColor, null, if (dim) 90 else 255)
            }
        }
        if (stops != null) {
            pin(canvas, xs[stops.pickup], ys[stops.pickup], pickupColor, "Pickup", 255)
            pin(canvas, xs[stops.dropoff], ys[stops.dropoff], dropoffColor, "Drop-off", 255)
        } else ride?.seenAt?.let { seen ->
            // Never driven, so there is only the place it was offered and, if known, the area it went to.
            chosenDropoff?.let { drop ->
                path.rewind()
                path.moveTo(sx(x(seen)), sy(y(seen)))
                path.lineTo(sx(x(drop)), sy(y(drop)))
                stroke(canvas, offerColor, 3f, 200, true)
                pin(canvas, x(drop), y(drop), dropoffColor, "Drop-off area", 255)
            }
            pin(canvas, x(seen), y(seen), offerColor, "Offered here", 255)
        }
        if (origin != null) drawScaleBar(canvas)
    }

    private fun sx(m: Float) = m * scale + offsetX
    private fun sy(m: Float) = m * scale + offsetY

    private fun drawLeg(canvas: Canvas, leg: RouteLeg, dim: Boolean) = when (leg.kind) {
        LegKind.RIDE -> {
            if (!dim) drawPath(canvas, leg.from, leg.to, rideColor, 11f, 50)
            drawPath(canvas, leg.from, leg.to, rideColor, 5f, if (dim) 80 else 255)
        }
        LegKind.CRUISE -> drawPath(canvas, leg.from, leg.to, cruiseColor, 3f, if (dim) 90 else 255)
        LegKind.OFFLINE -> drawPath(canvas, leg.from, leg.to, Color.WHITE, 1.5f, if (dim) 50 else 110, dashed = true)
    }

    private fun drawPath(canvas: Canvas, from: Int, to: Int, color: Int, widthDp: Float, alpha: Int, dashed: Boolean = false) {
        path.rewind()
        path.moveTo(sx(xs[from]), sy(ys[from]))
        for (i in from + 1..to) path.lineTo(sx(xs[i]), sy(ys[i]))
        stroke(canvas, color, widthDp, alpha, dashed)
    }

    private fun stroke(canvas: Canvas, color: Int, widthDp: Float, alpha: Int, dashed: Boolean) {
        line.color = color
        line.alpha = alpha
        line.strokeWidth = widthDp * density
        line.pathEffect = if (dashed) DashPathEffect(floatArrayOf(5 * density, 7 * density), 0f) else null
        canvas.drawPath(path, line)
        line.pathEffect = null
    }

    private fun dot(canvas: Canvas, i: Int, color: Int) {
        fill.color = Color.argb(0xE0, 0x11, 0x0F, 0x2E)
        canvas.drawCircle(sx(xs[i]), sy(ys[i]), 7 * density, fill)
        fill.color = color
        canvas.drawCircle(sx(xs[i]), sy(ys[i]), 4.5f * density, fill)
    }

    private fun pin(canvas: Canvas, mx: Float, my: Float, color: Int, label: String?, alpha: Int) {
        val size = (if (label != null) 10f else 6.5f) * density
        val px = sx(mx)
        val py = sy(my)
        val top = py - size * 2.1f
        path.rewind()
        path.moveTo(px, py)
        path.cubicTo(px - size * 0.35f, py - size * 0.8f, px - size, top + size * 0.75f, px - size, top)
        path.arcTo(px - size, top - size, px + size, top + size, 180f, 180f, false)
        path.cubicTo(px + size, top + size * 0.75f, px + size * 0.35f, py - size * 0.8f, px, py)
        path.close()
        fill.color = color
        fill.alpha = alpha
        canvas.drawPath(path, fill)
        line.color = Color.argb(0xCC, 0x11, 0x0F, 0x2E)
        line.alpha = alpha
        line.strokeWidth = density
        canvas.drawPath(path, line)
        fill.color = Color.WHITE
        fill.alpha = alpha
        canvas.drawCircle(px, top, size * 0.36f, fill)
        if (label != null) {
            val w = text.measureText(label)
            val left = (px - w / 2).coerceIn(4 * density, max(4 * density, width - w - 4 * density))
            val above = top - size - 5 * density
            canvas.drawText(label, left, if (above > 14 * density) above else py + 16 * density, text)
        }
    }

    private fun drawGrid(canvas: Canvas) {
        line.color = Color.argb(0x1F, 0x7F, 0xD6, 0xF5)
        line.strokeWidth = density
        val step = 34 * density
        var gx = ((offsetX % step) + step) % step
        while (gx < width) { canvas.drawLine(gx, 0f, gx, height.toFloat(), line); gx += step }
        var gy = ((offsetY % step) + step) % step
        while (gy < height) { canvas.drawLine(0f, gy, width.toFloat(), gy, line); gy += step }
    }

    private fun drawScaleBar(canvas: Canvas) {
        val miles = SCALE_STEPS.lastOrNull { it * 1609.34f * scale <= width * 0.3f } ?: SCALE_STEPS.first()
        val w = miles * 1609.34f * scale
        val y = height - 12 * density
        val x = 12 * density
        line.color = Color.argb(0xB0, 255, 255, 255)
        line.strokeWidth = 1.5f * density
        canvas.drawLine(x, y, x + w, y, line)
        canvas.drawLine(x, y - 4 * density, x, y, line)
        canvas.drawLine(x + w, y - 4 * density, x + w, y, line)
        val name = if (miles < 1) String.format(Locale.US, "%s mi", miles.toString().trimEnd('0')) else "${miles.toInt()} mi"
        canvas.drawText(name, x, y - 7 * density, text)
    }

    private companion object {
        val SCALE_STEPS = floatArrayOf(0.05f, 0.1f, 0.25f, 0.5f, 1f, 2f, 5f, 10f, 20f, 50f)
    }
}
