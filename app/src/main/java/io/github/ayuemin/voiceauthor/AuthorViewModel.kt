package io.github.ayuemin.voiceauthor

import android.app.Application
import android.content.Intent
import android.media.MediaPlayer
import android.provider.Settings
import android.speech.SpeechRecognizer
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import java.io.InputStream
import java.util.concurrent.TimeUnit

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
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { gigaAm.install() }
                gigaAmReady = true
                savePreferences(preferences.copy(profile = "gigaam-v3"))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = "Не удалось установить GigaAM v3. Проверь интернет и свободное место (нужно около 500 МБ), затем повтори."
            } finally {
                gigaAmDownloading = false
            }
        }
    }
    private val secretStore = SecretStore(app)
    private val correction = CorrectionClient()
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
    private var closing = false
    private var debounce: Job? = null
    private var manualCheckpoint: Job? = null
    private val undo = ArrayDeque<List<Segment>>()
    private val redo = ArrayDeque<List<Segment>>()
    private var player: MediaPlayer? = null
    private var playback: Job? = null
    private var generation = 0L
    private data class Save(val id: String, val body: String, val generation: Long)
    private val writes = Channel<Save>(Channel.UNLIMITED)
    private val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writer = writerScope.launch {
        for (save in writes) {
            try {
                store.saveSerialized(save.id, save.body)
                withContext(Dispatchers.Main) { if (save.generation == generation) saveStatus = "Сохранено" }
            } catch (_: Exception) {
                withContext(Dispatchers.Main) { saveStatus = "Не сохранено"; error = "Не удалось сохранить документ. Не закрывай приложение; экспортируй текст." }
            }
        }
    }.also { it.invokeOnCompletion { writerScope.cancel() } }
    val speech = SpeechController(app, { partial = it }, { id, value, audio ->
        partial = ""
        captureBook?.let { commitSpeech(it, id, value, audio) }
    }, { state ->
        capture = state
        if (state == SpeechState.RECORDING) recordingStarted = System.currentTimeMillis()
        if (state == SpeechState.STOPPED) {
            partial = ""
            captureBook?.let { it.checkpoint("Пауза диктовки"); saveNow(it) }
            captureBook = null
            if (closing) writes.close()
        }
    }, { error = it }, onLineBreak = { count -> captureBook?.let { appendLineBreaks(it, count) } })

    init {
        viewModelScope.launch {
            try {
                books = withContext(Dispatchers.IO) { store.all() }
                installed = withContext(Dispatchers.IO) { modelManager.installed() }
                books.filter { it.requestState == "processing" }.forEach { book ->
                    book.requestState = "interrupted"; saveNow(book)
                    error = "Предыдущая обработка прервана. Оригинал сохранён; сетевого повтора не будет."
                }
            } catch (_: Exception) { error = "Не удалось прочитать хранилище. Данные не удалены; проверь свободное место." }
            loading = false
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
        if (reading || capture == SpeechState.LOADING) return
        val book = current ?: return
        val count = if (paragraph) 2 else 1
        if (!speech.requestLineBreak(count)) appendLineBreaks(book, count)
    }

    private fun appendLineBreaks(book: Notebook, count: Int) {
        undo.addLast(book.document.segments.toList())
        if (undo.size > 100) undo.removeFirst()
        redo.clear()
        repeat(count) { book.document.appendLineBreak() }
        changed(book, immediate = true)
    }

    fun startCapture() {
        val book = current ?: return
        if (isRecording) return
        val p = preferences
        captureBook = book
        when {
            p.profile == "gigaam-v3" -> {
                if (!gigaAmReady) { captureBook = null; error = "Сначала загрузи GigaAM v3"; panel = "models"; return }
                speech.startGigaAm(gigaAm.directory, p.saveAudio)
            }
            p.profile.startsWith("vosk-") -> {
                val model = installed.find { it.id == p.modelId }
                if (model == null) { captureBook = null; error = "Выбери и установи локальную модель"; panel = "models"; return }
                speech.startLocal(model.directory, p.profile == "vosk-words", p.saveAudio)
            }
            p.profile == "android-device" -> speech.startSystem(true, language = p.language)
            p.profile.startsWith("android-system") -> speech.startSystem(false, p.profile.substringAfter(':', "").ifBlank { null }, p.language)
            else -> { captureBook = null; error = "Сначала явно выбери STT-профиль"; panel = "models" }
        }
    }
    fun stopCapture() { speech.stop() }
    fun onBackground() {
        speech.stop(true); stopPlayback(); current?.let { it.checkpoint("Уход с экрана"); saveNow(it) }
    }
    fun savePreferences(value: AppPreferences, newKey: String? = null) {
        if (isRecording && (value.profile != preferences.profile || value.modelId != preferences.modelId)) { error = "Сменить STT можно только после остановки"; return }
        try {
            if (newKey != null) secretStore.put(newKey)
            value.save(app); preferences = value
        } catch (_: Exception) { error = "Не удалось сохранить настройки или ключ" }
    }
    fun apiKey(): String = try { secretStore.get() } catch (_: Exception) { error = "Ключ недоступен. Введи его заново."; "" }
    fun correct(start: Int? = null, end: Int? = null) {
        val book = current ?: return
        if (correcting) return
        val targets = if (start != null && end != null && end > start) book.document.isolateSelection(start, end) else book.document.correctionSnapshot()
        if (targets.isEmpty()) { error = "Нет необработанной диктовки. Ручной текст — только через явное выделение."; return }
        book.checkpoint("Перед коррекцией")
        book.requestState = "processing"
        changed(book, immediate = true)
        val request = CorrectionRequest(targets, baseRevision = book.revision, context = book.document.segments.lastOrNull { it.processed }?.text.orEmpty())
        val settings = CorrectionSettings(preferences.endpoint, preferences.correctionModel, apiKey(), preferences.timeout, preferences.userPrompt)
        val dictionary = preferences.protectedWords()
        correcting = true
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { correction.correct(settings, request) }
                require(request.targets.all { target -> book.document.segments.find { it.id == target.id } == target }) { "Конфликт: фрагмент изменён; ответ не применён" }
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
                book.requestState = "done"; undo.clear(); redo.clear()
            } catch (e: Exception) {
                book.requestState = "error"
                error = if (e is IllegalArgumentException || e is IllegalStateException) e.message?.take(240) ?: "Ответ не прошёл проверку; оригинал сохранён" else "Сеть, отмена или неверный ответ. Текст не изменён; повтори вручную."
            } finally { correcting = false; changed(book, immediate = true) }
        }
    }
    fun cancelCorrection() { correction.cancel() }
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
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val progress: (Long) -> Unit = { value -> viewModelScope.launch(Dispatchers.Main) { modelProgress = value } }
                    when { input != null -> modelManager.importPackage(input, progress); url != null -> modelManager.installUrl(url, sha, progress); else -> modelManager.installCatalogue(progress) }
                }
                installed = withContext(Dispatchers.IO) { modelManager.installed() }
                error = "Модель установлена. Выбери её и профиль явно; автоматического переключения нет."
            } catch (_: OutOfMemoryError) { error = "Недостаточно памяти для модели; документ сохранён" }
            catch (e: Exception) { error = e.message?.take(220) ?: "Модель не установлена" }
            finally { modelBusy = false }
        }
    }
    fun deleteModel(id: String) {
        if (isRecording || modelBusy) return
        if (preferences.modelId == id) { error = "Сначала выбери другую модель или явно очисти активный выбор"; return }
        modelBusy = true
        viewModelScope.launch {
            try { withContext(Dispatchers.IO) { modelManager.delete(id) }; installed = withContext(Dispatchers.IO) { modelManager.installed() } }
            catch (_: Exception) { error = "Не удалось удалить модель; документы не затронуты" }
            finally { modelBusy = false }
        }
    }
    fun testConnection() {
        connectionStatus = "Проверяю /models…"
        viewModelScope.launch {
            try {
                val key = apiKey()
                val p = preferences
                val code = withContext(Dispatchers.IO) {
                    val base = p.endpoint.trimEnd('/').removeSuffix("/chat/completions").toHttpUrl()
                    require(base.isHttps && base.username.isBlank() && base.password.isBlank() && base.query == null)
                    val builder = Request.Builder().url(base.newBuilder().addPathSegment("models").build())
                    if (key.isNotBlank()) builder.header("Authorization", "Bearer $key")
                    OkHttpClient.Builder().retryOnConnectionFailure(false).followRedirects(false).callTimeout(15, TimeUnit.SECONDS).build().newCall(builder.build()).execute().use { it.code }
                }
                connectionStatus = "GET /models: HTTP $code. Это не проверка качества корректора."
            } catch (_: Exception) { connectionStatus = "Проверка не удалась. Нужны HTTPS и рабочий endpoint." }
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
    private fun changed(book: Notebook, immediate: Boolean = false) {
        book.revision++; book.updatedAt = System.currentTimeMillis(); tick++
        saveStatus = "Сохраняю…"
        debounce?.cancel()
        if (immediate) saveNow(book) else debounce = viewModelScope.launch { delay(350); saveNow(book) }
    }
    fun saveNow(book: Notebook? = current) {
        if (book == null) return
        debounce?.cancel(); saveStatus = "Сохраняю…"
        val save = Save(book.id, NotebookStore.encode(book), ++generation)
        if (!writes.trySend(save).isSuccess) { saveStatus = "Не сохранено"; error = "Хранилище закрывается; экспортируй текст" }
    }
    override fun onCleared() {
        closing = true; current?.let { it.checkpoint("Выход"); saveNow(it) }
        correction.cancel(); speech.close(); stopPlayback()
        if (!speech.busy) writes.close()
        super.onCleared()
    }
}
