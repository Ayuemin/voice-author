package io.github.ayuemin.voiceauthor

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
