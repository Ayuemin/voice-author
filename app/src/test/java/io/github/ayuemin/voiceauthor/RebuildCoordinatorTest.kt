package io.github.ayuemin.voiceauthor

import java.io.IOException
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * Focused contract tests for [RebuildCoordinator]: a fake transport only (no network, no paid
 * calls), main-thread snapshot/apply and IO-only transport, a stable attempt for an exact
 * no-change variant, explicit apply with suffix preservation, a conflict that keeps both variants,
 * idempotent decline, and retry/question requests carrying the original variant and clarification.
 */
class RebuildCoordinatorTest {
    private val original = "Первый абзац.\n\nВторой абзац."
    private val candidate = "Первый абзац.\n\nВторой абзац без повторов."

    private class FakeTransport(
        var rebuildResult: ((RebuildRequest) -> RebuildResult)? = null,
        var answerResult: ((EditorQuestionRequest) -> QuestionAnswer)? = null,
    ) : RebuildTransport {
        val rebuilds = mutableListOf<RebuildRequest>()
        val asks = mutableListOf<EditorQuestionRequest>()
        val threads = mutableListOf<String>()

        override suspend fun rebuild(request: RebuildRequest): RebuildResult {
            threads += Thread.currentThread().name
            rebuilds += request
            return requireNotNull(rebuildResult) { "Unexpected rebuild" }.invoke(request)
        }

        override suspend fun ask(request: EditorQuestionRequest): QuestionAnswer {
            threads += Thread.currentThread().name
            asks += request
            return requireNotNull(answerResult) { "Unexpected ask" }.invoke(request)
        }
    }

    /** Mirrors the integrator contract: save replaces/appends, apply also replaces the article. */
    private class FakeHooks(var state: RebuildSnapshot) : RebuildHooks {
        val saved = mutableListOf<RebuildAttempt>()
        val applied = mutableListOf<Pair<RebuildAttempt, String>>()
        val threads = mutableListOf<String>()
        var saveFails = false

        override suspend fun snapshot(): RebuildSnapshot {
            threads += Thread.currentThread().name
            return state
        }

        override suspend fun save(attempt: RebuildAttempt): Boolean {
            if (saveFails) return false
            val attempts = state.attempts.toMutableList()
            val index = attempts.indexOfFirst { it.id == attempt.id }
            if (index >= 0) attempts[index] = attempt else attempts += attempt
            state = state.copy(attempts = attempts)
            saved += attempt
            return true
        }

        override suspend fun apply(attempt: RebuildAttempt, text: String): Boolean {
            if (saveFails) return false
            applied += attempt to text
            save(attempt)
            state = state.copy(text = text)
            return true
        }
    }

    private fun snapshotOf(text: String = original, attempts: List<RebuildAttempt> = emptyList()) =
        RebuildSnapshot("book-1", 7, text, attempts)

    private fun result(text: String, questions: List<EditorQuestionDraft> = emptyList()) =
        RebuildResult("req-1", 7, text, questions, ProviderUsage())

    private fun expectPreview(outcome: RebuildOutcome): RebuildAttempt {
        assertTrue("Ожидался Preview, получено $outcome", outcome is RebuildOutcome.Preview)
        return (outcome as RebuildOutcome.Preview).attempt
    }

    @Test fun prepareStoresExactNoChangeVariantWithoutApplying() = runBlocking {
        val transport = FakeTransport(rebuildResult = { result(original) })
        val hooks = FakeHooks(snapshotOf())
        val coordinator = RebuildCoordinator(hooks, transport, io = Dispatchers.Unconfined)

        val prepared = expectPreview(coordinator.prepare())

        assertEquals(original, prepared.candidate)
        assertEquals(RebuildStatus.Pending, prepared.status)
        assertEquals(original, prepared.original)
        assertEquals(7L, prepared.baselineRevision)
        // Saved twice: the pending attempt before the request, then the exact variant.
        assertEquals(listOf(null, original), hooks.saved.map { it.candidate })
        assertTrue(hooks.applied.isEmpty())
        assertEquals(original, hooks.state.text)
        assertEquals(original, transport.rebuilds.single().articleText)
        assertNull(transport.rebuilds.single().previousVariant)
        assertNull(transport.rebuilds.single().clarification)
    }

    @Test fun transportRunsOnIoWhileSnapshotStaysOnCaller() = runBlocking {
        val pool = Executors.newSingleThreadExecutor { runnable -> Thread(runnable, "rebuild-io") }
        try {
            val transport = FakeTransport(rebuildResult = { result(candidate) })
            val hooks = FakeHooks(snapshotOf())
            val coordinator = RebuildCoordinator(hooks, transport, io = pool.asCoroutineDispatcher())
            expectPreview(coordinator.prepare())
            assertEquals(listOf(Thread.currentThread().name), hooks.threads)
            // Coroutine debug mode may decorate a worker thread name with " @coroutine#N".
            assertEquals(listOf("rebuild-io"), transport.threads.map { it.substringBefore(" @") })
            assertNotEquals(Thread.currentThread().name, transport.threads.single())
        } finally { pool.shutdownNow() }
    }

    @Test fun applyKeepsAuthorSuffixExplicitly() = runBlocking {
        val transport = FakeTransport(rebuildResult = { result(candidate) })
        val hooks = FakeHooks(snapshotOf())
        val coordinator = RebuildCoordinator(hooks, transport, io = Dispatchers.Unconfined)
        val prepared = expectPreview(coordinator.prepare())
        val suffix = "\n\nТретий абзац автора."
        hooks.state = hooks.state.copy(text = original + suffix)

        val outcome = coordinator.apply(prepared.id)

        assertTrue(outcome is RebuildOutcome.Applied)
        val applied = outcome as RebuildOutcome.Applied
        assertEquals(candidate + suffix, applied.text)
        assertEquals(RebuildStatus.Applied, applied.attempt.status)
        assertEquals(candidate + suffix, hooks.state.text)
        assertEquals(candidate + suffix, hooks.applied.single().second)
    }

    @Test fun conflictKeepsBothVariantsAndWritesNothing() = runBlocking {
        val transport = FakeTransport(rebuildResult = { result(candidate) })
        val hooks = FakeHooks(snapshotOf())
        val coordinator = RebuildCoordinator(hooks, transport, io = Dispatchers.Unconfined)
        val prepared = expectPreview(coordinator.prepare())
        val edited = "Автор переписал первый абзац."
        hooks.state = hooks.state.copy(text = edited)
        val savedBefore = hooks.saved.size

        val outcome = coordinator.apply(prepared.id)

        assertTrue(outcome is RebuildOutcome.Conflict)
        val conflict = outcome as RebuildOutcome.Conflict
        assertEquals(edited, conflict.currentText)
        assertEquals(candidate, conflict.candidate)
        assertEquals(RebuildStatus.Pending, conflict.attempt.status)
        assertTrue(hooks.applied.isEmpty())
        assertEquals(edited, hooks.state.text)
        assertEquals(savedBefore, hooks.saved.size)
    }

    @Test fun applyAndDeclineAreIdempotentForTerminalAttempt() = runBlocking {
        val transport = FakeTransport(rebuildResult = { result(candidate) })
        val hooks = FakeHooks(snapshotOf())
        val coordinator = RebuildCoordinator(hooks, transport, io = Dispatchers.Unconfined)
        val prepared = expectPreview(coordinator.prepare())
        val first = coordinator.apply(prepared.id) as RebuildOutcome.Applied
        val second = coordinator.apply(prepared.id)
        assertTrue(second is RebuildOutcome.Closed)
        assertEquals(first.text, (second as RebuildOutcome.Closed).attempt.appliedText)
        assertEquals(1, hooks.applied.size)

        val other = expectPreview(coordinator.prepare())
        val declined = coordinator.decline(other.id, "не нужно")
        assertTrue(declined is RebuildOutcome.Closed)
        assertEquals(RebuildStatus.Declined, (declined as RebuildOutcome.Closed).attempt.status)
        assertEquals(declined, coordinator.decline(other.id, "не нужно"))
        assertTrue(coordinator.apply(other.id) is RebuildOutcome.Closed)
        // The applied variant of the first attempt is still the live text.
        assertEquals(candidate, hooks.state.text)
    }

    @Test fun retrySendsOriginalPreviousCandidateAndClarification() = runBlocking {
        val transport = FakeTransport(rebuildResult = { result("Третий вариант.") })
        val hooks = FakeHooks(snapshotOf())
        val coordinator = RebuildCoordinator(hooks, transport, io = Dispatchers.Unconfined)
        val first = expectPreview(coordinator.prepare())

        val second = expectPreview(coordinator.retry(first.id, "  сохранить цифру 40  "))

        assertEquals(2, transport.rebuilds.size)
        val request = transport.rebuilds.last()
        assertEquals(original, request.articleText)
        assertEquals(first.candidate, request.previousVariant)
        assertEquals("  сохранить цифру 40  ", request.clarification)
        assertEquals(7L, request.baseRevision)
        assertEquals(first.id, second.previousAttemptId)
        assertEquals("  сохранить цифру 40  ", second.clarification)
        assertEquals(original, second.original)
        assertEquals("Третий вариант.", second.candidate)
        assertEquals(listOf(first.id, second.id), hooks.state.attempts.map { it.id })
    }

    @Test fun questionIsAnchoredToEntityAndAnswerStoredOnExactQuestion() = runBlocking {
        val draft = EditorQuestionDraft("Оставить 4000 или 4 000?", "4000")
        val transport = FakeTransport(
            rebuildResult = { result("Вариант с 4000 штук.", listOf(draft)) },
            answerResult = { QuestionAnswer("req-2", 7, "Оставить 4000.", listOf("4000 штук"), ProviderUsage()) },
        )
        val hooks = FakeHooks(snapshotOf())
        val coordinator = RebuildCoordinator(hooks, transport, io = Dispatchers.Unconfined)
        val prepared = expectPreview(coordinator.prepare())
        val question = prepared.questions.single()
        assertEquals(prepared.id, question.attemptId)
        assertEquals("4000", question.entity)
        assertEquals(RebuildQuestionStatus.Open, question.status)

        val outcome = coordinator.ask(prepared.id, question.id)

        assertTrue(outcome is RebuildOutcome.Answered)
        val answered = outcome as RebuildOutcome.Answered
        val request = transport.asks.single()
        assertEquals("Вариант с 4000 штук.", request.articleText)
        assertEquals(7L, request.baseRevision)
        assertEquals(question.text, request.question)
        assertEquals(EditorAnchor("4000", "4000"), request.anchor)
        assertEquals(RebuildQuestionStatus.Answered, answered.question.status)
        assertEquals("Оставить 4000.", answered.question.answer)
        assertEquals(question.text, answered.question.text)
        assertEquals("Оставить 4000.", hooks.state.attempts.single().questions.single().answer)
        // Questions never edit the article.
        assertEquals(original, hooks.state.text)
        assertTrue(hooks.applied.isEmpty())
        // Answering again asks nothing and keeps the stored answer.
        assertTrue(coordinator.ask(prepared.id, question.id) is RebuildOutcome.Answered)
        assertEquals(1, transport.asks.size)
    }

    @Test fun rejectedRequestsNeverReachTheTransport() = runBlocking {
        val transport = FakeTransport()
        val hooks = FakeHooks(snapshotOf())
        val coordinator = RebuildCoordinator(hooks, transport, io = Dispatchers.Unconfined)

        assertTrue(coordinator.prepare(previousAttemptId = "missing") is RebuildOutcome.Rejected)
        assertTrue(coordinator.prepare(clarification = "без предыдущей") is RebuildOutcome.Rejected)
        assertTrue(coordinator.apply("missing") is RebuildOutcome.Rejected)
        assertTrue(coordinator.decline("missing") is RebuildOutcome.Rejected)
        assertTrue(coordinator.ask("missing", "q") is RebuildOutcome.Rejected)
        assertTrue(transport.rebuilds.isEmpty())
        assertTrue(transport.asks.isEmpty())
        assertTrue(hooks.saved.isEmpty())
    }

    @Test fun definiteFailureClosesAttemptAndUncertainLeavesItPending() = runBlocking {
        val hooks = FakeHooks(snapshotOf())
        val failing = FakeTransport(rebuildResult = { throw EditorHttpException(500) })
        val failed = RebuildCoordinator(hooks, failing, io = Dispatchers.Unconfined).prepare()
        assertTrue(failed is RebuildOutcome.Failed)
        assertTrue((failed as RebuildOutcome.Failed).definite)
        assertEquals(RebuildStatus.Failed, hooks.state.attempts.single().status)

        val pendingHooks = FakeHooks(snapshotOf())
        val uncertain = FakeTransport(rebuildResult = { throw IOException("timeout") })
        val outcome = RebuildCoordinator(pendingHooks, uncertain, io = Dispatchers.Unconfined).prepare()
        assertTrue(outcome is RebuildOutcome.Failed)
        assertFalse((outcome as RebuildOutcome.Failed).definite)
        assertEquals(RebuildStatus.Pending, pendingHooks.state.attempts.single().status)
        assertNull(pendingHooks.state.attempts.single().candidate)
    }

    @Test fun applyRebuildTextKeepsUntouchedSegmentMetadata() {
        val document = Document()
        document.appendSpeech("e-1", "Первый абзац.")
        document.appendSpeech("e-2", "Второй абзац.")
        val untouched = document.segments.first()

        document.applyRebuildText("Первый абзац. Второй переписанный абзац.")

        assertEquals(untouched, document.segments.first())
        assertEquals("Первый абзац. Второй переписанный абзац.", document.text)
        // The changed tail becomes a manual segment; the untouched speech keeps its identity.
        assertTrue(document.segments.any { it.origin == "manual" })
    }
}
