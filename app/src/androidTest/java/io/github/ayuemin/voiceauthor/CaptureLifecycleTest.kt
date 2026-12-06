package io.github.ayuemin.voiceauthor

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class CaptureLifecycleTest {
    @Test fun realMicrophoneStartsAndStopsWithoutBackgroundCapture() {
        val i = InstrumentationRegistry.getInstrumentation()
        val context = i.targetContext
        android.os.ParcelFileDescriptor.AutoCloseInputStream(i.uiAutomation.executeShellCommand("pm grant ${context.packageName} android.permission.RECORD_AUDIO")).use { it.readBytes() }
        val foreground = androidx.test.core.app.ActivityScenario.launch(MainActivity::class.java)
        val root = File(context.cacheDir, "capture-test-model")
        fun copy(path: String, target: File) {
            val children = i.context.assets.list(path).orEmpty()
            if (children.isNotEmpty()) { target.mkdirs(); children.forEach { copy("$path/$it", File(target, it)) } }
            else { target.parentFile?.mkdirs(); i.context.assets.open(path).use { input -> target.outputStream().use { input.copyTo(it) } } }
        }
        copy("test-model", root)
        val started = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val breaks = CountDownLatch(3)
        var error = ""
        val controller = SpeechController(context, {}, { _, _, _ -> }, { state ->
            if (state == SpeechState.RECORDING) started.countDown()
            if (state == SpeechState.STOPPED) stopped.countDown()
        }, { error = it }, onLineBreak = { count -> repeat(count) { breaks.countDown() } })
        try {
            i.runOnMainSync { controller.startLocal(root, false, false) }
            assertTrue("Microphone did not start: $error", started.await(20, TimeUnit.SECONDS))
            i.runOnMainSync {
                assertTrue(controller.requestLineBreak(1))
                assertTrue(controller.requestLineBreak(2))
            }
            assertTrue("Line breaks were not emitted from the live PCM stream: $error", breaks.await(10, TimeUnit.SECONDS))
            assertTrue("Line breaks must not stop the microphone", controller.busy)
            i.runOnMainSync { controller.stop() }
            assertTrue("Microphone did not stop: $error", stopped.await(10, TimeUnit.SECONDS))
            assertFalse(controller.busy)
        } finally { i.runOnMainSync { controller.close() }; foreground.close() }
    }
}
