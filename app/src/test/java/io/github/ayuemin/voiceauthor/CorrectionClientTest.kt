package io.github.ayuemin.voiceauthor

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class CorrectionClientTest {
    @Test fun fakeApiReturnsBoundCorrectionWithoutAudioOrSecretsInBody() {
        MockWebServer().use { server ->
            val target = Segment(id = "s1", text = "прога толковая")
            val responseJson = """{"schemaVersion":1,"requestId":"request-1","baseRevision":0,"edits":[{"segmentId":"s1","text":"Прога толковая."}],"suggestions":[]}"""
            val completion = JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject().put("content", responseJson))))
            server.enqueue(MockResponse().setBody(completion.toString()))
            val result = CorrectionClient(allowLoopbackHttpForTests = true).correct(
                CorrectionSettings(server.url("/v1").toString(), "test-model", "synthetic-secret"), CorrectionRequest(listOf(target), "request-1")
            )
            assertEquals("Прога толковая.", result.edits["s1"])
            val received = server.takeRequest()
            assertEquals("/v1/chat/completions", received.path)
            assertEquals("Bearer synthetic-secret", received.getHeader("Authorization"))
            val body = received.body.readUtf8()
            assertFalse(body.contains("synthetic-secret"))
            assertFalse(body.contains("audio"))
            assertTrue(JSONObject(body).getJSONArray("messages").getJSONObject(1).getString("content").contains("s1"))
        }
    }
}
