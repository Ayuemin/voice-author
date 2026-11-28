package io.github.ayuemin.voiceauthor

object CorrectionPolicy {
    private val tokens = Regex("[\\p{L}\\p{M}]+(?:[-’'][\\p{L}\\p{M}]+)*|[0-9]+(?:[.,][0-9]+)*")
    private val protectedMarkdown = Regex("(?m)^\\s{0,3}#{1,6} .*?$|```[\\s\\S]*?```|`[^`]+`|!?\\[[^\\]]*]\\([^)]*\\)|<!--[\\s\\S]*?-->|https?://[^\\s)]+")
    fun safe(original: String, replacement: String, protectedWords: List<String> = emptyList()): Boolean {
        if (replacement.length > original.length * 3 + 64) return false
        val before = tokens.findAll(original).toList()
        val after = tokens.findAll(replacement).toList()
        if (before.size != after.size) return false
        for (i in before.indices) {
            val source = before[i].value
            val target = after[i].value
            if (source == target) continue
            val previousEnd = if (i == 0) 0 else after[i - 1].range.last + 1
            val boundary = replacement.substring(previousEnd, after[i].range.first)
            val sentenceStart = i == 0 || boundary.any { it in ".!?\n" }
            if (!sentenceStart || source.firstOrNull()?.isLowerCase() != true || target != source.replaceFirstChar { it.uppercaseChar() }) return false
        }
        if (protectedMarkdown.findAll(original).map { it.value }.toList() != protectedMarkdown.findAll(replacement).map { it.value }.toList()) return false
        for (word in protectedWords.filter { it.isNotBlank() }) {
            val pattern = Regex(Regex.escape(word))
            if (pattern.findAll(original).count() != pattern.findAll(replacement).count()) return false
        }
        return true
    }
}
