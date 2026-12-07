package io.github.ayuemin.voiceauthor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class AuthorStyleProfileTest {
    private fun edit(
        id: String,
        before: String,
        after: String,
        source: EvidenceSource = EvidenceSource.HUMAN,
        note: String = "",
        undoes: String? = null,
    ) = EditEvidence(id, before, after, source, note, undoes)

    @Test fun repeatedEvidenceIdIsDeduplicated() {
        val profile = AuthorStyleProfile()
        val evidence = edit("e1", "a b", "a c")
        assertTrue(profile.add(evidence))
        assertFalse(profile.add(evidence))
        assertEquals(1, profile.evidence().size)
        assertEquals(1, profile.rules().size)
        assertEquals(StyleConfidence.LOW, profile.rules().single().confidence)
    }

    @Test fun rollbackCancelsOriginalObservation() {
        val profile = AuthorStyleProfile()
        profile.add(edit("e1", "a b", "a c"))
        profile.add(edit("e2", "a c", "a b", undoes = "e1"))
        assertTrue(profile.rules().isEmpty())
        assertEquals(2, profile.evidence().size)
    }

    @Test fun repeatedRollbackDoesNotDoubleCount() {
        val profile = AuthorStyleProfile()
        profile.add(edit("e1", "a b", "a c"))
        assertTrue(profile.add(edit("e2", "a c", "a b", undoes = "e1")))
        assertFalse(profile.add(edit("e2", "a c", "a b", undoes = "e1")))
        assertEquals(2, profile.evidence().size)
        assertTrue(profile.rules().isEmpty())
    }

    @Test fun distinctIdsIncreaseConfidenceAcrossDocuments() {
        val profile = AuthorStyleProfile()
        profile.add(edit("e1", "Первый абзац. Он сказал что это важно", "Первый абзац. Он сказал, что это важно"))
        profile.add(edit("e2", "Второй абзац. Он сказал что это важно", "Второй абзац. Он сказал, что это важно"))
        profile.add(edit("e3", "Третий абзац. Он сказал что это важно", "Третий абзац. Он сказал, что это важно"))
        val punctuation = profile.rules().single { it.before == "сказал" && it.after == "сказал," }
        assertEquals(listOf("e1", "e2", "e3"), punctuation.evidenceIds)
        assertEquals(StyleConfidence.HIGH, punctuation.confidence)
    }

    @Test fun multipleDisjointEditsAreReportedSeparately() {
        val profile = AuthorStyleProfile()
        profile.add(edit("e1", "Альфа бета гамма дельта", "Альфа Бета гамма Дельта"))
        val rules = profile.rules()
        assertEquals(2, rules.size)
        assertTrue(rules.any { it.before == "бета" && it.after == "Бета" })
        assertTrue(rules.any { it.before == "дельта" && it.after == "Дельта" })
        assertEquals(listOf("e1"), rules.flatMap { it.evidenceIds }.distinct())
    }

    @Test fun assistantAndFactEditsDoNotBecomeRules() {
        val profile = AuthorStyleProfile()
        profile.add(edit("e1", "a b", "a c", source = EvidenceSource.ASSISTANT))
        profile.add(edit("e2", "10 км", "12 км", source = EvidenceSource.FACT))
        assertTrue(profile.rules().isEmpty())
        assertEquals(listOf("e1"), profile.observations().map { it.id })
        assertEquals(listOf("e2"), profile.facts().map { it.id })
    }

    @Test fun editAfterPosition4000RoundTrips() {
        val prefix = "Начало статьи. ".repeat(300)
        assertTrue(prefix.length > 4000)
        val before = prefix + "Он сказал что это важно."
        val after = prefix + "Он сказал, что это важно."
        val profile = AuthorStyleProfile()
        profile.add(edit("late", before, after, note = "Правка\nпосле 4000"))
        val restored = AuthorStyleProfile.parse(profile.toMarkdown())
        assertEquals(profile.evidence(), restored.evidence())
        assertEquals(profile.rules(), restored.rules())
        assertEquals(profile.toMarkdown(), restored.toMarkdown())
        val span = changeSpans(before, after).single()
        assertTrue(span.beforeStart > 4000)
        assertEquals("сказал", profile.rules().single().before)
        assertEquals("сказал,", profile.rules().single().after)
    }

    @Test fun confidenceGrowsWithIndependentIdsOnly() {
        val profile = AuthorStyleProfile()
        profile.add(edit("e1", "Альфа бета гамма", "Альфа Бета гамма"))
        assertEquals(StyleConfidence.LOW, profile.rules().single().confidence)
        profile.add(edit("e2", "Дельта бета эпсилон", "Дельта Бета эпсилон"))
        assertEquals(StyleConfidence.MEDIUM, profile.rules().single().confidence)
        assertFalse(profile.add(edit("e2", "Дельта бета эпсилон", "Дельта Бета эпсилон")))
        assertEquals(listOf("e1", "e2"), profile.rules().single().evidenceIds)
        assertEquals(StyleConfidence.MEDIUM, profile.rules().single().confidence)
    }

    @Test fun markdownIsDeterministicAndContainsVersionedData() {
        val profile = AuthorStyleProfile()
        profile.add(edit("b", "раз два", "раз два три"))
        profile.add(edit("a", "четыре пять", "четыре шесть", source = EvidenceSource.ASSISTANT))
        val first = profile.toMarkdown()
        assertEquals(first, profile.toMarkdown())
        assertTrue(first.contains("Версия формата: 1"))
        assertTrue(first.contains("## Правила выбора слов"))
        assertTrue(first.contains("{\"version\":1,\"evidence\":["))
        assertTrue(first.indexOf("\"a\"") < first.indexOf("\"b\""))
        val restored = AuthorStyleProfile.parse(first)
        assertEquals(listOf("a", "b"), restored.evidence().map { it.id })
    }

    @Test fun parseRejectsUnsupportedVersionAndUnknownSource() {
        val profile = AuthorStyleProfile()
        profile.add(edit("e1", "a b", "a c"))
        val markdown = profile.toMarkdown()
        try {
            AuthorStyleProfile.parse(markdown.replace("{\"version\":1", "{\"version\":2"))
            fail("Ожидалась ошибка версии")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("версия"))
        }
        try {
            AuthorStyleProfile.parse(markdown.replace("<!-- voice-author-style:1", "<!-- voice-author-style:2"))
            fail("Ожидалась ошибка версии блока")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("версия"))
        }
        try {
            AuthorStyleProfile.parse(markdown.replace("\"HUMAN\"", "\"MODEL\""))
            fail("Ожидалась ошибка происхождения")
        } catch (expected: IllegalArgumentException) {
            assertEquals("Неизвестное происхождение правки", expected.message)
        }
    }

    @Test fun blankIdAndEmptyEditAreRejected() {
        try {
            edit(" ", "a", "b")
            fail("Ожидался пустой ID")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("ID"))
        }
        try {
            edit("e1", "same", "same")
            fail("Ожидалось отсутствие изменений")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("изменений"))
        }
    }
}
