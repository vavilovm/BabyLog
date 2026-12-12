package com.mark.babylog

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import com.mark.babylog.data.BabyEvent
import com.mark.babylog.data.BabyProfile
import java.io.File
import java.time.*
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val csvTime = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX")

internal fun shareWindow(events: List<BabyEvent>, days: Int?, now: Instant): List<BabyEvent> {
    val start =
        days?.let { now.minus(it.toLong(), java.time.temporal.ChronoUnit.DAYS).toEpochMilli() }
            ?: Long.MIN_VALUE
    return events.filter {
        it.startedAt <= now.toEpochMilli() && (it.endedAt ?: it.startedAt) >= start
    }
}

internal fun sleepAiText(
    events: List<BabyEvent>,
    profile: BabyProfile?,
    zone: ZoneId,
    days: Int?,
    question: String,
    now: Instant = Instant.now(),
): String {
    val relevant = shareWindow(events, days, now)
    val selected =
        com.mark.babylog.sleep.SleepPredictor.validSessions(relevant, now.toEpochMilli()).filter {
            it.endedAt != null
        }
    val age =
        profile?.birthday?.let {
            runCatching {
                    Period.between(LocalDate.parse(it), now.atZone(zone).toLocalDate()).let { p ->
                        if (p.years > 0) "${p.years} г. ${p.months} мес." else "${p.months} мес."
                    }
                }
                .getOrNull()
        }
    val omitted = relevant.size - selected.size
    return buildString {
            append(if (days == null) "Сон за всё время" else "Сон за последние $days дн.")
            if (age != null) append(" · возраст: $age")
            append("\nВремя местное (${zone.id}).\n\n")
            val format =
                DateTimeFormatter.ofPattern(if (days == null) "dd.MM.yyyy HH:mm" else "dd.MM HH:mm")
            selected
                .sortedBy { it.startedAt }
                .forEach { event ->
                    val from = Instant.ofEpochMilli(event.startedAt).atZone(zone).format(format)
                    val to = Instant.ofEpochMilli(event.endedAt!!).atZone(zone).format(format)
                    append("$from–$to · ${durationLabel(event.endedAt - event.startedAt)}\n")
                }
            if (omitted > 0) append("\nПропущено незавершённых или некорректных записей: $omitted.")
            if (question.isNotBlank()) append("\n\nВопрос: ${question.trim()}")
        }
        .trim()
}

internal fun sleepCsv(events: List<BabyEvent>, zone: ZoneId): String = buildString {
    append("Начало;Окончание;Длительность (мин)\n")
    events
        .sortedBy { it.startedAt }
        .forEach { e ->
            val start = Instant.ofEpochMilli(e.startedAt).atZone(zone).format(csvTime)
            val end =
                e.endedAt?.let { Instant.ofEpochMilli(it).atZone(zone).format(csvTime) }.orEmpty()
            val minutes =
                e.endedAt
                    ?.takeIf { e.sleepRecordVersion == 1 && it > e.startedAt }
                    ?.let { ((it - e.startedAt) / 60000).toString() }
                    .orEmpty()
            append("$start;$end;$minutes\n")
        }
}

private fun durationLabel(ms: Long): String = "${ms / 3_600_000} ч ${ms % 3_600_000 / 60_000} мин"

@Composable
internal fun ShareSleepDialog(
    events: List<BabyEvent>,
    profile: BabyProfile?,
    zone: ZoneId,
    onDismiss: () -> Unit,
    onRawExport: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var days by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<Int?>(null) }
    var question by remember { mutableStateOf("") }
    var rawConfirm by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val now = remember { Instant.now() }
    val report =
        remember(events, profile, zone, days) { sleepAiText(events, profile, zone, days, "", now) }
    val preview = if (question.isBlank()) report else "$report\n\nВопрос: ${question.trim()}"
    val asFile = preview.length > 75_000
    val windowEvents = remember(events, days) { shareWindow(events, days, now) }
    var sharing by remember { mutableStateOf(false) }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri
            ->
            if (uri != null)
                scope.launch {
                    runCatching {
                            withContext(Dispatchers.IO) {
                                context.contentResolver
                                    .openOutputStream(uri)
                                    ?.bufferedWriter(Charsets.UTF_8)
                                    ?.use { it.write(sleepCsv(windowEvents, zone)) }
                                    ?: error("Не удалось записать CSV")
                            }
                        }
                        .onFailure { error = it.localizedMessage ?: "Ошибка экспорта" }
                }
        }
    Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            Modifier.fillMaxWidth()
                .padding(horizontal = 16.dp)
                .widthIn(max = 680.dp)
                .heightIn(max = 900.dp),
            shape = MaterialTheme.shapes.extraLarge,
        ) {
            Column(Modifier.fillMaxWidth().padding(16.dp)) {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Text(
                        "История сна",
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    TextButton(onClick = onDismiss) { Text("Закрыть") }
                }
                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        "Выберите ChatGPT или другое приложение после просмотра. В сводке нет имён, даты рождения и заметок. Ваш вопрос передаётся как есть."
                    )
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(null, 7, 14, 30).forEach { n ->
                            FilterChip(
                                selected = days == n,
                                onClick = { days = n },
                                label = { Text(if (n == null) "Всё время" else "$n дней") },
                            )
                        }
                    }
                    OutlinedTextField(
                        question,
                        { question = it.take(1000) },
                        label = { Text("Вопрос (необязательно)") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                launcher.launch(
                                    if (days == null) "sleep-all.csv" else "sleep-$days-days.csv"
                                )
                            }
                        ) {
                            Text("Сон CSV")
                        }
                        OutlinedButton(onClick = { rawConfirm = true }) { Text("Полный CSV…") }
                    }
                    Text("Предпросмотр", style = MaterialTheme.typography.titleMedium)
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Column(Modifier.fillMaxWidth().padding(12.dp)) {
                            preview.lineSequence().chunked(80).forEach { lines ->
                                Text(
                                    lines.joinToString("\n"),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
                HorizontalDivider(Modifier.padding(vertical = 12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!asFile)
                        OutlinedButton(
                            onClick = {
                                val clip =
                                    android.content.ClipData.newPlainText("Данные о сне", preview)
                                (context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                                        as android.content.ClipboardManager)
                                    .setPrimaryClip(clip)
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Копировать")
                        }
                    Button(
                        enabled = !sharing,
                        onClick = {
                            sharing = true
                            scope.launch {
                                try {
                                    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                                    if (asFile) {
                                        val file =
                                            withContext(Dispatchers.IO) {
                                                val dir =
                                                    File(context.cacheDir, "sleep-share").apply {
                                                        mkdirs()
                                                    }
                                                dir.listFiles()
                                                    ?.filter {
                                                        it.lastModified() <
                                                            System.currentTimeMillis() - 86_400_000
                                                    }
                                                    ?.forEach { it.delete() }
                                                File.createTempFile("sleep-", ".txt", dir).apply {
                                                    writeText(preview)
                                                }
                                            }
                                        val uri =
                                            FileProvider.getUriForFile(
                                                context,
                                                "${context.packageName}.files",
                                                file,
                                            )
                                        send
                                            .putExtra(Intent.EXTRA_STREAM, uri)
                                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    } else send.putExtra(Intent.EXTRA_TEXT, preview)
                                    context.startActivity(Intent.createChooser(send, "Поделиться"))
                                    onDismiss()
                                } catch (e: Exception) {
                                    error = e.localizedMessage ?: "Не удалось поделиться"
                                } finally {
                                    sharing = false
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (asFile) "Поделиться файлом .txt" else "Поделиться")
                    }
                }
            }
        }
    }
    if (rawConfirm)
        AlertDialog(
            onDismissRequest = { rawConfirm = false },
            title = { Text("Экспорт полного журнала?") },
            text = {
                Text(
                    "Включает всю исходную историю сна и кормлений, в том числе повторные отметки."
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        rawConfirm = false
                        onRawExport()
                    }
                ) {
                    Text("Продолжить")
                }
            },
            dismissButton = { TextButton(onClick = { rawConfirm = false }) { Text("Отмена") } },
        )
}
