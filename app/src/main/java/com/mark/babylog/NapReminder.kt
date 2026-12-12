package com.mark.babylog

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.ListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.mark.babylog.data.SyncState
import com.mark.babylog.sleep.SleepPredictor
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@Composable
internal fun NapReminderSetting() {
    val context = LocalContext.current
    val app = context.applicationContext as BabyLogApp
    var enabled by remember(app) { mutableStateOf(NapReminder.enabled(app)) }
    var denied by remember(app) { mutableStateOf(false) }
    fun setEnabled(next: Boolean) {
        enabled = next
        NapReminder.setEnabled(app, next)
        app.appScope.launch { NapReminder.refresh(app, clearWhenDisabled = !next) }
    }
    val requestPermission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            denied = !granted
            if (granted) setEnabled(true)
        }
    ListItem(
        headlineContent = { Text("Напоминания о дневном сне") },
        supportingContent = {
            Text(
                if (denied) "Разрешите уведомления BabyLog в настройках Android"
                else "Примерно за 10 минут до прогнозируемого окна сна"
            )
        },
        trailingContent = {
            Switch(
                checked = enabled,
                onCheckedChange = { next ->
                    denied = false
                    if (next && Build.VERSION.SDK_INT >= 33 && !NapReminder.hasPermission(app)) {
                        requestPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else if (
                        next && !NotificationManagerCompat.from(app).areNotificationsEnabled()
                    ) {
                        denied = true
                    } else {
                        setEnabled(next)
                    }
                },
            )
        },
    )
}

internal object NapReminder {
    private const val WORK = "next-nap-reminder"
    private const val CHANNEL = "nap_reminders"
    private const val NOTIFICATION_ID = 45
    private const val ENABLED = "enabled"
    private const val PLANNED = "planned"
    private const val FIRED = "fired"
    private const val POSTED = "posted"
    private const val MINUTE = 60_000L
    private val lock = Mutex()

    private data class Plan(val wake: String, val due: Long, val start: Long) {
        val key
            get() = "$wake:${due / MINUTE}"
    }

    private fun preferences(context: Context) =
        context.getSharedPreferences("nap_reminder", Context.MODE_PRIVATE)

    fun enabled(context: Context) = preferences(context).getBoolean(ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean(ENABLED, enabled).apply()
    }

    fun hasPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED

    private fun canNotify(context: Context): Boolean =
        hasPermission(context) && NotificationManagerCompat.from(context).areNotificationsEnabled()

    suspend fun refresh(app: BabyLogApp, clearWhenDisabled: Boolean = false) =
        lock.withLock {
            if (enabled(app) && canNotify(app))
                schedule(app, calculatePlan(app, System.currentTimeMillis()))
            else if (
                clearWhenDisabled ||
                    preferences(app).contains(PLANNED) ||
                    preferences(app).contains(POSTED)
            )
                schedule(app, null)
        }

    private suspend fun calculatePlan(app: BabyLogApp, now: Long): Plan? {
        val dao = app.database.events()
        val snapshot = dao.sleepSnapshot(now - 32L * 86_400_000)
        val timed = snapshot.filter { it.sleepRecordVersion == 1 }
        if (timed.any { it.endedAt == null && it.startedAt <= now }) return null
        val last = timed.lastOrNull() ?: return null
        val wakeAt = last.endedAt ?: return null
        if (last.syncState == SyncState.CONFLICT || wakeAt <= last.startedAt || wakeAt > now)
            return null
        val wake = "${last.remoteId}:$wakeAt"
        val profile = dao.profile()
        val forecast =
            SleepPredictor.calculate(snapshot, now, profile = profile).next ?: return null
        if (forecast.earliest <= now || forecast.adjustedForElapsed) return null
        val zone =
            profile?.rhythmZoneId?.let { runCatching { ZoneId.of(it) }.getOrNull() }
                ?: ZoneId.systemDefault()
        val hour = Instant.ofEpochMilli(forecast.expected).atZone(zone).hour
        if (hour !in 5..17) return null
        return Plan(wake, forecast.earliest - 10 * MINUTE, forecast.earliest)
    }

    private fun schedule(app: BabyLogApp, plan: Plan?) {
        val prefs = preferences(app)
        val posted = prefs.getString(POSTED, null)
        if (posted != null && posted != plan?.wake) {
            NotificationManagerCompat.from(app).cancel(NOTIFICATION_ID)
            prefs.edit().remove(POSTED).apply()
        }
        val planned = prefs.getString(PLANNED, null)
        if (plan == null || prefs.getString(FIRED, null) == plan.wake) {
            if (planned != null) {
                WorkManager.getInstance(app).cancelUniqueWork(WORK)
                prefs.edit().remove(PLANNED).apply()
            }
            return
        }
        if (planned == plan.key) return
        val work =
            OneTimeWorkRequestBuilder<NapReminderWorker>()
                .setInputData(workDataOf(PLANNED to plan.key))
                .setInitialDelay(
                    (plan.due - System.currentTimeMillis()).coerceAtLeast(0),
                    TimeUnit.MILLISECONDS,
                )
                .build()
        WorkManager.getInstance(app).enqueueUniqueWork(WORK, ExistingWorkPolicy.REPLACE, work)
        prefs.edit().putString(PLANNED, plan.key).apply()
    }

    @SuppressLint("MissingPermission")
    suspend fun deliver(app: BabyLogApp, key: String) =
        lock.withLock {
            val prefs = preferences(app)
            if (prefs.getString(PLANNED, null) != key) return@withLock
            prefs.edit().remove(PLANNED).apply()
            if (!enabled(app) || !canNotify(app)) return@withLock
            val now = System.currentTimeMillis()
            val plan = calculatePlan(app, now) ?: return@withLock
            if (key != plan.key || now < plan.due) {
                schedule(app, plan)
                return@withLock
            }
            if (now >= plan.start || prefs.getString(FIRED, null) == plan.wake || !enabled(app))
                return@withLock
            val notifications = app.getSystemService(NotificationManager::class.java)
            notifications.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    "Напоминания о дневном сне",
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
            )
            val open =
                PendingIntent.getActivity(
                    app,
                    NOTIFICATION_ID,
                    Intent(app, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            NotificationManagerCompat.from(app)
                .notify(
                    NOTIFICATION_ID,
                    NotificationCompat.Builder(app, CHANNEL)
                        .setSmallIcon(R.drawable.ic_stat_timer)
                        .setContentTitle("Приближается время дневного сна")
                        .setContentText("Скоро начнётся прогнозируемое окно сна")
                        .setContentIntent(open)
                        .setAutoCancel(true)
                        .setTimeoutAfter(plan.start - now)
                        .build(),
                )
            prefs.edit().putString(FIRED, plan.wake).putString(POSTED, plan.wake).apply()
        }
}

class NapReminderWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        inputData.getString("planned")?.let {
            NapReminder.deliver(applicationContext as BabyLogApp, it)
        }
        return Result.success()
    }
}
