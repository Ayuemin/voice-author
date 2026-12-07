package io.github.ayuemin.voiceauthor

import org.junit.Assert.*
import org.junit.Test

class RebuildAttemptTest {
    private val original = "Первый абзац.\n\nВторой абзац."
    private val variant = "Первый абзац.\n\nВторой абзац без повторов."

    private fun attempt() = RebuildAttempt.create(
        id = "attempt-1",
        notebookId = "book-1",
        baselineRevision = 7,
        original = original
    ).withCandidate(variant)

    @Test fun keepsExactSnapshotsWithoutAlteration() {
        val a = attempt()
        assertEquals(original, a.original)
        assertEquals(variant, a.candidate)
        assertEquals(7L, a.baselineRevision)
        assertEquals(RebuildStatus.Pending, a.status)
        assertEquals("attempt-1", a.id)
        assertEquals("book-1", a.notebookId)
    }

    @Test fun appendsAuthorSuffixToEditorVariant() {
        val a = attempt()
        val suffix = "\n\nТретий абзац, дописанный автором."
        val result = a.apply(original + suffix)
        assertTrue(result is RebuildApplyResult.Applied)
        val applied = result as RebuildApplyResult.Applied
        assertEquals(variant + suffix, applied.text)
        assertEquals(RebuildStatus.Applied, applied.attempt.status)
        assertEquals(variant + suffix, applied.attempt.appliedText)
    }

    @Test fun appliesUnchangedBaseline() {
        val result = attempt().apply(original)
        assertTrue(result is RebuildApplyResult.Applied)
        val applied = result as RebuildApplyResult.Applied
        assertEquals(variant, applied.text)
    }

    @Test fun refusesAnyNonSuffixDivergence() {
        val a = attempt()
        val edited = "Первый абзац.\n\nВторой переписанный абзац."
        val result = a.apply(edited)
        assertTrue(result is RebuildApplyResult.Conflict)
        assertEquals(RebuildStatus.Pending, a.status)
        assertNull(a.appliedText)
        // A divergence before or inside the baseline is never treated as an appended tail.
        assertTrue(attempt().apply("Предисловие. " + original) is RebuildApplyResult.Conflict)
        assertTrue(attempt().apply("Первый абзац.") is RebuildApplyResult.Conflict)
    }

    @Test fun repeatedApplyIsIdempotent() {
        val first = attempt().apply(original) as RebuildApplyResult.Applied
        assertEquals(variant, first.text)
        val applied = first.attempt
        val again = applied.apply(original + "хвост") as RebuildApplyResult.Applied
        assertEquals(variant, again.text)
        assertEquals(applied, again.attempt)
    }

    @Test fun declineApplyAndTerminalStatesAreIdempotent() {
        val declined = attempt().decline("Не нужен")
        assertEquals(RebuildStatus.Declined, declined.status)
        assertEquals("Не нужен", declined.terminalReason)
        assertTrue(declined.apply(original) is RebuildApplyResult.Resolved)
        assertEquals(declined, declined.decline())
        assertEquals(declined, declined.markFailed("поздно"))

        val stale = attempt().markStale("Базовая ревизия устарела")
        assertEquals(RebuildStatus.Stale, stale.status)
        assertTrue(stale.apply(original) is RebuildApplyResult.Resolved)

        val failed = attempt().markFailed("Сеть")
        assertEquals(RebuildStatus.Failed, failed.status)
        assertEquals(failed, failed.markStale("поздно"))
    }

    @Test fun followUpKeepsBaselineAndLinksPreviousVariant() {
        val previous = attempt().decline()
        val follow = RebuildAttempt.create(
            id = "attempt-2",
            notebookId = "book-1",
            baselineRevision = 7,
            original = previous.original,
            previous = previous,
            clarification = "  сохранить цифру 4000  "
        )
        assertEquals(RebuildStatus.Pending, follow.status)
        assertEquals("attempt-1", follow.previousAttemptId)
        assertEquals(original, follow.original)
        assertEquals("  сохранить цифру 4000  ", follow.clarification)
        assertEquals(previous.baselineRevision, follow.baselineRevision)
        assertNull(follow.appliedText)

        val second = follow.withCandidate("Другой вариант.").apply(original) as RebuildApplyResult.Applied
        assertEquals("Другой вариант.", second.text)
        // The previous attempt is untouched by the follow-up.
        assertEquals(previous, previous.apply(original).let { (it as RebuildApplyResult.Resolved).attempt })
    }

    @Test fun preservesWhitespaceAndDistinguishesEqualSnapshots() {
        val spaced = "  Первая строка  \n\n  вторая \n"
        val a = RebuildAttempt.create("attempt-w", "book-1", 3, spaced)
        assertEquals(spaced, a.original)
        val candidate = spaced
        val b = a.withCandidate(candidate)
        assertEquals(candidate, b.candidate)
        val applied = b.apply(spaced) as RebuildApplyResult.Applied
        assertEquals(spaced, applied.text)
    }

    @Test fun followUpRequiresPreviousVariantAndClarification() {
        val pending = RebuildAttempt.create("p", "book-1", 1, original)
        assertThrows(IllegalArgumentException::class.java) {
            RebuildAttempt.create("n", "book-1", 1, original, previous = pending, clarification = "уточнение")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RebuildAttempt.create("n", "book-1", 1, original, previous = pending.decline())
        }
        assertThrows(IllegalArgumentException::class.java) {
            RebuildAttempt.create("n", "other", 1, original, previous = attempt(), clarification = "уточнение")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RebuildAttempt.create("n", "book-1", 1, "Другой исходник", previous = attempt(), clarification = "уточнение")
        }
    }

    @Test fun questionsCarryEntityVisibilityAndStatus() {
        val a = attempt()
        val q = RebuildQuestion("q-1", a.id, "Оставить 4000 или 4 000?", entity = "4000")
        assertEquals(RebuildQuestionStatus.Open, q.status)
        assertTrue(q.visible)
        val hidden = q.withStatus(RebuildQuestionStatus.Deferred, nextVisible = false)
        assertFalse(hidden.visible)
        assertEquals(RebuildQuestionStatus.Deferred, hidden.status)
        assertEquals("4000", hidden.entity)
        assertEquals("Оставить 4000 или 4 000?", hidden.text)

        val withQuestion = a.withQuestions(listOf(q))
        assertEquals(listOf(q), withQuestion.questions)
        assertEquals(original, withQuestion.original)
        assertEquals(variant, withQuestion.candidate)
    }
}
