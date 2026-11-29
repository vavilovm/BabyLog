package com.mark.babylog

import android.content.res.Configuration
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.mark.babylog.data.BabyEvent
import com.mark.babylog.data.EventType
import java.time.Instant
import java.time.ZoneId

@Preview(name = "День", locale = "ru", widthDp = 393)
@Composable
private fun AwakePreview() = DashboardCardsPreview(false)

@Preview(name = "Ночь", locale = "ru", widthDp = 393, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SleepingPreview() = DashboardCardsPreview(true)

@Composable
private fun DashboardCardsPreview(sleeping: Boolean) {
    val now = Instant.parse("2026-10-15T13:30:00Z").toEpochMilli()
    val zone = ZoneId.of("Europe/Amsterdam")
    val start = now - 5_400_000
    val active =
        if (sleeping) BabyEvent(type = EventType.SLEEP, detail = "BACK", startedAt = start)
        else null
    BabyTheme {
        Surface(color = MaterialTheme.colorScheme.background) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SleepStatusCard(active, start, now, zone, {}, {}, {})
                val night = currentNight(now, zone)
                NightWakeupsCard(night, mapOf(night.toEpochDay() to 2)) { _, _ -> }
            }
        }
    }
}
