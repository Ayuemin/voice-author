package io.github.ayuemin.voiceauthor

import okhttp3.OkHttpClient
import java.util.UUID

data class CorrectionSettings(val baseUrl: String, val model: String, val key: String, val timeoutSeconds: Int = 60, val userPrompt: String = "")
data class CorrectionRequest(val targets: List<Segment>, val requestId: String = UUID.randomUUID().toString(), val baseRevision: Long = 0, val context: String = "")
data class TextSuggestion(val segmentId: String, val start: Int, val end: Int, val original: String, val replacement: String, val reason: String, val category: String, val revision: Long)
data class CorrectionResult(val edits: Map<String, String>, val suggestions: List<TextSuggestion>)
class CorrectionClient(private val client: OkHttpClient = OkHttpClient(), private val allowLoopbackHttpForTests: Boolean = false) {
    fun correct(settings: CorrectionSettings, request: CorrectionRequest): CorrectionResult = CorrectionResult(emptyMap(), emptyList())
    fun cancel() { }
}
