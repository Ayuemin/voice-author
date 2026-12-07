package io.github.ayuemin.voiceauthor

import org.junit.Assert.*
import org.junit.Test

class EditorOutboxTest {

    private fun queued(text: String = "фраза", kind: OutboxKind = OutboxKind.DICTATION, document: String = "doc") =
        EditorOutbox().enqueue("op-1", document, "target-1", revision = 7, text = text, kind = kind)!!

    @Test fun enqueueKeepsStableIdentityAndCaptureRevision() {
        val outbox = queued()
        val op = outbox.operations.single()
        assertEquals("op-1", op.id)
        assertEquals("doc", op.documentId)
        assertEquals("target-1", op.targetId)
        assertEquals(7L, op.revision)
        assertEquals(OutboxState.QUEUED, op.state)
        assertEquals(OutboxKind.DICTATION, op.kind)
    }

    @Test fun enqueueRejectsBlankTextAndDuplicateId() {
        val outbox = queued()
        assertNull(outbox.enqueue("op-2", "doc", null, 0, "   ", OutboxKind.DICTATION))
        assertNull(outbox.enqueue("op-1", "other", null, 0, "текст", OutboxKind.DICTATION))
        assertEquals(1, outbox.operations.size)
    }

    @Test fun onlyHeadOfDocumentIsSentAndLaterWordsWait() {
        val outbox = queued()
            .enqueue("op-2", "doc", "target-1", 7, "вторая", OutboxKind.DICTATION)!!
        assertEquals("op-1", outbox.next("doc")!!.id)
        val sending = outbox.markSending("op-2")
        assertEquals(outbox, sending)
        val firstSending = outbox.markSending("op-1")
        assertEquals(OutboxState.SENDING, firstSending.operations.first { it.id == "op-1" }.state)
        assertNull(firstSending.next("doc"))
        assertNull(firstSending.markSending("op-2").next("doc"))
        val resolved = firstSending.resolve("op-1")
        assertEquals("op-2", resolved.next("doc")!!.id)
    }

    @Test fun documentsAreOrderedIndependently() {
        val outbox = queued()
            .enqueue("op-2", "other", null, 0, "другое", OutboxKind.DICTATION)!!
        val sending = outbox.markSending("op-1")
        assertEquals("op-2", sending.next("other")!!.id)
        assertNull(sending.next("doc"))
    }

    @Test fun sendingMustBeRecordedBeforeNetworkAndRecoveryTurnsItUnknown() {
        val outbox = queued().markSending("op-1")
        assertEquals(OutboxState.SENDING, outbox.operations.single().state)
        val recovered = outbox.recover()
        assertEquals(OutboxState.UNKNOWN, recovered.operations.single().state)
        assertNull(recovered.next("doc"))
    }

    @Test fun recoveryTurnsEverySendingOperationUnknown() {
        val outbox = queued()
            .enqueue("op-2", "doc", null, 0, "вторая", OutboxKind.DICTATION)!!
            .markSending("op-1")
        val recovered = outbox.recover()
        assertEquals(OutboxState.UNKNOWN, recovered.operations.first { it.id == "op-1" }.state)
        assertEquals(OutboxState.QUEUED, recovered.operations.first { it.id == "op-2" }.state)
        assertNull(recovered.next("doc"))
    }

    @Test fun unknownIsNeverRetriedAutomaticallyAndManualRetryGetsNewId() {
        val unknown = queued().markSending("op-1").recover()
        assertNull(unknown.next("doc"))
        assertNull(unknown.retry("op-1", "op-1"))
        assertNotNull(unknown.retry("op-1", "op-2"))
        val retried = unknown.retry("op-1", "retry-1")!!
        assertNull(retried.operations.firstOrNull { it.id == "op-1" })
        val op = retried.operations.single()
        assertEquals("retry-1", op.id)
        assertEquals(OutboxState.QUEUED, op.state)
        assertEquals(7L, op.revision)
        assertEquals("retry-1", retried.next("doc")!!.id)
    }

    @Test fun failedStaysBlockedAndIsNotAutoSent() {
        val failed = queued().markSending("op-1").markFailed("op-1")
        assertEquals(OutboxState.FAILED, failed.operations.single().state)
        assertNull(failed.next("doc"))
        assertEquals(OutboxState.FAILED, failed.recover().operations.single().state)
        val retried = failed.retry("op-1", "retry-1")!!
        assertEquals("retry-1", retried.next("doc")!!.id)
    }

    @Test fun resolveRemovesInsteadOfMarkingSucceeded() {
        val resolved = queued().markSending("op-1").resolve("op-1")
        assertTrue(resolved.operations.isEmpty())
        assertNull(resolved.next("doc"))
    }

    @Test fun oneManualCommandPerDocumentButDictationIsUnbounded() {
        var outbox = queued(kind = OutboxKind.COMMAND)
        assertNull(outbox.enqueue("op-2", "doc", null, 0, "ещё команда", OutboxKind.COMMAND))
        assertNull(outbox.retry("op-1", "retry-1"))
        outbox = outbox.resolve("op-1")
        assertNotNull(outbox.enqueue("op-2", "doc", null, 0, "ещё команда", OutboxKind.COMMAND))
        assertNotNull(outbox.enqueue("op-3", "other", null, 0, "другая команда", OutboxKind.COMMAND))

        var dictation = queued()
        repeat(100) { i ->
            dictation = dictation.enqueue("d-$i", "doc", null, 0, "фраза $i", OutboxKind.DICTATION)!!
        }
        assertEquals(101, dictation.operations.size)
        assertEquals("op-1", dictation.next("doc")!!.id)
        assertNull(dictation.markSending("op-1").next("doc"))
        assertEquals(OutboxState.QUEUED, dictation.operations.last { it.id == "d-99" }.state)
    }

    @Test fun discardDropsOperationWithoutApplying() {
        val outbox = queued().markSending("op-1").markFailed("op-1").discard("op-1")
        assertTrue(outbox.operations.isEmpty())
    }

    @Test fun noUnresolvedEarlierOperationIsSkipped() {
        val outbox = queued()
            .enqueue("op-2", "doc", null, 0, "вторая", OutboxKind.DICTATION)!!
            .enqueue("op-3", "doc", null, 0, "третья", OutboxKind.DICTATION)!!
        val failed = outbox.markSending("op-1").markFailed("op-1")
        assertNull(failed.next("doc"))
        assertEquals(listOf("op-1", "op-2", "op-3"), failed.pending("doc").map { it.id })
    }
}

class EditorBatcherTest {

    private fun sentence(n: Int) = "Это предложение номер $n для проверки пакетной отправки."

    @Test fun fiveCompletedSentencesFlush() {
        val four = (1..4).joinToString(" ") { sentence(it) }
        assertFalse(EditorBatcher.decide(four).flush)
        val five = (1..5).joinToString(" ") { sentence(it) }
        val decision = EditorBatcher.decide(five)
        assertTrue(decision.flush)
        assertEquals(BatchReason.SENTENCES, decision.reason)
    }

    @Test fun unfinishedTrailingSentenceIsNotCounted() {
        val four = (1..4).joinToString(" ") { sentence(it) } + " и незаконченная"
        assertFalse(EditorBatcher.decide(four).flush)
    }

    @Test fun equivalentLengthFlushesWithoutPunctuationUsingFallback() {
        val long = "а".repeat(EditorBatcher.TARGET_LENGTH)
        val decision = EditorBatcher.decide(long)
        assertTrue(decision.flush)
        assertEquals(BatchReason.LENGTH, decision.reason)
    }

    @Test fun pauseNeverFlushesButBoundaryAndStopDo() {
        val five = (1..5).joinToString(" ") { sentence(it) }
        assertFalse(EditorBatcher.decide(five, BatchTrigger.PAUSE).flush)
        assertFalse(EditorBatcher.decide("коротко", BatchTrigger.PAUSE).flush)
        val boundary = EditorBatcher.decide("коротко", BatchTrigger.BOUNDARY)
        assertTrue(boundary.flush)
        assertEquals(BatchReason.BOUNDARY, boundary.reason)
        val stop = EditorBatcher.decide("коротко", BatchTrigger.STOP)
        assertTrue(stop.flush)
        assertEquals(BatchReason.STOP, stop.reason)
        assertFalse(EditorBatcher.decide("   ", BatchTrigger.STOP).flush)
    }

    @Test fun chunksPreserveEveryUtf16UnitInOrder() {
        val text = (1..40).joinToString(" ") { sentence(it) }
        val chunks = EditorBatcher.chunks(text)
        assertTrue(chunks.size > 1)
        assertEquals(text, chunks.joinToString(""))
        chunks.forEach { assertTrue(it.isNotEmpty()) }
    }

    @Test fun chunksHandleNoPunctuationAndWhitespaceFallback() {
        val letters = "б".repeat(EditorBatcher.TARGET_LENGTH * 3 + 17)
        assertEquals(letters, EditorBatcher.chunks(letters).joinToString(""))
        val words = (1..600).joinToString(" ") { "слово$it" }
        assertEquals(words, EditorBatcher.chunks(words).joinToString(""))
    }

    @Test fun chunksNeverSplitSurrogatePair() {
        val emoji = "\uD83D\uDE00"
        val text = emoji.repeat(EditorBatcher.TARGET_LENGTH + 3) + "хвост"
        val chunks = EditorBatcher.chunks(text)
        assertEquals(text, chunks.joinToString(""))
        chunks.forEach { chunk ->
            assertFalse(chunk.first().isLowSurrogate())
            assertFalse(chunk.last().isHighSurrogate())
        }
    }

    @Test fun emptyInputHasNoChunks() {
        assertTrue(EditorBatcher.chunks("").isEmpty())
    }
}
