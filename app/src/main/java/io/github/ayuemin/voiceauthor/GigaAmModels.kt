package io.github.ayuemin.voiceauthor

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Downloads and installs the pinned GigaAM v3 Russian transducer model.
 *
 * The archive is fully verified (exact size + SHA-256), then only the four
 * runtime files are extracted into a staging directory and published with a
 * single atomic directory rename. No model data is bundled in the APK.
 */
class GigaAmModels(context: Context) {
    val directory: File = File(context.filesDir, "giga-am-v3")

    /** Cheap check: marker was written only after every file was size/hash verified. */
    fun installed(): Boolean {
        if (!directory.isDirectory) return false
        val marker = File(directory, MARKER)
        if (!marker.isFile || marker.length() > 128L) return false
        val markerText = runCatching { marker.readText().trim() }.getOrNull() ?: return false
        if (markerText != ARCHIVE_SHA256) return false
        return ASSETS.all { (name, spec) ->
            val file = File(directory, name)
            file.isFile && file.length() == spec.size
        }
    }

    /** Blocking: the caller is responsible for running this on an IO dispatcher. */
    @Synchronized
    fun install() {
        if (installed()) return

        directory.parentFile?.let { require(it.isDirectory || it.mkdirs()) { "Не удалось создать каталог моделей" } }
        val parent = directory.parentFile ?: error("Нет каталога моделей")
        if (directory.exists()) {
            // An incomplete or stale install: never trust it.
            require(directory.deleteRecursively()) { "Не удалось удалить повреждённую модель" }
        }

        val required = ARCHIVE_SIZE + ASSET_BYTES + MIN_HEADROOM
        require(parent.usableSpace >= required) { "Недостаточно места для модели GigaAM" }

        val archive = File(parent, ".giga-am-${UUID.randomUUID()}.tar.bz2")
        val staging = File(parent, ".giga-am-stage-${UUID.randomUUID()}")
        try {
            download(archive)
            require(staging.mkdirs()) { "Не удалось создать временный каталог" }
            extract(archive, staging)
            val stagedMarker = File(staging, MARKER)
            stagedMarker.writeText(ARCHIVE_SHA256 + "\n")
            require(stagedMarker.length() > 0L) { "Не удалось записать маркер модели" }
            require(staging.renameTo(directory)) { "Не удалось атомарно установить модель" }
        } finally {
            archive.delete()
            if (staging.exists()) staging.deleteRecursively()
        }
    }

    private fun download(target: File) {
        val client = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .callTimeout(30, TimeUnit.MINUTES)
            .build()
        val request = Request.Builder().url(ARCHIVE_URL).build()
        client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Загрузка модели: HTTP ${response.code}" }
            val body = response.body ?: error("Пустой ответ при загрузке модели")
            val declared = body.contentLength()
            if (declared >= 0) require(declared == ARCHIVE_SIZE) { "Неверный размер архива модели" }
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            body.byteStream().use { input ->
                target.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        require(total <= ARCHIVE_SIZE) { "Архив модели больше ожидаемого" }
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                }
            }
            require(total == ARCHIVE_SIZE) { "Архив модели неполный" }
            require(digest.digest().toHex().equals(ARCHIVE_SHA256, ignoreCase = true)) {
                "SHA-256 архива модели не совпал"
            }
        }
        require(target.length() == ARCHIVE_SIZE) { "Архив модели неполный" }
    }

    private fun extract(archive: File, staging: File) {
        val written = mutableSetOf<String>()
        TarArchiveInputStream(BZip2CompressorInputStream(archive.inputStream().buffered(), false)).use { tar ->
            while (true) {
                val entry = tar.nextEntry ?: break
                // Reject all link entries outright, even outside the wanted set.
                require(!entry.isSymbolicLink && !entry.isLink) { "Архив модели содержит ссылки" }
                val name = entry.name
                require(name.length <= 256 && !name.startsWith('/') && '\\' !in name && ':' !in name) {
                    "Небезопасный путь в архиве модели"
                }
                require(name.split('/').none { it == ".." || it == "." }) { "Небезопасный путь в архиве модели" }
                if (entry.isDirectory) continue

                val base = name.substringAfterLast('/')
                val spec = ASSETS[base] ?: continue
                require(name.count { it == '/' } == 1) { "Неожиданный путь ресурса модели" }
                require(written.add(base)) { "Повторный ресурс модели" }

                val output = File(staging, base)
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                output.outputStream().buffered().use { sink ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = tar.read(buffer)
                        if (read < 0) break
                        total += read
                        require(total <= spec.size) { "Ресурс модели больше ожидаемого" }
                        digest.update(buffer, 0, read)
                        sink.write(buffer, 0, read)
                    }
                }
                require(total == spec.size) { "Неверный размер ресурса $base" }
                require(digest.digest().toHex().equals(spec.sha256, ignoreCase = true)) { "SHA-256 не совпал для $base" }
            }
        }
        require(written == ASSETS.keys) { "В архиве модели нет всех ресурсов" }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private data class Asset(val size: Long, val sha256: String)

    private companion object {
        const val ARCHIVE_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/" +
                "sherpa-onnx-nemo-transducer-punct-giga-am-v3-russian-2025-12-16.tar.bz2"
        const val ARCHIVE_SIZE = 170_197_019L
        const val ARCHIVE_SHA256 = "f9620a0099019c6afcee26525ef9ed3297fa50dd5691c1902af0c948fc1a470b"
        const val MARKER = ".installed"
        const val MIN_HEADROOM = 32L * 1024 * 1024

        val ASSETS = mapOf(
            "encoder.int8.onnx" to Asset(224_570_820L, "369f35a71bf288d3b8e0391fabd8dba5f2314088d440bca474056b7b4b6e66bf"),
            "decoder.onnx" to Asset(4_600_132L, "38fc7475443ea2a26f63211ca350f73ac50fff824ab7a3876ee2bd610c53bbc4"),
            "joiner.onnx" to Asset(2_712_896L, "602ff7017a93311aad34df1437c8d7f49911353c13d6eae7a6ee7b041339465c"),
            "tokens.txt" to Asset(13_354L, "39abae20e692998290c574e606f11a9edef2902a1995463fcff63d1490cf22b7"),
        )
        val ASSET_BYTES = ASSETS.values.sumOf { it.size }
    }
}
