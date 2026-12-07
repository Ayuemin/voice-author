package io.github.ayuemin.voiceauthor

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.UUID

enum class KnowledgeFormat(val extension: String) {
    MARKDOWN("md"),
    TEXT("txt"),
}

/**
 * One imported knowledge document. [id] is the stable identity used by
 * [AppPreferences.knowledgeMaterialIds]; [label] is already safe to show in the UI.
 */
data class KnowledgeMaterial(
    val id: String,
    val label: String,
    val fileName: String,
    val format: KnowledgeFormat,
    val sizeBytes: Long,
    val importedAt: Long,
)

/**
 * App-private library of explicit context documents for the semantic editor.
 *
 * Documents are imported once through Android SAF ([importDocument]) and copied into the
 * application's private `filesDir`; the source URI is not kept and no persistent URI
 * permission is requested. Later reads use only the private copy, so a moved or deleted
 * source does not affect the library.
 *
 * The stored text is inert: it is never parsed as instructions, never executed, and no
 * link or reference inside it is followed. The editor receives the raw text as a plain
 * knowledge item through [contextMaterials].
 *
 * ### Bounds and failure behaviour
 *
 * - only UTF-8 Markdown/plain-text documents are accepted;
 * - [MAX_MATERIAL_BYTES] per document, [MAX_TOTAL_BYTES] for the whole library and
 *   [MAX_MATERIALS] documents;
 * - a missing or oversized private file is skipped by [list]; a corrupt or non-UTF-8
 *   file yields no text in [read] and [contextMaterials] instead of empty content;
 * - import is all-or-nothing: a failed import leaves no partial file and does not change
 *   the index;
 * - the public API is explicit: context is built only from the caller's enabled ids in
 *   the given order. There is no implicit "all documents" fallback.
 *
 * The object is safe to call from any thread; all file and index work is serialized.
 */
object KnowledgeMaterials {
    const val MAX_MATERIALS = 20
    const val MAX_MATERIAL_BYTES = 512 * 1024
    const val MAX_TOTAL_BYTES = 4 * 1024 * 1024
    const val MAX_CONTEXT_BYTES = 2 * 1024 * 1024
    const val MAX_LABEL_UNITS = 80

    private const val DIRECTORY = "knowledge-materials"
    private const val INDEX = "index.json"
    private const val VERSION = 1
    private const val PART_SUFFIX = ".part"

    private val idPattern =
        Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val lock = Any()

    sealed interface ImportResult {
        data class Added(val material: KnowledgeMaterial) : ImportResult
        data class Rejected(val reason: String) : ImportResult
    }

    // ---- Public API -----------------------------------------------------------

    /**
     * All stored materials, newest first. A damaged index never throws here; content is
     * validated only by [read] and [contextMaterials], so a corrupt file yields no text.
     */
    fun list(context: Context): List<KnowledgeMaterial> = try {
        synchronized(lock) {
            val directory = directory(context)
            readIndex(context)
                .mapNotNull { entry ->
                    val file = File(directory, entry.fileName)
                    if (!file.isFile) return@mapNotNull null
                    val length = file.length()
                    if (length <= 0L || length > MAX_MATERIAL_BYTES) return@mapNotNull null
                    entry.copy(sizeBytes = length)
                }
                .sortedWith(compareByDescending<KnowledgeMaterial> { it.importedAt }.thenBy { it.id })
        }
    } catch (_: Exception) {
        emptyList()
    }

    /**
     * Imports one SAF document. [uri] is read through `ContentResolver`; only a bounded
     * UTF-8 copy is kept. Never throws: every failure is [ImportResult.Rejected].
     */
    fun importDocument(context: Context, uri: Uri?): ImportResult {
        if (uri == null) return ImportResult.Rejected("Файл не выбран")
        return try {
            importChecked(context, uri)
        } catch (error: MaterialRejected) {
            ImportResult.Rejected(error.reason)
        } catch (_: Exception) {
            ImportResult.Rejected("Не удалось импортировать материал: файл недоступен или повреждён")
        }
    }

    /** Imports each document independently; the result order follows [uris]. */
    fun importDocuments(context: Context, uris: List<Uri>): List<ImportResult> =
        uris.map { importDocument(context, it) }

    /** Removes one material. Returns true only after the file is gone. */
    fun delete(context: Context, id: String): Boolean {
        if (!idPattern.matches(id)) return false
        return try {
            synchronized(lock) {
                val directory = directory(context)
                val materials = readIndex(context)
                val entry = materials.firstOrNull { it.id == id } ?: return false
                val file = File(directory, entry.fileName)
                if (file.exists() && !file.delete()) return false
                writeIndex(context, materials.filterNot { it.id == id })
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    /** Exact text of [id], or null when the id is unknown, corrupt, missing or oversized. */
    fun read(context: Context, id: String): String? {
        if (!idPattern.matches(id)) return null
        return try {
            synchronized(lock) {
                val directory = directory(context)
                val entry = readIndex(context).firstOrNull { it.id == id } ?: return null
                val file = File(directory, entry.fileName)
                if (!file.isFile || file.length() > MAX_MATERIAL_BYTES) return null
                val bytes = readBounded(file, MAX_MATERIAL_BYTES) ?: return null
                decodeMaterialText(bytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Known materials from [enabledIds], preserving that explicit order and dropping
     * duplicates, unknown ids and unusable files.
     */
    fun enabled(context: Context, enabledIds: List<String>): List<KnowledgeMaterial> {
        val ids = explicitIds(enabledIds)
        if (ids.isEmpty()) return emptyList()
        val byId = list(context).associateBy { it.id }
        return ids.mapNotNull { byId[it] }
    }

    /**
     * Stable knowledge items for [SemanticEditorClient]: the text of [enabledIds] in the
     * caller's order, with a duplicate id or unknown/corrupt file skipped. Whole documents
     * are included only while they fit [MAX_CONTEXT_BYTES]; the API never appends anything
     * the caller did not name.
     */
    fun contextMaterials(context: Context, enabledIds: List<String>): List<String> {
        val result = mutableListOf<String>()
        var total = 0
        for (id in explicitIds(enabledIds)) {
            val text = read(context, id) ?: continue
            val size = text.toByteArray(Charsets.UTF_8).size
            if (total + size > MAX_CONTEXT_BYTES) continue
            result += text
            total += size
        }
        return result
    }

    /** Convenience overload: the saved selection is the only source of enabled ids. */
    fun contextMaterials(context: Context, preferences: AppPreferences): List<String> =
        contextMaterials(context, preferences.normalizedKnowledgeMaterialIds())

    // ---- Import ---------------------------------------------------------------

    private fun importChecked(context: Context, uri: Uri): ImportResult {
        val resolver = context.contentResolver
        val displayName = queryDisplayName(resolver, uri) ?: uri.lastPathSegment
        val mimeType = try {
            resolver.getType(uri)
        } catch (_: Exception) {
            null
        }
        val format = materialFormat(displayName, mimeType)
            ?: throw MaterialRejected("Поддерживаются только Markdown (.md) и обычный текст (.txt)")
        val declaredSize = querySize(resolver, uri)
        if (declaredSize == 0L) throw MaterialRejected("Файл пуст")
        if (declaredSize > MAX_MATERIAL_BYTES) {
            throw MaterialRejected("Файл больше ${MAX_MATERIAL_BYTES / 1024} КБ")
        }

        synchronized(lock) {
            val directory = directory(context)
            val existing = readIndex(context).mapNotNull { entry ->
                val file = File(directory, entry.fileName)
                val length = file.length()
                if (!file.isFile || length !in 1L..MAX_MATERIAL_BYTES.toLong()) null
                else entry.copy(sizeBytes = length)
            }
            if (existing.size >= MAX_MATERIALS) {
                throw MaterialRejected("Достигнут лимит: $MAX_MATERIALS материалов")
            }
            val usedBytes = existing.sumOf { it.sizeBytes }
            val id = UUID.randomUUID().toString()
            val part = File(directory, id + PART_SUFFIX)
            var target: File? = null
            var keep = false
            try {
                val stream = resolver.openInputStream(uri)
                    ?: throw MaterialRejected("Файл недоступен")
                val bytes = stream.use { readBounded(it, MAX_MATERIAL_BYTES) }
                    ?: throw MaterialRejected("Файл больше ${MAX_MATERIAL_BYTES / 1024} КБ")
                if (bytes.isEmpty()) throw MaterialRejected("Файл пуст")
                decodeMaterialText(bytes)
                    ?: throw MaterialRejected("Файл не является текстом UTF-8")
                if (usedBytes + bytes.size > MAX_TOTAL_BYTES) {
                    throw MaterialRejected("Общий объём материалов превышает ${MAX_TOTAL_BYTES / 1024 / 1024} МБ")
                }

                val material = KnowledgeMaterial(
                    id = id,
                    label = safeMaterialLabel(displayName),
                    fileName = id + "." + format.extension,
                    format = format,
                    sizeBytes = bytes.size.toLong(),
                    importedAt = System.currentTimeMillis(),
                )
                writeFile(part, bytes)
                val saved = File(directory, material.fileName)
                if (!part.renameTo(saved)) throw IOException("rename")
                target = saved
                val index = existing + material
                writeIndex(context, index)
                keep = true
                return ImportResult.Added(material)
            } finally {
                part.delete()
                if (!keep) target?.delete()
            }
        }
    }

    /** Reads at most [limit] bytes; null as soon as the stream exceeds the limit. */
    private fun readBounded(input: InputStream, limit: Int): ByteArray? {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read
            if (total > limit) return null
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun readBounded(file: File, limit: Int): ByteArray? {
        if (file.length() > limit) return null
        return file.inputStream().use { readBounded(it, limit) }
    }

    /** Writes a freshly created private file and syncs it before the caller renames it. */
    private fun writeFile(target: File, bytes: ByteArray) {
        target.outputStream().use { output ->
            output.write(bytes)
            output.flush()
            try {
                output.fd.sync()
            } catch (_: Exception) {
            }
        }
    }

    // ---- Index ----------------------------------------------------------------

    private fun readIndex(context: Context): List<KnowledgeMaterial> {
        val file = File(directory(context), INDEX)
        if (!file.isFile) return emptyList()
        val root = try {
            val text = AtomicFile(file).openRead().bufferedReader().use { it.readText() }
            JSONObject(text)
        } catch (_: Exception) {
            return emptyList()
        }
        if (root.optInt("version", -1) != VERSION) return emptyList()
        val array = root.optJSONArray("materials") ?: return emptyList()
        return parseMaterials(array)
    }

    private fun parseMaterials(array: JSONArray): List<KnowledgeMaterial> {
        val result = mutableListOf<KnowledgeMaterial>()
        val seen = HashSet<String>()
        for (index in 0 until array.length()) {
            if (result.size >= MAX_MATERIALS) break
            val item = array.optJSONObject(index) ?: continue
            val id = item.optString("id")
            if (!idPattern.matches(id) || !seen.add(id)) continue
            val format = when (item.optString("format")) {
                KnowledgeFormat.MARKDOWN.extension -> KnowledgeFormat.MARKDOWN
                KnowledgeFormat.TEXT.extension -> KnowledgeFormat.TEXT
                else -> continue
            }
            val fileName = item.optString("fileName")
            if (fileName != id + "." + format.extension) continue
            val size = item.optLong("sizeBytes", -1L)
            if (size !in 1L..MAX_MATERIAL_BYTES.toLong()) continue
            result += KnowledgeMaterial(
                id = id,
                label = safeMaterialLabel(item.optString("label")),
                fileName = fileName,
                format = format,
                sizeBytes = size,
                importedAt = item.optLong("importedAt", 0L).coerceAtLeast(0L),
            )
        }
        return result
    }

    private fun writeIndex(context: Context, materials: List<KnowledgeMaterial>) {
        val array = JSONArray()
        materials.forEach { material ->
            array.put(JSONObject().apply {
                put("id", material.id)
                put("label", material.label)
                put("fileName", material.fileName)
                put("format", material.format.extension)
                put("sizeBytes", material.sizeBytes)
                put("importedAt", material.importedAt)
            })
        }
        val payload = JSONObject().put("version", VERSION).put("materials", array).toString()
        val target = File(directory(context), INDEX)
        val atomic = AtomicFile(target)
        val stream = atomic.startWrite()
        try {
            stream.write(payload.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(stream)
        } catch (error: Exception) {
            atomic.failWrite(stream)
            throw error
        }
    }

    // ---- SAF helpers ----------------------------------------------------------

    private fun queryDisplayName(
        resolver: ContentResolver,
        uri: Uri,
    ): String? = try {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getString(0) else null
        }
    } catch (_: Exception) {
        null
    }

    private fun querySize(
        resolver: ContentResolver,
        uri: Uri,
    ): Long = try {
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
        } ?: -1L
    } catch (_: Exception) {
        -1L
    }

    private fun directory(context: Context): File {
        val dir = File(context.filesDir, DIRECTORY)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("knowledge-materials")
        }
        return dir
    }

    private fun explicitIds(ids: List<String>): List<String> =
        ids.map { it.trim() }.filter { it.isNotBlank() }.distinct()

    private class MaterialRejected(val reason: String) : Exception(reason)
}

/** Markdown wins over a generic `text/plain`; unknown types are rejected. */
internal fun materialFormat(name: String?, mimeType: String?): KnowledgeFormat? {
    val extension = name.orEmpty().substringAfterLast('.', "").lowercase(Locale.ROOT)
    val mime = mimeType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
    return when {
        extension == "md" || extension == "markdown" -> KnowledgeFormat.MARKDOWN
        mime == "text/markdown" || mime == "text/x-markdown" -> KnowledgeFormat.MARKDOWN
        extension == "txt" || extension == "text" -> KnowledgeFormat.TEXT
        mime == "text/plain" -> KnowledgeFormat.TEXT
        else -> null
    }
}

/**
 * Strict UTF-8 decode with the document limits. Returns null for an empty, blank, oversized,
 * malformed or NUL-containing file; a leading BOM is removed. The text is otherwise unchanged.
 */
internal fun decodeMaterialText(bytes: ByteArray, limit: Int = KnowledgeMaterials.MAX_MATERIAL_BYTES): String? {
    if (bytes.isEmpty() || bytes.size > limit) return null
    val start = if (bytes.size >= 3 &&
        bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
    ) 3 else 0
    val text = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, start, bytes.size - start))
            .toString()
    } catch (_: CharacterCodingException) {
        return null
    } catch (_: Exception) {
        return null
    }
    if (text.isBlank() || text.indexOf('\u0000') >= 0) return null
    return text
}

/**
 * Display label safe for UI: no control/bidi characters, no path separators, collapsed
 * whitespace, bounded length and never blank.
 */
internal fun safeMaterialLabel(raw: String?): String {
    val cleaned = buildString {
        raw.orEmpty().forEach { character ->
            when {
                character.isISOControl() -> append(' ')
                character in '\u202A'..'\u202E' -> Unit
                character in '\u2066'..'\u2069' -> Unit
                character == '/' || character == '\\' -> append(' ')
                else -> append(character)
            }
        }
    }
        .replace(Regex("\\s+"), " ")
        .trim { it == '.' || it.isWhitespace() }
        .takeLabelUnits(KnowledgeMaterials.MAX_LABEL_UNITS)
        .trim { it == '.' || it.isWhitespace() }
    return cleaned.ifBlank { "Материал" }
}

private fun String.takeLabelUnits(limit: Int): String {
    if (length <= limit) return this
    val end = if (limit > 0 && this[limit - 1].isHighSurrogate()) limit - 1 else limit
    return substring(0, end)
}
