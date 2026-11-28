package io.github.ayuemin.voiceauthor

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class CorrectionFailureTest {
    @Test fun httpFailuresAndMalformedResponsesLeaveCanonicalTextUntouched() {
        val failures = listOf(MockResponse().setResponseCode(401), MockResponse().setResponseCode(429), MockResponse().setResponseCode(500), MockResponse().setBody("not-json"), MockResponse().setBody("{}"), MockResponse().setBody(""))
        for (failure in failures) MockWebServer().use { server ->
            server.enqueue(failure)
            val d = Document().apply { appendSpeech("1", "Получился такой сплошняковый текст 1,33 га") }
            val before = d.text
            assertThrows(Exception::class.java) {
                CorrectionClient(allowLoopbackHttpForTests = true).correct(CorrectionSettings(server.url("/v1").toString(), "fake", "test"), CorrectionRequest(d.correctionSnapshot()))
            }
            assertEquals(before, d.text)
            assertEquals(1, d.correctionSnapshot().size)
            assertEquals(1, server.requestCount)
        }
    }
}
