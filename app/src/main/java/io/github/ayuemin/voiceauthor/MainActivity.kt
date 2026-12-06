package io.github.ayuemin.voiceauthor

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.speech.SpeechRecognizer
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.noties.markwon.Markwon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    val author: AuthorViewModel by viewModels()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val dark = when (author.preferences.theme) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
            val colors = if (dark) darkColorScheme(primary = Color(0xFFE4B5A4), background = Color(0xFF27231F), surface = Color(0xFF302A25), onBackground = Color(0xFFEDE4D9), onSurface = Color(0xFFEDE4D9), surfaceVariant = Color(0xFF433930), onSurfaceVariant = Color(0xFFCBBDAE), outline = Color(0xFFB6A28F))
            else lightColorScheme(primary = Color(0xFF985D4E), background = Color(0xFFFAF7F1), surface = Color(0xFFFAF7F1), onBackground = Color(0xFF352822), onSurface = Color(0xFF352822), surfaceVariant = Color(0xFFEEE4DB), onSurfaceVariant = Color(0xFF796457), outline = Color(0xFFB7A394))
            MaterialTheme(colorScheme = colors) {
                DisposableEffect(author.capture) {
                    if (author.capture == SpeechState.RECORDING) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                }
                VoiceAuthorApp(author)
            }
        }
    }
    override fun onStop() { author.onBackground(); window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); super.onStop() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceAuthorApp(vm: AuthorViewModel) {
    val context = LocalContext.current
    var overflow by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf("") }
    var rename by remember { mutableStateOf("") }
    var selectedCorrection by remember { mutableStateOf<TextRange?>(null) }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val editor = remember(vm.current?.id) { EditorActions() }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> if (granted) vm.startCapture() else vm.microphoneDenied() }
    fun requestMicrophone() {
        vm.reading = false
        if (vm.preferences.profile.startsWith("android-system")) confirm = "system-network"
        else if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) vm.startCapture()
        else permission.launch(Manifest.permission.RECORD_AUDIO)
    }
    val import = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) try { val input = context.contentResolver.openInputStream(uri); if (input == null) vm.error = "Файл недоступен" else vm.installModel(input) } catch (_: Exception) { vm.error = "Не удалось открыть пакет" }
    }
    val markdown = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        val snapshot = vm.consumeExport()
        if (uri != null) scope.launch {
            if (snapshot == null) { vm.error = "Экспорт отменён: снимок текста потерян при пересоздании экрана. Повтори экспорт."; return@launch }
            try { withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(snapshot.toByteArray(Charsets.UTF_8)) } }; vm.error = "Markdown экспортирован" } catch (_: Exception) { vm.error = "Не удалось записать файл; документ не изменён" }
        }
    }
    val plain = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val snapshot = vm.consumeExport()
        if (uri != null) scope.launch {
            if (snapshot == null) { vm.error = "Экспорт отменён: снимок текста потерян при пересоздании экрана. Повтори экспорт."; return@launch }
            try { withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(snapshot.toByteArray(Charsets.UTF_8)) } }; vm.error = "TXT экспортирован" } catch (_: Exception) { vm.error = "Не удалось записать файл; документ не изменён" }
        }
    }
    val diagnosticsFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val snapshot = vm.consumeDiagnosticsExport()
        if (uri != null) scope.launch {
            if (snapshot == null) { vm.error = "Экспорт журнала отменён: снимок потерян. Повтори."; return@launch }
            try { withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(snapshot.toByteArray(Charsets.UTF_8)) } }; vm.error = "Журнал диагностики экспортирован" } catch (_: Exception) { vm.error = "Не удалось записать файл журнала" }
        }
    }
    BackHandler(enabled = vm.panel.isNotEmpty() || vm.current != null) {
        when { vm.panel.isNotEmpty() -> vm.panel = ""; vm.reading -> vm.reading = false; else -> vm.library() }
    }
    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            if (vm.current == null) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text("Голосовой автор", fontFamily = FontFamily.Serif, fontSize = 25.sp); Text("Твои тексты · на устройстве", style = MaterialTheme.typography.labelSmall) }
                    IconButton(onClick = { vm.panel = "settings" }, modifier = Modifier.semantics { contentDescription = "Настройки" }) { Text("⚙", fontSize = 22.sp) }
                }
                if (vm.error.isNotBlank()) Notice(vm)
                Library(vm, Modifier.weight(1f))
            } else {
                Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = vm::library, modifier = Modifier.semantics { contentDescription = "Библиотека" }) { Text("‹", fontSize = 30.sp) }
                    Column(Modifier.weight(1f).clickable { rename = vm.current?.title.orEmpty(); confirm = "rename" }) {
                        Text(vm.current?.title.orEmpty(), maxLines = 1, style = MaterialTheme.typography.titleSmall)
                        Text(vm.saveStatus, style = MaterialTheme.typography.labelSmall)
                    }
                    IconButton(onClick = { vm.reading = !vm.reading }, modifier = Modifier.semantics { contentDescription = if (vm.reading) "Редактирование" else "Чтение" }) { Text(if (vm.reading) "✎" else "▤", fontSize = 22.sp) }
                    Box {
                        IconButton(onClick = { overflow = true }, modifier = Modifier.semantics { contentDescription = "Меню" }) { Text("⋮", fontSize = 28.sp) }
                        DropdownMenu(expanded = overflow, onDismissRequest = { overflow = false }) {
                            listOf("Форматирование" to "format", "История" to "history", "Экспорт" to "export", "Замечания" to "suggestions", "Исходное аудио" to "audio", "STT и модели" to "models", "Настройки" to "settings", "Диагностика" to "diagnostics").forEach { (label, panel) -> DropdownMenuItem(text = { Text(label) }, onClick = { overflow = false; if (panel == "diagnostics") vm.refreshDiagnostics(); vm.panel = panel }) }
                            DropdownMenuItem(text = { Text("Обработать выделение") }, onClick = { overflow = false; selectedCorrection = editor.selection; confirm = "correct-selection" }, enabled = !vm.reading && !editor.selection.collapsed)
                            DropdownMenuItem(text = { Text("Переименовать") }, onClick = { overflow = false; rename = vm.current?.title.orEmpty(); confirm = "rename" })
                            DropdownMenuItem(text = { Text("Завершить сеанс") }, onClick = { overflow = false; vm.stopCapture() }, enabled = vm.isRecording)
                            DropdownMenuItem(text = { Text("В корзину") }, onClick = { overflow = false; confirm = "trash" }, enabled = !vm.isRecording && !vm.correcting)
                        }
                    }
                }
                HorizontalDivider(thickness = .5.dp, color = MaterialTheme.colorScheme.outline.copy(alpha = .3f))
                if (vm.error.isNotBlank()) Notice(vm)
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    key(vm.current?.id) {
                        if (vm.reading) Reader(vm, Modifier.fillMaxSize()) else MechanismEditor(vm, editor, Modifier.fillMaxSize())
                    }
                }
                var elapsed by remember { mutableLongStateOf(0) }
                LaunchedEffect(vm.capture, vm.recordingStarted) { while (vm.capture == SpeechState.RECORDING) { elapsed = ((System.currentTimeMillis() - vm.recordingStarted) / 1000).coerceAtLeast(0); delay(1000) } }
                val rawCount = vm.current?.document?.correctionSnapshot()?.size ?: 0
                val status = when { vm.capture == SpeechState.LOADING -> "Подготовка распознавания…"; vm.capture == SpeechState.RECORDING -> "● ${elapsed / 60}:${(elapsed % 60).toString().padStart(2, '0')} · ${if (vm.preferences.profile.startsWith("vosk") || vm.preferences.profile in setOf("android-device", "gigaam-v3")) "локально" else "системный сервис · возможна сеть"}"; else -> "${Regex("\\S+").findAll(vm.text).count()} слов · ${vm.text.length} знаков · черновых: $rawCount" }
                Text(if (vm.partial.isNotBlank()) "Гипотеза: ${vm.partial.take(120)}" else status, Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 3.dp), maxLines = 2, style = MaterialTheme.typography.labelSmall)
                EditorToolbar(
                    correcting = vm.correcting,
                    suggestions = vm.current?.suggestions?.size ?: 0,
                    breaksEnabled = !vm.reading && vm.capture != SpeechState.LOADING,
                    isRecording = vm.isRecording,
                    isLoading = vm.capture == SpeechState.LOADING,
                    onProcess = { if (vm.correcting) vm.cancelCorrection() else { selectedCorrection = null; confirm = "correct" } },
                    onFormat = { vm.panel = "format" },
                    onSuggestions = { vm.panel = "suggestions" },
                    onNewline = { vm.insertLineBreak() },
                    onParagraph = { vm.insertLineBreak(paragraph = true) },
                    onRecord = { if (vm.isRecording) vm.stopCapture() else requestMicrophone() },
                )
            }
        }
    }
    if (vm.panel.isNotEmpty()) ModalBottomSheet(onDismissRequest = { vm.panel = "" }) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.90f).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 32.dp).imePadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) { Text(panelTitle(vm.panel), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f)); TextButton(onClick = { vm.panel = "" }) { Text("Закрыть") } }
            when (vm.panel) {
                "settings" -> SettingsPanel(vm)
                "diagnostics" -> DiagnosticsPanel(vm, onExport = { vm.prepareDiagnosticsExport(); diagnosticsFile.launch("voice-author-diagnostics.txt") }, onCopy = { clipboard.setText(AnnotatedString(vm.diagnosticsExportText())); vm.error = "Журнал диагностики скопирован" })
                "licenses" -> {
                    Text("Лицензии компонентов не назначают лицензию исходникам самого приложения.")
                    val names = remember { context.assets.list("licenses").orEmpty().sorted() }
                    names.forEach { name -> Text(name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp)); SelectionContainer { Text(remember(name) { context.assets.open("licenses/$name").bufferedReader().use { it.readText() } }, style = MaterialTheme.typography.bodySmall) } }
                }
                "models" -> ModelsPanel(vm, onImport = { import.launch(arrayOf("application/zip", "application/octet-stream")) }, onTest = { if (vm.current == null) vm.create(); vm.panel = ""; requestMicrophone() })
                "format" -> {
                    Text("Markdown остаётся обычным текстом. Ручные вставки защищены от автоматической коррекции.")
                    FlowButtons(listOf("H1", "H2", "H3", "Жирный", "Курсив", "Список", "Нумерация", "Пометка", "Undo", "Redo")) { value ->
                        when (value) { "H1" -> editor.prefix("# "); "H2" -> editor.prefix("## "); "H3" -> editor.prefix("### "); "Жирный" -> editor.wrap("**", "**"); "Курсив" -> editor.wrap("*", "*"); "Список" -> editor.prefix("- "); "Нумерация" -> editor.prefix("1. "); "Пометка" -> editor.wrap("<!-- ", " -->"); "Undo" -> vm.undoEdit(); "Redo" -> vm.redoEdit() }; vm.panel = ""
                    }
                }
                "history" -> HistoryPanel(vm)
                "suggestions" -> SuggestionsPanel(vm)
                "audio" -> {
                    Text("Привязка по сегментам, не по символам. Исходный звук сохраняется только при включённой настройке и локальном Vosk.")
                    vm.current?.document?.segments?.filter { it.audio != null }?.distinctBy { it.audio }?.forEach { segment ->
                        TextButton(onClick = { vm.play(segment.audio!!) }) { Text("▶ ${segment.raw.take(100)}") }
                    }
                    TextButton(onClick = vm::stopPlayback) { Text("Остановить воспроизведение") }
                    if (vm.current?.document?.segments?.none { it.audio != null } != false) Text("Сохранённых записей нет. При выключенном хранении звук постоянно не записывается.")
                }
                "export" -> {
                    Text("Экспорт не содержит статусов, ключей, истории и служебных ID.")
                    Toggle("Сохранять авторские пометки", vm.preferences.includeNotes) { vm.savePreferences(vm.preferences.copy(includeNotes = it)) }
                    Button(onClick = { vm.prepareExport(false); markdown.launch("${vm.current?.title ?: "document"}.md") }, modifier = Modifier.fillMaxWidth()) { Text("Сохранить Markdown") }
                    OutlinedButton(onClick = { vm.prepareExport(true); plain.launch("${vm.current?.title ?: "document"}.txt") }, modifier = Modifier.fillMaxWidth()) { Text("Сохранить TXT") }
                    TextButton(onClick = { clipboard.setText(AnnotatedString(vm.exportText())); vm.error = "Текст скопирован" }) { Text("Копировать Markdown") }
                    TextButton(onClick = { clipboard.setText(AnnotatedString(vm.exportText(true))); vm.error = "Текст скопирован" }) { Text("Копировать TXT") }
                    TextButton(onClick = { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/markdown").putExtra(Intent.EXTRA_TEXT, vm.exportText()), "Поделиться текстом")) }) { Text("Поделиться через Android") }
                }
            }
        }
    }
    when (confirm) {
        "system-network" -> AlertDialog(onDismissRequest = { confirm = "" }, title = { Text("Системное распознавание") }, text = { Text("Выбранный Android/Google-сервис может передавать звук в сеть. Его локальность и длительность сеанса зависят от ОС. Приложение не сохраняет исходное аудио этого сервиса. Локальный Vosk и on-device — отдельные профили.") }, confirmButton = { TextButton(onClick = { confirm = ""; if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) vm.startCapture() else permission.launch(Manifest.permission.RECORD_AUDIO) }) { Text("Разрешить этот сеанс") } }, dismissButton = { TextButton(onClick = { confirm = "" }) { Text("Отмена") } })
        "correct", "correct-selection" -> AlertDialog(onDismissRequest = { confirm = "" }, title = { Text("Отправить текст корректору?") }, text = { Text("${if (confirm == "correct-selection") "Только явно выделенный фрагмент" else "Только необработанная стабильная диктовка"} и небольшой предыдущий контекст уйдут на ${vm.preferences.endpoint.ifBlank { "ещё не настроенный HTTPS API" }}. Звук не передаётся. Возможна плата провайдеру. Лексические правки — только через замечания и твой выбор.") }, confirmButton = { TextButton(onClick = { val selection = selectedCorrection; confirm = ""; if (selection != null && !selection.collapsed) vm.correct(selection.min, selection.max) else vm.correct() }) { Text("Отправить") } }, dismissButton = { TextButton(onClick = { confirm = "" }) { Text("Отмена") } })
        "rename" -> AlertDialog(onDismissRequest = { confirm = "" }, title = { Text("Название документа") }, text = { OutlinedTextField(rename, { rename = it }, singleLine = true) }, confirmButton = { TextButton(onClick = { vm.rename(rename); confirm = "" }) { Text("Сохранить") } }, dismissButton = { TextButton(onClick = { confirm = "" }) { Text("Отмена") } })
        "trash" -> AlertDialog(onDismissRequest = { confirm = "" }, title = { Text("Убрать в корзину?") }, text = { Text("Документ исчезнет из библиотеки. Его файл и аудио останутся в приватном хранилище; автоматического уничтожения нет. В тестовой версии восстановление корзины ещё не имеет UI — при сомнении сначала экспортируй.") }, confirmButton = { TextButton(onClick = { vm.trashCurrent(); confirm = "" }) { Text("В корзину") } }, dismissButton = { TextButton(onClick = { confirm = "" }) { Text("Отмена") } })
    }
}

@Composable private fun Notice(vm: AuthorViewModel) { Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) { Text(vm.error, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall); IconButton(onClick = vm::clearError) { Text("×") } } }

@Composable private fun Library(vm: AuthorViewModel, modifier: Modifier) {
    var query by remember { mutableStateOf("") }
    Column(modifier.padding(horizontal = 20.dp)) {
        Button(onClick = vm::create, enabled = !vm.loading, modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag("new-document")) { Text("Новый документ") }
        OutlinedTextField(query, { query = it }, label = { Text("Поиск по названию и тексту") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
        if (vm.loading) CircularProgressIndicator(Modifier.padding(20.dp))
        if (!vm.loading && vm.books.isEmpty()) Text("Здесь будут твои тексты. Выбери STT-профиль в настройках или начни с клавиатуры.", Modifier.padding(vertical = 24.dp), fontFamily = FontFamily.Serif)
        val list = vm.books.filter { it.title.contains(query, true) || it.document.text.contains(query, true) }.sortedByDescending { it.updatedAt }
        LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
            itemsIndexed(list, key = { _, book -> book.id }) { index, book ->
                Column(Modifier.fillMaxWidth().clickable { vm.open(book) }.testTag("document-row-$index").padding(vertical = 16.dp)) {
                    Text(book.title, fontFamily = FontFamily.Serif, fontSize = 21.sp)
                    Text(book.document.text.replace('\n', ' ').take(110).ifBlank { "Пустой документ" }, maxLines = 2, style = MaterialTheme.typography.bodySmall)
                    Text("${formatDate(book.updatedAt)} · ${if (book.document.correctionSnapshot().isEmpty()) "сохранён" else "черновик"}", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 6.dp))
                }
                HorizontalDivider(thickness = .5.dp)
            }
        }
    }
}

@Composable private fun Reader(vm: AuthorViewModel, modifier: Modifier) {
    val context = LocalContext.current
    val markwon = remember { Markwon.create(context) }
    val ink = MaterialTheme.colorScheme.onBackground.toArgb()
    Box(modifier.testTag("reading").verticalScroll(rememberScrollState()).padding(24.dp)) {
        AndroidView(factory = { TextView(it).apply { setTextIsSelectable(true); setPadding(0, 0, 0, 0) } }, update = { view -> view.setTextColor(ink); view.textSize = vm.preferences.fontSize; view.setLineSpacing(0f, vm.preferences.lineHeight); view.typeface = android.graphics.Typeface.create(if (vm.preferences.font == "sans") "sans-serif" else if (vm.preferences.font == "mono") "monospace" else "serif", android.graphics.Typeface.NORMAL); markwon.setMarkdown(view, vm.text) })
    }
}

@Composable private fun Toggle(label: String, checked: Boolean, change: (Boolean) -> Unit) { Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) { Text(label, Modifier.weight(1f)); Switch(checked, change) } }
@OptIn(ExperimentalLayoutApi::class) @Composable private fun FlowButtons(labels: List<String>, action: (String) -> Unit) { FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { labels.forEach { label -> OutlinedButton(onClick = { action(label) }) { Text(label) } } } }
private fun panelTitle(value: String) = when (value) { "settings" -> "Настройки"; "models" -> "STT и модели"; "format" -> "Форматирование"; "history" -> "История версий"; "suggestions" -> "Замечания"; "export" -> "Экспорт"; "audio" -> "Исходное аудио"; "licenses" -> "Компоненты и лицензии"; "diagnostics" -> "Диагностика"; else -> "" }
private fun formatDate(value: Long): String = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(value))

@Composable private fun SettingsPanel(vm: AuthorViewModel) {
    var p by remember { mutableStateOf(vm.preferences) }
    var key by remember { mutableStateOf(vm.apiKey()) }
    Text("Оформление", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
    FlowButtons(listOf("Светлая", "Тёмная", "Системная")) { p = p.copy(theme = when (it) { "Светлая" -> "light"; "Тёмная" -> "dark"; else -> "system" }) }
    Text("Тема: ${p.theme} · размер ${p.fontSize.toInt()} sp")
    Slider(p.fontSize, { p = p.copy(fontSize = it) }, valueRange = 14f..34f)
    Text("Межстрочный интервал: ${"%.2f".format(p.lineHeight)}")
    Slider(p.lineHeight, { p = p.copy(lineHeight = it) }, valueRange = 1.2f..2.2f)
    FlowButtons(listOf("Книжный", "Без засечек", "Моно")) { p = p.copy(font = when (it) { "Без засечек" -> "sans"; "Моно" -> "mono"; else -> "serif" }) }
    Toggle("Анимация каретки", p.animation) { p = p.copy(animation = it) }
    Text("Настройка уменьшенных движений ОС также учитывается. IME composing и большие вставки не задерживаются ради эффекта.", style = MaterialTheme.typography.bodySmall)
    Toggle("Хранить исходное аудио Vosk", p.saveAudio) { p = p.copy(saveAudio = it) }
    Text("Выключение относится к будущим сеансам, не удаляет уже сохранённый звук. Системный STT не предоставляет приложению исходное аудио.", style = MaterialTheme.typography.bodySmall)
    Button(onClick = { vm.savePreferences(p, key); vm.panel = "models" }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) { Text("Сохранить и выбрать STT") }
    HorizontalDivider()
    Text("Косметический корректор · HTTPS", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
    OutlinedTextField(p.endpoint, { p = p.copy(endpoint = it) }, label = { Text("Base URL, например https://host/v1") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
    OutlinedTextField(p.correctionModel, { p = p.copy(correctionModel = it) }, label = { Text("Модель корректора") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
    OutlinedTextField(key, { key = it }, label = { Text("API-ключ · Android Keystore") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
    TextButton(onClick = { key = "" }) { Text("Очистить ключ при сохранении") }
    Text("У ожидания ответа модели нет лимита. Чтобы остановить обработку, нажми кнопку отмены в редакторе.", style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(p.userPrompt, { p = p.copy(userPrompt = it.take(CORRECTION_PROMPT_LIMIT)) },
        label = { Text("Промпт обработки текста") },
        supportingText = { Text("Например: чаще разделяй длинные предложения. Защита авторского текста остаётся. ${p.userPrompt.length}/$CORRECTION_PROMPT_LIMIT") },
        modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 5)
    OutlinedTextField(p.suggestionPrompt, { p = p.copy(suggestionPrompt = it.take(CORRECTION_PROMPT_LIMIT)) },
        label = { Text("Промпт замечаний") },
        supportingText = { Text("Например: отмечай ошибки диктовки и повторы, не предлагай менять стиль. ${p.suggestionPrompt.length}/$CORRECTION_PROMPT_LIMIT") },
        modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 5)
    OutlinedTextField(p.authorWords, { p = p.copy(authorWords = it) }, label = { Text("Авторские слова · по одному в строке") }, modifier = Modifier.fillMaxWidth(), minLines = 3)
    OutlinedTextField(p.technicalWords, { p = p.copy(technicalWords = it) }, label = { Text("Технические термины · слово=написание") }, modifier = Modifier.fillMaxWidth(), minLines = 3)
    Text("Словари защищают ответ корректора. Свободная Vosk-диктовка не ограничивается списком слов; переобучение и принудительная подмена терминов не выполняются.", style = MaterialTheme.typography.bodySmall)
    Text("Данные провайдера хранятся только здесь. Ключ шифруется AES-GCM; резервное копирование приложения отключено. Запросы — только по действию. HTTP endpoint в этой сборке запрещён.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 12.dp))
    Button(onClick = { vm.savePreferences(p, key); vm.panel = "" }, modifier = Modifier.fillMaxWidth().testTag("save-settings")) { Text("Сохранить настройки") }
    TextButton(onClick = { vm.savePreferences(p, key); vm.testConnection() }) { Text("Проверить GET /models (без текста)") }
    if (vm.connectionStatus.isNotBlank()) Text(vm.connectionStatus)
    TextButton(onClick = { vm.panel = "licenses" }) { Text("Компоненты и лицензии") }
    TextButton(onClick = { vm.refreshDiagnostics(); vm.panel = "diagnostics" }) { Text("Диагностика") }
}

@Composable private fun DiagnosticsPanel(vm: AuthorViewModel, onExport: () -> Unit, onCopy: () -> Unit) {
    LaunchedEffect(Unit) { vm.refreshDiagnostics() }
    var confirmClear by remember { mutableStateOf(false) }
    Text("Журнал корректора, диктовки и моделей. Автоматически никуда не отправляется.")
    Text("Ключи, адреса серверов, текст и аудио не записываются. Старые записи вытесняются.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
    val hasEntries = vm.diagnosticsText.isNotBlank()
    OutlinedButton(onClick = onExport, enabled = hasEntries, modifier = Modifier.fillMaxWidth()) { Text("Выгрузить в файл") }
    OutlinedButton(onClick = onCopy, enabled = hasEntries, modifier = Modifier.fillMaxWidth()) { Text("Скопировать в буфер обмена") }
    Row {
        TextButton(onClick = vm::refreshDiagnostics) { Text("Обновить") }
        TextButton(onClick = { confirmClear = true }, enabled = hasEntries) { Text("Очистить") }
    }
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    val journal = vm.diagnosticsText
    if (journal.isBlank()) Text("Журнал пуст.")
    else SelectionContainer { Text(journal, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("diagnostics-journal")) }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Очистить журнал диагностики?") },
        text = { Text("Будут удалены только записи диагностики. Документы, история, настройки и ключ не затрагиваются.") },
        confirmButton = { TextButton(onClick = { vm.clearDiagnostics(); confirmClear = false }) { Text("Очистить") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Отмена") } },
    )
}

@Composable private fun ModelsPanel(vm: AuthorViewModel, onImport: () -> Unit, onTest: () -> Unit) {
    val context = LocalContext.current
    var url by remember { mutableStateOf("") }
    var sha by remember { mutableStateOf("") }
    var confirmDownload by remember { mutableStateOf(false) }
    var delete by remember { mutableStateOf<InstalledModel?>(null) }
    var confirmGigaAm by remember { mutableStateOf(false) }
    val enabled = !vm.isRecording && !vm.modelBusy && !vm.gigaAmDownloading
    Text("Движок, модель и профиль — разные сущности. Ни один профиль не выбран автоматически. Качество, RAM и нагрев на твоём телефоне ещё не измерены.")
    Text("Профиль", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
    fun selectProfile(id: String) { vm.savePreferences(vm.preferences.copy(profile = id)) }
    Choice("GigaAM v3 · русский с пунктуацией", "gigaam-v3", vm.preferences.profile, enabled && vm.gigaAmReady, ::selectProfile)
    if (!vm.gigaAmReady) {
        OutlinedButton(onClick = { confirmGigaAm = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text("Скачать GigaAM v3 · 170 МБ") }
    }
    if (vm.gigaAmDownloading) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Text("Загрузка и проверка GigaAM v3…")
    }
    if (confirmGigaAm) AlertDialog(
        onDismissRequest = { confirmGigaAm = false },
        title = { Text("Скачать GigaAM v3?") },
        text = { Text("Нужно около 500 МБ свободного места. Приложение скачает модель с GitHub и выберет её для диктовки. После этого распознавание работает без интернета; звук и текст не отправляются.") },
        confirmButton = { TextButton(onClick = { confirmGigaAm = false; vm.installGigaAm() }) { Text("Скачать") } },
        dismissButton = { TextButton(onClick = { confirmGigaAm = false }) { Text("Отмена") } },
    )
    Choice("Vosk · частичные 250 мс", "vosk-fast", vm.preferences.profile, enabled, ::selectProfile)
    Choice("Vosk · спокойное обновление 750 мс", "vosk-words", vm.preferences.profile, enabled, ::selectProfile)
    Text("Два локальных профиля используют выбранную ниже совместимую акустическую модель. Это не две разные модели и не рейтинг качества.", style = MaterialTheme.typography.bodySmall)
    val device = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
    Choice(if (device) "Android on-device · наличие русского проверяется при старте" else "Android on-device · недоступен", "android-device", vm.preferences.profile, enabled && device, ::selectProfile)
    val pm = context.packageManager
    val services = remember { pm.queryIntentServices(Intent("android.speech.RecognitionService"), 0) }
    services.forEach { service ->
        val component = ComponentName(service.serviceInfo.packageName, service.serviceInfo.name).flattenToString()
        Choice("${service.loadLabel(pm)} · системный, возможна сеть", "android-system:$component", vm.preferences.profile, enabled, ::selectProfile)
    }
    if (services.isEmpty()) Choice("Android default · ${if (SpeechRecognizer.isRecognitionAvailable(context)) "системный" else "сервис отсутствует"}", "android-system", vm.preferences.profile, enabled && SpeechRecognizer.isRecognitionAvailable(context), ::selectProfile)
    Text("Системные сервисы: короткие фразы, без обещания непрерывных 10 минут или app-owned аудио. Обычный Google/Android может использовать сеть; предупреждение перед каждым сеансом. Без скрытого fallback.", style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = { try { vm.systemVoiceSettings() } catch (_: Exception) { vm.error = "Системный экран настройки речи недоступен" } }) { Text("Открыть настройки речи Android") }
    HorizontalDivider(Modifier.padding(vertical = 12.dp))
    Text("Установленные модели · Vosk 0.3.75", style = MaterialTheme.typography.titleMedium)
    if (vm.installed.isEmpty()) Text("Локальных моделей пока нет. Установи из каталога или импортируй совместимый пакет.")
    vm.installed.forEach { model ->
        Choice(model.name, model.id, vm.preferences.modelId, enabled) { vm.savePreferences(vm.preferences.copy(modelId = it)) }
        Text("${model.language} · ${model.version} · ${model.sampleRate} Hz · ${model.bytes / 1024 / 1024} МиБ · ${model.license}", style = MaterialTheme.typography.bodySmall)
        TextButton(onClick = { delete = model }, enabled = enabled) { Text("Удалить модель") }
    }
    TextButton(onClick = { vm.savePreferences(vm.preferences.copy(modelId = "")) }, enabled = enabled) { Text("Явно очистить выбор модели") }
    Button(onClick = onTest, enabled = enabled && vm.preferences.profile.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Проверить голосом") }
    Text("Проверка добавит настоящую диктовку в открытый документ. Модели ОС управляются ОС, их файлы приложение не удаляет.", style = MaterialTheme.typography.bodySmall)
    Text("Каталог", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 20.dp))
    Text("Vosk small RU 0.22 · русский · streaming · 16 kHz · Apache-2.0. Загрузка 46 236 750 байт, распаковка ~91 МБ; нужно от 180 МБ свободного места. SHA-256 закреплён, native загрузка проверяется до активации.", style = MaterialTheme.typography.bodySmall)
    OutlinedButton(onClick = { confirmDownload = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text("Загрузить / обновить RU 0.22") }
    OutlinedButton(onClick = onImport, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text("Импортировать ZIP через Android") }
    Text("Импорт: manifest.json + model/, schemaVersion=1, adapterId=vosk, architecture=vosk-kaldi, список размеров/SHA-256. Только данные и поддерживаемая архитектура; не произвольные ONNX/GGUF и не плагины с кодом. Происхождение пользовательского пакета ты проверяешь отдельно.", style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(url, { url = it }, label = { Text("HTTPS URL совместимого ZIP") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
    OutlinedTextField(sha, { sha = it.trim() }, label = { Text("SHA-256 архива") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
    TextButton(onClick = { vm.installModel(url = url, sha = sha) }, enabled = enabled && url.isNotBlank() && sha.length == 64) { Text("Загрузить свой пакет по ссылке") }
    Text("Свободно в хранилище: ${context.filesDir.usableSpace / 1024 / 1024} МиБ. Ссылки-перенаправления не принимаются; укажи конечный HTTPS URL.", style = MaterialTheme.typography.bodySmall)
    if (vm.modelBusy) { LinearProgressIndicator(Modifier.fillMaxWidth()); Text("Загружено ${vm.modelProgress / 1024} КиБ · проверка и native probe могут занять время"); TextButton(onClick = { vm.modelManager.cancel() }) { Text("Отменить загрузку") } }
    if (confirmDownload) AlertDialog(onDismissRequest = { confirmDownload = false }, title = { Text("Загрузить модель?") }, text = { Text("Приложение обратится только к alphacephei.com за моделью. Документы и звук не отправляются. 46,2 МБ загрузки, установка около 91 МБ. Само распознавание после установки — офлайн.") }, confirmButton = { TextButton(onClick = { confirmDownload = false; vm.installModel() }) { Text("Загрузить") } }, dismissButton = { TextButton(onClick = { confirmDownload = false }) { Text("Отмена") } })
    delete?.let { model -> AlertDialog(onDismissRequest = { delete = null }, title = { Text("Удалить ${model.name}?") }, text = { Text("Документы, история и аудио не затрагиваются. Для активной модели сначала явно очисти выбор или выбери другую; переключения на другой движок не будет.") }, confirmButton = { TextButton(onClick = { vm.deleteModel(model.id); delete = null }) { Text("Удалить") } }, dismissButton = { TextButton(onClick = { delete = null }) { Text("Отмена") } }) }
}

@Composable private fun Choice(label: String, id: String, selected: String, enabled: Boolean, choose: (String) -> Unit) { Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled) { choose(id) }, verticalAlignment = Alignment.CenterVertically) { RadioButton(selected == id, onClick = { choose(id) }, enabled = enabled); Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium) } }

@Composable private fun HistoryPanel(vm: AuthorViewModel) {
    val book = vm.current ?: return
    var selected by remember { mutableIntStateOf(-1) }
    var restore by remember { mutableIntStateOf(-1) }
    Text("Снимки не удаляются при восстановлении. Undo/Redo текущего ввода — в форматировании.")
    if (book.history.isEmpty()) Text("История появится после паузы, ручной правки или коррекции.")
    book.history.indices.reversed().forEach { index ->
        val version = book.history[index]
        TextButton(onClick = { selected = index }) { Text("${index + 1}. ${formatDate(version.createdAt)} · ${version.reason}") }
        if (selected == index) {
            DiffBlock(version.segments.joinToString("") { it.text }, vm.text)
            OutlinedButton(onClick = { restore = index }, enabled = !vm.isRecording) { Text("Восстановить как новую версию") }
        }
    }
    if (restore >= 0) AlertDialog(onDismissRequest = { restore = -1 }, title = { Text("Восстановить версию ${restore + 1}?") }, text = { Text("Текущая версия останется в истории, восстановление создаст новый снимок.") }, confirmButton = { TextButton(onClick = { vm.restore(restore); restore = -1; selected = -1 }) { Text("Восстановить") } }, dismissButton = { TextButton(onClick = { restore = -1 }) { Text("Отмена") } })
}

@Composable private fun SuggestionsPanel(vm: AuthorViewModel) {
    vm.tick
    val notes = vm.current?.suggestions?.toList().orEmpty()
    if (notes.isEmpty()) Text("Замечаний нет. Это нормальный результат — необычное слово не ошибка.")
    notes.forEach { note ->
        val current = vm.noteCurrent(note)
        Text(if (current) note.reason else "Устарело: текст уже изменён. ${note.reason}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 16.dp))
        DiffBlock(note.original, note.replacement)
        Row { TextButton(onClick = { vm.acceptNote(note) }, enabled = current) { Text("Заменить") }; TextButton(onClick = { vm.dismissNote(note) }) { Text("Оставить моё") } }
        TextButton(onClick = { vm.rememberWord(note) }) { Text("Запомнить как авторское слово") }
        HorizontalDivider()
    }
}

@Composable private fun DiffBlock(before: String, after: String) {
    var prefix = 0
    while (prefix < minOf(before.length, after.length) && before[prefix] == after[prefix]) prefix++
    var suffix = 0
    while (suffix < minOf(before.length - prefix, after.length - prefix) && before[before.lastIndex - suffix] == after[after.lastIndex - suffix]) suffix++
    SelectionContainer {
        Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)).padding(12.dp)) {
            Text("Сравнение рассчитано приложением, не моделью", style = MaterialTheme.typography.labelSmall)
            if (before == after) Text("Текст совпадает", modifier = Modifier.padding(top = 8.dp))
            else {
                Text("Удалено", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
                Text(before.substring(prefix, before.length - suffix).ifEmpty { "(ничего)" }, fontFamily = FontFamily.Monospace)
                Text("Добавлено", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                Text(after.substring(prefix, after.length - suffix).ifEmpty { "(ничего)" }, fontFamily = FontFamily.Monospace)
            }
            Text("Исходный текст:\n$before", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
        }
    }
}
