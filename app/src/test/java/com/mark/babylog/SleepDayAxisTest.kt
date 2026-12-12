package com.mark.babylog

import com.mark.babylog.sleep.SleepDayAxis
import com.mark.babylog.sleep.resolveSleepLocalTime
import java.time.*
import org.junit.Assert.*
import org.junit.Test

class SleepDayAxisTest {
    private val zone = ZoneId.of("Europe/Amsterdam")

    @Test
    fun repeatedHourHasDistinctForwardCoordinates() {
        val axis = SleepDayAxis(LocalDate.of(2026, 10, 25), zone)
        val local = LocalDateTime.of(2026, 10, 25, 2, 30)
        val first = local.atZone(zone).withEarlierOffsetAtOverlap().toInstant().toEpochMilli()
        val second = local.atZone(zone).withLaterOffsetAtOverlap().toInstant().toEpochMilli()
        assertTrue(axis.changesOffset)
        assertEquals(25 * 3_600_000L, axis.duration)
        assertEquals(1f / 25, axis.fraction(second) - axis.fraction(first), 0.00001f)
        assertEquals(0f, axis.fraction(axis.start - 1), 0f)
        assertEquals(1f, axis.fraction(axis.end + 1), 0f)
    }

    @Test
    fun springGapDoesNotInventAnHourOfSleep() {
        val axis = SleepDayAxis(LocalDate.of(2026, 3, 29), zone)
        val first = axis.day.atTime(1, 30).atZone(zone).toInstant().toEpochMilli()
        val second = axis.day.atTime(3, 30).atZone(zone).toInstant().toEpochMilli()
        assertTrue(axis.changesOffset)
        assertEquals(23 * 3_600_000L, axis.duration)
        assertEquals(1f / 23, axis.fraction(second) - axis.fraction(first), 0.00001f)
    }

    @Test
    fun editingRepeatedHourKeepsSelectedOccurrence() {
        val local = LocalDateTime.of(2026, 10, 25, 2, 30)
        val earlier = resolveSleepLocalTime(local, zone, ZoneOffset.ofHours(2))
        val later = resolveSleepLocalTime(local, zone, ZoneOffset.ofHours(1))
        assertEquals(3_600_000L, later - earlier)
        assertEquals(
            later + 60_000,
            resolveSleepLocalTime(local.plusMinutes(1), zone, ZoneOffset.ofHours(1)),
        )
        val gap =
            resolveSleepLocalTime(LocalDateTime.of(2026, 3, 29, 2, 30), zone, ZoneOffset.ofHours(1))
        assertEquals(3, Instant.ofEpochMilli(gap).atZone(zone).hour)
    }

    @Test
    fun ordinaryDaysKeepTheirExistingClockPositions() {
        val axis = SleepDayAxis(LocalDate.of(2026, 10, 16), zone)
        assertFalse(axis.changesOffset)
        assertEquals(24 * 3_600_000L, axis.duration)
        assertEquals(
            0.25f,
            axis.fraction(axis.day.atTime(6, 0).atZone(zone).toInstant().toEpochMilli()),
            0f,
        )
    }

    @Test
    fun compactAxisKeepsAfterMidnightAndLateMorningWakeOnOneRow() {
        val day = LocalDate.of(2026, 10, 24)
        val night = day.plusDays(1).atTime(3, 30).atZone(zone).toInstant().toEpochMilli()
        val morning = day.plusDays(1).atTime(7, 30).atZone(zone).toInstant().toEpochMilli()
        val axes = com.mark.babylog.sleep.overviewAxes(day.plusDays(1), zone)
        val axis = axes.first()
        assertEquals(axis.end, axes.last().start)
        assertEquals(25 * 3_600_000L, axis.duration)
        assertEquals(12, Instant.ofEpochMilli(axis.start).atZone(zone).hour)
        assertTrue(axis.changesOffset)
        assertTrue(axis.fraction(night) < axis.fraction(morning))
        assertTrue(axis.fraction(morning) < 1f)
    }

    @Test
    fun historicalDraftFollowsItsDatesAndKeepsTheEntireNightTogether() {
        val night = LocalDate.of(2025, 12, 31).atTime(21, 0).atZone(zone).toInstant().toEpochMilli()
        val end = night + 10 * 3_600_000
        val rows = com.mark.babylog.sleep.draftAxes(night, end, end + 100 * 86_400_000L, zone)
        assertEquals(2, rows.size)
        assertEquals(LocalDate.of(2025, 12, 31), rows.first().day)
        assertTrue(night >= rows.first().start && end < rows.first().end)
        assertEquals(rows.first().end, rows.last().start)
    }
}
