package io.github.ayuemin.voiceauthor

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class AppPreferences(
    val theme: String = "system", val fontSize: Float = 20f, val lineHeight: Float = 1.65f,
    val font: String = "serif", val animation: Boolean = true, val saveAudio: Boolean = false,
    val profile: String = "", val modelId: String = "", val language: String = "ru-RU",
    val endpoint: String = "", val correctionModel: String = "",
    val userPrompt: String = "", val authorWords: String = "", val technicalWords: String = "",
    val includeNotes: Boolean = true,
    val suggestionPrompt: String = "",
    val pageArtwork: PageArtworkSettings = PageArtworkSettings(),
    val pageMargins: Float = 24f,
    val customPage: Boolean = false,
    val readingSizeAdjustment: Float = 0f,
    val networkEditorEnabled: Boolean = false,
    val editorSystemPrompt: String = "",
    val publicationTreeUri: String = "",
    val knowledgeMaterialIds: List<String> = emptyList(),
) {
    fun protectedWords(): List<String> = (authorWords.lines() + technicalWords.lines().flatMap { it.split('=') }).map { it.trim() }.filter { it.isNotBlank() }.distinct()
    /** Trimmed, duplicate-free selection in author order; repeated saves therefore write byte-identical JSON. */
    fun normalizedKnowledgeMaterialIds(): List<String> = knowledgeMaterialIds.map { it.trim() }.filter { it.isNotBlank() }.distinct()
    fun save(context: Context) {
        val json = JSONObject().apply {
            put("theme", theme); put("fontSize", fontSize); put("lineHeight", lineHeight); put("font", font)
            put("animation", animation); put("saveAudio", saveAudio); put("profile", profile); put("modelId", modelId)
            put("language", language); put("endpoint", endpoint); put("correctionModel", correctionModel)
            put("userPrompt", userPrompt); put("suggestionPrompt", suggestionPrompt); put("authorWords", authorWords); put("technicalWords", technicalWords); put("includeNotes", includeNotes)
            put("pageStyle", pageArtwork.style.name); put("pageImage", pageArtwork.customImagePath)
            put("pageZoom", pageArtwork.zoom.toDouble()); put("pageX", pageArtwork.offsetX.toDouble()); put("pageY", pageArtwork.offsetY.toDouble())
            put("pageLightScrim", pageArtwork.lightScrim.toDouble()); put("pageDarkScrim", pageArtwork.darkScrim.toDouble())
            put("pageMargins", pageMargins.toDouble()); put("customPage", customPage); put("readingSizeAdjustment", readingSizeAdjustment.toDouble())
            put("networkEditorEnabled", networkEditorEnabled); put("editorSystemPrompt", editorSystemPrompt); put("publicationTreeUri", publicationTreeUri)
            put("knowledgeMaterialIds", JSONArray(normalizedKnowledgeMaterialIds()))
        }
        check(context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString("json", json.toString()).commit()) { "Настройки не сохранены" }
    }
    companion object {
        fun read(context: Context): AppPreferences {
            val stored = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("json", null) ?: return AppPreferences()
            val j = JSONObject(stored)
            return AppPreferences(j.optString("theme", "system"), j.optDouble("fontSize", 20.0).toFloat().coerceIn(14f, 34f), j.optDouble("lineHeight", 1.65).toFloat().coerceIn(1.2f, 2.2f), j.optString("font", "serif"), j.optBoolean("animation", true), j.optBoolean("saveAudio", false), j.optString("profile"), j.optString("modelId"), j.optString("language", "ru-RU"), j.optString("endpoint"), j.optString("correctionModel"), j.optString("userPrompt"), j.optString("authorWords"), j.optString("technicalWords"), j.optBoolean("includeNotes", true), suggestionPrompt = j.optString("suggestionPrompt"),
                pageArtwork = PageArtworkSettings(
                    style = PageStyle.entries.find { it.name == j.optString("pageStyle") } ?: PageStyle.Theme,
                    customImagePath = j.optString("pageImage").ifBlank { null },
                    zoom = j.optDouble("pageZoom", 1.0).toFloat(),
                    offsetX = j.optDouble("pageX", 0.0).toFloat(), offsetY = j.optDouble("pageY", 0.0).toFloat(),
                    lightScrim = j.optDouble("pageLightScrim", PageArtwork.DEFAULT_LIGHT_SCRIM.toDouble()).toFloat(),
                    darkScrim = j.optDouble("pageDarkScrim", PageArtwork.DEFAULT_DARK_SCRIM.toDouble()).toFloat(),
                ).normalized(),
                pageMargins = j.optDouble("pageMargins", 24.0).toFloat().coerceIn(12f, 44f),
                customPage = j.optBoolean("customPage", false),
                readingSizeAdjustment = j.optDouble("readingSizeAdjustment", 0.0).toFloat().coerceIn(0f, 12f),
                networkEditorEnabled = j.optBoolean("networkEditorEnabled", false),
                editorSystemPrompt = j.optString("editorSystemPrompt"),
                publicationTreeUri = j.optString("publicationTreeUri"),
                knowledgeMaterialIds = readKnowledgeMaterialIds(j),
            )
        }

        private fun readKnowledgeMaterialIds(j: JSONObject): List<String> {
            val array = j.optJSONArray("knowledgeMaterialIds") ?: return emptyList()
            return (0 until array.length()).map { array.optString(it) }
                .map { it.trim() }.filter { it.isNotBlank() }.distinct()
        }
    }
}
