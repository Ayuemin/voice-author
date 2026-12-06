package io.github.ayuemin.voiceauthor

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Real inference against the pinned model and example prepared by Actions. */
@RunWith(AndroidJUnit4::class)
class GigaAmDecoderTest {
    @Test fun officialExampleWavProducesStableRussianText() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = instrumentation.context.assets
        val model = File(instrumentation.targetContext.cacheDir, "gigaam-test-model").apply { mkdirs() }
        for (name in listOf("encoder.int8.onnx", "decoder.onnx", "joiner.onnx", "tokens.txt")) {
            assets.open("gigaam-model/$name").use { input -> File(model, name).outputStream().use { input.copyTo(it) } }
        }
        val pcm = assets.open("gigaam-example.pcm").use { it.readBytes() }
        assertTrue("audio must be at least 1 s of PCM16", pcm.size >= 32000)

        val segments = mutableListOf<String>()
        GigaAmDecoder(model).use { decoder ->
            var offset = 0
            while (offset < pcm.size) {
                val count = minOf(4096, pcm.size - offset)
                decoder.accept(pcm.copyOfRange(offset, offset + count), count)
                    .finalText?.takeIf { it.isNotBlank() }?.let(segments::add)
                offset += count
            }
            decoder.finish().takeIf { it.isNotBlank() }?.let(segments::add)
            assertTrue("finish() must be idempotent", decoder.finish().isEmpty())
        }

        val transcript = segments.joinToString(" ").trim()
        android.util.Log.i("GigaAmDecoderTest", "segments=${segments.size} chars=${transcript.length} text=$transcript")
        assertFalse("GigaAM returned empty transcript", transcript.isBlank())
        assertTrue("transcript too short for the official example", transcript.length >= 40)
        assertTrue("transcript must be stable, normalized text", transcript == transcript.trim().replace(Regex("\\s+"), " "))
    }

}
