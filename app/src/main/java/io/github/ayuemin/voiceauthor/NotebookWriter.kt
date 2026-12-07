package io.github.ayuemin.voiceauthor

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Result of one [NotebookWriter.submit]. */
sealed interface WriteOutcome {
    /** The snapshot was durably committed; its generation is now the document's committed one. */
    data class Committed(val snapshot: NotebookSnapshot) : WriteOutcome

    /** A newer generation was already committed; nothing was built, mutated or written. */
    data object Stale : WriteOutcome
}

/**
 * Single-writer commit gate for notebook snapshots (a replacement for a `Queue<Save>`).
 *
 * It owns no notebook and never mutates in-memory state itself. Each document has a monotonic
 * generation counter: a caller reserves a generation with [generation] *before* deciding what to
 * snapshot, then passes it to [submit]. Submissions are serialized by one door, so:
 *
 * - A stale autosave snapshot (reserved earlier) can never overwrite a durably claimed SENDING
 *   operation or an atomic apply + remove committed with a newer generation: [submit] returns
 *   [WriteOutcome.Stale] and does not even invoke [submit]'s builder.
 * - The builder runs inside the writer lock, so it may apply the received text and remove the
 *   operation ([Notebook.resolveOutbox]) in memory and snapshot the result in one step. No other
 *   notebook write can land between that mutation and its commit.
 *
 * [submit] returns only after [sink] returned, i.e. after [NotebookStore.commit] has fsynced and
 * renamed the file. Storage failures are never swallowed; they propagate to the caller. A failed
 * sink does not advance the committed generation, so the same generation may be retried; the
 * caller decides, and must not blindly re-run a builder that already mutated memory.
 *
 * Generations are per process; they need not survive a restart because the writer serializes all
 * commits of one process.
 */
class NotebookWriter(private val sink: (NotebookSnapshot) -> Unit) : AutoCloseable {
    private val mutex = Mutex()
    private val lock = Any()
    private val issued = HashMap<String, Long>()
    private val committed = HashMap<String, Long>()
    private var pending = 0
    private var idle = CompletableDeferred<Unit>().apply { complete(Unit) }
    private var closed = false

    /**
     * Reserves the next generation for [documentId]. Call it when the snapshot work starts, not
     * when its result is ready, so a later autosave is correctly rejected as stale.
     */
    fun generation(documentId: String): Long = synchronized(lock) {
        check(!closed) { "Запись документа закрыта" }
        require(documentId.isNotBlank()) { "Пустой идентификатор документа" }
        val next = (issued[documentId] ?: 0L) + 1
        issued[documentId] = next
        next
    }

    /**
     * Builds and commits one snapshot under the single-writer lock. [build] runs only when
     * [generation] is newer than the last durable commit for [documentId]; otherwise nothing runs
     * and [WriteOutcome.Stale] is returned. [build] must not suspend and must return a snapshot of
     * [documentId]; a mismatch is a programming error and throws before writing.
     */
    suspend fun submit(documentId: String, generation: Long, build: () -> NotebookSnapshot): WriteOutcome {
        enter()
        try {
            // Validate the ticket before queueing, so a programming error cannot hide a pending
            // submission and never waits behind a slow sink.
            validate(documentId, generation)
            return mutex.withLock {
                if (generation <= lastCommitted(documentId)) return@withLock WriteOutcome.Stale
                val snapshot = build()
                require(snapshot.id == documentId) { "Снимок ${snapshot.id} относится к чужому документу" }
                sink(snapshot)
                synchronized(lock) { committed[documentId] = generation }
                WriteOutcome.Committed(snapshot)
            }
        } finally {
            leave()
        }
    }

    /** Suspends until no [submit] is running or waiting; useful before an explicit [close]. */
    suspend fun flush() {
        while (true) {
            val wait = synchronized(lock) { if (pending == 0) null else idle }
            if (wait == null) return
            wait.await()
        }
    }

    /** Rejects new generations and submissions. Does not wait; call [flush] first for that. */
    override fun close() {
        synchronized(lock) { closed = true }
    }

    private fun validate(documentId: String, generation: Long) = synchronized(lock) {
        check(!closed) { "Запись документа закрыта" }
        val lastIssued = issued[documentId] ?: 0L
        require(generation in 1..lastIssued) { "Поколение $generation не выдано для $documentId" }
    }

    private fun lastCommitted(documentId: String): Long = synchronized(lock) {
        committed[documentId] ?: 0L
    }

    private fun enter() = synchronized(lock) {
        check(!closed) { "Запись документа закрыта" }
        pending++
        if (pending == 1) idle = CompletableDeferred()
    }

    private fun leave() = synchronized(lock) {
        pending--
        if (pending == 0) idle.complete(Unit)
    }
}
