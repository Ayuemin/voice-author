package io.github.ayuemin.voiceauthor

import java.io.IOException
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EditorQueueDriverTest {

    /**
     * In-memory stand-in for the integrator. A claim is "durable" only after [events] records
     * `persist-sending`, so tests can assert that no send happened before that point.
     */
    private class FakeHooks(
        var connected: Boolean = true,
        var optedIn: Boolean = true,
        var provider: String? = "provider-a",
        private val documents: List<String> = listOf("doc"),
    ) : EditorQueueDriver.Hooks {
        val events = mutableListOf<String>()
        val queues = documents.associateWith { mutableListOf<OutboxOperation>() }.toMutableMap()
        val bindings = mutableMapOf<String, String>()
        var sent = mutableListOf<OutboxOperation>()
        var gateReads = 0
        var providerReads: (() -> String?)? = null
        var onSend: (suspend (OutboxOperation) -> String)? = null
        var applyResult = true
        var sentDuringClaim = false
        private var nextSequence = 0L

        fun queue(id: String, documentId: String = "doc", text: String = "текст $id") {
            queues.getValue(documentId) += OutboxOperation(
                id = id,
                documentId = documentId,
                targetId = "target",
                revision = 1,
                text = text,
                kind = OutboxKind.DICTATION,
                state = OutboxState.QUEUED,
                sequence = nextSequence++,
            )
            bindings[id] = provider ?: ""
        }

        fun stateOf(id: String): OutboxState? = queues.values.flatten().firstOrNull { it.id == id }?.state

        override suspend fun isConnected(): Boolean {
            gateReads++
            return connected
        }

        override suspend fun isOptedIn(): Boolean = optedIn

        override suspend fun providerFingerprint(): String? = providerReads?.invoke() ?: provider

        override suspend fun documentIds(): List<String> = queues.keys.toList()

        override suspend fun claimNext(documentId: String, providerFingerprint: String): OutboxOperation? {
            val queue = queues.getValue(documentId)
            val head = queue.firstOrNull() ?: return null
            if (head.state != OutboxState.QUEUED) return null
            if (bindings[head.id] != providerFingerprint) return null
            val sending = head.copy(state = OutboxState.SENDING)
            queue[0] = sending
            events += "persist-sending:${head.id}"
            return sending
        }

        override suspend fun send(operation: OutboxOperation): String {
            // Sending is allowed only when the claim was already recorded as durable.
            if (stateOf(operation.id) != OutboxState.SENDING || events.lastOrNull() != "persist-sending:${operation.id}") {
                sentDuringClaim = true
            }
            events += "send:${operation.id}"
            sent += operation
            return onSend?.invoke(operation) ?: "${operation.text}!"
        }

        override suspend fun applyAndRemove(documentId: String, operationId: String, text: String): Boolean {
            events += "apply:$operationId"
            if (!applyResult) return false
            queues.getValue(documentId).removeAll { it.id == operationId }
            events += "persist-resolved:$operationId"
            return true
        }

        override suspend fun markUnknown(documentId: String, operationId: String) {
            events += "persist-unknown:$operationId"
            val queue = queues.getValue(documentId)
            val index = queue.indexOfFirst { it.id == operationId }
            if (index >= 0) queue[index] = queue[index].copy(state = OutboxState.UNKNOWN)
        }

        override suspend fun markFailed(documentId: String, operationId: String) {
            events += "persist-failed:$operationId"
            val queue = queues.getValue(documentId)
            val index = queue.indexOfFirst { it.id == operationId }
            if (index >= 0) queue[index] = queue[index].copy(state = OutboxState.FAILED)
        }
    }

    @Test fun sendsOnlyAfterDurableSendingClaim() {
        val hooks = FakeHooks()
        hooks.queue("op-1")
        val result = runBlocking { EditorQueueDriver(hooks).drain() }

        assertEquals(DrainResult(1, DrainStop.NONE), result)
        assertFalse(hooks.sentDuringClaim)
        assertEquals(listOf("persist-sending:op-1", "send:op-1", "apply:op-1", "persist-resolved:op-1"), hooks.events)
        assertTrue(hooks.queues.getValue("doc").isEmpty())
    }

    @Test fun keepsPerDocumentOrderWithoutOverlappingClaims() {
        val hooks = FakeHooks()
        hooks.queue("op-1")
        hooks.queue("op-2")
        hooks.queue("op-3")
        val result = runBlocking { EditorQueueDriver(hooks).drain() }

        assertEquals(DrainResult(3, DrainStop.NONE), result)
        assertEquals(listOf("op-1", "op-2", "op-3"), hooks.sent.map { it.id })
        assertEquals(
            listOf(
                "persist-sending:op-1", "send:op-1", "apply:op-1", "persist-resolved:op-1",
                "persist-sending:op-2", "send:op-2", "apply:op-2", "persist-resolved:op-2",
                "persist-sending:op-3", "send:op-3", "apply:op-3", "persist-resolved:op-3",
            ),
            hooks.events,
        )
    }

    @Test fun documentsDrainIndependently() {
        val hooks = FakeHooks(documents = listOf("doc", "other"))
        hooks.queue("op-a", documentId = "doc")
        hooks.queue("op-b", documentId = "other")
        val result = runBlocking { EditorQueueDriver(hooks).drain() }

        assertEquals(DrainResult(2, DrainStop.NONE), result)
        assertEquals(listOf("op-a", "op-b"), hooks.sent.map { it.id })
    }

    @Test fun cancelledSendPersistsUnknownAndRethrows() {
        val hooks = FakeHooks()
        hooks.queue("op-1")
        hooks.onSend = { throw CancellationException("остановлено") }
        var thrown: Throwable? = null
        try {
            runBlocking { EditorQueueDriver(hooks).drain() }
            fail("Ожидалась отмена")
        } catch (error: Throwable) {
            thrown = error
        }

        assertTrue(thrown is CancellationException)
        assertEquals(listOf("persist-sending:op-1", "send:op-1", "persist-unknown:op-1"), hooks.events)
        assertEquals(OutboxState.UNKNOWN, hooks.stateOf("op-1"))
        assertFalse(hooks.events.any { it.startsWith("apply:") })
    }

    @Test fun networkErrorPersistsUnknownAndIsNotRetriedAutomatically() {
        val hooks = FakeHooks()
        hooks.queue("op-1")
        hooks.queue("op-2")
        hooks.onSend = { if (it.id == "op-1") throw IOException("сеть") else "ok" }
        val driver = EditorQueueDriver(hooks)

        val first = runBlocking { driver.drain() }
        assertEquals(DrainResult(0, DrainStop.NONE), first)
        assertEquals(OutboxState.UNKNOWN, hooks.stateOf("op-1"))
        assertEquals(OutboxState.QUEUED, hooks.stateOf("op-2"))
        assertEquals(1, hooks.sent.size)

        val second = runBlocking { driver.drain() }
        assertEquals(DrainResult(0, DrainStop.NONE), second)
        assertEquals(1, hooks.sent.size)
        assertEquals("persist-unknown:op-1", hooks.events.last())
    }

    @Test fun definiteHttpFailurePersistsFailed() {
        val hooks = FakeHooks()
        hooks.queue("op-1")
        hooks.onSend = { throw EditorHttpException(422) }
        val result = runBlocking { EditorQueueDriver(hooks).drain() }

        assertEquals(DrainResult(0, DrainStop.NONE), result)
        assertEquals(OutboxState.FAILED, hooks.stateOf("op-1"))
        assertEquals(listOf("persist-sending:op-1", "send:op-1", "persist-failed:op-1"), hooks.events)
    }

    @Test fun failedApplyLeavesOperationUnknownInsteadOfDuplicatingText() {
        val hooks = FakeHooks()
        hooks.queue("op-1")
        hooks.applyResult = false
        val result = runBlocking { EditorQueueDriver(hooks).drain() }

        assertEquals(DrainResult(0, DrainStop.NONE), result)
        assertEquals(OutboxState.UNKNOWN, hooks.stateOf("op-1"))
        assertEquals("persist-unknown:op-1", hooks.events.last())
    }

    @Test fun offlineAndOptOutAreCheckedBeforeAnyClaim() {
        val offline = FakeHooks(connected = false)
        offline.queue("op-1")
        assertEquals(DrainResult(0, DrainStop.OFFLINE), runBlocking { EditorQueueDriver(offline).drain() })
        assertEquals(emptyList<String>(), offline.events)

        val optedOut = FakeHooks(optedIn = false)
        optedOut.queue("op-1")
        assertEquals(DrainResult(0, DrainStop.NOT_OPTED_IN), runBlocking { EditorQueueDriver(optedOut).drain() })
        assertEquals(emptyList<String>(), optedOut.events)
        assertEquals(0, optedOut.sent.size)
    }

    @Test fun missingProviderBindingClaimsNothingAndRebindsNothing() {
        val hooks = FakeHooks(provider = null)
        hooks.queue("op-1")
        val result = runBlocking { EditorQueueDriver(hooks).drain() }

        assertEquals(DrainResult(0, DrainStop.NO_PROVIDER), result)
        assertEquals(emptyList<String>(), hooks.events)
        assertEquals(OutboxState.QUEUED, hooks.stateOf("op-1"))
    }

    @Test fun providerChangeMidPassStopsInsteadOfReassigning() {
        val hooks = FakeHooks()
        hooks.queue("op-1")
        hooks.queue("op-2")
        var reads = 0
        // First pass gate + the gate before the first claim see provider-a; then the binding changes.
        hooks.providerReads = { if (reads++ < 2) "provider-a" else "provider-b" }
        val result = runBlocking { EditorQueueDriver(hooks).drain() }

        assertEquals(DrainResult(1, DrainStop.PROVIDER_CHANGED), result)
        assertEquals(listOf("op-1"), hooks.sent.map { it.id })
        assertEquals(OutboxState.QUEUED, hooks.stateOf("op-2"))
        assertEquals("provider-a", hooks.bindings["op-2"])
    }

    @Test fun secondConcurrentDrainDoesNothing() {
        val hooks = FakeHooks()
        hooks.queue("op-1")
        val release = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        hooks.onSend = {
            entered.complete(Unit)
            release.await()
            "готово"
        }
        val driver = EditorQueueDriver(hooks)
        val outer = runBlocking {
            val first = launch(Dispatchers.IO) {
                assertEquals(DrainResult(1, DrainStop.NONE), driver.drain())
            }
            entered.await()
            val overlapping = driver.drain()
            release.complete(Unit)
            first.join()
            overlapping
        }

        assertEquals(DrainResult(0, DrainStop.ALREADY_DRAINING), outer)
        assertEquals(1, hooks.sent.size)
    }

    @Test fun definiteFailureClassificationLeavesNetworkAndCancelUncertain() {
        assertTrue(EditorQueueDriver.isDefiniteFailure(EditorHttpException(500)))
        assertTrue(EditorQueueDriver.isDefiniteFailure(IllegalArgumentException("схема")))
        assertFalse(EditorQueueDriver.isDefiniteFailure(IOException("таймаут")))
        assertFalse(EditorQueueDriver.isDefiniteFailure(CancellationException("отмена")))
    }
}
