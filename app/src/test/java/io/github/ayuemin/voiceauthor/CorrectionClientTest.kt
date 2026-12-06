package io.github.ayuemin.voiceauthor

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class CorrectionClientTest {
    @Test fun delayedResponseIgnoresReadAndCallDeadlinesAndRequestExcludesAudioAndSecrets() {
        MockWebServer().use { server ->
            val target = Segment(id = "s1", text = "прога толковая")
            val responseJson = """{"schemaVersion":1,"requestId":"request-1","baseRevision":0,"edits":[{"segmentId":"s1","text":"Прога толковая."}],"suggestions":[]}"""
            val completion = JSONObject().put("choices", org.json.JSONArray().put(JSONObject().put("message", JSONObject().put("content", responseJson))))
            // Delays exceed both inherited limits, without slowing the suite by minutes.
            server.enqueue(MockResponse().setHeadersDelay(350, TimeUnit.MILLISECONDS)
                .setBodyDelay(350, TimeUnit.MILLISECONDS).setBody(completion.toString()))
            val shortLimits = OkHttpClient.Builder().readTimeout(100, TimeUnit.MILLISECONDS)
                .callTimeout(100, TimeUnit.MILLISECONDS).build()
            val result = CorrectionClient(shortLimits, allowLoopbackHttpForTests = true).correct(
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
