package com.watchai.wear.story

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.watchai.protocol.StoryWire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val RUSSIAN = "ru-RU"
private const val ENGLISH = "en-US"

@Composable
internal fun StoryWatchScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val bridge = remember(context) { WatchStoryBridge(context) }
    val state by bridge.state.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(bridge, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { bridge.observeWhileVisible() }
    }

    val scope = rememberCoroutineScope()
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scrollState = rememberLazyListState()
    val focus = remember { FocusRequester() }
    var language by rememberSaveable { mutableStateOf(RUSSIAN) }
    var draft by rememberSaveable { mutableStateOf<String?>(null) }
    var openedReply by rememberSaveable { mutableStateOf<String?>(null) }
    var readerRequested by rememberSaveable { mutableStateOf(false) }
    var wordsExpanded by rememberSaveable { mutableStateOf(false) }
    var localError by remember { mutableStateOf<String?>(null) }
    var awaitingVoice by remember { mutableStateOf(false) }
    var sending by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }

    val topic = draft ?: state.request?.topic.orEmpty()
    val result = state.reply?.text
    val resultId = state.reply?.takeIf { it.text != null }?.requestId
    val reader = readerRequested && result != null
    val busy = sending || state.pending || awaitingVoice
    val canSend = !busy && state.loaded && !state.connectionError &&
        state.vocabulary != null && topic.isNotBlank() && topic.length <= StoryWire.MAX_TOPIC_CHARS

    LaunchedEffect(resultId) {
        if (resultId != null && openedReply != resultId) {
            openedReply = resultId
            readerRequested = true
        }
    }
    LaunchedEffect(reader) {
        scrollState.scrollToItem(0)
        focus.requestFocus()
    }
    BackHandler { if (reader) readerRequested = false else onBack() }

    val voice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        awaitingVoice = false
        if (result.resultCode == Activity.RESULT_OK) {
            val recognized = runCatching {
                result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            }.getOrDefault("")
            when {
                recognized.isBlank() -> localError = "Не удалось распознать тему. Попробуйте ещё раз."
                recognized.length > StoryWire.MAX_TOPIC_CHARS -> localError = "Тема слишком длинная. Скажите короче."
                else -> {
                    draft = recognized
                    localError = null
                    scope.launch { scrollState.animateScrollToItem(0) }
                }
            }
        } else if (result.resultCode != Activity.RESULT_CANCELED) {
            localError = "Распознавание не завершилось. Тему можно ввести вручную."
        }
    }

    fun dictate() {
        if (busy) return
        localError = null
        keyboard?.hide()
        focusManager.clearFocus()
        awaitingVoice = true
        try {
            voice.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PROMPT, if (language == RUSSIAN) "Произнесите тему рассказа" else "Say the story topic")
            })
        } catch (_: ActivityNotFoundException) {
            awaitingVoice = false
            localError = "На часах нет службы диктовки. Введите тему с клавиатуры."
        } catch (_: SecurityException) {
            awaitingVoice = false
            localError = "Диктовке недоступен микрофон. Проверьте разрешения службы или введите тему."
        } catch (_: RuntimeException) {
            awaitingVoice = false
            localError = "Не удалось открыть диктовку. Введите тему с клавиатуры."
        }
    }

    fun submit() {
        if (!canSend || sending) return
        localError = null
        keyboard?.hide()
        focusManager.clearFocus()
        sending = true
        scope.launch {
            try {
                bridge.submit(topic)
                scrollState.animateScrollToItem(0)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: StorySendFailure) {
                localError = error.message
            } catch (_: Exception) {
                localError = "Не удалось отправить тему на телефон. Проверьте связь и повторите."
            } finally {
                sending = false
            }
        }
    }

    fun refresh() {
        if (refreshing) return
        refreshing = true
        localError = null
        scope.launch {
            try { bridge.refresh() } finally { refreshing = false }
        }
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).imePadding(), contentAlignment = Alignment.Center) {
        LazyColumn(
            state = scrollState,
            modifier = Modifier.fillMaxWidth(0.79f).focusRequester(focus).onRotaryScrollEvent { event ->
                scope.launch { scrollState.scroll { scrollBy(event.verticalScrollPixels) } }
                true
            }.focusable(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(top = 37.dp, bottom = 42.dp),
        ) {
            item {
                Text("Рассказ", textAlign = TextAlign.Center, fontSize = 21.sp, fontWeight = FontWeight.Bold)
            }
            if (reader && result != null) {
                item {
                    TextButton(onClick = { readerRequested = false; draft = "" }) {
                        Text("Новая тема", textAlign = TextAlign.Center, fontSize = 12.sp)
                    }
                }
                state.request?.topic?.let { value ->
                    item { Text(value, textAlign = TextAlign.Center, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary) }
                }
                item {
                    Text(result, modifier = Modifier.fillMaxWidth(), fontSize = 16.sp, lineHeight = 23.sp)
                }
                item { TextButton(onClick = onBack) { Text("На главную", fontSize = 12.sp) } }
            } else {
                val status = when {
                    sending -> "Отправляем тему…"
                    state.pending -> "Ждём рассказ с телефона. Запрос отправится при подключении."
                    state.reply?.error != null -> state.reply?.error
                    state.expired && state.reply == null -> "Ответ не пришёл за 15 минут. Проверьте связь и повторите."
                    state.connectionError -> "Нет доступа к связи с телефоном. Откройте Watch AI на телефоне и обновите экран."
                    !state.loaded -> "Проверяем слова с телефона…"
                    state.vocabulary == null -> "На телефоне откройте «Рассказ» и нажмите «Отправить слова на часы»."
                    else -> null
                }
                status?.let {
                    item {
                        Text(it, textAlign = TextAlign.Center, fontSize = 12.sp,
                            color = if (state.reply?.error != null || state.connectionError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                }
                if (result != null) {
                    item { TextButton(onClick = { readerRequested = true }) { Text("Читать рассказ", fontSize = 12.sp) } }
                }
                state.vocabulary?.let { words ->
                    item {
                        Text("Слова: ${words.value.words.lines().joinToString(", ")}", textAlign = TextAlign.Center,
                            fontSize = 12.sp, maxLines = if (wordsExpanded) Int.MAX_VALUE else 2,
                            overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.primary)
                    }
                    if (words.value.words.length > 40) item {
                        TextButton(onClick = { wordsExpanded = !wordsExpanded }) {
                            Text(if (wordsExpanded) "Свернуть слова" else "Все слова", fontSize = 11.sp)
                        }
                    }
                }
                if (!state.pending) {
                    item { Text("Язык диктовки", fontSize = 11.sp, textAlign = TextAlign.Center) }
                    item {
                        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            FilterChip(selected = language == RUSSIAN, onClick = { language = RUSSIAN }, enabled = !busy,
                                label = { Text("Русский", fontSize = 11.sp) })
                            FilterChip(selected = language == ENGLISH, onClick = { language = ENGLISH }, enabled = !busy,
                                label = { Text("English", fontSize = 11.sp) })
                        }
                    }
                    item {
                        Button(onClick = ::dictate, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                            Text("Продиктовать тему", textAlign = TextAlign.Center, fontSize = 12.sp)
                        }
                    }
                    item {
                        OutlinedTextField(value = topic, onValueChange = {
                            if (it.length <= StoryWire.MAX_TOPIC_CHARS) { draft = it; localError = null }
                            else localError = "Сократите тему до ${StoryWire.MAX_TOPIC_CHARS} символов."
                        }, modifier = Modifier.fillMaxWidth(), enabled = !busy,
                            label = { Text("Тема", fontSize = 11.sp) }, textStyle = MaterialTheme.typography.bodySmall,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), maxLines = 3,
                            keyboardActions = KeyboardActions(onDone = { keyboard?.hide(); focusManager.clearFocus() }))
                    }
                    item {
                        Button(onClick = ::submit, enabled = canSend, modifier = Modifier.fillMaxWidth()) {
                            val retrying = state.request?.topic == topic.trim() &&
                                (state.reply?.error != null || (state.expired && state.reply == null))
                            Text(if (retrying) "Повторить" else "Создать рассказ", textAlign = TextAlign.Center, fontSize = 12.sp)
                        }
                    }
                }
                localError?.let {
                    item {
                        Text(it, textAlign = TextAlign.Center, fontSize = 12.sp, color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                }
                item {
                    TextButton(onClick = ::refresh, enabled = !refreshing && !sending) {
                        Text(if (refreshing) "Проверяем…" else "Обновить", fontSize = 12.sp)
                    }
                }
                item { TextButton(onClick = onBack) { Text("На главную", fontSize = 12.sp) } }
            }
        }
    }
}
