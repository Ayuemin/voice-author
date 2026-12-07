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
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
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
import okhttp3.HttpUrl.Companion.toHttpUrl

class MainActivity : ComponentActivity() {
    val author: AuthorViewModel by viewModels()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val dark = when (author.preferences.theme) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
            val colors = remember(dark) { workspaceColors(dark) }
            DisposableEffect(dark) {
                val transparent = android.graphics.Color.TRANSPARENT
                val bars = if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, 0x66000000)
                enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
                onDispose { }
            }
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
    val drawer = rememberLibraryDrawerState()
    // A start blocked on the system confirmation or the permission prompt; it runs with the same
    // already-resolved target once allowed. Held in a remembered slot because the launcher's result
    // can arrive after a recomposition has reinstalled a plain local.
    val startBlocked = remember { arrayOfNulls<(() -> Unit)>(1) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val blocked = startBlocked[0]
        startBlocked[0] = null
        if (granted && blocked != null) blocked() else vm.microphoneDenied()
    }
    /**
     * Starts [mode] with a destination already resolved by the caller ([target] `null` means the
     * document end). The system confirmation asks no target, so it is passed in instead of being
     * resolved here and consumed by a session that would never start.
     */
    fun requestCapture(mode: CaptureMode, target: UserCaretTarget?) {
        val start = { vm.tapCapture(mode, target?.start, target?.end) }
        startBlocked[0] = start
        when {
            vm.reading -> scope.launch { vm.reading = false }
            vm.preferences.profile.startsWith("android-system") -> confirm = "system-network"
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> start()
            else -> permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    /**
     * One tap per capture start: the explicit target is taken once here, and only when this tap
     * starts a mode that is not the running one — never while a session stops. Dictation needs the
     * target recorded in the revision it will be inserted into, so it falls back to the document
     * end once the text has advanced, as [EditorActions.takeCaptureTarget] documents.
     */
    fun tapCapture(mode: CaptureMode) {
        val starting = vm.captureMode != mode
        requestCapture(mode, if (starting) editor.takeCaptureTarget(requireSameRevision = mode == CaptureMode.DICTATION) else null)
    }
    /**
     * One voice button: stops only a session in this mode that is not already stopping, otherwise
     * starts or switches through a single [tapCapture]. [EditorActions.takeCaptureTarget] is
     * one-shot, so a tap that merely stops or re-queues must not take it.
     */
    fun voiceButton(mode: CaptureMode) {
        if (vm.captureMode == mode && !vm.captureTransitioning) vm.stopCapture() else tapCapture(mode)
    }
    /**
     * The document-end dictation, kept for the model test. A tap on a session that already records
     * dictation stops it, exactly like the labelled button it stands for.
     */
    fun requestMicrophone() {
        if (vm.captureMode == CaptureMode.DICTATION) voiceButton(CaptureMode.DICTATION) else requestCapture(CaptureMode.DICTATION, null)
    }
    // Voice editing is only offered where settings could actually send; T03 wires the request.
    val commandAvailable = vm.preferences.profile.isNotBlank() &&
        commandEndpointReady(vm.preferences.endpoint, vm.connectionStatus) && vm.apiKey().isNotBlank()
    // A command start is also refused once the screen has moved on; no target is taken then. While a
    // command session runs (stopping included) its own button always stays tappable, like dictation.
    val commanding = vm.captureMode == CaptureMode.COMMAND
    val commandStartable = commandAvailable && !vm.reading && !vm.correcting && vm.current != null
    // T03: one aggregated command is published only after an explicit stop; nothing applies it yet.
    val completedCommand = remember(vm.pendingCommand) { vm.pendingCommand }
    val commandNote = when {
        commandAvailable && completedCommand == null -> ""
        commandAvailable -> "Правка записана: ${completedCommand?.text?.take(80).orEmpty()}. Отправь её кнопкой «Отправить правку» в очереди редактора."
        else -> "Недоступно: нужны настройка правки и сеть"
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
    fun backFromPanel() { vm.panel = if (vm.panel.startsWith("settings/")) "settings" else "" }
    val settingsPage = vm.panel == "settings" || vm.panel.startsWith("settings/")
    BackHandler(enabled = vm.panel.isNotEmpty() || vm.current != null) {
        when { vm.panel.isNotEmpty() -> backFromPanel(); vm.reading -> vm.reading = false; else -> vm.library() }
    }
    Box(Modifier.fillMaxSize()) {
    LibraryDrawer(drawer, modifier = Modifier.testTag("writing-workspace"), gesturesEnabled = vm.current != null && vm.panel.isEmpty() && confirm.isEmpty(), sheetContent = {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            LibraryHeader(onSettings = { drawer.close(); vm.panel = "settings" }, onClose = { drawer.close() })
            Library(vm, Modifier.weight(1f), onSelected = { drawer.close() })
        }
    }) {
    Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            if (vm.current == null) {
                LibraryHeader(onSettings = { vm.panel = "settings" })
                if (vm.error.isNotBlank()) Notice(vm)
                Library(vm, Modifier.weight(1f))
            } else {
                Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { drawer.open() }, modifier = Modifier.semantics { contentDescription = "Библиотека" }) { WorkspaceGlyph(WorkspaceIcon.Library) }
                    Column(Modifier.weight(1f).clickable { rename = vm.current?.title.orEmpty(); confirm = "rename" }) {
                        Text(vm.current?.title.orEmpty(), maxLines = 1, style = MaterialTheme.typography.titleSmall)
                        Text(vm.saveStatus, style = MaterialTheme.typography.labelSmall)
                    }
                    IconButton(onClick = { vm.reading = !vm.reading }, modifier = Modifier.semantics { contentDescription = if (vm.reading) "Редактирование" else "Чтение" }) { WorkspaceGlyph(if (vm.reading) WorkspaceIcon.Edit else WorkspaceIcon.Book) }
                    Box {
                        IconButton(onClick = { overflow = true }, modifier = Modifier.semantics { contentDescription = "Меню" }) { Text("⋮", fontSize = 28.sp) }
                        DropdownMenu(expanded = overflow, onDismissRequest = { overflow = false }) {
                            // Settings, models and diagnostics have one route: the library header ⚙.
                            // Formatting and suggestions are bottom toolbar buttons in both reading and
                            // editing, so the menu no longer repeats them. Voice capture is the labelled
                            // toolbar group only; nothing here starts or stops a session.
                            DropdownMenuItem(text = { Text("История") }, onClick = { overflow = false; vm.panel = "history" })
                            DropdownMenuItem(text = { Text("Экспорт статьи") }, onClick = { overflow = false; vm.panel = "export" })
                            DropdownMenuItem(text = { Text("Обработать выделение") }, onClick = { overflow = false; selectedCorrection = editor.selection; confirm = "correct-selection" }, enabled = !vm.reading && !editor.selection.collapsed)
                            // Reading mode hides the editing strip, so a pending rebuild and its open
                            // questions are also reachable through this reserved menu item.
                            DropdownMenuItem(text = { Text("Переделка статьи") }, onClick = { overflow = false; vm.panel = "rebuild" }, enabled = vm.current != null)
                            DropdownMenuItem(text = { Text("Исходное аудио") }, onClick = { overflow = false; vm.panel = "audio" })
                            DropdownMenuItem(text = { Text("Переименовать") }, onClick = { overflow = false; rename = vm.current?.title.orEmpty(); confirm = "rename" })
                            DropdownMenuItem(text = { Text("В корзину") }, onClick = { overflow = false; confirm = "trash" }, enabled = !vm.isRecording && !vm.correcting)
                        }
                    }
                }
                HorizontalDivider(thickness = .5.dp, color = MaterialTheme.colorScheme.outline.copy(alpha = .3f))
                if (vm.error.isNotBlank()) Notice(vm)
                // A pending rebuild is never applied implicitly: the bar only says that a candidate
                // waits for the author's decision and opens the review panel.
                val pendingRebuild = vm.current?.rebuildAttempts?.lastOrNull { it.status == RebuildStatus.Pending }
                val rebuildQuestions = pendingRebuild?.questions.orEmpty().any {
                    it.visible && (it.status == RebuildQuestionStatus.Open || it.status == RebuildQuestionStatus.Deferred)
                }
                if (pendingRebuild != null && !vm.reading) {
                    RebuildPendingBar(hasQuestions = rebuildQuestions, onOpen = { vm.panel = "rebuild" })
                }
                if (!vm.reading) EditorStatusStrip(vm, editor)
                // Page work area: the only place a rightward swipe may open the library drawer,
                // in both editing and reading mode. The header and toolbar stay outside it.
                PageBackdrop(vm.preferences.activeArtwork(), Modifier.weight(1f).fillMaxWidth().libraryDrawerPage(drawer).testTag("page-region")) {
                    key(vm.current?.id) {
                        if (vm.reading) Reader(vm, Modifier.fillMaxSize()) else MechanismEditor(vm, editor, Modifier.fillMaxSize())
                    }
                }
                var elapsed by remember { mutableLongStateOf(0) }
                LaunchedEffect(vm.capture, vm.recordingStarted) { while (vm.capture == SpeechState.RECORDING) { elapsed = ((System.currentTimeMillis() - vm.recordingStarted) / 1000).coerceAtLeast(0); delay(1000) } }
                val rawCount = vm.current?.document?.correctionSnapshot()?.size ?: 0
                val status = when { vm.capture == SpeechState.LOADING -> "Подготовка распознавания…"; vm.capture == SpeechState.RECORDING -> "● ${elapsed / 60}:${(elapsed % 60).toString().padStart(2, '0')} · ${if (vm.preferences.profile.startsWith("vosk") || vm.preferences.profile in setOf("android-device", "gigaam-v3")) "локально" else "системный сервис · возможна сеть"}"; else -> "${Regex("\\S+").findAll(vm.text).count()} слов · ${vm.text.length} знаков · черновых: $rawCount" }
                Text(if (vm.partial.isNotBlank()) "Гипотеза: ${vm.partial.take(120)}" else captureStatusLine(vm.captureMode, vm.captureTransitioning, commandNote).ifBlank { status }, Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 3.dp), maxLines = 2, style = MaterialTheme.typography.labelSmall)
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
                    onRecord = { voiceButton(CaptureMode.DICTATION) },
                    captureMode = vm.captureMode,
                    dictateEnabled = !vm.reading && vm.current != null,
                    commandEnabled = commanding || commandStartable,
                    commandDisabledReason = if (commandAvailable) "Недоступно: редактор занят или открыто чтение" else "Недоступно: нужны настройка правки и сеть",
                    onDictate = { voiceButton(CaptureMode.DICTATION) },
                    // T03 consumes the published draft; nothing is sent or applied here.
                    onCommand = { if (commanding || commandStartable) voiceButton(CaptureMode.COMMAND) },
                )
            }
        }
    }
    }
    val renderPanel: @Composable (String) -> Unit = { page ->
            val route = page.removePrefix("settings/")
            when (route) {
                "settings" -> WorkspaceSettingsHome { child -> vm.panel = "settings/$child" }
                "appearance" -> AppearanceSettings(vm)
                "assistant" -> AssistantSettingsPanel(vm)
                "rebuild" -> {
                    val pending = vm.rebuildAttempts.lastOrNull { it.status == RebuildStatus.Pending }
                    val attempt = pending ?: vm.rebuildAttempts.lastOrNull()
                    if (attempt == null) {
                        Text("Переделок пока нет. Переделка готовит новый вариант статьи и показывает его до применения.")
                        Button(onClick = { vm.startRebuild() }, enabled = !vm.rebuildBusy && vm.current != null, modifier = Modifier.testTag("rebuild-start")) {
                            Text("Переделать статью")
                        }
                    } else {
                        RebuildReviewPanel(
                            attempt = attempt,
                            currentText = vm.text,
                            onApply = { vm.applyRebuild(attempt.id) },
                            onDecline = { vm.declineRebuild(attempt.id) },
                            onClarify = { clarification -> vm.clarifyRebuild(attempt.id, clarification) },
                            onAnswerQuestion = { question, text -> vm.answerQuestion(attempt.id, question.id, text) },
                            onDeferQuestion = { question -> vm.deferQuestion(attempt.id, question.id) },
                        )
                    }
                    if (vm.rebuildBusy) Text("Идёт переделка…", style = MaterialTheme.typography.bodySmall)
                    vm.rebuildStatus.takeIf { it.isNotBlank() }?.let { status ->
                        Text(status, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("rebuild-status"))
                    }
                }
                "correction" -> CorrectionSettingsPanel(vm)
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
                "export" -> if (settingsPage) {
                    Text("Параметры действуют на выгрузку текущей статьи из меню документа.", style = MaterialTheme.typography.bodySmall)
                    Toggle("Сохранять авторские пометки", vm.preferences.includeNotes) { vm.savePreferences(vm.preferences.copy(includeNotes = it)) }
                    Text("Экспорт не содержит статусов, ключей, истории и служебных ID.", style = MaterialTheme.typography.bodySmall)
                } else {
                    Text("Выгрузка текущей статьи. Параметры экспорта — в общих настройках библиотеки.", style = MaterialTheme.typography.bodySmall)
                    if (vm.current != null) {
                    Button(onClick = { vm.prepareExport(false); markdown.launch("${vm.current?.title ?: "document"}.md") }, modifier = Modifier.fillMaxWidth()) { Text("Сохранить Markdown") }
                    OutlinedButton(onClick = { vm.prepareExport(true); plain.launch("${vm.current?.title ?: "document"}.txt") }, modifier = Modifier.fillMaxWidth()) { Text("Сохранить TXT") }
                    TextButton(onClick = { clipboard.setText(AnnotatedString(vm.exportText())); vm.error = "Текст скопирован" }) { Text("Копировать Markdown") }
                    TextButton(onClick = { clipboard.setText(AnnotatedString(vm.exportText(true))); vm.error = "Текст скопирован" }) { Text("Копировать TXT") }
                    TextButton(onClick = { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/markdown").putExtra(Intent.EXTRA_TEXT, vm.exportText()), "Поделиться текстом")) }) { Text("Поделиться через Android") }
                    } else Text("Открой документ, чтобы выгрузить его текст.", style = MaterialTheme.typography.bodySmall)
                }
            }
    }
    if (settingsPage) {
        val route = vm.panel.removePrefix("settings/")
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { backFromPanel() }, modifier = Modifier.semantics { contentDescription = "Назад" }) { WorkspaceGlyph(WorkspaceIcon.Back) }
                    Text(if (route == "export") "Параметры экспорта" else panelTitle(route), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.headlineSmall)
                }
                if (vm.error.isNotBlank()) Notice(vm)
                AnimatedContent(route, Modifier.fillMaxWidth().weight(1f), transitionSpec = {
                    fadeIn(tween(160)) togetherWith fadeOut(tween(100))
                }, label = "settings page") { page ->
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        renderPanel(page)
                    }
                }
            }
        }
    } else if (vm.panel.isNotEmpty()) ModalBottomSheet(onDismissRequest = { vm.panel = "" }) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.90f).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 32.dp).imePadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) { Text(panelTitle(vm.panel), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f)); TextButton(onClick = { vm.panel = "" }) { Text("Закрыть") } }
            renderPanel(vm.panel)
        }
    }
    }
    when (confirm) {
        // Dismissing the confirmation cancels the start, so its one-shot target is not kept either.
        "system-network" -> AlertDialog(onDismissRequest = { confirm = ""; startBlocked[0] = null }, title = { Text("Системное распознавание") }, text = { Text("Выбранный Android/Google-сервис может передавать звук в сеть. Его локальность и длительность сеанса зависят от ОС. Приложение не сохраняет исходное аудио этого сервиса. Локальный Vosk и on-device — отдельные профили.") }, confirmButton = { TextButton(onClick = {
            confirm = ""
            // The confirmed session starts with the target resolved at tap time. When the slot is
            // empty (a downgrade after the API-29 prompt) the confirmed start is still dictation.
            val blocked = startBlocked[0]
            if (blocked == null) requestMicrophone()
            else if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) blocked()
            else permission.launch(Manifest.permission.RECORD_AUDIO)
        }) { Text("Разрешить этот сеанс") } }, dismissButton = { TextButton(onClick = { confirm = ""; startBlocked[0] = null }) { Text("Отмена") } })
        "correct", "correct-selection" -> AlertDialog(onDismissRequest = { confirm = "" }, title = { Text("Отправить текст корректору?") }, text = { Text("${if (confirm == "correct-selection") "Только явно выделенный фрагмент" else "Только необработанная стабильная диктовка"} и небольшой предыдущий контекст уйдут на ${vm.preferences.endpoint.ifBlank { "ещё не настроенный HTTPS API" }}. Звук не передаётся. Возможна плата провайдеру. Лексические правки — только через замечания и твой выбор.") }, confirmButton = { TextButton(onClick = { val selection = selectedCorrection; confirm = ""; if (selection != null && !selection.collapsed) vm.correct(selection.min, selection.max) else vm.correct() }) { Text("Отправить") } }, dismissButton = { TextButton(onClick = { confirm = "" }) { Text("Отмена") } })
        "rename" -> AlertDialog(onDismissRequest = { confirm = "" }, title = { Text("Название документа") }, text = { OutlinedTextField(rename, { rename = it }, singleLine = true) }, confirmButton = { TextButton(onClick = { vm.rename(rename); confirm = "" }) { Text("Сохранить") } }, dismissButton = { TextButton(onClick = { confirm = "" }) { Text("Отмена") } })
        "trash" -> AlertDialog(onDismissRequest = { confirm = "" }, title = { Text("Убрать в корзину?") }, text = { Text("Документ исчезнет из библиотеки. Его файл и аудио останутся в приватном хранилище; автоматического уничтожения нет. В тестовой версии восстановление корзины ещё не имеет UI — при сомнении сначала экспортируй.") }, confirmButton = { TextButton(onClick = { vm.trashCurrent(); confirm = "" }) { Text("В корзину") } }, dismissButton = { TextButton(onClick = { confirm = "" }) { Text("Отмена") } })
    }
}

/**
 * The one-shot caret/range a start was tapped with, resolved into the request shape T03 needs. A
 * stale or out-of-document target leaves the command to the document end, exactly like dictation.
 */
internal fun CommandDraft?.explicitTarget(documentId: String, revision: Long, text: String): EditorTarget? {
    val draft = this ?: return null
    val start = draft.start ?: return null
    val end = draft.end ?: start
    val target = UserCaretTarget(documentId, revision, start, end)
    if (!target.isWithin(text.length) || start == end) return null
    return EditorTarget(start, end, text.substring(start, end))
}

/**
 * True only for settings that could actually send a voice edit: an HTTPS endpoint and the separate
 * editor model configured, a connection test that did not fail, and a stored key. A failed test and
 * a still unverified endpoint keep the command disabled rather than offering a button that cannot work.
 */
internal fun commandEndpointReady(endpoint: String, connectionStatus: String): Boolean {
    val url = runCatching { endpoint.trimEnd('/').removeSuffix("/chat/completions").toHttpUrl() }.getOrNull() ?: return false
    if (!url.isHttps || url.username.isNotBlank() || url.password.isNotBlank() || url.query != null) return false
    return connectionStatus.isBlank() || connectionStatus.startsWith("GET /models: HTTP 2")
}

/** Mode and transition wording for the status line; blank when idle and nothing needs saying. */
internal fun captureStatusLine(mode: CaptureMode?, transitioning: Boolean, commandNote: String): String = when {
    mode == null -> if (commandNote.startsWith("Правка записана")) commandNote else ""
    transitioning && mode == CaptureMode.DICTATION -> "Останавливаю диктовку…"
    transitioning -> "Завершаю правку…"
    mode == CaptureMode.COMMAND -> if (commandNote.startsWith("Правка записана")) commandNote else "Правка: говори и заверши кнопкой «Дать правку»"
    else -> ""
}

@Composable private fun Notice(vm: AuthorViewModel) { Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) { Text(vm.error, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall); IconButton(onClick = vm::clearError) { Text("×") } } }

@Composable private fun LibraryHeader(onSettings: () -> Unit, onClose: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onClose != null) IconButton(onClick = onClose, modifier = Modifier.semantics { contentDescription = "К документу" }) { WorkspaceGlyph(WorkspaceIcon.Back) }
        Text("Библиотека", fontFamily = FontFamily.Serif, fontSize = 26.sp, modifier = Modifier.weight(1f).padding(start = 8.dp))
        IconButton(onClick = onSettings, modifier = Modifier.semantics { contentDescription = "Настройки" }) { WorkspaceGlyph(WorkspaceIcon.Settings) }
    }
}

@Composable private fun Library(vm: AuthorViewModel, modifier: Modifier, onSelected: () -> Unit = {}) {
    var query by remember { mutableStateOf("") }
    Column(modifier.padding(horizontal = 20.dp)) {
        OutlinedTextField(query, { query = it }, placeholder = { Text("Поиск по документам") }, leadingIcon = { WorkspaceGlyph(WorkspaceIcon.Search) },
            modifier = Modifier.fillMaxWidth().testTag("library-search"), singleLine = true, shape = RoundedCornerShape(16.dp))
        if (vm.loading) CircularProgressIndicator(Modifier.padding(20.dp))
        if (!vm.loading && vm.books.isEmpty()) Text("Здесь будут твои тексты. Выбери STT-профиль в настройках или начни с клавиатуры.", Modifier.padding(vertical = 24.dp), fontFamily = FontFamily.Serif)
        val list = vm.books.filter { it.title.contains(query, true) || it.document.text.contains(query, true) }.sortedByDescending { it.updatedAt }
        LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
            itemsIndexed(list, key = { _, book -> book.id }) { index, book ->
                Column(Modifier.fillMaxWidth().clickable(enabled = !vm.isRecording) {
                    if (vm.current?.id != book.id) vm.open(book)
                    onSelected()
                }.testTag("document-row-$index").padding(vertical = 16.dp)) {
                    Text(book.title, fontFamily = FontFamily.Serif, fontSize = 21.sp)
                    Text(book.document.text.replace('\n', ' ').take(110).ifBlank { "Пустой документ" }, maxLines = 2, style = MaterialTheme.typography.bodySmall)
                    Text("${formatDate(book.updatedAt)} · ${if (book.document.correctionSnapshot().isEmpty()) "сохранён" else "черновик"}", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 6.dp))
                }
                HorizontalDivider(thickness = .5.dp)
            }
        }
        Button(onClick = { vm.create(); onSelected() }, enabled = !vm.loading && !vm.isRecording,
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag("new-document")) {
            WorkspaceGlyph(WorkspaceIcon.Plus); Spacer(Modifier.width(6.dp)); Text("Новый документ")
        }
    }
}

@Composable private fun Reader(vm: AuthorViewModel, modifier: Modifier) {
    val context = LocalContext.current
    val markwon = remember { Markwon.create(context) }
    val ink = LocalPageInk.current.toArgb()
    val prefs = vm.preferences
    val typeface = remember(prefs.font) { PageFonts.androidTypeface(context, prefs.font) }
    Box(modifier.testTag("reading").verticalScroll(rememberScrollState()).padding(horizontal = prefs.pageMargins.dp, vertical = 24.dp)) {
        AndroidView(factory = { TextView(it).apply { setTextIsSelectable(true); setPadding(0, 0, 0, 0) } }, update = { view ->
            view.setTextColor(ink)
            view.setLinkTextColor(ink)
            view.textSize = prefs.fontSize + prefs.readingSizeAdjustment
            view.setLineSpacing(0f, prefs.lineHeight)
            view.typeface = typeface
            markwon.setMarkdown(view, vm.text)
        })
    }
}

@Composable private fun Toggle(label: String, checked: Boolean, change: (Boolean) -> Unit) { Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) { Text(label, Modifier.weight(1f)); Switch(checked, change) } }
@OptIn(ExperimentalLayoutApi::class) @Composable private fun FlowButtons(labels: List<String>, action: (String) -> Unit) { FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { labels.forEach { label -> OutlinedButton(onClick = { action(label) }) { Text(label) } } } }
private fun panelTitle(value: String) = when (value) { "settings" -> "Настройки"; "appearance" -> "Оформление"; "assistant" -> "Пишущий ассистент"; "rebuild" -> "Переделка статьи"; "correction" -> "Корректор и промпты"; "models" -> "Диктовка и модели"; "format" -> "Форматирование"; "history" -> "История версий"; "suggestions" -> "Замечания"; "export" -> "Экспорт статьи"; "audio" -> "Исходное аудио"; "licenses" -> "Компоненты и лицензии"; "diagnostics" -> "Диагностика"; else -> "" }
private fun formatDate(value: Long): String = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(value))

@Composable private fun CorrectionSettingsPanel(vm: AuthorViewModel) {
    var p by remember { mutableStateOf(vm.preferences) }
    var key by remember { mutableStateOf(vm.apiKey()) }
    Text("Косметический корректор · HTTPS", style = MaterialTheme.typography.titleMedium)
    OutlinedTextField(p.endpoint, { p = p.copy(endpoint = it) }, label = { Text("Base URL, например https://host/v1") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
    OutlinedTextField(p.correctionModel, { p = p.copy(correctionModel = it) }, label = { Text("Модель корректора") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
    OutlinedTextField(key, { key = it }, label = { Text("API-ключ · Android Keystore") }, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(), singleLine = true)
    TextButton(onClick = { key = "" }) { Text("Очистить ключ при сохранении") }
    Text("У ожидания ответа модели нет лимита. Чтобы остановить обработку, нажми кнопку отмены в редакторе.", style = MaterialTheme.typography.bodySmall)
    OutlinedTextField(p.userPrompt, { p = p.copy(userPrompt = it) },
        label = { Text("Промпт обработки текста") },
        supportingText = { Text("Например: чаще разделяй длинные предложения. Защита авторского текста остаётся.") },
        modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 5)
    OutlinedTextField(p.suggestionPrompt, { p = p.copy(suggestionPrompt = it) },
        label = { Text("Промпт замечаний") },
        supportingText = { Text("Например: отмечай ошибки диктовки и повторы, не предлагай менять стиль.") },
        modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 5)
    OutlinedTextField(p.authorWords, { p = p.copy(authorWords = it) }, label = { Text("Авторские слова · по одному в строке") }, modifier = Modifier.fillMaxWidth(), minLines = 3)
    OutlinedTextField(p.technicalWords, { p = p.copy(technicalWords = it) }, label = { Text("Технические термины · слово=написание") }, modifier = Modifier.fillMaxWidth(), minLines = 3)
    Text("Словари защищают ответ корректора. Свободная Vosk-диктовка не ограничивается списком слов; переобучение и принудительная подмена терминов не выполняются.", style = MaterialTheme.typography.bodySmall)
    Text("Данные провайдера хранятся только здесь. Ключ шифруется AES-GCM; резервное копирование приложения отключено. Запросы — только по действию. HTTP endpoint в этой сборке запрещён.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 12.dp))
    Button(onClick = { vm.savePreferences(p, key); vm.panel = "settings" }, modifier = Modifier.fillMaxWidth().testTag("save-settings")) { Text("Сохранить настройки") }
    TextButton(onClick = { vm.savePreferences(p, key); vm.testConnection() }) { Text("Проверить GET /models (без текста)") }
    if (vm.connectionStatus.isNotBlank()) Text(vm.connectionStatus)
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
    Toggle("Хранить исходное аудио локальной диктовки", vm.preferences.saveAudio) {
        vm.savePreferences(vm.preferences.copy(saveAudio = it))
    }
    Text("Применяется к будущим сеансам Vosk и GigaAM. Системное распознавание не сохраняет исходный звук.", style = MaterialTheme.typography.bodySmall)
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

/** Compact "a rebuild is waiting" line over the editor; it only opens the committed review panel. */
@Composable private fun RebuildPendingBar(hasQuestions: Boolean, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .clickable(onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .testTag("rebuild-pending"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (hasQuestions) "Переделка ждёт проверки · есть вопросы" else "Переделка ждёт проверки",
            Modifier.weight(1f),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        TextButton(onClick = onOpen) { Text("Проверить") }
    }
}

/**
 * Compact status of the durable editor queue. Counts come from [AuthorViewModel.editorQueue]; retry
 * is offered only for UNKNOWN/FAILED (a new attempt under a new id), discard for anything unresolved.
 * "Отправить очередь" is the one explicit send; nothing here applies text on its own.
 */
@Composable private fun EditorStatusStrip(vm: AuthorViewModel, editor: EditorActions) {
    vm.tick
    val queue = vm.editorQueue
    val pendingCommand = vm.pendingCommand
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow)
            .padding(horizontal = 16.dp, vertical = 4.dp).testTag("editor-queue"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (queue.isEmpty()) "Очередь редактора пуста" else "Очередь редактора: ${queue.size}",
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
            )
            // "↓ В конец" lives in the editor itself: MechanismEditor already renders it through the
            // host's [EditorActions.appendIntent], so the strip does not add a second live node.
            TextButton(
                onClick = { vm.drainEditorQueue() },
                enabled = queue.any { it.state == OutboxState.QUEUED },
                modifier = Modifier.testTag("editor-queue-send"),
            ) { Text("Отправить очередь") }
        }
        // The published command is not in the queue yet: sending it is the existing ViewModel path.
        if (pendingCommand != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Правка записана, ждёт отправки", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
                TextButton(
                    onClick = { vm.sendPendingCommand() },
                    modifier = Modifier.testTag("editor-queue-send-command"),
                ) { Text("Отправить правку") }
            }
        }
        queue.forEach { operation ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "${if (operation.kind == OutboxKind.COMMAND) "правка" else "диктовка"} · ${outboxStateLabel(operation.state)} · ${operation.text.take(40)}",
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 2,
                )
                if (operation.state == OutboxState.UNKNOWN || operation.state == OutboxState.FAILED) {
                    TextButton(onClick = { vm.retryEditorOperation(operation.id) }, modifier = Modifier.testTag("editor-queue-retry")) { Text("Повторить") }
                }
                TextButton(onClick = { vm.discardEditorOperation(operation.id) }, enabled = operation.state != OutboxState.SENDING, modifier = Modifier.testTag("editor-queue-discard")) { Text("Убрать") }
            }
        }
        if (vm.editorQueueStatus.isNotBlank()) Text(vm.editorQueueStatus, style = MaterialTheme.typography.labelSmall)
    }
}

internal fun outboxStateLabel(state: OutboxState): String = when (state) {
    OutboxState.QUEUED -> "ждёт отправки"
    OutboxState.SENDING -> "отправляется"
    OutboxState.UNKNOWN -> "результат неизвестен"
    OutboxState.FAILED -> "ошибка"
}

/**
 * Settings route `settings/assistant`. This screen hosts the network editor opt-in ONLY: the other
 * sections of [WritingAssistantSettings] need durable ViewModel state that does not exist yet, and a
 * field that cannot be saved would silently lose the author's input.
 */
@Composable private fun AssistantSettingsPanel(vm: AuthorViewModel) {
    var note by remember { mutableStateOf("") }
    AssistantOptInSection(
        enabled = vm.preferences.networkEditorEnabled,
        onEnabledChange = { enabled ->
            vm.savePreferences(vm.preferences.copy(networkEditorEnabled = enabled))
            note = if (enabled) "Сетевой ассистент разрешён" else "Сетевой ассистент выключен"
        },
    )
    Text(
        "Промпт ассистента, база знаний, правила стиля и общая папка публикаций пока не подключены " +
            "к ViewModel: эти разделы появятся, когда у настроек будет надёжное хранение.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (note.isNotBlank()) Text(note, style = MaterialTheme.typography.labelSmall)
}
