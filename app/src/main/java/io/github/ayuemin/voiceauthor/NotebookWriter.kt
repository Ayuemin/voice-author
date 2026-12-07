package io.github.ayuemin.voiceauthor

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Result of one [NotebookWriter.submit]. */
sealed interface WriteOutcome {
    /**
     * The snapshot was durably committed and this call was not cancelled while it ran. This is the
     * only outcome a caller may use as a go-ahead for network work.
     */
    data class Committed(val snapshot: NotebookSnapshot) : WriteOutcome

    /** A newer generation was already committed; the builder was not invoked and nothing was written. */
    data object Stale : WriteOutcome

    /**
     * The call was cancelled (or timed out) while it was being committed. It is never a go-ahead for
     * network work, even when the write became durable: [durable] is the committed snapshot when
     * [NotebookWriter]'s sink had already returned successfully, and `null` when nothing was written.
     *
     * A caller that gets this outcome must not send and must not roll memory back blindly: when
     * [durable] is set the generation was advanced and a retry of the same ticket is Stale, so memory
     * has to be reconciled with storage instead.
     */
    data class Cancelled(val durable: NotebookSnapshot?) : WriteOutcome
}

/**
 * Single-writer commit gate for notebook snapshots (a replacement for a `Queue<Save>`).
 *
 * It owns no notebook and never mutates in-memory state itself. Each document has a monotonic
 * generation counter. Submissions are serialized by one door, and every builder runs inside that
 * door immediately before its sink, so:
 *
 * - A builder sees the in-memory state produced by every earlier commit, and no later commit can be
 *   based on an older view.
 * - A SENDING claim that must not be lost is submitted through [submit] without a ticket: its
 *   generation is allocated inside the door, so it can never be [WriteOutcome.Stale].
 * - A ticket reserved earlier by an autosave (`generation` + `submit(documentId, generation, …)`)
 *   is rejected with [WriteOutcome.Stale] when a newer commit is already durable, and its builder
 *   does not run at all. Because [generation] must be reserved *before* the snapshot is read and the
 *   claim allocates its generation inside the door, any snapshot that could lack the claimed SENDING
 *   state carries an older ticket and is rejected. A stale autosave therefore can neither overwrite
 *   a claimed SENDING operation nor silently drop it.
 * - Abandoned tickets never block the door: a generation that is reserved but never submitted simply
 *   stays uncommitted.
 *
 * The invariants above hold only if builders read live state and a ticket is reserved before the
 * state it describes is read. Do not pass a snapshot that was encoded before [submit] was called: it
 * would be older than anything the writer committed meanwhile, and a newer ticket for it is a caller
 * bug that no writer can detect.
 *
 * ### Durability and cancellation
 *
 * [submit] performs the builder and the sink without suspending, so cancellation cannot interrupt a
 * commit half-way. It checks cancellation before entering the door and again after the sink
 * returned: a cancelled call gets [WriteOutcome.Cancelled] instead of [WriteOutcome.Committed].
 *
 * Only [WriteOutcome.Committed] is a go-ahead: a network request may start solely from it. A caller
 * that receives [WriteOutcome.Cancelled] must not send, even when `durable` is set; it reconciles
 * memory with storage and decides later: when `durable` is non-null the commit landed and advanced the
 * committed generation, so retrying the same ticket returns [WriteOutcome.Stale].
 * `CancellationException` thrown before the door opens means no sink call was made.
 *
 * Do not wrap a claim in `withContext(Dispatchers.IO)`: that helper rethrows cancellation when it
 * completes and would discard the [WriteOutcome.Cancelled] payload, turning a cancelled call into a
 * thrown exception (safe, but the caller loses the durable/in-memory reconciliation hint). Use
 * `withContext(Dispatchers.IO + NonCancellable)` for a claim that must survive cancellation, or call
 * [submit] directly from a scope whose cancellation is handled separately.
 *
 * Storage failures are never swallowed; they propagate to the caller. A failed sink does not advance
 * the committed generation, so the same generation may be retried; the caller decides, and must not
 * blindly re-run a builder that already mutated memory.
 *
 * Generations are per process; they need not survive a restart because the writer serializes all
 * commits of one process.
 */
class NotebookWriter(private val sink: (NotebookSnapshot) -> Unit) : AutoCloseable {
    /** Suspending queue for the single writer door. */
    private val mutex = Mutex()

    /**
     * Held while a builder and its sink run. [close] takes it, so it waits for an accepted write and
     * can then guarantee that no further sink call starts. Lock order is [slot] → [state].
     */
    private val slot = Any()

    /** Guards flags, counters and generations; never held across IO. */
    private val state = Any()

    private val issued = HashMap<String, Long>()
    private val committed = HashMap<String, Long>()
    private var pending = 0
    private var idle = CompletableDeferred<Unit>().apply { complete(Unit) }
    private var closed = false

    /**
     * Reserves the next generation for [documentId]. Call it when the snapshot work starts, not when
     * its result is ready. A reserved ticket only orders autosave-style snapshots; use the ticket-less
     * [submit] for a transition that must never be lost (a SENDING claim, apply + remove).
     */
    fun generation(documentId: String): Long = synchronized(state) {
        check(!closed) { "Запись документа закрыта" }
        require(documentId.isNotBlank()) { "Пустой идентификатор документа" }
        nextGeneration(documentId)
    }

    /**
     * Builds and commits one snapshot under the single-writer lock. [build] runs only when
     * [generation] is newer than the last durable commit for [documentId]; otherwise nothing runs and
     * [WriteOutcome.Stale] is returned. [build] must not suspend and must return a snapshot of
     * [documentId]; a mismatch is a programming error and throws before writing.
     *
     * Use this overload for snapshots whose content belongs to an earlier point in time (autosave). A
     * [WriteOutcome.Cancelled] result still means the write may have landed: see the class docs.
     */
    suspend fun submit(documentId: String, generation: Long, build: () -> NotebookSnapshot): WriteOutcome =
        commit(documentId, generation, build)

    /**
     * Builds and commits the current snapshot of [documentId] with a generation allocated inside the
     * writer door. It is never [WriteOutcome.Stale] and always runs in submission order after every
     * commit that was already accepted, so a claimed SENDING state cannot be dropped by a newer
     * autosave ticket. Use it for claims and apply + remove; [build] must read live state.
     */
    suspend fun submit(documentId: String, build: () -> NotebookSnapshot): WriteOutcome =
        commit(documentId, null, build)

    private suspend fun commit(
        documentId: String,
        generation: Long?,
        build: () -> NotebookSnapshot,
    ): WriteOutcome {
        val context = currentCoroutineContext()
        context.ensureActive()
        require(documentId.isNotBlank()) { "Пустой идентификатор документа" }
        if (generation != null) validateTicket(documentId, generation)
        enter()
        try {
            val outcome = mutex.withLock {
                synchronized(slot) {
                    // Checked again under the lock: a call cancelled while queued must not build or
                    // write, even when the lock happened to be free when it got here.
                    context.ensureActive()
                    runSlot(documentId, generation, build)
                }
            }
            return settle(context, outcome)
        } finally {
            leave()
        }
    }

    /** Runs with [slot] held; the only place that calls [sink]. */
    private fun runSlot(documentId: String, generation: Long?, build: () -> NotebookSnapshot): WriteOutcome {
        val target = synchronized(state) { prepare(documentId, generation) } ?: return WriteOutcome.Stale
        val snapshot = build()
        require(snapshot.id == documentId) { "Снимок ${snapshot.id} относится к чужому документу" }
        sink(snapshot)
        synchronized(state) { committed[documentId] = target }
        return WriteOutcome.Committed(snapshot)
    }

    /** Fails fast on a programming error before queueing; [prepare] re-checks the authoritative state. */
    private fun validateTicket(documentId: String, generation: Long) = synchronized(state) {
        check(!closed) { "Запись документа закрыта" }
        val lastIssued = issued[documentId] ?: 0L
        require(generation in 1..lastIssued) { "Поколение $generation не выдано для $documentId" }
    }

    /**
     * Must be called with [state] held; returns the generation to commit, or null when stale.
     *
     * It deliberately does not re-check `closed`: a submission that already passed [enter] was
     * accepted before [close] and must still land, otherwise shutdown would silently drop a write.
     * New submissions are stopped by [enter] instead.
     */
    private fun prepare(documentId: String, generation: Long?): Long? {
        if (generation == null) return nextGeneration(documentId)
        val lastIssued = issued[documentId] ?: 0L
        require(generation in 1..lastIssued) { "Поколение $generation не выдано для $documentId" }
        if (generation <= (committed[documentId] ?: 0L)) return null
        return generation
    }

    /** Must be called with [state] held. */
    private fun nextGeneration(documentId: String): Long {
        val next = (issued[documentId] ?: 0L) + 1
        issued[documentId] = next
        return next
    }

    /** A durable commit observed by a cancelled call is reported as cancelled, never as go-ahead. */
    private fun settle(context: CoroutineContext, outcome: WriteOutcome): WriteOutcome {
        if (outcome is WriteOutcome.Committed && !context.isActive) {
            return WriteOutcome.Cancelled(outcome.snapshot)
        }
        return outcome
    }

    /**
     * Stops accepting new submissions and waits until every accepted write has passed its sink.
     * It is a blocking JVM barrier, not a suspending one, so this writer is never extended by the
     * caller's dispatcher. Call it only from a thread that is not holding the writer's own locks.
     *
     * Suspends until no [submit] is running or waiting, i.e. every accepted write has passed its sink.
     * A true quiescence point: combining it with [close] leaves no window for a later sink call.
     */
    suspend fun flush() {
        while (true) {
            val wait = synchronized(state) { if (pending == 0) null else idle }
            if (wait == null) return
            wait.await()
        }
    }

    /**
     * Closes the door and returns only when no [sink] call can happen any more: new submissions and
     * generations are rejected immediately, and every submission already accepted by [enter] is
     * allowed to finish (committed or stale) before this method returns. It blocks the calling thread,
     * so it must not be called from inside the sink; waiting on a stuck sink is the caller's choice.
     *
     * This holds the same [state] lock as the door, so [flush] and [close] leave no window in which a
     * submission can slip between them and be written after [close] returned. An accepted write is
     * never dropped by shutdown: it either committed before `close` returned or its ticket was stale.
     */
    override fun close() {
        closeDrained(CLOSE_TIMEOUT_MS)
    }

    /**
     * Same barrier with a deadline. Returns true when every accepted write finished, false when the
     * deadline expired (the caller can then report an incomplete shutdown instead of hanging).
     */
    fun closeDrained(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        synchronized(state) {
            closed = true
            // Kotlin's Any hides the JVM monitor methods, so call them through java.lang.Object.
            val monitor = state as java.lang.Object
            while (pending > 0) {
                val left = (deadline - System.nanoTime()) / 1_000_000L
                if (left <= 0L) return false
                monitor.wait(left)
            }
            return true
        }
    }

    private fun enter() = synchronized(state) {
        check(!closed) { "Запись документа закрыта" }
        pending++
        if (pending == 1) idle = CompletableDeferred()
    }

    private fun leave() = synchronized(state) {
        pending--
        if (pending == 0) {
            idle.complete(Unit)
            (state as java.lang.Object).notifyAll()
        }
    }

    companion object {
        /** How long [close] may wait for an accepted write; a stuck sink must not hang the process. */
        const val CLOSE_TIMEOUT_MS = 3_000L
    }
}
