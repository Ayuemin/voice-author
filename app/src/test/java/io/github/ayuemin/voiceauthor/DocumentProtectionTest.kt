package io.github.ayuemin.voiceauthor

import org.junit.Assert.*
import org.junit.Test

class DocumentProtectionTest {
    @Test fun manualHeadingSurvivesCorrectionWhileNewSpeechContinues() {
        val d = Document()
        d.appendSpeech("1", "прога оказалась толковой")
        d.edit("## Что меня удивило\n\n" + d.text)
        val request = d.correctionSnapshot()
        assertEquals(1, request.size)
        d.appendSpeech("2", "а вот второй фрагмент")
        d.applyCorrections(request, mapOf(request.single().id to "Прога оказалась толковой."))
        assertEquals("## Что меня удивило\n\nПрога оказалась толковой. а вот второй фрагмент", d.text)
        assertEquals(1, d.correctionSnapshot().size)
    }
}
