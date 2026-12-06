package io.github.ayuemin.voiceauthor

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class SpeechState { LOADING, RECORDING, STOPPED }

/** Only foreground sessions. Native capture and decode have separate bounded workers. */
class SpeechController(
    private val context: Context,
    private val onPartial: (String) -> Unit,
    private val onFinal: (String, String, String?) -> Unit,
    private val onState: (SpeechState) -> Unit,
    private val onError: (String) -> Unit,
    private val onLineBreak: (Int) -> Unit = {},
    /** Privacy-safe telemetry; must stay non-fatal and must not leak text, audio or paths. */
    private val onDiagnostic: (SpeechDiagnostic) -> Unit = {}
) : AutoCloseable {
    @Volatile var busy: Boolean = false
        private set
    @Volatile private var running = false
    @Volatile private var microphone: AudioRecord? = null
    private var system: SpeechRecognizer? = null
    private var systemEngine = SpeechDiagnostic.Engine.ANDROID_SYSTEM
    private var systemStartedAt = 0L
    private var localLineBreaks: AtomicInteger? = null
    private var systemLineBreaks = 0

    /** Local split is ordered with PCM. Android services expose only an utterance result. */
    fun requestLineBreak(count: Int): Boolean {
        require(count in 1..2)
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!busy) return false
        localLineBreaks?.let { it.addAndGet(count); return true }
        if (system != null) { systemLineBreaks += count; return true }
        return false
    }
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var session = ""
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private var focus: AudioFocusRequest? = null
    private fun state(value: SpeechState) { main.post { onState(value) } }
    private fun error(message: String) { main.post { onError(message) } }

    /** Telemetry is best effort: a failing or throwing sink must never disturb the session. */
    private fun diagnose(event: SpeechDiagnostic) { try { onDiagnostic(event) } catch (_: Throwable) { } }

    fun startLocal(modelDirectory: File, detailed: Boolean, keepAudio: Boolean) =
        startLocalDecoder(SpeechDiagnostic.Engine.VOSK, detailed, keepAudio) { NativeDecoder(modelDirectory, detailed) }

    fun startGigaAm(modelDirectory: File, keepAudio: Boolean) =
        startLocalDecoder(SpeechDiagnostic.Engine.GIGAAM, false, keepAudio) { GigaAmDecoder(modelDirectory) }

    @android.annotation.SuppressLint("MissingPermission")
    private fun startLocalDecoder(engine: SpeechDiagnostic.Engine, detailed: Boolean, keepAudio: Boolean, createDecoder: () -> PcmDecoder) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (busy) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { diagnose(SpeechDiagnostic(engine, SpeechDiagnostic.Phase.ERROR_MICROPHONE_PERMISSION)); error("Нет разрешения микрофона"); return }
        val audioDirectory = File(context.filesDir, "audio")
        if (keepAudio && context.filesDir.usableSpace < 32L * 1024 * 1024) { diagnose(SpeechDiagnostic(engine, SpeechDiagnostic.Phase.ERROR_AUDIO_STORAGE)); error("Для хранения записи нужно не менее 32 МБ свободного места"); return }
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener({ change -> if (change != AudioManager.AUDIOFOCUS_GAIN) stop() }, main).build()
        if (audioManager.requestAudioFocus(request) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { diagnose(SpeechDiagnostic(engine, SpeechDiagnostic.Phase.ERROR_AUDIO_FOCUS)); error("Не удалось получить аудиофокус; запись не началась"); return }
        diagnose(SpeechDiagnostic(engine, SpeechDiagnostic.Phase.STARTED))
        val startedAt = android.os.SystemClock.elapsedRealtime()
        focus = request
        busy = true; running = true; session = UUID.randomUUID().toString()
        val sessionId = session
        val lineBreaks = AtomicInteger()
        localLineBreaks = lineBreaks
        onState(SpeechState.LOADING)
        worker.execute {
            var producer: Thread? = null
            // Offline segment inference can take several seconds on slower phones.
            // Bound the backlog to roughly 16 s (~512 KiB) without dropping audio.
            val queue = ArrayBlockingQueue<Chunk>(128)
            val captureEnded = AtomicBoolean(false)
            val failed = AtomicBoolean(false)
            var sequence = 0
            var lastEnd = 0L
            var segmentStart = 0L
            var decodedSegments = 0
            var decodeMs = 0L
            // Aggregates only: no per-chunk or per-partial telemetry.
            fun report(phase: SpeechDiagnostic.Phase, durationMs: Long? = null, errorCode: Int? = null, count: Int? = null) =
                diagnose(SpeechDiagnostic(engine, phase, durationMs, errorCode, count))
            val audioName = "$sessionId.wav"
            fun publish(value: String, end: Long) {
                if (value.isBlank()) return
                decodedSegments++
                val id = "$sessionId:${++sequence}"
                val audio = if (keepAudio) "$audioName#${segmentStart * 1000 / 16000}#${end * 1000 / 16000}" else null
                segmentStart = end
                main.post { onFinal(id, value, audio) }
            }
            try {
                createDecoder().use { decoder ->
                    report(SpeechDiagnostic.Phase.LOADED, durationMs = android.os.SystemClock.elapsedRealtime() - startedAt)
                    if (running) {
                        val minimum = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                        check(minimum > 0) { "Формат микрофона 16 kHz недоступен" }
                        val record = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minimum * 4, 16384))
                        microphone = record
                        check(record.state == AudioRecord.STATE_INITIALIZED) { "Не удалось открыть микрофон" }
                        record.startRecording()
                        check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Микрофон занят" }
                        state(SpeechState.RECORDING)
                        report(SpeechDiagnostic.Phase.RECORDING)
                        producer = Thread({
                            var wav: RandomAccessFile? = null
                            var bytesWritten = 0L
                            var samples = 0L
                            try {
                                if (keepAudio) {
                                    check(audioDirectory.isDirectory || audioDirectory.mkdirs())
                                    wav = RandomAccessFile(File(audioDirectory, audioName), "rw").also { writeWavHeader(it, 0) }
                                }
                                while (running) {
                                    val bytes = ByteArray(4096)
                                    val count = record.read(bytes, 0, bytes.size, AudioRecord.READ_BLOCKING)
                                    if (count < 0) { if (running) { report(SpeechDiagnostic.Phase.ERROR_MICROPHONE_INTERRUPTED, errorCode = count); error("Микрофон прерван ($count); стабильный текст сохранён") }; break }
                                    if (count == 0) continue
                                    check(count % 2 == 0)
                                    wav?.write(bytes, 0, count)
                                    bytesWritten += count; samples += count / 2
                                    check(bytesWritten <= 1024L * 1024 * 1024) { "Сеанс слишком длинный; заверши и продолжи новым" }
                                    val breaks = lineBreaks.getAndSet(0)
                                    if (!queue.offer(Chunk(bytes, count, samples, breaks), 100, TimeUnit.MILLISECONDS)) {
                                        lineBreaks.addAndGet(breaks)
                                        failed.set(true); report(SpeechDiagnostic.Phase.ERROR_QUEUE_OVERFLOW); error("STT не успевает: очередь аудио заполнена. Сеанс остановлен, без скрытого пропуска."); break
                                    }
                                }
                            } catch (_: SecurityException) { failed.set(true); report(SpeechDiagnostic.Phase.ERROR_MICROPHONE_PERMISSION); error("Разрешение микрофона отозвано; стабильный текст сохранён") }
                            catch (_: Exception) { failed.set(true); report(SpeechDiagnostic.Phase.ERROR_MICROPHONE); error("Захват или сохранение звука прерваны; проверь свободное место") }
                            finally {
                                running = false
                                try { record.stop() } catch (_: Exception) { }
                                record.release(); microphone = null
                                try { wav?.let { writeWavHeader(it, bytesWritten); it.fd.sync(); it.close() } } catch (_: Exception) { report(SpeechDiagnostic.Phase.ERROR_AUDIO_STORAGE); error("Не удалось завершить аудиофайл; текст сохранён отдельно") }
                                captureEnded.set(true)
                            }
                        }, "voice-author-capture").also { it.start() }
                        var lastPartialTime = 0L
                        while (!captureEnded.get() || queue.isNotEmpty()) {
                            val chunk = queue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                            val decodeStart = android.os.SystemClock.elapsedRealtime()
                            val event = decoder.accept(chunk.bytes, chunk.count)
                            decodeMs += android.os.SystemClock.elapsedRealtime() - decodeStart
                            lastEnd = chunk.endSamples
                            event.finalText?.let { publish(it, chunk.endSamples) }
                            if (chunk.lineBreaks > 0) {
                                val flushStart = android.os.SystemClock.elapsedRealtime()
                                val flushed = decoder.flushSegment()
                                decodeMs += android.os.SystemClock.elapsedRealtime() - flushStart
                                publish(flushed, chunk.endSamples)
                                main.post { onPartial(""); onLineBreak(chunk.lineBreaks) }
                                continue
                            }
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (event.partial != null && now - lastPartialTime >= if (detailed) 750 else 250) {
                                lastPartialTime = now
                                main.post { onPartial(event.partial) }
                            }
                        }
                    }
                    val finishStart = android.os.SystemClock.elapsedRealtime()
                    val tail = decoder.finish()
                    decodeMs += android.os.SystemClock.elapsedRealtime() - finishStart
                    publish(tail, lastEnd)
                }
            } catch (_: OutOfMemoryError) { failed.set(true); report(SpeechDiagnostic.Phase.ERROR_OUT_OF_MEMORY); error("Недостаточно памяти для модели. Выбери другой пакет или профиль; текст сохранён") }
            catch (e: Exception) { failed.set(true); report(SpeechDiagnostic.Phase.ERROR_DECODER); error(e.message?.takeIf { !it.contains('/') }?.take(140) ?: "Ошибка локального STT; проверь совместимость модели. Автопереключения нет.") }
            catch (_: LinkageError) { failed.set(true); report(SpeechDiagnostic.Phase.ERROR_NATIVE_LOAD); error("Нативный движок не загрузился на этом ABI; автоматического сетевого fallback нет") }
            finally {
                report(SpeechDiagnostic.Phase.STOPPED, durationMs = android.os.SystemClock.elapsedRealtime() - startedAt, count = decodedSegments)
                if (decodedSegments > 0 && decodeMs > 0) report(SpeechDiagnostic.Phase.SEGMENT_PROCESSED, durationMs = decodeMs / decodedSegments, count = decodedSegments)
                running = false
                try { microphone?.stop() } catch (_: Exception) { }
                producer?.join(3000)
                // If construction failed before producer ownership, release the microphone here.
                if (producer == null) { try { microphone?.release() } catch (_: Exception) { }; microphone = null }
                main.post {
                    if (session == sessionId) {
                        focus?.let { audioManager.abandonAudioFocusRequest(it) }; focus = null
                        localLineBreaks = null
                        lineBreaks.getAndSet(0).takeIf { it > 0 }?.let(onLineBreak)
                        busy = false; onPartial(""); onState(SpeechState.STOPPED)
                    }
                }
            }
        }
    }

    fun startSystem(onDevice: Boolean, component: String? = null, language: String = "ru-RU") {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (busy) return
        val engine = if (onDevice) SpeechDiagnostic.Engine.ANDROID_ON_DEVICE else SpeechDiagnostic.Engine.ANDROID_SYSTEM
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) { diagnose(SpeechDiagnostic(engine, SpeechDiagnostic.Phase.ERROR_MICROPHONE_PERMISSION)); error("Нет разрешения микрофона"); return }
        if (onDevice && (Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context))) { diagnose(SpeechDiagnostic(engine, SpeechDiagnostic.Phase.ERROR_SYSTEM_START)); error("Android on-device недоступен. Другой движок не включён."); return }
        if (!onDevice && !SpeechRecognizer.isRecognitionAvailable(context)) { diagnose(SpeechDiagnostic(engine, SpeechDiagnostic.Phase.ERROR_SYSTEM_START)); error("Системный сервис распознавания отсутствует"); return }
        diagnose(SpeechDiagnostic(engine, SpeechDiagnostic.Phase.STARTED))
        val startedAt = android.os.SystemClock.elapsedRealtime()
        busy = true; running = true; session = UUID.randomUUID().toString()
        val id = session
        systemEngine = engine
        systemStartedAt = startedAt
        onState(SpeechState.LOADING)
        try {
            val recognizer = if (onDevice && Build.VERSION.SDK_INT >= 31) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            else if (component != null) SpeechRecognizer.createSpeechRecognizer(context, ComponentName.unflattenFromString(component) ?: throw IllegalArgumentException("Неверный системный компонент"))
            else SpeechRecognizer.createSpeechRecognizer(context)
            system = recognizer
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language).putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, onDevice)
            if (Build.VERSION.SDK_INT >= 33) intent.putExtra(RecognizerIntent.EXTRA_MASK_OFFENSIVE_WORDS, false)
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) { if (busy && session == id) { diagnose(SpeechDiagnostic(engine, SpeechDiagnostic.Phase.RECORDING, android.os.SystemClock.elapsedRealtime() - startedAt)); onState(SpeechState.RECORDING) } }
                override fun onBeginningOfSpeech() { }
                override fun onRmsChanged(rmsdB: Float) { }
                override fun onBufferReceived(buffer: ByteArray?) { }
                override fun onEndOfSpeech() { }
                override fun onError(code: Int) { if (busy && session == id) { diagnose(SpeechDiagnostic(engine, SpeechDiagnostic.Phase.ERROR_SYSTEM_STT, errorCode = code)); onError("Android STT: ошибка $code. Проверь русский язык/сервис; скрытого fallback нет."); finishSystem(id) } }
                override fun onResults(results: Bundle?) {
                    if (busy && session == id) {
                        results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { onFinal("$id:1", it, null) }
                        finishSystem(id)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) { if (busy && session == id) onPartial(partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()) }
                override fun onEvent(eventType: Int, params: Bundle?) { }
            })
            var attempted = false
            fun listen() { if (busy && running && session == id && !attempted) { attempted = true; recognizer.startListening(intent) } }
            if (Build.VERSION.SDK_INT >= 33) {
                recognizer.checkRecognitionSupport(intent, context.mainExecutor, object : RecognitionSupportCallback {
                    override fun onSupportResult(support: RecognitionSupport) {
                        if (!busy || session != id || !running) return
                        if (onDevice && support.installedOnDeviceLanguages.isNotEmpty() && support.installedOnDeviceLanguages.none { it.equals(language, true) || it.substringBefore('-').equals(language.substringBefore('-'), true) }) {
                            diagnose(SpeechDiagnostic(engine, SpeechDiagnostic.Phase.ERROR_SYSTEM_START))
                            onError("В on-device не установлен выбранный язык. Загрузи его в настройках Android."); finishSystem(id)
                        } else listen()
                    }
                    override fun onError(error: Int) { if (busy && session == id) listen() }
                })
                main.postDelayed({ if (busy && session == id && !attempted) { onError("Системный сервис не ответил на проверку поддержки языка"); finishSystem(id) } }, 5000)
            } else listen()
        } catch (_: Exception) { diagnose(SpeechDiagnostic(engine, SpeechDiagnostic.Phase.ERROR_SYSTEM_START)); error("Не удалось запустить выбранный системный STT"); finishSystem(id) }
    }
    private fun finishSystem(id: String) {
        if (session != id) return
        diagnose(SpeechDiagnostic(systemEngine, SpeechDiagnostic.Phase.STOPPED, android.os.SystemClock.elapsedRealtime() - systemStartedAt))
        try { system?.destroy() } catch (_: Exception) { }
        system = null; running = false; busy = false
        if (systemLineBreaks > 0) onLineBreak(systemLineBreaks)
        systemLineBreaks = 0
        onPartial(""); onState(SpeechState.STOPPED)
    }
    fun stop(immediate: Boolean = false) {
        if (!busy) return
        running = false
        val recognizer = system
        if (recognizer != null) {
            val id = session
            try { if (immediate) { recognizer.cancel(); finishSystem(id) } else { recognizer.stopListening(); main.postDelayed({ if (busy && session == id) finishSystem(id) }, 2000) } }
            catch (_: Exception) { finishSystem(id) }
        } else try { microphone?.stop() } catch (_: Exception) { }
    }
    override fun close() { stop(true); worker.shutdown() }
    private data class Chunk(val bytes: ByteArray, val count: Int, val endSamples: Long, val lineBreaks: Int)
    companion object {
        private fun writeWavHeader(file: RandomAccessFile, bytes: Long) {
            fun little(value: Long, count: Int) { repeat(count) { index -> file.write(((value ushr (index * 8)) and 255).toInt()) } }
            file.seek(0); file.writeBytes("RIFF"); little(bytes + 36, 4); file.writeBytes("WAVEfmt "); little(16, 4); little(1, 2); little(1, 2)
            little(16000, 4); little(32000, 4); little(2, 2); little(16, 2); file.writeBytes("data"); little(bytes, 4)
        }
    }
}
