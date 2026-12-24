package com.ubertracker.drivers.engine

enum class TripPhase { NONE, TO_PICKUP, ON_TRIP }

/** What one screen of the driver app says about the ride. */
data class RideScreen(
    val pickup: Boolean,
    val startSlider: Boolean,
    val dropoff: Boolean,
    val completeSlider: Boolean,
    val finished: Boolean,
    val waitingForOffers: Boolean,
    val canceled: Boolean,
) {
    companion object {
        private fun rx(p: String) = Regex(p, RegexOption.IGNORE_CASE)

        // Buttons are short lines: "Start UberX", "Slide to complete", "Complete UberX".
        private val start = rx("""^\W*(?:(?:slide|swipe) to start\b.*|start\s+(?!nav|earn|driv|time|now|at\b|your\b)\w+(?:\s+\w+)?)\W*$""")
        private val complete = rx("""^\W*(?:(?:slide|swipe) to complete\b.*|(?:complete|end)\s+(?!your\b|the\b|profile|by\b)\w+(?:\s+\w+)?)\W*$""")
        private val pickup = rx("""^\W*pick(?:ing)?[- ]?up\b|waiting for (?:your )?rider|(?:arrived|arriving|arrive) at (?:the )?pick[- ]?up|notify rider""")
        private val dropoff = rx("""^\W*drop(?:ping)?[- ]?off\b|(?:arrived|arriving|arrive) at (?:the )?drop[- ]?off""")
        private val finished = rx("""\b(?:trip|ride) complete(?:d)?\b|\brate (?:your )?(?:rider|trip)\b|how was your (?:trip|ride|rider)|\byou earned\b""")
        private val waiting = rx("""\b(?:finding|looking for|searching for) (?:trips|rides|requests)\b""")
        private val canceled = rx("""\b(?:trip|ride|rider|request)\b.{0,12}\bcancel+ed\b|\bcancel+ed (?:the|this|your) (?:trip|ride)\b""")

        fun of(text: String): RideScreen {
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            fun any(r: Regex) = lines.any { r.containsMatchIn(it) }
            val done = any(finished)
            return RideScreen(
                pickup = any(pickup), startSlider = any(start), dropoff = any(dropoff),
                completeSlider = !done && any(complete), finished = done,
                waitingForOffers = any(waiting), canceled = any(canceled),
            )
        }
    }
}

/**
 * Follows a ride from the offer to the drop-off by what the driver app shows. It only watches: the
 * driver accepts, starts and completes the ride in the driver app as always.
 */
class TripTracker<T : Any> {
    sealed interface Event<out T> { val ride: T }
    data class Accepted<T>(override val ride: T) : Event<T>
    data class PickedUp<T>(override val ride: T) : Event<T>
    data class Completed<T>(override val ride: T) : Event<T>
    data class Canceled<T>(override val ride: T) : Event<T>

    private class Candidate<T>(val ride: T, var offer: ParsedOffer, var expiresMs: Long)

    var phase = TripPhase.NONE
        private set
    var ride: T? = null
        private set

    private var offer: ParsedOffer? = null
    private var phaseSinceMs = 0L
    private val candidates = ArrayDeque<Candidate<T>>()

    /** The slider that ends the current phase was on screen, and since when it is gone. */
    private var sliderSeen = false
    private var quietSinceMs: Long? = null
    private var idleSinceMs: Long? = null

    /** True while the whole screen is worth reading, not only the offer area. */
    @Volatile
    var watching = false
        private set

    fun offerSeen(ride: T, offer: ParsedOffer, nowMs: Long) {
        candidates.firstOrNull { it.ride == ride }?.let {
            it.offer = offer
            it.expiresMs = nowMs + CANDIDATE_MS
            return
        }
        candidates += Candidate(ride, offer, nowMs + CANDIDATE_MS)
        if (candidates.size > MAX_CANDIDATES) candidates.removeFirst()
        watching = true
    }

    /**
     * Feed every screen. [trusted] means the driver app is known to be in front, so a missing button
     * really is gone and not just hidden behind another app. Call again after an event, because one
     * screen can end a ride and show the next one.
     */
    fun read(text: String, offerOnScreen: Boolean, trusted: Boolean, nowMs: Long): Event<T>? {
        if (offerOnScreen) {
            candidates.lastOrNull()?.expiresMs = nowMs + CANDIDATE_MS
            if (phase == TripPhase.NONE) return null
        }
        val s = RideScreen.of(text)
        return when (phase) {
            TripPhase.NONE -> beforeRide(s, text, nowMs)
            TripPhase.TO_PICKUP -> toPickup(s, offerOnScreen, trusted, nowMs)
            TripPhase.ON_TRIP -> onTrip(s, offerOnScreen, trusted, nowMs)
        }
    }

    private fun beforeRide(s: RideScreen, text: String, now: Long): Event<T>? {
        candidates.removeAll { it.expiresMs < now }
        if (s.waitingForOffers) candidates.clear()
        watching = candidates.isNotEmpty()
        if (!s.pickup && !s.startSlider) return null
        val lower = text.lowercase()
        fun likeness(c: Candidate<T>): Double {
            val words = c.offer.pickupArea.orEmpty().lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 4 }
            return if (words.isEmpty()) 0.0 else words.count { it in lower }.toDouble() / words.size
        }
        // Usually the last offer. After a ride with several offers on the way, the address decides.
        val c = candidates.reversed().maxByOrNull(::likeness) ?: return null
        begin(c.ride, c.offer, TripPhase.TO_PICKUP, now)
        candidates.clear()
        return Accepted(c.ride)
    }

    private fun toPickup(s: RideScreen, offerOnScreen: Boolean, trusted: Boolean, now: Long): Event<T>? {
        if (s.canceled) return end(now, ::Canceled)
        if (s.startSlider) sliderSeen = true
        if (s.completeSlider || (s.dropoff && !s.pickup && !s.startSlider)) return pickedUp(now)
        if (s.waitingForOffers && !s.pickup) {
            // Back to waiting without a drop-off. Either the rider canceled or the whole ride was missed.
            val since = idleSinceMs ?: now.also { idleSinceMs = it }
            if (now - since < SETTLE_MS) return null
            val planned = (offer?.totalMinutes ?: 0.0) * MINUTE
            return if (planned > 0 && now - phaseSinceMs >= planned * 0.6) end(now, ::Completed) else end(now, ::Canceled)
        }
        idleSinceMs = null
        quiet(sliderSeen && !s.startSlider && !s.pickup && !offerOnScreen && trusted, now)
        return tick(trusted, now)
    }

    private fun onTrip(s: RideScreen, offerOnScreen: Boolean, trusted: Boolean, now: Long): Event<T>? {
        if (s.canceled && !s.completeSlider) return end(now, ::Canceled)
        if (s.completeSlider) {
            sliderSeen = true
            quietSinceMs = null
            return null
        }
        val nextRide = (s.pickup || s.startSlider) && !s.dropoff
        val over = s.finished || s.waitingForOffers || nextRide
        if (over && (sliderSeen || farAlong(now))) return end(now, ::Completed)
        quiet(sliderSeen && !s.dropoff && !offerOnScreen && trusted, now)
        return tick(trusted, now)
    }

    private fun quiet(isQuiet: Boolean, now: Long) {
        quietSinceMs = if (isQuiet) quietSinceMs ?: now else null
    }

    /** A still screen sends no new reads, so time has to be checked separately too. */
    fun tick(trusted: Boolean, nowMs: Long): Event<T>? {
        val since = quietSinceMs ?: return null
        if (!trusted) {
            quietSinceMs = null
            return null
        }
        if (nowMs - since < SETTLE_MS) return null
        return when (phase) {
            TripPhase.TO_PICKUP -> pickedUp(nowMs)
            TripPhase.ON_TRIP -> if (farAlong(nowMs)) end(nowMs, ::Completed) else null
            TripPhase.NONE -> null
        }
    }

    private fun farAlong(now: Long) = now - phaseSinceMs >= (offer?.tripMinutes ?: 0.0) * MINUTE * 0.4

    private fun pickedUp(now: Long): Event<T> {
        begin(ride!!, offer, TripPhase.ON_TRIP, now)
        return PickedUp(ride!!)
    }

    private fun begin(ride: T, offer: ParsedOffer?, phase: TripPhase, now: Long) {
        this.ride = ride
        this.offer = offer
        this.phase = phase
        phaseSinceMs = now
        sliderSeen = false
        quietSinceMs = null
        idleSinceMs = null
        watching = true
    }

    private fun end(now: Long, event: (T) -> Event<T>): Event<T> {
        val r = ride!!
        stop(now)
        return event(r)
    }

    /** Picks a ride up again after the app was closed in the middle of it. */
    fun resume(ride: T, offer: ParsedOffer, phase: TripPhase, sinceMs: Long) = begin(ride, offer, phase, sinceMs)

    /** Ends tracking. Offers seen during the ride get fresh time, because one may be the next ride. */
    fun stop(nowMs: Long) {
        if (phase != TripPhase.NONE) candidates.forEach { it.expiresMs = nowMs + CANDIDATE_MS }
        phase = TripPhase.NONE
        ride = null
        offer = null
        sliderSeen = false
        quietSinceMs = null
        idleSinceMs = null
        watching = candidates.isNotEmpty()
    }

    private companion object {
        const val MINUTE = 60_000.0
        const val SETTLE_MS = 8_000L
        const val CANDIDATE_MS = 3 * 60_000L
        const val MAX_CANDIDATES = 6
    }
}
