package com.ubertracker.drivers

import com.ubertracker.drivers.engine.OfferParser
import com.ubertracker.drivers.engine.OfferStabilizer
import com.ubertracker.drivers.engine.OfferStabilizer.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OfferParserTest {
    private val card = """
        UberX
        $12.45
        ★ 4.92 Verified
        +$2.00 included for surge
        5 min (1.2 mi) away
        Main St & 1st Ave, Austin
        23 mins (12.4 mi) trip
        Airport Blvd, Pflugerville
        Accept
    """.trimIndent()

    @Test fun readsStandardCard() {
        val o = OfferParser.parse(card)
        assertEquals(12.45, o.fare!!, 0.001)
        assertEquals(1.2, o.pickupMiles!!, 0.001)
        assertEquals(5.0, o.pickupMinutes!!, 0.001)
        assertEquals(12.4, o.tripMiles!!, 0.001)
        assertEquals(23.0, o.tripMinutes!!, 0.001)
        assertEquals("Main St & 1st Ave, Austin", o.pickupArea)
        assertEquals("Airport Blvd, Pflugerville", o.dropoffArea)
        assertTrue(o.isComplete && o.isOfferLike)
    }

    @Test fun readsHours() {
        val o = OfferParser.parse("$61.20\n10 min (4.0 mi) away\n1 hr 5 min (58.3 mi) trip")
        assertEquals(65.0, o.tripMinutes!!, 0.001)
        assertEquals(60.0, OfferParser.parse("$61.20\n3 min (1 mi) away\n1 hr (58.3 mi) trip").tripMinutes!!, 0.001)
    }

    @Test fun convertsKilometers() {
        val o = OfferParser.parse("$10.00\n4 min (2.0 km) away\n20 min (10 km) trip")
        assertEquals(7.456, o.totalMiles!!, 0.01)
    }

    @Test fun ignoresHourlyRateAndBonusAmounts() {
        val o = OfferParser.parse("$27.10/hr est.\nIncludes $3.00 priority\n$9.80\n3 min (0.8 mi) away\n14 min (5 mi) trip")
        assertEquals(9.80, o.fare!!, 0.001)
    }

    @Test fun repairsCommonOcrSlips() {
        val o = OfferParser.parse("S12.45\n5 mln (1.2 ml) away\n2O mins (l2.4 mi) trip".replace("l2.4", "12.4"))
        assertEquals(12.45, o.fare!!, 0.001)
        assertEquals(1.2, o.pickupMiles!!, 0.001)
        assertEquals(20.0, o.tripMinutes!!, 0.001)
        assertEquals(12.45, OfferParser.parse("$12 45\n5 min (1 mi) away\n9 min (3 mi) trip").fare!!, 0.001)
    }

    @Test fun joinsWrappedLegs() {
        val o = OfferParser.parse("$12.45\n5 min\n(1.2 mi) away\n23 mins\n(12.4 mi) trip")
        assertEquals(5.0, o.pickupMinutes!!, 0.001)
        assertEquals(23.0, o.tripMinutes!!, 0.001)
    }

    @Test fun missingPiecesStayNull() {
        val noFare = OfferParser.parse("5 min (1.2 mi) away\n23 mins (12.4 mi) trip\nAccept")
        assertNull(noFare.fare)
        assertTrue(noFare.isOfferLike)
        assertEquals(listOf("fare"), noFare.missing)
        val noTrip = OfferParser.parse("$8.00\n5 min (1.2 mi) away\nAccept")
        assertFalse(noTrip.isComplete)
        assertEquals(listOf("miles", "minutes"), noTrip.missing)
        val noMinutes = OfferParser.parse("$8.00\n(1.2 mi) away\n(5 mi) trip")
        assertEquals(listOf("minutes"), noMinutes.missing)
    }

    @Test fun ordinaryScreensAreNotOffers() {
        assertFalse(OfferParser.parse("You're online\nFinding trips").isOfferLike)
        assertFalse(OfferParser.parse("Today $142.50\n9 trips").isOfferLike)
        assertFalse(OfferParser.parse("Turn left in 0.3 mi\nMain St").isOfferLike)
        assertFalse(OfferParser.parse("").isOfferLike)
    }

    @Test fun stabilizerReportsEachCardOnce() {
        val s = OfferStabilizer()
        val o = OfferParser.parse(card)
        assertEquals(Event.NEW, s.feed(o, 1_000))
        assertEquals(Event.NONE, s.feed(o, 1_400))
        assertEquals(Event.NEW, s.feed(OfferParser.parse(card.replace("12.45", "31.00").replace("23 mins", "40 mins")), 3_000))
    }

    @Test fun stabilizerUpgradesAPartialRead() {
        val s = OfferStabilizer()
        val partial = OfferParser.parse(card.replace("$12.45", ""))
        assertEquals(Event.NONE, s.feed(partial, 1_000))
        assertTrue(s.wantsAnotherRead)
        assertEquals(Event.NEW, s.feed(partial, 1_400))
        assertEquals(Event.UPDATE, s.feed(OfferParser.parse(card), 1_800))
        assertEquals(Event.NONE, s.feed(partial, 2_200))
        assertFalse(s.wantsAnotherRead)
    }
}
