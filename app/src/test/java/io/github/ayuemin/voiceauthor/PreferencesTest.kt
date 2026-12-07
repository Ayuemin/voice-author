package io.github.ayuemin.voiceauthor

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class PreferencesTest {
    @Test fun pageDesignPersistsIndependentlyFromApplicationTheme() {
        val context = RuntimeEnvironment.getApplication()
        val settings = context.getSharedPreferences("settings", 0)
        settings.edit().clear().commit()
        try {
            val p = AppPreferences(theme = "dark", font = "mono", fontSize = 23f,
                pageArtwork = PageArtworkSettings(style = PageStyle.Paper, zoom = 1.8f, offsetX = 0.4f),
                pageMargins = 32f, readingSizeAdjustment = 6f)
            p.save(context)
            assertEquals(p, AppPreferences.read(context))
            assertEquals(PageStyle.Paper, AppPreferences.read(context).activeArtwork().style)
        } finally { settings.edit().clear().commit() }
    }

    @Test fun previousPromptSurvivesUpgradeAndNewPromptPersistsSeparately() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences("settings", 0)
        preferences.edit().putString("json", """{"userPrompt":"Учитывай паузы"}""").commit()
        try {
            val migrated = AppPreferences.read(context)
            assertEquals("Учитывай паузы", migrated.userPrompt)
            assertEquals("", migrated.suggestionPrompt)
            migrated.copy(suggestionPrompt = "Отмечай только оговорки").save(context)
            val reloaded = AppPreferences.read(context)
            assertEquals("Учитывай паузы", reloaded.userPrompt)
            assertEquals("Отмечай только оговорки", reloaded.suggestionPrompt)
        } finally { preferences.edit().clear().commit() }
    }

    @Test fun nondefaultProfileThemeAndDictionaryPersistWithoutCreatingNetworkFallback() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("settings", 0).edit().clear().commit()
        try {
            val p = AppPreferences(theme = "dark", fontSize = 28f, lineHeight = 1.9f, animation = false, saveAudio = true, profile = "vosk-words", modelId = "user-model", authorWords = "сплошняковый", technicalWords = "Hermes=Hermes", endpoint = "https://example.org/v1")
            p.save(context)
            assertEquals(p, AppPreferences.read(context))
            AppPreferences.read(context).copy(profile = "", modelId = "").save(context)
            assertEquals("", AppPreferences.read(context).profile)
            assertTrue(AppPreferences.read(context).protectedWords().contains("Hermes"))
        } finally { context.getSharedPreferences("settings", 0).edit().clear().commit() }
    }
}
