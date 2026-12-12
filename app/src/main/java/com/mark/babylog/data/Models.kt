package com.mark.babylog.data

import androidx.room.*
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

enum class EventType {
    FEEDING,
    PUMPING,
    SLEEP,
}

enum class FeedingKind {
    LEFT,
    RIGHT,
    BOTTLE,
}

enum class SleepPosition {
    LEFT,
    RIGHT,
    BACK,
    OTHER,
}

enum class SyncState {
    LOCAL_ONLY,
    PENDING,
    SYNCED,
    FAILED,
    CONFLICT,
}

fun feedingKindOf(detail: String) =
    runCatching { FeedingKind.valueOf(detail.substringBefore(':')) }
        .getOrDefault(FeedingKind.BOTTLE)

fun bottleVolumeMl(detail: String) =
    detail
        .takeIf { feedingKindOf(it) == FeedingKind.BOTTLE }
        ?.substringAfter(':', "")
        ?.toIntOrNull()

@Entity(
    tableName = "events",
    indices =
        [
            Index(value = ["remoteId"], unique = true),
            Index(value = ["deletedAt", "startedAt"]),
            Index(value = ["type", "deletedAt", "startedAt"]),
        ],
)
data class BabyEvent(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val type: EventType,
    val detail: String,
    val startedAt: Long,
    val endedAt: Long? = null,
    @ColumnInfo(defaultValue = "0") val sleepRecordVersion: Int = 0,
    val remoteId: String = UUID.randomUUID().toString(),
    val householdId: String? = null,
    val authorId: String? = null,
    val authorName: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val syncState: SyncState = SyncState.LOCAL_ONLY,
    val deletedAt: Long? = null,
)

class EventUndo
internal constructor(
    internal val householdId: String?,
    internal val before: List<BabyEvent>,
    internal val after: List<BabyEvent>,
)

internal fun BabyEvent.isActiveSleep(now: Long): Boolean =
    sleepRecordVersion == 1 &&
        endedAt == null &&
        syncState != SyncState.CONFLICT &&
        startedAt <= now

@Entity(
    tableName = "sleep_segments",
    foreignKeys =
        [
            ForeignKey(
                entity = BabyEvent::class,
                parentColumns = ["id"],
                childColumns = ["eventId"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
    indices = [Index("eventId"), Index(value = ["remoteId"], unique = true)],
)
data class SleepSegment(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val eventId: Long,
    val position: SleepPosition,
    val startedAt: Long,
    val endedAt: Long? = null,
    val remoteId: String = UUID.randomUUID().toString(),
    val updatedAt: Long = System.currentTimeMillis(),
    val syncState: SyncState = SyncState.LOCAL_ONLY,
)

@Entity(tableName = "sync_operations")
data class SyncOperation(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val command: String,
    val payload: String,
    val occurredAt: Long,
    val state: SyncState = SyncState.PENDING,
    val attempts: Int = 0,
    val error: String? = null,
    val householdId: String? = null,
)

@Entity(tableName = "family_membership")
data class FamilyMembership(
    @PrimaryKey val singleton: Int = 1,
    val householdId: String,
    val memberId: String,
    val displayName: String,
    val inviteCode: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Entity(tableName = "sync_metadata")
data class SyncMetadata(@PrimaryKey val key: String, val value: String)

@Entity(tableName = "reminders", indices = [Index(value = ["deletedAt", "createdAt"])])
data class BabyReminder(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val title: String,
    val hour: Int = 9,
    val minute: Int = 0,
    val intervalDays: Int = 1,
    val anchorEpochDay: Long,
    val enabled: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val deletedAt: Long? = null,
    val syncState: SyncState = SyncState.LOCAL_ONLY,
)

@Entity(
    tableName = "reminder_completions",
    primaryKeys = ["reminderId", "scheduledEpochDay"],
    foreignKeys =
        [
            ForeignKey(
                entity = BabyReminder::class,
                parentColumns = ["id"],
                childColumns = ["reminderId"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
    indices = [Index("reminderId"), Index(value = ["scheduledEpochDay", "deletedAt"])],
)
data class ReminderCompletion(
    val reminderId: String,
    val scheduledEpochDay: Long,
    val completedAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val deletedAt: Long? = null,
    val syncState: SyncState = SyncState.LOCAL_ONLY,
)

@Entity(tableName = "baby_profile")
data class BabyProfile(
    @PrimaryKey val id: Int = 1,
    val birthday: String,
    val dueDate: String? = null,
    val rhythmZoneId: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Dao
interface EventDao {
    @Query("SELECT * FROM baby_profile WHERE id=1") fun observeProfile(): Flow<BabyProfile?>

    @Query("SELECT * FROM baby_profile WHERE id=1") suspend fun profile(): BabyProfile?

    @Upsert suspend fun putProfile(profile: BabyProfile)

    @Query("SELECT * FROM events WHERE type='SLEEP' AND deletedAt IS NULL ORDER BY startedAt")
    fun observeRawSleep(): Flow<List<BabyEvent>>

    fun observeSleep(since: Long): Flow<List<BabyEvent>> =
        observeRawSleep().map { events ->
            SleepConflictResolver.project(events).filter {
                it.endedAt == null || it.endedAt >= since
            }
        }

    @Query("SELECT * FROM events WHERE type='SLEEP' AND deletedAt IS NULL ORDER BY startedAt")
    suspend fun rawSleepSnapshot(): List<BabyEvent>

    suspend fun sleepSnapshot(since: Long): List<BabyEvent> =
        SleepConflictResolver.project(rawSleepSnapshot()).filter {
            it.endedAt == null || it.endedAt >= since
        }

    suspend fun activeSleep(): BabyEvent? {
        val now = System.currentTimeMillis()
        return sleepSnapshot(Long.MIN_VALUE).firstOrNull { it.isActiveSleep(now) }
    }

    @Query("SELECT * FROM events WHERE deletedAt IS NULL ORDER BY startedAt DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<BabyEvent>>

    @Query(
        "SELECT * FROM events WHERE deletedAt IS NULL AND startedAt >= :startInclusive AND startedAt < :endExclusive ORDER BY startedAt"
    )
    fun observeDay(startInclusive: Long, endExclusive: Long): Flow<List<BabyEvent>>

    @Query("SELECT COUNT(*) FROM events WHERE deletedAt IS NULL")
    fun observeVisibleCount(): Flow<Int>

    @Query("SELECT * FROM events WHERE deletedAt IS NULL ORDER BY startedAt")
    suspend fun allForTest(): List<BabyEvent>

    @Query("SELECT * FROM events WHERE deletedAt IS NULL ORDER BY startedAt")
    suspend fun allForExport(): List<BabyEvent>

    @Query("SELECT * FROM events WHERE syncState='LOCAL_ONLY' ORDER BY startedAt")
    suspend fun localEventsForFamilyAttach(): List<BabyEvent>

    @Query("SELECT * FROM sleep_segments ORDER BY startedAt")
    suspend fun allSegmentsForTest(): List<SleepSegment>

    @Query(
        "SELECT * FROM events WHERE type='FEEDING' AND endedAt IS NULL AND deletedAt IS NULL ORDER BY startedAt DESC LIMIT 1"
    )
    suspend fun active(): BabyEvent?

    @Query(
        "SELECT * FROM events WHERE type='FEEDING' AND deletedAt IS NULL ORDER BY startedAt DESC LIMIT 1"
    )
    suspend fun lastFeed(): BabyEvent?

    suspend fun lastSleep(): BabyEvent? = sleepSnapshot(Long.MIN_VALUE).lastOrNull()

    @Query("SELECT * FROM events WHERE id=:id") suspend fun byId(id: Long): BabyEvent?

    @Query("SELECT * FROM events WHERE remoteId IN (:remoteIds)")
    suspend fun byRemoteIds(remoteIds: List<String>): List<BabyEvent>

    @Query("SELECT * FROM sleep_segments WHERE eventId=:eventId ORDER BY startedAt")
    suspend fun segments(eventId: Long): List<SleepSegment>

    @Insert suspend fun insert(event: BabyEvent): Long

    @Insert suspend fun insert(segment: SleepSegment): Long

    @Update suspend fun update(event: BabyEvent)

    @Update suspend fun update(segment: SleepSegment)

    @Delete suspend fun delete(event: BabyEvent)

    @Query("UPDATE events SET endedAt=:time,updatedAt=:time WHERE id=:id")
    suspend fun finish(id: Long, time: Long)

    @Query(
        "UPDATE sleep_segments SET endedAt=:time,updatedAt=:time WHERE eventId=:eventId AND endedAt IS NULL"
    )
    suspend fun finishSegment(eventId: Long, time: Long)

    @Query(
        "SELECT * FROM sync_operations WHERE state IN ('PENDING','FAILED') AND (householdId IS NULL OR householdId=(SELECT householdId FROM family_membership WHERE singleton=1)) ORDER BY occurredAt, rowid LIMIT :limit"
    )
    suspend fun pending(limit: Int = 50): List<SyncOperation>

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(operation: SyncOperation)

    @Query("DELETE FROM sync_operations WHERE id=:id") suspend fun removeOperation(id: String): Int

    @Query(
        "UPDATE sync_operations SET state='FAILED', attempts=attempts+1, error=:error WHERE id=:id"
    )
    suspend fun failOperation(id: String, error: String)

    @Query(
        "SELECT COUNT(*) FROM sync_operations WHERE state IN ('PENDING','FAILED') AND (householdId IS NULL OR householdId=(SELECT householdId FROM family_membership WHERE singleton=1))"
    )
    fun observePendingCount(): Flow<Int>

    @Query("SELECT * FROM family_membership WHERE singleton=1")
    fun observeMembership(): Flow<FamilyMembership?>

    @Query("SELECT * FROM family_membership WHERE singleton=1")
    suspend fun membership(): FamilyMembership?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun putMembership(value: FamilyMembership)

    @Query("DELETE FROM family_membership") suspend fun clearMembership()

    @Query("SELECT value FROM sync_metadata WHERE `key`=:key LIMIT 1")
    suspend fun metadata(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun putMetadata(value: SyncMetadata)

    @Query("SELECT * FROM reminders WHERE deletedAt IS NULL ORDER BY createdAt, title")
    fun observeReminders(): Flow<List<BabyReminder>>

    @Query("SELECT * FROM reminder_completions WHERE deletedAt IS NULL ORDER BY completedAt DESC")
    fun observeReminderCompletions(): Flow<List<ReminderCompletion>>

    @Query(
        "SELECT * FROM reminder_completions WHERE scheduledEpochDay=:epochDay AND deletedAt IS NULL ORDER BY completedAt DESC"
    )
    fun observeReminderCompletions(epochDay: Long): Flow<List<ReminderCompletion>>

    @Query("SELECT * FROM reminders WHERE deletedAt IS NULL ORDER BY createdAt, title")
    suspend fun reminders(): List<BabyReminder>

    @Query("SELECT * FROM reminders ORDER BY createdAt, title")
    suspend fun allRemindersForSync(): List<BabyReminder>

    @Query("SELECT * FROM reminder_completions ORDER BY completedAt")
    suspend fun allReminderCompletionsForSync(): List<ReminderCompletion>

    @Query("SELECT * FROM reminders WHERE id=:id LIMIT 1")
    suspend fun reminder(id: String): BabyReminder?

    @Query("SELECT COUNT(*) FROM reminders WHERE deletedAt IS NULL")
    suspend fun reminderCount(): Int

    @Upsert suspend fun putReminder(reminder: BabyReminder)

    @Delete suspend fun hardDeleteReminder(reminder: BabyReminder)

    @Upsert suspend fun putReminderCompletion(completion: ReminderCompletion)

    @Query(
        "DELETE FROM reminder_completions WHERE reminderId=:reminderId AND scheduledEpochDay=:epochDay"
    )
    suspend fun deleteReminderCompletion(reminderId: String, epochDay: Long)

    @Query(
        "SELECT * FROM reminder_completions WHERE reminderId=:reminderId AND scheduledEpochDay=:epochDay AND deletedAt IS NULL LIMIT 1"
    )
    suspend fun reminderCompletion(reminderId: String, epochDay: Long): ReminderCompletion?

    @Query(
        "SELECT * FROM reminder_completions WHERE reminderId=:reminderId AND scheduledEpochDay=:epochDay LIMIT 1"
    )
    suspend fun reminderCompletionIncludingDeleted(
        reminderId: String,
        epochDay: Long,
    ): ReminderCompletion?

    @Transaction
    suspend fun logFeeding(
        kind: FeedingKind,
        time: Long,
        owner: FamilyMembership? = null,
    ): BabyEvent {
        val value =
            BabyEvent(
                type = EventType.FEEDING,
                detail = kind.name,
                startedAt = time,
                endedAt = time,
                householdId = owner?.householdId,
                authorId = owner?.memberId,
                authorName = owner?.displayName,
                syncState = if (owner == null) SyncState.LOCAL_ONLY else SyncState.PENDING,
            )
        return value.copy(id = insert(value))
    }

    @Transaction
    suspend fun startSleep(
        position: SleepPosition,
        time: Long,
        owner: FamilyMembership? = null,
    ): BabyEvent {
        val value =
            BabyEvent(
                type = EventType.SLEEP,
                detail = position.name,
                startedAt = time,
                endedAt = time,
                householdId = owner?.householdId,
                authorId = owner?.memberId,
                authorName = owner?.displayName,
                syncState = if (owner == null) SyncState.LOCAL_ONLY else SyncState.PENDING,
            )
        return value.copy(id = insert(value))
    }

    @Transaction
    suspend fun logPumping(
        side: FeedingKind,
        volumeMl: Int,
        time: Long,
        owner: FamilyMembership? = null,
    ): BabyEvent {
        require(side == FeedingKind.LEFT || side == FeedingKind.RIGHT)
        require(volumeMl > 0)
        val value =
            BabyEvent(
                type = EventType.PUMPING,
                detail = "${side.name}:$volumeMl",
                startedAt = time,
                endedAt = time,
                householdId = owner?.householdId,
                authorId = owner?.memberId,
                authorName = owner?.displayName,
                syncState = if (owner == null) SyncState.LOCAL_ONLY else SyncState.PENDING,
            )
        return value.copy(id = insert(value))
    }

    @Transaction
    suspend fun logBottle(volumeMl: Int, time: Long, owner: FamilyMembership? = null): BabyEvent {
        require(volumeMl > 0)
        val value =
            BabyEvent(
                type = EventType.FEEDING,
                detail = "BOTTLE:$volumeMl",
                startedAt = time,
                endedAt = time,
                householdId = owner?.householdId,
                authorId = owner?.memberId,
                authorName = owner?.displayName,
                syncState = if (owner == null) SyncState.LOCAL_ONLY else SyncState.PENDING,
            )
        return value.copy(id = insert(value))
    }

    @Transaction
    suspend fun stopActive(time: Long): BabyEvent? {
        val current = active() ?: return null
        finish(current.id, time)
        return current.copy(endedAt = time, updatedAt = time)
    }
}

class Converters {
    @TypeConverter fun eventToString(v: EventType) = v.name

    @TypeConverter fun stringToEvent(v: String) = EventType.valueOf(v)

    @TypeConverter fun posToString(v: SleepPosition) = v.name

    @TypeConverter fun stringToPos(v: String) = SleepPosition.valueOf(v)

    @TypeConverter fun syncToString(v: SyncState) = v.name

    @TypeConverter fun stringToSync(v: String) = SyncState.valueOf(v)
}

@Database(
    entities =
        [
            BabyProfile::class,
            BabyEvent::class,
            SleepSegment::class,
            SyncOperation::class,
            FamilyMembership::class,
            SyncMetadata::class,
            BabyReminder::class,
            ReminderCompletion::class,
            NightWakeups::class,
        ],
    version = 9,
    exportSchema = true,
)
@TypeConverters(Converters::class)
abstract class BabyDatabase : RoomDatabase() {
    abstract fun events(): EventDao

    abstract fun nightWakeups(): NightWakeupsDao
}
