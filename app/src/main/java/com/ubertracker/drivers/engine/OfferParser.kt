package com.ubertracker.drivers.engine

data class ParsedOffer(
    val fare: Double?,
    val pickupMiles: Double?,
    val pickupMinutes: Double?,
    val tripMiles: Double?,
    val tripMinutes: Double?,
    val pickupArea: String?,
    val dropoffArea: String?,
    /** True when the text looks like an offer card, even if some numbers could not be read. */
    val isOfferLike: Boolean,
) {
    val totalMiles: Double?
        get() = if (pickupMiles != null && tripMiles != null) pickupMiles + tripMiles else null
    val totalMinutes: Double?
        get() = if (pickupMinutes != null && tripMinutes != null) pickupMinutes + tripMinutes else null
    val isComplete: Boolean
        get() = fare != null && totalMiles != null && (totalMinutes ?: 0.0) > 0.0

    val missing: List<String>
        get() = buildList {
            if (fare == null) add("fare")
            if (totalMiles == null) add("miles")
            if ((totalMinutes ?: 0.0) <= 0.0) add("minutes")
        }

    val signature: String
        get() = "$fare|$pickupMiles|$pickupMinutes|$tripMiles|$tripMinutes"
}

/**
 * Turns OCR text from an offer card into numbers. It never guesses: a number that cannot be read
 * stays null, and the verdict becomes CHECK.
 */
object OfferParser {
    private const val KM_TO_MILES = 0.621371

    // OCR often reads "$" as "S" and drops the decimal point ("$12 45").
    private val money = Regex("""(?<![A-Za-z0-9.])([+\-]?)\s*(?:US)?[$][\s]?(\d{1,4}(?:,\d{3})?)(?:[.,\s](\d{2}))?(?!\d)""")
    private val moneyAsS = Regex("""(?<![A-Za-z0-9.+])()S(\d{1,3})[.,](\d{2})(?!\d)""")
    private val ratePerUnit = Regex("""^\s*/|^\s*(?:per\b|an hour)""", RegexOption.IGNORE_CASE)
    private val bonusLine = Regex("""\b(includ\w*|surge|bonus|promo\w*|tips?|extra|quest|boost|priority)\b""", RegexOption.IGNORE_CASE)

    private val hoursPart = """(?:(\d{1,2})\s*(?:hours?|hrs?|h)\b\s*)?"""
    private val minutesPart = """(?:(\d{1,3})\s*m[il1]ns?(?:utes?)?\b\.?)?"""
    private val distancePart = """(\d{1,3}(?:[.,]\d{1,2})?)\s*(m[il1](?:les?)?|km|k[il1]lometers?)\b"""
    private val leg = Regex("$hoursPart$minutesPart\\s*[(\\[{]?\\s*$distancePart", RegexOption.IGNORE_CASE)

    private val pickupWord = Regex("""\b(away|pick-?up)\b""", RegexOption.IGNORE_CASE)
    private val tripWord = Regex("""\btrip\b""", RegexOption.IGNORE_CASE)
    private val totalWord = Regex("""\btotal\b""", RegexOption.IGNORE_CASE)
    private val offerWord = Regex("""\b(accept|match|decline|exclusive|away|uberx|comfort|uber\s?xl)\b""", RegexOption.IGNORE_CASE)

    private data class Leg(val miles: Double, val minutes: Double?, val line: Int, val text: String)

    fun parse(raw: String): ParsedOffer {
        val lines = raw.lines().map(::cleanLine).filter { it.isNotBlank() }
        val fare = findFare(lines)
        val legs = findLegs(lines)

        var pickup: Leg? = null
        var trip: Leg? = null
        when {
            legs.size >= 2 -> {
                pickup = legs.firstOrNull { pickupWord.containsMatchIn(it.text) } ?: legs[0]
                val rest = legs.filter { it !== pickup }
                trip = rest.firstOrNull { tripWord.containsMatchIn(it.text) } ?: rest.first()
            }
            legs.size == 1 -> {
                val only = legs[0]
                when {
                    totalWord.containsMatchIn(only.text) -> {
                        pickup = Leg(0.0, 0.0, only.line, "")
                        trip = only
                    }
                    pickupWord.containsMatchIn(only.text) -> pickup = only
                    // An unlabelled single leg could be either one. Treat it as the trip; the missing
                    // pickup keeps the verdict at CHECK instead of flattering the offer.
                    else -> trip = only
                }
            }
        }

        val signals = offerWord.findAll(lines.joinToString("\n")).count()
        val offerLike = (fare != null && legs.isNotEmpty()) ||
            legs.size >= 2 && signals >= 1 ||
            fare != null && signals >= 2

        return ParsedOffer(
            fare = fare,
            pickupMiles = pickup?.miles,
            pickupMinutes = pickup?.minutes,
            tripMiles = trip?.miles,
            tripMinutes = trip?.minutes,
            pickupArea = pickup?.takeIf { it.text.isNotEmpty() }?.let { areaAfter(lines, it.line) },
            dropoffArea = trip?.let { areaAfter(lines, it.line) },
            isOfferLike = offerLike,
        )
    }

    private fun cleanLine(line: String): String = line.trim()
        .replace(Regex("""(?<=\d)[oO](?=[\d.,]|\b)"""), "0")
        .replace(Regex("""(?<=[$.,\d])[lI](?=[\d.,])"""), "1")
        .replace(Regex("""\s+"""), " ")

    private fun findFare(lines: List<String>): Double? {
        for (pattern in listOf(money, moneyAsS)) {
            for (line in lines) {
                for (m in pattern.findAll(line)) {
                    if (m.groupValues[1].isNotEmpty()) continue // "+$3.00" is an add-on
                    if (ratePerUnit.containsMatchIn(line.substring(m.range.last + 1))) continue // "$25/hr"
                    if (bonusLine.containsMatchIn(line)) continue
                    val whole = m.groupValues[2].replace(",", "").toDoubleOrNull() ?: continue
                    val cents = m.groupValues[3].toDoubleOrNull() ?: 0.0
                    val value = whole + cents / 100
                    if (value in 1.0..2000.0) return value
                }
            }
        }
        return null
    }

    private fun findLegs(lines: List<String>): List<Leg> = buildList {
        lines.forEachIndexed { i, line ->
            // A card can wrap "23 mins" and "(12.4 mi) trip" onto two lines.
            val prev = lines.getOrNull(i - 1)
            val wrapped = prev != null && !prev.contains(Regex("""\bm[il1]\b|\bkm\b""", RegexOption.IGNORE_CASE)) &&
                prev.matches(Regex(""".*\d\s*(?:m[il1]ns?|hrs?|hours?|minutes?)\.?$""", RegexOption.IGNORE_CASE)) &&
                line.matches(Regex("""^[(\[{]?\s*\d.*"""))
            val text = if (wrapped) "$prev $line" else line
            for (m in leg.findAll(text)) {
                val distance = m.groupValues[3].replace(',', '.').toDoubleOrNull() ?: continue
                val miles = if (m.groupValues[4].startsWith("k", ignoreCase = true)) distance * KM_TO_MILES else distance
                val h = m.groupValues[1].toDoubleOrNull()
                val min = m.groupValues[2].toDoubleOrNull()
                val minutes = if (h == null && min == null) null else (h ?: 0.0) * 60 + (min ?: 0.0)
                add(Leg(miles, minutes, i, text.substring(m.range.first)))
            }
        }
    }

    private fun areaAfter(lines: List<String>, index: Int): String? =
        lines.drop(index + 1).take(1).firstOrNull { line ->
            line.length >= 3 && line.count { it.isLetter() } >= 3 &&
                !leg.containsMatchIn(line) && !line.contains('$') &&
                !line.matches(Regex("""^(accept|match|decline|confirm|x)\W*$""", RegexOption.IGNORE_CASE))
        }
}

/**
 * OCR reads the same card many times and sometimes misreads one frame. This decides when a reading
 * is a new offer, a better reading of the current one, or noise.
 */
class OfferStabilizer(
    private val sameOfferWindowMs: Long = 90_000,
    private val upgradeWindowMs: Long = 10_000,
) {
    enum class Event { NEW, UPDATE, NONE }

    private var current: ParsedOffer? = null
    private var lastSeenMs = 0L
    private var incompleteReads = 0

    /** True while another OCR pass on an unchanged screen could still help. */
    @Volatile
    var wantsAnotherRead: Boolean = false
        private set

    fun feed(offer: ParsedOffer, nowMs: Long): Event {
        if (!offer.isOfferLike) {
            wantsAnotherRead = false
            incompleteReads = 0
            return Event.NONE
        }
        val cur = current
        val sinceSeen = nowMs - lastSeenMs
        if (offer.isComplete) {
            incompleteReads = 0
            wantsAnotherRead = false
            if (cur != null && cur.signature == offer.signature && sinceSeen < sameOfferWindowMs) {
                lastSeenMs = nowMs
                return Event.NONE
            }
            val betterReading = cur != null && sinceSeen < upgradeWindowMs &&
                (sharesReadings(cur, offer))
            current = offer
            lastSeenMs = nowMs
            return if (betterReading) Event.UPDATE else Event.NEW
        }
        // Incomplete: never downgrade a card already on screen.
        if (cur != null && sinceSeen < upgradeWindowMs && sharesReadings(cur, offer)) {
            lastSeenMs = nowMs
            wantsAnotherRead = !cur.isComplete && incompleteReads++ < 5
            return Event.NONE
        }
        incompleteReads++
        wantsAnotherRead = incompleteReads < 5
        if (incompleteReads < 2) return Event.NONE
        current = offer
        lastSeenMs = nowMs
        return Event.NEW
    }

    fun reset() {
        current = null
        incompleteReads = 0
        wantsAnotherRead = false
    }

    /** Same card if nothing contradicts more than one field and at least one number matches. */
    private fun sharesReadings(a: ParsedOffer, b: ParsedOffer): Boolean {
        val pairs = listOf(
            a.fare to b.fare, a.pickupMiles to b.pickupMiles, a.pickupMinutes to b.pickupMinutes,
            a.tripMiles to b.tripMiles, a.tripMinutes to b.tripMinutes,
        ).filter { it.first != null && it.second != null }
        val same = pairs.count { it.first == it.second }
        return same >= 1 && pairs.size - same <= 1
    }
}
