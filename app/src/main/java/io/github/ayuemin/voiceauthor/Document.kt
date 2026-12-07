package io.github.ayuemin.voiceauthor

import java.util.UUID

data class Segment(
    val id: String = UUID.randomUUID().toString(), val text: String,
    val revision: Long = 0, val origin: String = "speech", val processed: Boolean = false,
    val raw: String = text, val audio: String? = null
)

/** Identity of a segment at capture time; any edit that splits or rewrites it changes this. */
internal data class SegmentIdentity(val id: String, val revision: Long)

/**
 * An explicit destination for stable speech, captured against a document state. A collapsed
 * target inserts at its point; a non-collapsed target replaces its range on the first commit
 * and then continues as an insertion at the resulting cursor. [start]/[end] are the coordinates
 * at capture time and are only advisory once the document changes: always pass the target back
 * to [Document.insertSpeech], which re-anchors it by segment identity and rejects stale ranges.
 */
data class SpeechTarget internal constructor(
    val start: Int,
    val end: Int,
    internal val anchorId: String?,
    internal val anchorOffset: Int,
    internal val endId: String?,
    internal val endOffset: Int,
    internal val identity: List<SegmentIdentity>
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

    /**
     * Captures an explicit speech destination for [start, end). A collapsed range inserts; a
     * non-collapsed one replaces only the selected text and then continues at the new cursor.
     */
    fun captureSpeechTarget(start: Int, end: Int = start): SpeechTarget {
        require(start in 0..text.length) { "Начало вне документа" }
        require(end in start..text.length) { "Конец вне документа" }
        require(!splitsSurrogate(start) && !splitsSurrogate(end)) { "Граница делит суррогатную пару" }
        if (segments.isEmpty()) {
            require(start == 0) { "Начало вне документа" }
            return SpeechTarget(0, 0, null, 0, null, 0, emptyList())
        }
        if (start == end) {
            val (index, offset) = anchorAt(start)
            return SpeechTarget(
                start = start, end = end,
                anchorId = segments[index].id, anchorOffset = offset,
                endId = segments[index].id, endOffset = offset,
                identity = listOf(SegmentIdentity(segments[index].id, segments[index].revision))
            )
        }
        val (anchorIndex, anchorOffset) = anchorAt(start)
        val (endIndex, endOffset) = endAt(end)
        require(anchorIndex <= endIndex) { "Границы диапазона в обратном порядке" }
        return SpeechTarget(
            start = start, end = end,
            anchorId = segments[anchorIndex].id, anchorOffset = anchorOffset,
            endId = segments[endIndex].id, endOffset = endOffset,
            identity = (anchorIndex..endIndex).map { SegmentIdentity(segments[it].id, segments[it].revision) }
        )
    }

    /**
     * Commits one stable speech chunk into [target]. The range is validated against the captured
     * segment identity before anything changes; a stale range is rejected with
     * [IllegalArgumentException] and leaves text and the event set untouched. The event id is
     * recorded only after a successful commit, so a failed or duplicate chunk can be retried.
     * Returns a collapsed target at the resulting cursor for the next chunk.
     */
    fun insertSpeech(target: SpeechTarget, eventId: String, value: String): SpeechTarget {
        if (value.isBlank() || eventId in events) return target
        val (start, end) = resolve(target)
            ?: throw IllegalArgumentException("Цель диктовки устарела: диапазон изменён")
        // Replacement writes the new speech verbatim over the selected range. Insertion keeps
        // word boundaries intact: no padding when both neighbours are word characters (a word
        // continues), otherwise a space on the side that would otherwise fuse two words. Never
        // a trailing space before punctuation.
        val prev = if (start > 0) text[start - 1] else null
        val next = if (end < text.length) text[end] else null
        val replacement = start != end
        val midWord = !replacement && prev != null && next != null &&
            prev.isLetterOrDigit() && next.isLetterOrDigit()
        val leading = if (!replacement && !midWord && prev != null && !prev.isWhitespace()) " " else ""
        val trailing = if (!replacement && !midWord && next != null && next.isLetterOrDigit()) " " else ""
        val inserted = leading + value + trailing
        val cursor = splice(start, end, inserted) - trailing.length
        events += eventId
        return captureSpeechTarget(cursor)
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

    private fun anchorAt(offset: Int): Pair<Int, Int> {
        var consumed = 0
        for (index in segments.indices) {
            val length = segments[index].text.length
            if (offset < consumed + length) return index to offset - consumed
            consumed += length
        }
        val last = segments.lastIndex
        return last to segments[last].text.length
    }

    private fun endAt(offset: Int): Pair<Int, Int> {
        var consumed = 0
        for (index in segments.indices) {
            val length = segments[index].text.length
            consumed += length
            if (offset <= consumed) return index to offset - (consumed - length)
        }
        val last = segments.lastIndex
        return last to segments[last].text.length
    }

    private fun splitsSurrogate(offset: Int): Boolean =
        offset in 1 until text.length && text[offset].isLowSurrogate()

    /** Re-anchors a captured target against the current segments, or returns null when stale. */
    private fun resolve(target: SpeechTarget): Pair<Int, Int>? {
        if (target.anchorId == null) {
            return if (segments.isEmpty() && target.start == 0 && target.end == 0) 0 to 0 else null
        }
        val index = segments.withIndex().associate { it.value.id to it.index }
        val anchorIndex = index[target.anchorId] ?: return null
        val endIndex = index[target.endId ?: return null] ?: return null
        if (anchorIndex > endIndex || target.identity.size != endIndex - anchorIndex + 1) return null
        for (i in anchorIndex..endIndex) {
            val expected = target.identity[i - anchorIndex]
            val segment = segments[i]
            if (segment.id != expected.id || segment.revision != expected.revision) return null
        }
        val anchor = segments[anchorIndex]
        val endSegment = segments[endIndex]
        if (target.anchorOffset !in 0..anchor.text.length) return null
        if (target.endOffset !in 0..endSegment.text.length) return null
        if (anchorIndex == endIndex && target.anchorOffset > target.endOffset) return null
        var start = target.anchorOffset
        for (i in 0 until anchorIndex) start += segments[i].text.length
        var end = target.endOffset
        for (i in 0 until endIndex) end += segments[i].text.length
        if (splitsSurrogate(start) || splitsSurrogate(end)) return null
        return if (target.start == target.end) {
            if (start != end) null else start to end
        } else {
            if (end <= start) null else start to end
        }
    }

    /** Replaces [start, end) with [inserted], keeping every untouched segment object intact. */
    private fun splice(start: Int, end: Int, inserted: String): Int {
        val result = ArrayList<Segment>(segments.size + 2)
        var consumed = 0
        var placed = false
        for (segment in segments) {
            val segStart = consumed
            val segEnd = segStart + segment.text.length
            consumed = segEnd
            when {
                segEnd <= start -> result += segment
                segStart >= end -> {
                    if (!placed) { result += Segment(text = inserted); placed = true }
                    result += segment
                }
                else -> {
                    if (start > segStart) result += split(segment, 0, start - segStart)
                    if (!placed) { result += Segment(text = inserted); placed = true }
                    if (end < segEnd) result += split(segment, end - segStart, segment.text.length)
                }
            }
        }
        if (!placed) result += Segment(text = inserted)
        segments.clear()
        segments += result
        return start + inserted.length
    }

    private fun split(segment: Segment, from: Int, to: Int): Segment =
        segment.copy(id = UUID.randomUUID().toString(), text = segment.text.substring(from, to), revision = segment.revision + 1)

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
