package io.github.ayuemin.voiceauthor

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class PublicationFolderTest {

    @Test fun persistRejectsMissingOrNonTreeUriWithoutTouchingStorage() {
        val context = RuntimeEnvironment.getApplication()
        val missing = PublicationFolder.persist(context, null)
        assertTrue(missing is PublicationFolder.PersistResult.Failed)
        val notTree = PublicationFolder.persist(context, Uri.parse("content://example/document/1"))
        assertTrue(notTree is PublicationFolder.PersistResult.Failed)
    }

    @Test fun openReportsUnavailableWhenNoFolderChosen() {
        val context = RuntimeEnvironment.getApplication()
        val result = PublicationFolder.open(context, null)
        assertTrue(result is PublicationFolder.OpenResult.Failed)
        val problem = (result as PublicationFolder.OpenResult.Failed).problem
        assertTrue(problem is PublicationFolder.Problem.Unavailable)
        assertFalse(PublicationFolder.hasPersistedAccess(context, Uri.parse("content://x/tree/y")))
    }

    @Test fun articleNameIsSafeAndHasMarkdownExtension() {
        assertEquals("Статья.md", safeArticleFileName(""))
        assertEquals("Статья.md", safeArticleFileName("   ...  "))
        assertEquals("Глава 1.md", safeArticleFileName("Глава 1"))
        assertEquals("Отчёт 2026.md", safeArticleFileName("Отчёт 2026.md"))
        assertEquals("a b c.md", safeArticleFileName("a/b\\c"))
        assertEquals("a b.md", safeArticleFileName("a\nb"))
        assertEquals("safeevil.md", safeArticleFileName("safe\u202Eevil"))
        assertEquals("hidden.md", safeArticleFileName(".hidden"))
        assertFalse(safeArticleFileName("../../etc/passwd").contains('/'))
        assertTrue(safeArticleFileName("x".repeat(500)).length <= 80 + ".md".length)
    }

    @Test fun suffixIsInsertedBeforeExtension() {
        assertEquals("my-style (2).md", suffixedFileName("my-style.md", 2))
        assertEquals("Статья (10).md", suffixedFileName("Статья.md", 10))
        assertEquals("noext (3)", suffixedFileName("noext", 3))
    }

    @Test fun availableNameNeverCollidesCaseInsensitively() {
        assertEquals("my-style.md", availableFileName("my-style.md", emptySet()))
        assertEquals(
            "my-style (2).md",
            availableFileName("my-style.md", setOf("my-style.md"))
        )
        assertEquals(
            "my-style (3).md",
            availableFileName("my-style.md", setOf("my-style.md", "my-style (2).md"))
        )
        // Провайдер может вернуть имя в другом регистре — это всё равно занято.
        assertEquals(
            "Статья (2).md",
            availableFileName("Статья.md", setOf("статья.MD"))
        )
        val all = (2..PublicationFolder.MAX_NAME_ATTEMPTS).map { "a (${it}).md" } + "a.md"
        val exhausted = availableFileName("a.md", all.toSet())
        assertNull(exhausted)
    }
}