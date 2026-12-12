package com.mark.babylog

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshContainer
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mark.babylog.data.*
import com.mark.babylog.sleep.*
import java.time.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SleepScreen(
    vm: MainViewModel,
    initialInvite: String? = null,
    onInviteConsumed: () -> Unit = {},
    selectedTheme: ThemeMode,
    onThemeChange: (ThemeMode) -> Unit,
) {
    val profile = vm.profile.collectAsStateWithLifecycle().value
    val profileLoaded by vm.profileLoaded.collectAsStateWithLifecycle()
    val events = vm.sleepEvents.collectAsStateWithLifecycle().value
    val membership by vm.membership.collectAsStateWithLifecycle()
    val syncStatus by vm.syncStatus.collectAsStateWithLifecycle()
    val pendingCount by vm.pendingCount.collectAsStateWithLifecycle()
    val clockTick by rememberSleepClock()
    // A Room emission can arrive between ticks. Evaluate it with a fresh clock,
    // otherwise a just-started session looks future-dated until the next prediction refresh.
    val now = remember(events, clockTick) { System.currentTimeMillis() }
    val zone = rememberSleepZone()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val predictionTime = now / 60_000 * 60_000
    // Validity only changes at event boundaries, not on each clock tick.
    val validity = sessionValidityKey(events, now)
    val sessions = remember(events, validity) { SleepPredictor.validSessions(events, now) }
    // Keep the timer and start/wake controls responsive while fitting the forecast.
    var prediction by
        remember(events, zone, profile) {
            mutableStateOf(SleepPrediction(null, emptyList(), emptySet()))
        }
    LaunchedEffect(events, zone, profile, predictionTime, sessions) {
        prediction =
            withContext(Dispatchers.Default) {
                val cutoff = now - 32L * 86_400_000
                val recent = events.filter { (it.endedAt ?: Long.MAX_VALUE) >= cutoff }
                val result =
                    SleepPredictor.calculate(
                        recent,
                        now,
                        zone,
                        profile,
                        sessions.filter { (it.endedAt ?: Long.MAX_VALUE) >= cutoff },
                    )
                val ids = sessions.mapTo(hashSetOf()) { it.remoteId }
                result.copy(
                    conflicts =
                        events
                            .filter { it.sleepRecordVersion == 1 && it.remoteId !in ids }
                            .mapTo(hashSetOf()) { it.remoteId }
                )
            }
    }
    val displayNow = now / 60_000 * 60_000
    val active = sessions.firstOrNull { it.endedAt == null }
    val lastWake = sessions.lastOrNull { it.endedAt != null }?.endedAt
    var expandedChart by rememberSaveable { mutableStateOf(false) }
    var days by rememberSaveable { mutableIntStateOf(7) }
    var settings by remember { mutableStateOf(false) }
    var family by remember { mutableStateOf(initialInvite != null) }
    var editing by remember { mutableStateOf<BabyEvent?>(null) }
    var adding by remember { mutableStateOf(false) }
    val history = remember(events) { events.asReversed() }
    var chartBounds by remember { mutableStateOf<Rect?>(null) }
    var dismissChart by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val homeState = rememberLazyListState()
    val rhythmState = rememberLazyListState()
    val logState = rememberLazyListState()
    var query by rememberSaveable { mutableStateOf("") }
    var sharing by rememberSaveable { mutableStateOf(false) }
    var backup by rememberSaveable { mutableStateOf(false) }
    var earlier by remember(active?.remoteId) { mutableStateOf(false) }
    var name by remember { mutableStateOf(context.journal.getString("name", "").orEmpty()) }
    var wakeLabel by remember {
        mutableStateOf(context.journal.getString("wake", "Проснулась").orEmpty())
    }
    var noteRevision by remember { mutableIntStateOf(0) }
    var skipped by remember { mutableStateOf(context.journal.getBoolean("skip", false)) }
    val saving by vm.saving.collectAsStateWithLifecycle()
    val saveError by vm.saveError.collectAsStateWithLifecycle()
    fun closeEditor() {
        adding = false
        editing = null
    }
    fun transition(time: Long) {
        vm.logTransition(active, time) { earlier = false }
    }
    DisposableEffect(context) {
        val listener =
            android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                if (key?.startsWith("note-") == true) noteRevision++
            }
        context.journal.registerOnSharedPreferenceChangeListener(listener)
        onDispose { context.journal.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val matching =
        remember(history, query, zone, noteRevision) {
            if (query.isBlank()) history
            else
                history.filter { e ->
                    val start = Instant.ofEpochMilli(e.startedAt).atZone(zone)
                    "${start.format(dateFormat)} ${clock(e.startedAt,zone)} ${e.authorName.orEmpty()} ${context.journal.getString("note-"+e.remoteId,"")}"
                        .contains(query.trim(), ignoreCase = true)
                }
        }
    BackHandler(enabled = tab != 0) { tab = 0 }
    if (active != null && !settings && !family && (profile != null || skipped))
        NotificationPermission()
    var inviteCode by remember { mutableStateOf(initialInvite.orEmpty()) }
    val pullRefresh = rememberPullToRefreshState()
    LaunchedEffect(pullRefresh.isRefreshing) {
        if (pullRefresh.isRefreshing) {
            try {
                vm.retrySync().join()
            } finally {
                pullRefresh.endRefresh()
            }
        }
    }
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(Unit) { vm.messages.collect { snack.showSnackbar(it) } }
    LaunchedEffect(initialInvite) {
        if (initialInvite != null) {
            inviteCode = initialInvite
            family = true
            onInviteConsumed()
        }
    }
    LaunchedEffect(Unit) {
        vm.undoActions.collectLatest { (message, token) ->
            snack.currentSnackbarData?.dismiss()
            if (
                snack.showSnackbar(message, "Отменить", duration = SnackbarDuration.Long) ==
                    SnackbarResult.ActionPerformed
            )
                vm.undo(token)
        }
    }
    Scaffold(
        modifier = Modifier.dismissSleepChartOnOutsidePress(chartBounds) { dismissChart++ },
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = { JournalNav(tab) { tab = it } },
        topBar = {
            SleepAppBar(
                profile,
                today,
                membership != null,
                pendingCount,
                syncStatus,
                zone,
                vm::retrySync,
                onProfile = { settings = true },
                updateAction = { UpdateButton() },
                selectedTheme = selectedTheme,
                onThemeChange = onThemeChange,
                title =
                    when (tab) {
                        1 -> "Ритм сна"
                        2 -> "Журнал сна"
                        else -> name.ifBlank { "Сон малыша" }
                    },
                onFamily = {
                    inviteCode = ""
                    family = true
                },
                onBackup = { backup = true },
                onShare = { sharing = true },
            )
        },
    ) { padding ->
        Box(
            Modifier.fillMaxSize().padding(padding).nestedScroll(pullRefresh.nestedScrollConnection)
        ) {
            LazyColumn(
                Modifier.fillMaxSize(),
                state =
                    when (tab) {
                        1 -> rhythmState
                        2 -> logState
                        else -> homeState
                    },
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (prediction.conflicts.isNotEmpty() && tab == 0) {
                    item {
                        Card(
                            colors =
                                CardDefaults.cardColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer
                                ),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    "Нужно проверить записи сна",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                Text(
                                    "Время записей противоречит друг другу. Пока конфликт не исправлен, эти записи не учитываются в прогнозе."
                                )
                                history
                                    .filter { it.remoteId in prediction.conflicts }
                                    .forEach { event ->
                                        TextButton(onClick = { editing = event }) {
                                            Text(
                                                "Проверить: ${Instant.ofEpochMilli(event.startedAt).atZone(zone).format(dateFormat)} · ${clock(event.startedAt, zone)} — ${event.endedAt?.let { clock(it, zone) } ?: "спит"}"
                                            )
                                        }
                                    }
                            }
                        }
                    }
                }
                if (tab == 0) {
                    item {
                        SleepStatusCard(
                            active,
                            lastWake,
                            now,
                            zone,
                            { transition(System.currentTimeMillis()) },
                            { transition(System.currentTimeMillis()) },
                            { editing = it },
                            true,
                            { earlier = true },
                            !saving,
                            wakeLabel,
                        )
                    }
                    item {
                        val forecast = prediction.next
                        LaunchedEffect(lastWake, forecast, active) {
                            if (
                                active == null &&
                                    lastWake != null &&
                                    forecast != null &&
                                    now <= forecast.latest
                            )
                                withContext(Dispatchers.IO) {
                                    recordShownForecast(context, lastWake, forecast, now)
                                }
                        }
                        NextSleepCard(
                            forecast,
                            active != null,
                            displayNow,
                            zone,
                            prediction.current,
                        )
                    }
                    if (
                        active != null &&
                            prediction.current?.let { now > it.latestWake + 30 * 60_000L } == true
                    )
                        item {
                            OutlinedButton(onClick = { editing = active }) {
                                Text("Всё ещё спит? Проверить время")
                            }
                        }
                    item {
                        HorizontalDivider()
                        DayOverview(
                            sessions,
                            now,
                            zone,
                            prediction.forecast,
                            prediction.current,
                            Modifier.onGloballyPositioned { chartBounds = it.boundsInRoot() },
                            dismissChart,
                            { editing = it },
                        ) {
                            adding = true
                        }
                    }
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Недавние записи",
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            TextButton(onClick = { tab = 2 }) { Text("Все →") }
                        }
                    }
                }
                if (tab == 1) {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Местное время · ${zone.id}",
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.labelSmall,
                            )
                            SleepChartPeriod(days, onChange = { days = it })
                            IconButton(onClick = { expandedChart = true }) {
                                Icon(Icons.Outlined.Fullscreen, "На весь экран")
                            }
                        }
                        profile
                            ?.rhythmZoneId
                            ?.takeIf { it != zone.id }
                            ?.let { Text("Домашний пояс · $it") }
                    }
                    item {
                        SleepChart(
                            events,
                            prediction.forecast,
                            displayNow,
                            zone,
                            days,
                            onSelect = {},
                            onEdit = { editing = it },
                            current = prediction.current,
                            modifier =
                                Modifier.onGloballyPositioned { chartBounds = it.boundsInRoot() },
                            dismissSignal = dismissChart,
                        )
                    }
                    item { ForecastHistory(sessions, zone) }
                    item { SleepTotals(sessions, displayNow, zone) }
                    item { SleepMonth(sessions, displayNow, zone) }
                }
                if (tab == 2) {
                    item {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            TextButton(onClick = { adding = true }) { Text("+ Добавить сон") }
                            TextButton(onClick = { sharing = true }) { Text("Для ИИ / CSV") }
                        }
                        OutlinedTextField(
                            query,
                            { query = it },
                            label = { Text("Дата, время, автор или заметка") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            trailingIcon = {
                                if (query.isNotEmpty())
                                    IconButton(onClick = { query = "" }) {
                                        Icon(Icons.Outlined.Clear, "Очистить")
                                    }
                            },
                        )
                    }
                }
                if (tab != 1) {
                    val rows = if (tab == 0) history.take(3) else matching
                    if (rows.isEmpty())
                        item {
                            Text(
                                if (history.isEmpty()) "Здесь появятся записи сна"
                                else "Ничего не найдено"
                            )
                        }
                    items(rows, key = { it.remoteId }) { e ->
                        JournalRow(
                            e,
                            now,
                            zone,
                            e.remoteId in prediction.conflicts,
                            remember(e.remoteId, noteRevision) {
                                context.journal.getString("note-" + e.remoteId, "").orEmpty()
                            },
                        ) {
                            editing = e
                        }
                    }
                }
            }
            PullToRefreshContainer(
                state = pullRefresh,
                modifier = Modifier.align(Alignment.TopCenter),
            )
        }
    }
    if (settings || (profileLoaded && profile == null && !skipped && !family))
        ProfileDialog(
            profile,
            onDismiss = {
                settings = false
                skipped = true
                context.journal.edit().putBoolean("skip", true).apply()
            },
            onSave = { birth, due, rhythmZone ->
                vm.saveProfile(birth, due, rhythmZone) {
                    name = context.journal.getString("name", "").orEmpty()
                    wakeLabel = context.journal.getString("wake", "Проснулась").orEmpty()
                    settings = false
                }
            },
        )
    if (family) FamilyDialog(membership, vm, inviteCode, onDismiss = { family = false })
    if (expandedChart)
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { expandedChart = false },
            properties =
                androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.systemBarsPadding().padding(horizontal = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        SleepChartPeriod(days) { days = it }
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { expandedChart = false }) { Text("Закрыть") }
                    }
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        SleepChart(
                            events,
                            prediction.forecast,
                            displayNow,
                            zone,
                            days,
                            onSelect = {},
                            onEdit = {
                                expandedChart = false
                                editing = it
                            },
                            current = prediction.current,
                        )
                    }
                }
            }
        }
    if (sharing)
        ShareSleepDialog(events, profile, zone, { sharing = false }, { vm.shareCsv(context) })
    if (backup) BackupDialog { backup = false }
    if (earlier)
        key(active?.remoteId) {
            EarlierDialog(
                active,
                active?.startedAt ?: lastWake,
                zone,
                { earlier = false },
                ::transition,
            )
        }
    if (adding || editing != null) {
        var note by remember { mutableStateOf("") }
        val original = editing
        SleepEntryDialog(
            original,
            zone,
            ::closeEditor,
            onSave = { start, end -> vm.saveSleep(original, start, end, note) { closeEditor() } },
            onDelete = { original?.let { vm.removeSleep(it, ::closeEditor) } },
            saving = saving,
            events = events,
            onNote = { note = it },
        )
    }
    saveError?.let { message ->
        AlertDialog(
            onDismissRequest = { vm.saveError.value = null },
            title = { Text("Не удалось сохранить") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = { vm.saveError.value = null }) { Text("Понятно") }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SleepAppBar(
    profile: BabyProfile?,
    today: LocalDate,
    family: Boolean,
    pendingCount: Int,
    syncStatus: com.mark.babylog.sync.FamilySyncStatus,
    zone: ZoneId,
    onRetry: () -> Unit,
    onProfile: () -> Unit,
    updateAction: @Composable () -> Unit = {},
    selectedTheme: ThemeMode = ThemeMode.SYSTEM,
    onThemeChange: (ThemeMode) -> Unit = {},
    title: String = "Сон малыша",
    onFamily: (() -> Unit)? = null,
    onBackup: (() -> Unit)? = null,
    onShare: (() -> Unit)? = null,
) {
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var themePickerOpen by remember { mutableStateOf(false) }
    TopAppBar(
        colors =
            TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background
            ),
        title = {
            Text(
                title,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        },
        actions = {
            if (onFamily != null) {
                val state = syncDisplayState(family, pendingCount, syncStatus)
                IconButton(onClick = onFamily) {
                    Icon(
                        when (state) {
                            SyncDisplayState.FAILED -> Icons.Outlined.CloudOff
                            SyncDisplayState.PENDING,
                            SyncDisplayState.SYNCING -> Icons.Outlined.CloudUpload
                            SyncDisplayState.SYNCED -> Icons.Outlined.CloudDone
                            else -> Icons.Outlined.Group
                        },
                        "Семья · ${state.title}",
                        tint =
                            if (state == SyncDisplayState.FAILED) MaterialTheme.colorScheme.error
                            else LocalContentColor.current,
                    )
                }
            }
            com.mark.babylog.audio.SoundscapeAction()
            IconButton(onClick = { settingsOpen = true }, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Outlined.Settings, contentDescription = "Настройки")
            }
        },
    )
    if (settingsOpen)
        AlertDialog(
            onDismissRequest = { settingsOpen = false },
            title = { Text("Настройки") },
            text = {
                Column(
                    Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    TextButton(
                        onClick = {
                            settingsOpen = false
                            onProfile()
                        }
                    ) {
                        Text("Профиль малыша")
                    }
                    profile?.let { p ->
                        val age = SleepPredictor.correctedAgeDays(p, today)
                        Text(
                            "${age / 7} нед. ${age % 7} дн.${if (p.dueDate != null) " · скорректированный возраст" else ""}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    TextButton(onClick = { themePickerOpen = true }) {
                        Text("Тема · ${selectedTheme.label}")
                    }
                    HorizontalDivider()
                    SyncStatusDetails(family, pendingCount, syncStatus, zone, onRetry)
                    if (onFamily != null)
                        TextButton(
                            onClick = {
                                settingsOpen = false
                                onFamily()
                            }
                        ) {
                            Text("Семья и приглашения")
                        }
                    if (onShare != null)
                        TextButton(
                            onClick = {
                                settingsOpen = false
                                onShare()
                            }
                        ) {
                            Text("Поделиться с ИИ · Экспорт")
                        }
                    if (onBackup != null) NapReminderSetting()
                    if (onBackup != null)
                        TextButton(
                            onClick = {
                                settingsOpen = false
                                onBackup()
                            }
                        ) {
                            Text("Резервная копия сна")
                        }
                    val diagnosticContext = LocalContext.current
                    TextButton(
                        onClick = { com.mark.babylog.sync.SyncDiagnostics.share(diagnosticContext) }
                    ) {
                        Text("Поделиться диагностикой")
                    }
                    HorizontalDivider()
                    Text("Приложение", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "BabyLog ${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    updateAction()
                }
            },
            confirmButton = { TextButton(onClick = { settingsOpen = false }) { Text("Готово") } },
        )
    if (themePickerOpen)
        AlertDialog(
            onDismissRequest = { themePickerOpen = false },
            title = { Text("Тема") },
            text = {
                Column(Modifier.selectableGroup()) {
                    ThemeMode.entries.forEach { mode ->
                        Row(
                            Modifier.fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .selectable(
                                    selected = mode == selectedTheme,
                                    role = Role.RadioButton,
                                    onClick = {
                                        themePickerOpen = false
                                        onThemeChange(mode)
                                    },
                                )
                                .padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            RadioButton(selected = mode == selectedTheme, onClick = null)
                            Text(mode.label, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { themePickerOpen = false }) { Text("Отмена") } },
        )
}

/** Crossing a start/end can change validity even without a new Room emission. */
internal fun sessionValidityKey(events: List<BabyEvent>, now: Long): Int =
    events.sumOf {
        (if (it.startedAt <= now) 1 else 0) +
            (if (it.endedAt != null && it.endedAt <= now) 1 else 0)
    }

@Composable
internal fun rememberSleepClock(): State<Long> =
    produceState(System.currentTimeMillis()) {
        while (true) {
            val now = System.currentTimeMillis()
            value = now
            delay(15_000 - now % 15_000)
        }
    }

@Composable
private fun rememberSleepZone(): ZoneId {
    val context = LocalContext.current
    var zone by remember { mutableStateOf(ZoneId.systemDefault()) }
    DisposableEffect(context) {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    zone = ZoneId.systemDefault()
                }
            }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(Intent.ACTION_TIMEZONE_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        onDispose { context.unregisterReceiver(receiver) }
    }
    return zone
}
