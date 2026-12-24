package com.ubertracker.drivers.engine

enum class Verdict { ACCEPT, DECLINE, CHECK }

enum class DemandLevel { BUSY, NORMAL, SLOW, UNKNOWN }

enum class DropoffTag { HIGH, MED, DEAD, UNKNOWN }

enum class RouteTag { TOWARD_HOME, AWAY, NEUTRAL, UNKNOWN }

enum class HapticSignature { TRIPLE_CRISP, DOUBLE_CRISP, DOUBLE_HEAVY, SINGLE_HEAVY, SOFT_TAP }

data class GeoPoint(val lat: Double, val lon: Double)

/** A place the driver has either learned from real offers or defined by hand. */
data class Zone(
    val key: String,
    val label: String,
    val center: GeoPoint?,
    val keywords: List<String> = emptyList(),
    val custom: Boolean = false,
    val samples: Int = 0,
)

/** One offer the driver really saw. This is the only input the statistics ever use. */
data class OfferSample(
    val timestampMs: Long,
    val fare: Double,
    val miles: Double,
    val minutes: Double,
    /** Zone the driver was sitting in when the offer arrived. */
    val originZone: String?,
    val dropoffZone: String?,
    /** Zone in which the wait before this offer began. */
    val idleZone: String?,
    val idleMinutes: Double?,
    val accepted: Boolean,
    val tip: Double = 0.0,
)

/** Minutes spent online and offers seen in one clock hour of one day. */
data class HourBucket(
    val epochDay: Long,
    val hour: Int,
    val dayOfWeek: Int,
    val onlineMinutes: Int,
    val offers: Int,
)

data class DriverConfig(
    val dailyGoal: Double = 200.0,
    val minHourly: Double = 20.0,
    val minPerMile: Double = 1.0,
    val costPerMile: Double = 0.30,
)

internal fun List<Double>.median(): Double? {
    if (isEmpty()) return null
    val s = sorted()
    val mid = s.size / 2
    return if (s.size % 2 == 1) s[mid] else (s[mid - 1] + s[mid]) / 2
}
