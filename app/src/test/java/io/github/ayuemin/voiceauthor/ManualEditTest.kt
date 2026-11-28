package io.github.ayuemin.voiceauthor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ManualEditTest {
    @Test fun plainTypingReplacesWholeVisibleText() {
        assertEquals("Привет, мир", ManualEdit.apply("Привет", "Привет, мир", "Привет"))
    }

    @Test fun appendedSpeechIsPreservedWhenEditorSnapshotIsBehind() {
        assertEquals("Привет, мир. Новая фраза", ManualEdit.apply("Привет", "Привет, мир", "Привет. Новая фраза"))
    }

    @Test fun editIsReplayedAtSameOffsetAfterEarlierCanonicalChange() {
        // Earlier segment was corrected; the edit at the tail must still land without losing the head.
        assertEquals("Исправлено раньше. Привет, мир", ManualEdit.apply("Черновик раньше. Привет", "Черновик раньше. Привет, мир", "Исправлено раньше. Привет"))
    }

    @Test fun conflictingCanonicalChangeIsRefusedInsteadOfOverwritingDocument() {
        // The edited range itself no longer exists; overwriting would destroy canonical text.
        assertNull(ManualEdit.apply("Привет мир", "Привет мир!", "Привет мир. Диктовка продолжается"))
    }

    @Test fun identicalTextIsNoOp() {
        assertEquals("Привет", ManualEdit.apply("Привет", "Привет", "Привет"))
    }

    @Test fun deletionOfEarlierCharactersKeepsAppendedTail() {
        assertEquals("Приве. Диктовка", ManualEdit.apply("Привет. Диктовка", "Приве. Диктовка", "Привет. Диктовка"))
    }
}
