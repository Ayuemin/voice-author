package io.github.ayuemin.voiceauthor

import org.junit.Assert.*
import org.junit.Test

class DocumentTest {
    @Test fun stableSpeechIsCommittedExactlyOnce() {
        val document = Document()
        document.appendSpeech("session:1", "Прога оказалась толковой")
        document.appendSpeech("session:1", "Прога оказалась толковой")
        assertEquals("Прога оказалась толковой", document.text)
    }
}
