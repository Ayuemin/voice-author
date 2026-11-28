package io.github.ayuemin.voiceauthor

import org.junit.Assert.*
import org.junit.Test

class SelectionCorrectionTest {
    @Test fun explicitSelectionDoesNotAuthorizeChangesOutsideItsRange() {
        val d = Document()
        d.edit("Ручной текст. Ещё фраза.")
        val selected = d.isolateSelection(0, 12)
        assertEquals("Ручной текст", selected.single().text)
        d.applyCorrections(selected, mapOf(selected.single().id to "Ручной текст!"))
        assertEquals("Ручной текст!. Ещё фраза.", d.text)
    }
}
