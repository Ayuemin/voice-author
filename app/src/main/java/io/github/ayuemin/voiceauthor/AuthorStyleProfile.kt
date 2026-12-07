package io.github.ayuemin.voiceauthor

import org.json.JSONObject

/**
 * Where a full-document edit came from.
 *
 * Only [HUMAN] edits are author examples. [ASSISTANT] edits are kept as separate observations and
 * [FACT] edits as facts, so a model's own wording can never become a style rule.
 */
enum class EvidenceSource { HUMAN, ASSISTANT, FACT }

/**
 * One full-document edit: the exact [before] and [after] text plus explicit provenance.
 *
 * [id] is the stable evidence identity. Submitting the same id twice is a repeated observation and
 * is ignored. A rollback sets [undoes] to the id of the edit it reverts; both the reverted edit and
 * the rollback itself are excluded from rules and observations.
 */
data class EditEvidence(
    val id: String,
    val before: String,
    val after: String,
    val source: EvidenceSource,
    val note: String = "",
    val undoes: String? = null,
) {
    init {
        require(id.isNotBlank()) { "Пустой ID наблюдения" }
        require(before != after) { "Наблюдение без изменений" }
        require(undoes == null || undoes.isNotBlank()) { "Пустой ID отката" }
        require(undoes != id) { "Наблюдение не может откатывать само себя" }
    }
}

enum class StyleConfidence { LOW, MEDIUM, HIGH }

/** A word-choice rule supported by one or more independent (distinct-id) human edits. */
data class StyleRule(
    val before: String,
    val after: String,
    val evidenceIds: List<String>,
    val confidence: StyleConfidence,
)

/**
 * Portable "my style" profile built from full-document edit evidence.
 *
 * The Markdown output has human-visible rules followed by a versioned JSON block with the exact
 * evidence. [parse] reads that block as inert data only: nothing from an imported profile is
 * executed, resolved or fetched.
 */
class AuthorStyleProfile {
    private val entries = LinkedHashMap<String, EditEvidence>()

    /** Records [evidence]. A repeated [EditEvidence.id] is a duplicate and returns false. */
    fun add(evidence: EditEvidence): Boolean {
        if (entries.containsKey(evidence.id)) return false
        entries[evidence.id] = evidence
        return true
    }

    /** All evidence in stable id order, including assistant observations, facts and rollbacks. */
    fun evidence(): List<EditEvidence> = entries.values.sortedBy { it.id }

    /**
     * Ids that must not feed rules: every id named by a rollback plus the rollback entries, so a
     * reverted edit never counts even when the rollback arrives before it.
     */
    private fun excludedIds(): Set<String> = buildSet {
        for (edit in entries.values) {
            edit.undoes?.let { add(it) }
            if (edit.undoes != null) add(edit.id)
        }
    }

    /** Rules from active human edits. Confidence counts distinct evidence ids, never repeats. */
    fun rules(): List<StyleRule> {
        val excluded = excludedIds()
        val grouped = LinkedHashMap<Pair<String, String>, MutableSet<String>>()
        for (edit in entries.values) {
            if (edit.source != EvidenceSource.HUMAN || edit.id in excluded) continue
            for (span in changeSpans(edit.before, edit.after)) {
                val old = edit.before.substring(span.beforeStart, span.beforeEnd).trim()
                val new = edit.after.substring(span.afterStart, span.afterEnd).trim()
                if (old.isEmpty() || new.isEmpty() || old == new) continue
                grouped.getOrPut(old to new) { linkedSetOf() } += edit.id
            }
        }
        return grouped.map { (pair, ids) ->
            StyleRule(pair.first, pair.second, ids.sorted(), confidence(ids.size))
        }.sortedWith(compareBy({ it.before }, { it.after }))
    }

    /** Assistant-origin edits, listed separately and never used as author examples. */
    fun observations(): List<EditEvidence> = active(EvidenceSource.ASSISTANT)

    /** Fact corrections, listed separately and never used as wording rules. */
    fun facts(): List<EditEvidence> = active(EvidenceSource.FACT)

    fun toMarkdown(): String = buildString {
        append("# Мой стиль\n\n")
        append("Версия формата: ").append(FORMAT_VERSION).append("\n\n")
        append("## Правила выбора слов\n\n")
        val rules = rules()
        if (rules.isEmpty()) {
            append("Пока нет подтверждённых правил.\n\n")
        } else {
            rules.forEachIndexed { index, rule ->
                append(index + 1).append(". «").append(display(rule.before)).append("» → «")
                append(display(rule.after)).append("» — уверенность: ")
                append(confidenceLabel(rule.confidence)).append(", ")
                append(editCount(rule.evidenceIds.size)).append("; id: ")
                append(rule.evidenceIds.joinToString(", ")).append("\n")
            }
            append("\n")
        }
        appendSection("Наблюдения (не правила)", observations())
        appendSection("Факты (не стиль)", facts())
        append(BLOCK_HEAD).append("\n")
        append(encodeEvidence(evidence())).append("\n")
        append(BLOCK_END).append("\n")
    }

    private fun active(source: EvidenceSource): List<EditEvidence> {
        val excluded = excludedIds()
        return entries.values.filter { it.source == source && it.id !in excluded }.sortedBy { it.id }
    }

    private fun StringBuilder.appendSection(title: String, items: List<EditEvidence>) {
        append("## ").append(title).append("\n\n")
        if (items.isEmpty()) {
            append("Пока нет.\n\n")
        } else {
            for (item in items) {
                append("- [").append(item.id).append("] «").append(display(item.before))
                append("» → «").append(display(item.after)).append("»")
                if (item.note.isNotBlank()) append(" — ").append(display(item.note))
                append("\n")
            }
            append("\n")
        }
    }

    companion object {
        const val FORMAT_VERSION = 1
        private const val BLOCK_PREFIX = "<!-- voice-author-style:"
        private val BLOCK_HEAD = BLOCK_PREFIX + FORMAT_VERSION
        private const val BLOCK_END = "-->"

        /**
         * Restores a profile from [markdown]. The versioned JSON block is parsed as inert data;
         * unknown versions and unknown provenance values are rejected.
         */
        fun parse(markdown: String): AuthorStyleProfile {
            val blockStart = markdown.indexOf(BLOCK_PREFIX)
            require(blockStart >= 0) { "Нет блока данных профиля" }
            val headerEnd = markdown.indexOf('\n', blockStart)
            require(headerEnd >= 0) { "Повреждён блок данных профиля" }
            val header = markdown.substring(blockStart + BLOCK_PREFIX.length, headerEnd).trim()
            require(header.toIntOrNull() == FORMAT_VERSION) { "Неподдерживаемая версия профиля" }
            val blockEnd = markdown.indexOf("\n" + BLOCK_END, headerEnd)
            require(blockEnd > headerEnd) { "Повреждён блок данных профиля" }
            val json = JSONObject(markdown.substring(headerEnd + 1, blockEnd).trim())
            require(json.optInt("version", -1) == FORMAT_VERSION) { "Неподдерживаемая версия профиля" }
            val array = json.getJSONArray("evidence")
            val profile = AuthorStyleProfile()
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                val source = try {
                    EvidenceSource.valueOf(item.getString("source"))
                } catch (error: IllegalArgumentException) {
                    throw IllegalArgumentException("Неизвестное происхождение правки", error)
                }
                profile.add(
                    EditEvidence(
                        id = item.getString("id"),
                        before = item.getString("before"),
                        after = item.getString("after"),
                        source = source,
                        note = item.optString("note"),
                        undoes = if (item.isNull("undoes")) null else item.getString("undoes"),
                    )
                )
            }
            return profile
        }

        private fun confidence(count: Int): StyleConfidence = when {
            count >= 3 -> StyleConfidence.HIGH
            count == 2 -> StyleConfidence.MEDIUM
            else -> StyleConfidence.LOW
        }

        private fun confidenceLabel(value: StyleConfidence): String = when (value) {
            StyleConfidence.LOW -> "низкая"
            StyleConfidence.MEDIUM -> "средняя"
            StyleConfidence.HIGH -> "высокая"
        }

        private fun editCount(count: Int): String = when {
            count % 10 == 1 && count % 100 != 11 -> "$count независимая правка"
            count % 10 in 2..4 && count % 100 !in 12..14 -> "$count независимые правки"
            else -> "$count независимых правок"
        }

        private fun display(value: String): String =
            value.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')

        /** Deterministic JSON: fixed key order, evidence sorted by id, manual string escaping. */
        private fun encodeEvidence(items: List<EditEvidence>): String = buildString {
            append("{\"version\":").append(FORMAT_VERSION).append(",\"evidence\":[")
            items.forEachIndexed { index, item ->
                if (index > 0) append(',')
                append("{\"id\":").append(jsonString(item.id))
                append(",\"before\":").append(jsonString(item.before))
                append(",\"after\":").append(jsonString(item.after))
                append(",\"source\":").append(jsonString(item.source.name))
                append(",\"note\":").append(jsonString(item.note))
                append(",\"undoes\":")
                if (item.undoes == null) append("null") else append(jsonString(item.undoes))
                append('}')
            }
            append("]}")
        }

        private fun jsonString(value: String): String = buildString {
            append('"')
            for (ch in value) {
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code < 0x20) {
                        append("\\u").append(Integer.toHexString(ch.code).padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
            append('"')
        }
    }
}

/** A changed range in the before/after documents; offsets are UTF-16 indices. */
internal data class EditSpan(
    val beforeStart: Int,
    val beforeEnd: Int,
    val afterStart: Int,
    val afterEnd: Int,
)

private data class Token(val text: String, val start: Int, val end: Int)

private fun tokens(value: String): List<Token> {
    val result = ArrayList<Token>()
    var index = 0
    while (index < value.length) {
        val whitespace = value[index].isWhitespace()
        val start = index
        while (index < value.length && value[index].isWhitespace() == whitespace) index++
        result += Token(value.substring(start, index), start, index)
    }
    return result
}

/**
 * Exact changed ranges between two full documents. Token-level resynchronisation keeps disjoint
 * edits separate instead of collapsing everything into one large replaced range.
 */
internal fun changeSpans(before: String, after: String): List<EditSpan> {
    if (before == after) return emptyList()
    val a = tokens(before)
    val b = tokens(after)
    val spans = ArrayList<EditSpan>()
    var i = 0
    var j = 0
    var beforeStart = 0
    var afterStart = 0
    while (i < a.size && j < b.size) {
        if (a[i].text == b[j].text) {
            if (i > beforeStart || j > afterStart) {
                spans += span(before, after, a, b, beforeStart, i, afterStart, j)
            }
            i++
            j++
            beforeStart = i
            afterStart = j
            continue
        }
        val nextBefore = if (i + 1 < a.size) a[i + 1].text else null
        val nextAfter = if (j + 1 < b.size) b[j + 1].text else null
        when {
            nextBefore == b[j].text -> i++
            a[i].text == nextAfter -> j++
            nextBefore != null && nextBefore == nextAfter -> {
                i++
                j++
            }
            nextAfter == null -> i++
            nextBefore == null -> j++
            else -> {
                i++
                j++
            }
        }
    }
    if (i > beforeStart || j > afterStart || i < a.size || j < b.size) {
        spans += span(before, after, a, b, beforeStart, a.size, afterStart, b.size)
    }
    return spans
}

private fun span(
    before: String,
    after: String,
    a: List<Token>,
    b: List<Token>,
    aFrom: Int,
    aTo: Int,
    bFrom: Int,
    bTo: Int,
): EditSpan {
    val beforeStart = if (aFrom < a.size) a[aFrom].start else before.length
    val beforeEnd = if (aTo > aFrom) a[aTo - 1].end else beforeStart
    val afterStart = if (bFrom < b.size) b[bFrom].start else after.length
    val afterEnd = if (bTo > bFrom) b[bTo - 1].end else afterStart
    return EditSpan(beforeStart, beforeEnd, afterStart, afterEnd)
}
