package io.github.ayuemin.voiceauthor

data class Segment(val id: String, val text: String, val revision: Long = 0, val origin: String = "speech", val processed: Boolean = false, val raw: String = text, val audio: String? = null)

class Document {
    fun edit(value: String) { }
    fun correctionSnapshot(): List<Segment> = emptyList()
    fun applyCorrections(targets: List<Segment>, replacements: Map<String, String>) { }
    var text: String = ""
        private set
    private val events = mutableSetOf<String>()
    fun appendSpeech(eventId: String, value: String) {
        if (value.isNotBlank() && events.add(eventId)) {
            text += (if (text.isNotEmpty() && !text.last().isWhitespace()) " " else "") + value
        }
    }
}
