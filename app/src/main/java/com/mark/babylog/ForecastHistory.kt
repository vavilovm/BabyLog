package com.mark.babylog

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.mark.babylog.data.BabyEvent
import com.mark.babylog.sleep.*
import java.time.*
import java.time.format.DateTimeFormatter
import kotlin.math.abs

private const val HISTORY_PREFS = "sleep_forecast_history"
private const val HISTORY_KEY = "records"
private const val DAY_MS = 86_400_000L

internal data class ForecastRecord(
    val wake: Long,
    val firstExpected: Long,
    val latestExpected: Long,
    val shownAt: Long,
    val onset: Long? = null,
)

internal fun parseForecastRecords(raw: String): List<ForecastRecord> =
    raw.lineSequence()
        .mapNotNull { line ->
            val p = line.split('|')
            if (p.size != 5) null
            else
                runCatching {
                        ForecastRecord(
                            p[0].toLong(),
                            p[1].toLong(),
                            p[2].toLong(),
                            p[3].toLong(),
                            p[4].takeIf(String::isNotEmpty)?.toLong(),
                        )
                    }
                    .getOrNull()
        }
        .toList()

private fun serialize(records: List<ForecastRecord>) =
    records.joinToString("\n") {
        "${it.wake}|${it.firstExpected}|${it.latestExpected}|${it.shownAt}|${it.onset ?: ""}"
    }

/** Record each visible revision. A prior actual onset is never linked retroactively. */
internal fun recordShownForecast(
    context: Context,
    lastWake: Long,
    estimate: SleepEstimate,
    now: Long,
) {
    if (
        lastWake <= 0 ||
            estimate.expected <= lastWake ||
            estimate.earliest < lastWake ||
            estimate.latest < estimate.expected ||
            estimate.expected <= now ||
            estimate.latest <= now
    )
        return
    val prefs = context.getSharedPreferences(HISTORY_PREFS, Context.MODE_PRIVATE)
    val records = parseForecastRecords(prefs.getString(HISTORY_KEY, "").orEmpty()).toMutableList()
    val index = records.indexOfLast { it.wake == lastWake }
    if (index >= 0) {
        val old = records[index]
        if (old.latestExpected != estimate.expected)
            records[index] = old.copy(latestExpected = estimate.expected, shownAt = now)
    } else records += ForecastRecord(lastWake, estimate.expected, estimate.expected, now)
    val cutoff = now - 90 * DAY_MS
    prefs
        .edit()
        .putString(HISTORY_KEY, serialize(records.filter { it.wake >= cutoff }.takeLast(300)))
        .apply()
}

internal data class ForecastAccuracy(
    val count: Int,
    val firstErrorMs: Long,
    val latestErrorMs: Long,
)

internal fun forecastAccuracy(
    records: List<ForecastRecord>,
    sessions: List<BabyEvent>,
    now: Long,
): Pair<List<ForecastRecord>, ForecastAccuracy?> {
    val ordered =
        sessions
            .filter { it.sleepRecordVersion == 1 && it.deletedAt == null && it.startedAt <= now }
            .sortedBy { it.startedAt }
    // Recompute from adjacent records so edits and undo also correct past scores.
    val nextByWake =
        ordered.zipWithNext().associate { (previous, next) -> previous.endedAt to next.startedAt }
    val linked =
        records.map { record ->
            val onset =
                nextByWake[record.wake]?.takeIf {
                    it > record.shownAt && it - record.wake in 300_000..28_800_000
                }
            record.copy(onset = onset)
        }
    val evaluated = linked.filter { it.onset != null && now - it.wake <= 90 * DAY_MS }
    return linked to
        evaluated
            .takeIf { it.isNotEmpty() }
            ?.let { rows ->
                ForecastAccuracy(
                    rows.size,
                    rows.sumOf { abs(it.firstExpected - it.onset!!) } / rows.size,
                    rows.sumOf { abs(it.latestExpected - it.onset!!) } / rows.size,
                )
            }
}

private fun shortDuration(ms: Long): String {
    val minutes = ms / 60_000
    return if (minutes >= 60) "${minutes / 60} ч ${minutes % 60} мин" else "$minutes мин"
}

@Composable
internal fun ForecastHistory(sessions: List<BabyEvent>, zone: ZoneId) {
    val context = LocalContext.current
    val prefs =
        remember(context) { context.getSharedPreferences(HISTORY_PREFS, Context.MODE_PRIVATE) }
    var expanded by remember { mutableStateOf(false) }
    var raw by remember { mutableStateOf(prefs.getString(HISTORY_KEY, "").orEmpty()) }
    DisposableEffect(prefs) {
        val listener =
            android.content.SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
                if (key == HISTORY_KEY) raw = p.getString(HISTORY_KEY, "").orEmpty()
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val now = System.currentTimeMillis()
    val (linked, accuracy) =
        remember(raw, sessions, now) { forecastAccuracy(parseForecastRecords(raw), sessions, now) }
    if (accuracy == null) return
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("Точность прогноза", style = MaterialTheme.typography.titleSmall)
            Text(
                "Наблюдений: ${accuracy.count} · средняя ошибка ${shortDuration(accuracy.latestErrorMs)}",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (accuracy.count < 5)
                Text(
                    "Пока мало наблюдений для надёжной оценки.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            if (expanded) {
                HorizontalDivider()
                Text(
                    "Первая оценка · ${shortDuration(accuracy.firstErrorMs)}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "Последняя оценка · ${shortDuration(accuracy.latestErrorMs)}",
                    style = MaterialTheme.typography.bodySmall,
                )
                linked
                    .filter { it.onset != null }
                    .takeLast(8)
                    .reversed()
                    .forEach { record ->
                        Text(
                            "${Instant.ofEpochMilli(record.wake).atZone(zone).format(DateTimeFormatter.ofPattern("dd.MM"))} · ошибка ${shortDuration(abs(record.latestExpected - record.onset!!))}",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
            }
        }
    }
}

@Composable
internal fun SleepMonth(sessions: List<BabyEvent>, now: Long, zone: ZoneId) {
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val first = today.withDayOfMonth(1)
    val days = (0 until first.lengthOfMonth()).map { first.plusDays(it.toLong()) }
    val totals =
        remember(sessions, today, zone, now) {
            days.associateWith { sleepDayStatistics(sessions, it, now, zone).totalMs }
        }
    var selected by remember(today) { mutableStateOf(today) }
    val peak = totals.values.maxOrNull()?.coerceAtLeast(1) ?: 1
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            today
                .format(DateTimeFormatter.ofPattern("LLLL yyyy", java.util.Locale("ru")))
                .replaceFirstChar { it.uppercase() },
            style = MaterialTheme.typography.titleSmall,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс").forEach {
                Text(it, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
            }
        }
        Text(
            "${selected.format(dateFormat)} · ${totals[selected]?.takeIf{it>0}?.let{duration(it)}?:"нет записей"}",
            style = MaterialTheme.typography.bodyMedium,
        )
        val cells = List(first.dayOfWeek.value - 1) { null } + days
        cells.chunked(7).forEach { week ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                (week + List(7 - week.size) { null }).forEach { date ->
                    val ms = date?.let { totals[it] } ?: 0L
                    val alpha =
                        if (ms == 0L) .08f
                        else (.18f + .82f * ms.toFloat() / peak).coerceIn(.18f, 1f)
                    Box(
                        Modifier.weight(1f)
                            .aspectRatio(1f)
                            .clickable(enabled = date != null && date <= today) {
                                date?.let { selected = it }
                            }
                            .clip(RoundedCornerShape(4.dp))
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = alpha)),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (date != null)
                            Text(
                                date.dayOfMonth.toString(),
                                style = MaterialTheme.typography.labelSmall,
                                color =
                                    if (alpha > .62f) MaterialTheme.colorScheme.onPrimary
                                    else MaterialTheme.colorScheme.onSurface,
                            )
                    }
                }
            }
        }
    }
}
