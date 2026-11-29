package com.mark.babylog

import android.app.DatePickerDialog
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val nightDateFormat = DateTimeFormatter.ofPattern("d MMM", Locale.forLanguageTag("ru"))

internal fun currentNight(now: Long, zone: ZoneId): LocalDate {
    val local = Instant.ofEpochMilli(now).atZone(zone)
    // From the evening through the following day, use the date the night began.
    return local.toLocalDate().minusDays(if (local.hour < 18) 1L else 0L)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NightWakeupsCard(
    latestNight: LocalDate,
    counts: Map<Long, Int>?,
    onAdjust: (Long, Int) -> Unit,
) {
    val context = LocalContext.current
    var selectedDay by rememberSaveable { mutableStateOf<Long?>(null) }
    val night = selectedDay?.let(LocalDate::ofEpochDay)?.coerceAtMost(latestNight) ?: latestNight
    val day = night.toEpochDay()
    val count = counts?.get(day)
    fun select(date: LocalDate) {
        selectedDay = date.takeIf { it < latestNight }?.toEpochDay()
    }

    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    "Ночные пробуждения",
                    modifier = Modifier.align(Alignment.CenterVertically),
                    style = MaterialTheme.typography.titleMedium,
                )
                Row(
                    modifier = Modifier.align(Alignment.CenterVertically),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    OutlinedIconButton(
                        onClick = { onAdjust(day, -1) },
                        enabled = (count ?: 0) > 0,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(Icons.Outlined.Remove, "Уменьшить число пробуждений")
                    }
                    Text(
                        count?.toString() ?: "—",
                        modifier =
                            Modifier.widthIn(min = 32.dp).semantics {
                                liveRegion = LiveRegionMode.Polite
                            },
                        style = MaterialTheme.typography.headlineMedium,
                        textAlign = TextAlign.Center,
                    )
                    FilledIconButton(
                        onClick = { onAdjust(day, 1) },
                        enabled = counts != null && count != Int.MAX_VALUE,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(Icons.Outlined.Add, "Добавить пробуждение")
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                IconButton(onClick = { select(night.minusDays(1)) }) {
                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, "Предыдущая ночь")
                }
                TextButton(
                    onClick = {
                        DatePickerDialog(
                                context,
                                { _, year, month, date ->
                                    select(LocalDate.of(year, month + 1, date))
                                },
                                night.year,
                                night.monthValue - 1,
                                night.dayOfMonth,
                            )
                            .apply {
                                datePicker.maxDate =
                                    latestNight
                                        .atTime(23, 59)
                                        .atZone(ZoneId.systemDefault())
                                        .toInstant()
                                        .toEpochMilli()
                            }
                            .show()
                    }
                ) {
                    Text(
                        "${night.format(nightDateFormat)} – ${night.plusDays(1).format(nightDateFormat)}",
                        textAlign = TextAlign.Center,
                    )
                }
                IconButton(onClick = { select(night.plusDays(1)) }, enabled = night < latestNight) {
                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "Следующая ночь")
                }
            }
            if (counts != null && count == null) {
                TextButton(onClick = { onAdjust(day, 0) }) { Text("Без пробуждений") }
            }
        }
    }
}
