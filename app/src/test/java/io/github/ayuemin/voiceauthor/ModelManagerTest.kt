package io.github.ayuemin.voiceauthor

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class ModelManagerTest {
    fun fixture(runtime: String = "0.3.75"): ByteArray {
        val files = listOf("am/final.mdl", "conf/model.conf", "conf/mfcc.conf", "graph/HCLr.fst", "graph/Gr.fst", "graph/phones/word_boundary.int")
        val bytes = "synthetic-model-test".toByteArray()
        val manifest = JSONObject().put("schemaVersion", 1).put("modelId", "synthetic-ru").put("adapterId", "vosk").put("architecture", "vosk-kaldi").put("version", "1").put("displayName", "Тест").put("language", "ru-RU").put("sampleRate", 16000).put("runtimeVersion", runtime).put("license", "Apache-2.0")
        manifest.put("files", JSONArray().apply { files.forEach { name -> put(JSONObject().put("path", name).put("size", bytes.size).put("sha256", MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })) } })
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("manifest.json")); zip.write(manifest.toString().toByteArray()); zip.closeEntry()
            files.forEach { name -> zip.putNextEntry(ZipEntry("model/$name")); zip.write(bytes); zip.closeEntry() }
        }
        return output.toByteArray()
    }
    @Test fun compatibleManifestImportsWithoutRebuildAndCanBeRemovedWithoutDocuments() {
        val root = Files.createTempDirectory("model-test").toFile()
        try {
            var probes = 0
            val manager = ModelManager(root) { probes++ }
            val model = manager.importPackage(ByteArrayInputStream(fixture()))
            assertEquals("synthetic-ru", model.id)
            assertEquals(1, probes)
            assertEquals(1, ModelManager(root) {}.installed().size)
            val document = java.io.File(root.parentFile, "${root.name}-document.txt").apply { writeText("сохранить") }
            try { manager.delete(model.id); assertTrue(manager.installed().isEmpty()); assertEquals("сохранить", document.readText()) }
            finally { document.delete() }
        } finally { root.deleteRecursively() }
    }
}
