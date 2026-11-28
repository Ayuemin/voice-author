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

    @Test fun editIsReplayedAtSameOffsetWhenCanonicalOnlyGainedANewTail() {
        // Speech arrived after the visible snapshot; the typed comma must land in place, tail kept.
        assertEquals("Привет, мир и диктовка", ManualEdit.apply("Привет мир", "Привет, мир", "Привет мир и диктовка"))
    }

    @Test fun conflictingHeadChangeIsRefusedInsteadOfOverwritingDocument() {
        // An earlier segment was corrected, so the editor buffer is stale: overwriting would lose text.
        assertNull(ManualEdit.apply("Черновик раньше. Привет", "Черновик раньше. Привет!", "Исправлено раньше. Привет"))
    }

    @Test fun identicalTextIsNoOp() {
        assertEquals("Привет", ManualEdit.apply("Привет", "Привет", "Привет"))
    }

    @Test fun deletionOfEarlierCharactersKeepsAppendedTail() {
        assertEquals("Приве. Диктовка", ManualEdit.apply("Привет. Диктовка", "Приве. Диктовка", "Привет. Диктовка"))
    }

    @Test fun replacementInsideWordIsReplayedWithoutTouchingTheTail() {
        assertEquals("Привет, мир! И диктовка", ManualEdit.apply("Привет мир! И", "Привет, мир! И", "Привет мир! И диктовка"))
    }
}
