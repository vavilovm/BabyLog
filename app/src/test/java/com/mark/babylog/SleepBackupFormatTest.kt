package com.mark.babylog

import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(application = android.app.Application::class)
class SleepBackupFormatTest {
    @Test
    fun encryptedBackupRoundTripsCompletedRecords() {
        val now = System.currentTimeMillis()
        val input = listOf(BackupSleep(now - 7_200_000, now - 3_600_000))
        val packed = encryptSleepBackup(input, "strong passphrase".toCharArray())
        assertFalse(String(packed, Charsets.ISO_8859_1).contains(input[0].start.toString()))
        assertEquals(input, decryptSleepBackup(packed, "strong passphrase".toCharArray()))
    }

    @Test
    fun rejectsWrongPasswordAndShortPasswords() {
        val now = System.currentTimeMillis()
        val packed =
            encryptSleepBackup(
                listOf(BackupSleep(now - 2000, now - 1000)),
                "long enough".toCharArray(),
            )
        assertThrows(Exception::class.java) {
            decryptSleepBackup(packed, "incorrect".toCharArray())
        }
        assertThrows(IllegalArgumentException::class.java) {
            encryptSleepBackup(emptyList(), "short".toCharArray())
        }
    }

    @Test
    fun rejectsCorruptAndOversizedData() {
        assertThrows(IllegalArgumentException::class.java) {
            decryptSleepBackup(ByteArray(40), "password".toCharArray())
        }
        assertThrows(IllegalArgumentException::class.java) {
            decryptSleepBackup(ByteArray(10 * 1024 * 1024 + 1), "password".toCharArray())
        }
    }
}
