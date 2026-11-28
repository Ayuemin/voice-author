package io.github.ayuemin.voiceauthor

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

data class InstalledModel(val id: String, val name: String, val version: String, val language: String, val sampleRate: Int, val bytes: Long, val directory: File, val license: String)

/** Data-only bounded packages. Native code is exclusively the runtime bundled in the APK. */
class ModelManager(private val root: File, private val probe: (File) -> Unit = { org.vosk.Model(it.absolutePath).close() }) {
    @Volatile private var cancelled = false
    @Volatile private var active: Call? = null
    init { require(root.isDirectory || root.mkdirs()) }
    fun installed(): List<InstalledModel> = root.listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") }.map { readInstalled(it) }
    @Synchronized fun importPackage(input: InputStream, onProgress: (Long) -> Unit = {}): InstalledModel {
        cancelled = false
        val archive = File(root, ".incoming-${UUID.randomUUID()}.zip")
        try {
            input.use { stream -> archive.outputStream().use { output -> copyLimited(stream, MAX_ARCHIVE, onProgress) { bytes, count -> output.write(bytes, 0, count) } } }
            return importArchive(archive, archive.length() == 46236750L && hash(archive).equals(CATALOGUE_SHA, true))
        } finally { archive.delete() }
    }
    fun installCatalogue(onProgress: (Long) -> Unit = {}): InstalledModel = download(CATALOGUE_URL, CATALOGUE_SHA, true, onProgress)
    fun installUrl(url: String, sha256: String, onProgress: (Long) -> Unit = {}): InstalledModel = download(url, sha256, false, onProgress)
    @Synchronized private fun download(url: String, sha256: String, catalogue: Boolean, onProgress: (Long) -> Unit): InstalledModel {
        val parsed = url.toHttpUrl()
        require(parsed.isHttps && parsed.username.isEmpty() && parsed.password.isEmpty()) { "Для модели нужен HTTPS без credentials" }
        require(Regex("[a-fA-F0-9]{64}").matches(sha256)) { "Нужен SHA-256 архива" }
        require(root.usableSpace > 180L * 1024 * 1024) { "Нужно не менее 180 МБ свободного места" }
        cancelled = false
        val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).callTimeout(15, TimeUnit.MINUTES).build()
        val call = client.newCall(Request.Builder().url(parsed).build())
        active = call
        val archive = File(root, ".incoming-${UUID.randomUUID()}.zip")
        try {
            call.execute().use { response ->
                check(response.isSuccessful) { "Загрузка: HTTP ${response.code}" }
                val body = response.body ?: error("Пустой файл модели")
                require(body.contentLength() <= MAX_ARCHIVE) { "Архив больше 128 МБ" }
                body.byteStream().use { input -> archive.outputStream().use { output -> copyLimited(input, MAX_ARCHIVE, onProgress) { bytes, count -> output.write(bytes, 0, count) } } }
            }
            checkCancelled()
            require(hash(archive).equals(sha256, true)) { "SHA-256 не совпал; модель не установлена" }
            if (catalogue) require(archive.length() == 46236750L)
            return importArchive(archive, catalogue || (archive.length() == 46236750L && sha256.equals(CATALOGUE_SHA, true)))
        } finally { active = null; archive.delete() }
    }
    private fun importArchive(archive: File, catalogue: Boolean): InstalledModel {
        val stage = File(root, ".stage-${UUID.randomUUID()}").also { require(it.mkdirs()) }
        try {
            var total = 0L
            var count = 0
            val names = mutableSetOf<String>()
            ZipInputStream(archive.inputStream().buffered()).use { zip ->
                while (true) {
                    checkCancelled()
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    require(++count <= 128 && name.length <= 200 && !name.startsWith('/') && '\\' !in name && ':' !in name) { "Небезопасный ZIP" }
                    require(name.split('/').none { it == ".." || it == "." }) { "Небезопасный путь ZIP" }
                    require(names.add(name)) { "Повторный путь ZIP" }
                    if (entry.isDirectory) continue
                    val relative = if (catalogue) {
                        require(name.startsWith("vosk-model-small-ru-0.22/"))
                        "model/" + name.removePrefix("vosk-model-small-ru-0.22/")
                    } else name
                    require(relative == "manifest.json" || relative.startsWith("model/")) { "В пакете разрешены только manifest.json и model/" }
                    val file = File(stage, relative)
                    require(file.canonicalPath.startsWith(stage.canonicalPath + File.separator))
                    require(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
                    file.outputStream().use { output -> copyLimited(zip, MAX_UNPACKED - total) { bytes, length -> output.write(bytes, 0, length); total += length } }
                    zip.closeEntry()
                }
            }
            val model = File(stage, "model")
            val manifestFile = File(stage, "manifest.json")
            val manifest = if (catalogue) catalogueManifest(model) else {
                require(manifestFile.isFile && manifestFile.length() <= 65536) { "Нет manifest.json или он слишком большой" }
                JSONObject(manifestFile.readText())
            }
            validate(manifest, model)
            checkCancelled()
            probe(model) // Reject incompatible native graph before atomic activation.
            checkCancelled()
            manifestFile.writeText(manifest.toString())
            val id = manifest.getString("modelId")
            val target = File(root, id)
            val previous = File(root, ".previous-${UUID.randomUUID()}")
            if (target.exists()) require(target.renameTo(previous)) { "Не удалось подготовить обновление" }
            if (!stage.renameTo(target)) {
                if (previous.exists()) previous.renameTo(target)
                error("Не удалось установить модель")
            }
            if (previous.exists()) previous.deleteRecursively()
            return readInstalled(target)
        } finally { if (stage.exists()) stage.deleteRecursively() }
    }
    private fun validate(json: JSONObject, model: File) {
        require(json.getInt("schemaVersion") == 1 && json.getString("adapterId") == "vosk" && json.getString("architecture") == "vosk-kaldi") { "Неподдерживаемая архитектура; нужно обновление APK, не произвольный ONNX/GGUF" }
        require(json.getString("runtimeVersion") == "0.3.75") { "Несовместимая версия Vosk runtime" }
        require(validId(json.getString("modelId"))) { "Неверный modelId" }
        require(json.getInt("sampleRate") == 16000) { "В этой версии поддерживается PCM mono 16 kHz" }
        require(json.getString("license").isNotBlank() && json.getString("displayName").length in 1..120)
        require(json.getString("language").length in 2..40 && json.getString("version").length in 1..40)
        val files = json.getJSONArray("files")
        require(files.length() in 1..100)
        val declared = mutableSetOf<String>()
        for (i in 0 until files.length()) {
            val entry = files.getJSONObject(i)
            val path = entry.getString("path")
            require(path.length <= 160 && path.split('/').none { it == ".." || it == "." } && !path.startsWith('/') && '\\' !in path && ':' !in path)
            require(declared.add(path))
            val file = File(model, path)
            require(file.isFile && file.length() == entry.getLong("size")) { "Не хватает файла или размер не совпал: $path" }
            require(file.extension in setOf("mdl", "fst", "conf", "int", "dubm", "mat", "stats", "ie", "txt") || file.name in setOf("README", "LICENSE", "NOTICE", "COPYING")) { "Недопустимый тип файла" }
            require(hash(file).equals(entry.getString("sha256"), true)) { "Повреждён файл: $path" }
            if (file.extension == "conf") {
                require(file.length() < 65536)
                val config = file.readLines().map { it.substringBefore('#') }.joinToString("\n")
                require('|' !in config && !config.contains("../") && !Regex("=\\s*/").containsMatchIn(config)) { "Небезопасный config" }
                val rate = Regex("sample-frequency\\s*=\\s*(\\d+)").find(config)?.groupValues?.get(1)
                require(rate == null || rate == "16000") { "Несовместимая частота модели" }
            }
        }
        val actual = model.walkTopDown().filter { it.isFile }.map { it.relativeTo(model).invariantSeparatorsPath }.toSet()
        require(actual == declared) { "Лишние или отсутствующие файлы модели" }
        require(setOf("am/final.mdl", "conf/model.conf", "conf/mfcc.conf").all { it in declared })
        require(("graph/HCLr.fst" in declared && "graph/Gr.fst" in declared) || ("graph/HCLG.fst" in declared && "graph/words.txt" in declared)) { "Нет совместимого decoder graph" }
    }
    private fun catalogueManifest(model: File): JSONObject = JSONObject().apply {
        put("schemaVersion", 1); put("modelId", "vosk-small-ru-0-22"); put("adapterId", "vosk"); put("architecture", "vosk-kaldi"); put("runtimeVersion", "0.3.75")
        put("displayName", "Vosk small RU 0.22"); put("version", "0.22"); put("language", "ru-RU"); put("sampleRate", 16000); put("license", "Apache-2.0")
        put("provenance", CATALOGUE_URL); put("archiveSha256", CATALOGUE_SHA)
        put("files", JSONArray().apply { model.walkTopDown().filter { it.isFile }.forEach { file -> put(JSONObject().put("path", file.relativeTo(model).invariantSeparatorsPath).put("size", file.length()).put("sha256", hash(file))) } })
    }
    private fun readInstalled(directory: File): InstalledModel {
        val json = JSONObject(File(directory, "manifest.json").readText())
        return InstalledModel(directory.name, json.getString("displayName"), json.getString("version"), json.getString("language"), json.getInt("sampleRate"), File(directory, "model").walkTopDown().filter { it.isFile }.sumOf { it.length() }, File(directory, "model"), json.getString("license"))
    }
    fun cancel() { cancelled = true; active?.cancel() }
    @Synchronized fun delete(id: String) { require(validId(id)); require(File(root, id).deleteRecursively()) { "Не удалось удалить модель" } }
    private fun checkCancelled() { check(!cancelled) { "Загрузка отменена" } }
    private fun copyLimited(input: InputStream, limit: Long, progress: (Long) -> Unit = {}, write: (ByteArray, Int) -> Unit) {
        val buffer = ByteArray(32768)
        var total = 0L
        while (true) {
            checkCancelled()
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            require(total <= limit) { "Превышен допустимый размер модели" }
            write(buffer, count); progress(total)
        }
    }
    companion object {
        const val CATALOGUE_URL = "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip"
        const val CATALOGUE_SHA = "961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4"
        private const val MAX_ARCHIVE = 128L * 1024 * 1024
        private const val MAX_UNPACKED = 256L * 1024 * 1024
        private fun validId(id: String) = Regex("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}").matches(id)
        fun hash(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input -> val buffer = ByteArray(32768); while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) } }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
