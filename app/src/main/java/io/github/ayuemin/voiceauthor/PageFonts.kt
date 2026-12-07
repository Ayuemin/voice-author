package io.github.ayuemin.voiceauthor

import android.content.ContentResolver
import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface as PlatformTypeface
import android.net.Uri
import android.provider.OpenableColumns
import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID

/**
 * Локальная библиотека шрифтов страницы.
 *
 * Импорт идёт через SAF: содержимое выбранного файла копируется в приватное
 * хранилище приложения, а не читается потом по URI. Постоянные разрешения на
 * URI не запрашиваются и исходный файл после импорта не нужен.
 *
 * Выбор шрифта хранится в [AppPreferences.font] как одно из значений
 * "serif", "sans", "mono" или "imported:<id>". Старые настройки остаются
 * совместимыми, потому что значение по умолчанию — "serif".
 */
object PageFonts {
    const val SELECTION_SERIF = "serif"
    const val SELECTION_SANS = "sans"
    const val SELECTION_MONO = "mono"

    const val MAX_FONTS = 20
    const val MAX_FILE_MB = 20
    const val MAX_FILE_BYTES = MAX_FILE_MB * 1024L * 1024L
    const val PREVIEW_TEXT = "Съешь же ещё этих мягких французских булок, да выпей чаю.\n0123456789 — «Типографика», Ёё"

    private const val DIRECTORY = "page-fonts"
    private const val INDEX = "index.json"
    private const val PREFIX = "imported:"
    private const val MAX_NAME = 48
    private const val MIN_FILE_BYTES = 1024L

    private val builtIns = setOf(SELECTION_SERIF, SELECTION_SANS, SELECTION_MONO)
    private val idPattern = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
    private val lock = Any()
    private val typefaces = LruCache<String, PlatformTypeface>(8)

    /** Запись библиотеки. [available] — файл существует и не выходит за лимит. */
    data class ImportedFont(
        val id: String,
        val displayName: String,
        val fileName: String,
        val sizeBytes: Long,
        val addedAt: Long,
        val format: String,
        val available: Boolean
    )

    /** Результат импорта: добавленный шрифт либо причина отказа. */
    sealed interface FontImport {
        data class Added(val font: ImportedFont) : FontImport
        data class Rejected(val reason: String) : FontImport
    }

    // ---- Публичный API выбора -------------------------------------------------

    fun selection(fontId: String): String = PREFIX + fontId

    fun isImported(selection: String): Boolean = selection.startsWith(PREFIX)

    /**
     * Проверяет сохранённый выбор. Если импортированного файла нет, он
     * повреждён или выбор неизвестен, возвращается [fallback] (по умолчанию serif).
     */
    fun resolveSelection(context: Context, selection: String, fallback: String = SELECTION_SERIF): String {
        val value = selection.trim()
        val safeFallback = if (fallback in builtIns) fallback else SELECTION_SERIF
        if (value in builtIns) return value
        val id = importedId(value) ?: return safeFallback
        return if (loadTypeface(context, id) != null) selection(id) else safeFallback
    }

    /**
     * Compose-семейство для настроек. Встроенные варианты сохраняют прежний
     * вид, импортированные — используют скопированный файл; при ошибке
     * возвращается serif, поэтому экран не падает и текст остаётся читаемым.
     */
    fun pageFont(context: Context, selection: String): FontFamily {
        return when (val safe = resolveSelection(context, selection)) {
            SELECTION_SANS -> FontFamily.SansSerif
            SELECTION_MONO -> FontFamily.Monospace
            SELECTION_SERIF -> FontFamily.Serif
            else -> {
                val typeface = importedId(safe)?.let { loadTypeface(context, it) }
                if (typeface == null) FontFamily.Serif else FontFamily(typeface)
            }
        }
    }

    /** Compose-помощник для экранов: кэширует результат до смены выбора. */
    @Composable
    fun pageFont(selection: String): FontFamily {
        val context = LocalContext.current
        return remember(selection) { pageFont(context, selection) }
    }

    /**
     * Android Typeface для TextView (режим чтения). Всегда возвращает годный
     * Typeface: при отсутствии/повреждении файла — встроенный serif.
     */
    fun androidTypeface(context: Context, selection: String): PlatformTypeface {
        return when (val safe = resolveSelection(context, selection)) {
            SELECTION_SANS -> PlatformTypeface.SANS_SERIF
            SELECTION_MONO -> PlatformTypeface.MONOSPACE
            SELECTION_SERIF -> PlatformTypeface.SERIF
            else -> importedId(safe)?.let { loadTypeface(context, it) } ?: PlatformTypeface.SERIF
        }
    }

    /** Список библиотеки, новые сверху. Ошибки индекса не роняют UI. */
    fun list(context: Context): List<ImportedFont> {
        return try {
            synchronized(lock) {
                val directory = directory(context)
                readIndex(context)
                    .map { font ->
                        val file = File(directory, font.fileName)
                        font.copy(available = file.isFile && file.length() in MIN_FILE_BYTES..MAX_FILE_BYTES)
                    }
                    .sortedByDescending { it.addedAt }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ---- Импорт ---------------------------------------------------------------

    /**
     * Копирует выбранный TTF/OTF и проверяет его. Никогда не бросает наружу:
     * результат — [FontImport.Added] либо [FontImport.Rejected] с текстом для UI.
     */
    fun import(context: Context, uri: Uri?): FontImport {
        if (uri == null) return FontImport.Rejected("Файл не выбран")
        val resolver = context.contentResolver
        val declaredSize = querySize(resolver, uri)
        if (declaredSize == 0L) return FontImport.Rejected("Файл пуст")
        if (declaredSize > MAX_FILE_BYTES) return FontImport.Rejected("Файл больше $MAX_FILE_MB МБ")

        synchronized(lock) {
            val directory = try {
                directory(context)
            } catch (_: Exception) {
                return FontImport.Rejected("Не удалось открыть хранилище шрифтов")
            }
            val existing = readIndex(context).filter { File(directory, it.fileName).isFile }
            if (existing.size >= MAX_FONTS) {
                return FontImport.Rejected("Достигнут лимит: $MAX_FONTS шрифтов. Удали лишний.")
            }

            val id = UUID.randomUUID().toString()
            val part = File(directory, "$id.part")
            var target: File? = null
            var keep = false
            try {
                val total = copyBounded(resolver, uri, part)
                if (total < MIN_FILE_BYTES) return FontImport.Rejected("Файл слишком мал для шрифта")
                val format = detectFormat(part)
                if (format == null) return FontImport.Rejected("Поддерживаются только отдельные файлы TTF и OTF")
                if (format == "ttc") return FontImport.Rejected("Коллекции TTC не поддерживаются: нужен отдельный TTF или OTF")

                val saved = File(directory, "$id.$format")
                if (!part.renameTo(saved)) return FontImport.Rejected("Не удалось сохранить шрифт")
                target = saved
                part.delete()

                val typeface = try {
                    PlatformTypeface.createFromFile(saved)
                } catch (_: Exception) {
                    null
                }
                if (typeface == null) return FontImport.Rejected("Шрифт не читается: файл повреждён или защищён")
                if (!coversPreview(typeface)) return FontImport.Rejected("В шрифте нет нужных кириллических знаков для предпросмотра")

                val font = ImportedFont(
                    id = id,
                    displayName = displayName(queryName(resolver, uri)),
                    fileName = saved.name,
                    sizeBytes = total,
                    addedAt = System.currentTimeMillis(),
                    format = format,
                    available = true
                )
                writeIndex(context, existing + font)
                keep = true
                return FontImport.Added(font)
            } catch (_: Exception) {
                return FontImport.Rejected("Не удалось скопировать шрифт: файл недоступен или повреждён")
            } finally {
                if (!keep) {
                    part.delete()
                    target?.delete()
                }
            }
        }
    }

    /**
     * Удаляет шрифт из приватного хранилища и индекса.
     * Возвращает true, только если файла больше нет.
     */
    fun delete(context: Context, fontId: String): Boolean {
        if (!idPattern.matches(fontId)) return false
        return try {
            synchronized(lock) {
                val directory = directory(context)
                val fonts = readIndex(context)
                val entry = fonts.firstOrNull { it.id == fontId } ?: return false
                val file = File(directory, entry.fileName)
                if (file.exists() && !file.delete()) return false
                writeIndex(context, fonts.filterNot { it.id == fontId })
                typefaces.evictAll()
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    // ---- Внутренние проверки --------------------------------------------------

    private fun importedId(selection: String): String? {
        if (!selection.startsWith(PREFIX)) return null
        val id = selection.removePrefix(PREFIX)
        return if (idPattern.matches(id)) id else null
    }

    private fun loadTypeface(context: Context, fontId: String): PlatformTypeface? {
        if (!idPattern.matches(fontId)) return null
        return try {
            val directory = directory(context)
            val entry = readIndex(context).firstOrNull { it.id == fontId } ?: return null
            val file = File(directory, entry.fileName)
            if (!file.isFile || file.length() !in MIN_FILE_BYTES..MAX_FILE_BYTES) return null
            val key = fontId + ":" + file.lastModified() + ":" + file.length()
            typefaces.get(key)?.let { return it }
            val typeface = try {
                PlatformTypeface.createFromFile(file)
            } catch (_: Exception) {
                null
            } ?: return null
            typefaces.put(key, typeface)
            typeface
        } catch (_: Exception) {
            null
        }
    }

    private fun coversPreview(typeface: PlatformTypeface): Boolean {
        val paint = Paint()
        paint.typeface = typeface
        return listOf("Ж", "ж", "Ё", "ё", "A", "a").all { paint.hasGlyph(it) }
    }

    // ---- Копирование и формат ------------------------------------------------

    private fun copyBounded(resolver: ContentResolver, uri: Uri, target: File): Long {
        val input = resolver.openInputStream(uri) ?: throw IOException("missing stream")
        input.use { source ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = source.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    total += read
                    if (total > MAX_FILE_BYTES) throw IOException("too large")
                    output.write(buffer, 0, read)
                }
                output.flush()
                try {
                    output.fd.sync()
                } catch (_: Exception) {
                }
                return total
            }
        }
    }

    /** Возвращает "ttf", "otf", "ttc" или null. Расширение файла не доверяется. */
    private fun detectFormat(file: File): String? {
        val head = ByteArray(4)
        FileInputStream(file).use { if (it.read(head) != 4) return null }
        val tag = ((head[0].toInt() and 0xFF) shl 24) or
            ((head[1].toInt() and 0xFF) shl 16) or
            ((head[2].toInt() and 0xFF) shl 8) or
            (head[3].toInt() and 0xFF)
        return when (tag) {
            0x00010000, 0x74727565 -> "ttf" // TrueType
            0x4F54544F -> "otf" // "OTTO"
            0x74746366 -> "ttc" // "ttcf"
            else -> null
        }
    }

    // ---- Индекс и имена -------------------------------------------------------

    private fun directory(context: Context): File {
        val dir = File(context.filesDir, DIRECTORY)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("page-fonts")
        return dir
    }

    private fun readIndex(context: Context): MutableList<ImportedFont> {
        return try {
            val file = File(directory(context), INDEX)
            if (!file.isFile) scan(context) else parse(file).ifEmpty { scan(context) }
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun parse(file: File): MutableList<ImportedFont> {
        val array = JSONObject(file.readText()).optJSONArray("fonts") ?: return mutableListOf()
        val result = mutableListOf<ImportedFont>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val id = item.optString("id")
            val fileName = item.optString("fileName")
            if (!idPattern.matches(id) || !validFileName(id, fileName)) continue
            result += ImportedFont(
                id = id,
                displayName = displayName(item.optString("displayName")),
                fileName = fileName,
                sizeBytes = item.optLong("sizeBytes", 0L),
                addedAt = item.optLong("addedAt", 0L),
                format = if (item.optString("format") == "otf") "otf" else "ttf",
                available = true
            )
            if (result.size >= MAX_FONTS) break
        }
        return result
    }

    /** Аварийное восстановление, если индекс потерян: имена файлов сами по себе безопасны. */
    private fun scan(context: Context): MutableList<ImportedFont> {
        val directory = directory(context)
        return directory.listFiles().orEmpty()
            .filter { it.isFile && it.length() in MIN_FILE_BYTES..MAX_FILE_BYTES }
            .mapNotNull { file ->
                val format = file.extension.lowercase(Locale.ROOT)
                val id = file.nameWithoutExtension
                if ((format != "ttf" && format != "otf") || !idPattern.matches(id)) return@mapNotNull null
                Triple(id, format, file)
            }
            .sortedByDescending { it.third.lastModified() }
            .take(MAX_FONTS)
            .mapIndexed { index, (id, format, file) ->
                ImportedFont(id, "Шрифт ${index + 1}", file.name, file.length(), file.lastModified(), format, true)
            }
            .toMutableList()
    }

    private fun writeIndex(context: Context, fonts: List<ImportedFont>) {
        val directory = directory(context)
        val array = JSONArray()
        fonts.forEach { font ->
            array.put(JSONObject().apply {
                put("id", font.id)
                put("displayName", displayName(font.displayName))
                put("fileName", font.fileName)
                put("sizeBytes", font.sizeBytes)
                put("addedAt", font.addedAt)
                put("format", font.format)
            })
        }
        val text = JSONObject().put("version", 1).put("fonts", array).toString()
        val temporary = File(directory, "index.tmp")
        temporary.writeText(text)
        val target = File(directory, INDEX)
        if (!temporary.renameTo(target)) {
            target.writeText(text)
            temporary.delete()
        }
    }

    private fun validFileName(id: String, fileName: String): Boolean =
        fileName == "$id.ttf" || fileName == "$id.otf"

    private fun queryName(resolver: ContentResolver, uri: Uri): String? {
        return try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) {
            uri.lastPathSegment
        }
    }

    private fun querySize(resolver: ContentResolver, uri: Uri): Long {
        return try {
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
            } ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    /** Убирает управляющие и двунаправленные символы, пути и лишнюю длину. */
    private fun displayName(raw: String?): String {
        val source = raw.orEmpty()
        val cleaned = buildString {
            source.forEach { character ->
                when {
                    character.isISOControl() -> Unit
                    character in '\u202A'..'\u202E' -> Unit
                    character in '\u2066'..'\u2069' -> Unit
                    character == '/' || character == '\\' || character == ':' -> Unit
                    else -> append(character)
                }
            }
        }.trim().trim('.', ' ')
        val withoutExtension = if (cleaned.endsWith(".ttf", true) || cleaned.endsWith(".otf", true)) {
            cleaned.substringBeforeLast('.')
        } else cleaned
        val safe = withoutExtension.trim().take(MAX_NAME)
        return safe.ifBlank { "Шрифт" }
    }
}
