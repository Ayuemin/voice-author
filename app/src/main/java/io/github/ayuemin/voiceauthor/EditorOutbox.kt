package io.github.ayuemin.voiceauthor

/**
 * Pure, in-memory outbox for speech operations waiting to be written into the notebook.
 *
 * The model never performs IO, never touches the network and never applies text to a document.
 * Persistence is the integrator's job: the whole outbox must be embedded in the same atomic
 * notebook transaction as the document it belongs to. There is deliberately no separate
 * applied-revision file, so the outbox and the text it describes can never disagree.
 *
 * Operation states are explicit and compact:
 * - [OutboxState.QUEUED]  - known unsent; safe to send when it is the head of its document.
 * - [OutboxState.SENDING] - written before the network request starts, never after.
 * - [OutboxState.UNKNOWN] - every SENDING operation at recovery. The request may or may not have
 *   reached the server, so it is never retried automatically and never applied optimistically.
 * - [OutboxState.FAILED]  - a definite failure; it is not auto-sent again.
 *
 * Success is not stored as a state. The integrator applies the operation's text and removes the
 * operation from the outbox in one notebook transaction ([resolve]). A crash between apply and
 * removal is impossible by construction; a crash before apply leaves the operation readable.
 *
 * Ordering: operations are queued and sent per document in enqueue order. An unresolved earlier
 * operation (QUEUED, SENDING, UNKNOWN or FAILED) blocks later operations of the same document, so
 * speech is never reordered. Documents are independent.
 *
 * A manual command is a single in-progress operation per document: while one exists, a second
 * command for that document is rejected. Dictation is not limited: normal dictated batches may
 * accumulate without bound while offline.
 */
enum class OutboxKind { DICTATION, COMMAND }

enum class OutboxState { QUEUED, SENDING, UNKNOWN, FAILED }

/**
 * One stable speech operation. [id] is immutable and survives whatever happens after enqueue;
 * only [EditorOutbox.retry] replaces it with a fresh id. [documentId], [targetId] and [revision]
 * identify the destination the text was captured against; [revision] is the target revision at
 * capture time and is never updated by this model.
 */
data class OutboxOperation(
    val id: String,
    val documentId: String,
    val targetId: String?,
    val revision: Long,
    val text: String,
    val kind: OutboxKind,
    val state: OutboxState = OutboxState.QUEUED,
    /** Global enqueue order, used only to keep per-document ordering stable. */
    val sequence: Long = 0,
)

/**
 * Immutable outbox value. Every mutator returns a new instance; the caller owns persistence.
 * All operations kept here are unresolved by definition, because [resolve] and [discard] remove
 * them instead of marking them.
 */
data class EditorOutbox(
    val operations: List<OutboxOperation> = emptyList(),
    /** Next global enqueue counter; persisted with the operations so order survives a restart. */
    val nextSequence: Long = 0,
) {

    /**
     * Queues [text] for [documentId]. Returns null and changes nothing when the text is blank,
     * when [id] is already used anywhere in the outbox, or when a command is already unresolved
     * for the document. Dictation may be queued without limit.
     */
    fun enqueue(
        id: String,
        documentId: String,
        targetId: String?,
        revision: Long,
        text: String,
        kind: OutboxKind,
    ): EditorOutbox? {
        if (id.isBlank() || documentId.isBlank()) return null
        if (text.isBlank()) return null
        if (operations.any { it.id == id }) return null
        if (kind == OutboxKind.COMMAND && operations.any { it.documentId == documentId && it.kind == OutboxKind.COMMAND }) {
            return null
        }
        val operation = OutboxOperation(
            id = id,
            documentId = documentId,
            targetId = targetId,
            revision = revision,
            text = text,
            kind = kind,
            state = OutboxState.QUEUED,
            sequence = nextSequence,
        )
        return copy(operations = operations + operation, nextSequence = nextSequence + 1)
    }

    /** The operation that must be resolved before anything else in [documentId]. */
    fun head(documentId: String): OutboxOperation? =
        operations.filter { it.documentId == documentId }.minByOrNull { it.sequence }

    /**
     * The only operation of [documentId] that may be sent right now, or null when the document is
     * empty or its head is not QUEUED. UNKNOWN and FAILED are never returned; UNKNOWN requires a
     * manual [retry] with a new id and FAILED requires an explicit [retry] or [discard].
     */
    fun next(documentId: String): OutboxOperation? =
        head(documentId)?.takeIf { it.state == OutboxState.QUEUED }

    /** Operations of one document in send order. */
    fun pending(documentId: String): List<OutboxOperation> =
        operations.filter { it.documentId == documentId }.sortedBy { it.sequence }

    /**
     * Records that a request is about to start. Callers must persist this before the network call
     * and must not call it for an operation that is not the head of its document. Without the
     * head check a later chunk could overtake unresolved earlier speech.
     */
    fun markSending(id: String): EditorOutbox {
        val operation = operations.firstOrNull { it.id == id } ?: return this
        if (operation.state != OutboxState.QUEUED || head(operation.documentId)?.id != id) return this
        return replace(operation.copy(state = OutboxState.SENDING))
    }

    /** A definite failure: the operation stops auto-sending until an explicit retry or discard. */
    fun markFailed(id: String): EditorOutbox {
        val operation = operations.firstOrNull { it.id == id } ?: return this
        if (operation.state != OutboxState.SENDING) return this
        return replace(operation.copy(state = OutboxState.FAILED))
    }

    /** The process lost the outcome of a request, usually on restart or a cancelled call. */
    fun markUnknown(id: String): EditorOutbox {
        val operation = operations.firstOrNull { it.id == id } ?: return this
        if (operation.state != OutboxState.SENDING) return this
        return replace(operation.copy(state = OutboxState.UNKNOWN))
    }

    /**
     * Recovery step: every SENDING operation becomes UNKNOWN because its request may or may not
     * have reached the server. Nothing is retried automatically. Call this once while loading the
     * persisted notebook, before any network work starts.
     */
    fun recover(): EditorOutbox =
        copy(operations = operations.map { if (it.state == OutboxState.SENDING) it.copy(state = OutboxState.UNKNOWN) else it })

    /**
     * Manual retry of an UNKNOWN or FAILED operation. The retried operation receives the new
     * [newId] and becomes QUEUED at its original place in the order; the old operation is gone.
     * Returns null when the operation is not retryable or [newId] is blank, equal or already used.
     * This is the only path from UNKNOWN back to QUEUED; it is never automatic.
     */
    fun retry(id: String, newId: String): EditorOutbox? {
        if (newId.isBlank() || newId == id || operations.any { it.id == newId }) return null
        val operation = operations.firstOrNull { it.id == id } ?: return null
        if (operation.state != OutboxState.UNKNOWN && operation.state != OutboxState.FAILED) return null
        return copy(
            operations = operations.map {
                if (it.id == id) operation.copy(id = newId, state = OutboxState.QUEUED) else it
            },
        )
    }

    /**
     * Removes an operation after its text was applied to the document. The integrator must apply
     * the text and remove the operation in the same notebook transaction; do not mark success
     * separately.
     */
    fun resolve(id: String): EditorOutbox = copy(operations = operations.filterNot { it.id == id })

    /** Explicitly drops an operation without applying it, e.g. a failed batch the user discards. */
    fun discard(id: String): EditorOutbox = copy(operations = operations.filterNot { it.id == id })

    private fun replace(updated: OutboxOperation): EditorOutbox =
        copy(operations = operations.map { if (it.id == updated.id) updated else it })
}

/** What ended the current dictation chunk; PAUSE intentionally never flushes. */
enum class BatchTrigger { NONE, BOUNDARY, STOP, PAUSE }

enum class BatchReason { SENTENCES, LENGTH, BOUNDARY, STOP }

data class BatchDecision(val flush: Boolean, val reason: BatchReason? = null)

/**
 * Pure batching policy for normal dictation. It targets roughly five sentences or an equivalent
 * length. The length target is a per-batch estimate, not a cap on document length and not a hard
 * limit on how much text may be dictated.
 *
 * Explicit boundary and stop requests flush. Pause never flushes: content stays in the caller's
 * buffer so resuming can continue the same batch. Commands are not batched.
 */
object EditorBatcher {
    const val TARGET_SENTENCES = 5

    /** Bounded estimate of one average sentence, used only to derive the length target. */
    const val AVERAGE_SENTENCE_LENGTH = 240

    /** 1200 UTF-16 units; comfortably inside Int, so the comparison cannot overflow. */
    const val TARGET_LENGTH = TARGET_SENTENCES * AVERAGE_SENTENCE_LENGTH

    fun decide(text: String, trigger: BatchTrigger = BatchTrigger.NONE): BatchDecision {
        if (text.isBlank()) return BatchDecision(false)
        when (trigger) {
            BatchTrigger.PAUSE -> return BatchDecision(false)
            BatchTrigger.BOUNDARY -> return BatchDecision(true, BatchReason.BOUNDARY)
            BatchTrigger.STOP -> return BatchDecision(true, BatchReason.STOP)
            BatchTrigger.NONE -> Unit
        }
        if (countCompletedSentences(text) >= TARGET_SENTENCES) return BatchDecision(true, BatchReason.SENTENCES)
        if (text.length >= TARGET_LENGTH) return BatchDecision(true, BatchReason.LENGTH)
        return BatchDecision(false)
    }

    /**
     * Splits [text] into batches of at most [TARGET_LENGTH] when possible, preferring a sentence
     * boundary and then whitespace; without punctuation it falls back to a safe hard cut. Every
     * UTF-16 unit is preserved in order, and a surrogate pair is never divided between batches.
     * The join of the result is exactly [text]; an empty input yields no batches.
     */
    fun chunks(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val result = ArrayList<String>()
        var start = 0
        while (start < text.length) {
            if (text.length - start <= TARGET_LENGTH) {
                result += text.substring(start)
                break
            }
            val limit = start + TARGET_LENGTH
            val cut = lastSentenceEnd(text, start, limit)
                ?: lastWhitespace(text, start, limit)
                ?: safeCut(text, start, limit)
            result += text.substring(start, cut)
            start = cut
        }
        return result
    }

    private fun countCompletedSentences(text: String): Int {
        var count = 0
        var i = 0
        while (i < text.length) {
            if (!isTerminator(text[i])) {
                i++
                continue
            }
            var j = i
            while (j + 1 < text.length && isTerminator(text[j + 1])) j++
            if (j + 1 == text.length || text[j + 1].isWhitespace()) count++
            i = j + 1
        }
        return count
    }

    private fun isTerminator(c: Char): Boolean = c == '.' || c == '!' || c == '?' || c == '…' || c == '。' || c == '！' || c == '？'

    private fun lastSentenceEnd(text: String, start: Int, limit: Int): Int? {
        var found: Int? = null
        var i = start
        while (i < limit) {
            if (isTerminator(text[i])) {
                var j = i
                while (j + 1 < limit && isTerminator(text[j + 1])) j++
                if (j + 1 == text.length || text[j + 1].isWhitespace()) found = j + 1
                i = j + 1
            } else {
                i++
            }
        }
        return found
    }

    private fun lastWhitespace(text: String, start: Int, limit: Int): Int? {
        var i = limit - 1
        while (i > start) {
            if (text[i].isWhitespace()) {
                var end = i + 1
                while (end < text.length && text[end].isWhitespace() && end < limit) end++
                return end
            }
            i--
        }
        return null
    }

    private fun safeCut(text: String, start: Int, limit: Int): Int {
        var cut = limit
        if (cut < text.length && cut > start &&
            text[cut - 1].isHighSurrogate() && text[cut].isLowSurrogate()
        ) {
            cut--
        }
        // A pathological two-unit document cannot be cut without splitting its pair; keep it whole.
        return if (cut <= start) text.length else cut
    }
}
