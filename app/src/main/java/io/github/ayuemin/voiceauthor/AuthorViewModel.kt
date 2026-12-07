package io.github.ayuemin.voiceauthor

import android.app.Application
import android.content.Intent
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import android.speech.SpeechRecognizer
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A completed spoken command: published once, only after an explicit stop. Never auto-applied. */
data class CommandDraft(val text: String, val start: Int?, val end: Int?)

/** Stable speech kept recoverably outside the document when its target went stale. */
data class RetainedSpeech(val eventId: String, val text: String, val audio: String?)

private object AppDiagnostics {
    private val writer = Executors.newSingleThreadExecutor { task ->
        Thread(task, "voice-author-diagnostics").apply { isDaemon = true }
    }
    private val stores = mutableMapOf<File, DiagnosticsStore>()
    @Synchronized fun open(file: File): DiagnosticsStore = stores.getOrPut(file) { DiagnosticsStore(file, executor = writer) }
}

class AuthorViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application
    private val store = NotebookStore(File(app.filesDir, "documents"))
    val modelManager = ModelManager(File(app.filesDir, "models"))
    private val gigaAm = GigaAmModels(app)
    var gigaAmReady by mutableStateOf(gigaAm.installed()); private set
    var gigaAmDownloading by mutableStateOf(false); private set

    fun installGigaAm() {
        if (isRecording || modelBusy || gigaAmDownloading || gigaAmReady) return
        gigaAmDownloading = true
        error = ""
        val started = beginDiagnostic(DiagnosticStage.GIGAAM_INSTALL)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { gigaAm.install() }
                gigaAmReady = true
                savePreferences(preferences.copy(profile = "gigaam-v3"))
                finishDiagnostic(DiagnosticStage.GIGAAM_INSTALL, started)
            } catch (e: CancellationException) {
                finishDiagnostic(DiagnosticStage.GIGAAM_INSTALL, started, DiagnosticCode.CANCELLED)
                throw e
            } catch (e: OutOfMemoryError) {
                finishDiagnostic(DiagnosticStage.GIGAAM_INSTALL, started, DiagnosticCode.OUT_OF_MEMORY)
                error = "Недостаточно памяти для установки GigaAM v3."
            } catch (e: Exception) {
                finishDiagnostic(DiagnosticStage.GIGAAM_INSTALL, started, DiagnosticsClassifier.classify(e))
                error = "Не удалось установить GigaAM v3. Проверь интернет и свободное место (нужно около 500 МБ), затем повтори."
            } finally {
                gigaAmDownloading = false
            }
        }
    }
    private val secretStore = SecretStore(app)
    private var activeCorrection: CorrectionCancellation? = null
    private val correction = CorrectionClient(trace = CorrectionTrace { stage, code, status, elapsed ->
        diagnostics.record(stage, code, status, elapsed)
    })
    /** Local, bounded diagnostics journal. Never transmitted automatically. */
    private val diagnostics = AppDiagnostics.open(File(app.filesDir, "diagnostics.log"))
    private fun beginDiagnostic(stage: DiagnosticStage): Long {
        diagnostics.record(stage, DiagnosticCode.STARTED)
        return System.nanoTime()
    }
    private fun finishDiagnostic(stage: DiagnosticStage, started: Long, code: DiagnosticCode = DiagnosticCode.OK, status: Int? = null) {
        diagnostics.record(stage, code, status, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started))
    }
    var diagnosticsText by mutableStateOf(""); private set
    private var diagnosticsExportPending: String? = null
    fun refreshDiagnostics() { diagnosticsText = diagnostics.render() }
    fun diagnosticsExportText(): String = diagnostics.render()
    fun prepareDiagnosticsExport() { diagnosticsExportPending = diagnostics.render() }
    fun consumeDiagnosticsExport(): String? = diagnosticsExportPending.also { diagnosticsExportPending = null }
    fun clearDiagnostics() { diagnostics.clear(); diagnosticsText = "" }
    var preferences by mutableStateOf(AppPreferences.read(app)); private set
    var books by mutableStateOf<List<Notebook>>(emptyList()); private set
    var current by mutableStateOf<Notebook?>(null); private set
    var tick by mutableIntStateOf(0); private set
    var loading by mutableStateOf(true); private set
    var error by mutableStateOf("")
    var saveStatus by mutableStateOf("Сохранено"); private set
    var panel by mutableStateOf("")
    var reading by mutableStateOf(false)
    var capture by mutableStateOf(SpeechState.STOPPED); private set
    var partial by mutableStateOf(""); private set
    var correcting by mutableStateOf(false); private set
    var installed by mutableStateOf<List<InstalledModel>>(emptyList()); private set
    var modelBusy by mutableStateOf(false); private set
    var modelProgress by mutableLongStateOf(0); private set
    var connectionStatus by mutableStateOf(""); private set
    var recordingStarted by mutableLongStateOf(0); private set
    /** Bumped when the editor must drop a stale buffer and re-read the canonical document. */
    var editorReset by mutableIntStateOf(0); private set
    /** Export snapshot survives Activity recreation; null means "nothing pending". */
    var exportPending by mutableStateOf<String?>(null); private set
    fun prepareExport(plain: Boolean) { exportPending = exportText(plain) }
    fun consumeExport(): String? = exportPending.also { exportPending = null }
    val text: String get() { tick; return current?.document?.text.orEmpty() }
    val isRecording: Boolean get() = capture != SpeechState.STOPPED
    private var captureBook: Notebook? = null

    /** Single source of truth for capture mode/transition; engines are only started by its effects. */
    private val captureFlow = VoiceCaptureFlow()
    /** Snapshot of [captureFlow] for Compose recomposition. */
    var captureFlowState by mutableStateOf(VoiceCaptureMachine.initial()); private set
    val captureMode: CaptureMode? get() { captureFlowState; return captureFlow.activeMode }
    val captureTransitioning: Boolean get() { captureFlowState; return captureFlow.state is CaptureState.Stopping }
    /** One aggregated spoken command, published at STOPPED after an explicit stop. */
    var pendingCommand by mutableStateOf<CommandDraft?>(null); private set
    fun consumePendingCommand(): CommandDraft? = pendingCommand.also { pendingCommand = null }
    /** Stable speech whose insertion target went stale; never merged silently into user text. */
    var retainedSpeech by mutableStateOf<List<RetainedSpeech>>(emptyList()); private set
    private var dictationTarget: SpeechTarget? = null
    private var pendingSelection: Pair<Int, Int>? = null
    private var commandSessionId: String? = null
    private var commandSelection: Pair<Int, Int>? = null
    private val commandText = StringBuilder()
    private var commandCompletionRequested = false
    private var fallbackEventSequence = 0
    private var closing = false
    private var debounce: Job? = null
    private var manualCheckpoint: Job? = null
    private val undo = ArrayDeque<List<Segment>>()
    private val redo = ArrayDeque<List<Segment>>()
    private var player: MediaPlayer? = null
    private var playback: Job? = null
    /**
     * Single durable writer for this ViewModel: regular autosave, the durable SENDING claim and the
     * atomic apply + remove all go through it, so no snapshot can overwrite a newer commit.
     */
    private val writer = NotebookWriter { snapshot -> store.commit(snapshot) }
    private val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val speech = SpeechController(app, { partial = it }, { _, _, _ ->
        // Stable speech is applied only through the correlated session update below.
    }, { state ->
        capture = state
        if (state == SpeechState.RECORDING) recordingStarted = System.currentTimeMillis()
        if (state == SpeechState.STOPPED) {
            partial = ""
            captureBook?.let {
                it.checkpoint("Пауза диктовки")
                // Stop is an explicit batch boundary; a pause never is.
                flushDictationBatch(it)
                saveNow(it)
            }
            captureBook = null
        }
    }, { error = it }, onLineBreak = { count ->
        // Only article dictation may add line breaks; a spoken command never edits the article.
        if (captureMode != CaptureMode.COMMAND) captureBook?.let { appendLineBreaks(it, count) }
    },
        onDiagnostic = { diagnostics.record(it) },
        onSessionUpdate = { update -> onSpeechSession(update) })

    init {
        viewModelScope.launch {
            try {
                books = withContext(Dispatchers.IO) { store.all() }
                installed = withContext(Dispatchers.IO) { modelManager.installed() }
                books.filter { it.requestState == "processing" }.forEach { book ->
                    book.requestState = "interrupted"; saveNow(book)
                    error = "Предыдущая обработка прервана. Оригинал сохранён; сетевого повтора не будет."
                }
                // A request may or may not have reached the provider before the process died:
                // SENDING becomes UNKNOWN, which is never auto-resent.
                books.forEach { book ->
                    val recovered = book.outbox.recover()
                    if (recovered != book.outbox) { book.outbox = recovered; saveNow(book) }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                diagnostics.record(DiagnosticStage.DOCUMENT_READ, DiagnosticCode.STORAGE)
                error = "Не удалось прочитать хранилище. Данные не удалены; проверь свободное место."
            }
            loading = false
            // Auto-resume is limited to QUEUED operations of the current provider and only when the
            // user already allowed sending; the driver re-checks both before every claim.
            if (preferences.networkEditorEnabled && editorFingerprint().isNotBlank()) drainEditorQueue()
        }
    }
    fun create() {
        if (isRecording) return
        val book = Notebook()
        books = listOf(book) + books
        open(book)
        saveNow(book)
    }
    fun open(book: Notebook) {
        if (isRecording) { error = "Сначала заверши диктовку"; return }
        current?.let { it.checkpoint("Выход из документа"); saveNow(it) }
        current = book; reading = false; panel = ""; undo.clear(); redo.clear(); tick++
    }
    fun library() {
        if (isRecording) { stopCapture(); error = "Диктовка завершается. Нажми назад после сохранения."; return }
        current?.let { it.checkpoint("Ручная правка"); saveNow(it) }
        current = null; panel = ""; reading = false
    }
    fun rename(value: String) { current?.let { it.title = value.take(160).ifBlank { "Новый документ" }; changed(it) } }
    fun trashCurrent() {
        val book = current ?: return
        if (isRecording || correcting) { error = "Сначала заверши запись и обработку"; return }
        saveNow(book)
        viewModelScope.launch {
            try {
                // Queue a barrier: renaming is performed only after the latest write has completed.
                while (saveStatus == "Сохраняю…") delay(25)
                withContext(Dispatchers.IO) { store.trash(book.id) }
                books = books.filterNot { it.id == book.id }; current = null; panel = ""
            } catch (_: Exception) { error = "Не удалось переместить документ в корзину" }
        }
    }
    fun manualEdit(previousVisible: String, value: String) {
        val book = current ?: return
        val canonical = book.document.text
        val next = ManualEdit.apply(previousVisible, value, canonical) ?: run {
            // Never overwrite canonical text with a stale editor buffer: refuse and re-sync the field.
            editorReset++
            error = "Текст изменился во время ввода (диктовка или коррекция). Правка не применена, чтобы не потерять текст; поле обновлено."
            return
        }
        if (next == canonical) return
        undo.addLast(book.document.segments.toList()); if (undo.size > 100) undo.removeFirst(); redo.clear()
        book.document.edit(next)
        changed(book)
        manualCheckpoint?.cancel()
        manualCheckpoint = viewModelScope.launch { delay(1200); book.checkpoint("Ручная правка"); saveNow(book) }
    }
    fun undoEdit() = swapUndo(undo, redo)
    fun redoEdit() = swapUndo(redo, undo)
    private fun swapUndo(from: ArrayDeque<List<Segment>>, to: ArrayDeque<List<Segment>>) {
        val book = current ?: return
        if (isRecording || from.isEmpty()) return
        to.addLast(book.document.segments.toList())
        val snapshot = from.removeLast()
        book.document.segments.clear(); book.document.segments += snapshot
        changed(book)
    }
    fun commitSpeech(book: Notebook, id: String, value: String, audio: String? = null) {
        if (id in book.document.events || value.isBlank()) return
        book.document.appendSpeech(id, value)
        if (audio != null) {
            val index = book.document.segments.lastIndex
            book.document.segments[index] = book.document.segments[index].copy(audio = audio)
        }
        undo.clear(); redo.clear()
        changed(book, immediate = true)
    }
    fun insertLineBreak(paragraph: Boolean = false) {
        if (reading || capture == SpeechState.LOADING || captureMode == CaptureMode.COMMAND) return
        val book = current ?: return
        val count = if (paragraph) 2 else 1
        if (!speech.requestLineBreak(count)) appendLineBreaks(book, count)
    }

    private fun appendLineBreaks(book: Notebook, count: Int) {
        undo.addLast(book.document.segments.toList())
        if (undo.size > 100) undo.removeFirst()
        redo.clear()
        repeat(count) { book.document.appendLineBreak() }
        // A paragraph boundary is an explicit batch boundary; a pause is not.
        if (count > 1) flushDictationBatch(book)
        changed(book, immediate = true)
    }

    /**
     * Legacy entry point kept for existing callers/tests: starts article dictation at the current
     * end of the document. New UI code should call [tapCapture] so the selected range is honoured.
     */
    fun startCapture() {
        if (isRecording || captureFlow.state != CaptureState.Paused) return
        tapCapture(CaptureMode.DICTATION)
    }

    /**
     * The only UI-facing capture entry point. [selectionStart]/[selectionEnd] are the user-selected
     * range in [text]; omit both to dictate at the end. Tapping the active mode stops it; tapping
     * the other mode stops the current session and starts the other one after STOPPED.
     */
    fun tapCapture(mode: CaptureMode, selectionStart: Int? = null, selectionEnd: Int? = null) {
        val book = current ?: return
        val active = captureFlow.state
        if (active is CaptureState.Active && active.mode == CaptureMode.COMMAND) {
            // Any explicit tap away from a command session completes it; a lifecycle stop does not.
            commandCompletionRequested = true
        }
        // A queued mode starts only after STOPPED; remember its selection for beginEngine.
        val willStart = active == CaptureState.Paused ||
            (active is CaptureState.Stopping && active.queued == null && active.mode != mode)
        if (willStart && selectionStart != null) {
            val end = selectionEnd ?: selectionStart
            if (selectionStart !in 0..book.document.text.length || end !in selectionStart..book.document.text.length) {
                error = "Выделение вне документа"; return
            }
            pendingSelection = selectionStart to end
        }
        handleCaptureEffects(captureFlow.tap(mode))
    }

    private fun handleCaptureEffects(effects: List<CaptureEffect>) {
        for (effect in effects) when (effect) {
            is CaptureEffect.StartSession -> beginEngine(effect.mode, effect.sessionId)
            is CaptureEffect.RequestStop -> speech.stop()
            // Dictation chunks always arrive correlated; this path is only a fallback.
            is CaptureEffect.AppendDictation -> appendStableSpeech(effect.sessionId, effect.text, null, null)
            is CaptureEffect.ApplyCommand -> {
                if (commandText.isNotEmpty()) commandText.append(' ')
                commandText.append(effect.text.trim())
            }
            is CaptureEffect.RejectCommand -> error = "Команда пустая: произнеси её ещё раз или заверши"
        }
        captureFlowState = captureFlow.state
    }

    private fun beginEngine(mode: CaptureMode, sessionId: String) {
        val book = current ?: run { finishSyntheticSession(sessionId); return }
        val p = preferences
        captureBook = book
        val selection = pendingSelection
        pendingSelection = null
        when (mode) {
            CaptureMode.DICTATION -> {
                dictationTarget = try {
                    book.document.captureSpeechTarget(selection?.first ?: book.document.text.length, selection?.second ?: book.document.text.length)
                } catch (_: IllegalArgumentException) {
                    error = "Не удалось выбрать место диктовки: выделение устарело"; finishSyntheticSession(sessionId); return
                }
            }
            CaptureMode.COMMAND -> {
                commandSessionId = sessionId
                commandSelection = selection
                commandText.setLength(0)
                commandCompletionRequested = false
            }
        }
        when {
            p.profile == "gigaam-v3" -> {
                if (!gigaAmReady) { error = "Сначала загрузи GigaAM v3"; panel = "models"; finishSyntheticSession(sessionId); return }
                speech.startGigaAm(gigaAm.directory, p.saveAudio, sessionId)
            }
            p.profile.startsWith("vosk-") -> {
                val model = installed.find { it.id == p.modelId }
                if (model == null) { error = "Выбери и установи локальную модель"; panel = "models"; finishSyntheticSession(sessionId); return }
                speech.startLocal(model.directory, p.profile == "vosk-words", p.saveAudio, sessionId)
            }
            p.profile == "android-device" -> speech.startSystem(true, language = p.language, requestedSessionId = sessionId)
            p.profile.startsWith("android-system") -> speech.startSystem(false, p.profile.substringAfter(':', "").ifBlank { null }, p.language, sessionId)
            else -> { error = "Сначала явно выбери STT-профиль"; panel = "models"; finishSyntheticSession(sessionId) }
        }
    }

    /** Engine never started (bad settings/selection): close the session so the flow is not stuck. */
    private fun finishSyntheticSession(sessionId: String) {
        captureBook = null
        dictationTarget = null
        handleCaptureEffects(captureFlow.engineStopped(sessionId))
        captureFlowState = captureFlow.state
    }

    private fun onSpeechSession(update: SpeechSessionUpdate) {
        when (update.kind) {
            SpeechSessionUpdate.Kind.PARTIAL -> partial = update.text.orEmpty()
            SpeechSessionUpdate.Kind.LINE_BREAK -> Unit // legacy onLineBreak already appends breaks
            SpeechSessionUpdate.Kind.ERROR -> {
                // The engine may still deliver a stable tail; STOPPED will close the session.
            }
            SpeechSessionUpdate.Kind.FINAL -> {
                val effects = captureFlow.final(update.sessionId, update.text.orEmpty())
                for (effect in effects) when (effect) {
                    is CaptureEffect.AppendDictation -> appendStableSpeech(effect.sessionId, effect.text, update.eventId, update.audio)
                    is CaptureEffect.ApplyCommand -> {
                        if (commandText.isNotEmpty()) commandText.append(' ')
                        commandText.append(effect.text.trim())
                    }
                    is CaptureEffect.RejectCommand -> error = "Команда пустая: произнеси её ещё раз или заверши"
                    else -> Unit
                }
                captureFlowState = captureFlow.state
            }
            SpeechSessionUpdate.Kind.STATE -> {
                if (update.state != SpeechState.STOPPED) return
                if (!isCurrentSession(update.sessionId)) return
                val wasCommand = update.sessionId == commandSessionId
                if (wasCommand) {
                    // One aggregated command, published only when the user explicitly completed it.
                    if (commandCompletionRequested && commandText.isNotBlank()) {
                        pendingCommand = CommandDraft(commandText.toString().trim(), commandSelection?.first, commandSelection?.second)
                    }
                    commandText.setLength(0)
                    commandSelection = null
                } else {
                    // Dictation destination is per session; a new session captures a fresh target.
                    dictationTarget = null
                }
                commandCompletionRequested = false
                commandSessionId = null
                handleCaptureEffects(captureFlow.engineStopped(update.sessionId))
                captureFlowState = captureFlow.state
            }
        }
    }

    private fun isCurrentSession(sessionId: String): Boolean = when (val state = captureFlow.state) {
        CaptureState.Paused -> false
        is CaptureState.Active -> state.sessionId == sessionId
        is CaptureState.Stopping -> state.sessionId == sessionId
    }

    /** Applies one stable chunk at the speech target captured at session start. */
    private fun appendStableSpeech(sessionId: String, value: String, eventId: String?, audio: String?) {
        if (value.isBlank()) return
        val book = captureBook ?: current ?: return
        val id = eventId ?: "$sessionId:${++fallbackEventSequence}"
        if (id in book.document.events) return
        val target = dictationTarget ?: runCatching { book.document.captureSpeechTarget(book.document.text.length) }.getOrNull() ?: return
        val next = try {
            book.document.insertSpeech(target, id, value)
        } catch (_: IllegalArgumentException) {
            // Stale range: keep the words recoverably instead of overwriting user text.
            retainedSpeech = retainedSpeech + RetainedSpeech(id, value, audio)
            error = "Место диктовки изменилось: фраза не вставлена, но сохранена отдельно (${retainedSpeech.size})."
            return
        }
        dictationTarget = next
        if (audio != null) attachAudio(book, next.start, value, audio)
        undo.clear(); redo.clear()
        // Only speech finalized after opt-in enters the editor queue; nothing older is picked up.
        noteDictationChunk(book, target.start, next.start)
        changed(book, immediate = true)
    }

    /** Attaches saved audio to the segment that now holds the end of the freshly inserted chunk. */
    private fun attachAudio(book: Notebook, cursor: Int, value: String, audio: String) {
        var offset = 0
        for (index in book.document.segments.indices) {
            val segment = book.document.segments[index]
            val end = offset + segment.text.length
            if (cursor in offset..end && segment.text.contains(value)) {
                book.document.segments[index] = segment.copy(audio = audio)
                return
            }
            offset = end
        }
    }

    /** Re-inserts speech that was retained because its original target went stale. */
    fun retryRetainedSpeech(): Boolean {
        val book = current ?: return false
        if (retainedSpeech.isEmpty()) return false
        val remaining = ArrayList<RetainedSpeech>()
        for (item in retainedSpeech) {
            try {
                val target = book.document.captureSpeechTarget(book.document.text.length)
                val next = book.document.insertSpeech(target, item.eventId, item.text)
                if (item.audio != null) attachAudio(book, next.start, item.text, item.audio)
            } catch (_: IllegalArgumentException) {
                remaining += item
            }
        }
        retainedSpeech = remaining
        if (retainedSpeech.isEmpty()) error = "" else error = "Часть фразы всё ещё не вставлена; текст сохранён отдельно"
        undo.clear(); redo.clear()
        changed(book, immediate = true)
        return retainedSpeech.isEmpty()
    }

    fun discardRetainedSpeech() { retainedSpeech = emptyList() }
    fun microphoneDenied() {
        diagnostics.record(DiagnosticStage.CAPTURE_PREFLIGHT, DiagnosticCode.PERMISSION)
        error = "Микрофон не разрешён. Редактор и документы доступны без него."
    }
    fun stopCapture() {
        val active = captureFlow.state as? CaptureState.Active ?: return
        if (active.mode == CaptureMode.COMMAND) commandCompletionRequested = true
        handleCaptureEffects(captureFlow.tap(active.mode))
    }

    /**
     * Lifecycle interruption: stops the engine and cancels any queued replacement. Stable chunks
     * already captured stay in the article; nothing is sent for correction automatically.
     */
    fun onBackground() {
        if (captureFlow.state != CaptureState.Paused) {
            // Never complete or queue a replacement here: the engine stops gracefully so the
            // stable article tail is still decoded; anything still queued is cancelled.
            commandCompletionRequested = false
            handleCaptureEffects(captureFlow.lifecycleInterrupted())
        } else {
            speech.stop(true)
        }
        stopPlayback(); current?.let { it.checkpoint("Уход с экрана"); saveNow(it) }
    }
    fun savePreferences(value: AppPreferences, newKey: String? = null) {
        if (isRecording && (value.profile != preferences.profile || value.modelId != preferences.modelId)) { error = "Сменить STT можно только после остановки"; return }
        try {
            if (newKey != null) secretStore.put(newKey)
            value.save(app); preferences = value
        } catch (_: Exception) { error = "Не удалось сохранить настройки или ключ" }
    }
    var pageImageBusy by mutableStateOf(false); private set
    fun importPageImage(uri: android.net.Uri) {
        if (pageImageBusy) return
        pageImageBusy = true
        viewModelScope.launch {
            try {
                val result = PageImageStore.importImage(app, uri)
                val image = result.getOrElse { failure ->
                    if (failure is CancellationException) throw failure
                    error = "Не удалось открыть изображение. Выбери другой файл."; return@launch
                }
                val old = preferences.pageArtwork.customImagePath
                savePreferences(preferences.copy(pageArtwork = preferences.pageArtwork.copy(customImagePath = image), customPage = true))
                val unused = if (preferences.pageArtwork.customImagePath == image) old else image
                if (unused != null) withContext(Dispatchers.IO) { PageImageStore.delete(app, unused) }
            } finally { pageImageBusy = false }
        }
    }
    fun removePageImage() {
        val image = preferences.pageArtwork.customImagePath ?: return
        savePreferences(preferences.copy(pageArtwork = preferences.pageArtwork.copy(customImagePath = null), customPage = false))
        if (preferences.pageArtwork.customImagePath == null) viewModelScope.launch(Dispatchers.IO) { PageImageStore.delete(app, image) }
    }
    fun apiKey(): String = try { secretStore.get() } catch (_: Exception) { error = "Ключ недоступен. Введи его заново."; "" }
    fun correct(start: Int? = null, end: Int? = null) {
        val book = current ?: return
        if (correcting) return
        val targets = if (start != null && end != null && end > start) book.document.isolateSelection(start, end) else book.document.correctionSnapshot()
        if (targets.isEmpty()) {
            diagnostics.record(DiagnosticStage.REQUEST_BUILD, DiagnosticCode.REJECTED)
            error = "Нет необработанной диктовки. Ручной текст — только через явное выделение."; return
        }
        val key = try { secretStore.get() } catch (_: Exception) {
            diagnostics.record(DiagnosticStage.KEY_ACCESS, DiagnosticCode.STORAGE)
            error = "Ключ недоступен. Введи его заново."
            return
        }
        book.checkpoint("Перед коррекцией")
        book.requestState = "processing"
        changed(book, immediate = true)
        val request = CorrectionRequest(targets, baseRevision = book.revision, context = book.document.segments.lastOrNull { it.processed }?.text.orEmpty())
        val settings = CorrectionSettings(preferences.endpoint, preferences.correctionModel, key,
            userPrompt = preferences.userPrompt, suggestionPrompt = preferences.suggestionPrompt)
        val dictionary = preferences.protectedWords()
        val cancellation = CorrectionCancellation()
        activeCorrection = cancellation
        correcting = true
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { correction.correct(settings, request, cancellation) }
                cancellation.check()
                if (!request.targets.all { target -> book.document.segments.find { it.id == target.id } == target }) {
                    diagnostics.record(DiagnosticStage.APPLY, DiagnosticCode.CONFLICT)
                    book.requestState = "error"
                    error = "Конфликт: фрагмент изменён; ответ не применён"
                    return@launch
                }
                val safe = request.targets.all { target -> CorrectionPolicy.safe(target.text, result.edits.getValue(target.id), dictionary) }
                if (safe) {
                    book.document.applyCorrections(targets, result.edits)
                    book.checkpoint("Косметическая коррекция")
                    for (note in result.suggestions) {
                        val segment = book.document.segments.find { it.id == note.segmentId } ?: continue
                        val index = segment.text.indexOf(note.original)
                        book.suggestions += if (index >= 0 && segment.text.indexOf(note.original, index + 1) < 0) note.copy(start = index, end = index + note.original.length, revision = segment.revision) else note
                    }
                } else {
                    request.targets.forEach { target ->
                        val replacement = result.edits.getValue(target.id)
                        if (replacement != target.text) book.suggestions += TextSuggestion(target.id, 0, target.text.length, target.text, replacement, "Лексическое изменение или защищённый диапазон. Автоматически не применено; проверь diff.", "other", target.revision)
                    }
                    book.suggestions += result.suggestions
                    error = "Ответ требует проверки. Текст оставлен исходным; открой замечания."
                    if (current?.id == book.id) panel = "suggestions"
                }
                diagnostics.record(DiagnosticStage.APPLY, if (safe) DiagnosticCode.OK else DiagnosticCode.REJECTED)
                book.requestState = "done"; undo.clear(); redo.clear()
            } catch (e: CancellationException) {
                book.requestState = "interrupted"
                diagnostics.record(DiagnosticStage.CANCEL, DiagnosticCode.CANCELLED)
                error = "Обработка отменена. Текст сохранён."
                throw e
            } catch (e: Exception) {
                book.requestState = "error"
                val detail = when (DiagnosticsClassifier.classify(e)) {
                    DiagnosticCode.HTTP_STATUS -> "Сервер корректора вернул HTTP ${(e as CorrectionHttpException).status}."
                    DiagnosticCode.TIMEOUT -> "Истекло время ожидания корректора."
                    DiagnosticCode.DNS -> "Не удалось найти сервер корректора (DNS)."
                    DiagnosticCode.CONNECT, DiagnosticCode.NETWORK -> "Не удалось связаться с сервером корректора."
                    DiagnosticCode.TLS -> "Не удалось установить защищённое соединение с корректором."
                    DiagnosticCode.INVALID_RESPONSE -> "Ответ корректора не удалось прочитать."
                    else -> "Проверь настройки или формат ответа корректора."
                }
                error = "$detail Текст не изменён. Подробности — в «Диагностике»."
            } finally { activeCorrection = null; correcting = false; changed(book, immediate = true) }
        }
    }
    fun cancelCorrection() {
        val active = activeCorrection ?: return
        diagnostics.record(DiagnosticStage.CANCEL, DiagnosticCode.STARTED)
        active.cancel()
    }
    fun noteCurrent(note: TextSuggestion): Boolean {
        val s = current?.document?.segments?.find { it.id == note.segmentId } ?: return false
        return s.revision == note.revision && note.start >= 0 && note.end <= s.text.length && s.text.substring(note.start, note.end) == note.original
    }
    fun acceptNote(note: TextSuggestion) {
        val book = current ?: return
        if (!noteCurrent(note)) { error = "Замечание устарело; текст не изменён"; return }
        val d = book.document
        val offset = d.segments.takeWhile { it.id != note.segmentId }.sumOf { it.text.length }
        book.checkpoint("Перед принятием замечания")
        d.edit(d.text.replaceRange(offset + note.start, offset + note.end, note.replacement))
        book.suggestions.remove(note); book.checkpoint("Замечание принято"); undo.clear(); redo.clear(); changed(book, true)
    }
    fun dismissNote(note: TextSuggestion) { current?.let { it.suggestions.remove(note); changed(it) } }
    fun rememberWord(note: TextSuggestion) {
        if (note.original.length > 100 || note.original.any { it.isWhitespace() }) { error = "Словарь принимает отдельные слова; добавь фразу вручную в настройках"; return }
        savePreferences(preferences.copy(authorWords = (preferences.authorWords.lines() + note.original).filter { it.isNotBlank() }.distinct().joinToString("\n")))
        dismissNote(note)
    }
    fun restore(index: Int) { current?.let { if (isRecording) return; it.restore(index); undo.clear(); redo.clear(); changed(it, true) } }
    fun exportText(plain: Boolean = false): String {
        val source = if (preferences.includeNotes) text else Regex("<!--[\\s\\S]*?-->").replace(text, "")
        if (!plain) return source
        val parser = org.commonmark.parser.Parser.builder().build()
        return org.commonmark.renderer.text.TextContentRenderer.builder().build().render(parser.parse(source))
    }
    fun installModel(input: InputStream? = null, url: String? = null, sha: String = "") {
        if (modelBusy || isRecording) { input?.close(); return }
        modelBusy = true; modelProgress = 0
        val started = beginDiagnostic(DiagnosticStage.VOSK_INSTALL)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val progress: (Long) -> Unit = { value -> viewModelScope.launch(Dispatchers.Main) { modelProgress = value } }
                    when { input != null -> modelManager.importPackage(input, progress); url != null -> modelManager.installUrl(url, sha, progress); else -> modelManager.installCatalogue(progress) }
                }
                installed = withContext(Dispatchers.IO) { modelManager.installed() }
                finishDiagnostic(DiagnosticStage.VOSK_INSTALL, started)
                error = "Модель установлена. Выбери её и профиль явно; автоматического переключения нет."
            } catch (e: CancellationException) {
                finishDiagnostic(DiagnosticStage.VOSK_INSTALL, started, DiagnosticCode.CANCELLED); throw e
            } catch (_: OutOfMemoryError) {
                finishDiagnostic(DiagnosticStage.VOSK_INSTALL, started, DiagnosticCode.OUT_OF_MEMORY)
                error = "Недостаточно памяти для модели; документ сохранён"
            } catch (e: Exception) {
                finishDiagnostic(DiagnosticStage.VOSK_INSTALL, started, DiagnosticsClassifier.classify(e))
                error = e.message?.take(220) ?: "Модель не установлена"
            }
            finally { modelBusy = false }
        }
    }
    fun deleteModel(id: String) {
        if (isRecording || modelBusy) return
        if (preferences.modelId == id) { error = "Сначала выбери другую модель или явно очисти активный выбор"; return }
        modelBusy = true
        val started = beginDiagnostic(DiagnosticStage.MODEL_DELETE)
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { modelManager.delete(id) }; installed = withContext(Dispatchers.IO) { modelManager.installed() }
                finishDiagnostic(DiagnosticStage.MODEL_DELETE, started)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                finishDiagnostic(DiagnosticStage.MODEL_DELETE, started, DiagnosticCode.STORAGE)
                error = "Не удалось удалить модель; документы не затронуты"
            }
            finally { modelBusy = false }
        }
    }
    fun testConnection() {
        connectionStatus = "Проверяю /models…"
        val started = beginDiagnostic(DiagnosticStage.CONNECTION_TEST)
        viewModelScope.launch {
            try {
                val key = secretStore.get()
                val p = preferences
                val code = withContext(Dispatchers.IO) {
                    val base = p.endpoint.trimEnd('/').removeSuffix("/chat/completions").toHttpUrl()
                    require(base.isHttps && base.username.isBlank() && base.password.isBlank() && base.query == null)
                    val builder = Request.Builder().url(base.newBuilder().addPathSegment("models").build())
                    if (key.isNotBlank()) builder.header("Authorization", "Bearer $key")
                    OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false).callTimeout(15, TimeUnit.SECONDS).build().newCall(builder.build()).execute().use { it.code }
                }
                connectionStatus = "GET /models: HTTP $code. Это не проверка качества корректора."
                finishDiagnostic(DiagnosticStage.CONNECTION_TEST, started, if (code in 200..299) DiagnosticCode.OK else DiagnosticCode.HTTP_STATUS, code)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                connectionStatus = "Проверка не удалась. Нужны HTTPS и рабочий endpoint."
                finishDiagnostic(DiagnosticStage.CONNECTION_TEST, started, DiagnosticsClassifier.classify(e))
            }
        }
    }
    fun play(audio: String) {
        if (isRecording) { error = "Сначала поставь запись на паузу"; return }
        stopPlayback()
        try {
            val fields = audio.split('#')
            require(fields.size == 3 && Regex("[a-zA-Z0-9-]+\\.wav").matches(fields[0]))
            val file = File(File(app.filesDir, "audio"), fields[0])
            require(file.isFile && file.length() > 44)
            val start = fields[1].toInt(); val end = fields[2].toInt()
            player = MediaPlayer().apply { setDataSource(file.absolutePath); prepare(); seekTo(start); start() }
            playback = viewModelScope.launch { while (isActive) { delay(100); val p = player ?: break; if (!p.isPlaying || p.currentPosition >= end) { stopPlayback(); break } } }
        } catch (_: Exception) { error = "Исходное аудио недоступно; оно могло быть не сохранено"; stopPlayback() }
    }
    fun stopPlayback() { playback?.cancel(); playback = null; try { player?.release() } catch (_: Exception) { }; player = null }
    fun systemVoiceSettings() { app.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    fun clearError() { error = "" }

    // ---- Semantic editor queue (T03) -------------------------------------------------------------
    // One durable path: the outbox lives in the same notebook snapshot as the text, a claim is
    // committed as SENDING before any request, and a received text is applied and the operation
    // removed in one commit. All notebook mutation stays on the main thread; only the fsync runs
    // on IO.

    private val editorClient = SemanticEditorClient()
    private var activeEditorCancel: CorrectionCancellation? = null
    private var editorDrainJob: Job? = null
    /** New finals since the last flush; only these may be sent, never older draft text. */
    private data class DictationBatch(val documentId: String, val start: Int, val end: Int)
    private var dictationBatch: DictationBatch? = null

    /** Pending editor operations of the open document in send order; empty when nothing is queued. */
    val editorQueue: List<OutboxOperation> get() { tick; return current?.let { it.outbox.pending(it.id) }.orEmpty() }

    /** Human-readable state of the last drain attempt; "" before the first one. */
    var editorQueueStatus by mutableStateOf(""); private set

    private val editorQueueDriver by lazy { EditorQueueDriver(EditorQueueHooks()) }

    private fun bookById(id: String): Notebook? = current?.takeIf { it.id == id } ?: books.firstOrNull { it.id == id }

    private fun editorFingerprint(): String =
        NotebookStore.providerFingerprint(preferences.endpoint, preferences.correctionModel)

    private fun hasInternet(): Boolean {
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun splitsSurrogate(text: String, index: Int): Boolean =
        index in 1 until text.length && text[index].isLowSurrogate()

    /** Marker stored in [OutboxOperation.targetId] for a command captured on an explicit range. */
    private fun rangeMarker(start: Int, end: Int, original: String): String = "range:$start:$end:$original"

    /** Captured range plus the exact original text, so a later edit can never be rewritten blindly. */
    private fun parseRangeMarker(value: String?): Triple<Int, Int, String>? {
        if (value == null || !value.startsWith("range:")) return null
        val fields = value.split(':', limit = 4)
        if (fields.size != 4) return null
        val start = fields[1].toIntOrNull() ?: return null
        val end = fields[2].toIntOrNull() ?: return null
        return Triple(start, end, fields[3])
    }

    /**
     * Durably commits the current in-memory notebook through the single writer. Must be called on
     * the main thread: the snapshot is encoded there so no notebook state is read off-main. Returns
     * true only after [NotebookStore.commit] returned; a stale generation is retried with a fresh
     * one instead of losing the change.
     */
    private suspend fun commitNotebook(book: Notebook): Boolean {
        repeat(4) {
            val generation = try { writer.generation(book.id) } catch (_: IllegalStateException) { return false }
            val snapshot = try {
                store.snapshot(book)
            } catch (_: Exception) {
                diagnostics.record(DiagnosticStage.DOCUMENT_WRITE, DiagnosticCode.STORAGE)
                return false
            }
            val outcome = try {
                // NonCancellable: a claim that already reached the sink must not be unwound here, or
                // memory would roll back to text the file no longer holds (NotebookWriter KDoc).
                // Keep the dispatcher hop inside this same-dispatcher cancellation shield.
                withContext(NonCancellable) {
                    withContext(Dispatchers.IO) { writer.submit(book.id, generation) { snapshot } }
                }
            } catch (_: Exception) {
                diagnostics.record(DiagnosticStage.DOCUMENT_WRITE, DiagnosticCode.STORAGE)
                return false
            }
            // A cancelled call that still became durable is a real commit: reporting failure here
            // would roll memory back to text the file no longer holds.
            if (outcome is WriteOutcome.Committed ||
                (outcome is WriteOutcome.Cancelled && outcome.durable != null)
            ) return true
        }
        return false
    }

    private inner class EditorQueueHooks : EditorQueueDriver.Hooks {
        override suspend fun isConnected(): Boolean = hasInternet()
        override suspend fun isOptedIn(): Boolean = preferences.networkEditorEnabled
        override suspend fun providerFingerprint(): String? = editorFingerprint().ifBlank { null }
        override suspend fun documentIds(): List<String> = books.map { it.id }

        override suspend fun claimNext(documentId: String, providerFingerprint: String): OutboxOperation? {
            val book = bookById(documentId) ?: return null
            // Never rebind an operation silently: a different provider needs explicit confirmation.
            if (book.outboxAwaitingProviderConfirmation(documentId, providerFingerprint) != null) return null
            val operation = book.nextOutboxOperation(documentId, providerFingerprint) ?: return null
            val previous = book.outbox
            book.outbox = book.outbox.markSending(operation.id)
            val claimed = book.outbox.operations.firstOrNull { it.id == operation.id }
            if (claimed == null || claimed.state != OutboxState.SENDING || !commitNotebook(book)) {
                book.outbox = previous
                return null
            }
            tick++
            return claimed
        }

        override suspend fun send(operation: OutboxOperation): String {
            val book = bookById(operation.documentId) ?: throw IllegalStateException("Документ очереди не найден")
            val key = apiKey()
            if (key.isBlank()) throw IllegalStateException("Ключ редактора недоступен")
            val settings = EditorSettings(preferences.endpoint, preferences.correctionModel, key)
            val context = EditorContext(
                systemInstructions = preferences.editorSystemPrompt,
                styleProfile = "",
                knowledge = KnowledgeMaterials.contextMaterials(app, preferences),
            )
            val articleText = book.document.text
            if (articleText.isBlank()) throw IllegalArgumentException("Пустой документ")
            val revision = book.revision
            val cancellation = CorrectionCancellation()
            activeEditorCancel = cancellation
            try {
                return withContext(Dispatchers.IO) {
                    when (operation.kind) {
                        OutboxKind.DICTATION -> editorClient.cleanup(
                            settings, context, CleanupRequest(articleText, revision, operation.text), cancellation,
                        ).text
                        OutboxKind.COMMAND -> {
                            val target = commandTarget(operation, articleText)
                                ?: throw IllegalArgumentException("Цель правки устарела")
                            editorClient.editVoice(
                                settings, context,
                                VoiceEditRequest(articleText, revision, target, operation.text), cancellation,
                            ).replacement
                        }
                    }
                }
            } finally {
                activeEditorCancel = null
            }
        }

        override suspend fun applyAndRemove(documentId: String, operationId: String, text: String): Boolean {
            val book = bookById(documentId) ?: return false
            val operation = book.outbox.operations.firstOrNull { it.id == operationId } ?: return false
            if (operation.state != OutboxState.SENDING) return false
            if (book.outbox.head(documentId)?.id != operationId) return false
            val segments = book.document.segments.toList()
            val events = book.document.events.toSet()
            val outbox = book.outbox
            val fingerprints = book.outboxFingerprints
            val revision = book.revision
            val updatedAt = book.updatedAt
            val applied = applyEditorText(book, operation, text)
            // An ambiguous or stale match is never applied by eye: the operation stays unsent.
            if (!applied) return false
            book.resolveOutbox(operationId)
            book.checkpoint("Правка редактора")
            book.revision++
            book.updatedAt = System.currentTimeMillis()
            if (!commitNotebook(book)) {
                // Nothing is durable, so roll the in-memory document back to its committed form.
                book.document.segments.clear()
                book.document.segments += segments
                book.document.events.clear()
                book.document.events += events
                book.outbox = outbox
                book.outboxFingerprints = fingerprints
                book.revision = revision
                book.updatedAt = updatedAt
                return false
            }
            tick++
            return true
        }

        override suspend fun markUnknown(documentId: String, operationId: String) {
            val book = bookById(documentId) ?: return
            book.outbox = book.outbox.markUnknown(operationId)
            // The unknown outcome is the truth even when persisting it fails: never restore SENDING,
            // or a later restart-driven recovery would be the only thing that ever clears it.
            if (!commitNotebook(book)) {
                diagnostics.record(DiagnosticStage.DOCUMENT_WRITE, DiagnosticCode.STORAGE)
                error = "Результат не сохранён: состояние очереди записано только в память"
                tick++
                throw NotebookStorageException("Не удалось сохранить состояние очереди")
            }
            tick++
        }

        override suspend fun markFailed(documentId: String, operationId: String) {
            val book = bookById(documentId) ?: return
            val previous = book.outbox
            book.outbox = book.outbox.markFailed(operationId)
            if (!commitNotebook(book)) {
                book.outbox = previous
                throw NotebookStorageException("Не удалось сохранить состояние очереди")
            }
            tick++
        }
    }

    /** Replacement target for a command: the captured range, or the whole article when none. */
    private fun commandTarget(operation: OutboxOperation, articleText: String): EditorTarget? {
        val range = parseRangeMarker(operation.targetId) ?: return null
        val (start, end, original) = range
        if (start < 0 || end > articleText.length || start >= end) return null
        if (articleText.substring(start, end) != original) return null
        if (splitsSurrogate(articleText, start) || splitsSurrogate(articleText, end)) return null
        return EditorTarget(start, end, original)
    }

    /**
     * Applies one received text through the exact range it was captured for. Any mismatch means the
     * author's text moved, so nothing is overwritten and the operation stays unsent.
     */
    private fun applyEditorText(book: Notebook, operation: OutboxOperation, text: String): Boolean {
        if (text.isBlank()) return false
        val source = book.document.text
        val range = parseRangeMarker(operation.targetId) ?: return false
        val (start, end, original) = range
        if (start < 0 || end > source.length || start >= end) return false
        if (splitsSurrogate(source, start) || splitsSurrogate(source, end)) return false
        // The snapshot must still be the original one; a moved range is never rewritten.
        if (source.substring(start, end) != original) return false
        book.document.edit(source.replaceRange(start, end, text))
        return true
    }

    /**
     * Sends and resolves queued operations, one at a time, only for the provider they were captured
     * for. Auto-resume applies to QUEUED operations only; UNKNOWN and FAILED stay manual.
     */
    fun drainEditorQueue() {
        if (editorDrainJob?.isActive == true) return
        editorDrainJob = viewModelScope.launch {
            editorQueueStatus = "Отправляю очередь редактора…"
            val result = try {
                editorQueueDriver.drain()
            } catch (cancelled: CancellationException) {
                editorQueueStatus = "Очередь остановлена. Неизвестный результат требует ручного повтора."
                throw cancelled
            } finally {
                tick++
            }
            editorQueueStatus = when (result.stop) {
                DrainStop.NONE -> if (result.applied > 0) "Редактор применил: ${result.applied}." else "Очередь пуста."
                DrainStop.ALREADY_DRAINING -> "Очередь уже отправляется."
                DrainStop.OFFLINE -> "Нет сети: очередь сохранена и ждёт подключения."
                DrainStop.NOT_OPTED_IN -> "Редактор выключен в настройках: очередь сохранена."
                DrainStop.NO_PROVIDER -> "Не заданы endpoint и модель редактора: очередь ждёт."
                DrainStop.PROVIDER_CHANGED -> "Провайдер изменился: очередь остановлена, нужен явный ответ."
                DrainStop.UNSAFE_CLAIM -> "Очередь остановлена: операция не была сохранена как отправляемая."
            }
        }
    }

    /** Cancels the in-flight editor request; its operation stays durable as UNKNOWN after restart. */
    fun cancelEditorRequest() { activeEditorCancel?.cancel() }

    /**
     * Queues the published [pendingCommand] and starts sending. The command is never applied by the
     * UI path; the durable queue applies it once and removes it in the same commit. Returns false
     * when there is nothing to queue or the editor is not configured/enabled.
     */
    fun sendPendingCommand(): Boolean {
        val book = current ?: return false
        val draft = pendingCommand ?: return false
        if (draft.text.isBlank()) return false
        if (!preferences.networkEditorEnabled) {
            error = "Редактор выключен: разреши исходящие запросы в настройках."; return false
        }
        val fingerprint = editorFingerprint()
        if (fingerprint.isBlank()) {
            error = "Выбери endpoint и модель редактора в настройках."; return false
        }
        val source = book.document.text
        val start = draft.start
        val end = draft.end
        // An explicit selection is bound to its exact text; without one the command owns the whole
        // article it was spoken for, so a later edit can never be rewritten blindly.
        val targetId = if (start != null && end != null && end > start && start >= 0 && end <= source.length) {
            rangeMarker(start, end, source.substring(start, end))
        } else if (source.isNotBlank()) {
            rangeMarker(0, source.length, source)
        } else null
        if (targetId == null) { error = "Документ пуст: правке нечего менять."; return false }
        val queued = book.enqueueOutbox(
            UUID.randomUUID().toString(), targetId, book.revision, draft.text.trim(), OutboxKind.COMMAND, fingerprint,
        )
        if (!queued) {
            error = "В очереди уже есть неприменённая команда для этого документа."; return false
        }
        pendingCommand = null
        changed(book, immediate = true)
        drainEditorQueue()
        return true
    }

    /** Queues whatever stable speech is buffered and starts sending it. */
    fun sendPendingDictation(): Boolean {
        val book = current ?: return false
        if (!preferences.networkEditorEnabled) return false
        val batch = dictationBatch ?: return false
        if (batch.documentId != book.id) return false
        val fingerprint = editorFingerprint()
        if (fingerprint.isBlank()) return false
        flushDictationBatch(book)
        return true
    }

    /**
     * Explicit user confirmation that the current provider may receive the queued operations. This
     * is the only path that rebinds a queue after an endpoint/model change.
     */
    fun confirmEditorQueueProvider(): Boolean {
        val book = current ?: return false
        val fingerprint = editorFingerprint()
        if (fingerprint.isBlank()) { error = "Выбери endpoint и модель редактора в настройках."; return false }
        if (book.bindAllOutboxProviders(fingerprint).isEmpty()) return false
        saveNow(book)
        drainEditorQueue()
        return true
    }

    /** Manual retry of an UNKNOWN or FAILED operation under a new id and the current provider. */
    fun retryEditorOperation(operationId: String): Boolean {
        val book = current ?: return false
        val fingerprint = editorFingerprint()
        if (fingerprint.isBlank()) { error = "Выбери endpoint и модель редактора в настройках."; return false }
        if (!book.retryOutbox(operationId, UUID.randomUUID().toString(), fingerprint)) return false
        saveNow(book)
        drainEditorQueue()
        return true
    }

    /** Drops an operation without applying it. A request already in the network is not droppable. */
    fun discardEditorOperation(operationId: String): Boolean {
        val book = current ?: return false
        val operation = book.outbox.operations.firstOrNull { it.id == operationId } ?: return false
        if (operation.state == OutboxState.SENDING) {
            error = "Запрос уже отправлен: дождись ответа, убрать его нельзя"
            return false
        }
        book.discardOutbox(operationId)
        saveNow(book)
        return true
    }

    // ---- Explicit full rebuild -------------------------------------------------------------------
    // One durable path through RebuildCoordinator: the pending attempt is stored before the
    // request, a candidate is only stored (never applied), and applying is the only action that
    // rewrites the article — in one commit together with the terminal attempt. Questions and
    // answers live on the stored attempt, so a deferred question survives reopening.

    /** Explicit rebuild attempts of the open document, oldest first. Compose-observable. */
    val rebuildAttempts: List<RebuildAttempt> get() { tick; return current?.rebuildAttempts.orEmpty() }

    /** True while one explicit rebuild command (start, apply, decline, clarify) is running. */
    var rebuildBusy by mutableStateOf(false); private set

    /** Human-readable state of the last rebuild command; "" before the first one. */
    var rebuildStatus by mutableStateOf(""); private set

    /** The explicit user action that starts a rebuild; nothing is sent or applied implicitly. */
    fun startRebuild() = runRebuild(network = true) { coordinator -> coordinator.prepare() }

    /** Applies the exact stored candidate once, through the atomic notebook transaction. */
    fun applyRebuild(attemptId: String) = runRebuild(network = false) { coordinator -> coordinator.apply(attemptId) }

    /** Discards the attempt without touching the article text; safe even during dictation. */
    fun declineRebuild(attemptId: String) =
        runRebuild(network = false, idle = false) { coordinator -> coordinator.decline(attemptId) }

    /** Starts a new attempt from the original snapshot plus the previous candidate and [clarification]. */
    fun clarifyRebuild(attemptId: String, clarification: String) =
        runRebuild(network = true) { coordinator -> coordinator.retry(attemptId, clarification) }

    /** Stores the author's answer on one question of a pending attempt; never edits the article. */
    fun answerQuestion(attemptId: String, questionId: String, text: String) {
        if (text.isBlank()) { error = "Пустой ответ"; return }
        updateQuestion(attemptId, questionId) { question ->
            question.withStatus(RebuildQuestionStatus.Answered, nextAnswer = text)
        }
    }

    /** Leaves a question open as [RebuildQuestionStatus.Deferred]; it stays stored and visible. */
    fun deferQuestion(attemptId: String, questionId: String) {
        updateQuestion(attemptId, questionId) { question ->
            question.withStatus(RebuildQuestionStatus.Deferred, nextVisible = true)
        }
    }

    private fun runRebuild(
        network: Boolean,
        idle: Boolean = true,
        block: suspend (RebuildCoordinator) -> RebuildOutcome,
    ) {
        if (rebuildBusy) { rebuildStatus = "Переделка уже выполняется"; return }
        if (idle && isRecording) { error = "Сначала заверши диктовку"; return }
        val book = current ?: run { error = "Нет открытого документа"; return }
        if (network && !networkReady()) return
        rebuildBusy = true
        viewModelScope.launch {
            try {
                val coordinator = rebuildCoordinator(book.id, network) ?: return@launch
                handleRebuildOutcome(block(coordinator))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message?.take(220) ?: "Переделка не выполнена"
            } finally {
                rebuildBusy = false
                tick++
            }
        }
    }

    /** Cheap pre-flight of the network preconditions; nothing is sent and no key is read. */
    private fun networkReady(): Boolean {
        if (!preferences.networkEditorEnabled) {
            error = "Редактор выключен: разреши исходящие запросы в настройках."; return false
        }
        if (editorFingerprint().isBlank()) {
            error = "Выбери endpoint и модель редактора в настройках."; return false
        }
        if (!hasInternet()) {
            error = "Нет сети: переделка не отправлена, текст не изменён."; return false
        }
        return true
    }

    private suspend fun rebuildCoordinator(notebookId: String, network: Boolean): RebuildCoordinator? {
        // Apply and decline never reach the network, so they build no settings and read no files.
        if (!network) return RebuildCoordinator(RebuildHooksImpl(notebookId), NoRebuildTransport)
        // Decrypting the key touches the keystore and the disk, so it stays off the main thread.
        val key = try {
            withContext(Dispatchers.IO) { secretStore.get() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            error = "Ключ недоступен. Введи его заново."; return null
        }
        if (key.isBlank()) { error = "Ключ недоступен. Введи его заново."; return null }
        val settings = EditorSettings(preferences.endpoint, preferences.correctionModel, key)
        val context = EditorContext(
            systemInstructions = preferences.editorSystemPrompt,
            knowledge = KnowledgeMaterials.contextMaterials(app, preferences),
        )
        return RebuildCoordinator(RebuildHooksImpl(notebookId), SemanticEditorTransport(editorClient, settings, context))
    }

    /** Commands that never send anything; touching it would be a programming error, not a request. */
    private object NoRebuildTransport : RebuildTransport {
        override suspend fun rebuild(request: RebuildRequest): RebuildResult =
            throw IllegalStateException("Переделка без запроса")

        override suspend fun ask(request: EditorQuestionRequest): QuestionAnswer =
            throw IllegalStateException("Вопрос без запроса")
    }

    private fun handleRebuildOutcome(outcome: RebuildOutcome) {
        tick++
        when (outcome) {
            is RebuildOutcome.Preview -> {
                rebuildStatus = "Вариант готов к проверке"
                error = ""
                focusRebuildPanel(outcome.attempt.notebookId)
            }
            is RebuildOutcome.Applied -> {
                rebuildStatus = "Переделка применена"
                error = ""
                if (current?.id == outcome.attempt.notebookId) {
                    // The whole article was replaced: drop the undo stack and any stale editor buffer.
                    undo.clear(); redo.clear(); editorReset++
                }
                focusRebuildPanel(outcome.attempt.notebookId)
            }
            is RebuildOutcome.Conflict -> {
                // Both texts are kept: the article is untouched, the candidate stays stored.
                rebuildStatus = "Конфликт: текст не изменён"
                error = "Текст в редакторе изменился там, где был исходник. Автоматической замены нет: твой текст сохранён, вариант остался для проверки."
                focusRebuildPanel(outcome.attempt.notebookId)
            }
            is RebuildOutcome.Answered -> {
                rebuildStatus = "Ответ сохранён"
                error = ""
            }
            is RebuildOutcome.Rejected -> {
                rebuildStatus = "Не начато"
                error = outcome.reason
            }
            is RebuildOutcome.Failed -> {
                rebuildStatus = if (outcome.definite) "Ошибка переделки" else "Результат неизвестен"
                error = outcome.message
            }
            is RebuildOutcome.Closed -> {
                rebuildStatus = when (outcome.attempt.status) {
                    RebuildStatus.Applied -> "Переделка применена"
                    RebuildStatus.Declined -> "Переделка отклонена"
                    RebuildStatus.Stale -> "Переделка устарела: статья изменилась"
                    RebuildStatus.Failed -> "Переделка не удалась"
                    RebuildStatus.Pending -> "Переделка ждёт решения"
                }
                if (outcome.attempt.status == RebuildStatus.Stale) {
                    error = outcome.attempt.terminalReason ?: "Статья изменилась за время запроса. Текст не изменён."
                }
            }
        }
    }

    /** Opens the review panel only when the attempt belongs to the document now on screen. */
    private fun focusRebuildPanel(notebookId: String) {
        if (current?.id == notebookId) panel = "rebuild"
    }

    private fun updateQuestion(
        attemptId: String,
        questionId: String,
        transform: (RebuildQuestion) -> RebuildQuestion,
    ) {
        val book = current ?: return
        val attempt = book.rebuildAttempt(attemptId) ?: run { error = "Переделка не найдена"; return }
        if (attempt.status != RebuildStatus.Pending) { error = "Переделка уже завершена"; return }
        val question = attempt.questions.firstOrNull { it.id == questionId }
            ?: run { error = "Вопрос не найден"; return }
        val updatedQuestion = transform(question)
        if (updatedQuestion == question) return
        val updated = attempt.withQuestions(
            attempt.questions.map { if (it.id == questionId) updatedQuestion else it }
        )
        if (!book.replaceRebuildAttempt(updated)) { error = "Не удалось обновить вопрос"; return }
        error = ""
        tick++
        viewModelScope.launch {
            if (!commitNotebook(book)) {
                // Restore only this question: a running rebuild may have stored its own state meanwhile.
                book.rebuildAttempt(attemptId)?.takeIf { it.status == RebuildStatus.Pending }?.let { live ->
                    book.replaceRebuildAttempt(
                        live.withQuestions(live.questions.map { if (it.id == questionId) question else it })
                    )
                }
                error = "Не удалось сохранить ответ"
            } else saveStatus = "Сохранено"
            tick++
        }
    }

    /** Stores/updates one attempt on a notebook; returned false means nothing changed. */
    private fun storeAttempt(book: Notebook, attempt: RebuildAttempt): Boolean =
        if (book.rebuildAttempt(attempt.id) == null) book.addRebuildAttempt(attempt)
        else book.replaceRebuildAttempt(attempt)

    private fun restoreAttempt(book: Notebook, previous: RebuildAttempt?, attemptId: String) {
        if (previous == null) book.removeRebuildAttempt(attemptId)
        else book.replaceRebuildAttempt(previous)
    }

    private inner class RebuildHooksImpl(private val notebookId: String) : RebuildHooks {
        override suspend fun snapshot(): RebuildSnapshot {
            val book = bookById(notebookId)
                ?: throw IllegalStateException("Документ переделки не найден")
            return RebuildSnapshot(book.id, book.revision, book.document.text, book.rebuildAttempts.toList())
        }

        override suspend fun save(attempt: RebuildAttempt): Boolean {
            val book = bookById(notebookId) ?: return false
            val previous = book.rebuildAttempt(attempt.id)
            if (!storeAttempt(book, attempt)) return false
            if (!commitNotebook(book)) {
                restoreAttempt(book, previous, attempt.id)
                tick++
                return false
            }
            saveStatus = "Сохранено"
            tick++
            return true
        }

        override suspend fun apply(attempt: RebuildAttempt, text: String): Boolean {
            val book = bookById(notebookId) ?: return false
            val previous = book.rebuildAttempt(attempt.id)
            val segments = book.document.segments.toList()
            val events = book.document.events.toSet()
            val historySize = book.history.size
            val revision = book.revision
            val updatedAt = book.updatedAt
            if (!storeAttempt(book, attempt)) return false
            // The article as it was before this attempt stays recoverable in history.
            book.checkpoint("Перед применением переделки")
            book.document.applyRebuildText(text)
            book.checkpoint("Переделка статьи")
            book.revision++
            book.updatedAt = System.currentTimeMillis()
            if (!commitNotebook(book)) {
                // Nothing is durable: roll the whole in-memory transaction back.
                book.document.segments.clear(); book.document.segments += segments
                book.document.events.clear(); book.document.events += events
                while (book.history.size > historySize) book.history.removeAt(book.history.lastIndex)
                restoreAttempt(book, previous, attempt.id)
                book.revision = revision
                book.updatedAt = updatedAt
                tick++
                return false
            }
            saveStatus = "Сохранено"
            tick++
            return true
        }
    }

    /**
     * Extends the pending dictation batch with one freshly finalized chunk that now occupies
     * [start] until [end] of the article, and flushes it at the agreed volume. Pause never flushes.
     */
    private fun noteDictationChunk(book: Notebook, start: Int, end: Int) {
        if (end <= start) return
        val fingerprint = editorFingerprint()
        if (!preferences.networkEditorEnabled || fingerprint.isBlank()) return
        val pending = dictationBatch
        if (pending != null && pending.documentId != book.id) return
        if (pending != null && pending.end != start) {
            // A non-contiguous run starts a new batch; the earlier one is sent first, in order.
            enqueueDictationBatch(book, fingerprint, pending)
            dictationBatch = DictationBatch(book.id, start, end)
        } else if (pending == null) {
            dictationBatch = DictationBatch(book.id, start, end)
        } else {
            dictationBatch = pending.copy(end = end)
        }
        val batch = dictationBatch ?: return
        val text = book.document.text
        if (batch.end > text.length) { dictationBatch = null; return }
        if (EditorBatcher.decide(text.substring(batch.start, batch.end)).flush) {
            enqueueDictationBatch(book, fingerprint, batch)
        }
    }

    /** Flushes the buffered batch at an explicit boundary or stop. Pause alone never calls this. */
    private fun flushDictationBatch(book: Notebook) {
        val batch = dictationBatch ?: return
        if (batch.documentId != book.id) return
        val fingerprint = editorFingerprint()
        if (!preferences.networkEditorEnabled || fingerprint.isBlank()) { dictationBatch = null; return }
        enqueueDictationBatch(book, fingerprint, batch)
    }

    private fun enqueueDictationBatch(book: Notebook, fingerprint: String, batch: DictationBatch) {
        if (dictationBatch == batch) dictationBatch = null
        val source = book.document.text
        if (batch.start < 0 || batch.end > source.length || batch.start >= batch.end) return
        if (splitsSurrogate(source, batch.start) || splitsSurrogate(source, batch.end)) return
        var start = batch.start
        var end = batch.end
        // The stored span may include the insertion separator; only the words are the operation.
        while (start < end && source[start].isWhitespace()) start++
        while (end > start && source[end - 1].isWhitespace()) end--
        if (start >= end) return
        val text = source.substring(start, end)
        if (text.isBlank()) return
        val targetId = rangeMarker(start, end, text)
        val queued = book.enqueueOutbox(UUID.randomUUID().toString(), targetId, book.revision, text, OutboxKind.DICTATION, fingerprint)
        if (!queued) return
        saveNow(book)
        drainEditorQueue()
    }

    private fun changed(book: Notebook, immediate: Boolean = false) {
        book.revision++; book.updatedAt = System.currentTimeMillis(); tick++
        saveStatus = "Сохраняю…"
        debounce?.cancel()
        if (immediate) saveNow(book) else debounce = viewModelScope.launch { delay(350); saveNow(book) }
    }
    fun saveNow(book: Notebook? = current) {
        if (book == null) return
        debounce?.cancel(); saveStatus = "Сохраняю…"
        // Encode on the main thread: notebook state is only read where it is owned, and a stale
        // generation is rejected by the writer instead of overwriting a newer commit.
        val generation = try { writer.generation(book.id) } catch (_: IllegalStateException) { return }
        val snapshot = try {
            store.snapshot(book)
        } catch (_: Exception) {
            saveStatus = "Не сохранено"; error = "Не удалось подготовить документ к сохранению; экспортируй текст."; return
        }
        writerScope.launch {
            try {
                val outcome = writer.submit(book.id, generation) { snapshot }
                if (outcome is WriteOutcome.Committed) withContext(Dispatchers.Main) { saveStatus = "Сохранено" }
            } catch (_: Exception) {
                diagnostics.record(DiagnosticStage.DOCUMENT_WRITE, DiagnosticCode.STORAGE)
                withContext(Dispatchers.Main) {
                    saveStatus = "Не сохранено"
                    error = "Не удалось сохранить документ. Не закрывай приложение; экспортируй текст."
                }
            }
        }
    }
    override fun onCleared() {
        closing = true; current?.let { it.checkpoint("Выход"); saveNow(it) }
        activeCorrection?.cancel(); activeEditorCancel?.cancel(); speech.close(); stopPlayback()
        writerScope.launch {
            withContext(NonCancellable) {
                // closeDrained is the barrier itself: it stops new work and waits for accepted writes
                // with a deadline. flush() first would wait forever on a stuck sink, so it is skipped.
                if (!writer.closeDrained(NotebookWriter.CLOSE_TIMEOUT_MS)) {
                    diagnostics.record(DiagnosticStage.DOCUMENT_WRITE, DiagnosticCode.CONFLICT)
                    saveStatus = "Не сохранено"
                }
            }
            writerScope.cancel()
        }
        super.onCleared()
    }
}
