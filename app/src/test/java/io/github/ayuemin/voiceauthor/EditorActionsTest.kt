package io.github.ayuemin.voiceauthor

import org.junit.Assert.*
import org.junit.Test

class EditorActionsTest {
    private fun actions(text: String = "Абзац текста", document: String = "doc-1", revision: Long = 3L) = EditorActions().apply {
        currentText = { text }
        currentDocumentId = { document }
        currentRevision = { revision }
    }

    @Test fun explicitCaretIsConsumedOnce() {
        val a = actions()
        a.recordUserTarget(UserCaretTarget("doc-1", 3L, 6, 6))
        assertEquals(6, a.takeCaptureTarget()?.start)
        assertNull(a.takeCaptureTarget())
        assertNull(a.consumeUserTarget())
    }

    @Test fun peekDoesNotClearAndClearDropsTarget() {
        val a = actions()
        a.recordUserTarget(UserCaretTarget("doc-1", 3L, 0, 4))
        assertEquals(0, a.peekUserTarget()?.start)
        assertEquals(4, a.peekUserTarget()?.end)
        assertEquals(0, a.takeCaptureTarget()?.start)
        a.recordUserTarget(UserCaretTarget("doc-1", 3L, 2, 2))
        a.clear()
        assertNull(a.takeCaptureTarget())
    }

    @Test fun targetFromAnotherDocumentIsRejectedAndCleared() {
        val a = actions(document = "doc-2")
        a.recordUserTarget(UserCaretTarget("doc-1", 3L, 1, 1))
        assertNull(a.takeCaptureTarget())
        assertNull(a.peekUserTarget())
    }

    @Test fun staleRevisionIsRejectedOnlyWhenRequired() {
        val a = actions(revision = 4L)
        a.recordUserTarget(UserCaretTarget("doc-1", 3L, 1, 1))
        assertNull(a.takeCaptureTarget())
        assertNull(a.peekUserTarget())
        a.recordUserTarget(UserCaretTarget("doc-1", 3L, 1, 1))
        assertEquals(1, a.takeCaptureTarget(requireSameRevision = false)?.start)
    }

    @Test fun targetOutsideTheDocumentIsRejectedAtCapture() {
        val a = actions(text = "коротко")
        // Recorded while the buffer was longer; by capture the canonical text has shrunk.
        a.recordUserTarget(UserCaretTarget("doc-1", 3L, 12, 12))
        assertNull(a.takeCaptureTarget())
    }

    @Test fun reversedSelectionIsRejected() {
        val a = actions()
        a.recordUserTarget(UserCaretTarget("doc-1", 3L, 5, 2))
        assertNull(a.takeCaptureTarget())
    }

    @Test fun targetHelpersDescribeRangeAndMembership() {
        val t = UserCaretTarget("doc-1", 3L, 2, 5)
        assertFalse(t.collapsed)
        assertTrue(t.belongsTo("doc-1", 3L))
        assertFalse(t.belongsTo("doc-2", 3L))
        assertFalse(t.belongsTo("doc-1", 4L))
        assertTrue(t.isWithin(5))
        assertFalse(t.isWithin(4))
        assertTrue(UserCaretTarget("doc-1", 3L, 4, 4).collapsed)
    }
}
