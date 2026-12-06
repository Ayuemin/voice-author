package io.github.ayuemin.voiceauthor

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.SocketTimeoutException

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class DiagnosticsTest {
    @get:Rule val temp = TemporaryFolder()

    private fun store(name: String = "diagnostics.log", maxEntries: Int = 120, maxBytes: Int = 16 * 1024) =
        DiagnosticsStore(File(temp.root, name), maxEntries, maxBytes)

    @Test fun stagesAndStatusesAreRecordedWithoutPayload() {
        val store = store()
        store.record(DiagnosticStage.REQUEST_BUILD, elapsedMs = 3)
        store.record(DiagnosticStage.HTTP_RESPONSE, DiagnosticCode.HTTP_STATUS, httpStatus = 429, elapsedMs = 120)
        val rendered = store.render()
        assertTrue(rendered.contains("stage=request_build"))
        assertTrue(rendered.contains("stage=http_response"))
        assertTrue(rendered.contains("code=http_status"))
        assertTrue(rendered.contains("http=429"))
        assertTrue(rendered.contains("ms=120"))
        assertEquals(2, store.count())
    }

    /** Redaction by construction: the write path has no free-text parameter at all. */
    @Test fun journalLineContainsOnlyFixedTokensStatusAndDuration() {
        val store = store()
        store.record(DiagnosticStage.TRANSPORT_START, elapsedMs = 0)
        val line = store.render().lines().single()
        val allowed = Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z( stage=[a-z_]+)( code=[a-z_]+)( http=\\d{3})?( ms=\\d+)?$")
        assertTrue("unexpected shape: $line", allowed.matches(line))
        val tokens = DiagnosticStage.entries.map { "stage=${it.token}" } + DiagnosticCode.entries.map { "code=${it.token}" }
        Regex("(stage|code)=[a-z_]+").findAll(line).forEach { match ->
            assertTrue("unexpected token: ${match.value}", match.value in tokens)
        }
    }

    @Test fun httpStatusOutsideValidRangeIsDropped() {
        val store = store()
        store.record(DiagnosticStage.HTTP_RESPONSE, httpStatus = 99_999)
        store.record(DiagnosticStage.HTTP_RESPONSE, httpStatus = -1)
        assertFalse(store.render().contains("http="))
    }

    @Test fun entryCountIsCappedAndOldestAreEvicted() {
        val store = store(maxEntries = 5)
        repeat(20) { index -> store.record(DiagnosticStage.TRANSPORT_START, elapsedMs = index.toLong()) }
        val lines = store.render().lines()
        assertEquals(5, lines.size)
        assertEquals(5, store.count())
        assertTrue(lines.last().endsWith("ms=19"))
        assertFalse(store.render().contains("ms=14"))
    }

    @Test fun byteCapAlsoBoundsTheJournal() {
        val store = store(maxEntries = 10_000, maxBytes = 400)
        repeat(500) { store.record(DiagnosticStage.RESPONSE_PARSE, elapsedMs = 1000) }
        assertTrue(store.render().toByteArray(Charsets.UTF_8).size <= 400)
        assertTrue(store.count() > 0)
    }

    @Test fun journalIsPersistedAndSurvivesReload() {
        val first = store()
        first.record(DiagnosticStage.APPLY, elapsedMs = 7)
        val reloaded = store()
        assertEquals(1, reloaded.count())
        assertTrue(reloaded.render().contains("stage=apply"))
    }

    @Test fun clearRemovesEntriesAndFileContent() {
        val file = File(temp.root, "diagnostics.log")
        val store = store()
        store.record(DiagnosticStage.FINISH)
        store.clear()
        assertEquals(0, store.count())
        assertEquals("", store.render())
        assertEquals("", file.readText())
    }

    @Test fun corruptFileIsIgnoredAndJournalStaysUsable() {
        val file = File(temp.root, "diagnostics.log")
        file.writeText("garbage\nhttps://user:secret@host/v1?key=abc\nstage=nope\n")
        val store = store()
        assertEquals(0, store.count())
        store.record(DiagnosticStage.ERROR, DiagnosticCode.TIMEOUT)
        assertEquals(1, store.count())
    }

    @Test fun classifierMapsTypesNotMessages() {
        assertEquals(DiagnosticCode.TIMEOUT, DiagnosticsClassifier.classify(SocketTimeoutException("Bearer secret-key")))
        assertEquals(DiagnosticCode.HTTP_STATUS, DiagnosticsClassifier.classify(CorrectionHttpException(503)))
        assertEquals(DiagnosticCode.CONFIG, DiagnosticsClassifier.classify(IllegalArgumentException("Нужен HTTPS endpoint")))
        assertEquals(DiagnosticCode.UNKNOWN, DiagnosticsClassifier.classify(RuntimeException("draft text here")))
    }

    @Test fun speechEventsPersistOnlyTypedFields() {
        val journal = store()
        journal.record(SpeechDiagnostic(SpeechDiagnostic.Engine.ANDROID_ON_DEVICE,
            SpeechDiagnostic.Phase.ERROR_SYSTEM_STT, durationMs = 321, errorCode = 7))
        journal.record(SpeechDiagnostic(SpeechDiagnostic.Engine.GIGAAM,
            SpeechDiagnostic.Phase.STOPPED, durationMs = 1200, count = 2))
        val reloaded = store().render()
        assertTrue(reloaded.contains("engine=android_on_device phase=error_system_stt duration_ms=321 android_code=7"))
        assertTrue(reloaded.contains("engine=gigaam phase=stopped duration_ms=1200 count=2"))
    }

    @Test fun queuedWritesCoalesceAndClearCannotResurrectOldEntries() {
        val tasks = ArrayDeque<Runnable>()
        val journal = DiagnosticsStore(File(temp.root, "diagnostics.log"),
            executor = java.util.concurrent.Executor { tasks.addLast(it) })
        journal.record(DiagnosticStage.REQUEST_BUILD)
        journal.clear()
        journal.record(DiagnosticStage.SCHEMA_CHECK)
        assertEquals(1, tasks.size)
        tasks.removeFirst().run()
        assertFalse(store().render().contains("stage=request_build"))
        assertTrue(store().render().contains("stage=schema_check"))
    }

    @Test fun userCanCancelAnUnboundedWait() {
        val journal = store()
        val io = java.util.concurrent.Executors.newSingleThreadExecutor()
        val timeoutUnit = java.util.concurrent.TimeUnit.SECONDS
        try {
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
                val d = Document().apply { appendSpeech("1", "тест") }
                val trace = CorrectionTrace { stage, code, status, elapsed -> journal.record(stage, code, status, elapsed) }
                val cancellation = CorrectionCancellation()
                val settings = CorrectionSettings(server.url("/v1").toString(), "m", "")
                val request = CorrectionRequest(d.correctionSnapshot())
                val client = CorrectionClient(allowLoopbackHttpForTests = true, trace = trace)
                val result = io.submit<Throwable?> { runCatching { client.correct(settings, request, cancellation) }.exceptionOrNull() }
                try {
                    assertEquals("/v1/chat/completions", server.takeRequest(5, timeoutUnit)?.path)
                } finally { cancellation.cancel() }
                assertTrue(result.get(5, timeoutUnit) is java.util.concurrent.CancellationException)
                assertFalse(journal.render().contains("code=timeout"))
                // A cancelled operation must not open another HTTP request.
                assertThrows(java.util.concurrent.CancellationException::class.java) {
                    client.correct(settings, request, cancellation)
                }
                assertEquals(1, server.requestCount)
            }
        } finally { io.shutdownNow() }
    }

    /** End to end: a failing request records a classified stage, never the exception text. */
    @Test fun failedCorrectionRecordsClassifiedFailureWithoutRawMessage() {
        val store = store()
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500).setBody("prompt-and-draft-must-not-leak"))
            val d = Document().apply { appendSpeech("1", "секретный черновик") }
            val trace = CorrectionTrace { stage, code, status, elapsed -> store.record(stage, code, status, elapsed) }
            assertThrows(Exception::class.java) {
                CorrectionClient(allowLoopbackHttpForTests = true, trace = trace)
                    .correct(CorrectionSettings(server.url("/v1").toString(), "m", "test-key"), CorrectionRequest(d.correctionSnapshot()))
            }
        }
        val rendered = store.render()
        assertTrue(rendered.contains("stage=http_response"))
        assertTrue(rendered.contains("http=500"))
        assertFalse(rendered.contains("test-key"))
        assertFalse(rendered.contains("секретный"))
        assertFalse(rendered.contains("prompt-and-draft"))
        assertFalse(rendered.contains("127.0.0.1"))
        assertFalse(rendered.contains("localhost"))
    }
}
