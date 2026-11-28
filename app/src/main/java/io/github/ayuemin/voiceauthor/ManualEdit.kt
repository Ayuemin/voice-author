package io.github.ayuemin.voiceauthor

/**
 * Applies a keyboard edit made against a possibly stale editor snapshot onto the canonical
 * document. Returns null when the canonical text changed under the IME and the same edit cannot
 * be replayed safely; the caller must then re-sync the field instead of overwriting the document.
 */
object ManualEdit {
    fun apply(previous: String, value: String, canonical: String): String? {
        // Legacy behaviour kept intentionally for the RED baseline: whole-value replacement.
        val unseenTail = if (canonical.startsWith(previous)) canonical.substring(previous.length) else ""
        return value + unseenTail
    }
}
