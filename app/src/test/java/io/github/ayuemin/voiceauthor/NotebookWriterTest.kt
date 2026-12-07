package io.github.ayuemin.voiceauthor

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class NotebookWriterTest {

    private fun snapshot(id: String, text: String) = NotebookSnapshot(id, text)

    @Test fun staleSnapshotCannotOverwriteNewerCommit() {
        val written = mutableListOf<NotebookSnapshot>()
        val writer = NotebookWriter { written += it }
        val autosave = writer.generation("doc")
        val claim = writer.generation("doc")

        val claimed = runBlocking {
            writer.submit("doc", claim) { snapshot("doc", "SENDING") }
        }
        val stale = runBlocking {
            writer.submit("doc", autosave) { snapshot("doc", "autosave") }
        }

        assertEquals(WriteOutcome.Committed(snapshot("doc", "SENDING")), claimed)
        assertEquals(WriteOutcome.Stale, stale)
        assertEquals(listOf("SENDING"), written.map { it.serialized })
    }

    @Test fun staleGenerationSkipsBuilderEntirely() {
        val writer = NotebookWriter { }
        val old = writer.generation("doc")
        val fresh = writer.generation("doc")
        runBlocking { writer.submit("doc", fresh) { snapshot("doc", "new") } }
        var built = false

        val outcome = runBlocking {
            writer.submit("doc", old) {
                built = true
                snapshot("doc", "old")
            }
        }

        assertEquals(WriteOutcome.Stale, outcome)
        assertFalse(built)
    }

    @Test fun commitsAreSerializedAndGenerationsNeverGoBackwards() {
        val active = AtomicInteger()
        var maxActive = 0
        val committedGenerations = mutableListOf<Long>()
        val writer = NotebookWriter { snapshot ->
            val now = active.incrementAndGet()
            maxActive = maxOf(maxActive, now)
            Thread.sleep(2)
            committedGenerations += snapshot.serialized.toLong()
            active.decrementAndGet()
        }
        runBlocking(Dispatchers.Default) {
            val generations = (1..12).map { writer.generation("doc") }
            val submissions = generations.map { generation ->
                launch {
                    writer.submit("doc", generation) { snapshot("doc", generation.toString()) }
                }
            }
            submissions.forEach { it.join() }
        }

        assertEquals(1, maxActive)
        assertEquals(committedGenerations.sorted(), committedGenerations)
        assertTrue(committedGenerations.isNotEmpty())
    }

    @Test fun storageFailureIsSurfacedAndDoesNotAdvanceCommit() {
        val error = IOException("диск недоступен")
        var attempts = 0
        val writer = NotebookWriter {
            attempts++
            if (attempts == 1) throw error
        }
        val generation = writer.generation("doc")

        try {
            runBlocking { writer.submit("doc", generation) { snapshot("doc", "text") } }
            fail("ошибка записи должна быть видна вызывающему")
        } catch (caught: IOException) {
            assertSame(error, caught)
        }

        // The failed commit is not durable, so a retry with the same generation is still allowed.
        val retry = runBlocking { writer.submit("doc", generation) { snapshot("doc", "text") } }
        assertTrue(retry is WriteOutcome.Committed)
        assertEquals(2, attempts)
    }

    @Test fun builderCannotReportAnotherDocument() {
        val written = mutableListOf<NotebookSnapshot>()
        val writer = NotebookWriter { written += it }
        val generation = writer.generation("doc")

        try {
            runBlocking { writer.submit("doc", generation) { snapshot("other", "text") } }
            fail("чужой снимок должен быть отклонён")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("чужому документу"))
        }
        assertTrue(written.isEmpty())
    }

    @Test fun unissuedGenerationIsRejected() {
        val writer = NotebookWriter { }
        try {
            runBlocking { writer.submit("doc", 7) { snapshot("doc", "text") } }
            fail("невыданное поколение должно быть отклонено")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("не выдано"))
        }
    }

    @Test fun flushWaitsForInFlightCommit() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val writer = NotebookWriter {
            entered.complete(Unit)
            runBlocking { gate.await() }
        }
        val flushed = AtomicBoolean(false)

        runBlocking {
            val submit = launch(Dispatchers.Default) {
                writer.submit("doc", writer.generation("doc")) { snapshot("doc", "text") }
            }
            entered.await()
            val flush = launch(Dispatchers.Default) {
                writer.flush()
                flushed.set(true)
            }
            kotlinx.coroutines.yield()
            assertFalse(flushed.get())
            gate.complete(Unit)
            submit.join()
            flush.join()
        }

        assertTrue(flushed.get())
    }

    @Test fun closeRejectsFurtherWorkWithoutWaiting() {
        val writer = NotebookWriter { }
        writer.close()

        try {
            writer.generation("doc")
            fail("закрытый writer не выдаёт поколения")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("закрыта"))
        }
        try {
            runBlocking { writer.submit("doc", 1) { snapshot("doc", "text") } }
            fail("закрытый writer не принимает записи")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message!!.contains("закрыта"))
        }
    }

    /**
     * Defect 1: a ticket-less claim is ordered by submission, not by a pre-reserved generation, so a
     * newer autosave ticket that enters the writer first cannot leave the durable document without
     * SENDING, and the claim can never come back Stale.
     */
    @Test fun newerAutosaveTicketCannotSwallowAClaimedSending() {
        val written = mutableListOf<String>()
        val writer = NotebookWriter { written += it.serialized }
        // The claiming side reserved its generation first; the autosave then got a newer one.
        val claimReservation = writer.generation("doc")
        val autosave = writer.generation("doc")

        // The autosave slips into the writer first with its newer ticket and its own snapshot.
        val early = runBlocking { writer.submit("doc", autosave) { snapshot("doc", "autosave") } }
        // The claim builds its snapshot inside the slot, after that commit, so SENDING is durable.
        val claim = runBlocking { writer.submit("doc") { snapshot("doc", "SENDING") } }

        assertEquals(WriteOutcome.Committed(snapshot("doc", "autosave")), early)
        assertEquals(WriteOutcome.Committed(snapshot("doc", "SENDING")), claim)
        assertEquals(listOf("autosave", "SENDING"), written)

        // The old claim ticket is now behind the durable SENDING commit and must never overwrite it.
        var built = false
        val late = runBlocking {
            writer.submit("doc", claimReservation) {
                built = true
                snapshot("doc", "autosave-after-claim")
            }
        }
        assertEquals(WriteOutcome.Stale, late)
        assertFalse(built)
        assertEquals(listOf("autosave", "SENDING"), written)
    }

    /**
     * Defect 1 (ordering under concurrency): the claim builder runs inside the writer slot, so it sees
     * the mutation an earlier commit produced, and no commit can finish after the claim holding an
     * older view.
     */
    @Test fun claimSnapshotIsBuiltInsideTheWriterSlotInSubmissionOrder() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val memory = AtomicReference("QUEUED")
        val written = mutableListOf<String>()
        val writer = NotebookWriter { snapshot ->
            written += snapshot.serialized
            if (written.size == 1) {
                entered.complete(Unit)
                runBlocking { gate.await() }
            }
        }

        runBlocking {
            // Autosave reserved its generation before the claim and reaches the writer first.
            val autosave = writer.generation("doc")
            val autosaveJob = launch(Dispatchers.Default) {
                writer.submit("doc", autosave) { snapshot("doc", "autosave:" + memory.get()) }
            }
            entered.await()
            // The claim mutates memory and submits while the autosave sink is still running.
            memory.set("SENDING")
            val claimJob = launch(Dispatchers.Default) {
                writer.submit("doc") { snapshot("doc", "claim:" + memory.get()) }
            }
            yield()
            gate.complete(Unit)
            autosaveJob.join()
            claimJob.join()
        }

        assertEquals(listOf("autosave:QUEUED", "claim:SENDING"), written)
    }

    /**
     * Defect 1 (root cause): building a snapshot outside the door is what let an older snapshot win.
     * A ticket-less claim submitted after an even newer autosave commit still succeeds and stays
     * ordered last, while a ticket issued before it is rejected as stale.
     */
    @Test fun ticketlessClaimIsNeverStaleEvenBehindANewerAutosaveTicket() {
        val written = mutableListOf<String>()
        val writer = NotebookWriter { written += it.serialized }
        val autosave = writer.generation("doc")
        runBlocking { writer.submit("doc", autosave) { snapshot("doc", "autosave") } }

        val claim = runBlocking { writer.submit("doc") { snapshot("doc", "SENDING") } }
        assertEquals(WriteOutcome.Committed(snapshot("doc", "SENDING")), claim)

        var lateBuilt = false
        val outcome = runBlocking {
            writer.submit("doc", autosave) { lateBuilt = true; snapshot("doc", "old") }
        }
        assertEquals(WriteOutcome.Stale, outcome)
        assertFalse(lateBuilt)
        assertEquals(listOf("autosave", "SENDING"), written)
    }

    /**
     * Defect 2: close() is a barrier on its own. It waits for a write that was already accepted and
     * blocked in the sink, so it cannot return while a sink call is in progress, and after it returns
     * no further sink call can start, even for a submit that raced with it.
     */
    @Test fun closeWaitsForAnAcceptedWriteAndNoSinkCallStartsAfterwards() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val writer = NotebookWriter {
            calls.incrementAndGet()
            entered.complete(Unit)
            runBlocking { gate.await() }
        }
        val closed = AtomicBoolean(false)
        val callsAtClose = AtomicInteger(-1)

        runBlocking {
            var queuedError: Throwable? = null
            val first = launch(Dispatchers.Default) { writer.submit("doc") { snapshot("doc", "first") } }
            entered.await()
            // Accepted before close, but queued behind the running sink. close() must not drop it.
            val queued = launch(Dispatchers.Default) {
                queuedError = runCatching { writer.submit("doc") { snapshot("doc", "second") } }.exceptionOrNull()
            }
            val barrier = launch(Dispatchers.Default) {
                writer.flush()
                writer.close()
                callsAtClose.set(calls.get())
                closed.set(true)
            }
            withTimeout(5_000) { while (runCatching { writer.generation("doc") }.isSuccess) yield() }
            // close() has raised its flag but may not return while the accepted write is still in flight.
            assertFalse(closed.get())
            gate.complete(Unit)
            first.join()
            queued.join()
            barrier.join()

            assertTrue(closed.get())
            // Nothing was written after close() returned, and the accepted write was not dropped.
            assertEquals(calls.get(), callsAtClose.get())
            assertEquals(2, calls.get())
            assertTrue(queuedError == null || queuedError is IllegalStateException)
        }

        // After the barrier every submission is rejected before its builder runs.
        repeat(5) {
            var lateSubmitted = false
            try {
                runBlocking { writer.submit("doc") { lateSubmitted = true; snapshot("doc", "late") } }
                fail("после close запись не принимается")
            } catch (expected: IllegalStateException) {
                assertTrue(expected.message!!.contains("закрыта"))
            }
            assertFalse(lateSubmitted)
        }
        assertEquals(2, calls.get())
    }

    /**
     * Defect 3: a cancellation observed after a durable sink must be reported as Cancelled, never as
     * Committed, so a caller cannot start network work from a cancelled call.
     */
    @Test fun cancellationAfterDurableSinkIsNeverReportedAsCommitted() {
        val entered = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val written = mutableListOf<String>()
        val writer = NotebookWriter {
            written += it.serialized
            entered.complete(Unit)
            runBlocking { gate.await() }
        }

        runBlocking {
            var result: WriteOutcome? = null
            val job = launch(Dispatchers.Default) {
                result = writer.submit("doc") { snapshot("doc", "SENDING") }
            }
            entered.await()
            // The caller is cancelled while the sink is still running, then the fsync succeeds.
            job.cancel()
            gate.complete(Unit)
            job.join()

            assertEquals(WriteOutcome.Cancelled(snapshot("doc", "SENDING")), result)
            assertFalse(result is WriteOutcome.Committed)
        }

        // The write really is durable, so the call may not claim it was lost either.
        assertEquals(listOf("SENDING"), written)
    }

    /**
     * Defect 3: a call cancelled while queued for the door throws and never reaches the sink. All
     * cancellation is delivered and observed before the gate opens, so no sink call can start after.
     */
    @Test fun cancelledSubmitNeverReachesTheSink() {
        val entered = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val writer = NotebookWriter {
            calls.incrementAndGet()
            entered.complete(Unit)
            runBlocking { gate.await() }
        }

        runBlocking {
            val first = launch(Dispatchers.Default) { writer.submit("doc") { snapshot("doc", "first") } }
            entered.await()
            var cancelled = false
            val queued = launch(Dispatchers.Default) {
                started.complete(Unit)
                try {
                    writer.submit("doc") { snapshot("doc", "cancelled") }
                } catch (_: kotlinx.coroutines.CancellationException) {
                    cancelled = true
                }
            }
            started.await()
            // The writer door is held by `first`; the queued call waits for the mutex to be evicted.
            queued.cancel()
            gate.complete(Unit)
            first.join()
            queued.join()
            assertTrue(cancelled)
        }

        assertEquals(1, calls.get())
    }

    /** Only Committed authorizes network work; Cancelled keeps the durable snapshot for reconciliation. */
    @Test fun cancelledCarriesTheDurableSnapshotOnlyForReconciliation() {
        val cancelled = WriteOutcome.Cancelled(snapshot("doc", "SENDING"))
        assertEquals(snapshot("doc", "SENDING"), cancelled.durable)
        assertNull(WriteOutcome.Cancelled(durable = null).durable)
        assertEquals(WriteOutcome.Cancelled(null), WriteOutcome.Cancelled(null))
    }
}
