package com.ubertracker.drivers

import com.ubertracker.drivers.engine.OfferParser
import com.ubertracker.drivers.engine.ParsedOffer
import com.ubertracker.drivers.engine.RideScreen
import com.ubertracker.drivers.engine.TripPhase
import com.ubertracker.drivers.engine.TripTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TripTrackerTest {
    private val offer = ParsedOffer(14.75, 1.2, 5.0, 9.4, 20.0, "Main St, Midtown", "Airport Blvd, Northside", true)
    private val waiting = "Waiting for rider\n1:30\nJosefina\nStart UberX"
    private val navToPickup = "Main St\n0.3 mi\nPicking up Josefina\n4 min · 1.1 mi"
    private val driving = "I-35 N\n2.1 mi\nDropping off Josefina\n14 min · 7.7 mi"
    private val arrived = "Arrived at dropoff\nJosefina\nComplete UberX"
    private val menu = "Home\nEarnings\nInbox\nMenu"

    private class Run(val t: TripTracker<String> = TripTracker()) {
        var now = 0L
        val log = mutableListOf<String>()
        fun note(e: TripTracker.Event<String>?): Boolean {
            log += "${(e ?: return false)::class.simpleName}:${e.ride}"
            return true
        }
        fun at(min: Double, text: String, trusted: Boolean = true, offerLike: Boolean = false) = apply {
            now = (min * 60_000).toLong()
            for (i in 0 until 3) if (!note(t.read(text, offerLike, trusted, now))) break
        }
        fun tick(min: Double, trusted: Boolean = true) = apply { now = (min * 60_000).toLong(); note(t.tick(trusted, now)) }
        fun offer(min: Double, id: String, o: ParsedOffer) = apply { t.offerSeen(id, o, (min * 60_000).toLong()) }
    }

    @Test fun followsARideFromAcceptToComplete() {
        val r = Run().offer(0.0, "a", offer).at(0.2, navToPickup).at(5.0, waiting).at(7.0, driving).at(20.0, driving)
        assertEquals(TripPhase.ON_TRIP, r.t.phase)
        r.at(27.0, arrived)
        assertEquals(listOf("Accepted:a", "PickedUp:a"), r.log)
        r.at(27.1, "Trip completed\nRate your rider")
        assertEquals(listOf("Accepted:a", "PickedUp:a", "Completed:a"), r.log)
        assertEquals(TripPhase.NONE, r.t.phase)
    }

    @Test fun slidingCompleteCountsEvenWithoutAFinishScreen() {
        val r = Run().offer(0.0, "a", offer).at(0.2, navToPickup).at(7.0, driving).at(27.0, arrived).at(27.1, menu)
        assertFalse("Completed:a" in r.log)
        r.tick(27.3)
        assertEquals("Completed:a", r.log.last())
    }

    @Test fun switchingToAMapAppDoesNotEndTheRide() {
        val r = Run().offer(0.0, "a", offer).at(0.2, navToPickup).at(7.0, driving).at(20.0, arrived)
            .at(20.1, "Google Maps\n3 min", trusted = false).tick(21.0, trusted = false).tick(25.0)
        assertEquals(TripPhase.ON_TRIP, r.t.phase)
    }

    @Test fun declinedOffersAreNotTracked() {
        val r = Run().offer(0.0, "a", offer).at(0.2, "Finding trips").at(0.5, waiting)
        assertTrue(r.log.isEmpty())
        val late = Run().offer(0.0, "a", offer).at(10.0, navToPickup)
        assertTrue(late.log.isEmpty())
    }

    @Test fun riderCancelsBeforePickup() {
        assertEquals("Canceled:a", Run().offer(0.0, "a", offer).at(0.2, navToPickup).at(3.0, "Rider canceled").log.last())
        val quiet = Run().offer(0.0, "a", offer).at(0.2, navToPickup).at(3.0, "Finding trips").at(3.3, "Finding trips")
        assertEquals("Canceled:a", quiet.log.last())
    }

    @Test fun backToBackRidesPickTheRightOffer() {
        val other = offer.copy(pickupArea = "Burnet Rd, Allandale")
        val taken = offer.copy(pickupArea = "Congress Ave, Downtown")
        val r = Run().offer(0.0, "a", offer).at(0.2, navToPickup).at(7.0, driving)
            .offer(10.0, "b", taken).offer(26.0, "c", other).at(27.0, arrived)
            .at(27.1, "Congress Ave\nPicking up Sam\n3 min")
        assertEquals(listOf("Accepted:a", "PickedUp:a", "Completed:a", "Accepted:b"), r.log)
    }

    @Test fun resumesAfterTheAppWasClosed() {
        val t = TripTracker<String>()
        t.resume("a", offer, TripPhase.ON_TRIP, 0)
        assertEquals("Completed:a", Run(t).at(20.0, arrived).at(20.1, "You earned $14.75").log.last())
    }

    @Test fun ordinaryScreensSayNothing() {
        listOf("Go", "You're offline", "Start earning", "Start navigation", "Complete your profile", "Today $142.50\n9 trips",
            "UberX\n$12.45\n5 min (1.2 mi) away\n23 mins (12.4 mi) trip\nAccept").forEach {
            val s = RideScreen.of(it)
            assertFalse(it, s.pickup || s.startSlider || s.dropoff || s.completeSlider || s.finished || s.canceled)
        }
        assertFalse(OfferParser.parse(navToPickup).isOfferLike || OfferParser.parse(driving).isOfferLike || OfferParser.parse(waiting).isOfferLike)
        assertNull(TripTracker<String>().read(waiting, false, true, 0))
    }
}
