package com.mark.babylog.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Upsert
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import org.json.JSONObject

internal const val NIGHT_WAKEUPS_COMMAND = "NIGHT_WAKEUPS_V1"

@Entity(tableName = "night_wakeups", primaryKeys = ["householdId", "eveningEpochDay"])
data class NightWakeups(
    val householdId: String,
    val eveningEpochDay: Long,
    val count: Int,
    val remoteCount: Int = 0,
    val revision: Long = 0,
    val pendingChanges: Int = 0,
)

@Dao
interface NightWakeupsDao {
    @Query(
        "SELECT * FROM night_wakeups WHERE householdId='' OR householdId=(SELECT householdId FROM family_membership WHERE singleton=1) ORDER BY householdId"
    )
    fun observeAll(): Flow<List<NightWakeups>>

    @Query("SELECT * FROM night_wakeups WHERE householdId=''")
    suspend fun localCounts(): List<NightWakeups>

    @Query(
        "SELECT * FROM night_wakeups WHERE householdId=:householdId AND eveningEpochDay=:eveningEpochDay"
    )
    suspend fun forNight(eveningEpochDay: Long, householdId: String = ""): NightWakeups?

    @Query("DELETE FROM night_wakeups WHERE householdId='' AND eveningEpochDay=:eveningEpochDay")
    suspend fun removeLocal(eveningEpochDay: Long)

    @Upsert suspend fun save(wakeups: NightWakeups)
}

internal data class RemoteNightWakeups(
    val eveningEpochDay: Long,
    val count: Int,
    val revision: Long,
) {
    companion object {
        fun parse(raw: Map<*, *>) =
            RemoteNightWakeups(
                (raw["eveningEpochDay"] as Number).toLong(),
                (raw["count"] as Number).toInt(),
                (raw["revision"] as Number).toLong(),
            )
    }
}

class NightWakeupsRepository(private val db: BabyDatabase) {
    private val nights = db.nightWakeups()
    private val events = db.events()

    suspend fun adjust(eveningEpochDay: Long, delta: Int): Boolean =
        db.withTransaction {
            require(delta in -1..1)
            val householdId = events.membership()?.householdId.orEmpty()
            val shared = householdId.isNotEmpty()
            if (shared) attachLocalCounts(householdId)
            val current = nights.forNight(eveningEpochDay, householdId)
            if (current == null && delta < 0) return@withTransaction false
            val night = current ?: NightWakeups(householdId, eveningEpochDay, 0)
            val count = (night.count.toLong() + delta).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
            if (current != null && count == night.count) return@withTransaction false
            val updated = night.copy(count = count)
            if (shared) enqueue(updated, "delta", delta) else nights.save(updated)
            shared
        }

    suspend fun attachToFamily() =
        db.withTransaction {
            events.membership()?.let { attachLocalCounts(it.householdId) }
            Unit
        }

    private suspend fun attachLocalCounts(householdId: String) {
        nights.localCounts().forEach { local ->
            val shared = nights.forNight(local.eveningEpochDay, householdId)
            val updated =
                shared?.copy(count = maxOf(shared.count, local.count))
                    ?: local.copy(householdId = householdId)
            enqueue(updated, "seedCount", local.count)
            nights.removeLocal(local.eveningEpochDay)
        }
    }

    private suspend fun enqueue(night: NightWakeups, field: String, value: Int) {
        val payload =
            JSONObject()
                .put("householdId", night.householdId)
                .put("eveningEpochDay", night.eveningEpochDay)
                .put(field, value)
        nights.save(night.copy(pendingChanges = night.pendingChanges + 1))
        events.put(
            SyncOperation(
                command = NIGHT_WAKEUPS_COMMAND,
                householdId = night.householdId,
                payload = payload.toString(),
                occurredAt = System.currentTimeMillis(),
            )
        )
    }

    internal suspend fun applyRemote(householdId: String, values: List<RemoteNightWakeups>) =
        db.withTransaction { values.forEach { merge(householdId, it, acknowledged = false) } }

    internal suspend fun acknowledge(op: SyncOperation, value: RemoteNightWakeups) =
        db.withTransaction {
            require(value.eveningEpochDay == JSONObject(op.payload).getLong("eveningEpochDay"))
            if (events.removeOperation(op.id) != 0) {
                merge(requireNotNull(op.householdId), value, acknowledged = true)
            }
        }

    private suspend fun merge(
        householdId: String,
        remote: RemoteNightWakeups,
        acknowledged: Boolean,
    ) {
        val night =
            nights.forNight(remote.eveningEpochDay, householdId)
                ?: NightWakeups(householdId, remote.eveningEpochDay, remote.count)
        val pending =
            if (acknowledged) (night.pendingChanges - 1).coerceAtLeast(0) else night.pendingChanges
        val remoteCount = if (remote.revision >= night.revision) remote.count else night.remoteCount
        nights.save(
            night.copy(
                count = if (pending == 0) remoteCount else night.count,
                remoteCount = remoteCount,
                revision = maxOf(remote.revision, night.revision),
                pendingChanges = pending,
            )
        )
    }
}
