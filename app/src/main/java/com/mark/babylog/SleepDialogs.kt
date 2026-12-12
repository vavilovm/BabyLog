package com.mark.babylog

import android.app.DatePickerDialog
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mark.babylog.data.*
import com.mark.babylog.sleep.*
import java.time.*

@Composable
internal fun ProfileDialog(
    profile: BabyProfile?,
    onDismiss: () -> Unit,
    onSave: (String, String?, String) -> Unit,
) {
    val context = LocalContext.current
    var name by rememberSaveable { mutableStateOf(context.journal.getString("name", "").orEmpty()) }
    var wake by rememberSaveable {
        mutableStateOf(context.journal.getString("wake", "Проснулась").orEmpty())
    }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var birthday by remember(profile) { mutableStateOf(profile?.birthday?.let(LocalDate::parse)) }
    var due by remember(profile) { mutableStateOf(profile?.dueDate?.let(LocalDate::parse)) }
    var rhythmZone by
        remember(profile) { mutableStateOf(profile?.rhythmZoneId ?: ZoneId.systemDefault().id) }
    val validZone = remember(rhythmZone) { runCatching { ZoneId.of(rhythmZone) }.isSuccess }
    fun pick(value: LocalDate?, maximum: LocalDate?, set: (LocalDate) -> Unit) {
        val initial = value ?: LocalDate.now()
        DatePickerDialog(
                context,
                { _, year, month, day -> set(LocalDate.of(year, month + 1, day)) },
                initial.year,
                initial.monthValue - 1,
                initial.dayOfMonth,
            )
            .apply {
                maximum?.let {
                    datePicker.maxDate =
                        it.atTime(23, 59).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                }
            }
            .show()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Профиль ребёнка") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    name,
                    { name = it.take(30) },
                    singleLine = true,
                    label = { Text("Имя на этом устройстве") },
                )
                Text(
                    "Возраст помогает учитывать, как меняется сон. Дата будет общей для вашей семьи."
                )
                OutlinedButton(onClick = { pick(birthday, LocalDate.now()) { birthday = it } }) {
                    Text(birthday?.format(dateFormat) ?: "Выбрать дату рождения")
                }
                TextButton(onClick = { advanced = !advanced }) {
                    Text(if (advanced) "Скрыть дополнительные настройки" else "Дополнительно")
                }
                if (advanced) {
                    Text("Кнопка пробуждения на главном экране")
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        listOf("Проснулась", "Проснулся", "Конец сна").forEach { label ->
                            FilterChip(
                                selected = wake == label,
                                onClick = { wake = label },
                                label = { Text(label) },
                            )
                        }
                    }
                    Text(
                        "Если ребёнок родился раньше срока, можно указать предполагаемую дату родов.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = { pick(due, null) { due = it } }) {
                        Text(due?.format(dateFormat) ?: "Предполагаемая дата родов (необязательно)")
                    }
                    OutlinedTextField(
                        value = rhythmZone,
                        onValueChange = { rhythmZone = it.trim() },
                        label = { Text("Домашний часовой пояс") },
                        placeholder = { Text("Europe/Amsterdam") },
                        isError = !validZone,
                        singleLine = true,
                    )
                    Text(
                        "В поездке оставьте домашний пояс: ритм сна меняется постепенно. Время на графике — местное.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    if (due != null)
                        TextButton(onClick = { due = null }) { Text("Убрать дату родов") }
                }
                if (birthday != null && due != null && due!! < birthday!!)
                    Text(
                        "Дата родов должна быть не раньше рождения",
                        color = MaterialTheme.colorScheme.error,
                    )
            }
        },
        confirmButton = {
            Button(
                enabled = birthday != null && (due == null || due!! >= birthday!!) && validZone,
                onClick = {
                    context.journal
                        .edit()
                        .putString("name", name.trim())
                        .putString("wake", wake)
                        .apply()
                    onSave(birthday.toString(), due?.toString(), rhythmZone)
                },
            ) {
                Text("Сохранить")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(if (profile != null) "Отмена" else "Позже") }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SleepEntryDialog(
    event: BabyEvent?,
    zone: ZoneId,
    onDismiss: () -> Unit,
    onSave: (Long, Long?) -> Unit,
    onDelete: () -> Unit,
    endFirst: Boolean = false,
    saving: Boolean = false,
    events: List<BabyEvent> = emptyList(),
    onNote: (String) -> Unit = {},
) {
    val context = LocalContext.current
    val tick by rememberSleepClock()
    val now = maxOf(tick, System.currentTimeMillis())
    var start by rememberSaveable { mutableLongStateOf(event?.startedAt ?: now - 3_600_000) }
    var end by rememberSaveable {
        mutableStateOf(if (event == null || event.sleepRecordVersion == 0) now else event.endedAt)
    }
    var adjustEnd by rememberSaveable { mutableStateOf(endFirst && end != null) }
    var pickingEnd by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var note by rememberSaveable {
        mutableStateOf(context.journal.getString("note-" + event?.remoteId, "").orEmpty())
    }
    val others =
        remember(events, event) {
            events.filter { it.remoteId != event?.remoteId && it.sleepRecordVersion == 1 }
        }
    val overlap =
        others.firstOrNull {
            it.startedAt < (end ?: Long.MAX_VALUE) && (it.endedAt ?: Long.MAX_VALUE) > start
        }
    fun nearbyTime(time: Long): String {
        val date = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
        return if (date == Instant.ofEpochMilli(start).atZone(zone).toLocalDate()) clock(time, zone)
        else
            date.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM")) +
                " " +
                clock(time, zone)
    }
    val valid = start <= now && (end == null || end!! > start && end!! <= now)
    @Composable
    fun Content() {
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 10.dp)
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                if (event == null) "Добавить сон" else "Изменить сон",
                style = MaterialTheme.typography.headlineSmall,
            )
            SleepIntervalPreview(start, end, now, zone, others)
            if (!endFirst)
                SleepEntryTimeField(
                    "Начало",
                    start,
                    zone,
                    !adjustEnd,
                    { adjustEnd = false },
                    { pickingEnd = false },
                ) {
                    start = it
                    adjustEnd = false
                }
            if (end != null)
                SleepEntryTimeField(
                    "Конец",
                    end!!,
                    zone,
                    adjustEnd,
                    { adjustEnd = true },
                    { pickingEnd = true },
                ) {
                    end = it
                    adjustEnd = true
                }
            else
                TextButton(
                    onClick = {
                        end = System.currentTimeMillis()
                        adjustEnd = true
                    }
                ) {
                    Text("Указать пробуждение")
                }
            if (endFirst)
                SleepEntryTimeField(
                    "Начало",
                    start,
                    zone,
                    !adjustEnd,
                    { adjustEnd = false },
                    { pickingEnd = false },
                ) {
                    start = it
                    adjustEnd = false
                }
            MinuteShortcuts { delta ->
                if (adjustEnd && end != null) end = moveMinutes(end!!, delta).coerceAtLeast(0)
                else start = moveMinutes(start, delta).coerceAtLeast(0)
            }
            when {
                !valid ->
                    Text("Проверьте начало и конец сна", color = MaterialTheme.colorScheme.error)
                overlap != null ->
                    Text(
                        "Пересечение со сном ${nearbyTime(overlap.startedAt)} — ${overlap.endedAt?.let{nearbyTime(it)}?:"сейчас"}",
                        color = MaterialTheme.colorScheme.error,
                    )
            }
            val prev = others.lastOrNull { (it.endedAt ?: Long.MAX_VALUE) <= start }?.endedAt
            val next = others.firstOrNull { it.startedAt >= (end ?: Long.MAX_VALUE) }?.startedAt
            val nearby =
                listOfNotNull(
                    prev?.let { "До · ${nearbyTime(it)}" },
                    next?.let { "После · ${nearbyTime(it)}" },
                )
            if (nearby.isNotEmpty())
                Text(nearby.joinToString("     "), style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                note,
                { note = it.take(300) },
                label = { Text("Заметка на этом устройстве") },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 3,
            )
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                listOf("В коляске", "На руках", "Дома", "В машине", "В гостях").forEach { tag ->
                    AssistChip(
                        onClick = {
                            if (tag !in note)
                                note =
                                    listOf(note, tag)
                                        .filter { it.isNotBlank() }
                                        .joinToString(" · ")
                                        .take(300)
                        },
                        label = { Text(tag) },
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (event != null)
                    TextButton(onClick = { confirm = true }, enabled = !saving) {
                        Text("Удалить", color = MaterialTheme.colorScheme.error)
                    }
                TextButton(onClick = onDismiss, enabled = !saving) { Text("Отмена") }
                Button(
                    onClick = {
                        onNote(note)
                        onSave(start, end)
                    },
                    enabled =
                        valid &&
                            !saving &&
                            (overlap == null || event?.syncState == SyncState.CONFLICT),
                ) {
                    Text("Сохранить")
                }
            }
        }
    }
    if (androidx.compose.ui.platform.LocalInspectionMode.current) Surface { Content() }
    else
        ModalBottomSheet(
            onDismissRequest = { if (!saving) onDismiss() },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Content()
        }
    pickingEnd?.let { pickingWake ->
        IntervalTimePicker(
            if (pickingWake) end!! else start,
            zone,
            if (pickingWake) "Конец сна" else "Начало сна",
            preview = { candidate ->
                SleepIntervalPreview(
                    if (pickingWake) start else candidate,
                    if (pickingWake) candidate else end,
                    now,
                    zone,
                    others,
                )
            },
            dismiss = { pickingEnd = null },
            apply = { candidate ->
                if (pickingWake) end = candidate else start = candidate
                adjustEnd = pickingWake
                pickingEnd = null
            },
        )
    }
    if (confirm)
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Удалить сон?") },
            text = {
                Text("Все объединённые отметки этого сна будут удалены и из общего журнала.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirm = false
                        onDelete()
                    }
                ) {
                    Text("Удалить")
                }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } },
        )
}

@Composable
private fun SleepEntryTimeField(
    label: String,
    time: Long,
    zone: ZoneId,
    focused: Boolean,
    focus: () -> Unit,
    pickTime: () -> Unit,
    onChange: (Long) -> Unit,
) {
    val context = LocalContext.current
    val selected = Instant.ofEpochMilli(time).atZone(zone)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FilterChip(selected = focused, onClick = focus, label = { Text(label) })
            OutlinedButton(
                onClick = pickTime,
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(3.dp),
            ) {
                Text(clock(time, zone), fontWeight = FontWeight.Bold)
            }
            OutlinedButton(
                contentPadding = PaddingValues(6.dp),
                onClick = {
                    DatePickerDialog(
                            context,
                            { _, year, month, day ->
                                onChange(
                                    resolveSleepLocalTime(
                                        LocalDate.of(year, month + 1, day)
                                            .atTime(selected.toLocalTime()),
                                        zone,
                                        selected.offset,
                                    )
                                )
                            },
                            selected.year,
                            selected.monthValue - 1,
                            selected.dayOfMonth,
                        )
                        .apply { datePicker.maxDate = System.currentTimeMillis() }
                        .show()
                },
            ) {
                Text(selected.format(dateFormat))
            }
        }
        val offsets = zone.rules.getValidOffsets(selected.toLocalDateTime())
        if (offsets.size > 1) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                offsets.forEach { offset ->
                    FilterChip(
                        selected = offset == selected.offset,
                        onClick = {
                            onChange(
                                resolveSleepLocalTime(selected.toLocalDateTime(), zone, offset)
                            )
                        },
                        label = { Text("UTC$offset") },
                    )
                }
            }
        }
    }
}
