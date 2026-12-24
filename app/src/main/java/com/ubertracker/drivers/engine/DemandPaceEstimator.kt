package com.ubertracker.drivers.engine

import java.time.Instant
import java.time.ZoneId
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class DemandSnapshot(
    val level: DemandLevel,
    val earnedToday: Double,
    val goal: Double,
    val remaining: Double,
    val percent: Int,
    /** Null when the finish time is unset or has passed. */
    val requiredHourly: Double?,
    val shiftOver: Boolean,
    /** Null until there is enough real data to forecast. */
    val forecast: ClosedFloatingPointRange<Double>?,
)

/** Demand and forecast, computed only from what this driver has seen. */
class DemandPaceEstimator(private val zoneId: ZoneId = ZoneId.systemDefault()) {

    fun estimate(
        nowMs: Long,
        samples: List<OfferSample>,
        buckets: List<HourBucket>,
        config: DriverConfig,
        earnedToday: Double,
        onlineMinutesToday: Int,
        onlineMinutesInWindow: Int,
        hoursLeft: Double?,
        /** Differs from [earnedToday] after a goal reset. Used for today's hourly pace. */
        earnedAllDay: Double = earnedToday,
    ): DemandSnapshot {
        val level = classify(nowMs, samples, buckets, onlineMinutesInWindow)
        val remaining = max(0.0, config.dailyGoal - earnedToday)
        val percent = if (config.dailyGoal <= 0) 100
        else min(100, (earnedToday / config.dailyGoal * 100).toInt())
        return DemandSnapshot(
            level = level,
            earnedToday = earnedToday,
            goal = config.dailyGoal,
            remaining = remaining,
            percent = percent,
            requiredHourly = hoursLeft?.takeIf { it > 0 }?.let { remaining / max(it, 0.25) },
            shiftOver = hoursLeft != null && hoursLeft <= 0,
            forecast = forecast(nowMs, samples, buckets, earnedToday, earnedAllDay, onlineMinutesToday, hoursLeft),
        )
    }

    fun classify(nowMs: Long, samples: List<OfferSample>, buckets: List<HourBucket>, onlineMinutesInWindow: Int): DemandLevel {
        if (onlineMinutesInWindow < MIN_WINDOW_MINUTES) return DemandLevel.UNKNOWN
        val now = Instant.ofEpochMilli(nowMs).atZone(zoneId)
        val today = now.toLocalDate().toEpochDay()
        val past = buckets.filter { !(it.epochDay == today && it.hour == now.hour) && it.epochDay <= today }

        // Prefer this weekday and hour, then this hour on any day, then everything.
        val slot = past.filter { it.dayOfWeek == now.dayOfWeek.value && it.hour == now.hour }
        val hour = past.filter { it.hour == now.hour }
        val baseline = when {
            slot.sumOf { it.onlineMinutes } >= MIN_SLOT_MINUTES -> slot
            hour.sumOf { it.onlineMinutes } >= MIN_HOUR_MINUTES -> hour
            past.sumOf { it.onlineMinutes } >= MIN_ALL_MINUTES -> past
            else -> return DemandLevel.UNKNOWN
        }
        val baseRate = baseline.sumOf { it.offers } * 60.0 / baseline.sumOf { it.onlineMinutes }
        if (baseRate <= 0) return DemandLevel.UNKNOWN

        val windowStart = nowMs - WINDOW_MS
        val recent = samples.filter { it.timestampMs in windowStart..nowMs }
        val older = samples.filter { it.timestampMs < windowStart }
        val countRatio = recent.size * 60.0 / onlineMinutesInWindow / baseRate
        val recentHourly = recent.mapNotNull(::grossHourly).median()
        val olderHourly = older.mapNotNull(::grossHourly).median()
        val score = if (recent.size >= 3 && older.size >= 10 && recentHourly != null && olderHourly != null && olderHourly > 0)
            0.65 * countRatio + 0.35 * (recentHourly / olderHourly)
        else countRatio
        return when {
            score >= 1.3 -> DemandLevel.BUSY
            score <= 0.7 -> DemandLevel.SLOW
            else -> DemandLevel.NORMAL
        }
    }

    private fun forecast(
        nowMs: Long, samples: List<OfferSample>, buckets: List<HourBucket>,
        earnedToday: Double, earnedAllDay: Double, onlineMinutesToday: Int, hoursLeft: Double?,
    ): ClosedFloatingPointRange<Double>? {
        if (hoursLeft == null) return null
        if (hoursLeft <= 0) return earnedToday..earnedToday

        val today = Instant.ofEpochMilli(nowMs).atZone(zoneId).toLocalDate().toEpochDay()
        val historyMinutes = buckets.filter { it.epochDay < today }.sumOf { it.onlineMinutes }
        val historyEarned = samples.filter { it.accepted && epochDay(it.timestampMs) < today }.sumOf { it.fare + it.tip }
        val history = if (historyMinutes >= MIN_ALL_MINUTES && historyEarned > 0) historyEarned * 60 / historyMinutes else null
        val current = if (onlineMinutesToday >= 45 && earnedAllDay > 0) earnedAllDay * 60 / onlineMinutesToday else null

        // Today's pace earns more weight as the shift goes on; it reaches 80% after four hours.
        val rate = when {
            history != null && current != null -> {
                val w = min(0.8, onlineMinutesToday / 300.0)
                w * current + (1 - w) * history
            }
            else -> history ?: current ?: return null
        }
        val spread = if (history != null && current != null) 0.15 else 0.25
        return (earnedToday + rate * hoursLeft * (1 - spread))..(earnedToday + rate * hoursLeft * (1 + spread))
    }

    private fun epochDay(ms: Long) = Instant.ofEpochMilli(ms).atZone(zoneId).toLocalDate().toEpochDay()
    private fun grossHourly(s: OfferSample): Double? = if (s.minutes > 0) s.fare * 60 / s.minutes else null

    companion object {
        const val WINDOW_MS = 45 * 60_000L
        const val MIN_WINDOW_MINUTES = 15
        const val MIN_SLOT_MINUTES = 90
        const val MIN_HOUR_MINUTES = 180
        const val MIN_ALL_MINUTES = 300
    }
}

/** Builds the exact strings on the HUD, kept here so they can be unit tested. */
object HudText {
    fun goal(d: DemandSnapshot): String =
        if (d.remaining <= 0) "Goal reached" else "Goal ${d.percent}% · $${kotlin.math.ceil(d.remaining).toInt()} left"

    /** The text on the goal bar: "$10 out of $198". Rounds down, so it never shows the goal early. */
    fun outOf(earned: Double, goal: Double): String = "$${earned.toInt()} out of $${goal.roundToInt()}"

    fun pace(d: DemandSnapshot): String = when {
        d.remaining <= 0 -> "Goal met"
        d.shiftOver -> "Finish time passed"
        d.requiredHourly == null -> "Set finish time"
        else -> "Need $${kotlin.math.ceil(d.requiredHourly).toInt()}/hr"
    }

    fun forecast(d: DemandSnapshot): String =
        d.forecast?.let { "Est. Today: $${it.start.roundToInt()}–$${it.endInclusive.roundToInt()}" }
            ?: "Est. Today: learning"

    /** "$2.14/mi · $34.80/hr (88% Match)". The hourly figure is after vehicle cost. */
    fun numbers(e: OfferEvaluation): String {
        val rates = listOfNotNull(e.grossPerMile?.let { "${money(it)}/mi" }, e.netHourly?.let { "${money(it)}/hr" })
        return rates.joinToString(" · ") + (e.match?.let { " ($it% Match)" } ?: "")
    }

    /** "$14.75 · 10.6 mi", the whole distance including the drive to the pickup. */
    fun fareAndMiles(o: ParsedOffer): String =
        "${o.fare?.let(::money) ?: "Fare ?"} · ${o.totalMiles?.let(::miles) ?: o.tripMiles?.let { "${miles(it)} trip" } ?: "? mi"}"

    fun milesSplit(o: ParsedOffer): String? {
        val pickup = o.pickupMiles ?: return null
        val trip = o.tripMiles ?: return null
        val minutes = o.totalMinutes?.let { " · ${it.roundToInt()} min" } ?: ""
        return "${miles(pickup)} to pickup + ${miles(trip)} trip$minutes"
    }

    fun miles(v: Double) = String.format(java.util.Locale.US, "%.1f mi", v)

    fun detail(e: OfferEvaluation): String =
        listOfNotNull(e.netProfit?.let { "Keep ${money(it)}" }, e.reason).joinToString(" · ")

    fun money(v: Double) =
        String.format(java.util.Locale.US, if (v < 0) "-$%.2f" else "$%.2f", kotlin.math.abs(v))
}
