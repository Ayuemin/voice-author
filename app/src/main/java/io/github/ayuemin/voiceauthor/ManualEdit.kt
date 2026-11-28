package io.github.ayuemin.voiceauthor

/**
 * Applies a keyboard edit made against a possibly stale editor snapshot onto the canonical
 * document. Returns null when the canonical text changed under the IME in a way that cannot be
 * replayed safely; the caller must then re-sync the field instead of overwriting the document.
 */
object ManualEdit {
    fun apply(previous: String, value: String, canonical: String): String? {
        if (canonical == previous) return value
        var prefix = 0
        while (prefix < minOf(previous.length, value.length) && previous[prefix] == value[prefix]) prefix++
        if (prefix > 0 && prefix < previous.length && previous[prefix].isLowSurrogate()) prefix--
        var suffix = 0
        val bound = minOf(previous.length - prefix, value.length - prefix)
        while (suffix < bound && previous[previous.length - 1 - suffix] == value[value.length - 1 - suffix]) suffix++
        if (suffix > 0 && suffix < previous.length && previous[previous.length - suffix].isLowSurrogate()) suffix--
        val removed = previous.substring(prefix, previous.length - suffix)
        val inserted = value.substring(prefix, value.length - suffix)
        // Speech or correction appended a new tail: keep it after the typed text.
        if (canonical.length >= previous.length && canonical.startsWith(previous)) return value + canonical.substring(previous.length)
        // The tail grew only after the edited offset and the surrounding context still matches:
        // replay the same edit in place instead of replacing the whole document.
        val end = prefix + removed.length
        if (end <= canonical.length && canonical.substring(0, prefix) == previous.substring(0, prefix) && canonical.substring(prefix, end) == removed) {
            return canonical.replaceRange(prefix, end, inserted)
        }
        // Anything else means the edited range itself moved or vanished: refuse rather than guess.
        return null
    }
}
