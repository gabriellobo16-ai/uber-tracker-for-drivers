package com.ubertracker.drivers

import com.ubertracker.drivers.data.OfferEntity
import com.ubertracker.drivers.data.ZoneEntity
import com.ubertracker.drivers.data.ZonePackCodec
import com.ubertracker.drivers.engine.ShiftClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class DataTest {
    private val utc = ZoneId.of("UTC")
    private fun ms(day: Int, h: Int, m: Int = 0) =
        LocalDateTime.of(2026, 12, day, h, m).atZone(utc).toInstant().toEpochMilli()

    @Test fun zonePackRoundTrips() {
        val zones = listOf(
            ZoneEntity("custom:north side", "North side", 30.4, -97.7, "Lamar,Domain", custom = true),
            ZoneEntity("austin", "Austin", 30.27, -97.74, samples = 4),
            ZoneEntity("nowhere", "Nowhere", null, null),
        )
        val back = ZonePackCodec.decodeZones(ZonePackCodec.encodeZones(zones))
        assertEquals(2, back.size)
        assertEquals(zones[0], back[0])
        assertEquals("austin", back[1].key)
    }

    @Test fun badZonePacksAreRejected() {
        fun bad(text: String) = assertThrows(ZonePackCodec.BadZonePackException::class.java) { ZonePackCodec.decodeZones(text) }
        bad("not json")
        bad("{}")
        bad("""{"format":"uber-tracker-zone-pack","version":9,"zones":[]}""")
        bad("""{"format":"uber-tracker-zone-pack","version":1,"zones":[{"label":"X","lat":500,"lon":0}]}""")
    }

    @Test fun csvIsQuotedAndSafe() {
        val row = OfferEntity(
            timestampMs = 0, fare = 12.5, pickupMiles = 1.0, pickupMinutes = 4.0, tripMiles = 5.0, tripMinutes = 12.0,
            originZone = "=HYPERLINK(1)", dropoffZone = "a, \"b\"", idleZone = null, idleMinutes = null,
            verdict = "ACCEPT", source = "OCR",
        )
        val lines = ZonePackCodec.encodeCsv(listOf(row)).trim().lines()
        assertEquals(2, lines.size)
        assertTrue(lines[1].contains("'=HYPERLINK(1)"))
        assertTrue(lines[1].contains("\"a, \"\"b\"\"\""))
        assertTrue(lines[1].startsWith("1970-01-01T00:00:00Z,OCR,12.5,0.0,"))
    }

    @Test fun lateShiftsStayOnOneDay() {
        val c = ShiftClock(utc)
        assertEquals(ms(23, 4), c.dayStartMs(ms(23, 22)))
        assertEquals(ms(23, 4), c.dayStartMs(ms(24, 2)))
        assertEquals(3.0, c.hoursLeft(ms(23, 23), 2 * 60)!!, 1e-9)
        assertEquals(1.0, c.hoursLeft(ms(24, 1), 2 * 60)!!, 1e-9)
        assertEquals(0.0, c.hoursLeft(ms(23, 23), 22 * 60)!!, 1e-9)
        assertNull(c.hoursLeft(ms(23, 23), null))
    }

    @Test fun goalResetLastsUntilTheNextDay() {
        val c = ShiftClock(utc)
        assertEquals(ms(23, 4), c.goalStartMs(ms(23, 22), 0L)) // never reset
        assertEquals(ms(23, 15), c.goalStartMs(ms(23, 22), ms(23, 15)))
        assertEquals(ms(23, 15), c.goalStartMs(ms(24, 2), ms(23, 15))) // same driving day
        assertEquals(ms(24, 4), c.goalStartMs(ms(24, 9), ms(23, 15))) // a new day starts fresh anyway
        assertEquals(ms(23, 4), c.goalStartMs(ms(23, 10), ms(23, 15))) // clock moved back: ignore it
    }

    @Test fun parsesFinishTimes() {
        assertEquals(1350, ShiftClock.parseTime("22:30"))
        assertEquals(1350, ShiftClock.parseTime("2230"))
        assertNull(ShiftClock.parseTime("25:00"))
        assertEquals("02:05", ShiftClock.formatTime(125))
    }
}
