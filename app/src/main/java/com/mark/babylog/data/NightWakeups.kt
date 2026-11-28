package com.mark.babylog.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "night_wakeups")
data class NightWakeups(@PrimaryKey val eveningEpochDay: Long, val count: Int)

@Dao
interface NightWakeupsDao {
    @Query("SELECT * FROM night_wakeups") fun observeAll(): Flow<List<NightWakeups>>

    @Query("SELECT * FROM night_wakeups WHERE eveningEpochDay = :eveningEpochDay")
    suspend fun forNight(eveningEpochDay: Long): NightWakeups?

    @Upsert suspend fun save(wakeups: NightWakeups)

    @Transaction
    suspend fun adjust(eveningEpochDay: Long, delta: Int) {
        require(delta in -1..1)
        val current = forNight(eveningEpochDay)
        if (current == null && delta < 0) return
        val count = ((current?.count ?: 0).toLong() + delta).coerceIn(0, Int.MAX_VALUE.toLong())
        save(NightWakeups(eveningEpochDay, count.toInt()))
    }
}
