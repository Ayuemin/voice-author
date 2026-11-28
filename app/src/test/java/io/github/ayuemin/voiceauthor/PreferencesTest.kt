package io.github.ayuemin.voiceauthor

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class) @Config(sdk = [35])
class PreferencesTest {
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
