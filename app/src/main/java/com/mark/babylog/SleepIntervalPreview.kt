package com.mark.babylog

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mark.babylog.data.BabyEvent
import com.mark.babylog.sleep.resolveSleepLocalTime
import java.time.*
import java.time.temporal.ChronoUnit

@Composable
internal fun SleepIntervalPreview(
    start: Long,
    end: Long?,
    now: Long,
    zone: ZoneId,
    others: List<BabyEvent>,
    original: BabyEvent?,
) {
    val until = end ?: now
    val left = minOf(start, until)
    val right = maxOf(start, until)
    val axisStart =
        Instant.ofEpochMilli(left)
            .atZone(zone)
            .truncatedTo(ChronoUnit.HOURS)
            .minusHours(1)
            .toInstant()
            .toEpochMilli()
    val axisEnd =
        Instant.ofEpochMilli(right)
            .atZone(zone)
            .truncatedTo(ChronoUnit.HOURS)
            .plusHours(2)
            .toInstant()
            .toEpochMilli()
    val invalid =
        until <= start ||
            until > now ||
            others.any { it.startedAt < until && (it.endedAt ?: Long.MAX_VALUE) > start }
    val colors = MaterialTheme.colorScheme
    val label = clock(start, zone) + " — " + (end?.let { clock(it, zone) } ?: "сейчас")
    Column(
        Modifier.fillMaxWidth().testTag("interval-preview").semantics { contentDescription = label }
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
            Text(
                if (until <= start) "Проверьте время" else duration(until - start),
                style = MaterialTheme.typography.labelLarge,
                color = if (invalid) colors.error else colors.primary,
            )
        }
        Canvas(Modifier.fillMaxWidth().padding(vertical = 4.dp).height(32.dp)) {
            fun x(time: Long) =
                ((time - axisStart).toDouble() / (axisEnd - axisStart))
                    .coerceIn(0.0, 1.0)
                    .toFloat() * size.width
            drawRect(colors.surfaceVariant)
            val step = if (axisEnd - axisStart <= 12 * 3_600_000L) 3_600_000L else 6 * 3_600_000L
            for (t in axisStart until axisEnd step step) drawLine(
                colors.outlineVariant,
                Offset(x(t), 0f),
                Offset(x(t), size.height),
            )
            fun bar(
                a: Long,
                b: Long,
                color: androidx.compose.ui.graphics.Color,
                top: Float,
                height: Float,
            ) {
                if (b > axisStart && a < axisEnd)
                    drawRect(
                        color,
                        Offset(x(a), top * size.height),
                        Size((x(b) - x(a)).coerceAtLeast(2f), size.height * height),
                    )
            }
            others.forEach {
                bar(
                    it.startedAt,
                    it.endedAt ?: now,
                    colors.onSurfaceVariant.copy(alpha = .45f),
                    .12f,
                    .65f,
                )
            }
            original
                ?.takeIf { it.sleepRecordVersion == 1 }
                ?.let { bar(it.startedAt, it.endedAt ?: now, colors.onSurfaceVariant, .88f, .12f) }
            bar(left, right, if (invalid) colors.error else colors.primary, .12f, .65f)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            listOf(axisStart, axisStart + (axisEnd - axisStart) / 2, axisEnd).forEach {
                Text(
                    clock(it, zone),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun IntervalTimePicker(
    time: Long,
    zone: ZoneId,
    label: String,
    preview: @Composable (Long) -> Unit,
    dismiss: () -> Unit,
    apply: (Long) -> Unit,
) {
    val selected = Instant.ofEpochMilli(time).atZone(zone)
    val picker = rememberTimePickerState(selected.hour, selected.minute, true)
    val candidate =
        resolveSleepLocalTime(
            selected.toLocalDate().atTime(picker.hour, picker.minute),
            zone,
            selected.offset,
        )
    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            Modifier.widthIn(max = 400.dp).fillMaxWidth().padding(8.dp),
            shape = MaterialTheme.shapes.extraLarge,
        ) {
            Column(Modifier.padding(12.dp)) {
                Text(label, style = MaterialTheme.typography.titleMedium)
                preview(candidate)
                Column(
                    Modifier.weight(1f, fill = false)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(top = 8.dp),
                    horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                ) {
                    TimePicker(picker, layoutType = TimePickerLayoutType.Vertical)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = dismiss) { Text("Отмена") }
                    TextButton(onClick = { apply(candidate) }) { Text("Применить") }
                }
            }
        }
    }
}
