package io.github.ayuemin.voiceauthor

import androidx.compose.ui.test.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertTrue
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
        val tools = listOf("Обработать текст", "Форматирование", "Замечания", "Новая строка", "Новый абзац")
            .map { compose.onNodeWithContentDescription(it).fetchSemanticsNode().boundsInRoot }
        val record = compose.onNodeWithTag("record").fetchSemanticsNode().boundsInRoot
        assertTrue("Editing controls must stay together on the left", tools.zipWithNext().all { (left, right) -> left.right <= right.left })
        val minGapPx = 15.5f * compose.activity.resources.displayMetrics.density
        assertTrue("Recording needs a gap from the paragraph button", record.left - tools.last().right >= minGapPx || record.top - tools.last().bottom >= minGapPx)
        compose.onNodeWithTag("editor").performTextInput("## Ручной заголовок\nПрога оказалась толковой.")
        compose.waitUntil(10000) { compose.onAllNodesWithText("Сохранено").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Библиотека").performClick()
        compose.onNodeWithTag("library-drawer-sheet").assertIsDisplayed()
        compose.onNodeWithTag("library-search").assertIsDisplayed()
        compose.onNodeWithTag("new-document").assertIsDisplayed()
        compose.onNodeWithTag("document-row-0").assertExists()
        compose.onNodeWithTag("document-row-0").performClick()
        compose.onNodeWithTag("library-drawer-sheet").assertDoesNotExist()
        val edgePx = 16f * compose.activity.resources.displayMetrics.density
        compose.onNodeWithTag("writing-workspace").performTouchInput {
            swipe(Offset(edgePx, center.y), Offset(width * 0.75f, center.y), durationMillis = 450)
        }
        compose.onNodeWithTag("library-drawer-sheet").assertIsDisplayed()
        compose.onNodeWithContentDescription("К документу").performClick()
        compose.onNodeWithTag("editor").assertTextEquals("## Ручной заголовок\nПрога оказалась толковой.")
        compose.onNodeWithContentDescription("Меню").performClick()
        compose.onNodeWithText("Замечания").assertDoesNotExist()
        compose.onNodeWithText("Форматирование").assertDoesNotExist()
        compose.onNodeWithText("Экспорт статьи").assertExists()
        compose.onNodeWithText("Переименовать").performClick()
        compose.onNodeWithText("Отмена").performClick()
        compose.onNodeWithContentDescription("Чтение").performClick()
        compose.onNodeWithTag("reading").assertExists()
        compose.onNodeWithContentDescription("Меню").performClick()
        compose.onNodeWithText("Экспорт статьи").assertExists()
        compose.onNodeWithText("Форматирование").assertDoesNotExist()
        compose.onNodeWithText("Замечания").assertDoesNotExist()
        compose.onNodeWithText("Настройки").assertDoesNotExist()
        compose.onNodeWithText("STT и модели").assertDoesNotExist()
        compose.onNodeWithText("Диагностика").assertDoesNotExist()
        compose.onNodeWithText("Экспорт статьи").performClick()
        compose.onNodeWithText("Сохранить Markdown").assertExists()
        compose.onNodeWithText("Закрыть").performClick()
        compose.runOnIdle { compose.activity.author.microphoneDenied() }
        compose.onNodeWithContentDescription("Библиотека").performClick()
        compose.onNodeWithContentDescription("Настройки").performClick()
        compose.onNodeWithText("Диагностика").performScrollTo().performClick()
        compose.onNodeWithText("Выгрузить в файл").assertIsEnabled()
        compose.onNodeWithText("Скопировать в буфер обмена").assertIsEnabled()
        compose.onNodeWithText("Очистить").assertIsEnabled()
        compose.onNodeWithText("Очистить").performClick()
        compose.onNodeWithText("Очистить журнал диагностики?").assertIsDisplayed()
    }

    @Test fun settingsAreGroupedAndPageDesignHasLiveControls() {
        compose.waitUntil(10000) { !compose.activity.author.loading }
        compose.onNodeWithContentDescription("Настройки").performClick()
        compose.onNodeWithText("Оформление").assertIsDisplayed().performClick()
        compose.onNodeWithText("Предпросмотр").assertIsDisplayed()
        compose.onNodeWithText("Старая бумага").performScrollTo().performClick().assertIsSelected()
        compose.onNodeWithText("Сохранить оформление").performScrollTo().performClick()
        compose.runOnIdle { org.junit.Assert.assertEquals(PageStyle.Paper, compose.activity.author.preferences.pageArtwork.style) }
        compose.onNodeWithText("Корректор и промпты").performScrollTo().performClick()
        compose.onNodeWithText("Промпт замечаний").performScrollTo().assertIsDisplayed()
        compose.onNodeWithContentDescription("Назад").performClick()
        compose.onNodeWithText("Экспорт").performScrollTo().performClick()
        compose.onNodeWithText("Параметры экспорта").assertIsDisplayed()
        compose.onNodeWithText("Сохранять авторские пометки").assertIsDisplayed()
        compose.onNodeWithText("Сохранить Markdown").assertDoesNotExist()
    }
}
