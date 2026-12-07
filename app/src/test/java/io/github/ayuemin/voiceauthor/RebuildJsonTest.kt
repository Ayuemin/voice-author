package io.github.ayuemin.voiceauthor

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class RebuildJsonTest {
    private val original = "  Первый абзац.  \r\n\nВторой абзац.\t\n"
    private val candidate = "Черновик  \n\nс хвостовыми пробелами   "

    private fun pending() = RebuildAttempt.create(
        id = "attempt-1",
        notebookId = "book-1",
        baselineRevision = 7,
        original = original
    )

    private fun applied() = pending().withCandidate(candidate).apply(original)
        .let { (it as RebuildApplyResult.Applied).attempt }

    private fun question(
        id: String = "q-1",
        status: RebuildQuestionStatus = RebuildQuestionStatus.Open,
        visible: Boolean = true,
        answer: String? = null
    ) = RebuildQuestion(
        id = id,
        attemptId = "attempt-1",
        text = "Оставить 4000 или 4 000? \n",
        entity = "4000",
        status = status,
        visible = visible,
        answer = answer
    )

    private fun roundtrip(attempt: RebuildAttempt): RebuildAttempt {
        val encoded = RebuildJson.encode(attempt)
        val decoded = RebuildJson.decode(encoded)
        assertEquals(attempt, decoded)
        assertEquals(encoded, RebuildJson.encode(decoded))
        return decoded
    }

    @Test fun roundtripsEveryTerminalStatusWithExactText() {
        roundtrip(pending())
        roundtrip(applied())
        roundtrip(pending().decline("Не нужен\nсовсем"))
        roundtrip(pending().markStale("Базовая ревизия устарела"))
        roundtrip(pending().markFailed("Сеть: timeout 30s"))
    }

    @Test fun keepsRawTextByteForByte() {
        val spaced = "\n\n  Строка с табуляцией\tи \r\n переводом  \n"
        val attempt = RebuildAttempt.create("attempt-w", "book-1", 3, spaced)
        val decoded = roundtrip(attempt)
        assertEquals(spaced, decoded.original)
        val withCandidate = attempt.withCandidate(spaced + "   ")
        assertEquals(spaced + "   ", roundtrip(withCandidate).candidate)
        // Emoji surrogates survive too.
        val emoji = "Текст 😀 и ещё 🚀\n"
        assertEquals(emoji, roundtrip(RebuildAttempt.create("e", "b", 0, emoji)).original)
    }

    @Test fun roundtripsQuestionsWithAllStatusesAndVisibility() {
        val attempt = pending().withQuestions(
            listOf(
                question("q-open"),
                question("q-answered", RebuildQuestionStatus.Answered, answer = "4 000\n"),
                question("q-deferred", RebuildQuestionStatus.Deferred, visible = false),
                question("q-dismissed", RebuildQuestionStatus.Dismissed, visible = false, answer = "нет")
            )
        )
        val decoded = roundtrip(attempt)
        assertEquals(4, decoded.questions.size)
        assertEquals(RebuildQuestionStatus.Answered, decoded.questions[1].status)
        assertEquals("4 000\n", decoded.questions[1].answer)
        assertFalse(decoded.questions[2].visible)
        assertEquals("4000", decoded.questions[0].entity)
    }

    @Test fun roundtripsFollowUpAndEmptyQuestion() {
        val previous = applied()
        val follow = RebuildAttempt.create(
            id = "attempt-2",
            notebookId = "book-1",
            baselineRevision = 7,
            original = original,
            previous = previous,
            clarification = "  сохранить цифру 4000  "
        ).withCandidate("Другой вариант").withQuestions(
            listOf(RebuildQuestion("q-1", "attempt-2", "Вопрос без сущности?"))
        )
        val decoded = roundtrip(follow)
        assertEquals("attempt-1", decoded.previousAttemptId)
        assertEquals("  сохранить цифру 4000  ", decoded.clarification)
        assertNull(decoded.questions.single().entity)
    }

    @Test fun storesVersionAndKindAndExactFieldSet() {
        val json = JSONObject(RebuildJson.encode(applied().withQuestions(listOf(question()))))
        assertEquals(RebuildJson.SCHEMA_VERSION.toLong(), json.getLong("schemaVersion"))
        assertEquals("rebuildAttempt", json.getString("kind"))
        assertEquals("applied", json.getString("status"))
        assertEquals(
            setOf(
                "schemaVersion", "kind", "id", "notebookId", "baselineRevision", "original",
                "candidate", "previousAttemptId", "clarification", "status", "appliedText",
                "terminalReason", "questions"
            ),
            json.keys().asSequence().toSet()
        )
    }

    @Test fun rejectsUnknownVersionAndKind() {
        assertCorrupt { JSONObject(RebuildJson.encode(pending())).put("schemaVersion", 2) }
        assertCorrupt { JSONObject(RebuildJson.encode(pending())).put("kind", "notebook") }
    }

    @Test fun rejectsMissingAndExtraFields() {
        assertCorrupt { JSONObject(RebuildJson.encode(pending())).apply { remove("original") } }
        assertCorrupt { JSONObject(RebuildJson.encode(pending())).put("extra", 1) }
        val withQuestion = JSONObject(RebuildJson.encode(pending().withQuestions(listOf(question()))))
        assertCorrupt { withQuestion.getJSONArray("questions").getJSONObject(0).put("extra", true) }
    }

    @Test fun rejectsWrongFieldTypesAndUnknownTokens() {
        assertCorrupt { JSONObject(RebuildJson.encode(pending())).put("baselineRevision", "7") }
        assertCorrupt { JSONObject(RebuildJson.encode(pending())).put("baselineRevision", 7.5) }
        assertCorrupt { JSONObject(RebuildJson.encode(pending())).put("original", 42) }
        assertCorrupt { JSONObject(RebuildJson.encode(pending())).put("status", "Done") }
        assertCorrupt { JSONObject(RebuildJson.encode(pending())).put("questions", "none") }
        val withQuestion = JSONObject(RebuildJson.encode(pending().withQuestions(listOf(question()))))
        assertCorrupt { withQuestion.getJSONArray("questions").getJSONObject(0).put("visible", "true") }
        assertCorrupt { JSONObject(RebuildJson.encode(pending())).put("status", 3) }
    }

    @Test fun rejectsBrokenDomainInvariants() {
        // Applied without text / text without Applied.
        assertCorrupt { JSONObject(RebuildJson.encode(applied())).put("appliedText", JSONObject.NULL) }
        assertCorrupt { JSONObject(RebuildJson.encode(pending())).put("appliedText", "x") }
        // Negative revision and self reference.
        assertCorrupt { JSONObject(RebuildJson.encode(pending())).put("baselineRevision", -1) }
        assertCorrupt { JSONObject(RebuildJson.encode(pending())).put("previousAttemptId", "attempt-1") }
        // A question belonging to a different attempt.
        val withQuestion = JSONObject(RebuildJson.encode(pending().withQuestions(listOf(question()))))
        assertCorrupt { withQuestion.getJSONArray("questions").getJSONObject(0).put("attemptId", "other") }
    }

    @Test fun rejectsOutOfBoundsStructuralFields() {
        val attempt = pending()
        assertCorrupt { JSONObject(RebuildJson.encode(attempt)).put("id", "x".repeat(RebuildJson.MAX_ID_LENGTH + 1)) }
        assertCorrupt { JSONObject(RebuildJson.encode(attempt)).put("id", "") }
        val many = JSONArray().apply {
            repeat(RebuildJson.MAX_QUESTIONS + 1) { put(questionJson("q-$it")) }
        }
        assertCorrupt { JSONObject(RebuildJson.encode(attempt)).put("questions", many) }
        val longText = JSONObject(RebuildJson.encode(attempt.withQuestions(listOf(question()))))
        assertCorrupt {
            longText.getJSONArray("questions").getJSONObject(0)
                .put("text", "в".repeat(RebuildJson.MAX_QUESTION_TEXT_LENGTH + 1))
        }
        val longEntity = JSONObject(RebuildJson.encode(attempt.withQuestions(listOf(question()))))
        assertCorrupt {
            longEntity.getJSONArray("questions").getJSONObject(0)
                .put("entity", "е".repeat(RebuildJson.MAX_ENTITY_LENGTH + 1))
        }
    }

    @Test fun rejectsMalformedJsonAndBadSurrogates() {
        assertThrows(RebuildJsonException::class.java) { RebuildJson.decode("{") }
        assertThrows(RebuildJsonException::class.java) { RebuildJson.decode("[1,2,3]") }
        assertThrows(RebuildJsonException::class.java) { RebuildJson.decode("") }
        assertThrows(RebuildJsonException::class.java) {
            RebuildJson.encode(RebuildAttempt.create("bad", "book", 0, String(charArrayOf('\uD83D'))))
        }
    }

    @Test fun failedDecodeLeavesExistingStateUntouched() {
        val attempt = applied()
        val stored = RebuildJson.encode(attempt)
        val corrupt = JSONObject(stored).put("questions", "broken").toString()
        assertThrows(RebuildJsonException::class.java) { RebuildJson.decode(corrupt) }
        // The durable string is unchanged and still decodes to the same attempt.
        assertEquals(attempt, RebuildJson.decode(stored))
        assertEquals(attempt, RebuildJson.decode(RebuildJson.encode(RebuildJson.decode(stored))))
    }

    private fun questionJson(id: String) = JSONObject().apply {
        put("id", id)
        put("attemptId", "attempt-1")
        put("text", "Вопрос?")
        put("entity", JSONObject.NULL)
        put("status", "open")
        put("visible", true)
        put("answer", JSONObject.NULL)
    }

    private fun assertCorrupt(build: () -> JSONObject) {
        val corrupt = build().toString()
        assertThrows(RebuildJsonException::class.java) { RebuildJson.decode(corrupt) }
    }
}
