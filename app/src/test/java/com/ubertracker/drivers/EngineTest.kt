package com.ubertracker.drivers

import com.ubertracker.drivers.engine.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class EngineTest {
    private val utc = ZoneId.of("UTC")
    private val now = LocalDateTime.of(2026, 12, 23, 18, 30).atZone(utc).toInstant().toEpochMilli()
    private val config = DriverConfig(dailyGoal = 200.0, minHourly = 20.0, minPerMile = 1.0, costPerMile = 0.30)

    private val downtown = Zone("downtown", "Downtown", GeoPoint(30.27, -97.74), custom = true, keywords = listOf("Congress"))
    private val suburb = Zone("suburb", "Suburb", GeoPoint(30.52, -97.90), custom = true, keywords = listOf("Ranch Rd"))
    private val home = DestinationAnchor("Home", GeoPoint(30.27, -97.74))

    private fun samples(zone: String, n: Int, fare: Double, minutes: Double, wait: Double, at: Long = now - 86_400_000L) =
        List(n) { OfferSample(at - it * 60_000L, fare, minutes / 3, minutes, zone, zone, zone, wait, accepted = false) }

    private val history = samples("downtown", 12, 12.0, 20.0, 4.0) + samples("suburb", 12, 9.0, 20.0, 25.0)

    private fun offer(fare: Double?, miles: Double, minutes: Double, drop: String? = null) =
        ParsedOffer(fare, 1.0, 4.0, miles - 1, minutes - 4, null, drop, true)

    private fun engine(zones: List<Zone> = listOf(downtown, suburb), s: List<OfferSample> = history) =
        CheatCodeEngine(ZoneAndDestinationEngine(zones, s), config)

    private fun CheatCodeEngine.judge(o: ParsedOffer, from: GeoPoint? = null, closer: Boolean = false, deadhead: Double = 1.0) =
        evaluate(o, from, home, deadhead, closer)

    @Test fun netMathIsExact() {
        val e = engine().judge(offer(15.0, 10.0, 30.0))
        assertEquals(12.0, e.netProfit!!, 1e-9)   // 15 - 10 * 0.30
        assertEquals(24.0, e.netHourly!!, 1e-9)   // 12 in half an hour
        assertEquals(1.5, e.grossPerMile!!, 1e-9)
        assertEquals(Verdict.ACCEPT, e.verdict)
        assertEquals(HapticSignature.DOUBLE_CRISP, e.haptic)
    }

    @Test fun matchScoreAgreesWithTheVerdict() {
        val yes = engine().judge(offer(15.0, 10.0, 30.0)) // 24/hr on a 20 floor is the weaker number
        assertEquals(60, yes.match)
        assertEquals("$1.50/mi · $24.00/hr (60% Match)", HudText.numbers(yes))
        assertTrue(engine().judge(offer(5.0, 10.0, 30.0)).match!! < 50)
        assertNull(engine().judge(offer(null, 10.0, 30.0)).match)
    }

    @Test fun hudFitsEveryScreen() {
        val phone = ScreenArea(1080, 2400, 2.75f, top = 80, bottom = 2340)
        val fold = ScreenArea(2176, 1812, 2.625f, top = 70, bottom = 1760)
        val narrow = ScreenArea(840, 2260, 3f)
        val sideways = ScreenArea(2400, 1080, 2.75f)
        assertEquals(1036, HudLayout.widthPx(phone))
        assertEquals(1155, HudLayout.widthPx(fold)) // 440dp of an 829dp screen
        assertEquals(792, HudLayout.widthPx(narrow))
        assertTrue(HudLayout.isShort(sideways) && !HudLayout.isShort(fold))
        assertEquals(510 to 91, HudLayout.defaultPosition(fold, 1155))
        assertEquals(21 to 91, HudLayout.clamp(fold, -500, -500, 1155, 600))
        assertEquals(1000 to 1139, HudLayout.clamp(fold, 9999, 9999, 1155, 600))
        assertEquals(24 to 24, HudLayout.clamp(narrow, 0, 0, 792, 9999)) // taller than the screen
    }

    @Test fun lowOffersAreDeclined() {
        val e = engine().judge(offer(5.0, 10.0, 30.0))
        assertEquals(Verdict.DECLINE, e.verdict)
        assertEquals(HapticSignature.SINGLE_HEAVY, e.haptic)
    }

    @Test fun unreadableOfferNeedsAHuman() {
        val e = engine().judge(offer(null, 10.0, 30.0))
        assertEquals(Verdict.CHECK, e.verdict)
        assertEquals(HapticSignature.SOFT_TAP, e.haptic)
    }

    @Test fun deadheadChipLowersTheResult() {
        val e = engine().judge(offer(15.0, 10.0, 30.0), deadhead = 2.0)
        assertEquals(9.0, e.extraMiles, 1e-9)
        assertEquals(26.0, e.extraMinutes, 1e-9)
        assertEquals(Verdict.DECLINE, e.verdict)
    }

    @Test fun trapRideAddsTheTripBack() {
        val e = engine().judge(offer(16.0, 10.0, 30.0, "1200 Ranch Rd, Leander"))
        assertEquals(DropoffTag.DEAD, e.dropoffTag)
        assertTrue(e.extraMinutes > 30)
        assertEquals(Verdict.DECLINE, e.verdict)
        assertEquals(HapticSignature.DOUBLE_HEAVY, e.haptic)
    }

    @Test fun dropoffsWithoutEnoughHistoryAreUnknown() {
        val few = engine(s = samples("suburb", 3, 9.0, 20.0, 25.0))
        val e = few.judge(offer(16.0, 10.0, 30.0, "1200 Ranch Rd, Leander"))
        assertEquals(DropoffTag.UNKNOWN, e.dropoffTag)
        assertEquals(0.0, e.extraMinutes, 0.0)
    }

    @Test fun onlyTheHourlyGoalDecidesRedOrGreen() {
        // $24/hr net on a $20 goal, with every other reason to dislike it.
        val picky = CheatCodeEngine(ZoneAndDestinationEngine(listOf(downtown, suburb), emptyList()), config.copy(minPerMile = 5.0))
        val away = picky.evaluate(offer(15.0, 10.0, 30.0, "Ranch Rd"), downtown.center, home, closerMode = true)
        assertEquals(RouteTag.AWAY, away.route)
        assertEquals(Verdict.ACCEPT, away.verdict)
        assertEquals("$4/hr over your $20 · takes you away from home", away.reason)
        // Far above the goal stays green.
        assertEquals(Verdict.ACCEPT, engine().judge(offer(80.0, 10.0, 30.0)).verdict)
        // Exactly at the goal is green, one step under is red.
        assertEquals(Verdict.ACCEPT, engine().judge(offer(13.0, 10.0, 30.0)).verdict)
        val under = engine().judge(offer(12.0, 10.0, 30.0, "Congress Ave, Austin"), GeoPoint(30.40, -97.74), closer = true)
        assertEquals(Verdict.DECLINE, under.verdict)
        assertEquals("$2/hr under your $20 · 9 mi closer to home", under.reason)
    }

    @Test fun ridesHomeGetTheirOwnBuzz() {
        val e = engine().judge(offer(15.0, 10.0, 30.0, "Congress Ave, Austin"), GeoPoint(30.40, -97.74), closer = true)
        assertEquals(HapticSignature.TRIPLE_CRISP, e.haptic)
    }

    @Test fun hudShowsFareAndMiles() {
        val o = ParsedOffer(14.75, 1.2, 5.0, 9.4, 23.0, null, null, true)
        assertEquals("$14.75 · 10.6 mi", HudText.fareAndMiles(o))
        assertEquals("1.2 mi to pickup + 9.4 mi trip · 28 min", HudText.milesSplit(o))
        assertEquals("Fare ? · 9.4 mi trip", HudText.fareAndMiles(o.copy(fare = null, pickupMiles = null)))
    }

    @Test fun closerModeIsTheLastHour() {
        assertTrue(ZoneAndDestinationEngine.isCloserMode(0.9))
        assertFalse(ZoneAndDestinationEngine.isCloserMode(1.1))
        assertFalse(ZoneAndDestinationEngine.isCloserMode(null))
    }

    @Test fun zonesNeedRealSamples() {
        assertNull(ZoneAndDestinationEngine(listOf(downtown), emptyList()).best)
        val best = ZoneAndDestinationEngine(listOf(downtown, suburb), history).best!!
        assertEquals("Downtown", best.zone.label)
        assertEquals(30.0, best.expectedHourly, 1e-9) // $12 over 20 min ride + 4 min wait
    }

    @Test fun coachMovesOnlyWhenItPays() {
        assertEquals(CoachAdvice.None, engine().coach(4.0, suburb.center))
        assertEquals(CoachAdvice.Learning, engine(s = emptyList()).coach(6.0, suburb.center))
        assertEquals(CoachAdvice.Hold, engine().coach(6.0, downtown.center))
        // Far away: the drive eats the gain.
        assertEquals(CoachAdvice.Hold, engine().coach(6.0, suburb.center))
        // Same rates, short drive.
        val near = suburb.copy(center = GeoPoint(30.30, -97.76))
        val zones = listOf(downtown, near)
        assertTrue(CheatCodeEngine(ZoneAndDestinationEngine(zones, history), config).coach(6.0, GeoPoint(30.31, -97.77)) is CoachAdvice.Shift)
    }

    @Test fun areaNamesAreStable() {
        assertEquals("austin", AreaNames.key("Main St & 1st Ave, Austin"))
        assertEquals("78704", AreaNames.key("12345 S Lamar, Austin, TX 78704"))
        assertEquals("austin", AreaNames.key("12345 S Lamar, Austin, TX"))
        assertNull(AreaNames.key(""))
    }

    private fun buckets(offersPerHour: Int) = List(6) { HourBucket(now / 86_400_000L - 7L * (it + 1), 18, 3, 60, offersPerHour) }
    private fun recent(n: Int) = List(n) { OfferSample(now - it * 60_000L, 10.0, 4.0, 15.0, null, null, null, null, false) }

    @Test fun demandComparesWithTheDriversOwnBaseline() {
        val d = DemandPaceEstimator(utc)
        assertEquals(DemandLevel.BUSY, d.classify(now, recent(8), buckets(6), 45))
        assertEquals(DemandLevel.NORMAL, d.classify(now, recent(5), buckets(6), 45))
        assertEquals(DemandLevel.SLOW, d.classify(now, recent(1), buckets(6), 45))
        assertEquals(DemandLevel.UNKNOWN, d.classify(now, recent(8), emptyList(), 45))
        assertEquals(DemandLevel.UNKNOWN, d.classify(now, recent(8), buckets(6), 5))
    }

    @Test fun goalPaceAndForecast() {
        val d = DemandPaceEstimator(utc)
        val s = d.estimate(now, emptyList(), emptyList(), config, 142.0, 240, 45, 2.32)
        assertEquals("Goal 71% · $58 left", HudText.goal(s))
        assertEquals("$142 out of $200", HudText.outOf(142.0, 200.0))
        assertEquals("$197 out of $198", HudText.outOf(197.9, 198.0))
        assertEquals("Need $25/hr", HudText.pace(s))
        assertNotNull(s.forecast)
        assertTrue(s.forecast!!.start > 142.0)
        // After a goal reset, the forecast still uses the whole day's pace ($142 in 4 hours).
        val reset = d.estimate(now, emptyList(), emptyList(), config, 0.0, 240, 45, 2.0, earnedAllDay = 142.0)
        assertEquals("Goal 0% · $200 left", HudText.goal(reset))
        assertEquals(71.0, (reset.forecast!!.start + reset.forecast!!.endInclusive) / 2, 0.01)
        val fresh = d.estimate(now, emptyList(), emptyList(), config, 0.0, 5, 5, null)
        assertNull(fresh.forecast)
        assertEquals("Est. Today: learning", HudText.forecast(fresh))
        assertEquals("Set finish time", HudText.pace(fresh))
        val late = d.estimate(now, emptyList(), emptyList(), config, 90.0, 300, 45, 0.0)
        assertEquals("Finish time passed", HudText.pace(late))
        assertEquals("Est. Today: $90–$90", HudText.forecast(late))
    }

    @Test fun dodgedCountsOnlySkippedBadOffers() {
        assertEquals(1, DodgeCounter.count(listOf(Verdict.DECLINE to false, Verdict.DECLINE to true, Verdict.ACCEPT to false)))
    }

    @Test fun ocrLinesAreReadInOrder() {
        val text = LineAssembler.assemble(
            listOf(
                TextLine("(12.4 mi) trip", 300, 202, 230), TextLine("$12.45", 10, 100, 160),
                TextLine("23 mins", 10, 200, 232), TextLine("Airport Blvd", 10, 260, 290),
            ),
        )
        assertEquals("$12.45\n23 mins (12.4 mi) trip\nAirport Blvd", text)
    }

    @Test fun framesAreDeduplicated() {
        val f = FrameDeduper()
        assertTrue(f.isNew(IntArray(16) { 100 }))
        assertFalse(f.isNew(IntArray(16) { 102 }))
        assertTrue(f.isNew(IntArray(16) { if (it == 3) 140 else 100 }))
        assertTrue(FrameDeduper.isBlank(IntArray(4)))
        assertFalse(FrameDeduper.isBlank(intArrayOf(0, 0, 90, 0)))
    }
}
