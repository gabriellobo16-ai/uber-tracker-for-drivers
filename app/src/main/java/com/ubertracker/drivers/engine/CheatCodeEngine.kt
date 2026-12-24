package com.ubertracker.drivers.engine

import kotlin.math.max
import kotlin.math.roundToInt

data class OfferEvaluation(
    val verdict: Verdict,
    val netProfit: Double?,
    val netHourly: Double?,
    val grossPerMile: Double?,
    val dropoffTag: DropoffTag,
    /** Empty minutes and miles this drop-off is expected to add. */
    val extraMinutes: Double,
    val extraMiles: Double,
    val route: RouteTag,
    val closerMode: Boolean,
    val reason: String,
    val haptic: HapticSignature,
    /** 0-99. 50 is exactly at the driver's floors, so YES is always 50 or more and NO is always below. */
    val match: Int? = null,
)

sealed interface CoachAdvice {
    val text: String

    /** Not idle long enough to say anything. */
    data object None : CoachAdvice { override val text = "" }
    data object Hold : CoachAdvice { override val text = "HOLD HERE" }
    data object Learning : CoachAdvice { override val text = "LEARNING ZONES" }
    data class Shift(val zone: String, val gainPerHour: Double) : CoachAdvice {
        override val text = "SHIFT → $zone (+$${gainPerHour.roundToInt()}/hr)"
    }
}

/** Net-profit math, trap-ride detection and the positioning coach. */
class CheatCodeEngine(
    private val zoneEngine: ZoneAndDestinationEngine,
    private val config: DriverConfig,
) {
    /** How good a drop-off area is for getting the next ride, from the driver's own waits there. */
    fun dropoffTag(zone: Zone?): DropoffTag {
        if (zone == null) return DropoffTag.UNKNOWN
        val wait = zoneEngine.averageWait(zone.key) ?: return DropoffTag.UNKNOWN
        val hourly = zoneEngine.scoreOf(zone.key)?.expectedHourly
        return when {
            wait >= DEAD_WAIT_MINUTES -> DropoffTag.DEAD
            hourly != null && hourly < config.minHourly * 0.5 -> DropoffTag.DEAD
            wait <= HIGH_WAIT_MINUTES && hourly != null && hourly >= config.minHourly -> DropoffTag.HIGH
            else -> DropoffTag.MED
        }
    }

    fun evaluate(
        offer: ParsedOffer,
        demand: DemandLevelInput,
        driverLocation: GeoPoint?,
        anchor: DestinationAnchor?,
        deadhead: Double = 1.0,
        closerMode: Boolean = false,
    ): OfferEvaluation {
        val fare = offer.fare
        val miles = offer.totalMiles
        val minutes = offer.totalMinutes
        val dropZone = zoneEngine.zoneForText(offer.dropoffArea)
        val tag = dropoffTag(dropZone)
        val route = zoneEngine.assessRoute(driverLocation, dropZone, anchor)

        if (!offer.isComplete || fare == null || miles == null || minutes == null) {
            return OfferEvaluation(
                Verdict.CHECK, null, null, null, tag, 0.0, 0.0, route.tag, closerMode,
                "Could not read ${offer.missing.joinToString(", ")}", HapticSignature.SOFT_TAP,
            )
        }

        // The chip is the driver's own estimate of empty return; the trap estimate comes from data.
        // They describe the same empty miles, so take the larger one instead of adding them.
        val trap = if (tag == DropoffTag.DEAD) returnTrip(dropZone!!) else null
        val chipMiles = (deadhead - 1.0) * (offer.tripMiles ?: 0.0)
        val chipMinutes = (deadhead - 1.0) * (offer.tripMinutes ?: 0.0)
        val extraMiles = max(chipMiles, trap?.first ?: 0.0)
        val extraMinutes = max(chipMinutes, trap?.second ?: 0.0)

        val net = fare - (miles + extraMiles) * config.costPerMile
        val netHourly = net * 60 / (minutes + extraMinutes)
        val perMile = if (miles + extraMiles > 0) fare / (miles + extraMiles) else null

        val routeFactor = when {
            !closerMode -> 1.0
            route.tag == RouteTag.TOWARD_HOME -> CLOSER_BOOST
            route.tag == RouteTag.AWAY -> AWAY_PENALTY
            else -> 1.0
        }
        val hourlyFloor = config.minHourly * demand.floorMultiplier
        val mileFloor = config.minPerMile * demand.floorMultiplier
        val hourlyOk = netHourly * routeFactor >= hourlyFloor
        val mileOk = perMile == null || perMile * routeFactor >= mileFloor
        val accept = net > 0 && hourlyOk && mileOk

        // How far the weaker of the two numbers is from its floor.
        val ratio = minOf(
            if (hourlyFloor > 0) netHourly * routeFactor / hourlyFloor else 2.0,
            if (mileFloor > 0 && perMile != null) perMile * routeFactor / mileFloor else 2.0,
        )
        val match = (ratio * 50).toInt().let { if (accept) it.coerceIn(50, 99) else it.coerceIn(0, 49) }

        val reason = when {
            accept && closerMode && route.tag == RouteTag.TOWARD_HOME ->
                "Heads home, ${route.milesCloser!!.roundToInt()} mi closer"
            accept -> "Beats your $${hourlyFloor.roundToInt()}/hr floor"
            trap != null -> "Drop-off usually leaves you waiting or driving back empty"
            closerMode && route.tag == RouteTag.AWAY -> "Takes you away from home near the end of your shift"
            !hourlyOk -> "Under your $${hourlyFloor.roundToInt()}/hr floor"
            !mileOk -> "Under your per-mile floor"
            else -> "Costs more than it pays"
        }
        val haptic = when {
            accept && closerMode && route.tag == RouteTag.TOWARD_HOME -> HapticSignature.TRIPLE_CRISP
            accept -> HapticSignature.DOUBLE_CRISP
            tag == DropoffTag.DEAD -> HapticSignature.DOUBLE_HEAVY
            else -> HapticSignature.SINGLE_HEAVY
        }
        return OfferEvaluation(
            if (accept) Verdict.ACCEPT else Verdict.DECLINE,
            net, netHourly, perMile, tag, extraMinutes, extraMiles, route.tag, closerMode, reason, haptic, match,
        )
    }

    /**
     * Empty miles and minutes back to the nearest area that is known not to be dead. Without a mapped
     * alternative the driver still loses the usual wait there, which is a measured number.
     */
    private fun returnTrip(dropZone: Zone): Pair<Double, Double> {
        val wait = zoneEngine.averageWait(dropZone.key) ?: 0.0
        val from = dropZone.center ?: return 0.0 to wait
        val nearest = zoneEngine.zones
            .filter { it.key != dropZone.key && it.center != null }
            .filter { dropoffTag(it).let { t -> t == DropoffTag.HIGH || t == DropoffTag.MED } }
            .minOfOrNull { zoneEngine.roadMiles(from, it.center!!) }
            ?: return 0.0 to wait
        return nearest to nearest / zoneEngine.averageMph * 60
    }

    fun coach(idleMinutes: Double, location: GeoPoint?): CoachAdvice {
        if (idleMinutes < IDLE_BEFORE_COACHING) return CoachAdvice.None
        val here = zoneEngine.zoneAt(location)
        val current = zoneEngine.scoreOf(here?.key) ?: return CoachAdvice.Learning
        val moves = zoneEngine.scores.filter { it.zone.key != current.zone.key && it.zone.center != null }
        if (moves.isEmpty()) return CoachAdvice.Learning

        val best = moves.map { candidate ->
            val miles = zoneEngine.roadMiles(location!!, candidate.zone.center!!)
            val hours = miles / zoneEngine.averageMph
            // Over the next hour: better rate for the time left after driving, minus what is lost
            // by not waiting here, minus the cost of the empty miles.
            val gain = candidate.expectedHourly * (1 - hours).coerceAtLeast(0.0) -
                current.expectedHourly - miles * config.costPerMile
            candidate to gain
        }.maxBy { it.second }
        return if (best.second >= MIN_SHIFT_GAIN) CoachAdvice.Shift(best.first.zone.label, best.second) else CoachAdvice.Hold
    }

    companion object {
        const val DEAD_WAIT_MINUTES = 15.0
        const val HIGH_WAIT_MINUTES = 6.0
        const val IDLE_BEFORE_COACHING = 5.0
        const val MIN_SHIFT_GAIN = 2.0
        const val CLOSER_BOOST = 1.25
        const val AWAY_PENALTY = 0.70
    }
}

/** The part of the demand snapshot that changes a verdict. */
data class DemandLevelInput(val level: DemandLevel, val floorMultiplier: Double) {
    companion object {
        val UNKNOWN = DemandLevelInput(DemandLevel.UNKNOWN, 1.0)
    }
}

/** Offers turned down that the engine also said to decline. */
object DodgeCounter {
    fun count(verdicts: List<Pair<Verdict, Boolean>>): Int =
        verdicts.count { (verdict, accepted) -> verdict == Verdict.DECLINE && !accepted }
}

/** Decides whether a captured frame is worth sending to OCR. */
class FrameDeduper(private val threshold: Int = 8) {
    private var last: IntArray? = null

    /** [luma] is a small grayscale thumbnail with values 0..255. */
    fun isNew(luma: IntArray): Boolean {
        val prev = last
        val changed = prev == null || prev.size != luma.size ||
            luma.indices.any { kotlin.math.abs(luma[it] - prev[it]) >= threshold }
        if (changed) last = luma
        return changed
    }

    fun reset() { last = null }

    companion object {
        /** Apps that block screen capture arrive as solid black. */
        fun isBlank(luma: IntArray): Boolean = luma.isNotEmpty() && luma.all { it <= 4 }
    }
}
