package com.mark.babylog

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mark.babylog.data.*
import com.mark.babylog.sleep.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val Context.journal
    get() = getSharedPreferences("journal", Context.MODE_PRIVATE)

@Composable
internal fun JournalNav(tab: Int, select: (Int) -> Unit) {
    NavigationBar(containerColor = MaterialTheme.colorScheme.surface, tonalElevation = 0.dp) {
        listOf(
                "Сегодня" to Icons.Outlined.Today,
                "Ритм" to Icons.Outlined.Insights,
                "Журнал" to Icons.AutoMirrored.Outlined.MenuBook,
            )
            .forEachIndexed { index, (title, icon) ->
                NavigationBarItem(
                    selected = tab == index,
                    onClick = { select(index) },
                    icon = { Icon(icon, null) },
                    label = { Text(title) },
                )
            }
    }
}

@Composable
internal fun DayOverview(sessions: List<BabyEvent>, now: Long, zone: ZoneId, add: () -> Unit) {
    val day = currentSleepDate(sessions, now, zone)
    val stats = sleepDayStatistics(sessions, day, now, zone)
    val start = sleepDayStart(sessions, day, now, zone)
    val morning =
        sessions.lastOrNull {
            it.endedAt != null &&
                it.endedAt <= start &&
                it.endedAt >= day.atTime(4, 0).atZone(zone).toInstant().toEpochMilli()
        }
    val end = day.plusDays(1).atTime(6, 0).atZone(zone).toInstant().toEpochMilli()
    val axisStart = day.atTime(6, 0).atZone(zone).toInstant().toEpochMilli()
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                day.format(
                    DateTimeFormatter.ofPattern("d MMMM · EEE", Locale.forLanguageTag("ru"))
                ),
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
            )
            TextButton(onClick = add) { Text("+ Добавить сон") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(
                    "Подъём" to (morning?.endedAt?.let { clock(it, zone) } ?: "—"),
                    "Сны днём" to stats.naps.toString(),
                    "Всего днём" to duration(stats.daytimeMs),
                )
                .forEach { (key, value) ->
                    Column(Modifier.weight(1f)) {
                        Text(
                            key,
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                        )
                        Text(
                            value,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
        }
        Canvas(
            Modifier.fillMaxWidth().padding(top = 10.dp).height(18.dp).semantics {
                contentDescription = "Сон за сутки с 06:00, всего ${duration(stats.totalMs)}"
            }
        ) {
            fun x(time: Long) =
                ((time - axisStart).toDouble() / (end - axisStart)).coerceIn(0.0, 1.0).toFloat() *
                    size.width
            drawRoundRect(colors.surfaceVariant, cornerRadius = CornerRadius(6f))
            sessions.forEach { e ->
                val l = x(e.startedAt)
                val r = x(e.endedAt ?: now)
                if (r > l)
                    drawRoundRect(
                        colors.primary,
                        Offset(l, 0f),
                        Size(r - l, size.height),
                        CornerRadius(5f),
                    )
            }
            drawLine(colors.secondary, Offset(x(now), 0f), Offset(x(now), size.height), 2.dp.toPx())
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            listOf("06", "12", "18", "00", "06").forEach {
                Text(
                    it,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
internal fun JournalRow(
    e: BabyEvent,
    now: Long,
    zone: ZoneId,
    conflict: Boolean,
    note: String,
    edit: () -> Unit,
) {
    val start = Instant.ofEpochMilli(e.startedAt).atZone(zone)
    val night = start.hour !in 6..17
    val known = e.sleepRecordVersion == 1
    val end = e.endedAt?.let { clock(it, zone) } ?: "сейчас"
    val lastDate = e.endedAt?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
    val dateLabel = DateTimeFormatter.ofPattern("d MMM", Locale.forLanguageTag("ru"))
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth()
            .clickable(onClick = edit)
            .padding(vertical = 9.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            if (night) Icons.Outlined.Bedtime else Icons.Outlined.LightMode,
            null,
            tint = if (night) colors.primary else colors.secondary,
            modifier = Modifier.size(20.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(
                clock(e.startedAt, zone) + (if (known) " — $end" else ""),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                listOfNotNull(
                        start.format(dateLabel) +
                            if (known && lastDate != null && lastDate != start.toLocalDate())
                                " – ${lastDate.format(dateLabel)}"
                            else "",
                        e.authorName?.takeIf { it.isNotBlank() },
                        note.takeIf { it.isNotBlank() },
                    )
                    .joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
            if (conflict) Text("Проверить время", color = colors.error)
        }
        Text(
            if (known) duration((e.endedAt ?: now) - e.startedAt) else "Отметка",
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

@Composable
internal fun EarlierDialog(
    active: BabyEvent?,
    minTime: Long?,
    zone: ZoneId,
    dismiss: () -> Unit,
    submit: (Long) -> Unit,
) {
    val context = LocalContext.current
    val now = remember { System.currentTimeMillis() }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (active == null) "Когда начался сон?" else "Когда было пробуждение?") },
        text = {
            Column {
                listOf(5, 10, 15, 30).forEach { minutes ->
                    val time = now - minutes * 60_000L
                    TextButton(
                        onClick = { submit(time) },
                        enabled = minTime == null || time > minTime,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("${clock(time,zone)} · $minutes мин назад")
                    }
                }
                TextButton(
                    onClick = {
                        val local = Instant.ofEpochMilli(now).atZone(zone)
                        android.app
                            .TimePickerDialog(
                                context,
                                { _, h, m ->
                                    val chosen =
                                        local.withHour(h).withMinute(m).withSecond(0).withNano(0)
                                    submit(
                                        (if (chosen > local) chosen.minusDays(1) else chosen)
                                            .toInstant()
                                            .toEpochMilli()
                                    )
                                },
                                local.hour,
                                local.minute,
                                true,
                            )
                            .show()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Другое время…")
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("Отмена") } },
    )
}
