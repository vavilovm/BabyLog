package com.mark.babylog

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.mark.babylog.sync.AppSurfaceSync
import java.io.*
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.*
import javax.crypto.spec.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val BACKUP_LIMIT = 10 * 1024 * 1024
private const val BACKUP_ITERATIONS = 210_000
private const val BACKUP_MAGIC = "BLJS"

internal data class BackupSleep(val start: Long, val end: Long)

internal fun encryptSleepBackup(
    records: List<BackupSleep>,
    password: CharArray,
    random: SecureRandom = SecureRandom(),
): ByteArray {
    require(records.size <= 100_000) { "В резервной копии слишком много записей" }
    require(password.size in 8..256) { "Пароль должен содержать от 8 до 256 символов" }
    val salt = ByteArray(16).also(random::nextBytes)
    val iv = ByteArray(12).also(random::nextBytes)
    val json =
        JSONObject()
            .put("version", 1)
            .put(
                "sleep",
                JSONArray().also { a ->
                    records.forEach {
                        a.put(JSONObject().put("start", it.start).put("end", it.end))
                    }
                },
            )
            .toString()
            .toByteArray(Charsets.UTF_8)
    val spec = PBEKeySpec(password, salt, BACKUP_ITERATIONS, 256)
    val key =
        try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            password.fill('\u0000')
        }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
    val encrypted = cipher.doFinal(json)
    key.fill(0)
    val output = ByteBuffer.allocate(4 + 1 + 4 + 16 + 12 + encrypted.size)
    output
        .put(BACKUP_MAGIC.toByteArray(Charsets.US_ASCII))
        .put(1)
        .putInt(BACKUP_ITERATIONS)
        .put(salt)
        .put(iv)
        .put(encrypted)
    return output.array().also {
        require(it.size <= BACKUP_LIMIT) { "Резервная копия слишком велика" }
    }
}

internal fun decryptSleepBackup(bytes: ByteArray, password: CharArray): List<BackupSleep> {
    require(bytes.size in 53..BACKUP_LIMIT) { "Недопустимый размер файла" }
    val input = ByteBuffer.wrap(bytes)
    val magic = ByteArray(4)
    input.get(magic)
    require(String(magic, Charsets.US_ASCII) == BACKUP_MAGIC && input.get().toInt() == 1) {
        "Неподдерживаемый формат резервной копии"
    }
    val iterations = input.int
    require(iterations in 100_000..500_000) { "Недопустимые параметры шифрования" }
    val salt = ByteArray(16)
    input.get(salt)
    val iv = ByteArray(12)
    input.get(iv)
    val encrypted = ByteArray(input.remaining())
    input.get(encrypted)
    val spec = PBEKeySpec(password, salt, iterations, 256)
    val key =
        try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
            password.fill('\u0000')
        }
    val plain =
        try {
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
                doFinal(encrypted)
            }
        } finally {
            key.fill(0)
        }
    require(plain.size <= BACKUP_LIMIT)
    val json = JSONObject(String(plain, Charsets.UTF_8))
    require(json.getInt("version") == 1)
    val array = json.getJSONArray("sleep")
    require(array.length() <= 100_000)
    return (0 until array.length()).map { i ->
        val item = array.getJSONObject(i)
        val start = item.getLong("start")
        val end = item.getLong("end")
        require(
            start in 0..System.currentTimeMillis() &&
                end > start &&
                end <= System.currentTimeMillis()
        ) {
            "Некорректное время сна"
        }
        BackupSleep(start, end)
    }
}

@Composable
internal fun BackupDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as BabyLogApp
    val scope = rememberCoroutineScope()
    var password by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<List<BackupSleep>?>(null) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var fileToWrite by remember { mutableStateOf<ByteArray?>(null) }
    val save =
        rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/octet-stream")
        ) { uri ->
            val content = fileToWrite
            fileToWrite = null
            if (uri != null && content != null)
                scope.launch {
                    runCatching {
                            withContext(Dispatchers.IO) {
                                context.contentResolver.openOutputStream(uri)?.use {
                                    it.write(content)
                                } ?: error("Не удалось записать файл")
                            }
                        }
                        .onSuccess { message = "Резервная копия сохранена" }
                        .onFailure { message = it.localizedMessage }
                    busy = false
                }
            else busy = false
        }
    val open =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null)
                scope.launch {
                    pending = null
                    runCatching {
                            withContext(Dispatchers.IO) {
                                requireNotNull(context.contentResolver.openInputStream(uri)).use {
                                    stream ->
                                    val sink = ByteArrayOutputStream()
                                    val chunk = ByteArray(8192)
                                    var total = 0
                                    while (true) {
                                        val n = stream.read(chunk)
                                        if (n < 0) break
                                        total += n
                                        require(total <= BACKUP_LIMIT) { "Файл слишком велик" }
                                        sink.write(chunk, 0, n)
                                    }
                                    decryptSleepBackup(sink.toByteArray(), password.toCharArray())
                                }
                            }
                        }
                        .onSuccess {
                            pending = it
                            message = null
                        }
                        .onFailure { message = "Не удалось открыть: пароль или файл неверны" }
                    busy = false
                }
            else busy = false
        }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Резервная копия сна") },
        text = {
            Column(
                Modifier.fillMaxWidth()
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    "В копию войдут завершённые сны без конфликтов. Сохраните пароль, без него восстановление невозможно. Профиль, кормления, заметки и семейные настройки не включаются."
                )
                Text(
                    "При восстановлении записи будут добавлены в журнал и при подключении к семье могут синхронизироваться с её участниками."
                )
                OutlinedTextField(
                    password,
                    { if (it.length <= 256) password = it },
                    label = { Text("Пароль (8–256 символов)") },
                    modifier = Modifier.fillMaxWidth(),
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                pending?.let {
                    Text(
                        "Найдено записей: ${it.size}. Импорт добавит их без перезаписи; повторы и пересечения будут пропущены."
                    )
                }
            }
        },
        confirmButton = {
            if (pending != null)
                TextButton(
                    enabled = !busy,
                    onClick = {
                        if (busy) return@TextButton
                        val records = pending.orEmpty()
                        pending = null
                        busy = true
                        scope.launch {
                            try {
                                val added =
                                    app.repository.restoreSleeps(records.map { it.start to it.end })
                                val skipped = records.size - added
                                app.familySync.schedule()
                                AppSurfaceSync.refresh(context)
                                message = "Добавлено: $added; пропущено: $skipped"
                                pending = null
                            } catch (e: Exception) {
                                message = e.localizedMessage ?: "Ошибка импорта"
                            } finally {
                                busy = false
                            }
                        }
                    },
                ) {
                    Text("Импортировать")
                }
            else
                TextButton(
                    enabled = !busy && password.length in 8..256,
                    onClick = {
                        if (busy) return@TextButton
                        scope.launch {
                            busy = true
                            runCatching {
                                    withContext(Dispatchers.IO) {
                                        val sleep =
                                            com.mark.babylog.sleep.SleepPredictor.validSessions(
                                                    app.repository.dao.sleepSnapshot(
                                                        Long.MIN_VALUE
                                                    ),
                                                    System.currentTimeMillis(),
                                                )
                                                .filter { it.endedAt != null }
                                        encryptSleepBackup(
                                            sleep.map { BackupSleep(it.startedAt, it.endedAt!!) },
                                            password.toCharArray(),
                                        )
                                    }
                                }
                                .onSuccess {
                                    fileToWrite = it
                                    save.launch("babylog-sleep.backup")
                                }
                                .onFailure {
                                    message = it.localizedMessage
                                    busy = false
                                }
                        }
                    },
                ) {
                    Text("Создать копию")
                }
        },
        dismissButton = {
            Row {
                TextButton(
                    enabled = !busy && password.length in 8..256,
                    onClick = {
                        if (busy) return@TextButton
                        busy = true
                        pending = null
                        open.launch(arrayOf("application/octet-stream", "application/*"))
                    },
                ) {
                    Text("Восстановить")
                }
                TextButton(enabled = !busy, onClick = onDismiss) { Text("Закрыть") }
            }
        },
    )
}
