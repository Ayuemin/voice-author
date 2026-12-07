package io.github.ayuemin.voiceauthor

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * Integration contract for rebuild attempts inside the single notebook snapshot: stable ids and
 * order, strict ownership, exact previews/statuses/questions, optional backward-compatible field,
 * and fail-closed handling of a damaged attempt list.
 */
@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class NotebookRebuildStoreTest {

    private val fingerprint = NotebookStore.providerFingerprint("https://api.example.test/v1", "model-a")
    private val original = "  Первый абзац.  \r\n\nВторой.\t\n"
    private val candidate = "Черновик  \n\n"

    private fun tempStore(): Pair<File, NotebookStore> {
        val root = Files.createTempDirectory("notebook-rebuild-test").toFile()
        return root to NotebookStore(root)
    }

    private fun attempt(
        id: String = "attempt-1",
        notebookId: String = "book-1",
        previous: RebuildAttempt? = null,
        clarification: String? = null,
    ) = RebuildAttempt.create(
        id = id,
        notebookId = notebookId,
        baselineRevision = 4,
        original = original,
        previous = previous,
        clarification = clarification,
    )

    private fun question(id: String = "q-1", attemptId: String = "attempt-1") =
        RebuildQuestion(
            id = id,
            attemptId = attemptId,
            text = "Оставить 4000 или 4 000?\n",
            entity = "4000",
            status = RebuildQuestionStatus.Deferred,
            visible = false,
        )

    @Test fun attemptsRoundTripWithStableIdsAndOrder() {
        val (root, store) = tempStore()
        try {
            val book = Notebook("book-1", "Документ").apply {
                document.appendSpeech("event-1", "Первый абзац.")
                checkpoint("Пауза")
                check(enqueueOutbox("op-1", null, revision, "Фраза", OutboxKind.DICTATION, fingerprint))
            }
            val first = attempt().withCandidate(candidate).apply(original)
                .let { (it as RebuildApplyResult.Applied).attempt }
                .withQuestions(listOf(question()))
            val second = attempt(
                id = "attempt-2",
                previous = first,
                clarification = "  сохранить 4000  ",
            ).withCandidate("Другой вариант")
            assertTrue(book.addRebuildAttempt(first))
            assertTrue(book.addRebuildAttempt(second))
            store.save(book)

            val loaded = store.load("book-1")
            assertEquals(listOf("attempt-1", "attempt-2"), loaded.rebuildAttempts.map { it.id })
            assertEquals(first, loaded.rebuildAttempts[0])
            assertEquals(RebuildStatus.Applied, loaded.rebuildAttempts[0].status)
            assertEquals(candidate, loaded.rebuildAttempts[0].appliedText)
            assertEquals(RebuildQuestionStatus.Deferred, loaded.rebuildAttempts[0].questions.single().status)
            assertFalse(loaded.rebuildAttempts[0].questions.single().visible)
            assertEquals("attempt-1", loaded.rebuildAttempts[1].previousAttemptId)
            assertEquals("  сохранить 4000  ", loaded.rebuildAttempts[1].clarification)
            // Existing outbox, history and draft survive the same snapshot.
            assertEquals("op-1", loaded.nextOutboxOperation("book-1", fingerprint)?.id)
            assertEquals(1, loaded.history.size)
            assertEquals(book.document.text, loaded.document.text)
            assertEquals("attempt-2", loaded.rebuildAttempt("attempt-2")?.id)
        } finally { root.deleteRecursively() }
    }

    @Test fun snapshotsWithoutAttemptsStayReadable() {
        val (root, store) = tempStore()
        try {
            val book = Notebook("plain", "Документ").apply { document.appendSpeech("e-1", "Текст") }
            val v2 = JSONObject(NotebookStore.encode(book))
            assertFalse(v2.has("rebuildAttempts"))
            File(root, "plain.json").writeText(v2.toString())
            assertTrue(store.load("plain").rebuildAttempts.isEmpty())

            val v1 = JSONObject(NotebookStore.encode(book)).apply {
                put("schemaVersion", 1)
                remove("outbox")
            }
            File(root, "legacy.json").writeText(v1.toString())
            val loaded = store.load("legacy")
            assertTrue(loaded.rebuildAttempts.isEmpty())
            assertEquals("Текст", loaded.document.text)
        } finally { root.deleteRecursively() }
    }

    @Test fun replaceKeepsPositionAndRemoveRejectsReferencedAttempts() {
        val (root, store) = tempStore()
        try {
            val book = Notebook("book-1", "Документ")
            val first = attempt().withCandidate(candidate)
            val orphanFollow = RebuildAttempt.create(
                id = "attempt-2", notebookId = "book-1", baselineRevision = 4,
                original = original, previous = first, clarification = "уточнение",
            )
            assertFalse(book.addRebuildAttempt(orphanFollow)) // previous is not stored yet
            assertTrue(book.addRebuildAttempt(first))
            val follow = RebuildAttempt.create(
                id = "attempt-2", notebookId = "book-1", baselineRevision = 4,
                original = original, previous = first, clarification = "уточнение",
            )
            assertTrue(book.addRebuildAttempt(follow))
            val resolved = first.markFailed("Сеть")
            assertTrue(book.replaceRebuildAttempt(resolved))
            assertEquals("attempt-1", book.rebuildAttempts.first().id)
            assertEquals(RebuildStatus.Failed, book.rebuildAttempts.first().status)
            assertFalse(book.removeRebuildAttempt("attempt-1"))
            assertTrue(book.removeRebuildAttempt("attempt-2"))
            assertTrue(book.removeRebuildAttempt("attempt-1"))
            assertFalse(book.removeRebuildAttempt("attempt-1"))
            store.save(book)
            assertTrue(store.load("book-1").rebuildAttempts.isEmpty())
        } finally { root.deleteRecursively() }
    }

    @Test fun foreignNotebookAndDuplicateIdsAreRejectedInMemory() {
        val book = Notebook("book-1", "Документ")
        assertFalse(book.addRebuildAttempt(attempt(notebookId = "other")))
        assertTrue(book.addRebuildAttempt(attempt()))
        assertFalse(book.addRebuildAttempt(attempt()))
        val duplicateQuestions = attempt(id = "attempt-2").withQuestions(
            listOf(question("q-1", "attempt-2"), question("q-1", "attempt-2"))
        )
        assertFalse(book.addRebuildAttempt(duplicateQuestions))
        val foreignQuestion = RebuildAttempt(
            id = "attempt-3",
            notebookId = "book-1",
            baselineRevision = 4,
            original = original,
            questions = listOf(question("q-3", "attempt-1")),
        )
        assertFalse(book.addRebuildAttempt(foreignQuestion))
        assertEquals(listOf("attempt-1"), book.rebuildAttempts.map { it.id })
    }

    @Test fun foreignAttemptInFileFailsClosedAndIsNotOverwritten() {
        val (root, _) = tempStore()
        try {
            val json = JSONObject(NotebookStore.encode(Notebook("owner", "Документ"))).apply {
                put("rebuildAttempts", org.json.JSONArray().put(
                    JSONObject(RebuildJson.encode(attempt(notebookId = "someone-else")))
                ))
            }
            val file = File(root, "owner.json")
            file.writeText(json.toString())
            assertThrows(NotebookCorruptionException::class.java) { NotebookStore(root).load("owner") }
            assertEquals(json.toString(), file.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun duplicateOrDanglingReferencesInFileAreCorruption() {
        val (root, _) = tempStore()
        try {
            val duplicate = JSONObject(NotebookStore.encode(Notebook("dupes", "Документ"))).apply {
                put("rebuildAttempts", org.json.JSONArray().apply {
                    put(JSONObject(RebuildJson.encode(attempt(notebookId = "dupes"))))
                    put(JSONObject(RebuildJson.encode(attempt(notebookId = "dupes"))))
                })
            }
            File(root, "dupes.json").writeText(duplicate.toString())
            assertThrows(NotebookCorruptionException::class.java) { NotebookStore(root).load("dupes") }

            val follow = RebuildAttempt.create(
                id = "attempt-9", notebookId = "dangling", baselineRevision = 0,
                original = "x", previous = RebuildAttempt.create(
                    id = "attempt-8", notebookId = "dangling", baselineRevision = 0, original = "x",
                ).withCandidate("y"),
                clarification = "z",
            )
            val broken = JSONObject(NotebookStore.encode(Notebook("dangling", "Документ"))).apply {
                put("rebuildAttempts", org.json.JSONArray().put(
                    JSONObject(RebuildJson.encode(follow)).put("previousAttemptId", "missing")
                ))
            }
            File(root, "dangling.json").writeText(broken.toString())
            assertThrows(NotebookCorruptionException::class.java) { NotebookStore(root).load("dangling") }
        } finally { root.deleteRecursively() }
    }

    @Test fun damagedAttemptFailsClosedAndLeavesFileUntouched() {
        val (root, _) = tempStore()
        try {
            val json = JSONObject(NotebookStore.encode(Notebook("damaged", "Документ"))).apply {
                put("rebuildAttempts", org.json.JSONArray().put(JSONObject().put("id", "attempt-1")))
            }
            val file = File(root, "damaged.json")
            file.writeText(json.toString())
            assertThrows(NotebookCorruptionException::class.java) { NotebookStore(root).load("damaged") }
            assertEquals(json.toString(), file.readText())

            val foreignQuestion = JSONObject(NotebookStore.encode(Notebook("questions", "Документ"))).apply {
                // Start from an attempt that can be encoded, then break the question ownership in
                // the JSON so the loader — not the encoder — is what rejects it.
                val owned = JSONObject(RebuildJson.encode(
                    RebuildAttempt(
                        id = "attempt-1", notebookId = "questions", baselineRevision = 4,
                        original = original, questions = listOf(question("q-1", "attempt-1")),
                    )
                ))
                owned.getJSONArray("questions").getJSONObject(0).put("attemptId", "attempt-2")
                put("rebuildAttempts", org.json.JSONArray().put(owned))
            }
            val questionFile = File(root, "questions.json")
            questionFile.writeText(foreignQuestion.toString())
            assertThrows(NotebookCorruptionException::class.java) { NotebookStore(root).load("questions") }
            assertEquals(foreignQuestion.toString(), questionFile.readText())
        } finally { root.deleteRecursively() }
    }
}
