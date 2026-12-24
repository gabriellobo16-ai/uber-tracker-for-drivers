package com.ubertracker.drivers.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.DisplayMetrics
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.TextView
import com.ubertracker.drivers.R
import com.ubertracker.drivers.engine.DemandLevel
import com.ubertracker.drivers.engine.DemandSnapshot
import com.ubertracker.drivers.engine.DropoffTag
import com.ubertracker.drivers.engine.HapticSignature
import com.ubertracker.drivers.engine.HudText
import com.ubertracker.drivers.engine.OfferEvaluation
import com.ubertracker.drivers.engine.RouteTag
import com.ubertracker.drivers.engine.Verdict
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

enum class CaptureState { OFF, READY, PAUSED, STOPPED, BLOCKED }

data class HudState(
    val pro: Boolean,
    val uber: UberStatus?,
    val capture: CaptureState,
    val demand: DemandSnapshot,
    val bestZone: String,
    val anchor: String,
    val coach: String,
    val dodged: Int,
)

interface HudActions {
    fun onUsageAccess()
    fun onEditDestination()
    fun onDeadhead()
    fun onLog()
    fun onUndo()
    fun onTip(amount: Double)
    fun onManual()
    fun onRearm()
    fun onMoved(x: Int, y: Int)
}

/**
 * The floating HUD. It never takes focus and only covers its own rectangle, so every touch outside
 * it goes to the app below, including Accept and Decline.
 */
class OverlayHudBinder(private val context: Context, private val actions: HudActions) {
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())

    @SuppressLint("InflateParams") // A window root has no parent.
    private val root: View = LayoutInflater.from(ContextThemeWrapper(context, R.style.Theme_UberTracker))
        .inflate(R.layout.overlay_hud, null)

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }

    private var attached = false

    /** Screen position of the HUD, read by the capture thread. */
    @Volatile var bounds: Rect? = null
        private set

    private fun text(id: Int): TextView = root.findViewById(id)
    private fun view(id: Int): View = root.findViewById(id)

    fun show(x: Int, y: Int) {
        params.x = x
        params.y = y
        params.width = hudWidth()
        wire()
        windowManager.addView(root, params)
        attached = true
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> handler.post(::keepOnScreen) }
    }

    fun remove() {
        handler.removeCallbacksAndMessages(null)
        if (attached) windowManager.removeView(root)
        attached = false
        bounds = null
    }

    fun onScreenChanged() {
        if (!attached) return
        params.width = hudWidth()
        windowManager.updateViewLayout(root, params)
        handler.post(::keepOnScreen)
    }

    // ---- Content ----

    fun render(s: HudState) {
        val status = text(R.id.hud_app_status)
        status.visibility = if (s.uber != null) View.VISIBLE else View.GONE
        s.uber?.let {
            status.text = it.label
            tint(status, when (it) {
                UberStatus.UBER_ONLINE -> R.color.yes
                UberStatus.STANDBY -> R.color.slate
                UberStatus.NO_USAGE_ACCESS -> R.color.check
            })
            status.isClickable = it == UberStatus.NO_USAGE_ACCESS
        }

        val demand = text(R.id.hud_demand)
        demand.visibility = if (s.pro) View.VISIBLE else View.GONE
        demand.text = s.demand.level.name
        tint(demand, when (s.demand.level) {
            DemandLevel.BUSY -> R.color.yes
            DemandLevel.NORMAL -> R.color.normal
            DemandLevel.SLOW -> R.color.check
            DemandLevel.UNKNOWN -> R.color.slate
        })

        text(R.id.hud_local_status).text =
            if (s.capture == CaptureState.READY || s.capture == CaptureState.OFF) "● Local Ready" else "● Paused"
        text(R.id.hud_goal).text = HudText.goal(s.demand)
        text(R.id.hud_pace).text = HudText.pace(s.demand)
        root.findViewById<ProgressBar>(R.id.hud_progress).progress = s.demand.percent

        val proRows = if (s.pro) View.VISIBLE else View.GONE
        view(R.id.hud_forecast).visibility = proRows
        view(R.id.hud_zone_row).visibility = proRows
        view(R.id.hud_coach_row).visibility = proRows
        text(R.id.hud_forecast).text = HudText.forecast(s.demand)
        text(R.id.hud_best_zone).text = s.bestZone
        text(R.id.hud_anchor).text = s.anchor
        text(R.id.hud_coach).text = s.coach
        text(R.id.hud_dodged).text = String.format(Locale.US, "Dodged: %d", s.dodged)

        val banner = text(R.id.hud_banner)
        when (s.capture) {
            CaptureState.STOPPED -> {
                banner.setText(R.string.rearm)
                banner.visibility = View.VISIBLE
            }
            CaptureState.BLOCKED -> {
                banner.text = "This screen can't be read. Tap for the manual calculator."
                banner.visibility = View.VISIBLE
            }
            else -> banner.visibility = View.GONE
        }
        banner.setOnClickListener { if (s.capture == CaptureState.STOPPED) actions.onRearm() else actions.onManual() }
    }

    fun showOffer(e: OfferEvaluation, deadhead: Double) {
        val card = view(R.id.hud_verdict)
        val (title, color) = when (e.verdict) {
            Verdict.ACCEPT -> "YES · ACCEPT" to R.color.yes
            Verdict.DECLINE -> "NO · DECLINE" to R.color.no
            Verdict.CHECK -> "CHECK · MANUAL" to R.color.check
        }
        text(R.id.verdict_title).text = title
        tint(card, color)
        text(R.id.verdict_numbers).apply {
            text = HudText.numbers(e)
            visibility = if (e.netHourly != null) View.VISIBLE else View.GONE
        }
        text(R.id.verdict_reason).text = e.reason
        text(R.id.chip_deadhead).text = String.format(Locale.US, "%.1fx", deadhead)

        val trap = text(R.id.tag_trap)
        trap.visibility = if (e.dropoffTag == DropoffTag.DEAD) View.VISIBLE else View.GONE
        trap.text = if (e.extraMinutes >= 1) "DEAD DROP (+${e.extraMinutes.roundToInt()}m)" else "DEAD DROP"

        val route = text(R.id.tag_route)
        route.visibility = if (e.route == RouteTag.TOWARD_HOME || e.route == RouteTag.AWAY) View.VISIBLE else View.GONE
        route.text = if (e.route == RouteTag.TOWARD_HOME) "TOWARD HOME" else "AWAY"

        card.visibility = View.VISIBLE
        handler.removeCallbacks(collapse)
        handler.postDelayed(collapse, COLLAPSE_MS)
    }

    private val collapse = Runnable { hideOffer() }

    fun hideOffer() {
        view(R.id.hud_verdict).visibility = View.GONE
        view(R.id.hud_tips).visibility = View.GONE
    }

    private fun wire() {
        text(R.id.hud_app_status).setOnClickListener { actions.onUsageAccess() }
        text(R.id.hud_app_status).isClickable = false
        view(R.id.hud_zone_row).setOnClickListener { actions.onEditDestination() }
        view(R.id.chip_deadhead).setOnClickListener { actions.onDeadhead() }
        view(R.id.action_log).setOnClickListener { actions.onLog() }
        view(R.id.action_undo).setOnClickListener { actions.onUndo() }
        view(R.id.action_manual).setOnClickListener { actions.onManual() }
        val tips = view(R.id.hud_tips)
        view(R.id.action_tip).setOnClickListener {
            tips.visibility = if (tips.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        mapOf(R.id.tip_1 to 1.0, R.id.tip_2 to 2.0, R.id.tip_5 to 5.0, R.id.tip_10 to 10.0).forEach { (id, amount) ->
            view(id).setOnClickListener {
                tips.visibility = View.GONE
                actions.onTip(amount)
            }
        }
        enableDrag()
    }

    // ---- Position ----

    @SuppressLint("ClickableViewAccessibility") // The strip itself has no click action.
    private fun enableDrag() {
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var startX = 0
        var startY = 0
        var downX = 0f
        var downY = 0f
        var dragging = false
        root.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    downX = e.rawX
                    downY = e.rawY
                    dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (abs(dx) > slop || abs(dy) > slop) dragging = true
                    if (dragging) moveTo(startX + dx.toInt(), startY + dy.toInt())
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) actions.onMoved(params.x, params.y)
            }
            true
        }
    }

    private fun moveTo(x: Int, y: Int) {
        if (!attached) return
        val m = screen()
        val newX = x.coerceIn(0, (m.widthPixels - root.width).coerceAtLeast(0))
        val newY = y.coerceIn(0, (m.heightPixels - root.height).coerceAtLeast(0))
        if (newX != params.x || newY != params.y) {
            params.x = newX
            params.y = newY
            windowManager.updateViewLayout(root, params)
        }
        handler.post(::recordBounds)
    }

    private fun keepOnScreen() = moveTo(params.x, params.y)

    private fun recordBounds() {
        if (!attached) return
        val at = IntArray(2)
        root.getLocationOnScreen(at)
        bounds = Rect(at[0], at[1], at[0] + root.width, at[1] + root.height)
    }

    private fun hudWidth(): Int {
        val m = screen()
        val margin = (16 * m.density).toInt()
        return min(m.widthPixels - margin, (MAX_WIDTH_DP * m.density).toInt())
    }

    @Suppress("DEPRECATION")
    private fun screen(): DisplayMetrics = DisplayMetrics().also {
        context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(it)
    }

    private fun tint(v: View, color: Int) {
        v.backgroundTintList = ColorStateList.valueOf(context.getColor(color))
    }

    // ---- Haptics ----

    fun vibrate(signature: HapticSignature) {
        val vibrator = if (Build.VERSION.SDK_INT >= 31) {
            context.getSystemService(VibratorManager::class.java).defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }
        if (!vibrator.hasVibrator()) return
        // Pairs of off/on milliseconds. Length carries the pattern on phones without amplitude control.
        val (timings, strength) = when (signature) {
            HapticSignature.TRIPLE_CRISP -> longArrayOf(0, 35, 80, 35, 80, 35) to 200
            HapticSignature.DOUBLE_CRISP -> longArrayOf(0, 35, 80, 35) to 200
            HapticSignature.DOUBLE_HEAVY -> longArrayOf(0, 180, 120, 180) to 255
            HapticSignature.SINGLE_HEAVY -> longArrayOf(0, 220) to 255
            HapticSignature.SOFT_TAP -> longArrayOf(0, 25) to 80
        }
        val amplitudes = IntArray(timings.size) { if (it % 2 == 1) strength else 0 }
        vibrator.vibrate(
            if (vibrator.hasAmplitudeControl()) VibrationEffect.createWaveform(timings, amplitudes, -1)
            else VibrationEffect.createWaveform(timings, -1),
        )
    }

    private companion object {
        const val COLLAPSE_MS = 18_000L
        const val MAX_WIDTH_DP = 400
    }
}
