package io.github.ayuemin.voiceauthor

import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executor
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException

/**
 * Fixed vocabulary for the local diagnostics journal.
 *
 * Entries carry only these tokens, an HTTP status and a duration. There is deliberately
 * no free-text field anywhere on the write path, so keys, headers, URLs, prompts, draft
 * text, replies and raw exception messages cannot leak into the journal by construction.
 */
enum class DiagnosticStage(val token: String) {
    ENDPOINT_CHECK("endpoint_check"),
    REQUEST_BUILD("request_build"),
    TRANSPORT_START("transport_start"),
    HTTP_RESPONSE("http_response"),
    RESPONSE_PARSE("response_parse"),
    SCHEMA_CHECK("schema_check"),
    APPLY("apply"),
    FINISH("finish"),
    CANCEL("cancel"),
    ERROR("error"),
    SPEECH("speech"),
    CAPTURE_PREFLIGHT("capture_preflight"),
    GIGAAM_INSTALL("gigaam_install"),
    VOSK_INSTALL("vosk_install"),
    MODEL_DELETE("model_delete"),
    CONNECTION_TEST("connection_test"),
    DOCUMENT_READ("document_read"),
    DOCUMENT_WRITE("document_write"),
    KEY_ACCESS("key_access");

    companion object {
        private val byToken = entries.associateBy { it.token }
        fun fromToken(value: String): DiagnosticStage? = byToken[value]
    }
}

enum class DiagnosticCode(val token: String) {
    OK("ok"),
    STARTED("started"),
    DNS("dns"),
    CONNECT("connect"),
    OUT_OF_MEMORY("out_of_memory"),
    PERMISSION("permission"),
    CANCELLED("cancelled"),
    TIMEOUT("timeout"),
    NETWORK("network"),
    TLS("tls"),
    HTTP_STATUS("http_status"),
    INVALID_RESPONSE("invalid_response"),
    CONFIG("config"),
    CONFLICT("conflict"),
    REJECTED("rejected"),
    STORAGE("storage"),
    UNKNOWN("unknown");

    companion object {
        private val byToken = entries.associateBy { it.token }
        fun fromToken(value: String): DiagnosticCode? = byToken[value]
    }
}

/** Classifies an exception by its type only; the message is never read or stored. */
object DiagnosticsClassifier {
    fun classify(error: Throwable): DiagnosticCode = when (error) {
        is CorrectionHttpException -> DiagnosticCode.HTTP_STATUS
        is SocketTimeoutException, is InterruptedIOException -> DiagnosticCode.TIMEOUT
        is SSLException -> DiagnosticCode.TLS
        is UnknownHostException -> DiagnosticCode.DNS
        is ConnectException -> DiagnosticCode.CONNECT
        is IOException -> DiagnosticCode.NETWORK
        is OutOfMemoryError -> DiagnosticCode.OUT_OF_MEMORY
        is CancellationException -> DiagnosticCode.CANCELLED
        is org.json.JSONException -> DiagnosticCode.INVALID_RESPONSE
        is IllegalArgumentException, is IllegalStateException -> DiagnosticCode.CONFIG
        else -> DiagnosticCode.UNKNOWN
    }
}

data class DiagnosticEntry(
    val at: Long,
    val stage: DiagnosticStage,
    val code: DiagnosticCode,
    val httpStatus: Int?,
    val elapsedMs: Long?,
    val speech: SpeechDiagnostic? = null,
)

/**
 * Bounded, append-only local journal. Never transmitted automatically; the only ways out
 * are the explicit copy/export actions in the diagnostics panel.
 */
class DiagnosticsStore(
    private val file: File,
    private val maxEntries: Int = 120,
    private val maxBytes: Int = 16 * 1024,
    private val executor: Executor = Executor { it.run() },
) {
    private val lock = Any()
    private val entries = ArrayDeque<String>()
    // Each entry includes one delimiter byte; the final delimiter is not rendered.
    private var bytesWithDelimiters = 0
    private var dirty = false
    private var scheduled = false

    init { load() }

    fun record(
        stage: DiagnosticStage,
        code: DiagnosticCode = DiagnosticCode.OK,
        httpStatus: Int? = null,
        elapsedMs: Long? = null,
    ) {
        val entry = DiagnosticEntry(
            at = System.currentTimeMillis(),
            stage = stage,
            code = code,
            httpStatus = httpStatus?.takeIf { it in 100..599 },
            elapsedMs = elapsedMs?.coerceIn(0, 600_000),
        )
        append(entry)
    }

    fun record(event: SpeechDiagnostic) {
        val code = if (event.phase.name.startsWith("ERROR_")) DiagnosticCode.REJECTED else DiagnosticCode.OK
        append(DiagnosticEntry(System.currentTimeMillis(), DiagnosticStage.SPEECH, code, null, null,
            event.copy(durationMs = event.durationMs?.coerceIn(0, MAX_SPEECH_MS),
                errorCode = event.errorCode?.takeIf { it in -1000..1000 }, count = event.count?.coerceIn(0, 100000))))
    }

    private fun append(entry: DiagnosticEntry) = synchronized(lock) {
        appendLine(format(entry))
        scheduleWrite()
    }

    fun clear() = synchronized(lock) {
        entries.clear()
        bytesWithDelimiters = 0
        scheduleWrite()
    }

    // Called with lock held. Coalesce bursts and keep file writes off the UI/decoder threads.
    private fun scheduleWrite() {
        dirty = true
        if (scheduled) return
        scheduled = true
        try {
            executor.execute {
                while (true) {
                    val snapshot = synchronized(lock) {
                        if (!dirty) { scheduled = false; null }
                        else { dirty = false; render() }
                    } ?: break
                    persist(snapshot)
                }
            }
        } catch (_: Exception) { scheduled = false }
    }

    fun count(): Int = synchronized(lock) { entries.size }

    fun render(): String = synchronized(lock) { entries.joinToString("\n") }

    private fun appendLine(line: String) {
        // format() emits only ASCII: timestamp, enum tokens and numbers.
        entries.addLast(line)
        bytesWithDelimiters += line.length + 1
        while (entries.isNotEmpty() && (entries.size > maxEntries || bytesWithDelimiters - 1 > maxBytes)) {
            bytesWithDelimiters -= entries.removeFirst().length + 1
        }
    }

    private fun format(entry: DiagnosticEntry): String = buildString {
        append(TIMESTAMP.format(Instant.ofEpochMilli(entry.at)))
        append(" stage=").append(entry.stage.token)
        append(" code=").append(entry.code.token)
        entry.httpStatus?.let { append(" http=").append(it) }
        entry.elapsedMs?.let { append(" ms=").append(it) }
        entry.speech?.let { event ->
            append(" engine=").append(event.engine.name.lowercase())
            append(" phase=").append(event.phase.name.lowercase())
            event.durationMs?.let { append(" duration_ms=").append(it) }
            event.errorCode?.let { append(" android_code=").append(it) }
            event.count?.let { append(" count=").append(it) }
        }
    }

    private fun persist(snapshot: String) {
        try {
            val atomic = AtomicFile(file)
            val stream = atomic.startWrite()
            try {
                stream.write(snapshot.toByteArray(Charsets.UTF_8))
                stream.flush()
                atomic.finishWrite(stream)
            } catch (error: Exception) {
                atomic.failWrite(stream)
                throw error
            }
        } catch (_: Exception) {
            // Diagnostics must never break the feature it observes.
        }
    }

    private fun load() {
        try {
            AtomicFile(file).openRead().use { input ->
                if (input.channel.size() > maxBytes) return
                input.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line -> parse(line)?.let { appendLine(format(it)) } }
                }
            }
        } catch (_: Exception) {
            entries.clear()
            bytesWithDelimiters = 0
        }
    }

    private fun parse(line: String): DiagnosticEntry? {
        if (line.length > 256) return null
        val fields = line.split(' ').filter { it.isNotEmpty() }
        if (fields.size < 3) return null
        val at = runCatching { Instant.parse(fields[0]).toEpochMilli() }.getOrNull() ?: return null
        val stage = fields[1].removePrefix("stage=").takeIf { fields[1].startsWith("stage=") }
            ?.let { DiagnosticStage.fromToken(it) } ?: return null
        val code = fields[2].removePrefix("code=").takeIf { fields[2].startsWith("code=") }
            ?.let { DiagnosticCode.fromToken(it) } ?: return null
        var http: Int? = null
        var ms: Long? = null
        var engine: SpeechDiagnostic.Engine? = null
        var phase: SpeechDiagnostic.Phase? = null
        var duration: Long? = null
        var error: Int? = null
        var count: Int? = null
        for (field in fields.drop(3)) {
            when {
                field.startsWith("http=") -> http = field.removePrefix("http=").toIntOrNull()?.takeIf { it in 100..599 }
                field.startsWith("ms=") -> ms = field.removePrefix("ms=").toLongOrNull()?.coerceIn(0, 600_000)
                field.startsWith("engine=") -> engine = SpeechDiagnostic.Engine.entries.find { it.name.lowercase() == field.substringAfter('=') }
                field.startsWith("phase=") -> phase = SpeechDiagnostic.Phase.entries.find { it.name.lowercase() == field.substringAfter('=') }
                field.startsWith("duration_ms=") -> duration = field.substringAfter('=').toLongOrNull()?.coerceIn(0, MAX_SPEECH_MS)
                field.startsWith("android_code=") -> error = field.substringAfter('=').toIntOrNull()?.takeIf { it in -1000..1000 }
                field.startsWith("count=") -> count = field.substringAfter('=').toIntOrNull()?.coerceIn(0, 100000)
                else -> return null
            }
        }
        val speech = if (stage == DiagnosticStage.SPEECH) SpeechDiagnostic(engine ?: return null, phase ?: return null, duration, error, count) else null
        return DiagnosticEntry(at, stage, code, http, ms, speech)
    }

    companion object {
        private const val MAX_SPEECH_MS = 86_400_000L
        private val TIMESTAMP: DateTimeFormatter =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC)
    }
}

/** Correction pipeline hook: stage transitions, a fixed code, the HTTP status and elapsed ms. */
fun interface CorrectionTrace {
    fun onEvent(stage: DiagnosticStage, code: DiagnosticCode, httpStatus: Int?, elapsedMs: Long?)

    companion object {
        val NONE = CorrectionTrace { _, _, _, _ -> }
    }
}
