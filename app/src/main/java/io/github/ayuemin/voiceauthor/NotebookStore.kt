package io.github.ayuemin.voiceauthor

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class Version(val segments: List<Segment>, val reason: String, val createdAt: Long = System.currentTimeMillis())

/**
 * One library document. [outbox] lives in the same persisted snapshot as [document]: there is no
 * second canonical file, so the text and the speech operations that describe it cannot disagree.
 *
 * [outboxFingerprints] is storage-only metadata keyed by operation id. It binds a queued operation
 * to the endpoint/model it was captured for without changing the pure [EditorOutbox] domain. The
 * map is optional: an unbound operation is never returned by [nextOutboxOperation], so a settings
 * change cannot silently auto-send old speech to a different provider.
 */
class Notebook(val id: String = UUID.randomUUID().toString(), var title: String = "Новый документ", val document: Document = Document()) {
    val history = mutableListOf<Version>()
    val suggestions = mutableListOf<TextSuggestion>()
    var requestState = "idle"
    var updatedAt = System.currentTimeMillis()
    var revision = 0L
    var outbox: EditorOutbox = EditorOutbox()
    var outboxFingerprints: Map<String, String> = emptyMap()
        internal set

    private val storedRebuildAttempts = mutableListOf<RebuildAttempt>()

    /**
     * Explicit rebuild attempts stored in document order with stable ids. Each attempt keeps its
     * exact text, status and unresolved questions. Mutate only through
     * [addRebuildAttempt]/[replaceRebuildAttempt]/[removeRebuildAttempt], which enforce ownership:
     * an attempt must belong to this notebook, ids are unique, questions must point at their own
     * attempt, and a follow-up must reference an attempt stored here.
     */
    val rebuildAttempts: List<RebuildAttempt> get() = storedRebuildAttempts

    /** Replaces the whole list while decoding; the caller has already validated it. */
    internal fun restoreRebuildAttempts(value: List<RebuildAttempt>) {
        storedRebuildAttempts.clear()
        storedRebuildAttempts += value
    }

    fun checkpoint(reason: String) {
        if (history.lastOrNull()?.segments != document.segments) history += Version(document.segments.toList(), reason)
    }

    fun restore(index: Int) {
        val snapshot = history[index].segments.toList()
        checkpoint("Перед восстановлением")
        document.segments.clear()
        document.segments += snapshot
        revision++
        checkpoint("Восстановление версии ${index + 1}")
    }

    /** Stored provider binding for [operationId], or null when the operation is unbound. */
    fun outboxProviderFingerprint(operationId: String): String? = outboxFingerprints[operationId]

    /**
     * Binds one queued operation to a provider fingerprint. Returns false when the operation is
     * unknown or the fingerprint is blank. A user confirmation should bind the operation explicitly;
     * this method never sends anything.
     */
    fun bindOutboxProvider(operationId: String, providerFingerprint: String): Boolean {
        if (providerFingerprint.isBlank()) return false
        if (outbox.operations.none { it.id == operationId }) return false
        outboxFingerprints = outboxFingerprints + (operationId to providerFingerprint)
        return true
    }

    /** Binds every operation currently in the outbox, e.g. after the user confirmed a queue move. */
    fun bindAllOutboxProviders(providerFingerprint: String): List<String> {
        if (providerFingerprint.isBlank()) return emptyList()
        val ids = outbox.operations.map { it.id }
        outboxFingerprints = outboxFingerprints + ids.associateWith { providerFingerprint }
        return ids
    }

    /**
     * Queues speech and binds it to the provider in one step. Prefer this over assigning [outbox]
     * directly so the binding cannot be forgotten. Returns false when the outbox rejects the item.
     */
    fun enqueueOutbox(
        id: String,
        targetId: String?,
        revision: Long,
        text: String,
        kind: OutboxKind,
        providerFingerprint: String,
    ): Boolean {
        if (providerFingerprint.isBlank()) return false
        val updated = outbox.enqueue(id, this.id, targetId, revision, text, kind) ?: return false
        outbox = updated
        outboxFingerprints = outboxFingerprints + (id to providerFingerprint)
        return true
    }

    /**
     * The operation of [documentId] that may be sent for [providerFingerprint]. Returns null when
     * the head is missing, not QUEUED, or bound to another provider. Auto-send must use this method,
     * not [EditorOutbox.next] directly, so a provider change requires explicit confirmation.
     */
    fun nextOutboxOperation(documentId: String, providerFingerprint: String): OutboxOperation? =
        outbox.next(documentId)?.takeIf { outboxFingerprints[it.id] == providerFingerprint }

    /**
     * The head operation that blocks [documentId] because it is unbound or bound to another
     * provider. The UI can use it to show the queue and ask whether to send to the current endpoint.
     */
    fun outboxAwaitingProviderConfirmation(documentId: String, providerFingerprint: String): OutboxOperation? =
        outbox.head(documentId)?.takeIf {
            it.state == OutboxState.QUEUED && outboxFingerprints[it.id] != providerFingerprint
        }

    /** Removes an operation after its text was applied in the same snapshot. */
    fun resolveOutbox(operationId: String) {
        outbox = outbox.resolve(operationId)
        outboxFingerprints = outboxFingerprints - operationId
    }

    /** Drops an operation without applying it. */
    fun discardOutbox(operationId: String) {
        outbox = outbox.discard(operationId)
        outboxFingerprints = outboxFingerprints - operationId
    }

    /**
     * Manual retry that also moves the provider binding to [newId]. The old binding is removed and
     * [providerFingerprint] is stored for the retried operation.
     */
    fun retryOutbox(operationId: String, newId: String, providerFingerprint: String): Boolean {
        if (providerFingerprint.isBlank()) return false
        val updated = outbox.retry(operationId, newId) ?: return false
        outbox = updated
        outboxFingerprints = (outboxFingerprints - operationId) + (newId to providerFingerprint)
        return true
    }

    /** Stored rebuild attempt by its stable id, or null. */
    fun rebuildAttempt(attemptId: String): RebuildAttempt? =
        storedRebuildAttempts.firstOrNull { it.id == attemptId }

    /**
     * Appends [attempt] when it belongs to this notebook, its id is free, its questions are
     * uniquely identified and any previous attempt it refers to is already stored. Returns false
     * without mutating the notebook otherwise.
     */
    fun addRebuildAttempt(attempt: RebuildAttempt): Boolean {
        if (!ownsRebuildAttempt(attempt)) return false
        if (storedRebuildAttempts.any { it.id == attempt.id }) return false
        if (!hasStoredPrevious(attempt)) return false
        storedRebuildAttempts += attempt
        return true
    }

    /**
     * Replaces a stored attempt under the same id, keeping its list position and therefore its
     * order in the snapshot. Returns false for an unknown id, a foreign notebook or a broken
     * follow-up reference.
     */
    fun replaceRebuildAttempt(attempt: RebuildAttempt): Boolean {
        if (!ownsRebuildAttempt(attempt)) return false
        val index = storedRebuildAttempts.indexOfFirst { it.id == attempt.id }
        if (index < 0) return false
        if (!hasStoredPrevious(attempt)) return false
        storedRebuildAttempts[index] = attempt
        return true
    }

    /**
     * Removes an attempt unless another stored attempt still refers to it as its previous attempt;
     * dangling references would make the snapshot unreadable.
     */
    fun removeRebuildAttempt(attemptId: String): Boolean {
        if (storedRebuildAttempts.none { it.id == attemptId }) return false
        if (storedRebuildAttempts.any { it.previousAttemptId == attemptId }) return false
        storedRebuildAttempts.removeAll { it.id == attemptId }
        return true
    }

    private fun ownsRebuildAttempt(attempt: RebuildAttempt): Boolean =
        attempt.notebookId == id &&
            attempt.questions.all { it.attemptId == attempt.id } &&
            attempt.questions.map { it.id }.toSet().size == attempt.questions.size

    private fun hasStoredPrevious(attempt: RebuildAttempt): Boolean =
        attempt.previousAttemptId?.let { previous -> storedRebuildAttempts.any { it.id == previous } } ?: true
}

open class NotebookStorageException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Fail closed: a damaged snapshot is never treated as an empty document or an empty outbox. */
class NotebookCorruptionException(message: String, cause: Throwable? = null) : NotebookStorageException(message, cause)

class UnsupportedNotebookVersionException(val version: Int) :
    NotebookStorageException("Неподдерживаемая версия документа: $version")

/** A fully encoded snapshot; the document text and its outbox are written by one atomic commit. */
data class NotebookSnapshot(val id: String, val serialized: String)

/**
 * Persistent notebook storage.
 *
 * ### Atomic snapshot and outbox transaction
 * [encode] serializes the document, history, suggestions, audio references and [Notebook.outbox]
 * into one JSON object. [saveSerialized] (and [commit]) writes that whole object with
 * [AtomicFile], whose `finishWrite` fsyncs and renames the file. The method returns only after the
 * snapshot is durable, so a caller can use one of these two safe patterns:
 *
 * 1. Before sending, set the operation to SENDING in memory, build a snapshot on a single writer
 *    thread and `commit` it synchronously. Only after commit returns should the network request
 *    start. This guarantees that a process death before the request cannot leave a QUEUED item
 *    that was already sent.
 * 2. On success, apply the received text to [Notebook.document] and remove the operation
 *    ([Notebook.resolveOutbox]) in memory, then commit once. Because both changes are in the same
 *    JSON object, they become durable together; there is no separate applied-revision file and no
 *    window in which text and outbox disagree.
 *
 * [NotebookStore] is not itself thread-safe. The integrator must serialize snapshots through one
 * writer (the ViewModel writer queue already does this) and must not start a second writer.
 *
 * ### Corruption
 * Decoding validates the schema and the outbox strictly. A v2 snapshot without a valid outbox, a
 * duplicate operation id/sequence or an unknown state is rejected with
 * [NotebookCorruptionException]; it is never silently replaced by an empty outbox, because that
 * could make an uncertain send look sendable again. The source file is left untouched.
 */
class NotebookStore(private val root: File) {
    init { require(root.isDirectory || root.mkdirs()) { "Хранилище недоступно" } }

    private fun path(id: String): File {
        require(ID_PATTERN.matches(id))
        return File(root, "$id.json")
    }

    fun save(book: Notebook) = saveSerialized(book.id, encode(book))

    /** Encodes [book] without writing; useful for a serialized save queue. */
    fun snapshot(book: Notebook): NotebookSnapshot = NotebookSnapshot(book.id, encode(book))

    /**
     * Durably commits one previously encoded snapshot. Returns after AtomicFile has synced and
     * renamed the file; throws on failure. Callers must not send an operation marked SENDING until
     * this method has returned.
     */
    fun commit(snapshot: NotebookSnapshot) = saveSerialized(snapshot.id, snapshot.serialized)

    /** Encodes and durably commits [book] in one step. */
    fun commit(book: Notebook): NotebookSnapshot {
        val snapshot = snapshot(book)
        commit(snapshot)
        return snapshot
    }

    fun saveSerialized(id: String, serialized: String) {
        val atomic = AtomicFile(path(id))
        val stream = atomic.startWrite()
        try {
            stream.write(serialized.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(stream)
        } catch (error: Exception) { atomic.failWrite(stream); throw error }
    }

    fun load(id: String): Notebook {
        val text = try {
            AtomicFile(path(id)).openRead().bufferedReader().use { it.readText() }
        } catch (error: Exception) {
            throw NotebookStorageException("Не удалось прочитать документ $id", error)
        }
        return try {
            decode(text)
        } catch (error: NotebookStorageException) {
            throw error
        } catch (error: Exception) {
            throw NotebookCorruptionException("Документ $id повреждён; отправка не возобновляется автоматически", error)
        }
    }

    fun all(): List<Notebook> = root.listFiles().orEmpty()
        .filter { it.extension == "json" && ID_PATTERN.matches(it.nameWithoutExtension) }
        .map { load(it.nameWithoutExtension) }
        .sortedByDescending { it.updatedAt }

    // Soft delete: data and audio are retained, not destroyed by a list action.
    fun trash(id: String) {
        val target = File(root, "trash").also { require(it.isDirectory || it.mkdirs()) }
        require(path(id).renameTo(File(target, "$id.json"))) { "Не удалось переместить в корзину" }
    }

    companion object {
        const val SCHEMA_VERSION = 2

        private val ID_PATTERN = Regex("[a-zA-Z0-9_-]{1,80}")

        fun encode(book: Notebook): String {
            validateRebuildAttempts(book.id, book.rebuildAttempts)
            val liveIds = book.outbox.operations.mapTo(HashSet()) { it.id }
            val fingerprints = JSONObject().apply {
                book.outboxFingerprints.forEach { (id, fingerprint) ->
                    if (id in liveIds && fingerprint.isNotBlank()) put(id, fingerprint)
                }
            }
            return JSONObject().apply {
                put("schemaVersion", SCHEMA_VERSION); put("id", book.id); put("title", book.title)
                put("updatedAt", book.updatedAt); put("revision", book.revision)
                put("segments", segmentsJson(book.document.segments))
                put("events", JSONArray(book.document.events.toList()))
                put("requestState", book.requestState)
                put("suggestions", JSONArray().apply { book.suggestions.forEach { note -> put(JSONObject().apply {
                    put("segmentId", note.segmentId); put("start", note.start); put("end", note.end); put("original", note.original)
                    put("replacement", note.replacement); put("reason", note.reason); put("category", note.category); put("revision", note.revision)
                }) } })
                put("history", JSONArray().apply { book.history.forEach { version -> put(JSONObject().apply {
                    put("reason", version.reason); put("createdAt", version.createdAt); put("segments", segmentsJson(version.segments))
                }) } })
                put("outbox", outboxJson(book.outbox))
                if (fingerprints.length() > 0) put("outboxFingerprints", fingerprints)
                if (book.rebuildAttempts.isNotEmpty()) {
                    put("rebuildAttempts", JSONArray().apply {
                        book.rebuildAttempts.forEach { attempt ->
                            val encoded = try {
                                RebuildJson.encode(attempt)
                            } catch (error: RebuildJsonException) {
                                throw NotebookCorruptionException("Попытка пересборки не сериализуется", error)
                            }
                            put(JSONObject(encoded))
                        }
                    })
                }
            }.toString()
        }

        /**
         * Decodes schema v1 or v2. A v1 snapshot is migrated in memory to v2 (empty outbox); all
         * old data, history and audio references are preserved and the next save writes v2.
         */
        fun decode(value: String): Notebook {
            val json = try {
                JSONObject(value)
            } catch (error: Exception) {
                throw NotebookCorruptionException("Повреждённый JSON документа", error)
            }
            val schemaVersion = try {
                json.getInt("schemaVersion")
            } catch (error: Exception) {
                throw NotebookCorruptionException("В документе нет номера схемы", error)
            }
            if (schemaVersion != 1 && schemaVersion != SCHEMA_VERSION) {
                throw UnsupportedNotebookVersionException(schemaVersion)
            }
            return try {
                decodeBody(json, schemaVersion)
            } catch (error: NotebookStorageException) {
                throw error
            } catch (error: Exception) {
                throw NotebookCorruptionException("Повреждённый документ", error)
            }
        }

        private fun decodeBody(json: JSONObject, schemaVersion: Int): Notebook {
            val book = Notebook(json.getString("id"), json.getString("title")).apply {
                updatedAt = json.getLong("updatedAt"); revision = json.getLong("revision")
                document.segments += readSegments(json.getJSONArray("segments"))
                // v1 writers always emitted events, but an absent list must not block a migration.
                val events = json.optJSONArray("events") ?: JSONArray()
                requestState = json.optString("requestState", "idle")
                val notes = json.optJSONArray("suggestions") ?: JSONArray()
                for (i in 0 until notes.length()) {
                    val n = notes.getJSONObject(i)
                    suggestions += TextSuggestion(n.getString("segmentId"), n.getInt("start"), n.getInt("end"), n.getString("original"), n.getString("replacement"), n.getString("reason"), n.getString("category"), n.getLong("revision"))
                }
                for (i in 0 until events.length()) document.events += events.getString(i)
                val historyJson = json.getJSONArray("history")
                for (i in 0 until historyJson.length()) {
                    val v = historyJson.getJSONObject(i)
                    history += Version(readSegments(v.getJSONArray("segments")), v.getString("reason"), v.getLong("createdAt"))
                }
            }
            if (schemaVersion >= 2) {
                val outboxValue = json.opt("outbox")
                if (outboxValue == null || outboxValue == JSONObject.NULL) {
                    throw NotebookCorruptionException("В документе схемы v2 нет очереди операций")
                }
                if (outboxValue !is JSONObject) {
                    throw NotebookCorruptionException("Очередь операций повреждена")
                }
                // SENDING means a request may have left this process. Recovery turns it UNKNOWN;
                // it is never auto-sent and never applied optimistically, even after a crash.
                val outbox = readOutbox(outboxValue)
                if (outbox.operations.any { it.documentId != book.id }) {
                    throw NotebookCorruptionException("Операция очереди принадлежит чужому документу")
                }
                book.outbox = outbox.recover()
                book.outboxFingerprints = readFingerprints(json.opt("outboxFingerprints"), outbox)
                // Optional: snapshots written before attempts existed have no such key and stay valid.
                book.restoreRebuildAttempts(readRebuildAttempts(json.opt("rebuildAttempts"), book.id))
            }
            return book
        }

        /**
         * Stable, non-reversible fingerprint of the correction endpoint and model. Storing only a
         * hash keeps the provider address out of the document file while still detecting a change.
         * Blank endpoint or model yields an empty fingerprint, which cannot bind an operation.
         */
        fun providerFingerprint(endpoint: String, model: String): String {
            val endpointKey = endpoint.trim()
            val modelKey = model.trim()
            if (endpointKey.isEmpty() || modelKey.isEmpty()) return ""
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest("$endpointKey\n$modelKey".toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        }

        private fun outboxJson(outbox: EditorOutbox): JSONObject = JSONObject().apply {
            put("operations", JSONArray().apply {
                outbox.operations.forEach { operation -> put(JSONObject().apply {
                    put("id", operation.id); put("documentId", operation.documentId)
                    put("targetId", operation.targetId ?: JSONObject.NULL)
                    put("revision", operation.revision); put("text", operation.text)
                    put("kind", operation.kind.name); put("state", operation.state.name)
                    put("sequence", operation.sequence)
                }) }
            })
            put("nextSequence", outbox.nextSequence)
        }

        private fun readOutbox(json: JSONObject): EditorOutbox {
            val operationsJson = json.optJSONArray("operations")
                ?: throw NotebookCorruptionException("В очереди операций нет списка")
            val operations = ArrayList<OutboxOperation>(operationsJson.length())
            val ids = HashSet<String>()
            val sequences = HashSet<Long>()
            for (i in 0 until operationsJson.length()) {
                val o = operationsJson.getJSONObject(i)
                val id = o.getString("id")
                val documentId = o.getString("documentId")
                val text = o.getString("text")
                if (id.isBlank() || documentId.isBlank() || text.isBlank()) {
                    throw NotebookCorruptionException("Операция очереди пуста")
                }
                if (!ids.add(id)) throw NotebookCorruptionException("Повтор идентификатора операции: $id")
                val sequence = o.getLong("sequence")
                if (sequence < 0) throw NotebookCorruptionException("Отрицательный порядок операции: $id")
                if (!sequences.add(sequence)) throw NotebookCorruptionException("Повтор порядка операции: $sequence")
                val revision = o.getLong("revision")
                if (revision < 0) throw NotebookCorruptionException("Отрицательная ревизия операции: $id")
                val targetId = if (o.isNull("targetId")) null else o.getString("targetId")
                if (targetId != null && targetId.isBlank()) {
                    throw NotebookCorruptionException("Пустая цель операции: $id")
                }
                val kind = OutboxKind.valueOf(o.getString("kind"))
                val state = OutboxState.valueOf(o.getString("state"))
                operations += OutboxOperation(
                    id = id,
                    documentId = documentId,
                    targetId = targetId,
                    revision = revision,
                    text = text,
                    kind = kind,
                    state = state,
                    sequence = sequence,
                )
            }
            val nextSequence = json.getLong("nextSequence")
            if (nextSequence < 0 || operations.any { it.sequence >= nextSequence }) {
                throw NotebookCorruptionException("Счётчик порядка очереди повреждён")
            }
            return EditorOutbox(operations, nextSequence)
        }

        /**
         * Reads the optional id -> provider map. Unknown ids are pruned: the map must never grow
         * past the outbox domain. Entries without a non-blank string value are ignored, which
         * leaves the operation unbound and therefore not auto-sendable.
         */
        private fun readFingerprints(value: Any?, outbox: EditorOutbox): Map<String, String> {
            if (value == null || value == JSONObject.NULL) return emptyMap()
            if (value !is JSONObject) throw NotebookCorruptionException("Привязка очереди к провайдеру повреждена")
            val liveIds = outbox.operations.mapTo(HashSet()) { it.id }
            val result = LinkedHashMap<String, String>()
            for (id in value.keys()) {
                if (id !in liveIds) continue
                val fingerprint = value.opt(id)
                if (fingerprint is String && fingerprint.isNotBlank()) result[id] = fingerprint
            }
            return result
        }

        /**
         * Reads the optional attempt list. Every entry must decode to a complete attempt that
         * belongs to this notebook; ids must be unique and follow-up links must point inside the
         * same list. A failure is corruption, never a partially loaded list.
         */
        private fun readRebuildAttempts(value: Any?, notebookId: String): List<RebuildAttempt> {
            if (value == null || value == JSONObject.NULL) return emptyList()
            if (value !is JSONArray) throw NotebookCorruptionException("Список попыток пересборки повреждён")
            val attempts = ArrayList<RebuildAttempt>(value.length())
            for (index in 0 until value.length()) {
                val item = value.opt(index)
                if (item !is JSONObject) throw NotebookCorruptionException("Попытка пересборки повреждена")
                val attempt = try {
                    RebuildJson.decode(item.toString())
                } catch (error: RebuildJsonException) {
                    throw NotebookCorruptionException("Попытка пересборки повреждена", error)
                }
                attempts += attempt
            }
            validateRebuildAttempts(notebookId, attempts)
            return attempts
        }

        /**
         * Enforces the same ownership rules on write that [readRebuildAttempts] enforces on load,
         * so an invalid notebook cannot produce an unreadable snapshot.
         */
        private fun validateRebuildAttempts(notebookId: String, attempts: List<RebuildAttempt>) {
            val ids = HashSet<String>()
            attempts.forEach { attempt ->
                if (attempt.notebookId != notebookId) {
                    throw NotebookCorruptionException("Попытка пересборки принадлежит чужому документу")
                }
                if (!ids.add(attempt.id)) {
                    throw NotebookCorruptionException("Повтор идентификатора попытки: ${attempt.id}")
                }
                if (attempt.questions.map { it.id }.toSet().size != attempt.questions.size) {
                    throw NotebookCorruptionException("Повтор идентификатора вопроса в попытке: ${attempt.id}")
                }
                if (attempt.questions.any { it.attemptId != attempt.id }) {
                    throw NotebookCorruptionException("Вопрос относится к другой попытке: ${attempt.id}")
                }
            }
            attempts.forEach { attempt ->
                attempt.previousAttemptId?.let { previous ->
                    if (previous !in ids) {
                        throw NotebookCorruptionException("Ссылка на отсутствующую попытку: $previous")
                    }
                }
            }
        }

        private fun segmentsJson(segments: List<Segment>) = JSONArray().apply {
            segments.forEach { s -> put(JSONObject().apply {
                put("id", s.id); put("text", s.text); put("revision", s.revision); put("origin", s.origin)
                put("processed", s.processed); put("raw", s.raw); put("audio", s.audio ?: JSONObject.NULL)
            }) }
        }

        private fun readSegments(json: JSONArray): List<Segment> = (0 until json.length()).map { i ->
            val s = json.getJSONObject(i)
            Segment(s.getString("id"), s.getString("text"), s.getLong("revision"), s.getString("origin"), s.getBoolean("processed"), s.getString("raw"), if (s.isNull("audio")) null else s.getString("audio"))
        }
    }
}
