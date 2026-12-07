package io.github.ayuemin.voiceauthor

/** Terminal state of one explicit full-rebuild request. */
enum class RebuildStatus { Pending, Applied, Declined, Stale, Failed }

/** Outcome of [RebuildAttempt.apply]. [Applied] carries the exact merged text. */
sealed interface RebuildApplyResult {
    data class Applied(val text: String, val attempt: RebuildAttempt) : RebuildApplyResult
    /** The live article changed inside the baseline; nothing was applied or mutated. */
    data class Conflict(val attempt: RebuildAttempt) : RebuildApplyResult
    /** The attempt was already terminal, so applying again changed nothing. */
    data class Resolved(val attempt: RebuildAttempt) : RebuildApplyResult
}

enum class RebuildQuestionStatus { Open, Answered, Deferred, Dismissed }

/**
 * One follow-up question with the exact entity it is about. [visible] separates "hidden from the
 * preview" from resolution status; neither ever rewrites [text], [entity] or [answer].
 */
data class RebuildQuestion(
    val id: String,
    val attemptId: String,
    val text: String,
    val entity: String? = null,
    val status: RebuildQuestionStatus = RebuildQuestionStatus.Open,
    val visible: Boolean = true,
    val answer: String? = null
) {
    init {
        require(id.isNotBlank()) { "Пустой ID вопроса" }
        require(attemptId.isNotBlank()) { "Пустой ID попытки вопроса" }
        require(text.isNotBlank()) { "Пустой вопрос" }
        require(entity == null || entity.isNotBlank()) { "Пустая сущность вопроса" }
    }

    fun withStatus(
        next: RebuildQuestionStatus,
        nextAnswer: String? = answer,
        nextVisible: Boolean = visible
    ): RebuildQuestion = copy(status = next, answer = nextAnswer, visible = nextVisible)
}

/**
 * Dependency-free model of one explicit full rebuild, including its preview and terminal result.
 * [original] is the exact text the editor received, [candidate] the exact text it returned; neither
 * is trimmed, normalised or otherwise rewritten. The attempt only mutates through [apply],
 * [decline], [markStale] and [markFailed], and every transition is idempotent once terminal.
 */
data class RebuildAttempt(
    val id: String,
    val notebookId: String,
    val baselineRevision: Long,
    val original: String,
    val candidate: String? = null,
    val previousAttemptId: String? = null,
    val clarification: String? = null,
    val status: RebuildStatus = RebuildStatus.Pending,
    val appliedText: String? = null,
    val terminalReason: String? = null,
    val questions: List<RebuildQuestion> = emptyList()
) {
    init {
        require(id.isNotBlank()) { "Пустой ID попытки" }
        require(notebookId.isNotBlank()) { "Пустой ID документа" }
        require(baselineRevision >= 0) { "Отрицательная ревизия" }
        require(previousAttemptId == null || previousAttemptId != id) { "Попытка не может ссылаться на себя" }
        require(status == RebuildStatus.Applied || appliedText == null) { "Текст применён без статуса Applied" }
        require(status != RebuildStatus.Applied || appliedText != null) { "Статус Applied без текста" }
    }

    /** Returns a copy with the exact editor variant; only a pending attempt accepts one. */
    fun withCandidate(value: String): RebuildAttempt {
        check(status == RebuildStatus.Pending) { "Попытка уже завершена" }
        return copy(candidate = value)
    }

    /** Attaches already built questions whose attempt id matches this attempt. */
    fun withQuestions(value: List<RebuildQuestion>): RebuildAttempt {
        require(value.all { it.attemptId == id }) { "Вопрос относится к другой попытке" }
        return copy(questions = value.toList())
    }

    /**
     * Applies the preview to [currentText]. The only automatic merge is when the author appended
     * a suffix to the unchanged baseline: the suffix is kept verbatim after the editor variant.
     * Any other divergence is refused as [RebuildApplyResult.Conflict] and leaves this attempt
     * pending so the author can choose their own text without an automatic overwrite.
     */
    fun apply(currentText: String): RebuildApplyResult = when (status) {
        RebuildStatus.Applied -> RebuildApplyResult.Applied(checkNotNull(appliedText), this)
        RebuildStatus.Declined, RebuildStatus.Stale, RebuildStatus.Failed ->
            RebuildApplyResult.Resolved(this)
        RebuildStatus.Pending -> applyPending(currentText)
    }

    fun decline(reason: String? = null): RebuildAttempt =
        terminate(RebuildStatus.Declined, reason)

    fun markStale(reason: String): RebuildAttempt =
        terminate(RebuildStatus.Stale, reason)

    fun markFailed(reason: String): RebuildAttempt =
        terminate(RebuildStatus.Failed, reason)

    private fun applyPending(currentText: String): RebuildApplyResult {
        val variant = requireNotNull(candidate) { "Вариант ещё не получен" }
        val merged = when {
            currentText == original -> variant
            currentText == variant -> variant
            currentText.startsWith(original) -> variant + currentText.substring(original.length)
            else -> return RebuildApplyResult.Conflict(this)
        }
        val applied = copy(status = RebuildStatus.Applied, appliedText = merged, terminalReason = null)
        return RebuildApplyResult.Applied(merged, applied)
    }

    private fun terminate(next: RebuildStatus, reason: String?): RebuildAttempt =
        if (status != RebuildStatus.Pending) this
        else copy(status = next, terminalReason = reason)

    companion object {
        /**
         * Starts a request. A follow-up is built directly from the previous attempt: it keeps the
         * same baseline text and notebook, carries the previous variant by id, and requires the
         * author's new clarification. The clarification is stored exactly as supplied.
         */
        fun create(
            id: String,
            notebookId: String,
            baselineRevision: Long,
            original: String,
            previous: RebuildAttempt? = null,
            clarification: String? = null
        ): RebuildAttempt {
            require(clarification == null || previous != null) { "Уточнение без предыдущей попытки" }
            if (previous != null) {
                require(previous.notebookId == notebookId) { "Предыдущая попытка из другого документа" }
                require(previous.original == original) { "Предыдущая попытка из другого исходника" }
                require(previous.candidate != null) { "У предыдущей попытки нет варианта" }
                require(clarification != null && clarification.isNotBlank()) { "Нет уточнения" }
            }
            return RebuildAttempt(
                id = id,
                notebookId = notebookId,
                baselineRevision = baselineRevision,
                original = original,
                previousAttemptId = previous?.id,
                clarification = clarification
            )
        }
    }
}
