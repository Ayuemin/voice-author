package io.github.ayuemin.voiceauthor

import java.io.File
import java.io.InputStream

data class InstalledModel(val id: String, val name: String, val version: String, val language: String, val sampleRate: Int, val bytes: Long, val directory: File, val license: String)
class ModelManager(private val root: File, private val probe: (File) -> Unit = { org.vosk.Model(it.absolutePath).close() }) {
    fun installed(): List<InstalledModel> = emptyList()
    fun importPackage(input: InputStream, onProgress: (Long) -> Unit = {}): InstalledModel = throw IllegalStateException("Не реализовано")
    fun installCatalogue(onProgress: (Long) -> Unit = {}): InstalledModel = throw IllegalStateException("Не реализовано")
    fun installUrl(url: String, sha256: String, onProgress: (Long) -> Unit = {}): InstalledModel = throw IllegalStateException("Не реализовано")
    fun cancel() { }
    fun delete(id: String) { }
}
