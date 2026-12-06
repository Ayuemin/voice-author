package io.github.ayuemin.voiceauthor

import android.content.Context
import org.json.JSONObject

data class AppPreferences(
    val theme: String = "system", val fontSize: Float = 20f, val lineHeight: Float = 1.65f,
    val font: String = "serif", val animation: Boolean = true, val saveAudio: Boolean = false,
    val profile: String = "", val modelId: String = "", val language: String = "ru-RU",
    val endpoint: String = "", val correctionModel: String = "",
    val userPrompt: String = "", val authorWords: String = "", val technicalWords: String = "",
    val includeNotes: Boolean = true,
    val suggestionPrompt: String = ""
) {
    fun protectedWords(): List<String> = (authorWords.lines() + technicalWords.lines().flatMap { it.split('=') }).map { it.trim() }.filter { it.isNotBlank() }.distinct()
    fun save(context: Context) {
        val json = JSONObject().apply {
            put("theme", theme); put("fontSize", fontSize); put("lineHeight", lineHeight); put("font", font)
            put("animation", animation); put("saveAudio", saveAudio); put("profile", profile); put("modelId", modelId)
            put("language", language); put("endpoint", endpoint); put("correctionModel", correctionModel)
            put("userPrompt", userPrompt); put("suggestionPrompt", suggestionPrompt); put("authorWords", authorWords); put("technicalWords", technicalWords); put("includeNotes", includeNotes)
        }
        check(context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString("json", json.toString()).commit()) { "Настройки не сохранены" }
    }
    companion object {
        fun read(context: Context): AppPreferences {
            val stored = context.getSharedPreferences("settings", Context.MODE_PRIVATE).getString("json", null) ?: return AppPreferences()
            val j = JSONObject(stored)
            return AppPreferences(j.optString("theme", "system"), j.optDouble("fontSize", 20.0).toFloat().coerceIn(14f, 34f), j.optDouble("lineHeight", 1.65).toFloat().coerceIn(1.2f, 2.2f), j.optString("font", "serif"), j.optBoolean("animation", true), j.optBoolean("saveAudio", false), j.optString("profile"), j.optString("modelId"), j.optString("language", "ru-RU"), j.optString("endpoint"), j.optString("correctionModel"), j.optString("userPrompt"), j.optString("authorWords"), j.optString("technicalWords"), j.optBoolean("includeNotes", true), suggestionPrompt = j.optString("suggestionPrompt"))
        }
    }
}
