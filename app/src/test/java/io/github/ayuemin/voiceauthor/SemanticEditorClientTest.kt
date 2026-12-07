package io.github.ayuemin.voiceauthor

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class SemanticEditorClientTest {
    private val context = EditorContext(
        systemInstructions = "Пиши от первого лица.",
        styleProfile = "# Мой стиль\n- короткие фразы",
        knowledge = listOf("Первый источник", "Второй источник"),
    )

    private fun client(server: MockWebServer) =
        SemanticEditorClient(OkHttpClient(), allowLoopbackHttpForTests = true) to
            EditorSettings(server.url("/v1").toString(), "test-model", "synthetic-secret")

    /** Answers every request by echoing the real requestId/baseRevision and [craft] fields. */
    private fun echo(server: MockWebServer, usage: JSONObject? = null, craft: (JSONObject) -> JSONObject) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                // Clone the recorded body: reading it here would empty the buffer that
                // `takeRequest()` later exposes to the assertions.
                val user = JSONObject(JSONObject(request.body.clone().readUtf8()).getJSONArray("messages").getJSONObject(1).getString("content"))
                val answer = JSONObject()
                    .put("schemaVersion", 1)
                    .put("requestId", user.getString("requestId"))
                    .put("baseRevision", user.getLong("baseRevision"))
                val extra = craft(answer)
                extra.keys().forEach { key -> answer.put(key, extra.get(key)) }
                val choice = JSONObject().put("message", JSONObject().put("content", answer.toString())).put("finish_reason", "stop")
                val body = JSONObject().put("choices", JSONArray().put(choice))
                if (usage != null) body.put("usage", usage)
                return MockResponse().setBody(body.toString())
            }
        }
    }

    private fun lastMessages(server: MockWebServer): Pair<String, JSONObject> {
        val recorded = server.takeRequest()
        val messages = JSONObject(recorded.body.readUtf8()).getJSONArray("messages")
        return messages.getJSONObject(0).getString("content") to
            JSONObject(messages.getJSONObject(1).getString("content"))
    }

    @Test fun voiceEditSendsExplicitTargetAndReportsRealUsage() {
        MockWebServer().use { server ->
            echo(server, JSONObject("""{"prompt_tokens":120,"completion_tokens":12,"total_tokens":132,"prompt_tokens_details":{"cached_tokens":64}}""")) {
                JSONObject().put("replacement", "Прога толковая и быстрая.").put("reason", "короче")
            }
            val article = "Прога толковая и быстрая, но сырая."
            val target = EditorTarget(0, 14, article.substring(0, 14))
            val (editor, settings) = client(server)
            val result = editor.editVoice(settings, context, VoiceEditRequest(article, 3, target, "короче"))
            assertEquals("Прога толковая и быстрая.", result.replacement)
            assertEquals(3L, result.baseRevision)
            assertFalse(result.requestId.isBlank())
            assertEquals(120L, result.usage.promptTokens)
            assertEquals(12L, result.usage.completionTokens)
            assertEquals(132L, result.usage.totalTokens)
            assertEquals(64L, result.usage.cachedPromptTokens)
            val (_, user) = lastMessages(server)
            assertEquals(0, user.getJSONObject("target").getInt("start"))
            assertEquals(14, user.getJSONObject("target").getInt("end"))
            assertEquals("voice_edit", user.getString("action"))
        }
    }

    @Test fun foreignRequestIdIsRejected() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody(completion(
                """{"schemaVersion":1,"requestId":"foreign","baseRevision":0,"replacement":"Ок","reason":"ok"}"""
            )))
            val (editor, settings) = client(server)
            assertThrows(IllegalArgumentException::class.java) {
                editor.editVoice(settings, context, VoiceEditRequest("Текст.", 0, EditorTarget(0, 5, "Текст"), "исправь"))
            }
        }
    }

    @Test fun stablePrefixComesBeforeFreshArticle() {
        MockWebServer().use { server ->
            echo(server) { JSONObject().put("text", "Статья") }
            val (editor, settings) = client(server)
            editor.cleanup(settings, context, CleanupRequest("Статья целиком.", 1, "Статья"))
            val received = server.takeRequest()
            assertEquals("/v1/chat/completions", received.path)
            assertEquals("Bearer synthetic-secret", received.getHeader("Authorization"))
            val body = received.body.readUtf8()
            assertFalse(body.contains("synthetic-secret"))
            val messages = JSONObject(body).getJSONArray("messages")
            val system = messages.getJSONObject(0).getString("content")
            assertTrue(system.indexOf("Авторские указания") < system.indexOf("Мой стиль"))
            assertTrue(system.indexOf("Мой стиль") < system.indexOf("База знаний"))
            assertTrue(system.indexOf("Первый источник") < system.indexOf("Второй источник"))
            val user = JSONObject(messages.getJSONObject(1).getString("content"))
            assertEquals("cleanup", user.getString("action"))
            assertEquals("Статья целиком.", user.getString("article"))
            assertEquals("Статья", user.getString("fragment"))
            assertFalse(user.getString("requestId").isBlank())
        }
    }

    @Test fun emptyKnowledgeOmitsSection() {
        MockWebServer().use { server ->
            echo(server) { JSONObject().put("text", "Текст") }
            val (editor, settings) = client(server)
            editor.cleanup(settings, EditorContext(knowledge = listOf("", "  ")), CleanupRequest("Текст", 0, "Текст"))
            val (system, _) = lastMessages(server)
            assertFalse(system.contains("База знаний"))
        }
    }

    @Test fun rebuildReturnsExactCandidateAndDeduplicatesQuestions() {
        MockWebServer().use { server ->
            echo(server) {
                JSONObject().put("text", "Новый текст 5.").put("questions", JSONArray()
                    .put(JSONObject().put("text", "Оставить деталь?").put("entity", "деталь"))
                    .put(JSONObject().put("text", "оставить деталь?").put("entity", JSONObject.NULL)))
            }
            val (editor, settings) = client(server)
            val result = editor.rebuild(settings, context, RebuildRequest("Старый текст 5.", 2, "Вариант 1", "короче"))
            assertEquals("Новый текст 5.", result.candidate)
            assertEquals(1, result.questions.size)
            assertEquals("деталь", result.questions.single().entity)
            val (_, user) = lastMessages(server)
            assertEquals("Вариант 1", user.getString("previousVariant"))
            assertEquals("короче", user.getString("clarification"))
        }
    }

    @Test fun rebuildRejectsNewNumbers() {
        MockWebServer().use { server ->
            echo(server) { JSONObject().put("text", "Стало 7 штук.").put("questions", JSONArray()) }
            val (editor, settings) = client(server)
            assertThrows(IllegalArgumentException::class.java) {
                editor.rebuild(settings, context, RebuildRequest("Было 5 штук.", 0))
            }
        }
    }

    @Test fun questionReturnsOnlyQuotesPresentInArticle() {
        MockWebServer().use { server ->
            echo(server) {
                JSONObject().put("answer", "Да, упомянуто.").put("quotes", JSONArray().put("Было 5 штук"))
            }
            val (editor, settings) = client(server)
            val answer = editor.ask(settings, context,
                EditorQuestionRequest("Было 5 штук.", 0, "Сколько?", EditorAnchor("Было 5 штук", "штук")))
            assertEquals(listOf("Было 5 штук"), answer.quotes)
        }
    }

    @Test fun fabricatedQuoteIsRejected() {
        MockWebServer().use { server ->
            echo(server) {
                JSONObject().put("answer", "Да.").put("quotes", JSONArray().put("Этого нет в статье"))
            }
            val (editor, settings) = client(server)
            assertThrows(IllegalArgumentException::class.java) {
                editor.ask(settings, context, EditorQuestionRequest("Было 5 штук.", 0, "Сколько?"))
            }
        }
    }

    @Test fun extraResponseFieldIsRejected() {
        MockWebServer().use { server ->
            echo(server) { JSONObject().put("text", "Текст").put("extra", 1) }
            val (editor, settings) = client(server)
            assertThrows(IllegalArgumentException::class.java) {
                editor.cleanup(settings, context, CleanupRequest("Текст", 0, "Текст"))
            }
        }
    }

    @Test fun nonSuccessStatusCarriesOnlyCode() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
            val (editor, settings) = client(server)
            val error = assertThrows(EditorHttpException::class.java) {
                editor.cleanup(settings, context, CleanupRequest("Текст", 0, "Текст"))
            }
            assertEquals(500, error.status)
        }
    }

    @Test fun cancelBeforeStartSendsNothing() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val (editor, settings) = client(server)
            val token = CorrectionCancellation()
            token.cancel()
            assertThrows(CancellationException::class.java) {
                editor.cleanup(settings, context, CleanupRequest("Текст", 0, "Текст"), token)
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun cancelDuringWaitAbortsTheCall() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val (editor, settings) = client(server)
            val token = CorrectionCancellation()
            val canceller = Thread { Thread.sleep(300); token.cancel() }
            val started = System.nanoTime()
            canceller.start()
            assertThrows(CancellationException::class.java) {
                editor.cleanup(settings, context, CleanupRequest("Текст", 0, "Текст"), token)
            }
            canceller.join()
            assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - started) < 10)
        }
    }

    @Test fun plainHttpEndpointIsRefusedWithoutTestFlag() {
        val plain = SemanticEditorClient(OkHttpClient())
        assertThrows(IllegalArgumentException::class.java) {
            plain.cleanup(EditorSettings("http://localhost:1/v1", "m", ""), EditorContext(), CleanupRequest("Текст", 0, "Текст"))
        }
    }

    @Test fun missingUsageStaysUnknownInsteadOfInvented() {
        MockWebServer().use { server ->
            echo(server) { JSONObject().put("text", "Текст") }
            val (editor, settings) = client(server)
            val result = editor.cleanup(settings, context, CleanupRequest("Текст", 0, "Текст"))
            assertNull(result.usage.promptTokens)
            assertNull(result.usage.completionTokens)
            assertNull(result.usage.cachedPromptTokens)
        }
    }

    @Test fun ambiguousTargetAndClarificationWithoutVariantAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            VoiceEditRequest("Прога толковая", 0, EditorTarget(0, 5, "Другой"), "исправь")
        }
        assertThrows(IllegalArgumentException::class.java) {
            RebuildRequest("Текст", 0, clarification = "уточнение")
        }
        assertThrows(IllegalArgumentException::class.java) {
            EditorQuestionRequest("Текст", 0, "Что?", EditorAnchor("Нет такой цитаты"))
        }
    }

    private fun completion(content: String): String =
        JSONObject().put("choices", JSONArray().put(
            JSONObject().put("message", JSONObject().put("content", content)).put("finish_reason", "stop")
        )).toString()
}
