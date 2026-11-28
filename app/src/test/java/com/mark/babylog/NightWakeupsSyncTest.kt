package com.mark.babylog

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mark.babylog.data.*
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NightWakeupsSyncTest {
    @Test
    fun legacyCountsAndOfflineChangesAreQueuedAndAcknowledgedWithoutLosingNewerFamilyCounts() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Application>()
            val db = Room.inMemoryDatabaseBuilder(context, BabyDatabase::class.java).build()
            try {
                val repo = NightWakeupsRepository(db)
                val night = 20_785L
                val otherNight = night + 1
                assertFalse(repo.adjust(night, 1))
                assertFalse(repo.adjust(otherNight, 0))
                assertTrue(db.events().pending().isEmpty())

                db.events()
                    .putMembership(
                        FamilyMembership(householdId = "family", memberId = "a", displayName = "A")
                    )
                repo.attachToFamily()
                repo.attachToFamily()
                val seeds =
                    db.events().pending().associateBy {
                        JSONObject(it.payload).getLong("eveningEpochDay")
                    }
                assertEquals(2, seeds.size)
                assertEquals(1, JSONObject(seeds.getValue(night).payload).getInt("seedCount"))
                assertEquals(0, JSONObject(seeds.getValue(otherNight).payload).getInt("seedCount"))
                assertEquals(null, db.nightWakeups().forNight(night))

                assertTrue(repo.adjust(night, 1))
                val delta = db.events().pending().single { JSONObject(it.payload).has("delta") }
                repo.applyRemote("family", listOf(RemoteNightWakeups(night, 4, 12)))
                assertEquals(2, db.nightWakeups().forNight(night, "family")?.count)
                repo.acknowledge(seeds.getValue(night), RemoteNightWakeups(night, 1, 9))
                repo.acknowledge(seeds.getValue(night), RemoteNightWakeups(night, 1, 9))
                assertEquals(2, db.nightWakeups().forNight(night, "family")?.count)
                repo.acknowledge(delta, RemoteNightWakeups(night, 3, 11))
                repo.applyRemote("family", listOf(RemoteNightWakeups(night, 2, 10)))
                assertEquals(4, db.nightWakeups().forNight(night, "family")?.count)
                assertEquals(0, db.nightWakeups().forNight(night, "family")?.pendingChanges)
                assertEquals(listOf(seeds.getValue(otherNight)), db.events().pending())

                db.events()
                    .putMembership(
                        FamilyMembership(householdId = "other", memberId = "a", displayName = "A")
                    )
                assertTrue(db.events().pending().isEmpty())
                assertEquals(null, db.nightWakeups().forNight(night, "other"))
            } finally {
                db.close()
            }
        }
}
