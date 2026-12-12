package com.mark.babylog

import com.mark.babylog.data.BabyEvent
import com.mark.babylog.data.EventType
import com.mark.babylog.sleep.*
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class SleepStatisticsTest {
    private val zone = ZoneId.of("Europe/Amsterdam")
    private val day = LocalDate.of(2026, 10, 24)

    private fun at(date: LocalDate, hour: Int) =
        date.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

    private fun sleep(start: Long, end: Long?) =
        BabyEvent(
            type = EventType.SLEEP,
            detail = "BACK",
            startedAt = start,
            endedAt = end,
            sleepRecordVersion = 1,
        )

    @Test
    fun consecutiveNightsStayWholeAndNeverMixOnTheMiddleDate() {
        val next = day.plusDays(1)
        val sessions =
            listOf(
                sleep(at(day.minusDays(1), 21), at(day, 7)),
                sleep(at(day, 12), at(day, 14)),
                sleep(at(day, 22), at(next, 7)),
            )
        val now = at(next, 12)
        val today = sleepDayStatistics(sessions, day, now, zone)
        // The autumn clock change adds one elapsed hour to the second night.
        assertEquals(10 * 3_600_000L, today.nighttimeMs)
        assertEquals(2 * 3_600_000L, today.daytimeMs)
        assertEquals(12 * 3_600_000L, today.totalMs)
        assertEquals(13 * 3_600_000L, today.awakeMs)
        assertEquals(1, today.naps)
        assertEquals(2 * 3_600_000L, today.averageNapMs)
        assertEquals(10 * 3_600_000L, today.longestMs)
        assertEquals(
            10 * 3_600_000L,
            sleepDayStatistics(sessions, day.minusDays(1), now, zone).nighttimeMs,
        )
        val morning = sleepDayStatistics(sessions, next, now, zone)
        assertEquals(0L, morning.totalMs)
        assertEquals(5 * 3_600_000L, morning.awakeMs)
    }

    @Test
    fun afterMidnightReturnBelongsToEveningUntilWake() {
        val morning = day.plusDays(1)
        val sessions = listOf(sleep(at(day, 21), at(morning, 0)), sleep(at(morning, 1), null))
        for (hour in listOf(4, 7)) {
            val now = at(morning, hour)
            assertEquals(day, currentSleepDate(sessions, now, zone))
            val stats = sleepDayStatistics(sessions, day, now, zone)
            assertEquals((hour + 3) * 3_600_000L, stats.nighttimeMs)
            assertEquals(16 * 3_600_000L, stats.awakeMs)
            assertFalse(sleepDayStatistics(sessions, morning, now, zone).hasRecords)
        }
        assertEquals(morning, sleepDate(at(morning, 6), zone))
        assertEquals(day, sleepDate(at(morning, 6) - 1, zone))
    }

    @Test
    fun liveNapStopsAtNowAndFutureSleepDoesNotContribute() {
        val result =
            sleepDayStatistics(
                listOf(sleep(at(day, 12), null), sleep(at(day, 15), at(day, 16))),
                day,
                at(day, 13),
                zone,
            )
        assertEquals(3_600_000L, result.daytimeMs)
        assertEquals(6 * 3_600_000L, result.awakeMs)
        assertEquals(1, result.naps)
        assertEquals(3_600_000L, result.averageNapMs)
    }

    @Test
    fun dayBoundariesFollowDstAndPreserveAllElapsedTime() {
        val fallback = LocalDate.of(2026, 10, 25)
        val session = sleep(at(fallback, 0), at(fallback.plusDays(1), 0))
        val result =
            sleepDayStatistics(
                listOf(session),
                fallback.minusDays(1),
                at(fallback.plusDays(1), 1),
                zone,
            )
        assertEquals(25 * 3_600_000L, result.totalMs)
        assertEquals(25 * 3_600_000L, result.nighttimeMs)
        assertEquals(18 * 3_600_000L, result.awakeMs)
    }

    @Test
    fun completedDayAwakeTimeUsesWholeDay() {
        val result =
            sleepDayStatistics(
                listOf(sleep(at(day, 12), at(day, 14))),
                day,
                at(day.plusDays(1), 10),
                zone,
            )
        // The sleep day includes the extra hour when clocks go back.
        assertEquals(23 * 3_600_000L, result.awakeMs)
    }

    @Test
    fun awakeTimeFollowsShortAndLongDstDays() {
        for ((date, hours) in
            listOf(LocalDate.of(2026, 3, 28) to 23, LocalDate.of(2026, 10, 24) to 25)) {
            val result =
                sleepDayStatistics(
                    listOf(sleep(at(date, 12), at(date, 14))),
                    date,
                    at(date.plusDays(1), 10),
                    zone,
                )
            assertEquals((hours - 2) * 3_600_000L, result.awakeMs)
        }
    }

    @Test
    fun futureDayHasNoElapsedAwakeTime() {
        val result = sleepDayStatistics(emptyList(), day.plusDays(1), at(day, 13), zone)
        assertEquals(0L, result.awakeMs)
        assertFalse(result.hasRecords)
    }

    @Test
    fun averagesIgnoreMissingDaysAndUnfinishedToday() {
        val yesterday = day.minusDays(1)
        val session = sleep(at(yesterday, 12), at(yesterday, 14))
        val days =
            (0..6).map {
                sleepDayStatistics(listOf(session), day.minusDays(it.toLong()), at(day, 13), zone)
            }
        val average = requireNotNull(sleepPeriodAverage(days, day))
        assertEquals(1, average.days)
        assertEquals(2 * 3_600_000L, average.totalMs)
        assertNull(sleepPeriodAverage(days.filter { !it.hasRecords }, day))
        val today = sleepDayStatistics(listOf(sleep(at(day, 12), null)), day, at(day, 13), zone)
        assertNull(sleepPeriodAverage(listOf(today), day))
    }
}
