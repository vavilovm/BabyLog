package com.mark.babylog.sync

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.appwidget.AppWidgetManager
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.glance.GlanceId
import androidx.glance.appwidget.AppWidgetId
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.runComposition
import com.mark.babylog.BabyLogApp
import com.mark.babylog.MainActivity
import com.mark.babylog.R
import com.mark.babylog.data.*
import com.mark.babylog.reminders.RetiredReminderNotifications
import com.mark.babylog.widget.FeedingHorizontalWidget
import com.mark.babylog.widget.FeedingHorizontalWidgetReceiver
import com.mark.babylog.widget.FeedingMiniWidget
import com.mark.babylog.widget.FeedingMiniWidgetReceiver
import com.mark.babylog.widget.FeedingWidget
import com.mark.babylog.widget.FeedingWidgetReceiver
import com.mark.babylog.widget.SleepWidget
import com.mark.babylog.widget.SleepWidgetReceiver
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

@SuppressLint("RestrictedApi", "MissingPermission")
object AppSurfaceSync {
    // This channel id keeps the persistent quick-log notification out of the
    // easily hidden "silent/minimized" bucket for existing installs as well.
    private const val FEEDING_START_CHANNEL = "feeding_starts_visible"
    private const val SLEEP_CHANNEL = "sleep_quick_actions_v2"
    private const val LEGACY_NOTIFICATION_ID = 42
    private const val NOTIFICATION_ID = 43
    private const val FEEDING_START_NOTIFICATION_ID = 44
    private val refreshMutex = Mutex()

    suspend fun refresh(context: Context) =
        refreshMutex.withLock {
            supervisorScope {
                launch {
                    runCatching { refreshWidgets(context) }
                        .onFailure { Log.w("BabyLog", "Widget refresh failed", it) }
                }
                launch {
                    runCatching {
                            val lastFeed =
                                (context.applicationContext as BabyLogApp).database.events().let {
                                    it.activeSleep() ?: it.lastSleep()
                                }
                            refreshNotification(context, lastFeed)
                        }
                        .onFailure { Log.w("BabyLog", "Notification refresh failed", it) }
                }
            }
        }

    suspend fun refreshFromWidget(context: Context, id: GlanceId, widget: GlanceAppWidget) {
        runCatching { pushImmediately(context, widget, id) }
        refreshMutex.withLock {
            supervisorScope {
                launch { runCatching { refreshWidgets(context) } }
                launch {
                    val lastFeed =
                        (context.applicationContext as BabyLogApp).database.events().let {
                            it.activeSleep() ?: it.lastSleep()
                        }
                    runCatching { refreshNotification(context, lastFeed) }
                }
            }
        }
    }

    private suspend fun refreshWidgets(context: Context) = supervisorScope {
        val manager = AppWidgetManager.getInstance(context)
        val targets =
            listOf(
                FeedingWidget() to FeedingWidgetReceiver::class.java,
                SleepWidget() to SleepWidgetReceiver::class.java,
                FeedingHorizontalWidget() to FeedingHorizontalWidgetReceiver::class.java,
                FeedingMiniWidget() to FeedingMiniWidgetReceiver::class.java,
            )
        targets
            .flatMap { (widget, receiver) ->
                manager.getAppWidgetIds(ComponentName(context, receiver)).map { appWidgetId ->
                    async {
                        runCatching { pushImmediately(context, widget, AppWidgetId(appWidgetId)) }
                    }
                }
            }
            .awaitAll()
    }

    @OptIn(androidx.glance.ExperimentalGlanceApi::class)
    private suspend fun pushImmediately(context: Context, widget: GlanceAppWidget, id: GlanceId) {
        val views = widget.runComposition(context, id).first()
        AppWidgetManager.getInstance(context)
            .updateAppWidget((id as AppWidgetId).appWidgetId, views)
    }

    private suspend fun refreshNotification(context: Context, lastFeed: BabyEvent?) {
        val manager = NotificationManagerCompat.from(context)
        manager.cancel(LEGACY_NOTIFICATION_ID)
        if (
            Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
        )
            return
        manager.cancel(FEEDING_START_NOTIFICATION_ID)
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(
                NotificationChannel(
                        SLEEP_CHANNEL,
                        "Учёт сна",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    )
                    .apply {
                        setSound(null, null)
                        enableVibration(false)
                        setShowBadge(false)
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    }
            )
        val active =
            lastFeed?.takeIf {
                it.sleepRecordVersion == 1 &&
                    it.endedAt == null &&
                    it.syncState != SyncState.CONFLICT
            }
        val dao = (context.applicationContext as BabyLogApp).database.events()
        val now = System.currentTimeMillis()
        val estimate =
            if (active == null)
                com.mark.babylog.sleep.SleepPredictor.calculate(
                        dao.sleepSnapshot(now - 32L * 86_400_000),
                        now,
                        profile = dao.profile(),
                    )
                    .next
            else null
        val timeFormat = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
        fun time(value: Long) =
            java.time.Instant.ofEpochMilli(value)
                .atZone(java.time.ZoneId.systemDefault())
                .format(timeFormat)
        val summary =
            if (active != null) "Отметьте пробуждение, когда сон закончится"
            else if (estimate != null && now > estimate.latest) "Окно сна прошло · проверьте журнал"
            else
                estimate?.let { "Следующий сон ≈ ${time(it.earliest)}–${time(it.latest)}" }
                    ?: "Одно нажатие, чтобы начать сон"
        manager.notify(NOTIFICATION_ID, sleepNotification(context, lastFeed, summary, now))
    }

    internal fun sleepNotification(
        context: Context,
        lastSleep: BabyEvent?,
        summary: String,
        now: Long,
        elapsedRealtimeNow: Long = SystemClock.elapsedRealtime(),
    ): Notification {
        val current =
            lastSleep?.takeIf {
                it.sleepRecordVersion == 1 &&
                    it.deletedAt == null &&
                    it.syncState != SyncState.CONFLICT
            }
        val active = current?.takeIf { it.endedAt == null }
        val open =
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val label = if (active != null) "Проснулась" else "Начать сон"
        val command = if (active != null) "SLEEP_WAKE" else "SLEEP_START"
        val quickAction = action(context, command, 51, active?.remoteId)
        val systemAction =
            NotificationCompat.Action.Builder(0, label, quickAction)
                .setAuthenticationRequired(false)
                .setShowsUserInterface(false)
                .build()
        fun content(showAction: Boolean) =
            RemoteViews(context.packageName, R.layout.notification_sleep_compact).apply {
                if (current == null) setTextViewText(R.id.sleep_notification_timer, "Сон малыша")
                else
                    setChronometer(
                        R.id.sleep_notification_timer,
                        feedingChronometerBase(current, now, elapsedRealtimeNow),
                        if (active != null) "Спит · %s" else "Бодрствует · %s",
                        true,
                    )
                if (showAction) {
                    setTextViewText(R.id.sleep_notification_action, label)
                    setContentDescription(R.id.sleep_notification_action, label)
                    setOnClickPendingIntent(R.id.sleep_notification_action, quickAction)
                } else {
                    setViewVisibility(R.id.sleep_notification_action, View.GONE)
                }
            }
        val builder =
            NotificationCompat.Builder(context, SLEEP_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_timer)
                .setContentTitle("Учёт сна")
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setShowWhen(false)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .addAction(systemAction)
                .setCustomContentView(content(showAction = true))
                .setCustomBigContentView(content(showAction = false))
                .setStyle(NotificationCompat.DecoratedCustomViewStyle())
        val publicVersion = builder.build()
        return builder
            .setPublicVersion(publicVersion)
            .setContentTitle(if (active != null) "Малышка спит" else "Учёт сна")
            .setContentText(summary)
            .setContentIntent(open)
            .build()
    }

    private fun showFeedingStartNotification(
        context: Context,
        manager: NotificationManagerCompat,
        lastFeed: BabyEvent?,
    ) {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .createNotificationChannel(
                NotificationChannel(
                        FEEDING_START_CHANNEL,
                        "Быстрая отметка кормления",
                        NotificationManager.IMPORTANCE_DEFAULT,
                    )
                    .apply {
                        description = "Отметка завершённого кормления с экрана блокировки"
                        setSound(null, null)
                        enableVibration(false)
                        setShowBadge(false)
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    }
            )
        val open =
            PendingIntent.getActivity(
                context,
                2,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val actions = feedingStartActions()
        val summary = lastFeedSummary(lastFeed)
        val compact = feedingStartCompactNotification(context, actions, lastFeed)
        val builder =
            NotificationCompat.Builder(context, FEEDING_START_CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_timer)
                .setContentTitle("Отметить кормление")
                .setContentText(summary ?: "Одно нажатие — одна запись")
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setCustomContentView(compact)
                .setStyle(NotificationCompat.DecoratedCustomViewStyle())
        actions.forEach { builder.addAction(0, it.label, action(context, it.command, it.request)) }
        manager.notify(FEEDING_START_NOTIFICATION_ID, builder.build())
    }

    private data class CompactAction(val label: String, val command: String, val request: Int)

    private fun RemoteViews.applyCompactActions(context: Context, actions: List<CompactAction>) {
        listOf(R.id.notification_action_1, R.id.notification_action_2, R.id.notification_action_3)
            .forEachIndexed { index, id ->
                val item = actions.getOrNull(index)
                setViewVisibility(id, if (item == null) View.GONE else View.VISIBLE)
                item?.let {
                    setTextViewText(id, it.label)
                    setInt(
                        id,
                        "setBackgroundResource",
                        if (it.command == "STOP") R.drawable.notification_action_stop
                        else R.drawable.notification_action,
                    )
                    setOnClickPendingIntent(id, action(context, it.command, it.request))
                }
            }
    }

    private fun feedingStartCompactNotification(
        context: Context,
        actions: List<CompactAction>,
        lastFeed: BabyEvent?,
    ) =
        RemoteViews(context.packageName, R.layout.notification_timer_compact).apply {
            if (lastFeed == null) {
                setTextViewText(R.id.notification_chronometer, "Отметить кормление")
            } else {
                // This is deliberately the elapsed time since the last completed
                // feeding, not a timer for an active feeding.
                setChronometer(
                    R.id.notification_chronometer,
                    feedingChronometerBase(
                        lastFeed,
                        System.currentTimeMillis(),
                        SystemClock.elapsedRealtime(),
                    ),
                    null,
                    true,
                )
                setString(
                    R.id.notification_chronometer,
                    "setFormat",
                    "${lastFeedCompactLabel(lastFeed)} · %s",
                )
            }
            applyCompactActions(context, actions)
        }

    private fun feedingStartActions() =
        listOf(CompactAction("L", "FEED_LEFT", 21), CompactAction("R", "FEED_RIGHT", 22))

    private fun lastFeedSummary(
        lastFeed: BabyEvent?,
        now: Long = System.currentTimeMillis(),
    ): String? =
        lastFeed?.let {
            val elapsed = (now - (it.endedAt ?: it.startedAt)).coerceAtLeast(0)
            "${lastFeedCompactLabel(it)} · ${if(elapsed<60_000)"только что" else "${formatElapsed(elapsed)} назад"}"
        }

    private fun lastFeedCompactLabel(lastFeed: BabyEvent) =
        when (feedingKindOf(lastFeed.detail)) {
            FeedingKind.LEFT -> "L"
            FeedingKind.RIGHT -> "R"
            FeedingKind.BOTTLE -> bottleVolumeMl(lastFeed.detail)?.let { "$it мл" } ?: "Бут."
        }

    private fun formatElapsed(elapsed: Long): String {
        val minutes = elapsed / 60_000
        return when {
            minutes < 1 -> "только что"
            minutes < 60 -> "$minutes мин"
            else -> {
                val hours = minutes / 60
                val remainder = minutes % 60
                if (remainder == 0L) "$hours ч" else "$hours ч $remainder мин"
            }
        }
    }

    internal fun feedingChronometerBase(
        lastFeed: BabyEvent,
        wallClockNow: Long,
        elapsedRealtimeNow: Long,
    ): Long =
        elapsedRealtimeNow -
            (wallClockNow - (lastFeed.endedAt ?: lastFeed.startedAt)).coerceAtLeast(0)

    private fun action(context: Context, command: String, request: Int, sleepId: String? = null) =
        if (command == "FEED_BOTTLE")
            PendingIntent.getActivity(
                context,
                request,
                MainActivity.bottleIntent(context)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        else
            PendingIntent.getBroadcast(
                context,
                request,
                Intent(context, TimerActionReceiver::class.java)
                    .setAction(if (sleepId == null) command else "$command:$sleepId")
                    .putExtra("command", command)
                    .putExtra("sleepId", sleepId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
}

class TimerActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val app = context.applicationContext as BabyLogApp
                when (intent.getStringExtra("command")) {
                    "STOP" -> app.repository.stop()
                    "SLEEP_START" -> app.repository.beginSleep()
                    "SLEEP_WAKE" ->
                        app.repository.finishSleep(
                            expectedRemoteId = intent.getStringExtra("sleepId")
                        )
                }
                app.familySync.schedule()
                AppSurfaceSync.refresh(context)
            } finally {
                pending.finish()
            }
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (
            intent.action !in
                setOf(
                    Intent.ACTION_BOOT_COMPLETED,
                    Intent.ACTION_TIME_CHANGED,
                    Intent.ACTION_TIMEZONE_CHANGED,
                    Intent.ACTION_MY_PACKAGE_REPLACED,
                )
        )
            return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                RetiredReminderNotifications.cancelAll(context)
                AppSurfaceSync.refresh(context)
            } finally {
                pending.finish()
            }
        }
    }
}
