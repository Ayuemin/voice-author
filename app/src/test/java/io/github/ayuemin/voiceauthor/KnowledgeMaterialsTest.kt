package io.github.ayuemin.voiceauthor

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class KnowledgeMaterialsTest {

    private val context get() = RuntimeEnvironment.getApplication()
    private lateinit var sourceDirectory: File

    @Before fun setUp() {
        sourceDirectory = File(context.cacheDir, "knowledge-sources").also { it.mkdirs() }
        FakeDocuments.sourceDirectory = sourceDirectory
        FakeDocuments.mimeTypes.clear()
        Robolectric.setupContentProvider(FakeDocuments::class.java, AUTHORITY)
        clearLibrary()
    }

    @After fun tearDown() {
        clearLibrary()
        sourceDirectory.deleteRecursively()
    }

    @Test fun importCopiesBoundedUtf8AndLabelIsUiSafe() {
        val uri = source("Конспект.md", "# Заметки\n\nТекст материала.", "text/markdown")
        val result = KnowledgeMaterials.importDocument(context, uri)
        assertTrue(result is KnowledgeMaterials.ImportResult.Added)
        val material = (result as KnowledgeMaterials.ImportResult.Added).material
        assertEquals("Конспект.md", material.label)
        assertEquals(KnowledgeFormat.MARKDOWN, material.format)
        assertEquals("# Заметки\n\nТекст материала.", KnowledgeMaterials.read(context, material.id))
        assertEquals(listOf(material), KnowledgeMaterials.list(context))
    }

    @Test fun rejectsUnknownTypeEmptyAndOversizedDocuments() {
        val binary = source("данные.pdf", "%PDF-1.4", "application/pdf")
        assertTrue(KnowledgeMaterials.importDocument(context, binary) is KnowledgeMaterials.ImportResult.Rejected)
        val empty = source("пусто.txt", "", "text/plain")
        assertTrue(KnowledgeMaterials.importDocument(context, empty) is KnowledgeMaterials.ImportResult.Rejected)
        val oversize = source("большой.txt", "x".repeat(KnowledgeMaterials.MAX_MATERIAL_BYTES + 1), "text/plain")
        assertTrue(KnowledgeMaterials.importDocument(context, oversize) is KnowledgeMaterials.ImportResult.Rejected)
        assertTrue(KnowledgeMaterials.list(context).isEmpty())
    }

    @Test fun corruptPrivateFileIsIgnoredNotShownAsEmpty() {
        val added = addMaterial("a.md", "Полезный текст")
        val file = materialFile(added)
        file.writeBytes(byteArrayOf(0xC3.toByte(), 0x28)) // malformed UTF-8
        assertNull(KnowledgeMaterials.read(context, added.id))
        assertEquals(emptyList<String>(), KnowledgeMaterials.contextMaterials(context, listOf(added.id)))
    }

    @Test fun selectionIsDeterministicAndOnlyExplicitKnownIdsAreUsed() {
        val first = addMaterial("a.md", "Первый")
        val second = addMaterial("b.txt", "Второй")
        val third = addMaterial("c.md", "Третий")
        val ids = listOf(third.id, "unknown-id", first.id, third.id, "  ")
        assertEquals(listOf(third.id, first.id), KnowledgeMaterials.enabled(context, ids).map { it.id })
        assertEquals(listOf("Третий", "Первый"), KnowledgeMaterials.contextMaterials(context, ids))
        // Nothing is appended implicitly; the untouched second material never appears.
        assertEquals(listOf("Первый"), KnowledgeMaterials.contextMaterials(context, listOf(first.id)))
        assertTrue(KnowledgeMaterials.contextMaterials(context, emptyList()).isEmpty())
        assertEquals(listOf(second.id), KnowledgeMaterials.enabled(context, listOf(second.id)).map { it.id })
    }

    @Test fun preferencesSelectionFeedsContextWithoutExtraWork() {
        val a = addMaterial("a.md", "Альфа")
        val b = addMaterial("b.md", "Бета")
        val preferences = AppPreferences(knowledgeMaterialIds = listOf(b.id, a.id))
        assertEquals(listOf("Бета", "Альфа"), KnowledgeMaterials.contextMaterials(context, preferences))
    }

    @Test fun contextRespectsTotalByteCapAndSkipsWhatDoesNotFit() {
        // 128K Cyrillic characters are exactly 256 KB of UTF-8 text per document.
        val chunk = "Ж".repeat(KnowledgeMaterials.MAX_MATERIAL_BYTES / 4)
        val ids = (1..9).map { addMaterial("part$it.md", chunk).id }
        val items = KnowledgeMaterials.contextMaterials(context, ids)
        // The 2 MB context cap fits eight whole documents; the ninth is skipped, not cut.
        assertEquals(8, items.size)
        assertEquals(chunk, items.first())
        val tail = addMaterial("tail.md", "хвост")
        val withTail = KnowledgeMaterials.contextMaterials(context, ids + tail.id)
        assertEquals(8, withTail.size)
        assertFalse(withTail.contains("хвост"))
    }

    @Test fun deleteRemovesMaterialAndSelectionLookupStopsSeeingIt() {
        val material = addMaterial("a.md", "Текст")
        assertTrue(KnowledgeMaterials.delete(context, material.id))
        assertFalse(materialFile(material).exists())
        assertTrue(KnowledgeMaterials.list(context).isEmpty())
        assertEquals(emptyList<String>(), KnowledgeMaterials.contextMaterials(context, listOf(material.id)))
        assertFalse(KnowledgeMaterials.delete(context, material.id))
        assertFalse(KnowledgeMaterials.delete(context, "../../etc/passwd"))
    }

    @Test fun labelAndDecodeHelpersAreStrict() {
        assertEquals("Материал", safeMaterialLabel(null))
        assertEquals("Материал", safeMaterialLabel("   ...  "))
        assertEquals("a b b.md", safeMaterialLabel("a/b\\b.md"))
        assertEquals("safe.md", safeMaterialLabel("safe\u202E.md"))
        assertTrue(safeMaterialLabel("x".repeat(500)).length <= KnowledgeMaterials.MAX_LABEL_UNITS)

        assertEquals("текст", decodeMaterialText("текст".toByteArray()))
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        assertEquals("текст", decodeMaterialText(bom + "текст".toByteArray()))
        assertNull(decodeMaterialText(ByteArray(0)))
        assertNull(decodeMaterialText("   ".toByteArray()))
        assertNull(decodeMaterialText("текст\u0000хвост".toByteArray()))
        assertNull(decodeMaterialText(byteArrayOf(0xC3.toByte(), 0x28)))
        assertNull(decodeMaterialText("x".repeat(11).toByteArray(), limit = 10))

        assertEquals(KnowledgeFormat.MARKDOWN, materialFormat("a.MD", "text/plain"))
        assertEquals(KnowledgeFormat.MARKDOWN, materialFormat("a", "text/markdown"))
        assertEquals(KnowledgeFormat.TEXT, materialFormat("a.txt", null))
        assertEquals(KnowledgeFormat.TEXT, materialFormat(null, "text/plain; charset=utf-8"))
        assertNull(materialFormat("a.pdf", "application/pdf"))
    }

    // ---- Helpers --------------------------------------------------------------

    private fun addMaterial(name: String, text: String): KnowledgeMaterial {
        val result = KnowledgeMaterials.importDocument(context, source(name, text, "text/plain"))
        return (result as KnowledgeMaterials.ImportResult.Added).material
    }

    private fun materialFile(material: KnowledgeMaterial): File =
        File(File(context.filesDir, "knowledge-materials"), material.fileName)

    private fun clearLibrary() {
        val dir = File(context.filesDir, "knowledge-materials")
        dir.deleteRecursively()
    }

    private fun source(name: String, text: String, mime: String): Uri {
        sourceDirectory.mkdirs()
        File(sourceDirectory, name).writeText(text)
        FakeDocuments.mimeTypes[name] = mime
        return Uri.parse("content://$AUTHORITY/document/${Uri.encode(name)}")
    }

    class FakeDocuments : ContentProvider() {
        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? {
            val file = fileFor(uri) ?: return null
            val columns: Array<String> = projection?.let { names ->
                Array(names.size) { index -> names[index] }
            } ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            val row = Array<Any?>(columns.size) { index ->
                when (columns[index]) {
                    OpenableColumns.DISPLAY_NAME -> file.name
                    OpenableColumns.SIZE -> file.length()
                    else -> null
                }
            }
            return MatrixCursor(columns).apply { addRow(row) }
        }

        override fun getType(uri: Uri): String =
            uri.lastPathSegment?.let { mimeTypes[it] } ?: "application/octet-stream"

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            val file = fileFor(uri) ?: return null
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

        private fun fileFor(uri: Uri): File? {
            // lastPathSegment is already percent-decoded.
            val name = uri.lastPathSegment ?: return null
            return File(sourceDirectory, name).takeIf { it.isFile }
        }

        companion object {
            var sourceDirectory: File = File("")
            val mimeTypes = HashMap<String, String>()
        }
    }

    private companion object {
        const val AUTHORITY = "io.github.ayuemin.voiceauthor.testdocuments"
    }
}
