package com.watchai.wear

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.watchai.wear.storage.StoredBatch
import com.watchai.wear.storage.WatchStore
import com.watchai.wear.story.StoryWatchScreen
import com.watchai.wear.transfer.ReceiveScheduler
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ReceiveScheduler.enqueue(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF9CC6FF), background = Color(0xFF030814), surface = Color(0xFF101D32))) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background,
                    contentColor = MaterialTheme.colorScheme.onBackground) {
                    WatchScreen()
                }
            }
        }
    }
}

@Composable private fun WatchScreen() {
    val context = LocalContext.current
    val store = remember { WatchStore.get(context) }
    val snapshot by store.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val newestId = snapshot.batches.firstOrNull()?.manifest?.batchId
    var selectedId by rememberSaveable { mutableStateOf<String?>(null) }
    var storyOpen by rememberSaveable { mutableStateOf(false) }
    var lastSeenBatch by rememberSaveable { mutableStateOf(newestId) }
    val destinations = rememberSaveableStateHolder()
    // Start at home so both modes are discoverable; an arriving batch never interrupts a story.
    LaunchedEffect(newestId) {
        if (newestId != null && newestId != lastSeenBatch && !storyOpen) selectedId = newestId
        lastSeenBatch = newestId
    }
    var confirmClear by remember { mutableStateOf(false) }
    var notificationsAllowed by remember { mutableStateOf(ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { notificationsAllowed = it }
    val selected = snapshot.batches.firstOrNull { it.manifest.batchId == selectedId }
    BackHandler(enabled = selected != null && !storyOpen) { selectedId = null }
    if (storyOpen) {
        destinations.SaveableStateProvider("story") { StoryWatchScreen(onBack = { storyOpen = false }) }
        return
    }
    if (selected != null) {
        CardViewer(selected, store) { selectedId = null }
        return
    }
    val listState = rememberLazyListState()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.Center) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxWidth(0.79f).focusRequester(focus).onRotaryScrollEvent {
                scope.launch { listState.scroll(it.verticalScrollPixels) }
                true
            }.focusable(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(top = 38.dp, bottom = 42.dp),
        ) {
            item { Text("Watch AI", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Color.White) }
            item {
                Button(onClick = { selectedId = null; storyOpen = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Рассказ", fontSize = 14.sp)
                }
            }
            item { Text(snapshot.status, color = MaterialTheme.colorScheme.primary, textAlign = TextAlign.Center, fontSize = 12.sp) }
            if (snapshot.batches.isEmpty()) item {
                Text("Карточки появятся здесь после обработки фото на телефоне.\n\nОткройте Watch AI на телефоне и включите передачу на часы.", fontSize = 13.sp, textAlign = TextAlign.Center)
            }
            items(snapshot.batches, key = { it.manifest.batchId }) { batch ->
                Card(onClick = { selectedId = batch.manifest.batchId }, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(batch.manifest.sourceTitle.ifBlank { "Учебные карточки" }, fontSize = 15.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                        Text("${batch.manifest.cards.size} шт. · ${date(batch.manifest.createdAt)}", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            item { Button(onClick = { ReceiveScheduler.enqueue(context) }) { Text("Проверить связь", fontSize = 12.sp) } }
            if (!notificationsAllowed) item {
                TextButton(onClick = { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("Включить уведомления", textAlign = TextAlign.Center, fontSize = 12.sp) }
            }
            if (snapshot.batches.isNotEmpty()) item {
                if (confirmClear) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Удалить все карточки с часов? Копии на телефоне сохранятся.", fontSize = 12.sp, textAlign = TextAlign.Center)
                        TextButton(onClick = {
                            confirmClear = false
                            scope.launch { withContext(Dispatchers.IO) { store.clearLocal() } }
                        }) { Text("Да, удалить", fontSize = 12.sp) }
                        TextButton(onClick = { confirmClear = false }) { Text("Отмена", fontSize = 12.sp) }
                    }
                } else {
                    TextButton(onClick = { confirmClear = true }) { Text("Удалить с часов", fontSize = 12.sp) }
                }
            }
            if (snapshot.suppressed.isNotEmpty()) item {
                TextButton(onClick = {
                    scope.launch { withContext(Dispatchers.IO) { store.allowAgain() }; ReceiveScheduler.enqueue(context) }
                }) { Text("Восстановить с телефона", fontSize = 12.sp, textAlign = TextAlign.Center) }
            }
            item { Text("Свайп — следующая карточка\nОбодок — прокрутка", fontSize = 10.sp, textAlign = TextAlign.Center, color = Color(0xFFABBED7)) }
        }
    }
}

@Composable private fun CardViewer(batch: StoredBatch, store: WatchStore, onBack: () -> Unit) {
    val cards = remember(batch) { batch.manifest.cards.sortedBy { it.index } }
    val pager = rememberPagerState(pageCount = { cards.size })
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    LaunchedEffect(batch.manifest.batchId) { focus.requestFocus() }
    Box(Modifier.fillMaxSize().background(Color(0xFF030814)), contentAlignment = Alignment.Center) {
        HorizontalPager(
            state = pager,
            modifier = Modifier.fillMaxSize().clip(CircleShape).focusRequester(focus).onRotaryScrollEvent {
                val target = (pager.currentPage + if (it.verticalScrollPixels > 0) 1 else -1).coerceIn(0, cards.lastIndex)
                scope.launch { pager.animateScrollToPage(target) }
                true
            }.focusable(),
        ) { page ->
            AsyncImage(
                model = store.file(batch.manifest.batchId, cards[page].index),
                contentDescription = "Карточка ${page + 1} из ${cards.size}. ${cards[page].title}. Вопрос ${cards[page].questionNumber}",
                modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
            )
        }
        // PNG is presented at its native circular composition, with no permanent toolbar over the text.
        Text("${pager.currentPage + 1} / ${cards.size}", color = Color(0xFFB9D7FF), fontSize = 9.sp,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 4.dp).background(Color(0xCC030814), RoundedCornerShape(8.dp)).padding(horizontal = 6.dp))
    }
}

private suspend fun androidx.compose.foundation.lazy.LazyListState.scroll(pixels: Float) {
    scroll { scrollBy(pixels) }
}
private fun date(millis: Long): String = SimpleDateFormat("dd.MM HH:mm", Locale("ru")).format(Date(millis))
