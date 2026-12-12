package com.mark.babylog.data

import androidx.room.withTransaction
import org.json.JSONArray
import org.json.JSONObject

class BabyLogRepository(
    private val db: BabyDatabase,
    private val diagnostic: (String) -> Unit = {},
) {
    val dao = db.events()
    val membership = dao.observeMembership()

    suspend fun beginSleep(time: Long = System.currentTimeMillis()): EventUndo? =
        db.withTransaction {
            val now = System.currentTimeMillis()
            require(time <= now) { "Проверьте время сна" }
            val snapshot = dao.sleepSnapshot(Long.MIN_VALUE)
            if (
                snapshot.any { it.sleepRecordVersion == 1 && (it.endedAt ?: Long.MAX_VALUE) > time }
            )
                return@withTransaction null
            val owner = dao.membership()
            val event =
                BabyEvent(
                    type = EventType.SLEEP,
                    detail = "BACK",
                    startedAt = time,
                    sleepRecordVersion = 1,
                    householdId = owner?.householdId,
                    authorId = owner?.memberId,
                    authorName = owner?.displayName,
                    updatedAt = time,
                    syncState = if (owner == null) SyncState.LOCAL_ONLY else SyncState.PENDING,
                )
            val saved = event.copy(id = dao.insert(event))
            enqueue("SLEEP_START_V1", saved, time)
            EventUndo(owner?.householdId, emptyList(), listOf(saved))
        }

    suspend fun finishSleep(
        time: Long = System.currentTimeMillis(),
        expectedRemoteId: String? = null,
    ): EventUndo? =
        db.withTransaction {
            val raw = dao.rawSleepSnapshot()
            val now = System.currentTimeMillis()
            val resolutions = SleepConflictResolver.resolve(raw, now)
            val active =
                SleepConflictResolver.project(raw, resolutions, now).firstOrNull {
                    it.isActiveSleep(now)
                } ?: return@withTransaction null
            if (expectedRemoteId != null && active.remoteId != expectedRemoteId)
                return@withTransaction null
            require(time > active.startedAt) { "Пробуждение должно быть позже начала сна" }
            val sources = sleepSources(active, raw, resolutions)
            writeUpdates(active.copy(endedAt = time), sources, wakeTap = true)
        }

    suspend fun recordSleep(start: Long, end: Long): EventUndo =
        db.withTransaction {
            require(start < end && end <= System.currentTimeMillis()) { "Проверьте время сна" }
            require(
                dao.sleepSnapshot(Long.MIN_VALUE).none {
                    it.sleepRecordVersion == 1 &&
                        it.startedAt < end &&
                        (it.endedAt ?: Long.MAX_VALUE) > start
                }
            ) {
                "Этот период пересекается с другой записью сна"
            }
            insertCompletedSleep(start, end, dao.membership())
        }

    /** Restore against a single consistent journal, including concurrent family pulls. */
    suspend fun restoreSleeps(intervals: List<Pair<Long, Long>>): Int =
        db.withTransaction {
            val existing = dao.sleepSnapshot(Long.MIN_VALUE).filter { it.sleepRecordVersion == 1 }
            val owner = dao.membership()
            val now = System.currentTimeMillis()
            var index = 0
            var lastEnd = Long.MIN_VALUE
            var added = 0
            for ((start, end) in intervals.sortedBy { it.first }) {
                require(start >= 0 && start < end && end <= now) { "Проверьте время сна" }
                if (start < lastEnd) continue
                while (
                    index < existing.size && (existing[index].endedAt ?: Long.MAX_VALUE) <= start
                ) index++
                if (index < existing.size && existing[index].startedAt < end) continue
                insertCompletedSleep(start, end, owner)
                lastEnd = end
                added++
            }
            added
        }

    private suspend fun insertCompletedSleep(
        start: Long,
        end: Long,
        owner: FamilyMembership?,
    ): EventUndo {

        val event =
            BabyEvent(
                type = EventType.SLEEP,
                detail = "BACK",
                startedAt = start,
                endedAt = end,
                sleepRecordVersion = 1,
                householdId = owner?.householdId,
                authorId = owner?.memberId,
                authorName = owner?.displayName,
                syncState = if (owner == null) SyncState.LOCAL_ONLY else SyncState.PENDING,
            )

        val saved = event.copy(id = dao.insert(event))
        enqueue("SLEEP_SAVE_V1", saved, saved.updatedAt)
        return EventUndo(owner?.householdId, emptyList(), listOf(saved))
    }

    suspend fun saveProfile(profile: BabyProfile) =
        db.withTransaction {
            val birth = java.time.LocalDate.parse(profile.birthday)
            require(!birth.isAfter(java.time.LocalDate.now())) {
                "Дата рождения не может быть в будущем"
            }
            profile.dueDate?.let { require(!java.time.LocalDate.parse(it).isBefore(birth)) }
            val saved =
                profile.copy(
                    rhythmZoneId =
                        profile.rhythmZoneId
                            ?: dao.profile()?.rhythmZoneId
                            ?: java.time.ZoneId.systemDefault().id
                )
            java.time.ZoneId.of(saved.rhythmZoneId!!)
            dao.putProfile(saved)
            enqueueProfile(saved)
        }

    private suspend fun enqueueProfile(profile: BabyProfile) {
        if (dao.membership() == null) return
        dao.put(
            SyncOperation(
                command = "PROFILE_UPSERT",
                occurredAt = profile.updatedAt,
                payload =
                    JSONObject()
                        .put("birthday", profile.birthday)
                        .put("dueDate", profile.dueDate ?: JSONObject.NULL)
                        .put(
                            "rhythmZoneId",
                            profile.rhythmZoneId ?: java.time.ZoneId.systemDefault().id,
                        )
                        .put("updatedAt", profile.updatedAt)
                        .toString(),
            )
        )
    }

    suspend fun applyProfile(raw: Map<String, Any?>, adoptShared: Boolean = false) =
        db.withTransaction {
            val birthday = raw["birthday"] as? String ?: return@withTransaction
            val dueDate = raw["dueDate"] as? String
            val rhythmZoneId = raw["rhythmZoneId"] as? String
            if (
                runCatching {
                        val birth = java.time.LocalDate.parse(birthday)
                        require(birth <= java.time.LocalDate.now())
                        dueDate?.let { require(java.time.LocalDate.parse(it) >= birth) }
                        rhythmZoneId?.let { java.time.ZoneId.of(it) }
                    }
                    .isFailure
            )
                return@withTransaction
            val updated = (raw["updatedAt"] as? Number)?.toLong() ?: return@withTransaction
            if (adoptShared || (dao.profile()?.updatedAt ?: 0) <= updated)
                dao.putProfile(
                    BabyProfile(
                        birthday = birthday,
                        dueDate = dueDate,
                        updatedAt = updated,
                        rhythmZoneId =
                            rhythmZoneId
                                ?: dao.profile()?.rhythmZoneId
                                ?: java.time.ZoneId.systemDefault().id,
                    )
                )
        }

    val pendingCount = dao.observePendingCount()

    suspend fun logFeeding(kind: FeedingKind, time: Long = System.currentTimeMillis()) =
        db.withTransaction {
            normalizeLegacyActiveFeedingInTransaction(time)
            val owner = dao.membership()
            val event = dao.logFeeding(kind, time, owner)
            // The deployed backend already treats LOG_BOTTLE as a generic instant
            // feeding log, regardless of whether detail is LEFT, RIGHT, or BOTTLE.
            enqueue("LOG_BOTTLE", event, time)
        }

    suspend fun startSleep(position: SleepPosition, time: Long = System.currentTimeMillis()) =
        db.withTransaction {
            val owner = dao.membership()
            val event = dao.startSleep(position, time, owner)
            enqueue("LOG_SLEEP", event, time)
        }

    suspend fun logPumping(
        side: FeedingKind,
        volumeMl: Int,
        time: Long = System.currentTimeMillis(),
    ) =
        db.withTransaction {
            val owner = dao.membership()
            val event = dao.logPumping(side, volumeMl, time, owner)
            enqueue("LOG_PUMPING", event, time)
        }

    suspend fun logBottle(volumeMl: Int, time: Long = System.currentTimeMillis()) =
        db.withTransaction {
            val owner = dao.membership()
            val event = dao.logBottle(volumeMl, time, owner)
            enqueue("LOG_BOTTLE", event, time)
        }

    suspend fun stop(time: Long = System.currentTimeMillis()) =
        db.withTransaction { dao.stopActive(time)?.let { enqueue("STOP", it, time) } }

    suspend fun updateEvent(event: BabyEvent, expected: BabyEvent? = null): EventUndo? =
        db.withTransaction {
            if (event.sleepRecordVersion != 1) {
                val current = dao.byId(event.id)
                checkCurrent(current, expected ?: event, compareSchedule = expected != null)
                writeUpdates(event, listOf(requireNotNull(current)))
                return@withTransaction null
            }
            val now = System.currentTimeMillis()
            val raw = dao.rawSleepSnapshot()
            val resolutions = SleepConflictResolver.resolve(raw, now)
            val projected = SleepConflictResolver.project(raw, resolutions, now)
            val current = projected.firstOrNull { it.remoteId == event.remoteId }
            checkCurrent(current, expected ?: event, compareSchedule = expected != null)
            val sources = sleepSources(requireNotNull(current), raw, resolutions)
            requireNoNewSleepOverlap(
                event,
                current.takeIf { it.sleepRecordVersion == 1 },
                projected.filter { it.remoteId != event.remoteId },
            )
            writeUpdates(event, sources)
        }

    private fun checkCurrent(current: BabyEvent?, expected: BabyEvent, compareSchedule: Boolean) {
        require(
            current != null &&
                current.deletedAt == null &&
                current.id == expected.id &&
                current.remoteId == expected.remoteId &&
                current.updatedAt == expected.updatedAt &&
                (!compareSchedule || sameEventVersion(current, expected))
        ) {
            "Запись изменилась. Откройте её снова."
        }
    }

    private fun sameEventVersion(first: BabyEvent, second: BabyEvent): Boolean =
        first.id == second.id &&
            first.remoteId == second.remoteId &&
            first.householdId == second.householdId &&
            first.updatedAt == second.updatedAt &&
            first.startedAt == second.startedAt &&
            first.endedAt == second.endedAt &&
            first.detail == second.detail &&
            first.type == second.type &&
            first.sleepRecordVersion == second.sleepRecordVersion &&
            first.deletedAt == second.deletedAt

    private fun sleepSources(
        event: BabyEvent,
        raw: List<BabyEvent>,
        resolutions: List<SleepConflictResolver.Resolution>,
    ): List<BabyEvent> {
        val resolution = resolutions.firstOrNull { it.merged.remoteId == event.remoteId }
        val ids =
            resolution?.duplicates.orEmpty().mapTo(mutableSetOf(event.remoteId)) { it.remoteId }
        return raw.filter { it.remoteId in ids }
    }

    private fun requireNoNewSleepOverlap(
        changed: BabyEvent,
        before: BabyEvent?,
        otherEvents: List<BabyEvent>,
    ) {
        require(!createsSleepOverlap(changed, before, otherEvents)) {
            "Этот период пересекается с другой записью сна"
        }
    }

    private fun createsSleepOverlap(
        changed: BabyEvent,
        before: BabyEvent?,
        otherEvents: List<BabyEvent>,
    ): Boolean =
        otherEvents.any { other ->
            if (other.sleepRecordVersion != 1) return@any false
            val overlapStart = maxOf(changed.startedAt, other.startedAt)
            val overlapEnd =
                minOf(changed.endedAt ?: Long.MAX_VALUE, other.endedAt ?: Long.MAX_VALUE)
            overlapStart < overlapEnd &&
                (before == null ||
                    overlapStart < before.startedAt ||
                    overlapEnd > (before.endedAt ?: Long.MAX_VALUE))
        }

    private fun nextVersion(previous: Long, now: Long): Long =
        maxOf(now, previous.coerceAtMost(Long.MAX_VALUE - 1) + 1)

    private suspend fun writeUpdates(
        event: BabyEvent,
        sources: List<BabyEvent>,
        wakeTap: Boolean = false,
    ): EventUndo {
        val now = System.currentTimeMillis()
        require(
            event.startedAt <= now &&
                (event.endedAt == null || event.endedAt <= now) &&
                (event.endedAt == null ||
                    if (event.sleepRecordVersion == 1) event.endedAt > event.startedAt
                    else event.endedAt >= event.startedAt)
        ) {
            "Проверьте время сна"
        }
        val owner = dao.membership()
        val state = if (owner == null) SyncState.LOCAL_ONLY else SyncState.PENDING
        val changed =
            sources.map { source ->
                source.copy(
                    startedAt = event.startedAt,
                    endedAt = event.endedAt,
                    detail = event.detail,
                    sleepRecordVersion = event.sleepRecordVersion,
                    updatedAt = nextVersion(source.updatedAt, now),
                    authorId = owner?.memberId,
                    authorName = owner?.displayName,
                    syncState = state,
                )
            }
        changed.forEach {
            dao.update(it)
            enqueue(
                if (it.sleepRecordVersion == 1) "SLEEP_SAVE_V1" else "UPDATE",
                it,
                it.updatedAt,
                wakeTap,
            )
        }
        return EventUndo(owner?.householdId, sources, changed)
    }

    suspend fun deleteEvent(event: BabyEvent): EventUndo? =
        db.withTransaction {
            val sources =
                if (event.sleepRecordVersion == 1) {
                    val now = System.currentTimeMillis()
                    val raw = dao.rawSleepSnapshot()
                    val resolutions = SleepConflictResolver.resolve(raw, now)
                    val current =
                        SleepConflictResolver.project(raw, resolutions, now).firstOrNull {
                            it.remoteId == event.remoteId
                        }
                    checkCurrent(current, event, compareSchedule = true)
                    sleepSources(requireNotNull(current), raw, resolutions)
                } else {
                    val current = dao.byId(event.id)
                    checkCurrent(current, event, compareSchedule = true)
                    listOf(requireNotNull(current))
                }
            val owner = dao.membership()
            val deleted = sources.map { deleteSingleEvent(it, owner) }
            if (event.type == EventType.SLEEP) EventUndo(owner?.householdId, sources, deleted)
            else null
        }

    private suspend fun deleteSingleEvent(event: BabyEvent, owner: FamilyMembership?): BabyEvent {
        val now = nextVersion(event.updatedAt, System.currentTimeMillis())
        val deleted =
            event.copy(
                deletedAt = now,
                updatedAt = now,
                syncState = if (owner == null) SyncState.LOCAL_ONLY else SyncState.PENDING,
            )
        dao.update(deleted)
        enqueue("DELETE", deleted, now)
        return deleted
    }

    suspend fun undo(token: EventUndo): Boolean =
        db.withTransaction {
            val owner = dao.membership()
            if (owner?.householdId != token.householdId) return@withTransaction false
            val ids = token.after.mapTo(mutableSetOf()) { it.remoteId }
            val current =
                ids.chunked(500).flatMap { dao.byRemoteIds(it) }.associateBy { it.remoteId }
            if (
                token.after.any { after ->
                    current[after.remoteId]?.let { sameEventVersion(it, after) } != true
                }
            )
                return@withTransaction false
            if (token.before.isEmpty()) {
                token.after.forEach { deleteSingleEvent(it, owner) }
                return@withTransaction true
            }
            val remaining =
                SleepConflictResolver.project(dao.rawSleepSnapshot().filter { it.remoteId !in ids })
            if (
                token.before.any { before ->
                    val after = current.getValue(before.remoteId).takeIf { it.deletedAt == null }
                    before.sleepRecordVersion == 1 && createsSleepOverlap(before, after, remaining)
                }
            )
                return@withTransaction false

            val now = System.currentTimeMillis()
            val state = if (owner == null) SyncState.LOCAL_ONLY else SyncState.PENDING
            for (before in token.before) {
                val restored =
                    before.copy(
                        updatedAt = nextVersion(current.getValue(before.remoteId).updatedAt, now),
                        authorId = owner?.memberId,
                        authorName = owner?.displayName,
                        syncState = state,
                    )
                dao.update(restored)
                val command = if (restored.sleepRecordVersion == 1) "SLEEP_SAVE_V1" else "UPDATE"
                enqueue(command, restored, restored.updatedAt)
            }
            true
        }

    suspend fun normalizeLegacyActiveFeeding(time: Long = System.currentTimeMillis()) =
        db.withTransaction { normalizeLegacyActiveFeedingInTransaction(time) }

    suspend fun attachToFamily() =
        db.withTransaction {
            val owner = dao.membership() ?: return@withTransaction
            dao.profile()?.let { enqueueProfile(it) }
            dao.localEventsForFamilyAttach().forEach { event ->
                val pending =
                    event.copy(
                        householdId = owner.householdId,
                        authorId = event.authorId ?: owner.memberId,
                        authorName = event.authorName ?: owner.displayName,
                        syncState = SyncState.PENDING,
                    )
                dao.update(pending)
                val command =
                    when {
                        pending.deletedAt != null -> "DELETE"
                        pending.sleepRecordVersion == 1 ->
                            if (pending.endedAt == null) "SLEEP_START_V1" else "SLEEP_SAVE_V1"
                        pending.type == EventType.SLEEP -> "LOG_SLEEP"
                        pending.type == EventType.PUMPING -> "LOG_PUMPING"
                        else -> "LOG_BOTTLE"
                    }
                dao.put(
                    SyncOperation(
                        command = command,
                        payload = eventJson(pending).toString(),
                        occurredAt = pending.updatedAt,
                    )
                )
            }
        }

    private suspend fun normalizeLegacyActiveFeedingInTransaction(time: Long) {
        val legacy = dao.active() ?: return
        val owner = dao.membership()
        val changed =
            legacy.copy(
                endedAt = legacy.startedAt,
                updatedAt = time + 1,
                authorId = owner?.memberId ?: legacy.authorId,
                authorName = owner?.displayName ?: legacy.authorName,
                syncState = if (owner == null) SyncState.LOCAL_ONLY else SyncState.PENDING,
            )
        dao.update(changed)
        if (owner != null) {
            // STOP clears the old server-side active pointer; UPDATE then restores
            // the intended zero-duration end time.
            enqueue("STOP", legacy.copy(endedAt = time, updatedAt = time), time)
            enqueue("UPDATE", changed, time + 1)
        }
    }

    private suspend fun enqueue(
        command: String,
        event: BabyEvent,
        time: Long,
        wakeTap: Boolean = false,
    ) {
        diagnostic(
            "event_local command=$command id=${event.remoteId} updated=${event.updatedAt} end=${event.endedAt} deleted=${event.deletedAt}"
        )
        if (dao.membership() == null) return
        dao.put(
            SyncOperation(
                command = command,
                payload = eventJson(event).apply { if (wakeTap) put("wakeTap", true) }.toString(),
                occurredAt = time,
            )
        )
    }

    private suspend fun eventJson(e: BabyEvent) =
        JSONObject().apply {
            put("remoteId", e.remoteId)
            put("type", e.type.name)
            put("sleepRecordVersion", e.sleepRecordVersion)
            put("detail", e.detail)
            put("startedAt", e.startedAt)
            put("endedAt", e.endedAt ?: JSONObject.NULL)
            put("updatedAt", e.updatedAt)
            put("deletedAt", e.deletedAt ?: JSONObject.NULL)
            put("authorId", e.authorId ?: JSONObject.NULL)
            put("authorName", e.authorName ?: JSONObject.NULL)
            put(
                "segments",
                JSONArray(
                    dao.segments(e.id).map { segment ->
                        JSONObject().apply {
                            put("remoteId", segment.remoteId)
                            put("position", segment.position.name)
                            put("startedAt", segment.startedAt)
                            put("endedAt", segment.endedAt ?: JSONObject.NULL)
                            put("updatedAt", segment.updatedAt)
                        }
                    }
                ),
            )
        }

    suspend fun applyRemote(values: List<Map<String, Any?>>) =
        db.withTransaction {
            val owner = dao.membership()
            val parsed = values.mapNotNull(::parseRemoteEvent)
            val existingByRemote =
                parsed
                    .map { it.remoteId }
                    .chunked(500)
                    .flatMap { ids -> dao.byRemoteIds(ids) }
                    .associateBy { it.remoteId }
            parsed.forEach eventLoop@{ remote ->
                val existing = existingByRemote[remote.remoteId]
                if (existing != null && existing.updatedAt > remote.updatedAt) {
                    diagnostic(
                        "event_skip_stale id=${remote.remoteId} localUpdated=${existing.updatedAt} remoteUpdated=${remote.updatedAt} localEnd=${existing.endedAt} remoteEnd=${remote.endedAt}"
                    )
                    return@eventLoop
                }
                diagnostic(
                    "event_apply id=${remote.remoteId} updated=${remote.updatedAt} end=${remote.endedAt} deleted=${remote.deletedAt} conflict=${remote.sleepConflict}"
                )
                val event =
                    BabyEvent(
                        id = existing?.id ?: 0,
                        type = remote.type,
                        detail = remote.detail,
                        startedAt = remote.startedAt,
                        endedAt = remote.endedAt,
                        sleepRecordVersion = remote.sleepRecordVersion,
                        remoteId = remote.remoteId,
                        householdId = owner?.householdId,
                        authorId = remote.authorId,
                        authorName = remote.authorName,
                        updatedAt = remote.updatedAt,
                        syncState =
                            if (remote.sleepConflict) SyncState.CONFLICT else SyncState.SYNCED,
                        deletedAt = remote.deletedAt,
                    )
                val localId =
                    if (existing == null) dao.insert(event)
                    else {
                        dao.update(event)
                        event.id
                    }
                val localByRemote = dao.segments(localId).associateBy { it.remoteId }
                remote.segments.forEach segmentLoop@{ segment ->
                    val old = localByRemote[segment.remoteId]
                    val value =
                        SleepSegment(
                            id = old?.id ?: 0,
                            eventId = localId,
                            position = segment.position,
                            startedAt = segment.startedAt,
                            endedAt = segment.endedAt,
                            remoteId = segment.remoteId,
                            updatedAt = segment.updatedAt,
                            syncState =
                                if (remote.sleepConflict) SyncState.CONFLICT else SyncState.SYNCED,
                        )
                    if (old == null) dao.insert(value) else dao.update(value)
                }
            }
        }

    private data class RemoteEvent(
        val remoteId: String,
        val type: EventType,
        val detail: String,
        val startedAt: Long,
        val endedAt: Long?,
        val authorId: String?,
        val authorName: String?,
        val updatedAt: Long,
        val deletedAt: Long?,
        val segments: List<RemoteSegment>,
        val sleepRecordVersion: Int,
        val sleepConflict: Boolean,
    )

    private data class RemoteSegment(
        val remoteId: String,
        val position: SleepPosition,
        val startedAt: Long,
        val endedAt: Long?,
        val updatedAt: Long,
    )

    private fun parseRemoteEvent(raw: Map<String, Any?>): RemoteEvent? {
        val remoteId = raw["remoteId"] as? String ?: return null
        val type =
            (raw["type"] as? String)?.let { value ->
                EventType.entries.firstOrNull { it.name == value }
            } ?: return null
        val detail = raw["detail"] as? String ?: return null
        if (parseEventDetails(type, detail) == null) return null
        val startedAt = (raw["startedAt"] as? Number)?.toLong() ?: return null
        @Suppress("UNCHECKED_CAST")
        val segments =
            (raw["segments"] as? List<Map<String, Any?>>).orEmpty().mapNotNull(::parseRemoteSegment)
        return RemoteEvent(
            remoteId,
            type,
            detail,
            startedAt,
            (raw["endedAt"] as? Number)?.toLong(),
            raw["authorId"] as? String,
            raw["authorName"] as? String,
            (raw["updatedAt"] as? Number)?.toLong() ?: 0,
            (raw["deletedAt"] as? Number)?.toLong(),
            segments,
            (raw["sleepRecordVersion"] as? Number)?.toInt() ?: 0,
            raw["sleepConflict"] == true,
        )
    }

    private fun parseRemoteSegment(raw: Map<String, Any?>): RemoteSegment? {
        val remoteId = raw["remoteId"] as? String ?: return null
        val position =
            (raw["position"] as? String)?.let { value ->
                SleepPosition.entries.firstOrNull { it.name == value }
            } ?: return null
        val startedAt = (raw["startedAt"] as? Number)?.toLong() ?: return null
        return RemoteSegment(
            remoteId,
            position,
            startedAt,
            (raw["endedAt"] as? Number)?.toLong(),
            (raw["updatedAt"] as? Number)?.toLong() ?: 0,
        )
    }
}
