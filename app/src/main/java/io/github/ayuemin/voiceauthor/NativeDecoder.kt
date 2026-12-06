package io.github.ayuemin.voiceauthor

import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File

data class DecodeEvent(val partial: String? = null, val finalText: String? = null)

interface PcmDecoder : AutoCloseable {
    fun accept(bytes: ByteArray, count: Int): DecodeEvent
    fun flushSegment(): String
    fun finish(): String
}

/** Stateful PCM decoder; no network path and no fabricated transcript. */
class NativeDecoder(modelDirectory: File, words: Boolean = false) : PcmDecoder {
    private val model: Model
    private val recognizer: Recognizer
    private var finished = false
    init {
        org.vosk.LibVosk.vosk_set_log_level(-1)
        model = Model(modelDirectory.absolutePath)
        recognizer = try { Recognizer(model, 16000f).also { it.setWords(words); it.setPartialWords(words) } }
        catch (error: Throwable) { model.close(); throw error }
    }
    override fun accept(bytes: ByteArray, count: Int): DecodeEvent {
        check(!finished)
        require(count in 0..bytes.size && count % 2 == 0)
        return if (recognizer.acceptWaveForm(bytes, count)) DecodeEvent(finalText = JSONObject(recognizer.result).optString("text"))
        else DecodeEvent(partial = JSONObject(recognizer.partialResult).optString("partial"))
    }
    override fun flushSegment(): String {
        check(!finished)
        val text = JSONObject(recognizer.finalResult).optString("text")
        recognizer.reset()
        return text
    }

    override fun finish(): String {
        if (finished) return ""
        finished = true
        return JSONObject(recognizer.finalResult).optString("text")
    }
    override fun close() { try { recognizer.close() } finally { model.close() } }
}
