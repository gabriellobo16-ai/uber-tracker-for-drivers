package com.ubertracker.drivers.engine

import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

/** One recorded position. [newStretch] marks the first one after going online. */
data class TrackPoint(val timeMs: Long, val at: GeoPoint, val newStretch: Boolean = false)

data class RideRecord(
    val id: Long,
    val timeMs: Long,
    val fare: Double?,
    val tip: Double,
    val pickupMiles: Double?,
    val pickupMinutes: Double?,
    val tripMiles: Double?,
    val tripMinutes: Double?,
    val pickup: String?,
    val dropoff: String?,
    val accepted: Boolean,
    val manual: Boolean = false,
    /** Where the driver was when the offer came in. */
    val seenAt: GeoPoint? = null,
    val inProgress: Boolean = false,
    /** Known exactly when the ride was tracked automatically. */
    val pickedUpMs: Long? = null,
    val completedMs: Long? = null,
)

/** [id] is null for days recorded before shifts were saved. Those have rides but no route. */
data class Shift(val id: Long?, val startMs: Long, val endMs: Long, val rides: List<RideRecord> = emptyList())

object ShiftAssembler {
    /** Puts every ride in a shift, newest shift first. Rides outside any shift join one from the same day. */
    fun assemble(shifts: List<Shift>, rides: List<RideRecord>, clock: ShiftClock): List<Shift> {
        val sorted = shifts.sortedBy { it.startMs }
        val inShift = mutableMapOf<Long, MutableList<RideRecord>>()
        val loose = mutableListOf<RideRecord>()
        for (ride in rides) {
            val home = sorted.lastOrNull { ride.timeMs in it.startMs..it.endMs }
                ?: sorted.filter { clock.dayStartMs(it.startMs) == clock.dayStartMs(ride.timeMs) }
                    .minByOrNull { minOf(abs(it.startMs - ride.timeMs), abs(it.endMs - ride.timeMs)) }
            if (home?.id != null) inShift.getOrPut(home.id) { mutableListOf() } += ride else loose += ride
        }
        val recorded = sorted.map { s -> s.copy(rides = inShift[s.id].orEmpty().sortedByDescending { it.timeMs }) }
        val older = loose.groupBy { clock.dayStartMs(it.timeMs) }.values.map { day ->
            Shift(null, day.minOf { it.timeMs }, day.maxOf { it.timeMs }, day.sortedByDescending { it.timeMs })
        }
        return (recorded + older).sortedByDescending { it.startMs }
    }
}

enum class LegKind { RIDE, CRUISE, OFFLINE }

/** Part of the route, as positions [from]..[to] in the track. Neighboring legs share a position. */
data class RouteLeg(val kind: LegKind, val from: Int, val to: Int, val rideId: Long? = null)

/** Track positions for one accepted ride. */
data class RideStops(val accepted: Int, val pickup: Int, val dropoff: Int)

data class ShiftRoute(val points: List<TrackPoint>, val legs: List<RouteLeg>, val stops: Map<Long, RideStops>, val miles: Double)

/**
 * Splits a shift's track into rides and the driving between them.
 *
 * Offer cards give addresses but no coordinates, and looking an address up needs the internet. So
 * pickups and drop-offs are found in the track itself: the place where the car stood still that best
 * fits the time and distance printed on the card.
 */
object ShiftRouteBuilder {
    private const val DWELL_MS = 40_000L
    private const val DWELL_MILES = 0.12
    private const val MINUTE = 60_000.0

    fun build(points: List<TrackPoint>, rides: List<RideRecord>): ShiftRoute {
        if (points.size < 2) return ShiftRoute(points, emptyList(), emptyMap(), 0.0)
        val along = DoubleArray(points.size) // miles driven up to each position
        for (i in 1 until points.size) {
            val step = if (points[i].newStretch) 0.0 else ZoneAndDestinationEngine.milesBetween(points[i - 1].at, points[i].at)
            along[i] = along[i - 1] + step
        }

        val stops = linkedMapOf<Long, RideStops>()
        var free = 0
        for (ride in rides.filter { it.accepted && !it.manual }.sortedBy { it.timeMs }) {
            val start = points.indexOfFirst { it.timeMs >= ride.timeMs }.takeIf { it >= 0 } ?: continue
            val accepted = maxOf(start, free)
            val pickup = ride.pickedUpMs?.let { positionAt(points, it, accepted) }
                ?: findStop(points, along, accepted, points[accepted].timeMs, ride.pickupMinutes, ride.pickupMiles) ?: continue
            val dropoff = ride.completedMs?.let { positionAt(points, it, pickup) }
                ?: findStop(points, along, pickup, leaves(points, pickup), ride.tripMinutes, ride.tripMiles)
                ?: points.lastIndex // still driving, or went offline on the way
            if (dropoff <= pickup) continue
            stops[ride.id] = RideStops(accepted, pickup, dropoff)
            free = dropoff
        }

        val legs = mutableListOf<RouteLeg>()
        var at = 0
        for ((id, s) in stops) {
            addDriving(points, legs, at, s.pickup)
            legs += RouteLeg(LegKind.RIDE, s.pickup, s.dropoff, id)
            at = s.dropoff
        }
        addDriving(points, legs, at, points.lastIndex)
        return ShiftRoute(points, legs, stops, along.last())
    }

    /** A gap while offline is drawn as a link but was not measured, so it adds no miles. */
    private fun addDriving(points: List<TrackPoint>, legs: MutableList<RouteLeg>, from: Int, to: Int) {
        var start = from
        for (i in from + 1..to) if (points[i].newStretch) {
            if (i - 1 > start) legs += RouteLeg(LegKind.CRUISE, start, i - 1)
            legs += RouteLeg(LegKind.OFFLINE, i - 1, i)
            start = i
        }
        if (to > start) legs += RouteLeg(LegKind.CRUISE, start, to)
    }

    private fun waits(points: List<TrackPoint>, i: Int): Boolean {
        val next = points.getOrNull(i + 1) ?: return false
        return !next.newStretch && next.timeMs - points[i].timeMs >= DWELL_MS &&
            ZoneAndDestinationEngine.milesBetween(points[i].at, next.at) <= DWELL_MILES
    }

    /** The recorder only saves movement, so a stop shows up as a long pause before the next position. */
    private fun leaves(points: List<TrackPoint>, i: Int) = if (waits(points, i)) points[i + 1].timeMs else points[i].timeMs

    private fun positionAt(points: List<TrackPoint>, timeMs: Long, from: Int): Int =
        points.indexOfLast { it.timeMs <= timeMs }.coerceAtLeast(from)

    /** Null when the shift ended before the stop could have happened. */
    private fun findStop(
        points: List<TrackPoint>, along: DoubleArray, from: Int, fromMs: Long, minutes: Double?, miles: Double?,
    ): Int? {
        val expectedMinutes = minutes ?: return null
        val expected = fromMs + (expectedMinutes * MINUTE).toLong()
        val earliest = expected - (maxOf(3.0, expectedMinutes * 0.45) * MINUTE).toLong()
        val latest = expected + (maxOf(6.0, expectedMinutes * 0.8) * MINUTE).toLong()
        val best = (from..points.lastIndex)
            .filter { points[it].timeMs in earliest..latest && waits(points, it) }
            .minByOrNull { i ->
                val timeError = abs(points[i].timeMs - expected) / MINUTE / (expectedMinutes + 3)
                val mileError = if (miles == null) 0.0 else abs(along[i] - along[from] - miles) / (miles + 0.5)
                timeError + mileError
            }
        if (best != null) return best
        if (points.last().timeMs < expected) return null
        return (from..points.lastIndex).minByOrNull { abs(points[it].timeMs - expected) }
    }
}

/** Drops readings that are too vague or impossible, which would draw spikes across the map. */
object TrackFilter {
    private const val MAX_ACCURACY_METERS = 60f
    private const val MAX_MPH = 130.0

    fun keep(last: TrackPoint?, next: TrackPoint, accuracyMeters: Float): Boolean {
        if (accuracyMeters > MAX_ACCURACY_METERS) return false
        if (last == null || next.newStretch) return true
        val hours = (next.timeMs - last.timeMs) / 3_600_000.0
        if (hours <= 0) return false
        return ZoneAndDestinationEngine.milesBetween(last.at, next.at) / hours <= MAX_MPH
    }
}

object HistoryText {
    fun date(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String = format(ms, "EEE, MMM d", zone)
    fun time(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String = format(ms, "h:mm a", zone)
    fun rideTime(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String = format(ms, "EEE, MMM d · h:mm a", zone)
    private fun format(ms: Long, pattern: String, zone: ZoneId) =
        java.time.format.DateTimeFormatter.ofPattern(pattern, java.util.Locale.US).format(Instant.ofEpochMilli(ms).atZone(zone))

    fun fare(r: RideRecord): String = r.fare?.let { String.format(java.util.Locale.US, "$%.2f", it) } ?: "Fare not read"

    fun tip(r: RideRecord): String? = if (r.tip > 0) String.format(java.util.Locale.US, "+ $%.2f tip", r.tip) else null

    fun tripMiles(r: RideRecord): String =
        r.tripMiles?.let { String.format(java.util.Locale.US, "%.1f mi trip", it) } ?: "Miles not read"
}
