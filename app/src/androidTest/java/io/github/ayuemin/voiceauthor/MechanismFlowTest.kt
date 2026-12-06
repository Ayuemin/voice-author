package io.github.ayuemin.voiceauthor

import android.graphics.Bitmap
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class MechanismFlowTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    @Test fun committedSpeechStrikesMeasuredGraphemesAndDisablingNeverLosesText() {
        compose.waitUntil(10000) { !compose.activity.author.loading }
        compose.runOnUiThread {
            val vm = compose.activity.author
            vm.create()
            vm.savePreferences(vm.preferences.copy(animation = true, fontSize = 20f))
        }
        compose.waitForIdle()
        MechanismAudit.clear()
        compose.mainClock.autoAdvance = false
        val fixture = "Широкий W, узкий i, ё, й, е\u0308, 1,33 … 👩‍💻.\nНовая строка и ещё немного текста."
        compose.runOnUiThread { val vm = compose.activity.author; vm.commitSpeech(vm.current!!, "synthetic-animation:1", fixture) }
        val evidence = File(compose.activity.filesDir, "evidence").apply { mkdirs() }
        try {
            repeat(420) { frame ->
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                Thread.sleep(16)
                if (frame == 90) {
                    InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.let { bitmap -> File(evidence, "mechanism.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle() }
                }
            }
            val samples = MechanismAudit.snapshot()
            assertTrue("No actual rendered strikes were observed", samples.size >= 10)
            val density = compose.activity.resources.displayMetrics.density
            assertTrue("Fixture must strike on multiple document lines", samples.maxOf { it.targetY } - samples.minOf { it.targetY } > 16f * density)
            val railPositions = samples.map { checkNotNull(it.railInRoot) { "Missing rail position in viewport" } }
            assertTrue("Carriage moved vertically across lines: ${railPositions.min()}..${railPositions.max()}",
                railPositions.max() - railPositions.min() <= 2f * density)
            for (s in samples) {
                assertTrue(kotlin.math.abs(s.targetX - s.headX) / density <= 2f)
                assertTrue(kotlin.math.abs(s.targetY - s.headY) / density <= 2f)
                assertTrue(s.reveal >= s.end)
                assertTrue("Contact frame retained a stale transparent VisualTransformation at ${s.offset}", s.visibleAtContact)
                assertFalse(fixture.substring(s.offset, s.end).all { it.isWhitespace() })
                assertFalse(fixture[s.offset].isLowSurrogate())
            }
            android.util.Log.i("GeometryEvidence", "strikes=${samples.size} density=$density; coordinates and reveal asserted per drawn frame")
            val geometryJson = JSONObject().put("density", density).put("fixtureUtf16Length", fixture.length).put("strikes", JSONArray().apply { samples.forEach { s -> put(JSONObject().put("offset", s.offset).put("end", s.end).put("reveal", s.reveal).put("targetX", s.targetX).put("targetY", s.targetY).put("headX", s.headX).put("headY", s.headY).put("frameNanos", s.frame)) } }).toString(2)
            File(evidence, "geometry.json").writeText(geometryJson)
            val values = android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "geometry.json"); put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/json"); put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download/VoiceAuthorTest") }
            val resolver = compose.activity.contentResolver
            resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)?.let { uri -> resolver.openOutputStream(uri)!!.use { it.write(geometryJson.toByteArray()) } }
            val imageValues = android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, "mechanism.png"); put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "image/png"); put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/VoiceAuthorTest") }
            resolver.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, imageValues)?.let { uri -> resolver.openOutputStream(uri)!!.use { output -> File(evidence, "mechanism.png").inputStream().use { it.copyTo(output) } } }
            compose.runOnUiThread { val vm = compose.activity.author; vm.savePreferences(vm.preferences.copy(animation = false)); assertEquals(fixture, vm.text); vm.saveNow() }
        } finally { compose.mainClock.autoAdvance = true }
        compose.waitUntil(10000) { compose.activity.author.saveStatus == "Сохранено" }
        val book = compose.activity.author.current!!
        val disk = NotebookStore(File(compose.activity.filesDir, "documents")).load(book.id)
        assertEquals(fixture, disk.document.text)
    }
}
