package io.github.ayuemin.voiceauthor

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class NotebookStoreTest {
    @Test fun restartAndRestoreRetainBothVersionsAndProtection() {
        val root = Files.createTempDirectory("notebook-test").toFile()
        try {
            val book = Notebook(title = "Синтетический документ")
            book.document.appendSpeech("1", "Первое")
            book.checkpoint("Пауза")
            book.document.edit("## Ручной заголовок\n" + book.document.text)
            book.checkpoint("Ручная правка")
            val target = book.document.correctionSnapshot().single()
            book.suggestions += TextSuggestion(target.id, 0, target.text.length, target.text, "Второе", "Проверить", "stt", target.revision)
            book.requestState = "processing"
            NotebookStore(root).save(book)
            val loaded = NotebookStore(root).load(book.id)
            assertEquals(book.document.text, loaded.document.text)
            assertEquals(2, loaded.history.size)
            assertEquals(book.suggestions, loaded.suggestions)
            assertEquals("processing", loaded.requestState)
            assertEquals(book.document.correctionSnapshot(), loaded.document.correctionSnapshot())
            loaded.restore(0)
            assertEquals("Первое", loaded.document.text)
            assertEquals(3, loaded.history.size)
            assertTrue(loaded.history[1].segments.joinToString("") { it.text }.contains("Ручной"))
            loaded.document.appendSpeech("1", "Первое")
            assertEquals("Первое", loaded.document.text)
        } finally { root.deleteRecursively() }
    }
}
