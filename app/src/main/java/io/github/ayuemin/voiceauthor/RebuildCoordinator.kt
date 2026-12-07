package io.github.ayuemin.voiceauthor

import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Detached, main-thread view of the one notebook a rebuild operation works against. It is copied
 * out of the live [Notebook] through [RebuildHooks.snapshot] and never references the store, so a
 * network call cannot read or mutate live state from another thread.
 */
data class RebuildSnapshot(
    val notebookId: String,
    val revision: Long,
    val text: String,
    val attempts: List<RebuildAttempt> = emptyList(),
) {
    init {
        require(notebookId.isNotBlank()) { "Пустой ID документа" }
        require(revision >= 0) { "Отрицательная ревизия" }
    }

    /** Stored attempt by its stable id, or null. */
    fun attempt(attemptId: String): RebuildAttempt? = attempts.firstOrNull { it.id == attemptId }
}

/**
 * Result of one coordinator command. Every outcome is detached from the live notebook: the caller
 * may render it, but only [RebuildOutcome.Applied] means the article text changed, and it changed
 * through the explicit [RebuildHooks.apply] transaction. A conflict keeps both variants.
 */
sealed interface RebuildOutcome {
    /** The exact editor variant and its questions were durably stored; nothing was applied. */
    data class Preview(val attempt: RebuildAttempt, val snapshot: RebuildSnapshot) : RebuildOutcome

    /** The author explicitly applied the variant; [text] is the exact merged article text. */
    data class Applied(val attempt: RebuildAttempt, val text: String) : RebuildOutcome

    /** The live article diverged inside the baseline. Nothing was written; both texts are kept. */
    data class Conflict(val attempt: RebuildAttempt, val currentText: String, val candidate: String) : RebuildOutcome

    /** The attempt is terminal (applied, declined, stale or failed) and this call changed nothing. */
    data class Closed(val attempt: RebuildAttempt) : RebuildOutcome

    /** A model answer was stored on one question. */
    data class Answered(
        val attempt: RebuildAttempt,
        val question: RebuildQuestion,
        val answer: String,
        val quotes: List<String>,
    ) : RebuildOutcome

    /** Nothing was sent; the reason is shown as-is and no state changed. */
    data class Rejected(val reason: String) : RebuildOutcome

    /** The request was attempted. [definite] failures are persisted; uncertain ones leave it pending. */
    data class Failed(val attempt: RebuildAttempt?, val message: String, val definite: Boolean) : RebuildOutcome
}

/**
 * Network side of the coordinator. Implementations must perform exactly one request per call and
 * are invoked only inside [Dispatchers.IO]; they never touch the notebook.
 */
interface RebuildTransport {
    suspend fun rebuild(request: RebuildRequest): RebuildResult
    suspend fun ask(request: EditorQuestionRequest): QuestionAnswer
}

/** Adapter from the existing typed transport. The client keeps its own validation and UUID echo. */
class SemanticEditorTransport(
    private val client: SemanticEditorClient,
    private val settings: EditorSettings,
    private val context: EditorContext = EditorContext(),
) : RebuildTransport {
    override suspend fun rebuild(request: RebuildRequest): RebuildResult =
        client.rebuild(settings, context, request)

    override suspend fun ask(request: EditorQuestionRequest): QuestionAnswer =
        client.ask(settings, context, request)
}

/**
 * Integrator side of the coordinator. [snapshot] and [save]/[apply] are called in the caller's
 * context (main), never from the IO coroutine, so the integrator can use its single notebook
 * writer and Compose state directly.
 *
 * [save] must durably write the whole notebook snapshot with [attempt] replaced or appended, in
 * document order, and return true only after that write completed. [apply] must, in one durable
 * transaction of the same notebook, replace the stored attempt and replace the article text. It
 * should use [Document.applyRebuildText], which keeps every segment object outside the changed
 * middle, so untouched speech keeps its id, revision, origin and audio metadata.
 */
interface RebuildHooks {
    suspend fun snapshot(): RebuildSnapshot
    suspend fun save(attempt: RebuildAttempt): Boolean
    suspend fun apply(attempt: RebuildAttempt, text: String): Boolean
}

/**
 * Orchestrates explicit full rebuilds against an existing notebook.
 *
 * Contract:
 * - The article snapshot is taken on main before any request; only the transport call is moved to
 *   [io]. The pending attempt is persisted *before* the request, so a process death or a thrown
 *   network error never loses the stable attempt id.
 * - [prepare] stores the exact variant and its questions even when the variant equals the original
 *   text. It never applies anything; only an explicit [apply] can change the article.
 * - [apply] delegates to [RebuildAttempt.apply]: the author suffix is kept verbatim, any other
 *   divergence is returned as [RebuildOutcome.Conflict] without a write, and both the live text and
 *   the candidate stay available.
 * - [decline] and [apply] are idempotent because the model is; a terminal attempt is never rewritten.
 * - [retry] builds a follow-up from the stored previous variant: same original article, previous
 *   candidate and the new clarification are sent. The follow-up is a NEW attempt with the previous
 *   baseline, so the previous attempt stays readable as history.
 * - [ask] asks about the text under review (candidate, else original), anchors the question to its
 *   entity when that quote exists in the article, and stores the answer on the exact question.
 */
class RebuildCoordinator(
    private val hooks: RebuildHooks,
    private val transport: RebuildTransport,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {

    /**
     * Starts a rebuild, or a follow-up when [previousAttemptId] is given together with a
     * clarification. Returns [RebuildOutcome.Preview] with the stored variant; the article is
     * untouched.
     */
    suspend fun prepare(
        clarification: String? = null,
        previousAttemptId: String? = null,
    ): RebuildOutcome {
        val snapshot = hooks.snapshot()
        if (snapshot.text.isBlank()) return RebuildOutcome.Rejected("Пустая статья")
        val previous = previousAttemptId?.let { id ->
            snapshot.attempt(id) ?: return RebuildOutcome.Rejected("Предыдущая попытка не найдена")
        }
        // A follow-up is anchored to the previous baseline, so a later author suffix stays
        // outside it and is preserved verbatim on apply.
        val attempt = try {
            RebuildAttempt.create(
                id = newId(),
                notebookId = snapshot.notebookId,
                baselineRevision = previous?.baselineRevision ?: snapshot.revision,
                original = previous?.original ?: snapshot.text,
                previous = previous,
                clarification = clarification,
            )
        } catch (error: IllegalArgumentException) {
            return RebuildOutcome.Rejected(error.message ?: "Неверный запрос пересборки")
        }
        val request = try {
            RebuildRequest(
                articleText = attempt.original,
                baseRevision = attempt.baselineRevision,
                previousVariant = previous?.candidate,
                clarification = attempt.clarification,
            )
        } catch (error: IllegalArgumentException) {
            // Reachable when the previous variant is byte-identical to the article: the transport
            // contract forbids "clarify the same text". The follow-up is closed, never sent.
            val failed = attempt.markFailed("Предыдущий вариант совпадает со статьёй")
            hooks.save(failed)
            return RebuildOutcome.Failed(failed, "Нечего уточнять: вариант совпадает со статьёй", definite = true)
        }
        if (!hooks.save(attempt)) return RebuildOutcome.Rejected("Не удалось сохранить попытку")

        val result = try {
            withContext(io) { transport.rebuild(request) }
        } catch (cancelled: CancellationException) {
            // The pending attempt is already durable and stays available for retry or decline.
            throw cancelled
        } catch (error: Exception) {
            val definite = EditorQueueDriver.isDefiniteFailure(error)
            val next = if (definite) attempt.markFailed(error.message ?: "Ошибка редактора") else attempt
            if (definite) hooks.save(next)
            return RebuildOutcome.Failed(next, error.message ?: "Ошибка редактора", definite)
        }
        if (result.baseRevision != attempt.baselineRevision) {
            val stale = attempt.markStale("Ревизия статьи изменилась за время запроса")
            hooks.save(stale)
            return RebuildOutcome.Closed(stale)
        }
        if (result.candidate.isBlank()) {
            val failed = attempt.markFailed("Пустой вариант пересборки")
            hooks.save(failed)
            return RebuildOutcome.Failed(failed, "Редактор вернул пустой вариант", definite = true)
        }
        val updated = try {
            attempt
                .withCandidate(result.candidate)
                .withQuestions(questions(attempt.id, result.questions))
        } catch (error: IllegalArgumentException) {
            val failed = attempt.markFailed(error.message ?: "Неверный вариант пересборки")
            hooks.save(failed)
            return RebuildOutcome.Failed(failed, error.message ?: "Неверный вариант пересборки", definite = true)
        }
        if (!hooks.save(updated)) {
            return RebuildOutcome.Failed(attempt, "Не удалось сохранить вариант", definite = false)
        }
        val saved = snapshot.copy(attempts = snapshot.attempts.replaceOrAppend(updated))
        return RebuildOutcome.Preview(updated, saved)
    }

    /** Applies one pending variant to the current article through the explicit transaction. */
    suspend fun apply(attemptId: String): RebuildOutcome {
        val snapshot = hooks.snapshot()
        val attempt = snapshot.attempt(attemptId) ?: return RebuildOutcome.Rejected("Попытка не найдена")
        if (attempt.status != RebuildStatus.Pending) {
            // Already applied, declined, stale or failed: the explicit action is a no-op write-less.
            return RebuildOutcome.Closed(attempt)
        }
        if (attempt.candidate == null) return RebuildOutcome.Rejected("Вариант ещё не получен")
        return when (val result = attempt.apply(snapshot.text)) {
            is RebuildApplyResult.Applied ->
                if (hooks.apply(result.attempt, result.text)) {
                    RebuildOutcome.Applied(result.attempt, result.text)
                } else {
                    RebuildOutcome.Failed(attempt, "Не удалось сохранить применённый текст", definite = false)
                }
            is RebuildApplyResult.Conflict ->
                RebuildOutcome.Conflict(result.attempt, snapshot.text, attempt.candidate.orEmpty())
            is RebuildApplyResult.Resolved -> RebuildOutcome.Closed(result.attempt)
        }
    }

    /** Declines a pending attempt. Repeat calls on a terminal attempt change nothing. */
    suspend fun decline(attemptId: String, reason: String? = null): RebuildOutcome {
        val snapshot = hooks.snapshot()
        val attempt = snapshot.attempt(attemptId) ?: return RebuildOutcome.Rejected("Попытка не найдена")
        val next = attempt.decline(reason)
        if (next == attempt) return RebuildOutcome.Closed(attempt)
        if (!hooks.save(next)) return RebuildOutcome.Failed(attempt, "Не удалось сохранить отказ", definite = false)
        return RebuildOutcome.Closed(next)
    }

    /**
     * Rebuilds again from the stored variant with a new clarification. The original article,
     * previous candidate and exact clarification are sent; the new attempt points at [attemptId].
     */
    suspend fun retry(attemptId: String, clarification: String): RebuildOutcome =
        prepare(clarification = clarification, previousAttemptId = attemptId)

    /**
     * Asks the model one stored question about the text under review and stores the answer on that
     * exact question. No article text is changed.
     */
    suspend fun ask(attemptId: String, questionId: String): RebuildOutcome {
        val snapshot = hooks.snapshot()
        val attempt = snapshot.attempt(attemptId) ?: return RebuildOutcome.Rejected("Попытка не найдена")
        val question = attempt.questions.firstOrNull { it.id == questionId }
            ?: return RebuildOutcome.Rejected("Вопрос не найден")
        if (question.status == RebuildQuestionStatus.Answered && question.answer != null) {
            return RebuildOutcome.Answered(attempt, question, question.answer, emptyList())
        }
        val article = attempt.candidate ?: attempt.original
        val request = try {
            EditorQuestionRequest(
                articleText = article,
                baseRevision = attempt.baselineRevision,
                question = question.text,
                anchor = anchor(article, question),
            )
        } catch (error: IllegalArgumentException) {
            return RebuildOutcome.Rejected(error.message ?: "Неверный вопрос")
        }
        val answer = try {
            withContext(io) { transport.ask(request) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return RebuildOutcome.Failed(
                attempt,
                error.message ?: "Ошибка редактора",
                definite = EditorQueueDriver.isDefiniteFailure(error),
            )
        }
        if (answer.baseRevision != attempt.baselineRevision) {
            return RebuildOutcome.Failed(attempt, "Ревизия статьи изменилась за время запроса", definite = false)
        }
        val answered = question.withStatus(RebuildQuestionStatus.Answered, nextAnswer = answer.answer)
        val next = attempt.withQuestions(attempt.questions.map { if (it.id == question.id) answered else it })
        if (!hooks.save(next)) return RebuildOutcome.Failed(attempt, "Не удалось сохранить ответ", definite = false)
        return RebuildOutcome.Answered(next, answered, answer.answer, answer.quotes)
    }

    private fun List<RebuildAttempt>.replaceOrAppend(attempt: RebuildAttempt): List<RebuildAttempt> =
        if (any { it.id == attempt.id }) map { if (it.id == attempt.id) attempt else it } else this + attempt

    /** Deterministic, stable question ids derived from the attempt id. */
    private fun questions(attemptId: String, drafts: List<EditorQuestionDraft>): List<RebuildQuestion> =
        drafts.mapIndexed { index, draft ->
            RebuildQuestion(
                id = "${attemptId.take(100)}-q${index + 1}",
                attemptId = attemptId,
                text = draft.text,
                entity = draft.entity,
            )
        }

    /** Anchors a question to its exact entity, but only when that quote exists in the article. */
    private fun anchor(article: String, question: RebuildQuestion): EditorAnchor? {
        val entity = question.entity ?: return null
        return if (article.contains(entity)) EditorAnchor(entity, entity) else null
    }
}

/**
 * Replaces the article text after an explicit apply while keeping segment metadata for untouched
 * text: [Document.edit] keeps the common prefix and suffix segment objects unchanged and only
 * creates a manual segment for the changed middle. Untouched speech therefore keeps its id,
 * revision, origin, raw text and audio reference.
 */
fun Document.applyRebuildText(text: String) {
    edit(text)
}
