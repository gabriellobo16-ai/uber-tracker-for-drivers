package com.ubertracker.drivers.service

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.constraintlayout.widget.ConstraintLayout
import kotlin.math.abs

/** Lets a drag start anywhere on the HUD, buttons included. A press that does not move is still a tap. */
class DraggableHudLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    ConstraintLayout(context, attrs) {

    var onDragStart: () -> Unit = {}
    /** Total movement since the drag started. */
    var onDrag: (dx: Int, dy: Int) -> Unit = { _, _ -> }
    var onDragEnd: () -> Unit = {}

    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean = track(e)

    @SuppressLint("ClickableViewAccessibility") // The background itself has no click action.
    override fun onTouchEvent(e: MotionEvent): Boolean {
        track(e)
        return true
    }

    private fun track(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Raw coordinates, because the window moves under the finger.
                downX = e.rawX
                downY = e.rawY
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.rawX - downX
                val dy = e.rawY - downY
                if (!dragging && (abs(dx) > slop || abs(dy) > slop)) {
                    dragging = true
                    onDragStart()
                }
                if (dragging) onDrag(dx.toInt(), dy.toInt())
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                onDragEnd()
                return true
            }
        }
        return dragging
    }
}
