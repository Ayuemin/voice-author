package io.github.ayuemin.voiceauthor

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class ModelRejectionTest {
    private fun zip(name: String, body: String): ByteArray = ByteArrayOutputStream().also { output -> ZipOutputStream(output).use { z -> z.putNextEntry(ZipEntry(name)); z.write(body.toByteArray()); z.closeEntry() } }.toByteArray()
    @Test fun traversalAndExecutablePackagesNeverReachNativeProbe() {
        val root = Files.createTempDirectory("malformed-model").toFile()
        var probes = 0
        try {
            val manager = ModelManager(root) { probes++ }
            for (bytes in listOf(zip("../escape", "bad"), zip("model/plugin.so", "bad"), zip("manifest.json", "{}"))) {
                assertThrows(Exception::class.java) { manager.importPackage(ByteArrayInputStream(bytes)) }
                assertTrue(manager.installed().isEmpty())
                assertTrue(root.listFiles().orEmpty().isEmpty())
            }
            assertEquals(0, probes)
        } finally { root.deleteRecursively() }
    }
    @Test fun unsupportedRuntimeIsRejectedRatherThanSilentlyActivated() {
        val root = Files.createTempDirectory("runtime-model").toFile()
        try {
            var probes = 0
            val manager = ModelManager(root) { probes++ }
            assertThrows(IllegalArgumentException::class.java) { manager.importPackage(ByteArrayInputStream(ModelManagerTest().fixture("99.0"))) }
            assertEquals(0, probes)
            assertTrue(manager.installed().isEmpty())
        } finally { root.deleteRecursively() }
    }
    @Test fun cancelledImportLeavesPreviousReadyInstallationUnchanged() {
        val root = Files.createTempDirectory("cancel-model").toFile()
        try {
            val manager = ModelManager(root) {}
            manager.importPackage(ByteArrayInputStream(ModelManagerTest().fixture()))
            val before = manager.installed().single()
            val input = object : ByteArrayInputStream(ModelManagerTest().fixture()) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int { manager.cancel(); return super.read(buffer, offset, length) }
            }
            assertThrows(IllegalStateException::class.java) { manager.importPackage(input) }
            assertEquals(before, manager.installed().single())
        } finally { root.deleteRecursively() }
    }
}
