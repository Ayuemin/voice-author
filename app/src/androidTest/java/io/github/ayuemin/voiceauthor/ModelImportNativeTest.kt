package io.github.ayuemin.voiceauthor

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class ModelImportNativeTest {
    private fun managerRaw(context: android.content.Context, input: java.io.InputStream): InstalledModel {
        val root = File(context.cacheDir, "catalogue-native-import")
        try { return ModelManager(root).importPackage(input) } finally { root.deleteRecursively() }
    }
    @Test fun realCompatibleRussianPackageImportsAndRunsWithoutRebuildingApk() {
        val i = InstrumentationRegistry.getInstrumentation()
        val assets = i.context.assets
        val root = File(i.targetContext.cacheDir, "model-manager-integration")
        val archive = File(i.targetContext.cacheDir, "model-import-native.zip")
        val files = mutableListOf<String>()
        fun list(path: String) { val children = assets.list("test-model/$path").orEmpty(); if (children.isEmpty()) files += path else children.forEach { list(if (path.isEmpty()) it else "$path/$it") } }
        list("")
        val raw = managerRaw(i.targetContext, assets.open("catalogue.zip"))
        assertEquals("vosk-small-ru-0-22", raw.id)
        val manifest = JSONObject().put("schemaVersion", 1).put("modelId", "test-ru022").put("adapterId", "vosk").put("architecture", "vosk-kaldi").put("version", "0.22").put("displayName", "Synthetic import test RU 0.22").put("language", "ru-RU").put("sampleRate", 16000).put("runtimeVersion", "0.3.75").put("license", "Apache-2.0")
        manifest.put("files", JSONArray().apply { files.forEach { path ->
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            assets.open("test-model/$path").use { input -> val buffer = ByteArray(32768); while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count); size += count } }
            put(JSONObject().put("path", path).put("size", size).put("sha256", digest.digest().joinToString("") { "%02x".format(it) }))
        } })
        ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json")); zip.write(manifest.toString().toByteArray()); zip.closeEntry()
            files.forEach { path -> zip.putNextEntry(ZipEntry("model/$path")); assets.open("test-model/$path").use { it.copyTo(zip) }; zip.closeEntry() }
        }
        try {
            val manager = ModelManager(root)
            val installed = manager.importPackage(archive.inputStream())
            assertEquals("test-ru022", installed.id)
            val pcm = assets.open("sample.pcm").use { it.readBytes() }
            val output = mutableListOf<String>()
            NativeDecoder(installed.directory).use { decoder -> var offset = 0; while (offset < pcm.size) { val end = minOf(offset + 4096, pcm.size); val bytes = pcm.copyOfRange(offset, end); decoder.accept(bytes, bytes.size).finalText?.let(output::add); offset = end }; output += decoder.finish() }
            assertTrue(output.joinToString(" ").isNotBlank())
            assertEquals(1, ModelManager(root).installed().size)
            manager.delete(installed.id)
            assertTrue(manager.installed().isEmpty())
        } finally { archive.delete(); root.deleteRecursively() }
    }
}
