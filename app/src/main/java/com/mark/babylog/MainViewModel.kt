package com.mark.babylog

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mark.babylog.data.*
import com.mark.babylog.sync.AppSurfaceSync
import com.mark.babylog.sync.familyResult
import java.io.File
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class UiState(val events: List<BabyEvent> = emptyList(), val totalEvents: Int = events.size) {}

data class DailyStatisticsState(
    val day: LocalDate = LocalDate.now(),
    val events: List<BabyEvent> = emptyList(),
    val loading: Boolean = true,
)

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val babyApp = app as BabyLogApp
    private val dao = babyApp.database.events()
    private val repository = babyApp.repository
    val profileLoaded = MutableStateFlow(false)
    val profile =
        dao.observeProfile()
            .onEach { profileLoaded.value = true }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val sleepEvents =
        dao.observeSleep(Long.MIN_VALUE)
            .flowOn(Dispatchers.Default)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    internal val undoActions = MutableSharedFlow<Pair<String, EventUndo>>(extraBufferCapacity = 1)
    val saving = MutableStateFlow(false)
    val saveError = MutableStateFlow<String?>(null)

    private fun change(
        message: String,
        done: () -> Unit = {},
        note: String? = null,
        block: suspend () -> EventUndo?,
    ) {
        if (!saving.compareAndSet(false, true)) return
        saveError.value = null
        viewModelScope.launch {
            try {
                familyResult { block() }
                    .onSuccess { token ->
                        if (token == null) {
                            saveError.value = "Запись уже изменилась. Проверьте журнал."
                        } else {
                            if (note != null) {
                                val key = "note-" + token.after.minOf { it.remoteId }
                                previousNote =
                                    Triple(token, key, babyApp.journal.getString(key, null))
                                babyApp.journal.edit().putString(key, note).apply()
                            }
                            done()
                            undoActions.emit(message to token)
                            launchAction { sync() }
                        }
                    }
                    .onFailure { saveError.value = it.message ?: "Не удалось сохранить запись" }
            } finally {
                saving.value = false
            }
        }
    }

    private var previousNote: Triple<EventUndo, String, String?>? = null

    internal fun undo(token: EventUndo) = launchAction {
        if (!repository.undo(token)) error("Запись изменилась. Проверьте журнал.")
        previousNote
            ?.takeIf { it.first === token }
            ?.let { babyApp.journal.edit().putString(it.second, it.third).apply() }
        sync()
    }

    fun logTransition(active: BabyEvent?, time: Long, done: () -> Unit) =
        change(if (active == null) "Сон начался" else "Сон завершён", done) {
            if (active == null) repository.beginSleep(time)
            else repository.finishSleep(time, active.remoteId)
        }

    fun saveSleep(original: BabyEvent?, start: Long, end: Long?, note: String, done: () -> Unit) =
        change("Запись сохранена", done, note) {
            if (original == null) repository.recordSleep(start, requireNotNull(end))
            else
                repository.updateEvent(
                    original.copy(startedAt = start, endedAt = end, sleepRecordVersion = 1),
                    original,
                )
        }

    fun removeSleep(event: BabyEvent, done: () -> Unit) =
        change("Запись удалена", done) { repository.deleteEvent(event) }

    fun saveProfile(birthday: String, dueDate: String?, rhythmZoneId: String, done: () -> Unit) =
        launchAction {
            repository.saveProfile(
                BabyProfile(birthday = birthday, dueDate = dueDate, rhythmZoneId = rhythmZoneId)
            )
            done()
            sync()
        }

    private val historyLimit = MutableStateFlow(100)
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val messages = _messages.asSharedFlow()
    val state =
        combine(historyLimit.flatMapLatest(dao::observeRecent), dao.observeVisibleCount()) {
                e,
                total ->
                UiState(e, totalEvents = total)
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UiState())
    private val statisticsDay = MutableStateFlow(LocalDate.now())
    val statisticsState =
        statisticsDay
            .flatMapLatest { day ->
                val zone = ZoneId.systemDefault()
                val start = day.atStartOfDay(zone).toInstant().toEpochMilli()
                val end = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
                dao.observeDay(start, end)
                    .map { DailyStatisticsState(day, it, false) }
                    .onStart { emit(DailyStatisticsState(day, loading = true)) }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), DailyStatisticsState())

    init {
        viewModelScope.launch { AppSurfaceSync.refresh(babyApp) }
    }

    val membership =
        repository.membership.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val pendingCount =
        repository.pendingCount.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), -1)
    val syncStatus = babyApp.familySync.status.asStateFlow()
    val familyMembers = babyApp.familySync.members.asStateFlow()

    fun logFeeding(kind: FeedingKind) = launchAction {
        repository.logFeeding(kind)
        sync()
    }

    fun startSleep(position: SleepPosition) = launchAction {
        repository.startSleep(position)
        sync()
    }

    fun logPumping(side: FeedingKind, volumeMl: Int) = launchAction {
        repository.logPumping(side, volumeMl)
        sync()
    }

    fun logBottle(volumeMl: Int) = launchAction {
        repository.logBottle(volumeMl)
        sync()
    }

    fun updateEvent(event: BabyEvent) = launchAction {
        repository.updateEvent(event)
        sync()
    }

    fun delete(event: BabyEvent) = launchAction {
        repository.deleteEvent(event)
        sync()
    }

    fun loadMoreHistory() {
        historyLimit.update { current ->
            minOf(current + 100, maxOf(current, state.value.totalEvents))
        }
    }

    fun selectStatisticsDay(day: LocalDate) {
        statisticsDay.value = day.coerceAtMost(LocalDate.now())
    }

    fun createFamily(name: String, onDone: (Result<String>) -> Unit) =
        viewModelScope.launch { onDone(familyResult { babyApp.familySync.createFamily(name) }) }

    fun joinFamily(code: String, name: String, onDone: (Result<Unit>) -> Unit) =
        viewModelScope.launch { onDone(familyResult { babyApp.familySync.joinFamily(code, name) }) }

    fun createInvite(onDone: (Result<String>) -> Unit) =
        viewModelScope.launch { onDone(familyResult { babyApp.familySync.createInvite() }) }

    fun retrySync() = launchAction {
        if (!babyApp.familySync.sync(forceFullPull = true)) error("Синхронизация не удалась")
        _messages.emit(
            if (dao.membership() == null) "Сохранено на устройстве · семья не подключена"
            else "Синхронизация завершена"
        )
    }

    private fun launchAction(block: suspend () -> Unit) =
        viewModelScope.launch {
            familyResult { block() }
                .onFailure { error ->
                    _messages.emit(error.message ?: "Не удалось выполнить действие")
                }
        }

    private suspend fun sync() {
        babyApp.familySync.schedule()
        AppSurfaceSync.refresh(getApplication())
    }

    private suspend fun csv(): File {
        val f = File(getApplication<Application>().cacheDir, "babylog.csv")
        val events = dao.allForExport()
        f.writeText(
            buildString {
                appendLine("type,detail,start,end,duration_minutes")
                events.forEach { e ->
                    appendLine(
                        "${e.type},${e.detail},${iso(e.startedAt)},${e.endedAt?.let(::iso).orEmpty()},${((e.endedAt?:System.currentTimeMillis())-e.startedAt)/60000}"
                    )
                }
            }
        )
        return f
    }

    fun shareCsv(context: Context) = launchAction {
        val file = withContext(Dispatchers.IO) { csv() }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        context.startActivity(
            Intent.createChooser(
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/csv"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                },
                "Экспорт истории",
            )
        )
    }

    private fun iso(t: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(t))
}
