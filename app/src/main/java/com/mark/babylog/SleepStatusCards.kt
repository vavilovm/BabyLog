package com.mark.babylog

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mark.babylog.data.*
import com.mark.babylog.sleep.*
import java.time.*
import kotlinx.coroutines.delay

internal fun daytimeSleepTotal(
    sessions: List<BabyEvent>,
    day: LocalDate,
    now: Long,
    zone: ZoneId,
): Long {
    val dayEnd = minOf(now, day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
    return sessions.sumOf { session ->
        val start = Instant.ofEpochMilli(session.startedAt).atZone(zone)
        if (start.toLocalDate() == day && start.hour in 6..17) {
            (minOf(session.endedAt ?: now, dayEnd) - session.startedAt).coerceAtLeast(0)
        } else 0L
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SleepStatusCard(
    active: BabyEvent?,
    lastWake: Long?,
    now: Long,
    zone: ZoneId,
    onStart: () -> Unit,
    onWake: () -> Unit,
    onEdit: (BabyEvent) -> Unit,
    liveDuration: Boolean = false,
    onEarlier: (() -> Unit)? = null,
    enabled: Boolean = true,
    wakeLabel: String = "Проснулась",
) {
    val colors = MaterialTheme.colorScheme
    val sleeping = active != null
    val since = active?.startedAt ?: lastWake
    val ink = if (sleeping) colors.onPrimaryContainer else colors.onSecondaryContainer
    val accent = if (sleeping) colors.primary else colors.secondary
    Surface(
        color = if (sleeping) colors.primaryContainer else colors.secondaryContainer,
        contentColor = ink,
        shape = RoundedCornerShape(22.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Icon(
                    if (sleeping) Icons.Outlined.Bedtime else Icons.Outlined.LightMode,
                    null,
                    Modifier.size(20.dp),
                )
                Text(
                    (if (sleeping) "Спит" else "Бодрствует") +
                        (since?.let { " с ${clock(it,zone)}" } ?: ""),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                if (active != null)
                    IconButton(onClick = { onEdit(active) }) {
                        Icon(Icons.Outlined.Edit, "Изменить текущий сон", Modifier.size(20.dp))
                    }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box(Modifier.weight(1f)) {
                    if (liveDuration) SleepElapsedText(since, rememberElapsedClock(now, since))
                    else SleepElapsedText(since, rememberUpdatedState(now))
                }
                val density = androidx.compose.ui.platform.LocalDensity.current
                if (
                    density.fontScale <= 1.15f &&
                        androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 360
                )
                    SleepHorizon(
                        sleeping,
                        accent,
                        if (sleeping) colors.primaryContainer else colors.secondaryContainer,
                    )
            }
            Spacer(Modifier.height(10.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    colors =
                        ButtonDefaults.buttonColors(
                            containerColor = accent,
                            contentColor = if (sleeping) colors.onPrimary else colors.onSecondary,
                        ),
                    enabled = enabled,
                    onClick = { if (active == null) onStart() else onWake() },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    contentPadding = PaddingValues(10.dp),
                ) {
                    Text(
                        if (sleeping) wakeLabel else "Начать сон",
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                if (onEarlier != null)
                    TextButton(onClick = onEarlier, enabled = enabled) {
                        Text("Раньше…", color = ink)
                    }
            }
        }
    }
}

@Composable
private fun SleepHorizon(sleeping: Boolean, ink: Color, sky: Color) {
    Canvas(Modifier.width(90.dp).height(40.dp)) {
        val w = size.width
        val h = size.height
        val orb = Offset(.59f * w, .39f * h)
        drawCircle(if (sleeping) ink else Color(0xFFF39B47), .23f * h, orb)
        if (sleeping) {
            drawCircle(sky, .205f * h, orb + Offset(.085f * h, -.08f * h))
            for ((x, y) in listOf(.25f to .42f, .38f to .18f, .83f to .34f)) {
                val point = Offset(x * w, y * h)
                drawLine(
                    ink,
                    point - Offset(0f, .055f * h),
                    point + Offset(0f, .055f * h),
                    1.dp.toPx(),
                )
                drawLine(
                    ink,
                    point - Offset(.045f * h, 0f),
                    point + Offset(.045f * h, 0f),
                    1.dp.toPx(),
                )
            }
        }
        val distant =
            Path().apply {
                moveTo(0f, .89f * h)
                cubicTo(w * .37f, h * .34f, w * .31f, h * .43f, w * .74f, h * .77f)
                lineTo(w, .9f * h)
                close()
            }
        drawPath(distant, ink.copy(alpha = .30f))
        val near =
            Path().apply {
                moveTo(w * .15f, .90f * h)
                cubicTo(w * .52f, h * .86f, w * .72f, h * .22f, w, h * .90f)
                close()
            }
        drawPath(near, ink.copy(alpha = .60f))
    }
}

@Composable
private fun rememberElapsedClock(initial: Long, since: Long?): State<Long> {
    val clock = remember(since) { mutableLongStateOf(initial) }
    LaunchedEffect(since) {
        if (since == null) return@LaunchedEffect
        while (true) {
            val now = System.currentTimeMillis()
            clock.longValue = now
            val elapsed = (now - since).coerceAtLeast(0)
            val unit = if (elapsed < 60_000L) 1_000L else 60_000L
            delay(unit - elapsed % unit)
        }
    }
    return clock
}

/** Read the second clock only here; publish a new text value once per elapsed minute. */
@Composable
internal fun SleepElapsedText(since: Long?, clock: State<Long>) {
    val text by
        remember(since, clock) {
            derivedStateOf { since?.let { sleepStatusDuration(clock.value - it) } ?: "Первый сон" }
        }
    Text(
        text,
        style =
            if (since == null) MaterialTheme.typography.titleLarge
            else MaterialTheme.typography.headlineLarge.copy(fontFeatureSettings = "tnum"),
        fontWeight = FontWeight.SemiBold,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NextSleepCard(
    estimate: SleepEstimate?,
    sleeping: Boolean,
    now: Long,
    zone: ZoneId,
    current: CurrentSleepEstimate? = null,
) {
    val expected = if (sleeping) current?.expectedWake else estimate?.expected
    val earliest = if (sleeping) current?.earliestWake else estimate?.earliest
    val latest = if (sleeping) current?.latestWake else estimate?.latest
    val adjusted = if (sleeping) current?.adjustedForElapsed else estimate?.adjustedForElapsed
    var details by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (sleeping) "Пробуждение" else "Следующий сон",
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    when {
                        expected == null || earliest == null || latest == null -> "Пока мало данных"
                        now > latest -> "Окно прогноза прошло"
                        else -> "${wakeClock(earliest,now,zone)} – ${wakeClock(latest,now,zone)}"
                    },
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (expected != null) TextButton(onClick = { details = true }) { Text("Почему?") }
        }
        Text(
            when {
                expected == null || latest == null ->
                    "Отмечайте начало и конец сна, чтобы появился прогноз."
                now > latest ->
                    if (sleeping) "Сон продолжается" else "Проверьте время последнего пробуждения"
                expected <= now -> "В ближайшее время"
                else -> "Около ${wakeClock(expected,now,zone)} · через ${duration(expected-now)}"
            } +
                when {
                    adjusted == true -> " · уточнено"
                    !sleeping && estimate?.preliminary == true -> " · предварительно"
                    else -> ""
                },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    if (details)
        AlertDialog(
            onDismissRequest = { details = false },
            title = { Text("Как получен прогноз") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(predictionExplanation(estimate, current, sleeping))
                    if (!sleeping && estimate != null) {
                        estimate.medianErrorMinutes?.let {
                            Text("Типичная ошибка на прошлых записях · ${it.toInt()} мин")
                        }
                        estimate.coverage?.let {
                            Text("В интервал попало ${(it*100).toInt()}% прошлых наблюдений")
                        }
                    }
                    Text("Это ориентир по вашим записям. Режим может меняться.")
                }
            },
            confirmButton = { TextButton(onClick = { details = false }) { Text("Понятно") } },
        )
}

@Composable
internal fun PredictionRange(
    earliest: Long,
    expected: Long,
    latest: Long,
    now: Long,
    zone: ZoneId,
) {
    val position =
        ((expected - earliest).toFloat() / (latest - earliest).coerceAtLeast(1)).coerceIn(0f, 1f)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(16.dp)) {
            Box(
                Modifier.fillMaxWidth()
                    .height(8.dp)
                    .align(Alignment.Center)
                    .clip(RoundedCornerShape(4.dp))
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f))
            )
            Box(
                Modifier.width(2.dp).fillMaxHeight().background(MaterialTheme.colorScheme.secondary)
            )
            Box(
                Modifier.align(Alignment.CenterEnd)
                    .width(2.dp)
                    .fillMaxHeight()
                    .background(MaterialTheme.colorScheme.secondary)
            )
            Box(
                Modifier.offset(x = (maxWidth - 4.dp) * position)
                    .width(4.dp)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.primary)
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(
                wakeClock(earliest, now, zone),
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
            )
            Text(
                wakeClock(latest, now, zone),
                Modifier.weight(1f),
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}

internal fun sleepStatusDuration(ms: Long): String {
    val elapsed = ms.coerceAtLeast(0)
    return if (elapsed < 60_000) "${elapsed / 1_000} с" else duration(elapsed)
}

internal fun predictionExplanation(
    estimate: SleepEstimate?,
    current: CurrentSleepEstimate?,
    sleeping: Boolean,
): String =
    if (sleeping && current?.adjustedForElapsed == true)
        "Учтены похожие сны, которые длились дольше первого прогноза (${current.samples})."
    else if (sleeping)
        "По ${current?.samples ?: 0} похожим ${if (current?.night == true) "ночным" else "дневным"} снам: время начала и длительность. Это ориентир."
    else
        when (estimate?.model) {
            "Личная адаптивная модель" ->
                "По ${estimate.samples} периодам: время суток, предыдущий сон и сон за сутки."
            "Личный ритм по времени суток" ->
                "По ${estimate.samples} периодам бодрствования с учётом времени суток."
            else -> "По ${estimate?.samples ?: 0} недавним периодам бодрствования."
        } +
            if (estimate?.preliminary == true) " Предварительный прогноз."
            else " Время может отличаться."

@Composable
internal fun FinishedSleepPrompt(
    event: BabyEvent,
    onEdit: () -> Unit,
    onDismiss: () -> Unit,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    var remaining by remember(event.remoteId) { mutableFloatStateOf(1f) }
    val accessibility = androidx.compose.ui.platform.LocalAccessibilityManager.current
    val timeout =
        accessibility?.calculateRecommendedTimeoutMillis(
            15_000L,
            containsIcons = true,
            containsText = true,
            containsControls = true,
        ) ?: 15_000L
    LaunchedEffect(event.remoteId, timeout) {
        val started = withFrameNanos { it }
        while (remaining > 0f) {
            withFrameNanos { frame ->
                remaining =
                    (1.0 - (frame - started) / 1_000_000.0 / timeout).toFloat().coerceIn(0f, 1f)
            }
        }
        onDismiss()
    }
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val countdownColor = if (dark) Color(0xFFFFC166) else Color(0xFF995000)
    val promptColor = if (dark) Color(0xFF382B17) else Color(0xFFFFF0D6)
    val textColor = if (dark) Color(0xFFFFE6BF) else Color(0xFF3F2A0D)
    Surface(
        Modifier.padding(horizontal = 16.dp)
            .fillMaxWidth()
            .testTag("finished-sleep-prompt")
            .pointerInput(event.remoteId) {
                var distance = 0f
                detectHorizontalDragGestures(
                    onDragStart = { distance = 0f },
                    onHorizontalDrag = { change, amount ->
                        distance += amount
                        change.consume()
                    },
                    onDragEnd = { if (kotlin.math.abs(distance) > 48.dp.toPx()) onDismiss() },
                )
            },
        shape = RoundedCornerShape(16.dp),
        color = promptColor,
        contentColor = textColor,
        shadowElevation = 4.dp,
    ) {
        Column(
            Modifier.semantics { progressBarRangeInfo = ProgressBarRangeInfo(remaining, 0f..1f) }
                .drawWithCache {
                    val stroke = 3.dp.toPx()
                    val inset = stroke / 2
                    val outline =
                        Path().apply {
                            addRoundRect(
                                RoundRect(
                                    Rect(inset, inset, size.width - inset, size.height - inset),
                                    CornerRadius(16.dp.toPx() - inset),
                                )
                            )
                        }
                    val measure = PathMeasure().apply { setPath(outline, true) }
                    val segment = Path()
                    val style = Stroke(stroke, cap = StrokeCap.Round)
                    onDrawWithContent {
                        drawContent()
                        drawPath(outline, countdownColor.copy(alpha = 0.2f), style = style)
                        segment.reset()
                        measure.getSegment(
                            measure.length * (1f - remaining),
                            measure.length,
                            segment,
                            true,
                        )
                        drawPath(segment, countdownColor, style = style)
                    }
                }
        ) {
            Text(
                "Проснулась в ${clock(event.endedAt ?: event.startedAt, zone)}",
                Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onEdit,
                    colors = ButtonDefaults.textButtonColors(contentColor = countdownColor),
                ) {
                    Text("Изменить время")
                }
                TextButton(
                    onClick = onDismiss,
                    colors = ButtonDefaults.textButtonColors(contentColor = countdownColor),
                ) {
                    Text("Скрыть")
                }
            }
        }
    }
}
