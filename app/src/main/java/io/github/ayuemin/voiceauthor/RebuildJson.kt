package io.github.ayuemin.voiceauthor

import org.json.JSONArray
import org.json.JSONObject

/** Raised when a rebuild attempt cannot be encoded or a stored form is corrupt. */
class RebuildJsonException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/**
 * Exact, versioned JSON codec for [RebuildAttempt] and its [RebuildQuestion]s.
 *
 * The codec is deliberately all-or-nothing: [decode] validates the whole document (schema version,
 * exact field set, bounded structural fields, domain invariants) before it returns a value, so a
 * corrupt document can never yield a partially populated attempt. [encode] validates the live model
 * first and only then builds the complete string. This class performs no file I/O; a caller such as
 * NotebookStore writes the returned string atomically and refuses to write when decoding fails, so
 * a failure never partially rewrites existing state.
 *
 * Text fields are stored byte-for-byte as supplied: no trimming, normalisation or newline rewriting.
 * The schema version gates the wire contract; changing a field name or an enum token requires a new
 * version.
 */
object RebuildJson {
    const val SCHEMA_VERSION = 1

    const val MAX_ID_LENGTH = 128
    const val MAX_TEXT_LENGTH = 4_000_000
    const val MAX_CLARIFICATION_LENGTH = 4_000
    const val MAX_REASON_LENGTH = 1_000
    const val MAX_QUESTIONS = 100
    const val MAX_QUESTION_TEXT_LENGTH = 1_000
    const val MAX_ENTITY_LENGTH = 200
    const val MAX_ANSWER_LENGTH = 4_000

    private const val KIND = "rebuildAttempt"

    private val ATTEMPT_FIELDS = setOf(
        "schemaVersion", "kind", "id", "notebookId", "baselineRevision", "original",
        "candidate", "previousAttemptId", "clarification", "status", "appliedText",
        "terminalReason", "questions"
    )
    private val QUESTION_FIELDS = setOf("id", "attemptId", "text", "entity", "status", "visible", "answer")

    /** Validates [attempt] and returns its complete, versioned JSON representation. */
    fun encode(attempt: RebuildAttempt): String {
        validate(attempt)
        val json = JSONObject()
        json.put("schemaVersion", SCHEMA_VERSION)
        json.put("kind", KIND)
        json.put("id", attempt.id)
        json.put("notebookId", attempt.notebookId)
        json.put("baselineRevision", attempt.baselineRevision)
        json.put("original", attempt.original)
        json.put("candidate", attempt.candidate ?: JSONObject.NULL)
        json.put("previousAttemptId", attempt.previousAttemptId ?: JSONObject.NULL)
        json.put("clarification", attempt.clarification ?: JSONObject.NULL)
        json.put("status", statusToWire(attempt.status))
        json.put("appliedText", attempt.appliedText ?: JSONObject.NULL)
        json.put("terminalReason", attempt.terminalReason ?: JSONObject.NULL)
        json.put("questions", JSONArray().apply {
            attempt.questions.forEach { question ->
                put(JSONObject().apply {
                    put("id", question.id)
                    put("attemptId", question.attemptId)
                    put("text", question.text)
                    put("entity", question.entity ?: JSONObject.NULL)
                    put("status", questionStatusToWire(question.status))
                    put("visible", question.visible)
                    put("answer", question.answer ?: JSONObject.NULL)
                })
            }
        })
        return json.toString()
    }

    /**
     * Decodes one complete attempt. Throws [RebuildJsonException] for malformed JSON, an unknown
     * schema version or kind, unknown/missing fields, out-of-bound values or broken invariants; it
     * never returns a partially built attempt.
     */
    fun decode(value: String): RebuildAttempt {
        val json = try {
            JSONObject(value)
        } catch (error: Exception) {
            throw RebuildJsonException("Повреждённая запись попытки пересборки", error)
        }
        try {
            requireExactFields(json, ATTEMPT_FIELDS, "попытка")
            val version = json.longStrict("schemaVersion", "попытка")
            requireJson(version == SCHEMA_VERSION.toLong()) { "Неподдерживаемая версия попытки: $version" }
            val kind = json.stringStrict("kind", "попытка")
            requireJson(kind == KIND) { "Неверный тип записи попытки" }

            val id = json.stringStrict("id", "попытка")
            val notebookId = json.stringStrict("notebookId", "попытка")
            val baselineRevision = json.longStrict("baselineRevision", "попытка")
            val original = json.stringStrict("original", "попытка")
            val candidate = json.nullableStringStrict("candidate", "попытка")
            val previousAttemptId = json.nullableStringStrict("previousAttemptId", "попытка")
            val clarification = json.nullableStringStrict("clarification", "попытка")
            val status = statusFromWire(json.stringStrict("status", "попытка"))
            val appliedText = json.nullableStringStrict("appliedText", "попытка")
            val terminalReason = json.nullableStringStrict("terminalReason", "попытка")
            val questionArray = json.get("questions")
            requireJson(questionArray is JSONArray) { "Список вопросов повреждён" }
            val questions = (questionArray as JSONArray).let { array ->
                requireJson(array.length() <= MAX_QUESTIONS) { "Слишком много вопросов" }
                (0 until array.length()).map { index ->
                    val item = array.opt(index)
                    requireJson(item is JSONObject) { "Вопрос повреждён" }
                    decodeQuestion(item as JSONObject)
                }
            }

            val attempt = RebuildAttempt(
                id = id,
                notebookId = notebookId,
                baselineRevision = baselineRevision,
                original = original,
                candidate = candidate,
                previousAttemptId = previousAttemptId,
                clarification = clarification,
                status = status,
                appliedText = appliedText,
                terminalReason = terminalReason,
                questions = questions
            )
            validate(attempt)
            return attempt
        } catch (error: RebuildJsonException) {
            throw error
        } catch (error: Exception) {
            throw RebuildJsonException("Повреждённая запись попытки пересборки", error)
        }
    }

    private fun decodeQuestion(json: JSONObject): RebuildQuestion {
        requireExactFields(json, QUESTION_FIELDS, "вопрос")
        return RebuildQuestion(
            id = json.stringStrict("id", "вопрос"),
            attemptId = json.stringStrict("attemptId", "вопрос"),
            text = json.stringStrict("text", "вопрос"),
            entity = json.nullableStringStrict("entity", "вопрос"),
            status = questionStatusFromWire(json.stringStrict("status", "вопрос")),
            visible = json.booleanStrict("visible", "вопрос"),
            answer = json.nullableStringStrict("answer", "вопрос")
        )
    }

    private fun validate(attempt: RebuildAttempt) {
        requireId(attempt.id, "id попытки")
        requireId(attempt.notebookId, "id документа")
        requireJson(attempt.baselineRevision >= 0) { "Отрицательная базовая ревизия" }
        requireText(attempt.original, "исходный текст", MAX_TEXT_LENGTH)
        attempt.candidate?.let { requireText(it, "вариант редактора", MAX_TEXT_LENGTH) }
        attempt.appliedText?.let { requireText(it, "применённый текст", MAX_TEXT_LENGTH) }
        attempt.terminalReason?.let { requireText(it, "причина завершения", MAX_REASON_LENGTH) }
        attempt.clarification?.let {
            requireText(it, "уточнение", MAX_CLARIFICATION_LENGTH)
        }
        attempt.previousAttemptId?.let {
            requireId(it, "id предыдущей попытки")
            requireJson(it != attempt.id) { "Попытка не может ссылаться на себя" }
        }
        when (attempt.status) {
            RebuildStatus.Applied -> requireJson(attempt.appliedText != null) {
                "Статус Applied без текста"
            }
            else -> requireJson(attempt.appliedText == null) {
                "Текст применён без статуса Applied"
            }
        }

        requireJson(attempt.questions.size <= MAX_QUESTIONS) { "Слишком много вопросов" }
        attempt.questions.forEach { question ->
            requireId(question.id, "id вопроса")
            requireId(question.attemptId, "id попытки вопроса")
            requireJson(question.attemptId == attempt.id) { "Вопрос относится к другой попытке" }
            requireText(question.text, "текст вопроса", MAX_QUESTION_TEXT_LENGTH)
            requireJson(question.text.isNotBlank()) { "Пустой вопрос" }
            question.entity?.let {
                requireText(it, "сущность вопроса", MAX_ENTITY_LENGTH)
                requireJson(it.isNotBlank()) { "Пустая сущность вопроса" }
            }
            question.answer?.let { requireText(it, "ответ на вопрос", MAX_ANSWER_LENGTH) }
        }
    }

    private fun requireId(value: String, field: String) {
        requireText(value, field, MAX_ID_LENGTH)
        requireJson(value.isNotBlank()) { "Пустой $field" }
        requireJson(value.none { Character.isISOControl(it) }) { "Управляющий символ в $field" }
    }

    private fun requireText(value: String, field: String, maxLength: Int) {
        requireJson(value.length <= maxLength) { "Слишком длинное поле: $field" }
        requireWellFormed(value, field)
    }

    private fun requireWellFormed(value: String, field: String) {
        var index = 0
        while (index < value.length) {
            val current = value[index]
            when {
                Character.isHighSurrogate(current) -> {
                    requireJson(index + 1 < value.length && Character.isLowSurrogate(value[index + 1])) {
                        "Одиночный суррогат в поле: $field"
                    }
                    index += 2
                }
                Character.isLowSurrogate(current) -> throw RebuildJsonException("Одиночный суррогат в поле: $field")
                else -> index++
            }
        }
    }

    private fun requireExactFields(json: JSONObject, expected: Set<String>, subject: String) {
        val actual = LinkedHashSet<String>()
        val keys = json.keys()
        while (keys.hasNext()) actual += keys.next()
        requireJson(actual == expected) {
            val missing = expected - actual
            val extra = actual - expected
            "Неверный набор полей ($subject): нет $missing, лишние $extra"
        }
    }

    private fun JSONObject.stringStrict(name: String, subject: String): String {
        val raw = get(name)
        requireJson(raw is String) { "Поле $name ($subject) должно быть строкой" }
        return raw as String
    }

    private fun JSONObject.nullableStringStrict(name: String, subject: String): String? {
        val raw = get(name)
        if (raw == JSONObject.NULL) return null
        requireJson(raw is String) { "Поле $name ($subject) должно быть строкой или null" }
        return raw as String
    }

    private fun JSONObject.booleanStrict(name: String, subject: String): Boolean {
        val raw = get(name)
        requireJson(raw is Boolean) { "Поле $name ($subject) должно быть boolean" }
        return raw as Boolean
    }

    private fun JSONObject.longStrict(name: String, subject: String): Long {
        val raw = get(name)
        requireJson(raw is Int || raw is Long) { "Поле $name ($subject) должно быть целым числом" }
        return (raw as Number).toLong()
    }

    private fun requireJson(condition: Boolean, message: () -> String) {
        if (!condition) throw RebuildJsonException(message())
    }

    private fun statusToWire(status: RebuildStatus): String = when (status) {
        RebuildStatus.Pending -> "pending"
        RebuildStatus.Applied -> "applied"
        RebuildStatus.Declined -> "declined"
        RebuildStatus.Stale -> "stale"
        RebuildStatus.Failed -> "failed"
    }

    private fun statusFromWire(value: String): RebuildStatus = when (value) {
        "pending" -> RebuildStatus.Pending
        "applied" -> RebuildStatus.Applied
        "declined" -> RebuildStatus.Declined
        "stale" -> RebuildStatus.Stale
        "failed" -> RebuildStatus.Failed
        else -> throw RebuildJsonException("Неизвестный статус попытки: $value")
    }

    private fun questionStatusToWire(status: RebuildQuestionStatus): String = when (status) {
        RebuildQuestionStatus.Open -> "open"
        RebuildQuestionStatus.Answered -> "answered"
        RebuildQuestionStatus.Deferred -> "deferred"
        RebuildQuestionStatus.Dismissed -> "dismissed"
    }

    private fun questionStatusFromWire(value: String): RebuildQuestionStatus = when (value) {
        "open" -> RebuildQuestionStatus.Open
        "answered" -> RebuildQuestionStatus.Answered
        "deferred" -> RebuildQuestionStatus.Deferred
        "dismissed" -> RebuildQuestionStatus.Dismissed
        else -> throw RebuildJsonException("Неизвестный статус вопроса: $value")
    }
}
