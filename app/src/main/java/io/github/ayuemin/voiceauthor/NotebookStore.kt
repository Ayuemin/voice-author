package io.github.ayuemin.voiceauthor

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class Version(val segments: List<Segment>, val reason: String, val createdAt: Long = System.currentTimeMillis())
class Notebook(val id: String = UUID.randomUUID().toString(), var title: String = "Новый документ", val document: Document = Document()) {
    val history = mutableListOf<Version>()
    val suggestions = mutableListOf<TextSuggestion>()
    var requestState = "idle"
    var updatedAt = System.currentTimeMillis()
    var revision = 0L
    fun checkpoint(reason: String) {
        if (history.lastOrNull()?.segments != document.segments) history += Version(document.segments.toList(), reason)
    }
    fun restore(index: Int) {
        val snapshot = history[index].segments.toList()
        checkpoint("Перед восстановлением")
        document.segments.clear()
        document.segments += snapshot
        revision++
        checkpoint("Восстановление версии ${index + 1}")
    }
}

/** Each immutable serialized state crosses the I/O boundary as a String, never as live UI state. */
class NotebookStore(private val root: File) {
    init { require(root.isDirectory || root.mkdirs()) { "Хранилище недоступно" } }
    private fun path(id: String): File {
        require(Regex("[a-zA-Z0-9_-]{1,80}").matches(id))
        return File(root, "$id.json")
    }
    fun save(book: Notebook) = saveSerialized(book.id, encode(book))
    fun saveSerialized(id: String, serialized: String) {
        val atomic = AtomicFile(path(id))
        val stream = atomic.startWrite()
        try {
            stream.write(serialized.toByteArray(Charsets.UTF_8))
            atomic.finishWrite(stream)
        } catch (error: Exception) { atomic.failWrite(stream); throw error }
    }
    fun load(id: String): Notebook = decode(AtomicFile(path(id)).openRead().bufferedReader().use { it.readText() })
    fun all(): List<Notebook> = root.listFiles().orEmpty().filter { it.extension == "json" }.map { load(it.nameWithoutExtension) }.sortedByDescending { it.updatedAt }
    // Soft delete: data and audio are retained, not destroyed by a list action.
    fun trash(id: String) {
        val target = File(root, "trash").also { require(it.isDirectory || it.mkdirs()) }
        require(path(id).renameTo(File(target, "$id.json"))) { "Не удалось переместить в корзину" }
    }
    companion object {
        fun encode(book: Notebook): String = JSONObject().apply {
            put("schemaVersion", 1); put("id", book.id); put("title", book.title)
            put("updatedAt", book.updatedAt); put("revision", book.revision)
            put("segments", segmentsJson(book.document.segments))
            put("events", JSONArray(book.document.events.toList()))
            put("requestState", book.requestState)
            put("suggestions", JSONArray().apply { book.suggestions.forEach { note -> put(JSONObject().apply {
                put("segmentId", note.segmentId); put("start", note.start); put("end", note.end); put("original", note.original)
                put("replacement", note.replacement); put("reason", note.reason); put("category", note.category); put("revision", note.revision)
            }) } })
            put("history", JSONArray().apply { book.history.forEach { version -> put(JSONObject().apply {
                put("reason", version.reason); put("createdAt", version.createdAt); put("segments", segmentsJson(version.segments))
            }) } })
        }.toString()
        fun decode(value: String): Notebook {
            val json = JSONObject(value)
            require(json.getInt("schemaVersion") == 1) { "Неподдерживаемая версия документа" }
            return Notebook(json.getString("id"), json.getString("title")).apply {
                updatedAt = json.getLong("updatedAt"); revision = json.getLong("revision")
                document.segments += readSegments(json.getJSONArray("segments"))
                val events = json.getJSONArray("events")
                requestState = json.optString("requestState", "idle")
                val notes = json.optJSONArray("suggestions") ?: JSONArray()
                for (i in 0 until notes.length()) {
                    val n = notes.getJSONObject(i)
                    suggestions += TextSuggestion(n.getString("segmentId"), n.getInt("start"), n.getInt("end"), n.getString("original"), n.getString("replacement"), n.getString("reason"), n.getString("category"), n.getLong("revision"))
                }
                for (i in 0 until events.length()) document.events += events.getString(i)
                val historyJson = json.getJSONArray("history")
                for (i in 0 until historyJson.length()) {
                    val v = historyJson.getJSONObject(i)
                    history += Version(readSegments(v.getJSONArray("segments")), v.getString("reason"), v.getLong("createdAt"))
                }
            }
        }
        private fun segmentsJson(segments: List<Segment>) = JSONArray().apply {
            segments.forEach { s -> put(JSONObject().apply {
                put("id", s.id); put("text", s.text); put("revision", s.revision); put("origin", s.origin)
                put("processed", s.processed); put("raw", s.raw); put("audio", s.audio ?: JSONObject.NULL)
            }) }
        }
        private fun readSegments(json: JSONArray): List<Segment> = (0 until json.length()).map { i ->
            val s = json.getJSONObject(i)
            Segment(s.getString("id"), s.getString("text"), s.getLong("revision"), s.getString("origin"), s.getBoolean("processed"), s.getString("raw"), if (s.isNull("audio")) null else s.getString("audio"))
        }
    }
}
