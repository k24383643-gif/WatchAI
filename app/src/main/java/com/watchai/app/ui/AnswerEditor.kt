package com.watchai.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.watchai.app.gemini.AnalysisResult
import com.watchai.app.gemini.GeminiResponseParser
import com.watchai.app.gemini.TaskCard

@Composable
internal fun AnswerEditor(jobId: Long, original: AnalysisResult, busy: Boolean, onCancel: () -> Unit, onSave: (AnalysisResult) -> Unit) {
    val resultSaver = remember(original) { Saver<AnalysisResult, String>(
        save = { GeminiResponseParser.json.encodeToString(AnalysisResult.serializer(), it) },
        restore = { runCatching { GeminiResponseParser.json.decodeFromString(AnalysisResult.serializer(), it) }.getOrDefault(original) }) }
    var draft by rememberSaveable(jobId, stateSaver = resultSaver) { mutableStateOf(original) }
    val canSave = draft.cards.isNotEmpty() && draft.cards.all { it.title.isNotBlank() && it.answer.isNotBlank() }
    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Исправить ответ", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text("Текст сохраняется локально, без отправки фотографии или запроса в Gemini. Новые карточки получат отметку «Исправлено вручную»; прежний комплект останется до успешной замены.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    TextButton(onClick = onCancel, enabled = !busy) { Text("Отмена") }
                    Button(onClick = { onSave(draft) }, enabled = !busy && canSave) { Text(if (busy) "Сохраняем…" else "Сохранить исправления") }
                }
            }
        }
        items(draft.cards.size) { index ->
            val card = draft.cards[index]
            Card(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(if (card.questionNumber.isBlank()) "Задание ${index + 1}" else "Задание № ${card.questionNumber}",
                        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    OutlinedTextField(value = card.questionNumber, onValueChange = { text ->
                        draft = draft.copy(cards = draft.cards.mapIndexed { i, value -> if (i == index) value.copy(questionNumber = text) else value })
                    }, label = { Text("Номер задания, если есть") }, modifier = Modifier.fillMaxWidth(), enabled = !busy, singleLine = true)
                    OutlinedTextField(value = card.title, onValueChange = { text ->
                        draft = draft.copy(cards = draft.cards.mapIndexed { i, value -> if (i == index) value.copy(title = text) else value })
                    }, label = { Text("Заголовок / условие") }, modifier = Modifier.fillMaxWidth(), enabled = !busy, minLines = 2)
                    OutlinedTextField(value = card.answer, onValueChange = { text ->
                        draft = draft.copy(cards = draft.cards.mapIndexed { i, value -> if (i == index) value.copy(answer = text) else value })
                    }, label = { Text("Ответ") }, modifier = Modifier.fillMaxWidth(), enabled = !busy, minLines = 5)
                    OutlinedTextField(value = card.important, onValueChange = { text ->
                        draft = draft.copy(cards = draft.cards.mapIndexed { i, value -> if (i == index) value.copy(important = text) else value })
                    }, label = { Text("Важная формула / вывод") }, modifier = Modifier.fillMaxWidth(), enabled = !busy, minLines = 2)
                }
            }
        }
        item {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!canSave) Text("Заголовок и ответ каждого задания должны быть заполнены.", color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = { draft = draft.copy(cards = draft.cards + TaskCard("", "", "", "", "high")) },
                    enabled = !busy && draft.cards.size < 128, modifier = Modifier.fillMaxWidth()) { Text("Добавить пропущенное задание") }
                Button(onClick = { onSave(draft) }, enabled = !busy && canSave, modifier = Modifier.fillMaxWidth()) {
                    Text(if (busy) "Сохраняем…" else "Сохранить исправления")
                }
            }
        }
    }
}
