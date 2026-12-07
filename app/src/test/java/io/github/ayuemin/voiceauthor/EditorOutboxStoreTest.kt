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
 * Storage-level contract for the embedded outbox: one AtomicFile snapshot holds the document text
 * and its operations, v1 migrates without loss, corruption fails closed and a provider change
 * cannot silently auto-send queued speech.
 */
@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class EditorOutboxStoreTest {

    private val fingerprint = NotebookStore.providerFingerprint("https://api.example.test/v1", "model-a")
    private val otherFingerprint = NotebookStore.providerFingerprint("https://api.example.test/v1", "model-b")

    private fun tempStore(): Pair<File, NotebookStore> {
        val root = Files.createTempDirectory("outbox-store-test").toFile()
        return root to NotebookStore(root)
    }

    private fun bookWithOutbox(id: String = "doc-1"): Notebook =
        Notebook(id, "Синтетический документ").apply {
            document.appendSpeech("event-1", "Первое предложение.")
            checkpoint("Пауза")
            requestState = "idle"
            check(enqueueOutbox("op-1", null, revision, "Первая фраза", OutboxKind.DICTATION, fingerprint))
            check(enqueueOutbox("op-2", null, revision, "Вторая фраза", OutboxKind.DICTATION, fingerprint))
        }

    @Test fun textAndOutboxRoundTripInOneSnapshot() {
        val (root, store) = tempStore()
        try {
            val book = bookWithOutbox()
            book.outbox = book.outbox.markSending("op-1")
            store.commit(book)
            val loaded = store.load(book.id)
            assertEquals(book.document.text, loaded.document.text)
            assertEquals(2, loaded.outbox.operations.size)
            assertEquals(listOf("op-1", "op-2"), loaded.outbox.pending(book.id).map { it.id })
            assertEquals(fingerprint, loaded.outboxProviderFingerprint("op-1"))
            assertEquals(fingerprint, loaded.outboxProviderFingerprint("op-2"))
            // A second load after re-save preserves the recovered state exactly.
            store.save(loaded)
            assertEquals(store.load(book.id).outbox, loaded.outbox)
        } finally { root.deleteRecursively() }
    }

    @Test fun sendingIsRecoveredAsUnknownAndNeverAutoSent() {
        val (root, store) = tempStore()
        try {
            val book = bookWithOutbox().apply { outbox = outbox.markSending("op-1") }
            store.save(book)
            val loaded = store.load(book.id)
            assertEquals(OutboxState.UNKNOWN, loaded.outbox.operations.first { it.id == "op-1" }.state)
            assertNull(loaded.nextOutboxOperation(book.id, fingerprint))
            // An UNKNOWN head is never offered for confirmation either; only a manual retry revives it.
            assertNull(loaded.outboxAwaitingProviderConfirmation(book.id, fingerprint))
            // Manual retry is the only way back and it keeps the provider binding under the new id.
            assertTrue(loaded.retryOutbox("op-1", "op-1-retry", fingerprint))
            assertNull(loaded.outboxProviderFingerprint("op-1"))
            assertEquals("op-1-retry", loaded.nextOutboxOperation(book.id, fingerprint)?.id)
        } finally { root.deleteRecursively() }
    }

    @Test fun v1WithoutEventsArrayStillMigrates() {
        val (root, store) = tempStore()
        try {
            val json = JSONObject(NotebookStore.encode(Notebook("noevents", "Документ"))).apply {
                put("schemaVersion", 1)
                remove("outbox")
                remove("events")
            }
            File(root, "noevents.json").writeText(json.toString())
            val loaded = store.load("noevents")
            assertTrue(loaded.document.events.isEmpty())
            assertTrue(loaded.outbox.operations.isEmpty())
        } finally { root.deleteRecursively() }
    }

    @Test fun v1MigratesPreservingHistoryAudioAndSuggestionsWithoutOutbox() {
        val (root, store) = tempStore()
        try {
            val book = Notebook("legacy", "Старый документ").apply {
                document.appendSpeech("legacy-event", "Старый текст")
                document.segments += Segment(id = "audio-seg", text = "\nАудио", origin = "speech", audio = "take-1.wav#0#900")
                checkpoint("Старая версия")
                suggestions += TextSuggestion("audio-seg", 0, 4, "Аудио", "Аудиозапись", "Проверить", "stt", revision)
                requestState = "interrupted"
            }
            val v2 = JSONObject(NotebookStore.encode(book))
            val v1 = JSONObject(v2.toString()).apply {
                put("schemaVersion", 1)
                remove("outbox")
                remove("outboxFingerprints")
            }
            File(root, "legacy.json").writeText(v1.toString())

            val loaded = store.load("legacy")
            assertEquals("Старый текст\nАудио", loaded.document.text)
            assertEquals(1, loaded.history.size)
            assertEquals("Старый текст\nАудио", loaded.history.single().segments.joinToString("") { it.text })
            assertEquals("take-1.wav#0#900", loaded.document.segments.first { it.id == "audio-seg" }.audio)
            assertEquals(book.suggestions, loaded.suggestions)
            assertTrue(loaded.suggestions.single().revision == book.suggestions.single().revision)
            assertEquals("interrupted", loaded.requestState)
            assertTrue(loaded.outbox.operations.isEmpty())
            assertTrue(loaded.outboxFingerprints.isEmpty())

            // The next save upgrades the file to v2 and keeps every field.
            store.save(loaded)
            assertEquals(2, JSONObject(File(root, "legacy.json").readText()).getInt("schemaVersion"))
            val upgraded = store.load("legacy")
            assertEquals(loaded.document.text, upgraded.document.text)
            assertEquals(loaded.history.size, upgraded.history.size)
            assertEquals(loaded.suggestions, upgraded.suggestions)
        } finally { root.deleteRecursively() }
    }

    @Test fun missingOutboxInV2IsCorruptionNotAnEmptyQueue() {
        val (root, _) = tempStore()
        try {
            val json = JSONObject(NotebookStore.encode(Notebook("broken", "Документ"))).apply {
                remove("outbox")
            }
            val file = File(root, "broken.json")
            file.writeText(json.toString())
            val failure = assertThrows(NotebookCorruptionException::class.java) { NotebookStore(root).load("broken") }
            assertTrue(failure.message!!.contains("очеред"))
            assertEquals(json.toString(), file.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun damagedJsonFailsClosedAndIsNotOverwritten() {
        val (root, _) = tempStore()
        try {
            val file = File(root, "damaged.json")
            val damaged = "{not json"
            file.writeText(damaged)
            assertThrows(NotebookCorruptionException::class.java) { NotebookStore(root).load("damaged") }
            assertEquals(damaged, file.readText())
            // all() surfaces the failure instead of silently dropping the document.
            assertThrows(NotebookCorruptionException::class.java) { NotebookStore(root).all() }
        } finally { root.deleteRecursively() }
    }

    @Test fun duplicateOperationIdsOrSequencesAreRejected() {
        val (root, _) = tempStore()
        try {
            val book = bookWithOutbox("dupes")
            val json = JSONObject(NotebookStore.encode(book))
            val operations = json.getJSONObject("outbox").getJSONArray("operations")
            operations.getJSONObject(1).put("id", "op-1")
            File(root, "dupes.json").writeText(json.toString())
            assertThrows(NotebookCorruptionException::class.java) { NotebookStore(root).load("dupes") }

            val sequenced = JSONObject(NotebookStore.encode(book))
            val seqOps = sequenced.getJSONObject("outbox").getJSONArray("operations")
            seqOps.getJSONObject(1).put("sequence", seqOps.getJSONObject(0).getLong("sequence"))
            File(root, "dupes.json").writeText(sequenced.toString())
            assertThrows(NotebookCorruptionException::class.java) { NotebookStore(root).load("dupes") }

            val negative = JSONObject(NotebookStore.encode(book))
            negative.getJSONObject("outbox").getJSONArray("operations")
                .getJSONObject(0).put("sequence", -1)
            File(root, "dupes.json").writeText(negative.toString())
            assertThrows(NotebookCorruptionException::class.java) { NotebookStore(root).load("dupes") }
        } finally { root.deleteRecursively() }
    }

    @Test fun operationOfAnotherDocumentIsCorruption() {
        val (root, _) = tempStore()
        try {
            val json = JSONObject(NotebookStore.encode(bookWithOutbox("owner")))
            json.getJSONObject("outbox").getJSONArray("operations")
                .getJSONObject(0).put("documentId", "someone-else")
            File(root, "owner.json").writeText(json.toString())
            assertThrows(NotebookCorruptionException::class.java) { NotebookStore(root).load("owner") }
        } finally { root.deleteRecursively() }
    }

    @Test fun unsupportedSchemaVersionIsRejected() {
        val (root, _) = tempStore()
        try {
            val json = JSONObject(NotebookStore.encode(Notebook("future", "Будущее"))).apply { put("schemaVersion", 99) }
            File(root, "future.json").writeText(json.toString())
            val failure = assertThrows(UnsupportedNotebookVersionException::class.java) { NotebookStore(root).load("future") }
            assertEquals(99, failure.version)
        } finally { root.deleteRecursively() }
    }

    @Test fun providerChangeBlocksAutoSendUntilExplicitConfirmation() {
        val (root, store) = tempStore()
        try {
            val book = bookWithOutbox("gated")
            store.save(book)
            val loaded = store.load("gated")
            assertEquals("op-1", loaded.nextOutboxOperation("gated", fingerprint)?.id)
            assertNull(loaded.nextOutboxOperation("gated", otherFingerprint))
            assertEquals("op-1", loaded.outboxAwaitingProviderConfirmation("gated", otherFingerprint)?.id)
            assertNull(loaded.outboxAwaitingProviderConfirmation("gated", fingerprint))

            // Only an explicit bind / queue move makes the old queue sendable to the new provider.
            assertEquals(listOf("op-1", "op-2"), loaded.bindAllOutboxProviders(otherFingerprint))
            assertEquals("op-1", loaded.nextOutboxOperation("gated", otherFingerprint)?.id)
            assertNull(loaded.nextOutboxOperation("gated", fingerprint))

            // Resolving the applied operation removes its binding too.
            loaded.resolveOutbox("op-1")
            assertNull(loaded.outboxProviderFingerprint("op-1"))
            store.save(loaded)
            val reloaded = store.load("gated")
            assertNull(reloaded.outboxProviderFingerprint("op-1"))
            assertEquals(otherFingerprint, reloaded.outboxProviderFingerprint("op-2"))
        } finally { root.deleteRecursively() }
    }

    @Test fun unboundOperationIsNeverAutoSent() {
        val (root, store) = tempStore()
        try {
            val book = Notebook("unbound", "Документ").apply {
                // Direct domain assignment bypasses the convenience API on purpose.
                outbox = outbox.enqueue("op-1", id, null, revision, "Фраза", OutboxKind.DICTATION)!!
                check(enqueueOutbox("op-2", null, revision, "Вторая", OutboxKind.DICTATION, fingerprint))
            }
            store.save(book)
            val loaded = store.load("unbound")
            // The head is QUEUED but unbound: it blocks the document and is not sent.
            assertNull(loaded.nextOutboxOperation("unbound", fingerprint))
            assertEquals("op-1", loaded.outboxAwaitingProviderConfirmation("unbound", fingerprint)?.id)
            assertTrue(loaded.bindOutboxProvider("op-1", fingerprint))
            assertEquals("op-1", loaded.nextOutboxOperation("unbound", fingerprint)?.id)
            assertFalse(loaded.bindOutboxProvider("missing", fingerprint))
        } finally { root.deleteRecursively() }
    }

    @Test fun appliedTextAndRemovalBecomeDurableTogether() {
        val (root, store) = tempStore()
        try {
            val book = bookWithOutbox("atomic")
            val pending = book.nextOutboxOperation("atomic", fingerprint)!!
            // The single writer applies the received text...
            book.document.appendSpeech("event-applied", pending.text)
            // ...and removes the operation in the same in-memory snapshot.
            book.resolveOutbox(pending.id)
            assertEquals("op-2", book.nextOutboxOperation("atomic", fingerprint)?.id)
            store.save(book)
            val loaded = store.load("atomic")
            assertTrue(loaded.document.text.contains("Первая фраза"))
            assertNull(loaded.outbox.operations.firstOrNull { it.id == "op-1" })
            assertEquals(listOf("op-2"), loaded.outbox.operations.map { it.id })
        } finally { root.deleteRecursively() }
    }

    @Test fun staleFingerprintEntriesArePrunedOnLoad() {
        val (root, _) = tempStore()
        try {
            val book = bookWithOutbox("pruned")
            val json = JSONObject(NotebookStore.encode(book))
            json.getJSONObject("outboxFingerprints").put("ghost", fingerprint)
            File(root, "pruned.json").writeText(json.toString())
            val loaded = NotebookStore(root).load("pruned")
            assertNull(loaded.outboxProviderFingerprint("ghost"))
            assertEquals(fingerprint, loaded.outboxProviderFingerprint("op-1"))
            // Re-encoding drops the stale key as well.
            val reencoded = JSONObject(NotebookStore.encode(loaded))
            assertFalse(reencoded.getJSONObject("outboxFingerprints").has("ghost"))
        } finally { root.deleteRecursively() }
    }

    @Test fun fingerprintIgnoresSurroundingWhitespaceButDistinguishesModel() {
        assertEquals(fingerprint, NotebookStore.providerFingerprint(" https://api.example.test/v1 ", " model-a "))
        assertNotEquals(fingerprint, otherFingerprint)
        assertEquals("", NotebookStore.providerFingerprint("", "model-a"))
        assertEquals("", NotebookStore.providerFingerprint("https://api.example.test/v1", "  "))
        assertFalse(fingerprint.contains("model-a"))
        assertFalse(fingerprint.contains("api.example.test"))
    }
}
