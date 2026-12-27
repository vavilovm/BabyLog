package com.mark.babylog

import com.mark.babylog.data.BabyEvent
import com.mark.babylog.data.BabyProfile
import com.mark.babylog.data.EventType
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

class ShareSleepDialogTest {
    private val zone = ZoneId.of("Europe/Amsterdam")

    @Test
    fun aiTextIsAnonymizedAndUsesRequestedWindowAndAge() {
        val now = Instant.parse("2026-12-12T12:00:00Z")
        val recent =
            BabyEvent(
                id = 45,
                sleepRecordVersion = 1,
                type = EventType.SLEEP,
                detail = "private note",
                startedAt = now.minusSeconds(3600).toEpochMilli(),
                endedAt = now.toEpochMilli(),
                remoteId = "secret-id",
                authorName = "Private Name",
            )
        val old =
            BabyEvent(
                type = EventType.SLEEP,
                detail = "",
                startedAt = now.minusSeconds(10L * 86400).toEpochMilli(),
            )
        val profile = BabyProfile(birthday = "2026-06-12")
        val output =
            sleepAiText(
                listOf(recent, old, old.copy(startedAt = now.minusSeconds(7200).toEpochMilli())),
                profile,
                zone,
                7,
                "Why?",
                now,
            )
        assertTrue(output.contains("возраст: 6 мес."))
        assertTrue(output.contains("Пропущено незавершённых или некорректных записей: 1"))
        assertTrue(output.contains("12.12 12:00"))
        assertTrue(output.contains("Вопрос: Why?"))
        assertFalse(output.contains("secret-id"))
        assertFalse(output.contains("Private Name"))
        assertFalse(output.contains("private note"))
        assertFalse(output.contains("10.12"))
    }

    @Test
    fun csvUsesZoneAndLeavesUnknownDurationBlank() {
        val event =
            BabyEvent(
                type = EventType.SLEEP,
                detail = "",
                startedAt = Instant.parse("2026-12-12T00:00:00Z").toEpochMilli(),
            )
        val csv = sleepCsv(listOf(event), zone)
        assertTrue(csv.contains("2026-12-12T01:00:00+01:00;;"))
    }

    @Test
    fun allHistoryIncludesPreviousYearsWithoutIdentifyingFields() {
        val now = Instant.parse("2026-12-12T12:00:00Z")
        val start = Instant.parse("2025-08-01T10:00:00Z").toEpochMilli()
        val old =
            BabyEvent(
                type = EventType.SLEEP,
                detail = "sensitive",
                authorName = "parent",
                sleepRecordVersion = 1,
                startedAt = start,
                endedAt = start + 3_600_000,
            )
        val events = listOf(old)
        assertEquals(events, shareWindow(events + old.copy(type = EventType.FEEDING), null, now))
        val text = sleepAiText(events, null, zone, null, "", now)
        assertTrue(text.contains("01.08.2025 12:00"))
        assertFalse(text.contains("sensitive"))
        assertFalse(text.contains("parent"))
        assertEquals(events, shareWindow(events, null, now))
        assertTrue(shareWindow(events, 30, now).isEmpty())
    }
}
