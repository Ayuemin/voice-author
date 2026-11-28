package io.github.ayuemin.voiceauthor

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class NativeSpeechTest {
    @Test fun actualRussianPcmProducesNonemptyTranscriptOffline() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = instrumentation.context.assets
        val root = File(instrumentation.targetContext.cacheDir, "native-test-model")
        fun copyAsset(path: String, target: File) {
            val children = assets.list(path).orEmpty()
            if (children.isNotEmpty()) { target.mkdirs(); children.forEach { copyAsset("$path/$it", File(target, it)) } }
            else { target.parentFile?.mkdirs(); assets.open(path).use { input -> target.outputStream().use { input.copyTo(it) } } }
        }
        copyAsset("test-model", root)
        val pcm = assets.open("sample.pcm").use { it.readBytes() }
        assertTrue(pcm.size > 32000)
        for (words in listOf(false, true)) {
            val output = mutableListOf<String>()
            NativeDecoder(root, words).use { decoder ->
                var offset = 0
                while (offset < pcm.size) {
                    val count = minOf(4096, pcm.size - offset)
                    val bytes = pcm.copyOfRange(offset, offset + count)
                    decoder.accept(bytes, count).finalText?.takeIf { it.isNotBlank() }?.let(output::add)
                    offset += count
                }
                output += decoder.finish()
            }
            val transcript = output.joinToString(" ").trim()
            android.util.Log.i("SyntheticNativeTest", "profileWords=$words chars=${transcript.length}")
            assertTrue("Real Vosk returned empty transcript, words=$words", transcript.isNotBlank())
        }
    }
}
