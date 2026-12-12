package com.mark.babylog

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mark.babylog.data.BabyEvent
import com.mark.babylog.sleep.draftAxes
import com.mark.babylog.sleep.resolveSleepLocalTime
import java.time.*

internal data class IntervalDraft(val start: Long, val end: Long, val invalid: Boolean)

@Composable
internal fun SleepIntervalPreview(
    start: Long,
    end: Long?,
    now: Long,
    zone: ZoneId,
    others: List<BabyEvent>,
) {
    val until = end ?: now
    val axes = draftAxes(start, until, now, zone)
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
        SleepChart(
            others,
            emptyList(),
            now,
            zone,
            axes.size,
            {},
            compactAxes = axes,
            draft = IntervalDraft(start, until, invalid),
        )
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
