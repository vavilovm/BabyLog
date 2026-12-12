package com.mark.babylog.sleep

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Civil day boundaries with monotonic elapsed-time coordinates, including 23/25-hour days. */
internal class SleepDayAxis(
    val day: LocalDate,
    val zone: ZoneId,
    val start: Long = day.atStartOfDay(zone).toInstant().toEpochMilli(),
    val end: Long = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(),
) {
    val duration = end - start
    val changesOffset =
        zone.rules.getOffset(Instant.ofEpochMilli(start)) !=
            zone.rules.getOffset(Instant.ofEpochMilli(end - 1))

    fun fraction(time: Long): Float =
        ((time.coerceIn(start, end) - start).toDouble() / duration).toFloat()

    fun timeAt(fraction: Float): Long = start + (duration * fraction).toLong()
}

/** Preserve the selected occurrence when editing a repeated hour. Gaps advance to valid time. */
internal fun resolveSleepLocalTime(
    local: java.time.LocalDateTime,
    zone: ZoneId,
    preferredOffset: java.time.ZoneOffset,
): Long = java.time.ZonedDateTime.ofLocal(local, zone, preferredOffset).toInstant().toEpochMilli()

/**
 * Noon boundaries put bedtime and the following morning on a single row. Construct each boundary in
 * local time to preserve the repeated or skipped hour.
 */
internal fun overviewAxes(day: LocalDate, zone: ZoneId): List<SleepDayAxis> =
    listOf(day.minusDays(1), day).map { date ->
        val noon = date.atTime(12, 0).atZone(zone)
        SleepDayAxis(
            date,
            zone,
            noon.toInstant().toEpochMilli(),
            noon.plusDays(1).toInstant().toEpochMilli(),
        )
    }

internal fun draftAxes(start: Long, end: Long, now: Long, zone: ZoneId): List<SleepDayAxis> {
    val home = overviewAxes(sleepDate(now, zone), zone)
    val left = minOf(start, end)
    val right = maxOf(start, end)
    if (left >= home.first().start && right <= home.last().end) return home
    val aroundWake = overviewAxes(sleepDate(right, zone), zone)
    if (left >= aroundWake.first().start) return aroundWake
    val last = Instant.ofEpochMilli(right - 1).atZone(zone)
    return overviewAxes(last.toLocalDate().minusDays(if (last.hour < 12) 1 else 0), zone)
}
