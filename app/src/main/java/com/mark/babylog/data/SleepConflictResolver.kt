package com.mark.babylog.data

/** Only merge a whole overlap component when every record shares one sleep window. */
internal object SleepConflictResolver {
    data class Resolution(val merged: BabyEvent, val duplicates: List<BabyEvent>)

    fun project(events: List<BabyEvent>, now: Long = System.currentTimeMillis()): List<BabyEvent> =
        project(events, resolve(events, now), now)

    fun project(
        events: List<BabyEvent>,
        resolutions: List<Resolution>,
        now: Long,
    ): List<BabyEvent> {
        val hidden = resolutions.flatMap { it.duplicates }.map { it.remoteId }.toSet()
        val merged =
            resolutions.associate { resolution ->
                val sources = listOf(resolution.merged) + resolution.duplicates
                val state =
                    when {
                        sources.any { it.syncState == SyncState.PENDING } -> SyncState.PENDING
                        sources.any { it.syncState == SyncState.FAILED } -> SyncState.FAILED
                        sources.all { it.syncState == SyncState.LOCAL_ONLY } -> SyncState.LOCAL_ONLY
                        else -> SyncState.SYNCED
                    }
                resolution.merged.remoteId to resolution.merged.copy(syncState = state)
            }
        val projected =
            events
                .filter { it.remoteId !in hidden }
                .map { merged[it.remoteId] ?: it }
                .sortedBy { it.startedAt }

        // Every overlapping row either intersects a previous end or extends past
        // the next start. Sweep once after making the duplicate windows canonical.
        val timed = projected.filter { it.validTimedSleep(now) }
        val conflicts = mutableSetOf<String>()
        var previousEnd = Long.MIN_VALUE
        timed.forEachIndexed { index, event ->
            val end = event.endedAt ?: Long.MAX_VALUE
            val nextStart = timed.getOrNull(index + 1)?.startedAt ?: Long.MAX_VALUE
            if (previousEnd > event.startedAt || nextStart < end) conflicts.add(event.remoteId)
            previousEnd = maxOf(previousEnd, end)
        }
        // The server's active pointer can still name an older offline start.
        return projected.map { event ->
            when {
                event.remoteId in conflicts -> event.copy(syncState = SyncState.CONFLICT)
                event.validTimedSleep(now) && event.syncState == SyncState.CONFLICT ->
                    event.copy(syncState = SyncState.SYNCED)
                else -> event
            }
        }
    }

    private fun BabyEvent.validTimedSleep(now: Long): Boolean =
        type == EventType.SLEEP &&
            sleepRecordVersion == 1 &&
            deletedAt == null &&
            startedAt <= now &&
            (endedAt == null || endedAt > startedAt && endedAt <= now)

    fun resolve(events: List<BabyEvent>, now: Long): List<Resolution> {
        val timed =
            events
                .filter { it.validTimedSleep(now) }
                .sortedWith(compareBy<BabyEvent> { it.startedAt }.thenBy { it.remoteId })
        // A known wake also bounds older, still-open offline starts. They must
        // not bridge the following nap after another caregiver has logged a wake.
        val wakes = timed.mapNotNull { it.endedAt }.sorted()
        val components = mutableListOf<MutableList<BabyEvent>>()
        var end = Long.MIN_VALUE
        var wakeIndex = 0
        for (event in timed) {
            while (wakeIndex < wakes.size && wakes[wakeIndex] <= event.startedAt) wakeIndex++
            val effectiveEnd = event.endedAt ?: wakes.getOrNull(wakeIndex) ?: Long.MAX_VALUE
            if (components.isEmpty() || event.startedAt >= end) {
                components.add(mutableListOf(event))
                end = effectiveEnd
            } else {
                components.last().add(event)
                end = maxOf(end, effectiveEnd)
            }
        }
        return components.mapNotNull { group ->
            if (group.size < 2) return@mapNotNull null
            val firstStart = group.first().startedAt
            val lastStart = group.last().startedAt
            val earliestEnd = group.mapNotNull { it.endedAt }.minOrNull()
            if (earliestEnd != null && lastStart >= earliestEnd) return@mapNotNull null
            val startSeparation = lastStart - firstStart
            // A short intersection at a wake is ambiguous when the starts are
            // appreciably farther apart than the part both caregivers logged.
            if (
                startSeparation >= 60_000L &&
                    earliestEnd != null &&
                    earliestEnd - lastStart < startSeparation
            )
                return@mapNotNull null
            // Stable identity across devices, even if timestamps are subsequently edited.
            val owner = group.minBy { it.remoteId }
            Resolution(
                owner.copy(
                    startedAt = firstStart,
                    endedAt = earliestEnd,
                    updatedAt = group.maxOf { it.updatedAt },
                ),
                group.filter { it.remoteId != owner.remoteId },
            )
        }
    }
}
