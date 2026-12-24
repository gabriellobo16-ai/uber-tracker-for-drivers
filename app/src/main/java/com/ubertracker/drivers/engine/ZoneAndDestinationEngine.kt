package com.ubertracker.drivers.engine

import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

data class ZoneScore(
    val zone: Zone,
    /** Dollars per hour including the usual wait, before vehicle cost. */
    val expectedHourly: Double,
    val averageWaitMinutes: Double,
    val offers: Int,
)

data class DestinationAnchor(val label: String, val location: GeoPoint?)

data class RouteAssessment(
    val tag: RouteTag,
    /** Positive when the drop-off is closer to home than the driver is now. */
    val milesCloser: Double?,
)

/** Zone statistics and end-of-shift logic. Anything below its sample threshold stays UNKNOWN. */
class ZoneAndDestinationEngine(
    val zones: List<Zone>,
    private val samples: List<OfferSample>,
) {
    private val byKey = zones.associateBy { it.key }

    /** Typical speed learned from real offers, with a cautious city default until there are ten. */
    val averageMph: Double = samples.filter { it.minutes >= 5 && it.miles > 0 }
        .map { it.miles / (it.minutes / 60) }
        .let { if (it.size >= 10) it.median()!!.coerceIn(8.0, 60.0) else 22.0 }

    val scores: List<ZoneScore> = zones.mapNotNull(::score).sortedByDescending { it.expectedHourly }

    val best: ZoneScore? get() = scores.firstOrNull()

    fun scoreOf(key: String?): ZoneScore? = scores.firstOrNull { it.zone.key == key }

    fun averageWait(key: String): Double? =
        samples.filter { it.idleZone == key }.mapNotNull { it.idleMinutes }
            .takeIf { it.size >= MIN_WAITS }?.average()

    private fun score(zone: Zone): ZoneScore? {
        val here = samples.filter { it.originZone == zone.key && it.minutes > 0 }
        val wait = averageWait(zone.key)
        if (here.size < MIN_OFFERS || wait == null) return null
        val fare = here.map { it.fare }.average()
        val minutes = here.map { it.minutes }.average()
        return ZoneScore(zone, fare * 60 / (minutes + wait), wait, here.size)
    }

    /** Which zone a location belongs to. Driver-defined zones win over learned ones. */
    fun zoneAt(point: GeoPoint?): Zone? {
        if (point == null) return null
        fun nearest(custom: Boolean, limit: Double) = zones
            .filter { it.custom == custom && it.center != null }
            .map { it to milesBetween(point, it.center!!) }
            .filter { it.second <= limit }
            .minByOrNull { it.second }?.first
        return nearest(true, CUSTOM_RADIUS_MILES) ?: nearest(false, LEARNED_RADIUS_MILES)
    }

    /** Matches card text to a zone: the driver's own keywords first, then a learned area name. */
    fun zoneForText(area: String?): Zone? {
        if (area.isNullOrBlank()) return null
        val text = " " + area.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ") + " "
        zones.filter { it.custom }.forEach { z ->
            if (z.keywords.any { k ->
                    val word = k.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
                    word.isNotEmpty() && text.contains(" $word ")
                }
            ) return z
        }
        return byKey[AreaNames.key(area)]
    }

    /** Miles by road, estimated from the straight line. */
    fun roadMiles(a: GeoPoint, b: GeoPoint): Double = milesBetween(a, b) * ROAD_FACTOR

    fun assessRoute(from: GeoPoint?, dropoff: Zone?, anchor: DestinationAnchor?): RouteAssessment {
        val home = anchor?.location
        val drop = dropoff?.center
        if (from == null || home == null || drop == null) return RouteAssessment(RouteTag.UNKNOWN, null)
        val closer = milesBetween(from, home) - milesBetween(drop, home)
        val tag = when {
            closer >= CLOSER_MILES -> RouteTag.TOWARD_HOME
            closer <= -AWAY_MILES -> RouteTag.AWAY
            else -> RouteTag.NEUTRAL
        }
        return RouteAssessment(tag, closer)
    }

    companion object {
        const val MIN_OFFERS = 8
        const val MIN_WAITS = 5
        const val CUSTOM_RADIUS_MILES = 3.0
        const val LEARNED_RADIUS_MILES = 5.0
        const val ROAD_FACTOR = 1.3
        const val CLOSER_MILES = 3.0
        const val AWAY_MILES = 4.0
        private const val CLOSER_MODE_HOURS = 1.0

        /** Closer Mode covers the last 60 minutes before the finish time. */
        fun isCloserMode(hoursLeft: Double?): Boolean = hoursLeft != null && hoursLeft in 0.0..CLOSER_MODE_HOURS

        fun milesBetween(a: GeoPoint, b: GeoPoint): Double {
            val dLat = Math.toRadians(b.lat - a.lat)
            val dLon = Math.toRadians(b.lon - a.lon)
            val h = sin(dLat / 2).pow(2) +
                cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLon / 2).pow(2)
            return 2 * 3958.8 * asin(sqrt(h.coerceIn(0.0, 1.0)))
        }
    }
}

/** Reduces an address on an offer card to a stable area name. */
object AreaNames {
    private val zip = Regex("""\b(\d{5})(?:-\d{4})?\b""")
    private val state = Regex("""^[A-Za-z]{2}$""")
    private val country = Regex("""^(usa|us|united states|canada)$""", RegexOption.IGNORE_CASE)

    fun label(area: String?): String? {
        if (area.isNullOrBlank()) return null
        val parts = area.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        // Skip the first part: a five-digit house number is not a ZIP code.
        parts.drop(1).lastOrNull { zip.containsMatchIn(it) }?.let { return zip.find(it)!!.groupValues[1] }
        val named = parts.filterNot { state.matches(it) || country.matches(it) }
        return named.lastOrNull()?.takeIf { p -> p.count { it.isLetter() } >= 3 }
    }

    fun key(area: String?): String? =
        label(area)?.lowercase()?.replace(Regex("[^\\p{L}\\p{N}]+"), " ")?.trim()?.takeIf { it.isNotEmpty() }
}
