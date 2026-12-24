package com.ubertracker.drivers

import com.ubertracker.drivers.engine.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class ShiftHistoryTest {
    private val utc = ZoneId.of("UTC")
    private val clock = ShiftClock(utc)
    private fun ms(day: Int, h: Int, m: Int = 0) = LocalDateTime.of(2026, 12, day, h, m).atZone(utc).toInstant().toEpochMilli()
    private val t0 = ms(23, 18)

    /** Drives north at 30 mph, saving a position every 10 seconds, with stops of the given minutes. */
    private class Drive(private var timeMs: Long) {
        val points = mutableListOf<TrackPoint>()
        private var lat = 30.0
        fun go(minutes: Double) = apply {
            repeat((minutes * 6).toInt()) {
                timeMs += 10_000
                lat += 30.0 / 360 / 69.09
                points += TrackPoint(timeMs, GeoPoint(lat, -97.7), points.isEmpty())
            }
        }
        fun stop(minutes: Double) = apply { timeMs += (minutes * 60_000).toLong() }
        fun offline(minutes: Double) = apply {
            timeMs += (minutes * 60_000).toLong()
            lat += 0.05
            points += TrackPoint(timeMs, GeoPoint(lat, -97.7), newStretch = true)
        }
    }

    private fun ride(id: Long, at: Long, pickupMin: Double, tripMin: Double, accepted: Boolean = true) =
        RideRecord(id, at, 12.0, 0.0, pickupMin / 2, pickupMin, tripMin / 2, tripMin, "A St, Austin", "B St, Austin", accepted)

    @Test fun ridesAreFoundWhereTheCarStopped() {
        // Cruise 10, accept, drive 4 to the pickup, wait 2, ride 15 with a red light at 5, drop off, cruise 8.
        val d = Drive(t0).go(10.0).go(4.0).stop(2.0).go(5.0).stop(1.0).go(10.0).stop(1.5).go(8.0)
        val route = ShiftRouteBuilder.build(d.points, listOf(ride(1, t0 + 10 * 60_000, 5.0, 14.0)))
        val s = route.stops.getValue(1)
        assertEquals(83, s.pickup)
        assertEquals(173, s.dropoff) // not the red light at 113
        assertEquals(listOf(LegKind.CRUISE, LegKind.RIDE, LegKind.CRUISE), route.legs.map { it.kind })
        assertEquals(18.4, route.miles, 0.2)
    }

    @Test fun theWholeShiftIsConnected() {
        val d = Drive(t0).go(6.0).stop(1.0).go(12.0).stop(1.0).go(6.0).stop(1.0).go(12.0).stop(1.0).go(5.0)
        val rides = listOf(ride(1, t0 + 60_000, 5.0, 12.0), ride(2, t0 + 21 * 60_000, 5.0, 12.0), ride(3, t0 + 90_000, 5.0, 9.0, accepted = false))
        val route = ShiftRouteBuilder.build(d.points, rides)
        assertEquals(setOf(1L, 2L), route.stops.keys)
        assertEquals(0, route.legs.first().from)
        assertEquals(d.points.lastIndex, route.legs.last().to)
        route.legs.zipWithNext { a, b -> assertEquals(a.to, b.from) }
    }

    @Test fun breaksAreLinkedButNotCountedAsMiles() {
        val d = Drive(t0).go(6.0).offline(20.0).go(6.0)
        val route = ShiftRouteBuilder.build(d.points, emptyList())
        assertEquals(listOf(LegKind.CRUISE, LegKind.OFFLINE, LegKind.CRUISE), route.legs.map { it.kind })
        assertEquals(5.9, route.miles, 0.1)
    }

    @Test fun unfinishedRidesDoNotBreakTheMap() {
        val riding = ShiftRouteBuilder.build(Drive(t0).go(5.0).stop(1.0).go(4.0).points, listOf(ride(1, t0, 5.0, 30.0)))
        assertEquals(riding.points.lastIndex, riding.stops.getValue(1).dropoff)
        assertTrue(ShiftRouteBuilder.build(Drive(t0).go(2.0).points, listOf(ride(1, t0, 9.0, 9.0))).stops.isEmpty())
        assertTrue(ShiftRouteBuilder.build(emptyList(), listOf(ride(1, t0, 9.0, 9.0))).legs.isEmpty())
    }

    @Test fun everyRideLandsInAShift() {
        val shift = Shift(7, ms(23, 18), ms(23, 22))
        val rides = listOf(ride(1, ms(23, 19), 5.0, 9.0), ride(2, ms(23, 23), 5.0, 9.0), ride(3, ms(20, 12), 5.0, 9.0), ride(4, ms(24, 1), 5.0, 9.0))
        val out = ShiftAssembler.assemble(listOf(shift), rides, clock)
        assertEquals(listOf<Long?>(7, null), out.map { it.id })
        assertEquals(listOf(4L, 2L, 1L), out[0].rides.map { it.id })
        assertEquals(listOf(3L), out[1].rides.map { it.id })
    }

    @Test fun badPositionsAreDropped() {
        val a = TrackPoint(t0, GeoPoint(30.0, -97.7))
        assertFalse(TrackFilter.keep(a, TrackPoint(t0 + 10_000, GeoPoint(30.0005, -97.7)), 2000f))
        assertFalse(TrackFilter.keep(a, TrackPoint(t0 + 10_000, GeoPoint(30.5, -97.7)), 5f))
        assertTrue(TrackFilter.keep(a, TrackPoint(t0 + 10_000, GeoPoint(30.001, -97.7)), 5f))
    }

    @Test fun historyTextReadsWell() {
        assertEquals("Wednesday, Dec 23", HistoryText.date(t0, utc))
        assertEquals("Wed, Dec 23 · 6:00 PM", HistoryText.rideTime(t0, utc))
        assertEquals("$12.00", HistoryText.fare(ride(1, t0, 1.0, 1.0)))
        assertEquals("$12.00 + $3.00 tip", HistoryText.fare(ride(1, t0, 1.0, 1.0).copy(tip = 3.0)))
    }
}
