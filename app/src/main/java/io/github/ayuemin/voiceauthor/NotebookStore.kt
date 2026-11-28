package io.github.ayuemin.voiceauthor

import java.io.File
import java.util.UUID

data class Version(val segments: List<Segment>, val reason: String, val createdAt: Long = System.currentTimeMillis())
class Notebook(val id: String = UUID.randomUUID().toString(), var title: String = "Новый документ", val document: Document = Document()) {
    val history = mutableListOf<Version>()
    fun checkpoint(reason: String) { }
    fun restore(index: Int) { }
}
class NotebookStore(private val root: File) {
    fun save(book: Notebook) { }
    fun load(id: String): Notebook = Notebook(id)
}
