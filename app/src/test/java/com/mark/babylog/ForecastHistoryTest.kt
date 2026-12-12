package com.mark.babylog

import com.mark.babylog.data.BabyEvent
import com.mark.babylog.data.EventType
import org.junit.Assert.*
import org.junit.Test

class ForecastHistoryTest {
    @Test
    fun serializationRoundTripsAndIgnoresMalformedRows() {
        val source =
            listOf(
                ForecastRecord(1_000, 2_000, 3_000, 1_500),
                ForecastRecord(4_000, 5_000, 6_000, 4_500, 5_500),
            )
        val raw =
            source.joinToString("\n") {
                "${it.wake}|${it.firstExpected}|${it.latestExpected}|${it.shownAt}|${it.onset ?: ""}"
            }
        assertEquals(source, parseForecastRecords("bad row\n$raw"))
    }

    @Test
    fun scoresOnlyOnsetsLoggedAfterForecastWasShown() {
        val wake = 1_000_000L
        val record = ForecastRecord(wake, wake + 3_000_000, wake + 2_000_000, wake + 100_000)
        val before =
            BabyEvent(
                type = EventType.SLEEP,
                detail = "",
                startedAt = wake - 50_000,
                endedAt = wake,
                sleepRecordVersion = 1,
            )
        val after =
            BabyEvent(
                type = EventType.SLEEP,
                detail = "",
                startedAt = wake + 2_500_000,
                endedAt = wake + 3_500_000,
                sleepRecordVersion = 1,
            )
        val (linked, result) =
            forecastAccuracy(listOf(record), listOf(before, after), wake + 5_000_000)
        assertEquals(wake + 2_500_000, linked.single().onset)
        assertNull(forecastAccuracy(linked, listOf(before), wake + 5_000_000).second)
        assertNull(
            forecastAccuracy(
                    linked,
                    listOf(before, after.copy(startedAt = wake + 50_000)),
                    wake + 5_000_000,
                )
                .second
        )
        assertEquals(1, result?.count)
        assertEquals(500_000L, result!!.firstErrorMs)
        assertEquals(500_000L, result.latestErrorMs)
    }
}
