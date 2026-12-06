package io.github.ayuemin.voiceauthor

import java.util.UUID

data class Segment(
    val id: String = UUID.randomUUID().toString(), val text: String,
    val revision: Long = 0, val origin: String = "speech", val processed: Boolean = false,
    val raw: String = text, val audio: String? = null
)

/** Canonical state, never a presentation buffer. Mutated by a single main-thread owner. */
class Document {
    val segments = mutableListOf<Segment>()
    val events = mutableSetOf<String>()
    val text: String get() = segments.joinToString("") { it.text }

    fun appendSpeech(eventId: String, value: String) {
        if (value.isBlank() || !events.add(eventId)) return
        val separator = if (text.isNotEmpty() && !text.last().isWhitespace()) " " else ""
        segments += Segment(text = separator + value)
    }

    fun appendLineBreak() {
        segments += Segment(text = "\n", origin = "manual")
    }

    fun edit(value: String) {
        val old = text
        if (value == old) return
        var prefix = 0
        while (prefix < minOf(old.length, value.length) && old[prefix] == value[prefix]) prefix++
        // A UTF-16 edit boundary must not bisect a surrogate pair.
        if (prefix > 0 && prefix < old.length && old[prefix].isLowSurrogate()) prefix--
        var suffix = 0
        while (suffix < minOf(old.length - prefix, value.length - prefix) &&
            old[old.lastIndex - suffix] == value[value.lastIndex - suffix]) suffix++
        if (suffix > 0 && suffix < old.length && old[old.length - suffix].isLowSurrogate()) suffix--
        val end = old.length - suffix
        val before = slice(0, prefix)
        val after = slice(end, old.length)
        val inserted = value.substring(prefix, value.length - suffix)
        segments.clear()
        segments += before
        if (inserted.isNotEmpty()) segments += Segment(text = inserted, origin = "manual")
        segments += after
    }

    private fun slice(from: Int, to: Int): List<Segment> {
        var offset = 0
        return segments.mapNotNull { segment ->
            val a = maxOf(0, from - offset)
            val b = minOf(segment.text.length, to - offset)
            offset += segment.text.length
            when {
                a >= b -> null
                a == 0 && b == segment.text.length -> segment
                else -> segment.copy(id = UUID.randomUUID().toString(), text = segment.text.substring(a, b), revision = segment.revision + 1)
            }
        }
    }

    fun isolateSelection(start: Int, end: Int): List<Segment> {
        require(start >= 0 && end > start && end <= text.length)
        require(!text[start].isLowSurrogate() && (end == text.length || !text[end].isLowSurrogate()))
        val before = slice(0, start)
        val selected = slice(start, end)
        val after = slice(end, text.length)
        segments.clear(); segments += before; segments += selected; segments += after
        return selected.filter { it.text.isNotBlank() }
    }

    fun correctionSnapshot(): List<Segment> = segments.filter { it.origin == "speech" && !it.processed && it.text.isNotBlank() }.toList()

    fun applyCorrections(targets: List<Segment>, replacements: Map<String, String>) {
        require(targets.map { it.id }.toSet() == replacements.keys) { "Ответ меняет чужие диапазоны" }
        targets.forEach { target ->
            require(segments.find { it.id == target.id } == target) { "Конфликт: текст изменён" }
        }
        for (i in segments.indices) {
            val replacement = replacements[segments[i].id] ?: continue
            segments[i] = segments[i].copy(text = replacement, revision = segments[i].revision + 1, processed = true)
        }
    }
}
