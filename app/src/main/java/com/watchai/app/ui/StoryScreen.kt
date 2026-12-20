package com.watchai.app.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.watchai.app.gemini.EnglishStoryRequest
import com.watchai.app.gemini.GeminiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private const val MAX_WORDS_TEXT_LENGTH = EnglishStoryRequest.MAX_WORDS_TEXT_CHARS
private const val MAX_TOPIC_LENGTH = EnglishStoryRequest.MAX_TOPIC_CHARS
private const val RUSSIAN_SPEECH = "ru-RU"
private const val ENGLISH_SPEECH = "en-US"

@Composable
internal fun StoryScreen(
    keyReady: Boolean,
    onOpenSettings: () -> Unit,
    onGenerate: suspend (wordsText: String, topic: String) -> String,
    onSendWords: suspend (wordsText: String) -> Unit,
    onReadWatchWords: suspend () -> String?,
) {
    var wordsText by rememberSaveable { mutableStateOf("") }
    var showPhoneStory by rememberSaveable { mutableStateOf(false) }
    var loadedWatchWords by rememberSaveable { mutableStateOf(false) }
    var watchNotice by rememberSaveable { mutableStateOf<String?>(null) }
    var watchError by rememberSaveable { mutableStateOf(false) }
    var sendingWords by remember { mutableStateOf(false) }
    var topic by rememberSaveable { mutableStateOf("") }
    var speechLanguage by rememberSaveable { mutableStateOf(RUSSIAN_SPEECH) }
    var story by rememberSaveable { mutableStateOf("") }
    var storyMatchesInputs by rememberSaveable { mutableStateOf(false) }
    var wordsTooLong by rememberSaveable { mutableStateOf(false) }
    var topicTooLong by rememberSaveable { mutableStateOf(false) }
    var error by rememberSaveable { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var awaitingSpeech by remember { mutableStateOf(false) }
    var generation by remember { mutableStateOf<Job?>(null) }

    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    val busy = generation != null
    val canEdit = !busy && !awaitingSpeech && !sendingWords
    val haveWords = wordsText.split(',', ';', '\n', '\r').any { it.isNotBlank() }
    val canGenerate = canEdit && keyReady && topic.isNotBlank() && haveWords && !wordsTooLong && !topicTooLong

    LaunchedEffect(Unit) {
        if (!loadedWatchWords) {
            if (wordsText.isBlank()) {
                val saved = try { onReadWatchWords() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
                if (wordsText.isBlank() && saved != null) wordsText = saved
            }
            loadedWatchWords = true
        }
    }

    val speechLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        awaitingSpeech = false
        if (result.resultCode == Activity.RESULT_OK) {
            val recognized = runCatching {
                result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                    ?.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            }.getOrDefault("")
            when {
                recognized.isBlank() -> error = "Не удалось распознать тему. Попробуйте ещё раз или введите её с клавиатуры."
                recognized.length > MAX_TOPIC_LENGTH -> error = "Тема получилась слишком длинной. Продиктуйте её короче или введите с клавиатуры."
                else -> {
                    if (topic != recognized) storyMatchesInputs = false
                    topic = recognized
                    topicTooLong = false
                    error = null
                }
            }
        } else if (result.resultCode != Activity.RESULT_CANCELED) {
            error = "Распознавание речи не завершилось. Попробуйте ещё раз или введите тему с клавиатуры."
        }
    }

    fun dictateTopic() {
        if (generation != null || awaitingSpeech) return
        error = null
        notice = null
        keyboard?.hide()
        focusManager.clearFocus()
        awaitingSpeech = true
        try {
            speechLauncher.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, speechLanguage)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PROMPT, if (speechLanguage == RUSSIAN_SPEECH)
                    "Произнесите тему рассказа" else "Say the story topic")
            })
        } catch (_: ActivityNotFoundException) {
            awaitingSpeech = false
            error = "На устройстве нет службы распознавания речи. Введите тему с клавиатуры."
        } catch (_: SecurityException) {
            awaitingSpeech = false
            error = "Службе распознавания недоступен микрофон. Введите тему с клавиатуры или проверьте её разрешения."
        } catch (_: RuntimeException) {
            awaitingSpeech = false
            error = "Не удалось открыть распознавание речи. Введите тему с клавиатуры."
        }
    }

    fun generate() {
        if (!canGenerate || generation != null || awaitingSpeech) return
        val words = wordsText.trim()
        val prompt = topic.trim()
        error = null
        notice = null
        storyMatchesInputs = false
        keyboard?.hide()
        focusManager.clearFocus()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val generated = onGenerate(words, prompt).trim()
                ensureActive()
                if (generated.isBlank()) error = "Gemini вернул пустой рассказ. Попробуйте ещё раз."
                else {
                    story = generated
                    storyMatchesInputs = true
                    notice = "Рассказ готов."
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = when (failure) {
                    is GeminiException, is IllegalArgumentException -> failure.message?.take(400)
                    else -> null
                } ?: "Не удалось создать рассказ. Проверьте подключение и повторите попытку."
            } finally {
                generation = null
            }
        }
        generation = job
        job.start()
    }

    fun sendWords() {
        if (!canEdit || sendingWords || !haveWords || wordsTooLong) return
        val draft = wordsText
        sendingWords = true
        watchNotice = null
        watchError = false
        keyboard?.hide()
        focusManager.clearFocus()
        scope.launch {
            try {
                onSendWords(draft)
                watchNotice = "Список сохранён для синхронизации. Откройте «Рассказ» на часах."
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                watchError = true
                watchNotice = (failure as? IllegalArgumentException)?.message?.take(400)
                    ?: "Не удалось отправить слова. Проверьте связь с часами и повторите."
            } finally {
                sendingWords = false
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Рассказ на часах", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text("Подготовьте список здесь. Тему можно продиктовать в Watch AI на часах и там же прочитать рассказ.",
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("От первого лица (I / my) · уровень A1–A2",
            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(
            value = wordsText,
            onValueChange = {
                wordsTooLong = it.length > MAX_WORDS_TEXT_LENGTH
                if (!wordsTooLong) {
                    if (wordsText != it) storyMatchesInputs = false
                    wordsText = it
                    error = null
                    notice = null
                    watchNotice = null
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = canEdit,
            label = { Text("Слова и фразы") },
            placeholder = { Text("forest, to find a way\nsuddenly") },
            minLines = 3,
            maxLines = 6,
            isError = wordsTooLong,
            supportingText = {
                Text(if (wordsTooLong) "Список не изменён: максимум $MAX_WORDS_TEXT_LENGTH символов."
                    else "До ${EnglishStoryRequest.MAX_TERMS} слов и фраз через запятую, точку с запятой или с новой строки.")
            },
        )
        Button(onClick = ::sendWords, enabled = canEdit && haveWords && !wordsTooLong, modifier = Modifier.fillMaxWidth()) {
            Text(if (sendingWords) "Сохраняем список…" else "Отправить слова на часы")
        }
        watchNotice?.let {
            Text(it, color = if (watchError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        TextButton(onClick = { showPhoneStory = !showPhoneStory }, enabled = canEdit, modifier = Modifier.fillMaxWidth()) {
            Text(if (showPhoneStory) "Свернуть ввод темы на телефоне" else "Создать рассказ на телефоне")
        }
        if (!showPhoneStory) return@Column
        OutlinedTextField(
            value = topic,
            onValueChange = {
                topicTooLong = it.length > MAX_TOPIC_LENGTH
                if (!topicTooLong) {
                    if (topic != it) storyMatchesInputs = false
                    topic = it
                    error = null
                    notice = null
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = canEdit,
            label = { Text("Тема рассказа") },
            placeholder = { Text("Например, поход в незнакомый лес") },
            minLines = 2,
            maxLines = 4,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { keyboard?.hide(); focusManager.clearFocus() }),
            isError = topicTooLong,
            supportingText = { Text(if (topicTooLong) "Тема не изменена: максимум $MAX_TOPIC_LENGTH символов."
                else "${topic.length} / $MAX_TOPIC_LENGTH") },
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Язык диктовки", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(speechLanguage == RUSSIAN_SPEECH, { speechLanguage = RUSSIAN_SPEECH },
                    label = { Text("Русский") }, enabled = canEdit)
                FilterChip(speechLanguage == ENGLISH_SPEECH, { speechLanguage = ENGLISH_SPEECH },
                    label = { Text("English") }, enabled = canEdit)
            }
            OutlinedButton(onClick = ::dictateTopic, enabled = canEdit, modifier = Modifier.fillMaxWidth()) {
                Text("Продиктовать тему")
            }
            Text("Речь распознаёт служба Android. В Gemini отправляются только слова и тема после нажатия «Создать рассказ».",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!keyReady) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Сохраните ключ Gemini в настройках, чтобы создать рассказ.")
                    TextButton(onClick = onOpenSettings) { Text("Открыть настройки") }
                }
            }
        }
        if (busy) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                Text("Создаём рассказ…", modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite })
                TextButton(onClick = {
                    generation?.cancel()
                    notice = "Создание рассказа отменено."
                }) { Text("Отменить") }
            }
        } else {
            Button(onClick = ::generate, enabled = canGenerate, modifier = Modifier.fillMaxWidth()) {
                Text("Создать рассказ")
            }
        }
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        notice?.let {
            Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        if (story.isNotBlank()) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (storyMatchesInputs) "Рассказ" else "Предыдущий рассказ",
                            style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            val copied = runCatching {
                                requireNotNull(context.getSystemService(ClipboardManager::class.java))
                                    .setPrimaryClip(ClipData.newPlainText("Английский рассказ", story))
                            }.isSuccess
                            notice = if (copied) "Рассказ скопирован." else null
                            error = if (copied) null else "Не удалось скопировать рассказ. Выделите нужный текст вручную."
                        }) { Text("Скопировать") }
                    }
                    SelectionContainer { Text(story, style = MaterialTheme.typography.bodyLarge) }
                }
            }
        }
    }
}
