package io.github.ayuemin.voiceauthor

import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** Why one [EditorQueueDriver.drain] pass stopped. */
enum class DrainStop {
    /** Every claimable operation of every listed document was tried and resolved. */
    NONE,

    /** Another drain is still running; this call did nothing. */
    ALREADY_DRAINING,

    /** No connectivity at the start or before a claim; nothing was claimed. */
    OFFLINE,

    /** The user has not allowed sending; nothing was claimed. */
    NOT_OPTED_IN,

    /** No current provider binding; nothing was claimed and nothing was rebound. */
    NO_PROVIDER,

    /** The provider binding changed during the pass; the driver stopped instead of reassigning. */
    PROVIDER_CHANGED,

    /** [EditorQueueDriver.Hooks.claimNext] returned an operation that is not durably SENDING. */
    UNSAFE_CLAIM,
}

/** Outcome of one drain pass. [applied] counts only operations that were applied and removed. */
data class DrainResult(val applied: Int, val stop: DrainStop)

/**
 * Small suspend orchestrator for the persistent editor outbox.
 *
 * It owns no storage, no network client and no notebook reference: every side effect is an injected
 * suspend hook, so the ordering rules below are testable and the integrator keeps the single writer.
 *
 * Guarantees:
 * - Connectivity, opt-in and the current provider fingerprint are read before every claim. A
 *   provider change during the pass stops the pass; this driver never reassigns a binding.
 * - One operation is claimed at a time: [Hooks.claimNext] persists SENDING durably and returns the
 *   stored operation; [Hooks.send] runs only after that call returned and the state is SENDING.
 * - Exactly one transport attempt per claimed operation. Success is committed as apply + remove +
 *   save of the same notebook in one [Hooks.applyAndRemove] call.
 * - A thrown network error or cancellation after the claim persists UNKNOWN and is never retried
 *   here. A definite HTTP/validation failure persists FAILED. Both block only their own document.
 * - Per-document order is preserved by resolving one operation before claiming the next operation
 *   of the same document; different documents are independent.
 * - A second concurrent [drain] does nothing instead of starting an overlapping pass.
 *
 * UNKNOWN operations are not resent automatically. They return to the queue only through the
 * existing manual retry path, which is not part of this driver.
 */
class EditorQueueDriver(private val hooks: Hooks) {

    /**
     * Integrator side. Every method may suspend and must not perform hidden network work.
     *
     * [claimNext] must, in one durable notebook commit, select the head operation of [documentId]
     * when it is QUEUED and bound to [providerFingerprint], set it to SENDING, save the notebook,
     * and only then return that stored operation. It must return null when nothing is claimable
     * (empty document, blocked head, or a head bound to another provider) and must never rebind.
     *
     * [send] performs one attempt and returns the replacement text; it either returns a value or
     * throws. [applyAndRemove] applies the returned text and removes the operation in one
     * transaction of the same notebook, returning true only after that commit is durable.
     * [markUnknown] and [markFailed] must persist the state change through the same writer.
     *
     * If [claimNext] itself throws after its commit, the operation is already durably SENDING and
     * existing recovery turns it into UNKNOWN; the driver adds no second state change.
     */
    interface Hooks {
        suspend fun isConnected(): Boolean
        suspend fun isOptedIn(): Boolean
        suspend fun providerFingerprint(): String?
        suspend fun documentIds(): List<String>
        suspend fun claimNext(documentId: String, providerFingerprint: String): OutboxOperation?
        suspend fun send(operation: OutboxOperation): String
        suspend fun applyAndRemove(documentId: String, operationId: String, text: String): Boolean
        suspend fun markUnknown(documentId: String, operationId: String)
        suspend fun markFailed(documentId: String, operationId: String)
    }

    private val draining = Mutex()

    suspend fun drain(): DrainResult {
        if (!draining.tryLock()) return DrainResult(applied = 0, stop = DrainStop.ALREADY_DRAINING)
        try {
            val first = readGate()
            if (first !is Gate.Ready) return DrainResult(applied = 0, stop = first.stop())
            val provider = first.provider
            var applied = 0
            for (documentId in hooks.documentIds()) {
                while (true) {
                    val gate = readGate()
                    if (gate !is Gate.Ready) return DrainResult(applied, gate.stop())
                    if (gate.provider != provider) return DrainResult(applied, DrainStop.PROVIDER_CHANGED)
                    val operation = hooks.claimNext(documentId, provider) ?: break
                    if (operation.state != OutboxState.SENDING || operation.documentId != documentId) {
                        return DrainResult(applied, DrainStop.UNSAFE_CLAIM)
                    }
                    when (deliver(operation)) {
                        Outcome.APPLIED -> applied++
                        Outcome.FAILED, Outcome.UNCERTAIN -> break
                    }
                }
            }
            return DrainResult(applied, DrainStop.NONE)
        } finally {
            draining.unlock()
        }
    }

    private suspend fun deliver(operation: OutboxOperation): Outcome {
        val text = try {
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            hooks.send(operation)
        } catch (cancelled: CancellationException) {
            persistUnknownIgnoringFailure(operation)
            throw cancelled
        } catch (error: Throwable) {
            if (isDefiniteFailure(error)) {
                withContext(NonCancellable) { hooks.markFailed(operation.documentId, operation.id) }
                return Outcome.FAILED
            }
            persistUnknown(operation)
            return Outcome.UNCERTAIN
        }
        if (text.isBlank()) {
            withContext(NonCancellable) { hooks.markFailed(operation.documentId, operation.id) }
            return Outcome.FAILED
        }
        val applied = try {
            hooks.applyAndRemove(operation.documentId, operation.id, text)
        } catch (cancelled: CancellationException) {
            persistUnknownIgnoringFailure(operation)
            throw cancelled
        } catch (error: Throwable) {
            persistUnknown(operation)
            return Outcome.UNCERTAIN
        }
        if (!applied) {
            persistUnknown(operation)
            return Outcome.UNCERTAIN
        }
        return Outcome.APPLIED
    }

    private suspend fun persistUnknown(operation: OutboxOperation) {
        withContext(NonCancellable) { hooks.markUnknown(operation.documentId, operation.id) }
    }

    /**
     * Best effort on the cancellation path: the original cancellation must reach the caller, and a
     * failed write still leaves a durable SENDING operation, which recovery maps to UNKNOWN.
     */
    private suspend fun persistUnknownIgnoringFailure(operation: OutboxOperation) {
        try {
            persistUnknown(operation)
        } catch (_: Exception) {
            // The SENDING record survives; the next recovery pass turns it into UNKNOWN.
        }
    }

    private suspend fun readGate(): Gate {
        if (!hooks.isConnected()) return Gate.Offline
        if (!hooks.isOptedIn()) return Gate.NotOptedIn
        val provider = hooks.providerFingerprint()
        if (provider.isNullOrBlank()) return Gate.NoProvider
        return Gate.Ready(provider)
    }

    private enum class Outcome { APPLIED, FAILED, UNCERTAIN }

    private sealed interface Gate {
        data class Ready(val provider: String) : Gate
        data object Offline : Gate
        data object NotOptedIn : Gate
        data object NoProvider : Gate

        fun stop(): DrainStop = when (this) {
            is Ready -> DrainStop.NONE
            Offline -> DrainStop.OFFLINE
            NotOptedIn -> DrainStop.NOT_OPTED_IN
            NoProvider -> DrainStop.NO_PROVIDER
        }
    }

    companion object {
        /**
         * A validation or HTTP rejection is a definite failure: the server answered or the request
         * could never be valid, so a resend would only repeat it. Everything else, including
         * cancellation, timeouts and socket errors, is uncertain and must never be auto-resent.
         */
        fun isDefiniteFailure(error: Throwable): Boolean = when (error) {
            // CancellationException is an IllegalStateException, so it must be matched first.
            is CancellationException -> false
            is EditorHttpException, is IllegalArgumentException, is IllegalStateException -> true
            is IOException -> false
            else -> false
        }
    }
}
