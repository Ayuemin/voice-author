package io.github.ayuemin.voiceauthor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DocumentTargetingTest {
    @Test fun explicitInsertionKeepsUntouchedSegmentsAndMarkdown() {
        val d = Document()
        d.edit("## Что меня удивило\n\nПервый абзац.")
        d.appendSpeech("1", "Хвост статьи")
        val before = d.segments.map { it.id }
        d.insertSpeech(d.captureSpeechTarget(0), "2", "Эпиграф.")
        assertEquals("Эпиграф.## Что меня удивило\n\nПервый абзац. Хвост статьи", d.text)
        // The authored heading and both original speech segments survive as the same objects.
        assertTrue(d.segments.map { it.id }.containsAll(before))
        assertEquals(setOf("1", "2"), d.events)
    }

    @Test fun replacementAppliesOnlyToSelectionThenContinuesAtResultingCursor() {
        val d = Document()
        d.edit("Ручной текст. Ещё фраза.")
        val target = d.captureSpeechTarget(0, 12)
        val next = d.insertSpeech(target, "1", "Первый голос")
        assertEquals("Первый голос. Ещё фраза.", d.text)
        // The returned target is collapsed at the new cursor, so the next chunk continues there.
        assertEquals(next.start, next.end)
        assertEquals(12, next.start)
        val after = d.insertSpeech(next, "2", "Второй голос")
        assertEquals("Первый голос Второй голос. Ещё фраза.", d.text)
        assertEquals(25, after.start)
        assertEquals(after.start, after.end)
    }

    @Test fun staleRangeIsRejectedWithoutTouchingTextOrEvents() {
        val d = Document()
        d.appendSpeech("1", "первая мысль")
        val target = d.captureSpeechTarget(d.text.length)
        d.edit("первая ручная мысль")
        val before = d.text
        assertThrows(IllegalArgumentException::class.java) { d.insertSpeech(target, "2", "ещё") }
        assertEquals(before, d.text)
        assertEquals(setOf("1"), d.events)
        // Re-capturing a fresh target lets the same event be committed exactly once.
        d.insertSpeech(d.captureSpeechTarget(d.text.length), "2", "ещё")
        assertEquals("первая ручная мысль ещё", d.text)
        assertEquals(setOf("1", "2"), d.events)
    }

    @Test fun nonIntersectingEditShiftsTheAnchorInsteadOfRejecting() {
        val d = Document()
        d.edit("Раз")
        d.appendSpeech("1", "два")
        d.appendSpeech("2", "три")
        val target = d.captureSpeechTarget(8) // start of "три"
        d.edit("Разок два три")
        d.insertSpeech(target, "3", "Новая")
        assertEquals("Разок два Новая три", d.text)
    }

    @Test fun surrogateBoundaryIsNeverSplit() {
        val d = Document()
        d.edit("a\uD83D\uDE00b")
        assertThrows(IllegalArgumentException::class.java) { d.captureSpeechTarget(2) }
        assertEquals("a\uD83D\uDE00b", d.text)
        d.insertSpeech(d.captureSpeechTarget(1), "1", "x")
        assertEquals("a x\uD83D\uDE00b", d.text)
    }

    @Test fun duplicateOrBlankEventIsIgnoredAndLeavesTheTargetUsable() {
        val d = Document()
        val next = d.insertSpeech(d.captureSpeechTarget(0), "session:1", "Фраза")
        assertEquals(next, d.insertSpeech(next, "session:1", "Фраза"))
        assertEquals("Фраза", d.text)
        assertEquals(next, d.insertSpeech(next, "session:2", "   "))
        assertEquals("Фраза", d.text)
        assertEquals(setOf("session:1"), d.events)
    }

    @Test fun appendedSpeechStillWorksAlongsideTargetedSpeech() {
        val d = Document()
        d.appendSpeech("1", "Первая")
        d.insertSpeech(d.captureSpeechTarget(0), "2", "Нулевая")
        d.appendSpeech("3", "Третья")
        assertEquals("Нулевая Первая Третья", d.text)
        assertEquals(setOf("1", "2", "3"), d.events)
    }
}
