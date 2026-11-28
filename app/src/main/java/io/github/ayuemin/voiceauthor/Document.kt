package io.github.ayuemin.voiceauthor

class Document {
    var text: String = ""
        private set
    private val events = mutableSetOf<String>()
    fun appendSpeech(eventId: String, value: String) {
        if (value.isNotBlank() && events.add(eventId)) {
            text += (if (text.isNotEmpty() && !text.last().isWhitespace()) " " else "") + value
        }
    }
}
