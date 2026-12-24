package com.ubertracker.drivers.engine

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** A driver's day runs 4 AM to 4 AM, so a Friday night shift stays on Friday. */
class ShiftClock(private val zoneId: ZoneId = ZoneId.systemDefault()) {

    private fun driverDate(nowMs: Long): LocalDate {
        val t = Instant.ofEpochMilli(nowMs).atZone(zoneId)
        return if (t.toLocalTime() < DAY_START) t.toLocalDate().minusDays(1) else t.toLocalDate()
    }

    fun dayStartMs(nowMs: Long): Long = driverDate(nowMs).atTime(DAY_START).atZone(zoneId).toInstant().toEpochMilli()

    /** Rides finished from this moment count toward the goal: the start of the day, or today's reset if there was one. */
    fun goalStartMs(nowMs: Long, resetMs: Long): Long = maxOf(dayStartMs(nowMs), resetMs.takeIf { it <= nowMs } ?: 0L)

    /** Hours until the finish time. Zero once it has passed, null when no finish time is set. */
    fun hoursLeft(nowMs: Long, finishMinuteOfDay: Int?): Double? {
        if (finishMinuteOfDay == null) return null
        val time = LocalTime.of(finishMinuteOfDay / 60, finishMinuteOfDay % 60)
        val date = driverDate(nowMs).let { if (time < DAY_START) it.plusDays(1) else it }
        val finish = date.atTime(time).atZone(zoneId).toInstant()
        return (Duration.between(Instant.ofEpochMilli(nowMs), finish).toMillis() / 3_600_000.0).coerceAtLeast(0.0)
    }

    companion object {
        private val DAY_START: LocalTime = LocalTime.of(4, 0)

        /** Parses "22:30" or "2230". Returns minutes after midnight, or null. */
        fun parseTime(text: String): Int? {
            val m = Regex("""^\s*(\d{1,2}):?(\d{2})\s*$""").find(text) ?: return null
            val h = m.groupValues[1].toInt()
            val min = m.groupValues[2].toInt()
            return if (h in 0..23 && min in 0..59) h * 60 + min else null
        }

        fun formatTime(minuteOfDay: Int): String =
            String.format(java.util.Locale.US, "%02d:%02d", minuteOfDay / 60, minuteOfDay % 60)
    }
}
