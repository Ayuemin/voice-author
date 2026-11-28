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
        compose.onNodeWithText("Новый документ").performClick()
        compose.onNodeWithTag("editor").performTextInput("## Ручной заголовок\nПрога оказалась толковой.")
        compose.waitUntil(10000) { compose.onAllNodesWithText("Сохранено").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Библиотека").performClick()
        compose.onNodeWithText("Новый документ").assertExists()
        compose.onNodeWithTag("document-row-0").performClick()
        compose.onNodeWithTag("editor").assertTextContains("Прога оказалась толковой.")
        compose.onNodeWithContentDescription("Чтение").performClick()
        compose.onNodeWithTag("reading").assertExists()
    }
}
