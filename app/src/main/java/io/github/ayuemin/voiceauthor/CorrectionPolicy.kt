package io.github.ayuemin.voiceauthor

import java.util.Locale

/** Conservative, not a proof of semantic equivalence. All lexical changes require review. */
object CorrectionPolicy {
    private val tokens = Regex("[\\p{L}\\p{M}]+|[0-9]+(?:[.,][0-9]+)*")
    private val protectedMarkdown = Regex("(?m)^\\s{0,3}#{1,6} .*?$|```[\\s\\S]*?```|`[^`]+`|!?\\[[^\\]]*]\\([^)]*\\)|<!--[\\s\\S]*?-->|https?://[^\\s)]+")
    fun safe(original: String, replacement: String, protectedWords: List<String> = emptyList()): Boolean {
        if (replacement.length > original.length * 3 + 64) return false
        fun lex(value: String) = tokens.findAll(value).map { it.value.lowercase(Locale.ROOT) }.toList()
        if (lex(original) != lex(replacement)) return false
        if (protectedMarkdown.findAll(original).map { it.value }.toList() != protectedMarkdown.findAll(replacement).map { it.value }.toList()) return false
        for (word in protectedWords.filter { it.isNotBlank() }) {
            val pattern = Regex(Regex.escape(word))
            if (pattern.findAll(original).count() != pattern.findAll(replacement).count()) return false
        }
        return true
    }
}
