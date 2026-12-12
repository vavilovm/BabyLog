package com.mark.babylog.sleep

import com.mark.babylog.data.*
import java.time.*
import kotlin.math.*

private const val MINUTE = 60_000L
private const val DAY = 86_400_000L

data class SleepEstimate(
    val earliest: Long,
    val expected: Long,
    val latest: Long,
    val samples: Int,
    val model: String,
    val medianErrorMinutes: Double?,
    val coverage: Double?,
    val preliminary: Boolean,
    val adjustedForElapsed: Boolean = false,
)

data class ForecastSleep(val start: Long, val end: Long, val uncertaintyMinutes: Int)

data class CurrentSleepEstimate(
    val startedAt: Long,
    val earliestWake: Long,
    val expectedWake: Long,
    val latestWake: Long,
    val samples: Int,
    val night: Boolean,
    val adjustedForElapsed: Boolean = false,
)

data class SleepPrediction(
    val next: SleepEstimate?,
    val forecast: List<ForecastSleep>,
    val conflicts: Set<String>,
    val current: CurrentSleepEstimate? = null,
)

/** Pure, deterministic model. Every backtest fits exclusively on preceding observations. */
object SleepPredictor {
    private data class Sample(
        val wake: Long,
        val onset: Long,
        val features: DoubleArray,
        val phase: Int,
    ) {
        val minutes
            get() = (onset - wake).toDouble() / MINUTE
    }

    fun correctedAgeDays(profile: BabyProfile, today: LocalDate): Long {
        val birth = LocalDate.parse(profile.birthday)
        val due = profile.dueDate?.let(LocalDate::parse)
        return java.time.temporal.ChronoUnit.DAYS.between(
                if (due != null && due > birth) due else birth,
                today,
            )
            .coerceAtLeast(0)
    }

    fun validSessions(events: List<BabyEvent>, now: Long): List<BabyEvent> {
        val timed =
            events.filter {
                it.type == EventType.SLEEP && it.sleepRecordVersion == 1 && it.deletedAt == null
            }
        val ordered = timed.sortedBy { it.startedAt }
        // A chronological, disjoint journal needs only one pass to validate.
        // Imported or conflicting intervals still use the pairwise rules below.
        val disjoint =
            ordered.indices.all { i ->
                val event = ordered[i]
                val end = event.endedAt ?: now
                end >= event.startedAt &&
                    (i == 0 || (ordered[i - 1].endedAt ?: now) <= event.startedAt)
            }
        if (disjoint)
            return ordered.filter { event ->
                event.syncState != SyncState.CONFLICT &&
                    event.startedAt <= now &&
                    (event.endedAt == null ||
                        event.endedAt > event.startedAt && event.endedAt <= now)
            }
        return timed
            .filter { e ->
                e.syncState != SyncState.CONFLICT &&
                    e.startedAt <= now &&
                    (e.endedAt == null || (e.endedAt > e.startedAt && e.endedAt <= now)) &&
                    timed.none { other ->
                        other.remoteId != e.remoteId &&
                            other.startedAt < (e.endedAt ?: now) &&
                            (other.endedAt ?: now) > e.startedAt
                    }
            }
            .sortedBy { it.startedAt }
    }

    private fun features(
        wake: Long,
        prior: BabyEvent,
        history: List<BabyEvent>,
        zone: ZoneId,
    ): DoubleArray {
        val time = Instant.ofEpochMilli(wake).atZone(zone)
        val angle = (time.hour + time.minute / 60.0) * PI / 12
        val dayStart = time.toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()
        val naps = history.count { it.startedAt >= dayStart && it.startedAt < wake }
        val total =
            history
                .sumOf { e ->
                    ((e.endedAt ?: e.startedAt).coerceAtMost(wake) -
                            e.startedAt.coerceAtLeast(wake - DAY))
                        .coerceAtLeast(0)
                }
                .toDouble() / DAY
        return doubleArrayOf(
            1.0,
            sin(angle),
            cos(angle),
            ((prior.endedAt ?: wake) - prior.startedAt).toDouble() / DAY,
            naps / 5.0,
            total,
        )
    }

    private fun phase(wake: Long, zone: ZoneId): Int =
        Instant.ofEpochMilli(wake).atZone(zone).hour.let {
            if (it < 6) 2 else if (it >= 16) 1 else 0
        }

    private fun weightedMedian(values: List<Pair<Double, Double>>) = weightedQuantile(values, 0.5)

    private fun weightedQuantile(values: List<Pair<Double, Double>>, fraction: Double): Double {
        val sorted = values.sortedBy { it.first }
        val threshold = sorted.sumOf { it.second } * fraction
        var accumulated = 0.0
        for ((minutes, weight) in sorted) {
            accumulated += weight
            if (accumulated >= threshold) return minutes
        }
        return sorted.last().first
    }

    private data class RemainingWindow(
        val earliest: Long,
        val expected: Long,
        val latest: Long,
        val samples: Int,
    )

    // Once the original estimate passes, being still awake/asleep is new evidence.
    // Reconstruct from the start on each call so reopening the app gives the same
    // answer. Freeze at the last supported checkpoint instead of chasing the clock.
    private fun remainingWindow(
        start: Long,
        now: Long,
        minimumMinutes: Double,
        observations: List<Pair<Double, Double>>,
    ): RemainingWindow? {
        val step = 15L * MINUTE
        val minimumSamples = 5
        val checkpoint = (now - start) / step * step
        if (checkpoint < minimumMinutes * MINUTE || observations.size < minimumSamples) return null
        val supportedDuration = observations.map { it.first }.sortedDescending()[minimumSamples - 1]
        val lastSupported = ((supportedDuration * MINUTE).roundToLong() - 1) / step * step
        val cutoff = minOf(checkpoint, lastSupported)
        if (cutoff < minimumMinutes * MINUTE) return null
        val longer = observations.filter { it.first * MINUTE > cutoff }
        if (longer.size < minimumSamples) return null
        fun time(q: Double) = start + (weightedQuantile(longer, q) * MINUTE).roundToLong()
        val expected = time(0.5)
        return RemainingWindow(
            maxOf(start + cutoff, minOf(time(0.2), expected - 10 * MINUTE)),
            expected,
            maxOf(time(0.8), expected + 10 * MINUTE),
            longer.size,
        )
    }

    private fun weight(sample: Sample, at: Long) =
        exp(-ln(2.0) * (at - sample.onset).coerceAtLeast(0).toDouble() / (7 * DAY))

    private fun predict(train: List<Sample>, x: DoubleArray, at: Long, model: Int): Double {
        val median = weightedMedian(train.map { it.minutes to weight(it, at) })
        if (model == 0) return median
        if (model == 1)
            return weightedMedian(
                train.map {
                    val similarity = exp(12.0 * (it.features[1] * x[1] + it.features[2] * x[2] - 1))
                    it.minutes to weight(it, at) * similarity
                }
            )
        if (train.size < 30) return median
        // Ridge shrinkage around the robust personal baseline; scaled inputs keep regularisation
        // stable.
        val size = x.size
        val a = Array(size) { DoubleArray(size + 1) }
        train.forEach { s ->
            val w = weight(s, at)
            for (i in 0 until size) {
                for (j in 0 until size) a[i][j] += w * s.features[i] * s.features[j]
                a[i][size] += w * s.features[i] * (s.minutes - median)
            }
        }
        for (i in 0 until size) a[i][i] += if (i == 0) 0.1 else 4.0
        for (i in 0 until size) {
            val pivot = (i until size).maxBy { abs(a[it][i]) }
            val swap = a[i]
            a[i] = a[pivot]
            a[pivot] = swap
            if (abs(a[i][i]) < 1e-9) return median
            val divisor = a[i][i]
            for (j in i..size) a[i][j] /= divisor
            for (k in 0 until size) if (k != i) {
                val factor = a[k][i]
                for (j in i..size) a[k][j] -= factor * a[i][j]
            }
        }
        return (median + x.indices.sumOf { x[it] * a[it][size] }).coerceIn(5.0, 480.0)
    }

    private fun isNight(start: Long, zone: ZoneId): Boolean =
        Instant.ofEpochMilli(start).atZone(zone).hour.let { it >= 18 || it < 5 }

    private fun currentSleep(
        active: BabyEvent,
        completed: List<BabyEvent>,
        zone: ZoneId,
        now: Long,
    ): CurrentSleepEstimate? {
        val night = isNight(active.startedAt, zone)
        val hour = Instant.ofEpochMilli(active.startedAt).atZone(zone).toLocalTime()
        val angle = (hour.hour + hour.minute / 60.0) * PI / 12
        fun nightDay(time: Long): LocalDate {
            val local = Instant.ofEpochMilli(time).atZone(zone)
            return local.toLocalDate().let { if (local.hour < 12) it.minusDays(1) else it }
        }
        fun nightMinute(time: Long): Double {
            val local = Instant.ofEpochMilli(time).atZone(zone)
            return (local.hour * 60 + local.minute + if (local.hour < 12) 1440 else 0).toDouble()
        }
        fun recency(event: BabyEvent) =
            exp(-ln(2.0) * (active.startedAt - event.startedAt).toDouble() / (7 * DAY))
        val history =
            completed.filter {
                it.endedAt!! <= active.startedAt &&
                    it.startedAt >= active.startedAt - 28 * DAY &&
                    isNight(it.startedAt, zone) == night
            }
        val overnight = history.filter { it.endedAt!! - it.startedAt >= 180 * MINUTE }
        val alreadyHadOvernight =
            overnight.any { nightDay(it.startedAt) == nightDay(active.startedAt) }
        val bedtime =
            overnight
                .takeIf { it.isNotEmpty() }
                ?.let { weightedMedian(it.map { e -> nightMinute(e.startedAt) to recency(e) }) }
        val shortEpisodes = history.filter { it.endedAt!! - it.startedAt < 180 * MINUTE }
        val typicalShortMinutes =
            shortEpisodes
                .takeIf { it.isNotEmpty() }
                ?.let {
                    weightedMedian(
                        it.map { e ->
                            (e.endedAt!! - e.startedAt).toDouble() / MINUTE to recency(e)
                        }
                    )
                } ?: 45.0
        val continuedIntoBedtime =
            bedtime != null &&
                (nightDay(now) > nightDay(active.startedAt) || nightMinute(now) >= bedtime - 30) &&
                now - active.startedAt >= max(45.0, typicalShortMinutes * 1.25) * MINUTE
        val firstOvernight =
            night &&
                !alreadyHadOvernight &&
                bedtime != null &&
                (nightMinute(active.startedAt) >= bedtime - 30 || continuedIntoBedtime)
        // The 18:00 boundary should not turn a late nap into an overnight
        // prediction when the family's usual bedtime is still well ahead.
        val beforeBedtime =
            night &&
                !alreadyHadOvernight &&
                !firstOvernight &&
                overnight.size >= 3 &&
                bedtime != null &&
                nightMinute(active.startedAt) < bedtime - 60
        val reference =
            when {
                firstOvernight -> overnight
                beforeBedtime ->
                    completed
                        .filter {
                            it.startedAt >= active.startedAt - 28 * DAY &&
                                it.endedAt!! <= active.startedAt &&
                                it.endedAt - it.startedAt < 180 * MINUTE &&
                                Instant.ofEpochMilli(it.startedAt).atZone(zone).hour >= 15
                        }
                        .ifEmpty { history }
                else -> history
            }
        val candidates =
            reference.mapNotNull {
                val time = Instant.ofEpochMilli(it.startedAt).atZone(zone).toLocalTime()
                val otherAngle = (time.hour + time.minute / 60.0) * PI / 12
                val similarity = exp(2.0 * (cos(angle - otherAngle) - 1))
                val duration =
                    if (firstOvernight) {
                        // A late bedtime should not push the learned morning wake forward by the
                        // same amount.
                        val end = Instant.ofEpochMilli(it.endedAt!!).atZone(zone)
                        val dayOffset =
                            java.time.temporal.ChronoUnit.DAYS.between(
                                nightDay(it.startedAt),
                                end.toLocalDate(),
                            )
                        val projectedWake =
                            nightDay(active.startedAt)
                                .plusDays(dayOffset)
                                .atTime(end.toLocalTime())
                                .atZone(zone)
                                .toInstant()
                                .toEpochMilli()
                        projectedWake - active.startedAt
                    } else it.endedAt!! - it.startedAt
                if (duration <= 0) null
                else duration.toDouble() / MINUTE to recency(it) * similarity
            }
        if (candidates.isEmpty()) return null
        // Night waking episodes and consolidated overnight sleeps form different duration modes.
        // Use the mode containing the personal weighted median rather than spanning both modes.
        val baseline = weightedMedian(candidates)
        val durations =
            if (night && !firstOvernight)
                candidates.filter { (it.first >= 180) == (baseline >= 180) }
            else candidates
        val expected = weightedMedian(durations)
        if (!night && now - active.startedAt >= 45 * MINUTE) {
            remainingWindow(active.startedAt, now, max(45.0, expected), durations)?.let {
                return CurrentSleepEstimate(
                    active.startedAt,
                    it.earliest,
                    it.expected,
                    it.latest,
                    it.samples,
                    night,
                    adjustedForElapsed = true,
                )
            }
        }
        fun quantile(fraction: Double) = weightedQuantile(durations, fraction)
        // Typical personal spread, not a calibrated confidence interval.
        val margin = if (night) 30.0 else 10.0
        return CurrentSleepEstimate(
            active.startedAt,
            active.startedAt +
                (min(quantile(0.2), expected - margin).coerceAtLeast(0.0) * MINUTE).toLong(),
            active.startedAt + (expected * MINUTE).toLong(),
            active.startedAt + (max(quantile(0.8), expected + margin) * MINUTE).toLong(),
            durations.size,
            night,
        )
    }

    fun calculate(
        events: List<BabyEvent>,
        now: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        profile: BabyProfile? = null,
        sessions: List<BabyEvent> = validSessions(events, now),
    ): SleepPrediction {
        val ageDays =
            profile?.let {
                correctedAgeDays(it, Instant.ofEpochMilli(now).atZone(zone).toLocalDate())
            }
        val validIds = sessions.map { it.remoteId }.toSet()
        val conflicts =
            events
                .filter {
                    it.sleepRecordVersion == 1 && it.deletedAt == null && it.remoteId !in validIds
                }
                .map { it.remoteId }
                .toSet()
        val completed = sessions.filter { it.endedAt != null }
        val active = sessions.firstOrNull { it.endedAt == null }
        // Keep one fixed clock throughout the training window and projection. A DST
        // change moves civil labels, not the baby's learned rhythm. Once the old
        // offset leaves the window, all training observations already use the new one.
        val homeZone =
            profile?.rhythmZoneId?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: zone
        val rhythmZone = homeZone.rules.getOffset(Instant.ofEpochMilli(now - 28 * DAY))
        val samples =
            completed.zipWithNext().mapNotNull { (prior, next) ->
                val wake = prior.endedAt!!
                val gap = (next.startedAt - wake) / MINUTE
                // Never bridge an unresolved/legacy record or a long unobserved gap.
                if (gap !in 5..480 || next.startedAt < now - 28 * DAY) return@mapNotNull null
                val interrupted =
                    events.any {
                        it.startedAt in wake..next.startedAt &&
                            it.remoteId != prior.remoteId &&
                            it.remoteId != next.remoteId
                    }
                if (interrupted) null
                else
                    Sample(
                        wake,
                        next.startedAt,
                        features(
                            wake,
                            prior,
                            completed.filter { it.startedAt <= prior.startedAt },
                            rhythmZone,
                        ),
                        phase(wake, rhythmZone),
                    )
            }
        val horizon =
            Instant.ofEpochMilli(now)
                .atZone(zone)
                .toLocalDate()
                .plusDays(2)
                .atStartOfDay(zone)
                .toInstant()
                .toEpochMilli()
        if (active != null) {
            val current = currentSleep(active, completed, rhythmZone, now)
            val forecast = mutableListOf<ForecastSleep>()
            if (current != null) {
                val radius = (current.latestWake - current.earliestWake).toDouble() / (2 * MINUTE)
                if (current.expectedWake > now)
                    forecast += ForecastSleep(now, current.expectedWake, radius.toInt())
                val synthetic = active.copy(endedAt = current.expectedWake)
                val history = completed + synthetic
                val candidates =
                    samples
                        .filter { it.phase == phase(current.expectedWake, rhythmZone) }
                        .ifEmpty { samples }
                if (candidates.isNotEmpty()) {
                    val start =
                        current.expectedWake +
                            (predict(
                                    candidates,
                                    features(current.expectedWake, synthetic, history, rhythmZone),
                                    now,
                                    1,
                                ) * MINUTE)
                                .toLong()
                    forecast +=
                        projectSleeps(
                            start,
                            horizon,
                            completed,
                            samples,
                            history,
                            rhythmZone,
                            now,
                            radius,
                            1,
                        )
                }
            }
            return SleepPrediction(null, forecast, conflicts, current)
        }
        val latest = completed.lastOrNull() ?: return SleepPrediction(null, emptyList(), conflicts)
        val wake = latest.endedAt!!
        val matched = samples.filter { it.phase == phase(wake, rhythmZone) }
        val compatible = samples.filter { (it.phase == 2) == (phase(wake, rhythmZone) == 2) }
        val denseDay = phase(wake, rhythmZone) != 2 && compatible.size >= 38 && matched.size >= 3
        val pool = if (denseDay || matched.size < 3) compatible else matched
        val borrowedContext = matched.size < 3
        if (pool.isEmpty()) return SleepPrediction(null, emptyList(), conflicts)
        val x = features(wake, latest, completed, rhythmZone)
        val errors = Array(3) { mutableListOf<Double>() }
        // Use a fixed chronological holdout subset shared by eligible candidate models.
        val first = if (pool.size >= 38) 30 else 3
        for (i in first until pool.size) {
            val train = pool.take(i)
            for (model in 0..2) errors[model] +=
                abs(predict(train, pool[i].features, pool[i].wake, model) - pool[i].minutes)
        }
        fun mae(model: Int) =
            errors[model].takeIf { it.isNotEmpty() }?.average() ?: Double.POSITIVE_INFINITY
        var selected = 0
        if (errors[1].size >= 8 && mae(1) < mae(0) * (if (denseDay) 1.05 else 0.95)) selected = 1
        if (pool.size >= 38 && mae(2) < mae(selected) * 0.90) selected = 2
        val estimate = predict(pool, x, now, selected)
        val residuals = errors[selected].sorted()
        val calibrated = residuals.size >= 10 && !borrowedContext
        val radius =
            if (calibrated)
                residuals[
                        (ceil((residuals.size + 1) * 0.8).toInt() - 1).coerceIn(residuals.indices)]
                    .coerceAtLeast(10.0)
            else max(if (ageDays != null && ageDays < 120) 45.0 else 30.0, estimate * 0.35)
        val expected = wake + (estimate * MINUTE).toLong()
        val coverageResults =
            (10 until residuals.size).map { index ->
                val preceding = errors[selected].take(index).sorted()
                val q =
                    preceding[
                            (ceil((preceding.size + 1) * 0.8).toInt() - 1).coerceIn(
                                preceding.indices
                            )]
                        .coerceAtLeast(10.0)
                if (errors[selected][index] <= q) 1.0 else 0.0
            }
        val initial =
            SleepEstimate(
                wake + (max(5.0, estimate - radius) * MINUTE).toLong(),
                expected,
                wake + ((estimate + radius) * MINUTE).toLong(),
                pool.size,
                listOf(
                    "Недавние периоды бодрствования",
                    "Личный ритм по времени суток",
                    "Личная адаптивная модель",
                )[selected],
                residuals.takeIf { it.isNotEmpty() }?.let { it[it.size / 2] },
                coverageResults.takeIf { it.isNotEmpty() }?.average(),
                !calibrated,
            )
        val adjusted =
            if (calibrated && now >= expected && phase(wake, rhythmZone) != 2) {
                // Require comparable local wake times, even when the daytime pool is broad.
                val comparable =
                    pool.mapNotNull { sample ->
                        val cosine = sample.features[1] * x[1] + sample.features[2] * x[2]
                        if (cosine < cos(PI / 4)) null
                        else sample.minutes to weight(sample, wake) * exp(12.0 * (cosine - 1))
                    }
                remainingWindow(wake, now, estimate, comparable)
            } else null
        val result =
            adjusted?.let {
                SleepEstimate(
                    it.earliest,
                    it.expected,
                    it.latest,
                    it.samples,
                    "С учётом времени бодрствования",
                    null,
                    null,
                    preliminary = true,
                    adjustedForElapsed = true,
                )
            } ?: initial
        val forecast =
            if (completed.isNotEmpty())
                projectSleeps(
                    result.expected,
                    horizon,
                    completed,
                    samples,
                    completed,
                    rhythmZone,
                    now,
                    if (adjusted == null) radius
                    else (result.latest - result.earliest).toDouble() / (2 * MINUTE),
                )
            else emptyList()
        return SleepPrediction(result, forecast, conflicts)
    }

    private fun projectSleeps(
        firstStart: Long,
        horizon: Long,
        completed: List<BabyEvent>,
        samples: List<Sample>,
        initialHistory: List<BabyEvent>,
        zone: ZoneId,
        now: Long,
        radius: Double,
        precedingSleeps: Int = 0,
    ): List<ForecastSleep> {
        val forecast = mutableListOf<ForecastSleep>()
        var start = firstStart
        val history = initialHistory.toMutableList()
        // Bound work even for very short personal sleep/wake cycles.
        repeat(32) { index ->
            if (start >= horizon) return forecast
            val durations =
                completed
                    .filter { isNight(it.startedAt, zone) == isNight(start, zone) }
                    .ifEmpty { completed }
                    .map {
                        (it.endedAt!! - it.startedAt).toDouble() / MINUTE to
                            exp(-ln(2.0) * (now - it.startedAt).toDouble() / (7 * DAY))
                    }
            if (durations.isEmpty()) return forecast
            val overnightWake =
                if (isNight(start, zone))
                    currentSleep(
                            BabyEvent(
                                type = EventType.SLEEP,
                                detail = "BACK",
                                startedAt = start,
                                sleepRecordVersion = 1,
                            ),
                            completed,
                            zone,
                            start,
                        )
                        ?.expectedWake
                else null
            val end =
                overnightWake
                    ?: (start + (weightedMedian(durations).coerceAtLeast(5.0) * MINUTE).toLong())
            forecast +=
                ForecastSleep(start, end, (radius * sqrt(index + precedingSleeps + 1.0)).toInt())
            val synthetic =
                BabyEvent(
                    type = EventType.SLEEP,
                    detail = "BACK",
                    startedAt = start,
                    endedAt = end,
                    sleepRecordVersion = 1,
                )
            history += synthetic
            val candidates = samples.filter { it.phase == phase(end, zone) }.ifEmpty { samples }
            if (candidates.isEmpty()) return forecast
            start =
                end +
                    (predict(candidates, features(end, synthetic, history, zone), now, 1) * MINUTE)
                        .toLong()
        }
        return forecast
    }
}
