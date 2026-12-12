package com.mark.babylog.sync

import android.content.Context
import android.util.Log
import androidx.work.*
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.Source
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.messaging.FirebaseMessaging
import com.mark.babylog.BabyLogApp
import com.mark.babylog.data.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import org.json.JSONObject

data class FamilySyncStatus(
    val running: Boolean = false,
    val error: String? = null,
    val lastSyncedAt: Long? = null,
)

data class FamilyMember(val id: String, val displayName: String)

class FamilySync(private val app: BabyLogApp) {
    private val preferences = app.getSharedPreferences("family_sync", Context.MODE_PRIVATE)
    val status =
        MutableStateFlow(
            FamilySyncStatus(
                lastSyncedAt = preferences.getLong("last_successful_sync", 0).takeIf { it > 0 }
            )
        )
    val members = MutableStateFlow<List<FamilyMember>>(emptyList())
    private val available
        get() = FirebaseApp.getApps(app).isNotEmpty()

    private val listeners = mutableListOf<ListenerRegistration>()
    private val dao
        get() = app.database.events()

    private val syncMutex = Mutex()
    private val revisionKey = "family_revision"

    private fun nightRevisionKey(householdId: String) = "night_wakeups_revision:$householdId"

    suspend fun createFamily(name: String): String {
        require(available) { "Добавьте app/google-services.json" }
        val uid = auth()
        val result =
            FirebaseFunctions.getInstance()
                .getHttpsCallable("createHousehold")
                .call(mapOf("displayName" to name.trim()))
                .await()
                .getData() as Map<*, *>
        val family =
            FamilyMembership(
                householdId = result["householdId"] as String,
                memberId = uid,
                displayName = name.trim(),
                inviteCode = result["inviteCode"] as? String,
            )
        dao.putMembership(family)
        dao.putMetadata(SyncMetadata(revisionKey, ""))
        app.nightWakeupsRepository.attachToFamily()
        app.repository.attachToFamily()
        app.reminderRepository.attachToFamily()
        registerCurrentToken()
        startRealtime()
        schedule()
        return family.inviteCode.orEmpty()
    }

    suspend fun joinFamily(code: String, name: String) {
        require(available) { "Добавьте app/google-services.json" }
        val uid = auth()
        val result =
            FirebaseFunctions.getInstance()
                .getHttpsCallable("joinHousehold")
                .call(mapOf("code" to code.trim().uppercase(), "displayName" to name.trim()))
                .await()
                .getData() as Map<*, *>
        dao.putMembership(
            FamilyMembership(
                householdId = result["householdId"] as String,
                memberId = uid,
                displayName = name.trim(),
            )
        )
        dao.putMetadata(SyncMetadata(revisionKey, ""))
        app.nightWakeupsRepository.attachToFamily()
        registerCurrentToken()
        pull(adoptSharedProfile = true)
        app.repository.attachToFamily()
        app.reminderRepository.attachToFamily()
        startRealtime()
        schedule()
    }

    suspend fun createInvite(): String {
        val result =
            FirebaseFunctions.getInstance()
                .getHttpsCallable("createInvite")
                .call()
                .await()
                .getData() as Map<*, *>
        val code = result["inviteCode"] as String
        dao.membership()?.let { dao.putMembership(it.copy(inviteCode = code)) }
        return code
    }

    private suspend fun auth(): String {
        val auth = FirebaseAuth.getInstance()
        if (auth.currentUser == null) auth.signInAnonymously().await()
        return requireNotNull(auth.currentUser).uid
    }

    private suspend fun registerCurrentToken() {
        val token = FirebaseMessaging.getInstance().token.await()
        val householdId = dao.membership()?.householdId ?: return
        val preferences = app.getSharedPreferences("family_sync", Context.MODE_PRIVATE)
        if (
            preferences.getString("registered_token", null) == token &&
                preferences.getString("registered_household", null) == householdId
        )
            return
        FirebaseFunctions.getInstance()
            .getHttpsCallable("registerDevice")
            .call(mapOf("token" to token))
            .await()
        preferences
            .edit()
            .putString("registered_token", token)
            .putString("registered_household", householdId)
            .apply()
    }

    fun invalidateRegisteredToken() {
        app.getSharedPreferences("family_sync", Context.MODE_PRIVATE)
            .edit()
            .remove("registered_token")
            .remove("registered_household")
            .apply()
    }

    suspend fun sync(forceFullPull: Boolean = false): Boolean =
        syncMutex.withLock {
            if (dao.membership() == null) {
                SyncDiagnostics.record("sync_skipped no_family")
                return@withLock true
            }
            if (!available) {
                SyncDiagnostics.record("sync_unavailable no_firebase")
                status.value = status.value.copy(error = "Синхронизация не настроена")
                return@withLock false
            }
            SyncDiagnostics.record("sync_start full=$forceFullPull")
            val success =
                runFamilySync(status) {
                    auth()
                    app.nightWakeupsRepository.attachToFamily()
                    while (true) {
                        val pending = dao.pending()
                        if (pending.isEmpty()) break
                        pushBatch(pending)
                    }
                    pull(forceFull = forceFullPull)
                    preferences
                        .edit()
                        .putLong("last_successful_sync", System.currentTimeMillis())
                        .apply()
                    // Token registration cannot block sleep uploads from a widget.
                    registerPushAfterSync { registerCurrentToken() }
                }
            SyncDiagnostics.record("sync_finish success=$success error=${status.value.error}")
            success
        }

    private suspend fun pushBatch(operations: List<SyncOperation>) {
        operations.forEach {
            SyncDiagnostics.record(
                "push commandId=${it.id} command=${it.command} occurredAt=${it.occurredAt}"
            )
        }
        val commands =
            operations.map { op ->
                mapOf(
                    "commandId" to op.id,
                    "command" to op.command,
                    "payload" to jsonMap(JSONObject(op.payload)),
                    "occurredAt" to op.occurredAt,
                )
            }
        pushWithLegacyFallback(
            operations,
            batch = {
                val response =
                    FirebaseFunctions.getInstance()
                        .getHttpsCallable("processCommandsV2")
                        .call(mapOf("commands" to commands))
                        .await()
                SyncDiagnostics.record("push_ack count=${operations.size}")
                val results =
                    ((response.getData() as? Map<*, *>)?.get("results") as? List<*>)
                        .orEmpty()
                        .filterIsInstance<Map<*, *>>()
                        .associateBy { it["commandId"] }
                operations.forEach { acknowledge(it, results[it.id]) }
            },
            legacy = { op ->
                SyncDiagnostics.record("push_legacy commandId=${op.id}")
                val response =
                    FirebaseFunctions.getInstance()
                        .getHttpsCallable("processCommand")
                        .call(
                            mapOf(
                                "commandId" to op.id,
                                "command" to op.command,
                                "payload" to jsonMap(JSONObject(op.payload)),
                                "occurredAt" to op.occurredAt,
                            )
                        )
                        .await()
                acknowledge(op, response.getData() as? Map<*, *>)
            },
            failed = { op, error ->
                SyncDiagnostics.record(
                    "push_failed commandId=${op.id} type=${error.javaClass.simpleName}"
                )
                dao.failOperation(op.id, error.message ?: "Ошибка синхронизации")
            },
        )
    }

    private suspend fun acknowledge(op: SyncOperation, result: Map<*, *>?) {
        if (op.command == NIGHT_WAKEUPS_COMMAND) {
            val raw = requireNotNull(result?.get("nightWakeups") as? Map<*, *>)
            app.nightWakeupsRepository.acknowledge(op, RemoteNightWakeups.parse(raw))
        } else {
            dao.removeOperation(op.id)
        }
    }

    private suspend fun pullNightWakeups(
        family: DocumentReference,
        targetRevision: Long?,
        forceFull: Boolean,
    ) {
        // Older APKs can advance the main cursor without reading wake-up counts.
        val key = nightRevisionKey(family.id)
        val cursor = if (forceFull) null else dao.metadata(key)?.toLongOrNull()
        if (cursor != null && targetRevision != null && targetRevision <= cursor) return
        val collection = family.collection("nightWakeups")
        val query =
            if (cursor != null && targetRevision != null)
                collection
                    .whereGreaterThan("revision", cursor)
                    .whereLessThanOrEqualTo("revision", targetRevision)
            else collection
        val snapshot = query.get(Source.SERVER).await()
        app.nightWakeupsRepository.applyRemote(
            family.id,
            snapshot.documents.mapNotNull { it.data?.let(RemoteNightWakeups::parse) },
        )
        dao.putMetadata(SyncMetadata(key, targetRevision?.toString().orEmpty()))
    }

    suspend fun pull(adoptSharedProfile: Boolean = false, forceFull: Boolean = false) {
        val owner = dao.membership() ?: return
        val family =
            FirebaseFirestore.getInstance().collection("households").document(owner.householdId)
        val cursor = if (forceFull) null else dao.metadata(revisionKey)?.toLongOrNull()
        val profileSnapshot =
            family.collection("profiles").document("baby").get(Source.SERVER).await()
        profileSnapshot.data?.let {
            app.repository.applyProfile(it, adoptShared = adoptSharedProfile)
        }
        val targetRevision = family.get(Source.SERVER).await().getLong("revision")
        SyncDiagnostics.record("pull cursor=$cursor target=$targetRevision")
        pullNightWakeups(family, targetRevision, forceFull)
        if (cursor != null && targetRevision != null && targetRevision <= cursor) return
        val (eventSnapshot, reminderSnapshot, completionSnapshot) =
            coroutineScope {
                suspend fun changes(collection: String) =
                    if (cursor == null || targetRevision == null)
                        family.collection(collection).get(Source.SERVER).await()
                    else
                        family
                            .collection(collection)
                            .whereGreaterThan("revision", cursor)
                            .whereLessThanOrEqualTo("revision", targetRevision)
                            .get(Source.SERVER)
                            .await()
                val events = async { changes("events") }
                val reminders = async { changes("reminders") }
                val completions = async { changes("reminderCompletions") }
                Triple(events.await(), reminders.await(), completions.await())
            }
        SyncDiagnostics.record("pull_events count=${eventSnapshot.size()}")
        app.repository.applyRemote(eventSnapshot.documents.mapNotNull { it.data })
        app.reminderRepository.applyRemoteReminders(
            reminderSnapshot.documents.mapNotNull { it.data }
        )
        app.reminderRepository.applyRemoteCompletions(
            completionSnapshot.documents.mapNotNull { it.data }
        )
        // Households created by the legacy backend have no revision field.
        // Keep them on full sync until the first command processed by v2
        // establishes a cursor.
        dao.putMetadata(SyncMetadata(revisionKey, targetRevision?.toString().orEmpty()))
        AppSurfaceSync.refresh(app)
    }

    private val listenerMutex = Mutex()

    suspend fun startRealtime() = listenerMutex.withLock { installListeners() }

    private suspend fun installListeners() {
        if (!available) return
        val owner = dao.membership() ?: return
        listeners.forEach { it.remove() }
        listeners.clear()
        val family =
            FirebaseFirestore.getInstance().collection("households").document(owner.householdId)
        val cursor = dao.metadata(revisionKey)?.toLongOrNull()
        val nightCursor = dao.metadata(nightRevisionKey(owner.householdId))?.toLongOrNull()
        fun changes(collection: String) =
            cursor?.let { family.collection(collection).whereGreaterThan("revision", it) }
                ?: family.collection(collection)
        listeners +=
            family.collection("profiles").document("baby").addSnapshotListener { snapshot, _ ->
                snapshot?.data?.let { raw ->
                    app.appScope.launch { app.repository.applyProfile(raw) }
                }
            }
        listeners +=
            changes("events").addSnapshotListener { snapshot, error ->
                if (error != null) {
                    SyncDiagnostics.record("realtime_error code=${error.code}")
                    status.value = status.value.copy(error = "Не удалось синхронизировать")
                    return@addSnapshotListener
                }
                snapshot ?: return@addSnapshotListener
                app.appScope.launch {
                    try {
                        SyncDiagnostics.record(
                            "realtime_events count=${snapshot.documentChanges.size} cache=${snapshot.metadata.isFromCache}"
                        )
                        app.repository.applyRemote(
                            snapshot.documentChanges.map { it.document.data }
                        )
                        AppSurfaceSync.refresh(app)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        SyncDiagnostics.record(
                            "realtime_apply_error type=${error.javaClass.simpleName}"
                        )
                        status.value = status.value.copy(error = "Не удалось синхронизировать")
                    }
                }
            }
        listeners +=
            changes("reminders").addSnapshotListener { snapshot, error ->
                if (error != null) {
                    SyncDiagnostics.record("realtime_error code=${error.code}")
                    status.value = status.value.copy(error = "Не удалось синхронизировать")
                    return@addSnapshotListener
                }
                snapshot ?: return@addSnapshotListener
                app.appScope.launch {
                    try {
                        app.reminderRepository.applyRemoteReminders(
                            snapshot.documentChanges.map { it.document.data }
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        SyncDiagnostics.record(
                            "realtime_apply_error type=${error.javaClass.simpleName}"
                        )
                        status.value = status.value.copy(error = "Не удалось синхронизировать")
                    }
                }
            }
        listeners +=
            changes("reminderCompletions").addSnapshotListener { snapshot, error ->
                if (error != null) {
                    SyncDiagnostics.record("realtime_error code=${error.code}")
                    status.value = status.value.copy(error = "Не удалось синхронизировать")
                    return@addSnapshotListener
                }
                snapshot ?: return@addSnapshotListener
                app.appScope.launch {
                    try {
                        app.reminderRepository.applyRemoteCompletions(
                            snapshot.documentChanges.map { it.document.data }
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        SyncDiagnostics.record(
                            "realtime_apply_error type=${error.javaClass.simpleName}"
                        )
                        status.value = status.value.copy(error = "Не удалось синхронизировать")
                    }
                }
            }
        val nights = family.collection("nightWakeups")
        listeners +=
            (nightCursor?.let { nights.whereGreaterThan("revision", it) } ?: nights)
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        SyncDiagnostics.record("realtime_night_wakeups_error code=${error.code}")
                        status.value = status.value.copy(error = "Не удалось синхронизировать")
                        return@addSnapshotListener
                    }
                    snapshot ?: return@addSnapshotListener
                    app.appScope.launch {
                        familyResult {
                                app.nightWakeupsRepository.applyRemote(
                                    owner.householdId,
                                    snapshot.documentChanges.map {
                                        RemoteNightWakeups.parse(it.document.data)
                                    },
                                )
                            }
                            .onFailure {
                                SyncDiagnostics.record(
                                    "realtime_night_wakeups_apply_error type=${it.javaClass.simpleName}"
                                )
                                status.value =
                                    status.value.copy(error = "Не удалось синхронизировать")
                            }
                    }
                }
        listeners +=
            family.collection("members").addSnapshotListener { snapshot, _ ->
                members.value =
                    snapshot
                        ?.documents
                        ?.map { FamilyMember(it.id, it.getString("displayName").orEmpty()) }
                        .orEmpty()
            }
    }

    fun onForeground() {
        app.appScope.launch {
            // A terminal Firestore listener error stops callbacks until reattached.
            startRealtime()
            sync()
        }
    }

    suspend fun syncFromQuickAction() {
        val upload = schedule()
        awaitQuickActionSync(upload) { AppSurfaceSync.refresh(app) }
    }

    fun schedule(): Job {
        // Keep a durable retry if Android stops the widget process.
        SyncWorker.enqueue(app)
        return app.appScope.launch { sync() }
    }

    private fun jsonMap(value: JSONObject): Map<String, Any?> =
        value.keys().asSequence().associateWith { key ->
            when (val v = value.get(key)) {
                is JSONObject -> jsonMap(v)
                is org.json.JSONArray ->
                    (0 until v.length()).map { i ->
                        val item = v.get(i)
                        if (item is JSONObject) jsonMap(item) else item
                    }
                JSONObject.NULL -> null
                else -> v
            }
        }
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if ((applicationContext as BabyLogApp).familySync.sync()) Result.success()
        else Result.retry()

    companion object {
        fun enqueue(context: Context) {
            val constraints =
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            // Older versions require a foreground service for expedited work.
            val request =
                OneTimeWorkRequestBuilder<SyncWorker>()
                    .apply {
                        if (android.os.Build.VERSION.SDK_INT >= 31)
                            setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    }
                    .setConstraints(constraints)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                    .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork("babylog-sync", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }

        fun periodic(context: Context) {
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(
                    "babylog-periodic-sync",
                    ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                        .setConstraints(
                            Constraints.Builder()
                                .setRequiredNetworkType(NetworkType.CONNECTED)
                                .build()
                        )
                        .build(),
                )
        }
    }
}

class BabyLogMessagingService : com.google.firebase.messaging.FirebaseMessagingService() {
    override fun onMessageReceived(message: com.google.firebase.messaging.RemoteMessage) {
        SyncWorker.enqueue(this)
    }

    override fun onDeletedMessages() {
        SyncWorker.enqueue(this)
    }

    override fun onNewToken(token: String) {
        (applicationContext as BabyLogApp).familySync.invalidateRegisteredToken()
        SyncWorker.enqueue(this)
    }
}

// Keep the receiver alive briefly while the app-scope upload runs. A slow network
// must not cancel the upload or consume the entire broadcast deadline.
internal suspend fun awaitQuickActionSync(upload: Job, refresh: suspend () -> Unit) {
    withTimeoutOrNull(5000L) {
        refresh()
        upload.join()
    }
}

internal suspend fun runFamilySync(
    status: MutableStateFlow<FamilySyncStatus>,
    now: () -> Long = System::currentTimeMillis,
    work: suspend () -> Unit,
): Boolean {
    status.value = status.value.copy(running = true, error = null)
    return try {
        // A stalled Firebase task must release the sync mutex for subsequent edits.
        withTimeoutOrNull(45_000L) { work() } ?: error("Family sync timed out")
        status.value = FamilySyncStatus(lastSyncedAt = now())
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w("BabyLog", "Family sync failed", error)
        val code =
            when (error) {
                is com.google.firebase.functions.FirebaseFunctionsException -> error.code.name
                is com.google.firebase.firestore.FirebaseFirestoreException -> error.code.name
                else -> "unknown"
            }
        SyncDiagnostics.record("sync_error type=${error.javaClass.simpleName} code=$code")
        status.value = status.value.copy(error = "Не удалось синхронизировать")
        false
    } finally {
        status.value = status.value.copy(running = false)
    }
}

internal suspend fun <T> pushWithLegacyFallback(
    operations: List<T>,
    batch: suspend () -> Unit,
    legacy: suspend (T) -> Unit,
    failed: suspend (T, Exception) -> Unit,
) {
    try {
        batch()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (batchError: Exception) {
        // Retain compatibility with the legacy endpoint during rollout.
        operations.forEach { op ->
            try {
                legacy(op)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failed(op, error)
                if (error !== batchError) error.addSuppressed(batchError)
                throw error
            }
        }
    }
}

internal suspend fun <T> familyResult(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

internal suspend fun registerPushAfterSync(register: suspend () -> Unit) {
    try {
        withTimeoutOrNull(5_000) { register() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Log.w("BabyLog", "Push registration failed; data sync already completed", error)
    }
}
