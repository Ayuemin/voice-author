package io.github.ayuemin.voiceauthor

import org.junit.Assert.*
import org.junit.Test

class DocumentConflictTest {
    @Test fun editedTargetAndDuplicateResponseNeverOverwriteLiveText() {
        val d = Document()
        d.appendSpeech("1", "первая мысль")
        val targets = d.correctionSnapshot()
        d.edit("первая ручная мысль")
        val before = d.text
        assertThrows(IllegalArgumentException::class.java) { d.applyCorrections(targets, targets.associate { it.id to "Первая мысль." }) }
        assertEquals(before, d.text)
        val clean = Document()
        clean.appendSpeech("2", "вторая мысль")
        val request = clean.correctionSnapshot()
        val response = request.associate { it.id to "Вторая мысль." }
        clean.applyCorrections(request, response)
        assertThrows(IllegalArgumentException::class.java) { clean.applyCorrections(request, response) }
        assertEquals("Вторая мысль.", clean.text)
    }
}
