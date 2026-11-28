package io.github.ayuemin.voiceauthor

object CorrectionPolicy {
    fun safe(original: String, replacement: String, protectedWords: List<String> = emptyList()): Boolean = true
}
