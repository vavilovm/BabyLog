package com.mark.babylog.sleep

import com.mark.babylog.data.BabyEvent
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

data class SleepDayStatistics(
    val day: LocalDate,
    val daytimeMs: Long,
    val nighttimeMs: Long,
    val naps: Int,
    val longestMs: Long,
    val averageNapMs: Long?,
    val hasRecords: Boolean,
    val awakeMs: Long,
) {
    val totalMs: Long
        get() = daytimeMs + nighttimeMs
}

/** Starts before 06:00 belong to the preceding evening, including returns to sleep. */
internal fun sleepDate(time: Long, zone: ZoneId): LocalDate {
    val local = Instant.ofEpochMilli(time).atZone(zone)
    return local.toLocalDate().minusDays(if (local.hour < 6) 1L else 0L)
}

internal fun currentSleepDate(sessions: List<BabyEvent>, now: Long, zone: ZoneId): LocalDate {
    val ongoing =
        sessions.firstOrNull { it.startedAt <= now && (it.endedAt ?: Long.MAX_VALUE) > now }
    return sleepDate(ongoing?.startedAt ?: now, zone)
}

// Move both adjacent boundaries together when a sleep crosses 06:00.
// This keeps the whole sleep on one day and avoids counting its tail as awake.
internal fun sleepDayStart(
    sessions: List<BabyEvent>,
    day: LocalDate,
    now: Long,
    zone: ZoneId,
): Long {
    val morning = day.atTime(6, 0).atZone(zone).toInstant().toEpochMilli()
    val crossing = sessions.firstOrNull { it.startedAt < morning && (it.endedAt ?: now) > morning }
    return if (crossing == null) morning else minOf(crossing.endedAt ?: now, now)
}

/** Callers supply validated, non-overlapping sessions. */
fun sleepDayStatistics(
    sessions: List<BabyEvent>,
    day: LocalDate,
    now: Long,
    zone: ZoneId,
): SleepDayStatistics {
    val start = sleepDayStart(sessions, day, now, zone)
    val end = minOf(sleepDayStart(sessions, day.plusDays(1), now, zone), now)
    var daytime = 0L
    var nighttime = 0L
    var longest = 0L
    val naps = mutableListOf<Long>()
    sessions.forEach { session ->
        val until = minOf(session.endedAt ?: now, now)
        val clipped = (minOf(until, end) - maxOf(session.startedAt, start)).coerceAtLeast(0)
        if (clipped > 0) {
            val localStart = Instant.ofEpochMilli(session.startedAt).atZone(zone)
            if (localStart.hour in 6..17) {
                daytime += clipped
                if (localStart.toLocalDate() == day) naps += clipped
            } else nighttime += clipped
            longest = maxOf(longest, clipped)
        }
    }
    return SleepDayStatistics(
        day,
        daytime,
        nighttime,
        naps.size,
        longest,
        naps.takeIf { it.isNotEmpty() }?.let { it.sum() / it.size },
        longest > 0,
        ((end - start).coerceAtLeast(0) - daytime - nighttime).coerceAtLeast(0),
    )
}

data class SleepPeriodAverage(val days: Int, val daytimeMs: Long, val nighttimeMs: Long) {
    val totalMs: Long
        get() = daytimeMs + nighttimeMs
}

/** Missing logs aren't measured zero sleep; incomplete today never lowers the average. */
fun sleepPeriodAverage(days: List<SleepDayStatistics>, today: LocalDate): SleepPeriodAverage? {
    val recorded = days.filter { it.day < today && it.hasRecords }
    if (recorded.isEmpty()) return null
    return SleepPeriodAverage(
        recorded.size,
        recorded.sumOf { it.daytimeMs } / recorded.size,
        recorded.sumOf { it.nighttimeMs } / recorded.size,
    )
}

/** Median local clock time for nighttime starts and morning ends in the supplied period. */
data class UsualSleepTimes(val bedtimeMinute: Int?, val wakeMinute: Int?)

fun usualSleepTimes(sessions: List<BabyEvent>, now: Long, zone: ZoneId): UsualSleepTimes {
    val bedtimes = mutableListOf<Int>()
    val wakes = mutableListOf<Int>()
    sessions
        .filter { it.sleepRecordVersion == 1 && it.endedAt != null && it.endedAt <= now }
        .forEach { event ->
            val start = Instant.ofEpochMilli(event.startedAt).atZone(zone)
            val end = Instant.ofEpochMilli(event.endedAt!!).atZone(zone)
            if (start.hour >= 18) bedtimes += start.hour * 60 + start.minute
            if (end.hour in 4..11 && end.toLocalDate() != start.toLocalDate())
                wakes += end.hour * 60 + end.minute
        }
    fun median(values: List<Int>): Int? =
        values.sorted().takeIf { it.isNotEmpty() }?.let { it[it.size / 2] }
    return UsualSleepTimes(median(bedtimes), median(wakes))
}
