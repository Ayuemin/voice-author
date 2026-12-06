package io.github.ayuemin.voiceauthor

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class EditorFlowTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    @Test fun createEditSaveReadAndReturnToLibrary() {
        compose.waitUntil(10000) { !compose.activity.author.loading }
        compose.onNodeWithTag("new-document").performClick()
        compose.onNodeWithContentDescription("Открыть боковую панель").assertDoesNotExist()
        compose.onNodeWithTag("editor").performTextInput("## Ручной заголовок\nПрога оказалась толковой.")
        compose.waitUntil(10000) { compose.onAllNodesWithText("Сохранено").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Библиотека").performClick()
        compose.onNodeWithTag("document-row-0").assertExists()
        compose.onNodeWithTag("document-row-0").performClick()
        compose.onNodeWithTag("editor").assertTextEquals("## Ручной заголовок\nПрога оказалась толковой.")
        compose.onNodeWithContentDescription("Чтение").performClick()
        compose.onNodeWithTag("reading").assertExists()
        compose.onNodeWithContentDescription("Меню").performClick()
        compose.onNodeWithText("Экспорт").assertExists()
        compose.onNodeWithText("Форматирование").assertExists()
    }
}
