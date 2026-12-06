package io.github.ayuemin.voiceauthor

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineStream
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import java.io.File
import kotlin.math.sqrt

/**
 * PCM16 16 kHz decoder for the pinned GigaAM v3 Russian transducer model.
 *
 * Audio is buffered per utterance and decoded with sherpa-onnx's offline
 * NeMo-transducer path. Segments end on a lightweight RMS pause detector or at
 * a hard 15 s cap, so both memory and result latency stay bounded. Only stable
 * (final) text is returned; the tail is flushed by [finish].
 */
class GigaAmDecoder(modelDirectory: File) : PcmDecoder {
    private val recognizer: OfflineRecognizer
    private val buffer = FloatArray(MAX_SEGMENT_SAMPLES + SLACK_SAMPLES)
    private var bufferSize = 0
    private var speechSamples = 0
    private var trailingSilenceSamples = 0
    private var finished = false
    private var released = false

    init {
        require(modelDirectory.isDirectory) { "Каталог модели GigaAM не найден" }
        fun model(name: String): String {
            val file = File(modelDirectory, name)
            require(file.isFile) { "В модели GigaAM нет $name" }
            return file.absolutePath
        }
        val encoder = File(modelDirectory, "encoder.int8.onnx")
            .takeIf { it.isFile }?.absolutePath ?: model("encoder.onnx")
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0f),
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = encoder,
                    decoder = model("decoder.onnx"),
                    joiner = model("joiner.onnx"),
                ),
                tokens = model("tokens.txt"),
                numThreads = minOf(4, Runtime.getRuntime().availableProcessors()),
                debug = false,
                provider = "cpu",
                modelType = "nemo_transducer",
            ),
            decodingMethod = "greedy_search",
        )
        recognizer = OfflineRecognizer(config = config)
    }

    /** Appends PCM16 and returns stable text when a segment ends. */
    override fun accept(bytes: ByteArray, count: Int): DecodeEvent {
        check(!finished)
        require(count in 0..bytes.size && count % 2 == 0)
        if (count == 0) return DecodeEvent()

        val samples = count / 2
        var sumSquares = 0.0
        var index = 0
        while (index < count) {
            val value = ((bytes[index].toInt() and 0xFF) or (bytes[index + 1].toInt() shl 8)).toShort()
            val sample = value / 32768f
            if (bufferSize < buffer.size) buffer[bufferSize++] = sample
            sumSquares += (sample * sample).toDouble()
            index += 2
        }
        val rms = sqrt(sumSquares / samples)
        if (rms > SILENCE_RMS) {
            speechSamples += samples
            trailingSilenceSamples = 0
        } else {
            trailingSilenceSamples += samples
            if (speechSamples == 0 && bufferSize >= DISCARD_SILENCE_SAMPLES) {
                // Do not feed seconds of silence to the encoder or let them consume
                // the segment cap. Keep the recent onset in case it is quiet.
                buffer.copyInto(buffer, 0, bufferSize - PRE_ROLL_SAMPLES, bufferSize)
                bufferSize = PRE_ROLL_SAMPLES
                trailingSilenceSamples = PRE_ROLL_SAMPLES
            }
        }

        val pause = speechSamples >= MIN_SPEECH_SAMPLES && trailingSilenceSamples >= TRAILING_SILENCE_SAMPLES
        // Hard cap: never let one utterance grow past MAX_SEGMENT_SAMPLES (~15 s).
        if (!pause && bufferSize < MAX_SEGMENT_SAMPLES) return DecodeEvent()

        // At the cap, discard stretches containing almost no audible speech.
        if (speechSamples < MIN_SPEECH_SAMPLES && trailingSilenceSamples >= DISCARD_SILENCE_SAMPLES) {
            reset()
            return DecodeEvent()
        }
        val text = flush()
        return if (text.isEmpty()) DecodeEvent() else DecodeEvent(finalText = text)
    }

    override fun flushSegment(): String {
        check(!finished)
        return flush(minimumSpeech = 1)
    }

    /** Decodes the retained tail, releases native resources and returns its text. */
    override fun finish(): String {
        if (finished) return ""
        finished = true
        val text = flush()
        release()
        return text
    }

    override fun close() {
        finished = true
        release()
    }

    private fun release() {
        if (released) return
        released = true
        recognizer.release()
    }

    private fun flush(minimumSpeech: Int = MIN_SPEECH_SAMPLES): String {
        if (bufferSize == 0 || speechSamples < minimumSpeech) {
            reset()
            return ""
        }
        // Keep the utterance, drop the pause tail that triggered this flush.
        val keep = (bufferSize - trailingSilenceSamples)
            .coerceAtLeast(MIN_SPEECH_SAMPLES)
            .coerceAtMost(minOf(bufferSize, MAX_SEGMENT_SAMPLES))
        val samples = buffer.copyOf(keep)
        reset()
        val stream: OfflineStream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            recognizer.decode(stream)
            recognizer.getResult(stream).text.normalize()
        } finally {
            stream.release()
        }
    }

    private fun reset() {
        bufferSize = 0
        speechSamples = 0
        trailingSilenceSamples = 0
    }

    private fun String.normalize(): String = trim().replace(WHITESPACE, " ").trim()

    private companion object {
        const val SAMPLE_RATE = 16000
        const val MAX_SEGMENT_SAMPLES = 15 * SAMPLE_RATE
        const val SLACK_SAMPLES = 8192
        const val MIN_SPEECH_SAMPLES = SAMPLE_RATE * 15 / 100
        const val TRAILING_SILENCE_SAMPLES = SAMPLE_RATE * 45 / 100
        const val DISCARD_SILENCE_SAMPLES = 2 * SAMPLE_RATE
        const val PRE_ROLL_SAMPLES = SAMPLE_RATE / 2
        const val SILENCE_RMS = 0.006f
        val WHITESPACE = Regex("\\s+")
    }
}
