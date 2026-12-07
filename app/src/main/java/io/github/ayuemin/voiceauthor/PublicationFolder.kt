package io.github.ayuemin.voiceauthor

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale

/**
 * Доступ к пользовательской папке публикаций через Android Storage Access Framework.
 *
 * Модуль самостоятельный: он не читает и не изменяет приватное хранилище приложения,
 * ничего не публикует автоматически и не использует сеть. Папку выбирает человек через
 * `ActivityResultContracts.OpenDocumentTree()`; модуль лишь сохраняет и перепроверяет
 * постоянный доступ, раскладывает файлы и возвращает результат.
 *
 * ### Порядок вызова
 *
 * ```kotlin
 * // 1. Пользователь выбрал папку: сохраняем постоянный доступ, URI запоминает вызывающий код.
 * when (val persisted = PublicationFolder.persist(context, treeUri)) {
 *     PublicationFolder.PersistResult.Persisted -> savedTreeUri = treeUri.toString()
 *     is PublicationFolder.PersistResult.Failed -> showMessage(persisted.message)
 * }
 *
 * // 2. Перед каждой операцией открываем папку заново: доступ мог быть отозван.
 * when (val opened = PublicationFolder.open(context, savedTreeUri)) {
 *     is PublicationFolder.OpenResult.Ready -> {
 *         val folder = opened.folder
 *         folder.ensureLayout()                // style/ и articles/
 *         folder.readStyle()                   // UTF-8, не больше MAX_STYLE_BYTES
 *         folder.writeStyle(markdown)          // my-style.md либо my-style (2).md
 *         folder.writeArticle(title, markdown) // articles/<безопасное имя>.md
 *     }
 *     is PublicationFolder.OpenResult.Failed ->
 *         // PermissionLost показывается пользователю; приватные данные не меняются.
 *         showMessage(opened.problem.message)
 * }
 * ```
 *
 * Повторный выбор папки заменяет прежний URI; освободить доступ — [PublicationFolder.release].
 *
 * ### Гарантии
 *
 * - постоянный доступ проверяется при каждом открытии и каждой операции;
 * - `style/` и `articles/` создаются только при отсутствии, существующие не меняются;
 * - `my-style.md` читается как UTF-8 с жёстким лимитом [MAX_STYLE_BYTES];
 * - существующие файлы не перезаписываются: при совпадении имени создаётся вариант
 *   с суффиксом ` (2)`, ` (3)` и т. д.;
 * - запись идёт только в только что созданный документ, а не в найденный по имени;
 * - имена очищаются от управляющих, двунаправленных символов и разделителей пути,
 *   ограничены по длине и всегда оканчиваются на `.md`;
 * - потеря доступа возвращается как [Problem.PermissionLost], а не исключением.
 */
object PublicationFolder {
    const val STYLE_DIRECTORY = "style"
    const val ARTICLES_DIRECTORY = "articles"
    const val STYLE_FILE_NAME = "my-style.md"
    const val ARTICLE_EXTENSION = ".md"
    const val DEFAULT_ARTICLE_NAME = "Статья"

    /** Верхняя граница размера `style/my-style.md`; всё, что больше, не читается. */
    const val MAX_STYLE_BYTES = 512 * 1024

    internal const val MAX_NAME_UNITS = 80
    internal const val MAX_NAME_ATTEMPTS = 999

    /** MIME-тип каталога; `const` невозможен — это не константа времени компиляции. */
    internal val MIME_DIRECTORY = DocumentsContract.Document.MIME_TYPE_DIR
    internal const val MIME_MARKDOWN = "text/markdown"
    internal const val MIME_PLAIN_TEXT = "text/plain"

    internal const val MESSAGE_PERMISSION_LOST =
        "Доступ к папке публикаций потерян. Выбери папку заново; данные приложения не изменялись."

    // ---- Результаты -----------------------------------------------------------

    sealed interface PersistResult {
        data object Persisted : PersistResult
        data class Failed(val message: String) : PersistResult
    }

    /** Причина отказа. [PermissionLost] требует повторного выбора папки. */
    sealed interface Problem {
        val message: String

        data class PermissionLost(override val message: String) : Problem
        data class Unavailable(override val message: String) : Problem
    }

    sealed interface OpenResult {
        data class Ready(val folder: Folder) : OpenResult
        data class Failed(val problem: Problem) : OpenResult
    }

    sealed interface LayoutResult {
        data object Ready : LayoutResult
        data class Failed(val problem: Problem) : LayoutResult
    }

    sealed interface StyleRead {
        data class Present(val text: String, val fileName: String) : StyleRead
        data object Absent : StyleRead
        data class TooLarge(val limitBytes: Int) : StyleRead
        data class Failed(val problem: Problem) : StyleRead
    }

    sealed interface WriteResult {
        /** [fileName] — фактическое имя, которое вернул провайдер (может быть суффиксным). */
        data class Written(val fileName: String, val uri: Uri) : WriteResult
        data class Failed(val problem: Problem) : WriteResult
    }

    /** Внутренний сигнал отказа: превращается в [Problem] на границе публичного API. */
    internal class AccessException(val problem: Problem) : Exception(problem.message)

    // ---- Постоянный доступ ----------------------------------------------------

    /**
     * Запрашивает постоянный доступ на чтение и запись к дереву [treeUri].
     * Вызывать сразу после `ACTION_OPEN_DOCUMENT_TREE`, пока выданный грант ещё жив.
     * URI с постоянным доступом сохраняет вызывающий код (в настройках приложения).
     */
    fun persist(context: Context, treeUri: Uri?): PersistResult {
        if (treeUri == null) return PersistResult.Failed("Папка не выбрана")
        if (!DocumentsContract.isTreeUri(treeUri)) return PersistResult.Failed("Выбрана не папка")
        return try {
            context.contentResolver.takePersistableUriPermission(treeUri, readWriteFlags())
            if (hasPersistedAccess(context, treeUri)) {
                PersistResult.Persisted
            } else {
                PersistResult.Failed("Провайдер не выдал постоянный доступ к папке")
            }
        } catch (_: SecurityException) {
            PersistResult.Failed("Не удалось сохранить доступ к папке; выбери её заново")
        } catch (_: Exception) {
            PersistResult.Failed("Провайдер не поддерживает постоянный доступ к папке")
        }
    }

    /** true, только если постоянный доступ на чтение и запись к этому дереву ещё есть. */
    fun hasPersistedAccess(context: Context, treeUri: Uri): Boolean =
        try {
            context.contentResolver.persistedUriPermissions.any {
                sameTree(it.uri, treeUri) && it.isReadPermission && it.isWritePermission
            }
        } catch (_: Exception) {
            false
        }

    /**
     * Сравнивает деревья по authority и id документа, а не по строке URI:
     * провайдер может вернуть сохранённый URI в другом написании.
     */
    private fun sameTree(first: Uri, second: Uri): Boolean {
        if (first == second) return true
        if (first.authority != second.authority) return false
        val firstId = try {
            DocumentsContract.getTreeDocumentId(first)
        } catch (_: Exception) {
            return false
        }
        val secondId = try {
            DocumentsContract.getTreeDocumentId(second)
        } catch (_: Exception) {
            return false
        }
        return firstId == secondId
    }

    /** Отзывает сохранённый доступ; файлы в папке не удаляются. */
    fun release(context: Context, treeUri: Uri) {
        try {
            context.contentResolver.releasePersistableUriPermission(treeUri, readWriteFlags())
        } catch (_: Exception) {
            // Доступ уже отозван или не выдавался — ничего делать не нужно.
        }
    }

    /**
     * Перепроверяет доступ и открывает папку для операций.
     * Если доступ потерян, возвращается [OpenResult.Failed] с [Problem.PermissionLost].
     */
    fun open(context: Context, treeUri: Uri?): OpenResult {
        val application = context.applicationContext
        if (treeUri == null || !DocumentsContract.isTreeUri(treeUri)) {
            return OpenResult.Failed(Problem.Unavailable("Папка публикаций не выбрана"))
        }
        if (!hasPersistedAccess(application, treeUri)) {
            return OpenResult.Failed(Problem.PermissionLost(MESSAGE_PERMISSION_LOST))
        }
        return try {
            val folder = Folder(application, treeUri)
            folder.revalidate()
            OpenResult.Ready(folder)
        } catch (error: AccessException) {
            OpenResult.Failed(error.problem)
        } catch (_: Exception) {
            OpenResult.Failed(Problem.Unavailable("Папка публикаций недоступна"))
        }
    }

    private fun readWriteFlags(): Int =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
}

/**
 * Открытая папка публикаций.
 *
 * Методы сами перепроверяют постоянный доступ и не бросают исключений наружу:
 * потеря доступа возвращается как [PublicationFolder.Problem.PermissionLost].
 * Напрямую не создаётся — используйте [PublicationFolder.open].
 */
class Folder internal constructor(
    private val context: Context,
    val treeUri: Uri,
) {
    private val resolver get() = context.contentResolver

    /**
     * Создаёт `style/` и `articles/`, если их нет. Существующие папки не меняются.
     * Вызывать перед записью; отсутствие `style/` при чтении ошибкой не считается.
     */
    fun ensureLayout(): PublicationFolder.LayoutResult = try {
        revalidate()
        requireDirectory(PublicationFolder.STYLE_DIRECTORY)
        requireDirectory(PublicationFolder.ARTICLES_DIRECTORY)
        PublicationFolder.LayoutResult.Ready
    } catch (error: PublicationFolder.AccessException) {
        PublicationFolder.LayoutResult.Failed(error.problem)
    } catch (_: Exception) {
        PublicationFolder.LayoutResult.Failed(
            PublicationFolder.Problem.Unavailable("Не удалось подготовить папки публикации")
        )
    }

    /**
     * Читает `style/my-style.md` в UTF-8, не больше [PublicationFolder.MAX_STYLE_BYTES] байт.
     * Отсутствие файла — `StyleRead.Absent`, превышение лимита — `StyleRead.TooLarge`.
     * BOM в начале отбрасывается.
     */
    fun readStyle(): PublicationFolder.StyleRead = try {
        revalidate()
        val styleId = directoryId(PublicationFolder.STYLE_DIRECTORY, create = false)
        val document = if (styleId == null) {
            null
        } else {
            findDocument(styleId, PublicationFolder.STYLE_FILE_NAME)
        }
        if (document == null) {
            PublicationFolder.StyleRead.Absent
        } else {
            val text = readBounded(
                documentUri(document.documentId),
                PublicationFolder.MAX_STYLE_BYTES,
            )
            if (text == null) {
                PublicationFolder.StyleRead.TooLarge(PublicationFolder.MAX_STYLE_BYTES)
            } else {
                PublicationFolder.StyleRead.Present(text.removePrefix("\uFEFF"), document.displayName)
            }
        }
    } catch (error: PublicationFolder.AccessException) {
        PublicationFolder.StyleRead.Failed(error.problem)
    } catch (_: SecurityException) {
        PublicationFolder.StyleRead.Failed(permissionLost())
    } catch (_: Exception) {
        PublicationFolder.StyleRead.Failed(
            PublicationFolder.Problem.Unavailable("Не удалось прочитать my-style.md")
        )
    }

    /** Пишет `style/my-style.md`; при совпадении имени создаёт `my-style (2).md` и т. д. */
    fun writeStyle(markdown: String): PublicationFolder.WriteResult =
        writeNewFile(
            PublicationFolder.STYLE_DIRECTORY,
            PublicationFolder.STYLE_FILE_NAME,
            markdown,
        )

    /** Пишет `articles/<безопасное имя из заголовка>.md`, не перезаписывая существующие. */
    fun writeArticle(title: String, markdown: String): PublicationFolder.WriteResult =
        writeNewFile(
            PublicationFolder.ARTICLES_DIRECTORY,
            safeArticleFileName(title),
            markdown,
        )

    /**
     * Проверяет, что постоянный доступ ещё есть и корневой документ читается.
     * Бросает [PublicationFolder.AccessException] — только для внутреннего использования.
     */
    internal fun revalidate() {
        if (!PublicationFolder.hasPersistedAccess(context, treeUri)) {
            throw PublicationFolder.AccessException(permissionLost())
        }
        val rootId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            throw PublicationFolder.AccessException(
                PublicationFolder.Problem.Unavailable("Папка публикаций недоступна")
            )
        }
        if (queryDisplayName(documentUri(rootId)) == null) {
            throw PublicationFolder.AccessException(
                PublicationFolder.Problem.Unavailable("Папка публикаций недоступна")
            )
        }
    }

    // ---- Внутренние операции --------------------------------------------------

    private fun requireDirectory(name: String) {
        directoryId(name, create = true)
            ?: throw PublicationFolder.AccessException(
                PublicationFolder.Problem.Unavailable("Провайдер не создал папку $name")
            )
    }

    private fun writeNewFile(
        directoryName: String,
        requestedName: String,
        markdown: String,
    ): PublicationFolder.WriteResult {
        return try {
            revalidate()
            val parentId = directoryId(directoryName, create = true)
                ?: throw PublicationFolder.AccessException(
                    PublicationFolder.Problem.Unavailable("Провайдер не создал папку $directoryName")
                )
            val taken = children(parentId).mapTo(HashSet()) { it.displayName }
            val fileName = availableFileName(requestedName, taken)
                ?: throw PublicationFolder.AccessException(
                    PublicationFolder.Problem.Unavailable(
                        "В папке $directoryName нет свободного имени для $requestedName"
                    )
                )
            val created = createFile(parentId, fileName)
            writeAll(created, markdown)
            PublicationFolder.WriteResult.Written(queryDisplayName(created) ?: fileName, created)
        } catch (error: PublicationFolder.AccessException) {
            PublicationFolder.WriteResult.Failed(error.problem)
        } catch (_: SecurityException) {
            PublicationFolder.WriteResult.Failed(permissionLost())
        } catch (_: Exception) {
            PublicationFolder.WriteResult.Failed(
                PublicationFolder.Problem.Unavailable(
                    "Не удалось записать $requestedName; существующие файлы не изменены"
                )
            )
        }
    }

    /** Пишет UTF-8 в только что созданный документ; при сбое удаляет пустышку. */
    private fun writeAll(target: Uri, markdown: String) {
        try {
            val output = resolver.openOutputStream(target, "wt")
                ?: throw IOException("провайдер не дал поток записи")
            output.use {
                it.write(markdown.toByteArray(Charsets.UTF_8))
                it.flush()
            }
        } catch (error: Exception) {
            try {
                DocumentsContract.deleteDocument(resolver, target)
            } catch (_: Exception) {
                // Пустой файл останется, но данные приложения не затронуты.
            }
            if (error is SecurityException) {
                throw PublicationFolder.AccessException(permissionLost())
            }
            throw error
        }
    }

    private data class Child(
        val documentId: String,
        val displayName: String,
        val mimeType: String,
    )

    private fun documentUri(documentId: String): Uri =
        DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)

    private fun children(parentId: String): List<Child> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val result = mutableListOf<Child>()
        try {
            resolver.query(uri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    result += Child(id, name, cursor.getString(2) ?: "")
                }
            }
        } catch (_: SecurityException) {
            throw PublicationFolder.AccessException(permissionLost())
        }
        return result
    }

    /** Id папки [name] в корне дерева; при [create] создаёт её, если её нет. */
    private fun directoryId(name: String, create: Boolean): String? {
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val listing = children(rootId)
        listing.firstOrNull {
            it.displayName == name && it.mimeType == PublicationFolder.MIME_DIRECTORY
        }?.let { return it.documentId }
        listing.firstOrNull {
            it.displayName.equals(name, ignoreCase = true) &&
                it.mimeType == PublicationFolder.MIME_DIRECTORY
        }?.let { return it.documentId }
        if (!create) return null
        val created = try {
            DocumentsContract.createDocument(
                resolver,
                documentUri(rootId),
                PublicationFolder.MIME_DIRECTORY,
                name,
            )
        } catch (_: SecurityException) {
            throw PublicationFolder.AccessException(permissionLost())
        } ?: return null
        return try {
            DocumentsContract.getDocumentId(created)
        } catch (_: Exception) {
            children(rootId).firstOrNull {
                it.displayName.equals(name, ignoreCase = true) &&
                    it.mimeType == PublicationFolder.MIME_DIRECTORY
            }?.documentId
        }
    }

    private fun findDocument(directoryId: String, name: String): Child? {
        val listing = children(directoryId)
            .filter { it.mimeType != PublicationFolder.MIME_DIRECTORY }
        return listing.firstOrNull { it.displayName == name }
            ?: listing.firstOrNull { it.displayName.equals(name, ignoreCase = true) }
    }

    private fun createFile(directoryId: String, fileName: String): Uri {
        val parentUri = documentUri(directoryId)
        // text/markdown знает не каждый провайдер; text/plain — совместимый запас.
        for (mimeType in listOf(
            PublicationFolder.MIME_MARKDOWN,
            PublicationFolder.MIME_PLAIN_TEXT,
        )) {
            try {
                DocumentsContract.createDocument(resolver, parentUri, mimeType, fileName)
                    ?.let { return it }
            } catch (_: SecurityException) {
                throw PublicationFolder.AccessException(permissionLost())
            } catch (_: Exception) {
                // Пробуем следующий MIME-тип.
            }
        }
        throw PublicationFolder.AccessException(
            PublicationFolder.Problem.Unavailable("Провайдер не создал файл $fileName")
        )
    }

    /** Читает UTF-8 с жёстким лимитом; null — файл больше [limit]. */
    private fun readBounded(uri: Uri, limit: Int): String? {
        val input = resolver.openInputStream(uri)
            ?: throw PublicationFolder.AccessException(
                PublicationFolder.Problem.Unavailable("Файл my-style.md недоступен")
            )
        val output = ByteArrayOutputStream()
        var total = 0
        var tooLarge = false
        input.use { stream ->
            val buffer = ByteArray(8 * 1024)
            var read = stream.read(buffer)
            while (read >= 0 && !tooLarge) {
                if (read > 0) {
                    total += read
                    if (total > limit) {
                        tooLarge = true
                    } else {
                        output.write(buffer, 0, read)
                    }
                }
                if (!tooLarge) read = stream.read(buffer)
            }
        }
        return if (tooLarge) null else output.toString(Charsets.UTF_8.name())
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        resolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    } catch (_: SecurityException) {
        throw PublicationFolder.AccessException(permissionLost())
    } catch (_: Exception) {
        null
    }

    private fun permissionLost() =
        PublicationFolder.Problem.PermissionLost(PublicationFolder.MESSAGE_PERMISSION_LOST)
}

/**
 * Безопасное имя статьи: без путей, управляющих и двунаправленных символов,
 * без ведущих точек, не длиннее [PublicationFolder.MAX_NAME_UNITS] единиц и с `.md`.
 */
internal fun safeArticleFileName(title: String): String {
    val cleaned = buildString {
        title.forEach { character ->
            when {
                character.isISOControl() -> append(' ')
                character in '\u202A'..'\u202E' -> Unit
                character in '\u2066'..'\u2069' -> Unit
                character in "/\\:*?\"<>|" -> append(' ')
                else -> append(character)
            }
        }
    }
        .replace(Regex("\\s+"), " ")
        .trim { it == '.' || it.isWhitespace() }
        .takeUnitsBounded(PublicationFolder.MAX_NAME_UNITS)
        .trim { it == '.' || it.isWhitespace() }

    val base = cleaned.ifBlank { PublicationFolder.DEFAULT_ARTICLE_NAME }
    return if (base.endsWith(PublicationFolder.ARTICLE_EXTENSION, ignoreCase = true)) {
        base
    } else {
        base + PublicationFolder.ARTICLE_EXTENSION
    }
}

/** Вставляет суффикс перед расширением: `my-style.md` → `my-style (2).md`. */
internal fun suffixedFileName(fileName: String, counter: Int): String {
    require(counter >= 2) { "Суффикс начинается с 2" }
    val dot = fileName.lastIndexOf('.')
    val suffix = " ($counter)"
    return if (dot > 0) {
        fileName.substring(0, dot) + suffix + fileName.substring(dot)
    } else {
        fileName + suffix
    }
}

/**
 * Первое свободное имя начиная с [requested]. Сравнение без учёта регистра,
 * потому что регистрозависимость провайдеров различается.
 * `null` — перебраны все варианты до [PublicationFolder.MAX_NAME_ATTEMPTS].
 */
internal fun availableFileName(requested: String, taken: Set<String>): String? {
    val existing = taken.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
    for (counter in 1..PublicationFolder.MAX_NAME_ATTEMPTS) {
        val candidate = if (counter == 1) requested else suffixedFileName(requested, counter)
        if (candidate.lowercase(Locale.ROOT) !in existing) return candidate
    }
    return null
}

/** Обрезает строку по числу UTF-16 единиц, не разрывая суррогатную пару. */
private fun String.takeUnitsBounded(limit: Int): String {
    if (length <= limit) return this
    val cut = limit.coerceAtLeast(0)
    val end = if (cut in 1 until length && this[cut - 1].isHighSurrogate()) cut - 1 else cut
    return substring(0, end)
}