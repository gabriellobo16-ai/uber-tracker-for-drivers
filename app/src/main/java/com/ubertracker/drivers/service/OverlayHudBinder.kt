package com.ubertracker.drivers.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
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
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.TextView
import com.ubertracker.drivers.R
import com.ubertracker.drivers.engine.DemandLevel
import com.ubertracker.drivers.engine.DemandSnapshot
import com.ubertracker.drivers.engine.DropoffTag
import com.ubertracker.drivers.engine.HapticSignature
import com.ubertracker.drivers.engine.HudLayout
import com.ubertracker.drivers.engine.HudText
import com.ubertracker.drivers.engine.OfferEvaluation
import com.ubertracker.drivers.engine.ParsedOffer
import com.ubertracker.drivers.engine.RouteTag
import com.ubertracker.drivers.engine.ScreenArea
import com.ubertracker.drivers.engine.Verdict
import com.ubertracker.drivers.ui.LiquidBarView
import java.util.Locale
import kotlin.math.roundToInt

enum class CaptureState { OFF, READY, PAUSED, STOPPED, BLOCKED }

data class HudState(
    val uber: UberStatus?,
    val capture: CaptureState,
    val demand: DemandSnapshot,
    val bestZone: String,
    val anchor: String,
    val coach: String,
    val dodged: Int,
    /** Two lines about the ride being tracked, or null. */
    val ride: Pair<String, String>? = null,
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
    fun onResetGoal()
    fun readerStruggling(): Boolean
    fun onMoved(screen: String, x: Int, y: Int)
}

/**
 * The floating glass HUD. It never takes focus and only covers its own rectangle, so every touch
 * outside it goes to the app below, including Accept and Decline.
 */
class OverlayHudBinder(
    service: Context,
    private val savedPosition: (screen: String) -> Pair<Int, Int>?,
    private val actions: HudActions,
) {
    /** On Android 11+ an overlay needs its own context to be told the right screen size after a fold. */
    private val context: Context = if (Build.VERSION.SDK_INT >= 30) {
        service.createDisplayContext(service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY))
            .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    } else service

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var area = measure()

    @SuppressLint("InflateParams") // A window root has no parent.
    private val root = LayoutInflater.from(ContextThemeWrapper(context, R.style.Theme_UberTracker))
        .inflate(R.layout.overlay_hud, null) as DraggableHudLayout

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }

    private var attached = false
    private var last: HudState? = null

    /** Screen position of the HUD, read by the capture thread. */
    @Volatile var bounds: Rect? = null
        private set

    private fun text(id: Int): TextView = root.findViewById(id)
    private fun view(id: Int): View = root.findViewById(id)

    fun show() {
        place()
        wire()
        root.foreground = GlowEdge(context, 16 * area.density, area.density)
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

    fun setVisible(visible: Boolean) {
        show(root, visible)
        handler.post(::keepOnScreen)
    }

    fun densityChanged(): Boolean = measure().density != area.density

    fun onScreenChanged() {
        val now = measure()
        if (!attached || now == area) return
        area = now
        place()
        windowManager.updateViewLayout(root, params)
        last?.let(::render)
        handler.post(::keepOnScreen)
    }

    /** The driver's own spot for this screen shape, or upper center. */
    private fun place() {
        params.width = HudLayout.widthPx(area)
        val (x, y) = savedPosition(area.key) ?: HudLayout.defaultPosition(area, params.width)
        params.x = x
        params.y = y
    }

    // ---- Content ----

    fun render(s: HudState) {
        last = s
        val status = text(R.id.hud_app_status)
        show(status, s.uber != null)
        s.uber?.let {
            chip(status, it.label, when (it) {
                UberStatus.UBER_ONLINE -> R.color.neon_green
                UberStatus.STANDBY -> R.color.text_secondary
                UberStatus.NO_USAGE_ACCESS -> R.color.neon_gold
            })
            status.isClickable = it == UberStatus.NO_USAGE_ACCESS
        }
        val (demand, demandColor) = when (s.demand.level) {
            DemandLevel.BUSY -> "BUSY" to R.color.neon_green
            DemandLevel.NORMAL -> "NORMAL" to R.color.neon_blue
            DemandLevel.SLOW -> "SLOW" to R.color.neon_gold
            DemandLevel.UNKNOWN -> "LEARNING" to R.color.text_secondary
        }
        chip(text(R.id.hud_demand), demand, demandColor)

        text(R.id.hud_local_status).text =
            if (s.capture == CaptureState.READY || s.capture == CaptureState.OFF) "● Local Ready" else "● Paused"
        text(R.id.hud_goal).text = HudText.goal(s.demand)
        text(R.id.hud_pace).text = HudText.pace(s.demand)
        root.findViewById<LiquidBarView>(R.id.hud_progress).setEarnings(s.demand.earnedToday, s.demand.goal)
        text(R.id.hud_forecast).text = HudText.forecast(s.demand)
        text(R.id.hud_best_zone).text = s.bestZone
        text(R.id.hud_anchor).text = s.anchor
        text(R.id.hud_coach).apply {
            text = s.coach.ifEmpty { "Coach: watching" }
            setTextColor(context.getColor(if (s.coach.isEmpty()) R.color.text_secondary else R.color.neon_green))
        }
        text(R.id.hud_dodged).text = String.format(Locale.US, "Dodged: %d", s.dodged)
        val ride = text(R.id.hud_ride)
        show(ride, s.ride != null)
        s.ride?.let { (title, progress) ->
            ride.text = "$title\n$progress"
            ride.background = glass(R.color.neon_green, 12f)
        }
        text(R.id.action_log).text = if (s.ride != null) "Done" else "Log"
        showDetails()

        val banner = text(R.id.hud_banner)
        show(banner, s.capture == CaptureState.STOPPED || s.capture == CaptureState.BLOCKED)
        if (s.capture == CaptureState.STOPPED) banner.setText(R.string.rearm)
        else banner.text = "This screen can't be read. Tap for the manual calculator."
        banner.background = glass(R.color.neon_gold, 12f)
        banner.setOnClickListener { if (s.capture == CaptureState.STOPPED) actions.onRearm() else actions.onManual() }
    }

    /** Sideways phones hide the planning rows while an offer is up. */
    private fun showDetails() {
        val visible = !(HudLayout.isShort(area) && view(R.id.hud_verdict).visibility == View.VISIBLE)
        for (id in DETAIL_ROWS) show(view(id), visible)
    }

    fun showOffer(offer: ParsedOffer, e: OfferEvaluation, deadhead: Double) {
        val card = view(R.id.hud_verdict)
        val (title, color) = when (e.verdict) {
            Verdict.ACCEPT -> "YES · ACCEPT" to R.color.neon_green
            Verdict.DECLINE -> "NO · DECLINE" to R.color.neon_red
            Verdict.CHECK -> "CHECK · MANUAL" to R.color.neon_gold
        }
        card.background = glass(color, 16f)
        text(R.id.verdict_title).apply {
            text = title
            setTextColor(context.getColor(color))
            setShadowLayer(14f, 0f, 0f, context.getColor(color) and 0x00FFFFFF or (0x99 shl 24))
        }
        text(R.id.verdict_fare).text = HudText.fareAndMiles(offer)
        val split = HudText.milesSplit(offer)
        text(R.id.verdict_miles).text = split
        show(text(R.id.verdict_miles), split != null)
        text(R.id.verdict_numbers).text = HudText.numbers(e)
        show(text(R.id.verdict_numbers), e.netHourly != null)
        text(R.id.verdict_reason).text = HudText.detail(e)

        chip(text(R.id.chip_deadhead), String.format(Locale.US, "%.1fx DEADHEAD", deadhead),
            if (deadhead > 1) R.color.neon_gold else R.color.text_primary)
        val drop = text(R.id.tag_drop)
        show(drop, e.dropoffTag == DropoffTag.DEAD || e.dropoffTag == DropoffTag.HIGH)
        if (e.dropoffTag == DropoffTag.HIGH) chip(drop, "SAFE DROP", R.color.neon_green)
        else chip(drop, if (e.extraMinutes >= 1) "DEAD DROP (+${e.extraMinutes.roundToInt()}m)" else "DEAD DROP", R.color.neon_red)
        val route = text(R.id.tag_route)
        show(route, e.route == RouteTag.TOWARD_HOME || e.route == RouteTag.AWAY)
        if (e.route == RouteTag.TOWARD_HOME) chip(route, "TOWARD HOME", R.color.neon_green)
        else chip(route, "AWAY", R.color.neon_gold)

        card.visibility = View.VISIBLE
        showDetails()
        handler.removeCallbacks(collapse)
        handler.postDelayed(collapse, COLLAPSE_MS)
    }

    private val collapse = Runnable { hideOffer() }

    fun hideOffer() {
        view(R.id.hud_verdict).visibility = View.GONE
        view(R.id.hud_tips).visibility = View.GONE
        showDetails()
    }

    private val forgetReset = Runnable {
        view(R.id.hud_reset).isSelected = false
        text(R.id.hud_reset).text = "Reset"
        text(R.id.hud_reset).setTextColor(context.getColor(R.color.text_primary))
    }

    private fun wire() {
        text(R.id.hud_app_status).setOnClickListener { actions.onUsageAccess() }
        text(R.id.hud_app_status).isClickable = false
        view(R.id.hud_best_zone).setOnClickListener { actions.onEditDestination() }
        view(R.id.hud_anchor).setOnClickListener { actions.onEditDestination() }
        view(R.id.hud_pace).setOnClickListener { actions.onEditDestination() }
        view(R.id.chip_deadhead).setOnClickListener { actions.onDeadhead() }
        root.findViewById<LiquidBarView>(R.id.hud_progress).holdStill = actions::readerStruggling
        // Two taps, so a stray touch while driving can't clear the count.
        view(R.id.hud_reset).setOnClickListener {
            handler.removeCallbacks(forgetReset)
            if (it.isSelected) {
                forgetReset.run()
                actions.onResetGoal()
            } else {
                it.isSelected = true
                text(R.id.hud_reset).text = "Sure?"
                text(R.id.hud_reset).setTextColor(context.getColor(R.color.neon_gold))
                handler.postDelayed(forgetReset, RESET_MS)
            }
        }
        view(R.id.action_log).setOnClickListener { actions.onLog() }
        view(R.id.action_undo).setOnClickListener { actions.onUndo() }
        view(R.id.action_manual).setOnClickListener { actions.onManual() }
        val tips = view(R.id.hud_tips)
        view(R.id.action_tip).setOnClickListener { show(tips, tips.visibility != View.VISIBLE) }
        mapOf(R.id.tip_1 to 1.0, R.id.tip_2 to 2.0, R.id.tip_5 to 5.0, R.id.tip_10 to 10.0).forEach { (id, amount) ->
            view(id).setOnClickListener {
                tips.visibility = View.GONE
                actions.onTip(amount)
            }
        }
        var startX = 0
        var startY = 0
        root.onDragStart = {
            startX = params.x
            startY = params.y
        }
        root.onDrag = { dx, dy -> moveTo(startX + dx, startY + dy) }
        root.onDragEnd = { actions.onMoved(area.key, params.x, params.y) }
    }

    // ---- Glass ----

    private fun show(v: View, visible: Boolean) {
        v.visibility = if (visible) View.VISIBLE else View.GONE
    }

    private fun chip(v: TextView, label: String, color: Int) {
        v.text = label
        v.setTextColor(context.getColor(color))
        v.background = glass(color, 20f)
    }

    /** Smoked glass with a hint of [color] in it and a thin glowing edge. */
    private fun glass(color: Int, radiusDp: Float): GradientDrawable {
        val c = context.getColor(color)
        fun shade(of: Int, base: Int) = base + of / 8
        val fill = Color.argb(0xA6, shade(Color.red(c), 12), shade(Color.green(c), 12), shade(Color.blue(c), 34))
        return GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusDp * area.density
            setStroke(area.density.roundToInt().coerceAtLeast(1), Color.argb(0x80, Color.red(c), Color.green(c), Color.blue(c)))
        }
    }

    // ---- Position ----

    private fun moveTo(x: Int, y: Int) {
        if (!attached) return
        if (root.visibility != View.VISIBLE) return recordBounds() // no size to clamp against
        val (newX, newY) = HudLayout.clamp(area, x, y, root.width, root.height)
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
        if (root.visibility != View.VISIBLE) {
            bounds = null
            return
        }
        val at = IntArray(2)
        root.getLocationOnScreen(at)
        bounds = Rect(at[0], at[1], at[0] + root.width, at[1] + root.height)
    }

    private fun measure(): ScreenArea {
        if (Build.VERSION.SDK_INT >= 30) {
            val m = windowManager.currentWindowMetrics
            val bars = m.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            val b = m.bounds
            return ScreenArea(
                b.width(), b.height(), context.resources.displayMetrics.density,
                bars.left, bars.top, b.width() - bars.right, b.height() - bars.bottom,
            )
        }
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
        return ScreenArea(m.widthPixels, m.heightPixels, m.density, top = (24 * m.density).toInt())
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
        const val RESET_MS = 4_000L
        val DETAIL_ROWS = intArrayOf(
            R.id.hud_forecast, R.id.hud_best_zone, R.id.hud_anchor, R.id.hud_coach, R.id.hud_dodged,
        )
    }
}
