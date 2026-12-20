package com.watchai.app.ui

import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import coil.compose.AsyncImage
import com.watchai.app.R
import com.watchai.app.database.OutputCard
import com.watchai.app.database.PhotoJob
import com.watchai.app.database.WearTransfer
import com.watchai.app.database.AnswerOrigin
import com.watchai.app.gemini.AnalysisResult
import com.watchai.app.gemini.GeminiResponseParser
import com.watchai.app.graph
import com.watchai.app.mode.WatchAiTileService
import com.watchai.app.settings.AppSettings
import com.watchai.app.util.Permissions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Composable
fun WatchAiApp(permissionRevision: Int) = WatchAiTheme {
    val context = LocalContext.current
    val graph = remember(context) { context.graph }
    val settings by graph.settings.flow.collectAsState(initial = AppSettings())
    val jobs by graph.db.dao().observeJobs().collectAsState(initial = emptyList())
    val outputs by graph.db.dao().observeOutputs().collectAsState(initial = emptyList())
    val transfers by graph.db.dao().observeTransfers().collectAsState(initial = emptyList())
    val watchStatus by graph.watchSync.status.collectAsState()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val storyState = rememberSaveableStateHolder()
    var selectedJob by rememberSaveable { mutableStateOf<Long?>(null) }
    var previewUri by remember { mutableStateOf<String?>(null) }
    var permissionUpdate by remember { mutableIntStateOf(0) }
    var switching by remember { mutableStateOf(false) }
    var demoBusy by remember { mutableStateOf(false) }
    var reprocessBusy by remember { mutableStateOf(false) }
    var editBusy by remember { mutableStateOf(false) }
    var demoUris by remember { mutableStateOf<List<String>>(emptyList()) }
    val fullAccess = remember(permissionRevision, permissionUpdate) { Permissions.hasFullPhotoAccess(context) }
    val keyReady = remember(settings.apiStatus, tab) { runCatching { graph.keys.hasKey() }.getOrDefault(false) }
    LaunchedEffect(graph) {
        try { graph.watchSync.refreshStatus() }
        catch (error: Exception) {
            if (error is CancellationException) throw error
            snackbar.showSnackbar(error.message ?: "Не удалось проверить часы")
        }
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionUpdate++
        scope.launch {
            snackbar.showSnackbar(
                if (Permissions.hasFullPhotoAccess(context)) "Доступ к фотографиям предоставлен. Можно включить Watch AI."
                else "Для автоматического обнаружения выберите доступ ко всем фотографиям в настройках Android."
            )
        }
    }
    fun requestPermissions() {
        val list = mutableListOf(Manifest.permission.READ_MEDIA_IMAGES)
        if (Build.VERSION.SDK_INT >= 34) list += Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        list += Manifest.permission.POST_NOTIFICATIONS
        permissionLauncher.launch(list.toTypedArray())
    }
    fun message(value: String) { scope.launch { snackbar.showSnackbar(value) } }
    fun checkWatch() { scope.launch {
        try { graph.watchSync.refreshStatus() }
        catch (error: Exception) {
            if (error is CancellationException) throw error
            snackbar.showSnackbar(error.message ?: "Не удалось проверить часы")
        }
    } }
    fun retryTransfers() { scope.launch {
        try {
            graph.watchSync.retryPending()
            snackbar.showSnackbar(if (settings.directWatchSync) "Передача ожидающих карточек запланирована" else "Включите прямую передачу в настройках")
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            snackbar.showSnackbar(error.message ?: "Не удалось повторить передачу")
        }
    } }
    fun toggleMode(enabled: Boolean) {
        if (switching) return
        if (enabled && !Permissions.hasFullPhotoAccess(context)) {
            requestPermissions()
            return
        }
        switching = true
        scope.launch {
            try {
                if (!graph.mode.setEnabled(enabled)) {
                    tab = 2
                    snackbar.showSnackbar("Сохраните Gemini API key и предоставьте доступ ко всем фотографиям.")
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                snackbar.showSnackbar(error.message ?: "Не удалось переключить режим")
            } finally { switching = false }
        }
    }
    fun createDemo() {
        if (demoBusy) return
        demoBusy = true
        scope.launch {
            try {
                demoUris = graph.queue.createDemo()
                demoUris.firstOrNull()?.let { previewUri = it }
                snackbar.showSnackbar("Пример сохранён в альбом Watch AI. Запросов к Gemini не было.")
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                snackbar.showSnackbar(error.message ?: "Не удалось создать пример")
            } finally { demoBusy = false }
        }
    }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            Surface(tonalElevation = 4.dp) {
                Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    listOf(0 to "Главная", 1 to "История", 3 to "Рассказ", 2 to "Настройки").forEach { (index, label) ->
                        TextButton(onClick = { tab = index; selectedJob = null }, modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 4.dp)) {
                            Text(label, color = if (index == tab) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                fontWeight = if (index == tab) FontWeight.Bold else FontWeight.Normal,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            val job = jobs.firstOrNull { it.id == selectedJob }
            if (selectedJob != null && job != null) {
                JobDetail(job, outputs.filter { it.jobId == job.id }, transfers.filter { it.jobId == job.id }, onRetryTransfer = ::retryTransfers,
                    modeEnabled = settings.enabled, currentModel = settings.model, accurate = settings.accurate, reprocessBusy = reprocessBusy,
                    editBusy = editBusy, onSaveEdited = { corrected ->
                        if (!editBusy) {
                            editBusy = true
                            scope.launch {
                                try {
                                    selectedJob = graph.queue.saveEditedAnswer(job.id, corrected)
                                    tab = 1
                                    snackbar.showSnackbar("Исправленный ответ сохраняется локально. Gemini не используется.")
                                } catch (error: Exception) {
                                    if (error is CancellationException) throw error
                                    snackbar.showSnackbar(error.message ?: "Не удалось сохранить исправления")
                                } finally { editBusy = false }
                            }
                        }
                    },
                    onBack = { selectedJob = null }, onPreview = { previewUri = it },
                    onReprocess = {
                        if (!reprocessBusy) {
                            reprocessBusy = true
                            scope.launch {
                                try {
                                    selectedJob = graph.queue.reprocess(job.id)
                                    tab = 1
                                    snackbar.showSnackbar("Новое решение поставлено в очередь. Прежние карточки сохранятся до успешной замены.")
                                } catch (error: Exception) {
                                    if (error is CancellationException) throw error
                                    snackbar.showSnackbar(error.message ?: "Не удалось начать новое решение")
                                } finally { reprocessBusy = false }
                            }
                        }
                    },
                    onRetry = {
                        scope.launch {
                            try {
                                graph.queue.retry(job.id)
                                snackbar.showSnackbar(if (job.answerOrigin == AnswerOrigin.MANUAL) "Исправления снова сохраняются локально"
                                    else if (settings.enabled) "Задание возвращено в очередь" else "Задание ожидает включения режима Watch AI")
                            } catch (error: Exception) {
                                if (error is CancellationException) throw error
                                snackbar.showSnackbar(error.message ?: "Не удалось повторить задание")
                            }
                        }
                    })
            } else when (tab) {
                0 -> HomeScreen(settings, jobs, outputs, fullAccess, keyReady, switching, demoBusy,
                    demoUris.firstOrNull() ?: outputs.firstOrNull()?.uri,
                    watchMessage = watchStatus.message, watchConnected = watchStatus.connected,
                    watchName = watchStatus.watchName, transfers = transfers,
                    onCheckWatch = ::checkWatch, onRetryTransfers = ::retryTransfers,
                    onToggle = ::toggleMode, onSettings = { tab = 2 }, onPermissions = ::requestPermissions,
                    onAddTile = { addTile(context, ::message) }, onDemo = ::createDemo,
                    onPreview = { previewUri = it }, onOpenJob = { selectedJob = it })
                1 -> HistoryScreen(jobs, onOpen = { selectedJob = it })
                3 -> storyState.SaveableStateProvider("english-story") {
                    StoryScreen(keyReady = keyReady, onOpenSettings = { tab = 2 }, onGenerate = graph.stories::generate,
                        onSendWords = { graph.watchStories.publishVocabulary(it) },
                        onReadWatchWords = { graph.watchStories.readVocabulary()?.words })
                }
                else -> SettingsScreen(settings, fullAccess, switching, onToggle = ::toggleMode,
                    onPermissions = ::requestPermissions, onMessage = ::message, onDemo = ::createDemo, demoBusy = demoBusy)
            }
        }
    }
    previewUri?.let { uri ->
        Dialog(onDismissRequest = { previewUri = null }) {
            Surface(shape = RoundedCornerShape(24.dp)) {
                Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("На круглом дисплее", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(16.dp))
                    AsyncImage(model = uri, contentDescription = "Предпросмотр карточки на круглом дисплее часов",
                        modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(CircleShape), contentScale = ContentScale.Fit)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(onClick = { openImage(context, uri, ::message) }) { Text("Открыть в галерее") }
                        TextButton(onClick = { previewUri = null }) { Text("Готово") }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeScreen(
    settings: AppSettings, jobs: List<PhotoJob>, outputs: List<OutputCard>, fullAccess: Boolean, keyReady: Boolean,
    switching: Boolean, demoBusy: Boolean, preview: String?, onToggle: (Boolean) -> Unit,
    onSettings: () -> Unit, onPermissions: () -> Unit, onAddTile: () -> Unit, onDemo: () -> Unit,
    onPreview: (String) -> Unit, onOpenJob: (Long) -> Unit,
    watchMessage: String, watchConnected: Boolean, watchName: String?, transfers: List<WearTransfer>,
    onCheckWatch: () -> Unit, onRetryTransfers: () -> Unit,
) {
    val active = jobs.firstOrNull { it.status in setOf("SENDING", "ANALYZING", "RENDERING") }
    val latest = jobs.firstOrNull()
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { ScreenTitle("Watch AI", "Задания с фотографии — карточки для часов") }
        item {
            Panel {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(if (settings.enabled) "Watch AI включён" else "Включить Watch AI", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                        Text(if (settings.enabled) "Новые фотографии камеры попадут в очередь" else "Фотографии не отправляются в Gemini",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (switching) CircularProgressIndicator(Modifier.size(28.dp))
                    else Switch(checked = settings.enabled, onCheckedChange = onToggle)
                }
                Spacer(Modifier.height(14.dp))
                Text(if (active == null) {
                    if (settings.enabled) "Ожидание новой фотографии" else "Мониторинг выключен"
                } else "Сейчас: ${statusLabel(active.status)}", color = MaterialTheme.colorScheme.primary)
                Text("Gemini: ${settings.apiStatus}", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (settings.enabled) Text("Включено ${dateLabel(settings.sessionStartedAt)}", style = MaterialTheme.typography.bodySmall)
            }
        }
        if (!fullAccess) item {
            Panel {
                Text("Разрешите доступ ко всем фото", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("Частичный доступ Android 14–16 открывает только выбранные снимки. Чтобы замечать новые фотографии Samsung Camera автоматически, Watch AI нужен доступ ко всем фотографиям.")
                Button(onClick = onPermissions, modifier = Modifier.fillMaxWidth()) { Text("Предоставить доступ") }
            }
        }
        if (!keyReady) item {
            Panel {
                Text("Подключите Gemini", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("Один раз введите свой API-ключ Google AI Studio в настройках. Снимки отправляются только после включения Watch AI.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = onSettings, modifier = Modifier.fillMaxWidth()) { Text("Ввести API-ключ") }
            }
        }
        item {
            Panel {
                Text("Передача на часы", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(if (!settings.directWatchSync) "Прямая передача выключена" else watchMessage,
                    color = if (watchConnected && settings.directWatchSync) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                watchName?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                val pending = transfers.count { it.status != "DELIVERED" }
                val delivered = transfers.count { it.status == "DELIVERED" }
                Text("Наборов подтверждено: $delivered · ожидают: $pending", style = MaterialTheme.typography.bodySmall)
                transfers.firstOrNull()?.let { transfer ->
                    Text("Последний набор: ${transferStatusLabel(transfer.status)}", style = MaterialTheme.typography.bodySmall)
                    transfer.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
                Text("Установите Watch AI на Galaxy Watch 8 один раз. Карточки читаются в Watch AI на часах; ожидать синхронизацию Галереи Samsung не требуется.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = onCheckWatch, modifier = Modifier.fillMaxWidth()) { Text("Проверить часы") }
                OutlinedButton(onClick = onRetryTransfers, enabled = settings.directWatchSync, modifier = Modifier.fillMaxWidth()) { Text("Повторить передачу") }
            }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatTile(jobs.count { it.status == "DONE" }.toString(), "фото готово", Modifier.weight(1f))
                StatTile(outputs.size.toString(), "карточек", Modifier.weight(1f))
                StatTile(jobs.count { it.status in setOf("QUEUED", "PAUSED", "SENDING", "ANALYZING", "RENDERING") }.toString(), "в очереди", Modifier.weight(1f))
            }
        }
        latest?.let { job -> item {
            Panel(onClick = { onOpenJob(job.id) }) {
                Text("Последняя фотография", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(10.dp))
                JobSummary(job)
            }
        } }
        item {
            Panel {
                Text("Два действия после настройки", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text("1. Включите плитку Watch AI в шторке.\n2. Сфотографируйте задание Samsung Camera.")
                Text("Карточки сохранятся в Pictures/Watch AI и автоматически отправятся в Watch AI на часах, если прямая передача включена. Альбом Samsung остаётся дополнительным способом просмотра.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = onAddTile, modifier = Modifier.fillMaxWidth()) { Text("Добавить кнопку в шторку") }
                TextButton(onClick = onSettings) { Text("Открыть настройки") }
            }
        }
        item {
            Panel {
                Text("Проверка оформления", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                preview?.let { uri ->
                    AsyncImage(model = uri, contentDescription = "Последняя карточка",
                        modifier = Modifier.fillMaxWidth().aspectRatio(1f).padding(12.dp).clip(CircleShape).clickable { onPreview(uri) },
                        contentScale = ContentScale.Fit)
                }
                Text("Создайте пример локально. API-ключ и подключение к интернету не нужны.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = onDemo, enabled = !demoBusy, modifier = Modifier.fillMaxWidth()) {
                    Text(if (demoBusy) "Создаём пример…" else "Создать пример")
                }
            }
        }
        item {
            InfoNote("Android может отложить обнаружение при Doze или после завершения процесса. Watch AI восстанавливает пропущенные события активной сессии; периодическая проверка запускается системой примерно от 15 минут, иногда позже. После принудительной остановки откройте приложение снова.")
            Spacer(Modifier.height(12.dp))
        }
    }
}

@Composable
private fun HistoryScreen(jobs: List<PhotoJob>, onOpen: (Long) -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { ScreenTitle("История", "Фото, ответы и сохранённые карточки") }
        if (jobs.isEmpty()) item {
            Panel {
                Text("Здесь появятся ваши задания", style = MaterialTheme.typography.titleLarge)
                Text("Сохраните API-ключ, включите Watch AI и сделайте новый снимок. Старые фотографии не обрабатываются.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        items(jobs, key = { it.id }) { job -> Panel(onClick = { onOpen(job.id) }) { JobSummary(job) } }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
private fun JobSummary(job: PhotoJob) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        AsyncImage(model = job.uri, contentDescription = "Исходная фотография",
            modifier = Modifier.size(72.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceVariant), contentScale = ContentScale.Crop)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(job.displayName, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
            Text(statusLabel(job.status), color = if (job.status == "ERROR") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodyMedium)
            if (job.answerOrigin == AnswerOrigin.MANUAL) Text("Исправлено вручную", style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary)
            Text(dateLabel(job.createdAt), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    job.error?.takeIf { it.isNotBlank() }?.let {
        Spacer(Modifier.height(8.dp))
        Text(it, color = if (job.status == "ERROR") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun JobDetail(job: PhotoJob, outputs: List<OutputCard>, transfers: List<WearTransfer>, onRetryTransfer: () -> Unit,
    modeEnabled: Boolean, currentModel: String, accurate: Boolean, reprocessBusy: Boolean,
    editBusy: Boolean, onSaveEdited: (AnalysisResult) -> Unit,
    onBack: () -> Unit, onRetry: () -> Unit, onReprocess: () -> Unit, onPreview: (String) -> Unit) {
    val answers = remember(job.resultJson) { readableAnswers(job.resultJson) }
    val editableResult = remember(job.resultJson) { job.resultJson?.let { runCatching { GeminiResponseParser.parse(it) }.getOrNull() } }
    var confirmReprocess by remember(job.id) { mutableStateOf(false) }
    var editing by rememberSaveable(job.id) { mutableStateOf(false) }
    if (editing && editableResult != null) {
        AnswerEditor(job.id, editableResult, busy = editBusy, onCancel = { editing = false }, onSave = onSaveEdited)
        return
    }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
                TextButton(onClick = onBack) { Text("← К истории") }
                Text(job.displayName, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("${statusLabel(job.status)} · ${dateLabel(job.createdAt)}", color = MaterialTheme.colorScheme.primary)
                if (job.answerOrigin == AnswerOrigin.MANUAL) Text("Исправлено вручную", color = MaterialTheme.colorScheme.primary,
                    style = MaterialTheme.typography.titleSmall)
            }
        }
        item {
            Panel {
                AsyncImage(model = job.uri, contentDescription = "Исходная фотография задания", modifier = Modifier.fillMaxWidth().height(280.dp), contentScale = ContentScale.Fit)
                Text("Исходный снимок", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                job.error?.let { Text(it, color = if (job.status == "ERROR") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant) }
                if (job.status in setOf("ERROR", "PAUSED")) {
                    Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text("Повторить обработку") }
                }
                if (job.status in setOf("DONE", "SKIPPED") && job.volume != "local" && job.uri.isNotBlank()) {
                    OutlinedButton(onClick = { confirmReprocess = true }, enabled = !reprocessBusy, modifier = Modifier.fillMaxWidth()) {
                        Text(if (reprocessBusy) "Подготавливаем…" else "Решить заново")
                    }
                    Text("Повторно анализирует исходный снимок с текущими настройками Gemini. Предыдущий комплект останется до успешного создания нового.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (job.status == "DONE" && job.volume != "local" && job.uri.isNotBlank() && editableResult?.hasTasks == true) {
                    Button(onClick = { editing = true }, enabled = !editBusy, modifier = Modifier.fillMaxWidth()) { Text("Исправить ответ") }
                    Text("Отредактируйте ответы сами. Это локальная операция без Gemini, интернета и включения режима Watch AI.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (job.replacesJobId != null && job.status != "DONE") Text("Это новое решение исходного снимка. Прежний комплект ещё сохранён.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }
        if (outputs.isNotEmpty()) item {
            Panel {
                Text("Передача на часы", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                if (transfers.isEmpty()) Text("Набор ещё не отправлялся. В настройках можно включить прямую передачу и отправить все сохранённые карточки.")
                transfers.forEach { transfer ->
                    Text(transferStatusLabel(transfer.status), color = if (transfer.status == "ERROR") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    transfer.watchName?.let { Text("Часы: $it", style = MaterialTheme.typography.bodySmall) }
                    if (transfer.status == "DELIVERED") Text("Подтверждено часами: ${dateLabel(transfer.deliveredAt ?: transfer.updatedAt)}", style = MaterialTheme.typography.bodySmall)
                    transfer.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
                if (transfers.any { it.status != "DELIVERED" }) OutlinedButton(onClick = onRetryTransfer, modifier = Modifier.fillMaxWidth()) { Text("Повторить передачу") }
            }
        }
        items(answers) { answer ->
            Panel {
                if (answer.subject.isNotBlank()) Text(answer.subject, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                Text(answer.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(answer.answer)
                if (answer.important.isNotBlank()) {
                    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = RoundedCornerShape(12.dp)) {
                        Text(answer.important, modifier = Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                }
                if (answer.confidence != "high") Text("Есть неуверенность распознавания или решения. Проверьте исходный снимок.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
        if (outputs.isNotEmpty()) item {
            Text("Карточки · ${outputs.size}", modifier = Modifier.padding(horizontal = 20.dp), style = MaterialTheme.typography.titleLarge)
        }
        items(outputs.sortedBy { it.ordinal }, key = { it.id }) { card ->
            Panel(onClick = { onPreview(card.uri) }) {
                AsyncImage(model = card.uri, contentDescription = card.title, modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(CircleShape), contentScale = ContentScale.Fit)
                Text("${card.ordinal} · ${card.title}", style = MaterialTheme.typography.titleSmall)
                Text(card.displayName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
    if (confirmReprocess) AlertDialog(onDismissRequest = { confirmReprocess = false },
        title = { Text("Решить задание заново?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Исходная фотография снова будет отправлена в Gemini. Модель: $currentModel; режим: ${if (accurate) "точный" else "быстрый"}.")
                Text("Прежний комплект карточек сохранится до успешного создания нового. После успеха старые PNG и комплект на часах будут заменены; исходная фотография сохранится.")
                if (!modeEnabled) Text("Сначала включите режим Watch AI на главной.", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = { TextButton(onClick = { confirmReprocess = false; onReprocess() }, enabled = modeEnabled && !reprocessBusy) { Text("Отправить и решить") } },
        dismissButton = { TextButton(onClick = { confirmReprocess = false }) { Text("Отмена") } })
}

@Composable
private fun SettingsScreen(
    settings: AppSettings, fullAccess: Boolean, switching: Boolean, onToggle: (Boolean) -> Unit,
    onPermissions: () -> Unit, onMessage: (String) -> Unit, onDemo: () -> Unit, demoBusy: Boolean,
) {
    val context = LocalContext.current
    val graph = remember(context) { context.graph }
    val scope = rememberCoroutineScope()
    var key by remember { mutableStateOf(runCatching { graph.keys.read() }.getOrDefault("")) }
    var showKey by remember { mutableStateOf(false) }
    var keySaved by remember { mutableStateOf(true) }
    var checking by remember { mutableStateOf(false) }
    var customModel by remember(settings.model) { mutableStateOf(settings.model) }
    var folders by remember(settings.otherFolders) { mutableStateOf(settings.otherFolders) }
    var maxCards by remember(settings.maxCards) { mutableStateOf(settings.maxCards.toString()) }
    var clearDialog by remember { mutableStateOf(false) }
    var deleteOutputs by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var resending by remember { mutableStateOf(false) }
    fun update(transform: (AppSettings) -> AppSettings) {
        scope.launch {
            try { graph.settings.update(transform) }
            catch (error: Exception) {
                if (error is CancellationException) throw error
                onMessage(error.message ?: "Не удалось сохранить настройки")
            }
        }
    }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { ScreenTitle("Настройки", "Подключение, источники и синхронизация") }
        item {
            Panel {
                Text("Gemini API", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("Фото отправляются напрямую в Google только во включённом режиме. Ключ хранится в зашифрованном виде с Android Keystore.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(value = key, onValueChange = { key = it; keySaved = false }, modifier = Modifier.fillMaxWidth(),
                    label = { Text("Gemini API key") }, singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = { TextButton(onClick = { showKey = !showKey }) { Text(if (showKey) "Скрыть" else "Вид") } })
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        try {
                            graph.keys.save(key.trim())
                            key = key.trim()
                            keySaved = true
                            if (key.isBlank() && settings.enabled) onToggle(false)
                            update { it.copy(apiStatus = if (key.isBlank()) "Ключ не задан" else "Не проверен") }
                            onMessage(if (key.isBlank()) "API-ключ удалён" else "API-ключ сохранён")
                        } catch (error: Exception) { onMessage(error.message ?: "Не удалось сохранить ключ") }
                    }, modifier = Modifier.weight(1f), enabled = !keySaved) { Text("Сохранить") }
                    OutlinedButton(onClick = {
                        try {
                            graph.keys.save("")
                            key = ""
                            keySaved = true
                            if (settings.enabled) onToggle(false)
                            update { it.copy(apiStatus = "Ключ не задан") }
                            onMessage("API-ключ удалён")
                        } catch (error: Exception) { onMessage(error.message ?: "Не удалось удалить ключ") }
                    }, enabled = key.isNotEmpty()) { Text("Удалить") }
                }
                OutlinedButton(onClick = {
                    checking = true
                    scope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) { graph.gemini.testConnection(key.trim(), settings.model) }
                            graph.settings.update { it.copy(apiStatus = result) }
                            onMessage(result)
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            val reason = error.message ?: "Не удалось проверить Gemini API"
                            graph.settings.update { it.copy(apiStatus = reason) }
                            onMessage(reason)
                        } finally { checking = false }
                    }
                }, modifier = Modifier.fillMaxWidth(), enabled = keySaved && key.isNotBlank() && !checking) {
                    Text(if (checking) "Проверяем подключение…" else "Проверить ключ и модель")
                }
                Text("Статус: ${settings.apiStatus}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                TextButton(onClick = { openUrl(context, "https://aistudio.google.com/app/apikey", onMessage) }) { Text("Получить ключ в Google AI Studio ↗") }
            }
        }
        item {
            Panel {
                Text("Модель и качество", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("Быстрая модель по умолчанию: gemini-3.5-flash-lite. Доступность моделей зависит от вашего проекта и региона.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = { update { it.copy(accurate = true) } }, modifier = Modifier.fillMaxWidth()) {
                    Text("Точнее: выбранная модель")
                }
                OutlinedButton(onClick = { update { it.copy(model = "gemini-3.5-flash-lite", accurate = false, apiStatus = "Модель не проверена") } }, modifier = Modifier.fillMaxWidth()) {
                    Text("Быстрее: Gemini 3.5 Flash-Lite")
                }
                listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-3.6-flash", "gemini-2.5-flash", "gemini-2.5-pro").forEach { model ->
                    TextButton(onClick = { update { it.copy(model = model, apiStatus = "Модель не проверена") } }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (settings.model == model) "● $model" else "○ $model", modifier = Modifier.fillMaxWidth())
                    }
                }
                OutlinedTextField(value = customModel, onValueChange = { customModel = it }, label = { Text("ID модели вручную") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = { update { it.copy(model = customModel.trim().removePrefix("models/"), apiStatus = "Модель не проверена") } },
                    enabled = customModel.isNotBlank() && customModel != settings.model) { Text("Применить модель") }
                ToggleRow("Точный режим", "Два этапа: чтение всех пунктов, затем решение и сверка с фотографией. Больше времени и расхода квоты.", settings.accurate) { value -> update { it.copy(accurate = value) } }
                Text(if (settings.accurate) "Выбран точный режим" else "Выбран быстрый режим", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }
        item {
            Panel {
                Text("Автоматическая обработка", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                ToggleRow("Режим Watch AI", "В выключенном режиме новые фото не отправляются, очередь ожидает включения.", settings.enabled, !switching, onToggle)
                ToggleRow("Фотографии камеры", "Новые снимки в DCIM/Camera, включая Samsung Camera.", settings.camera) { value -> update { it.copy(camera = value) } }
                ToggleRow("Скриншоты", "Новые изображения в папках Screenshots.", settings.screenshots) { value -> update { it.copy(screenshots = value) } }
                OutlinedTextField(value = folders, onValueChange = { folders = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Дополнительные папки") },
                    placeholder = { Text("DCIM/School; Pictures/Tasks") }, minLines = 2,
                    supportingText = { Text("Пути относительно общего хранилища, через точку с запятой. Pictures/Watch AI всегда исключена.") })
                OutlinedButton(onClick = { update { it.copy(otherFolders = folders.trim()) }; onMessage("Источники сохранены") }, enabled = folders != settings.otherFolders) { Text("Сохранить папки") }
                ToggleRow("Мобильный интернет", "При выключении обработка ждёт сеть без тарификации, например Wi-Fi.", settings.mobileData) { value -> update { it.copy(mobileData = value) } }
                ToggleRow("Отменять текущий запрос при выключении", "Включено: запрос прерывается. Выключено: уже отправленный запрос и его карточки завершаются, новые запросы не запускаются.", settings.cancelRunningOnDisable) { value -> update { it.copy(cancelRunningOnDisable = value) } }
                ToggleRow("Уведомления", "Сообщать о созданных карточках и состоянии режима, если Android разрешил уведомления.", settings.notifications) { value -> update { it.copy(notifications = value) } }
                OutlinedTextField(value = maxCards, onValueChange = { maxCards = it.filter(Char::isDigit).take(3) },
                    modifier = Modifier.fillMaxWidth(), label = { Text("Максимум карточек с одного фото") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), supportingText = { Text("От 1 до 100. Если полный ответ не помещается в лимит, будет показана ошибка вместо обрезания.") })
                val parsedLimit = maxCards.toIntOrNull()
                OutlinedButton(onClick = { parsedLimit?.let { value -> update { it.copy(maxCards = value) } } },
                    enabled = parsedLimit != null && parsedLimit in 1..100 && parsedLimit != settings.maxCards) { Text("Сохранить лимит") }
            }
        }
        item {
            Panel {
                Text("Разрешения и фон", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(if (fullAccess) "Доступ ко всем фотографиям предоставлен" else "Нет полного доступа к фотографиям", color = if (fullAccess) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                Button(onClick = onPermissions, modifier = Modifier.fillMaxWidth()) { Text("Запросить разрешения") }
                OutlinedButton(onClick = { openAppSettings(context, onMessage) }, modifier = Modifier.fillMaxWidth()) { Text("Настройки приложения в Android") }
                Text("На Samsung: Настройки → Приложения → Watch AI → Батарея → Без ограничений. В «Обслуживание устройства → Батарея → Ограничения в фоновом режиме» добавьте Watch AI в «Никогда не переводить в спящий режим», если этот пункт доступен.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Мгновенное обнаружение после уничтожения процесса не гарантируется. ContentObserver работает в живом процессе; системные задания и проверка активной сессии восстанавливают очередь. Ожидание зависит от Android, Doze и настроек Samsung.", style = MaterialTheme.typography.bodySmall)
            }
        }
        item {
            Panel {
                Text("Galaxy Watch 8", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                ToggleRow("Прямая передача на часы", "Новые PNG отправляются через Wear OS Data Layer в Watch AI на часах после создания. Очередь сохраняется при отсутствии соединения.", settings.directWatchSync) { value ->
                    update { it.copy(directWatchSync = value) }
                }
                Text("Один раз установите два APK из одной поставки: телефонный на S25+, WatchAI-watch.apk на Galaxy Watch 8. Для часов используйте Android Studio → модуль wear → Run по Wi-Fi или одноразовую установку через ADB. Пошаговая инструкция входит в README проекта.")
                Text("После установки откройте Watch AI на часах и разрешите уведомления. Затем нажмите «Проверить часы» на главной телефона и «Создать пример». Когда часы подтвердят сохранение, статус станет «Доставлено». В повседневной работе компьютер и ADB не нужны.")
                Text("Читать карточки нужно в Watch AI на часах. Приложение не открывает экран часов само; при разрешённых уведомлениях о новом наборе можно узнать из уведомления. Скорость зависит от соединения и Wear OS, фиксированное время доставки не обещается.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = {
                    resending = true
                    scope.launch {
                        try {
                            graph.watchSync.resendAll()
                            onMessage("Все сохранённые наборы поставлены на передачу")
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            onMessage(error.message ?: "Не удалось отправить сохранённые карточки")
                        } finally { resending = false }
                    }
                }, enabled = settings.directWatchSync && !resending, modifier = Modifier.fillMaxWidth()) {
                    Text(if (resending) "Планируем передачу…" else "Отправить все сохранённые карточки")
                }
                Text("Альбом в Samsung Gallery сохраняется. При желании включите Galaxy Wearable → Настройки часов → Управление содержимым → Галерея → Автосинхронизация → альбом Watch AI. Это отдельная синхронизация Samsung со своим расписанием.", style = MaterialTheme.typography.bodySmall)
                Button(onClick = onDemo, enabled = !demoBusy, modifier = Modifier.fillMaxWidth()) { Text(if (demoBusy) "Создаём…" else "Создать пример без Gemini") }
            }
        }
        item {
            Panel {
                Text("Данные на устройстве", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text("Исходные фотографии остаются на своём месте. История хранится локально; аналитики и сторонних серверов приложения нет.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedButton(onClick = { clearDialog = true }, enabled = !clearing, modifier = Modifier.fillMaxWidth()) { Text(if (clearing) "Очищаем…" else "Очистить историю и результаты") }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
    if (clearDialog) AlertDialog(onDismissRequest = { clearDialog = false }, title = { Text("Очистить историю?") }, text = {
        Column {
            Text("Режим Watch AI выключится. Активные операции отменятся, задания будут удалены из истории. Исходные фотографии и API-ключ сохранятся.")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = deleteOutputs, onCheckedChange = { deleteOutputs = it })
                Text("Также удалить созданные PNG из галереи")
            }
        }
    }, confirmButton = {
        TextButton(onClick = {
            clearDialog = false
            clearing = true
            scope.launch {
                try {
                    graph.queue.clearHistory(deleteOutputs)
                    onMessage("История очищена")
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    onMessage(error.message ?: "Не удалось полностью очистить историю")
                } finally { clearing = false }
            }
        }) { Text("Очистить") }
    }, dismissButton = { TextButton(onClick = { clearDialog = false }) { Text("Отмена") } })
}

@Composable
private fun ScreenTitle(title: String, subtitle: String) {
    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 28.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Panel(onClick: (() -> Unit)? = null, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(24.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = .35f))) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
private fun ToggleRow(title: String, detail: String, checked: Boolean, enabled: Boolean = true, onChanged: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChanged, enabled = enabled)
    }
}

@Composable
private fun StatTile(value: String, label: String, modifier: Modifier) {
    Surface(modifier, color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(18.dp)) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(value, style = MaterialTheme.typography.headlineMedium, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun InfoNote(text: String) {
    Text(text, modifier = Modifier.padding(horizontal = 24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}

private fun statusLabel(status: String): String = when (status) {
    "QUEUED" -> "Ожидает"
    "SENDING" -> "Отправляется"
    "ANALYZING" -> "Анализируется"
    "RENDERING" -> "Создаются карточки"
    "DONE" -> "Готово"
    "ERROR" -> "Ошибка"
    "SKIPPED" -> "Пропущено"
    "PAUSED" -> "Приостановлено до включения режима"
    else -> status
}

private fun transferStatusLabel(status: String): String = when (status) {
    "QUEUED" -> "В очереди на передачу"
    "SENDING" -> "Отправляется на часы"
    "SYNCING" -> "Передаётся; ожидаем подтверждение часов"
    "DELIVERED" -> "Доставлено"
    "ERROR" -> "Ошибка передачи"
    else -> status
}

private fun dateLabel(timestamp: Long): String = if (timestamp <= 0) "—" else SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.forLanguageTag("ru")).format(Date(timestamp))

private data class ReadableAnswer(val subject: String, val title: String, val answer: String, val important: String, val confidence: String)

private fun readableAnswers(raw: String?): List<ReadableAnswer> {
    if (raw.isNullOrBlank()) return emptyList()
    return runCatching {
        val root = Json.parseToJsonElement(raw).jsonObject
        val subject = root["subject"]?.jsonPrimitive?.contentOrNull.orEmpty()
        root["cards"]?.jsonArray?.map { value ->
            val card = value.jsonObject
            fun field(name: String) = card[name]?.jsonPrimitive?.contentOrNull.orEmpty()
            val number = field("question_number")
            ReadableAnswer(subject, (if (number.isBlank()) "" else "№ $number · ") + field("title"), field("answer"), field("important"), field("confidence"))
        }.orEmpty()
    }.getOrDefault(emptyList())
}

private fun addTile(context: Context, message: (String) -> Unit) {
    try {
        val manager = context.getSystemService(StatusBarManager::class.java)
        manager.requestAddTileService(ComponentName(context, WatchAiTileService::class.java), "Watch AI",
            Icon.createWithResource(context, R.drawable.ic_watch_ai), context.mainExecutor) { result ->
            message(when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> "Кнопка Watch AI добавлена в шторку"
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> "Кнопка Watch AI уже есть в шторке"
                else -> "Можно добавить кнопку вручную: разверните шторку → Изменить кнопки → Watch AI"
            })
        }
    } catch (_: Exception) { message("Разверните шторку → Изменить кнопки → добавьте Watch AI") }
}

private fun openAppSettings(context: Context, message: (String) -> Unit) {
    try { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))) }
    catch (_: Exception) { message("Откройте Настройки Android → Приложения → Watch AI") }
}

private fun openUrl(context: Context, url: String, message: (String) -> Unit) {
    try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    catch (_: Exception) { message("Не найдено приложение для открытия ссылки") }
}

private fun openImage(context: Context, uri: String, message: (String) -> Unit) {
    try { context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), "image/png").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
    catch (_: Exception) { message("Не удалось открыть изображение в галерее") }
}
