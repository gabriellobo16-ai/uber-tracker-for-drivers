package com.ubertracker.drivers.data

import android.content.Context
import com.ubertracker.drivers.engine.AreaNames
import com.ubertracker.drivers.engine.DodgeCounter
import com.ubertracker.drivers.engine.GeoPoint
import com.ubertracker.drivers.engine.HourBucket
import com.ubertracker.drivers.engine.OfferSample
import com.ubertracker.drivers.engine.ParsedOffer
import com.ubertracker.drivers.engine.RideRecord
import com.ubertracker.drivers.engine.Shift
import com.ubertracker.drivers.engine.ShiftAssembler
import com.ubertracker.drivers.engine.ShiftClock
import com.ubertracker.drivers.engine.ShiftRoute
import com.ubertracker.drivers.engine.ShiftRouteBuilder
import com.ubertracker.drivers.engine.TrackPoint
import com.ubertracker.drivers.engine.Verdict
import com.ubertracker.drivers.engine.Zone
import java.time.Instant
import java.time.ZoneId

/** Everything the engines need, read from the local database in one go. */
data class Telemetry(
    val samples: List<OfferSample> = emptyList(),
    val zones: List<Zone> = emptyList(),
    val buckets: List<HourBucket> = emptyList(),
    /** Earned toward the goal: since the start of the day, or since the driver reset the goal. */
    val earnedToday: Double = 0.0,
    val tripsToday: Int = 0,
    /** The whole day's earnings, which a goal reset does not change. */
    val earnedAllDay: Double = 0.0,
    val goalWasReset: Boolean = false,
    val dodgedToday: Int = 0,
    val onlineMinutesToday: Int = 0,
)

class TelemetryRepository(context: Context) {
    private val db = AppDatabase.get(context)
    private val clock = ShiftClock()

    suspend fun load(nowMs: Long, goalResetMs: Long): Telemetry {
        val sinceMs = nowMs - HISTORY_MS
        val rows = db.offers().since(sinceMs)
        val dayStart = clock.dayStartMs(nowMs)
        val goalStart = clock.goalStartMs(nowMs, goalResetMs)
        fun countedAt(o: OfferEntity) = o.completedAtMs ?: o.acceptedAtMs ?: o.timestampMs
        val acceptedToday = rows.filter { it.accepted && !it.inProgress && countedAt(it) >= dayStart }
        val towardGoal = acceptedToday.filter { countedAt(it) >= goalStart }
        val buckets = db.buckets().since(sinceMs / DAY_MS).map {
            HourBucket(it.epochDay, it.hour, it.dayOfWeek, it.onlineMinutes, it.offers)
        }
        val start = Instant.ofEpochMilli(dayStart).atZone(ZoneId.systemDefault())
        val startDay = start.toLocalDate().toEpochDay()
        return Telemetry(
            samples = rows.mapNotNull { it.toSample() },
            zones = db.zones().all().map { it.toZone() },
            buckets = buckets,
            earnedToday = towardGoal.sumOf { (it.fare ?: 0.0) + it.tip },
            tripsToday = towardGoal.size,
            earnedAllDay = acceptedToday.sumOf { (it.fare ?: 0.0) + it.tip },
            goalWasReset = goalStart > dayStart,
            dodgedToday = DodgeCounter.count(
                rows.filter { it.timestampMs >= dayStart && it.source == SOURCE_OCR }
                    .map { verdictOf(it.verdict) to it.accepted },
            ),
            onlineMinutesToday = buckets
                .filter { it.epochDay > startDay || (it.epochDay == startDay && it.hour >= start.hour) }
                .sumOf { it.onlineMinutes },
        )
    }

    suspend fun insertOffer(offer: OfferEntity): Long = db.offers().insert(offer)

    /** A better OCR reading of an offer that is already stored. */
    suspend fun replaceReading(id: Long, offer: ParsedOffer, dropoffZone: String?, verdict: Verdict) {
        val row = db.offers().byId(id) ?: return
        db.offers().update(
            row.copy(
                fare = offer.fare, pickupMiles = offer.pickupMiles, pickupMinutes = offer.pickupMinutes,
                tripMiles = offer.tripMiles, tripMinutes = offer.tripMinutes,
                dropoffZone = dropoffZone, verdict = verdict.name,
                pickupArea = offer.pickupArea, dropoffArea = offer.dropoffArea,
            ),
        )
    }

    suspend fun updateVerdict(id: Long, verdict: Verdict) {
        db.offers().byId(id)?.let { db.offers().update(it.copy(verdict = verdict.name)) }
    }

    suspend fun accept(id: Long, nowMs: Long): OfferEntity? {
        val row = db.offers().byId(id) ?: return null
        if (row.accepted || row.fare == null) return null
        return row.copy(accepted = true, acceptedAtMs = nowMs).also { db.offers().update(it) }
    }

    // ---- Automatic tracking: the fare counts only once the ride is finished ----

    suspend fun beginRide(id: Long, nowMs: Long) =
        change(id) { it.copy(accepted = true, acceptedAtMs = nowMs, inProgress = true) }

    suspend fun pickUp(id: Long, nowMs: Long) = change(id) { it.copy(pickedUpAtMs = nowMs) }

    suspend fun finishRide(id: Long, nowMs: Long) = change(id) { it.copy(inProgress = false, completedAtMs = nowMs) }

    suspend fun dropRide(id: Long) = change(id, ::notTaken)

    private suspend fun change(id: Long, edit: (OfferEntity) -> OfferEntity) {
        db.offers().byId(id)?.let { db.offers().update(edit(it)) }
    }

    private fun notTaken(o: OfferEntity) = o.copy(
        accepted = false, acceptedAtMs = null, tip = 0.0, inProgress = false, pickedUpAtMs = null, completedAtMs = null,
    )

    /**
     * A ride left open when the app went offline. Recent ones are returned to carry on with. Older ones
     * are settled: finished if the rider was picked up, otherwise treated as not taken.
     */
    suspend fun resumeRide(nowMs: Long): OfferEntity? {
        var recent: OfferEntity? = null
        for (o in db.offers().open()) {
            val pickedUp = o.pickedUpAtMs
            when {
                recent == null && nowMs - o.timestampMs < RESUME_MS -> recent = o
                pickedUp != null -> finishRide(o.id, pickedUp + ((o.tripMinutes ?: 0.0) * 60_000).toLong())
                else -> dropRide(o.id)
            }
        }
        return recent
    }

    /** Un-logs the latest trip today. OCR offers stay as telemetry; manual entries are removed. */
    suspend fun undoLast(nowMs: Long): OfferEntity? {
        val row = db.offers().lastAccepted(clock.dayStartMs(nowMs)) ?: return null
        if (row.source == SOURCE_MANUAL) db.offers().delete(row.id)
        else db.offers().update(notTaken(row))
        return row
    }

    suspend fun addTip(amount: Double, nowMs: Long): Boolean {
        val row = db.offers().lastAccepted(clock.dayStartMs(nowMs)) ?: return false
        db.offers().update(row.copy(tip = row.tip + amount))
        return true
    }

    suspend fun logManualTrip(fare: Double, miles: Double, minutes: Double, nowMs: Long) {
        db.offers().insert(
            OfferEntity(
                timestampMs = nowMs, fare = fare, pickupMiles = 0.0, pickupMinutes = 0.0,
                tripMiles = miles, tripMinutes = minutes, originZone = null, dropoffZone = null,
                idleZone = null, idleMinutes = null, verdict = Verdict.CHECK.name,
                accepted = true, acceptedAtMs = nowMs, source = SOURCE_MANUAL,
            ),
        )
    }

    suspend fun addOnline(nowMs: Long, minutes: Int = 0, offers: Int = 0) {
        val t = Instant.ofEpochMilli(nowMs).atZone(ZoneId.systemDefault())
        val day = t.toLocalDate().toEpochDay()
        db.buckets().insertIfMissing(HourBucketEntity(day, t.hour, t.dayOfWeek.value))
        db.buckets().add(day, t.hour, minutes, offers)
    }

    /**
     * Learns where a named area is. The pickup of a nearby offer is close to the driver, so the
     * running average of those positions settles on the part of the area this driver works.
     */
    suspend fun learnArea(area: String?, pickupMiles: Double?, location: GeoPoint?) {
        val key = AreaNames.key(area) ?: return
        if (location == null || pickupMiles == null || pickupMiles > MAX_LEARN_MILES) return
        val old = db.zones().byKey(key)
        if (old?.custom == true) return
        val n = old?.samples ?: 0
        val weight = n.coerceAtMost(200)
        db.zones().upsert(
            ZoneEntity(
                key = key,
                label = AreaNames.label(area) ?: key,
                lat = ((old?.lat ?: 0.0) * weight + location.lat) / (weight + 1),
                lon = ((old?.lon ?: 0.0) * weight + location.lon) / (weight + 1),
                samples = n + 1,
            ),
        )
    }

    /** Makes sure a drop-off area exists by name so waits there can be measured, even with no location yet. */
    suspend fun rememberDropoffArea(area: String?) {
        val key = AreaNames.key(area) ?: return
        if (db.zones().byKey(key) == null) {
            db.zones().upsert(ZoneEntity(key, AreaNames.label(area) ?: key, null, null))
        }
    }

    suspend fun addCustomZone(label: String, keywords: List<String>, location: GeoPoint) {
        val key = "custom:" + label.lowercase().trim()
        db.zones().upsert(
            ZoneEntity(key, label.trim(), location.lat, location.lon, keywords.joinToString(","), custom = true),
        )
    }

    suspend fun zones(): List<ZoneEntity> = db.zones().all()

    /** Imported zones never overwrite one the driver already has. Returns how many were added. */
    suspend fun importZones(zones: List<ZoneEntity>): Int {
        val existing = db.zones().all().filter { it.lat != null }.map { it.key }.toSet()
        val fresh = zones.filter { it.key !in existing }
        db.zones().upsertAll(fresh)
        return fresh.size
    }

    // ---- Shifts and routes ----

    /** Starts a shift, or continues the last one after a short break. */
    suspend fun startShift(nowMs: Long): Long {
        db.shifts().deletePointsBefore(nowMs - HISTORY_MS)
        val last = db.shifts().latest()
        if (last != null && nowMs - last.endMs in 0..SAME_SHIFT_BREAK_MS) {
            db.shifts().setEnd(last.id, nowMs)
            return last.id
        }
        return db.shifts().insert(ShiftEntity(startMs = nowMs, endMs = nowMs))
    }

    suspend fun extendShift(id: Long, nowMs: Long) = db.shifts().setEnd(id, nowMs)

    suspend fun addTrackPoint(shiftId: Long, p: TrackPoint) =
        db.shifts().addPoint(TrackPointEntity(shiftId = shiftId, timeMs = p.timeMs, lat = p.at.lat, lon = p.at.lon, newStretch = p.newStretch))

    suspend fun shiftHistory(): List<Shift> {
        val labels = db.zones().all().associate { it.key to it.label }
        val rides = db.offers().all().map { o ->
            RideRecord(
                o.id, o.timestampMs, o.fare, o.tip, o.pickupMiles, o.pickupMinutes, o.tripMiles, o.tripMinutes,
                // Offers saved before 1.0.5 kept only the area name.
                pickup = o.pickupArea ?: labels[o.originZone], dropoff = o.dropoffArea ?: labels[o.dropoffZone],
                accepted = o.accepted, manual = o.source == SOURCE_MANUAL,
                seenAt = if (o.lat != null && o.lon != null) GeoPoint(o.lat, o.lon) else null,
                inProgress = o.inProgress, pickedUpMs = o.pickedUpAtMs, completedMs = o.completedAtMs,
            )
        }
        return ShiftAssembler.assemble(db.shifts().all().map { Shift(it.id, it.startMs, it.endMs) }, rides, clock)
    }

    suspend fun route(shift: Shift): ShiftRoute {
        val points = shift.id?.let { id ->
            db.shifts().points(id).map { TrackPoint(it.timeMs, GeoPoint(it.lat, it.lon), it.newStretch) }
        }.orEmpty()
        return ShiftRouteBuilder.build(points, shift.rides)
    }

    suspend fun allOffers(): List<OfferEntity> = db.offers().all()

    companion object {
        const val SOURCE_OCR = "OCR"
        const val SOURCE_MANUAL = "MANUAL"
        private const val DAY_MS = 24 * 60 * 60_000L
        private const val HISTORY_MS = 120 * DAY_MS
        private const val RESUME_MS = 4 * 60 * 60_000L
        private const val SAME_SHIFT_BREAK_MS = 60 * 60_000L
        private const val MAX_LEARN_MILES = 2.0

        private fun verdictOf(name: String) = runCatching { Verdict.valueOf(name) }.getOrDefault(Verdict.CHECK)

        fun OfferEntity.toSample(): OfferSample? {
            val f = fare ?: return null
            val miles = (pickupMiles ?: return null) + (tripMiles ?: return null)
            val minutes = (pickupMinutes ?: return null) + (tripMinutes ?: return null)
            if (minutes <= 0) return null
            return OfferSample(timestampMs, f, miles, minutes, originZone, dropoffZone, idleZone, idleMinutes, accepted, tip)
        }

        fun ZoneEntity.toZone() = Zone(
            key, label,
            if (lat != null && lon != null) GeoPoint(lat, lon) else null,
            keywords.split(',').map { it.trim() }.filter { it.isNotEmpty() },
            custom, samples,
        )
    }
}
