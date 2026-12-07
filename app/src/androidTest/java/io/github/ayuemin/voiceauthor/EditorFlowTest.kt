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
        // The page work area, not the whole workspace, starts an opening swipe.
        compose.onNodeWithTag("page-region").performTouchInput {
            swipe(Offset(width * 0.10f, center.y), Offset(width * 0.90f, center.y), durationMillis = 450)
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

    /**
     * Opens the drawer with a rightward swipe that starts at 10%, 50% and 75% of the text
     * region width, in editing and in reading mode. Vertical movement and long-press
     * selection must not be claimed by the drawer.
     */
    @Test fun libraryDrawerOpensFromAnywhereInTextRegion() {
        compose.waitUntil(10000) { !compose.activity.author.loading }
        compose.onNodeWithTag("new-document").performClick()
        compose.onNodeWithTag("editor").assertExists()
        // Non-empty content makes the vertical scroll and the long-press selection meaningful.
        compose.onNodeWithTag("editor").performTextInput("Строка для проверки жестов. Вторая строка для прокрутки.")

        // A fast swipe so the fling threshold still opens the drawer from 75%, where only
        // a quarter of the region width is left to travel.
        listOf(0.10f, 0.50f, 0.75f).forEach { fraction ->
            compose.onNodeWithTag("page-region").performTouchInput {
                swipe(
                    Offset(width * fraction, center.y),
                    Offset(width * 0.95f, center.y),
                    durationMillis = 100,
                )
            }
            compose.onNodeWithTag("library-drawer-sheet").assertIsDisplayed()
            compose.onNodeWithContentDescription("К документу").performClick()
            compose.waitUntil(5000) {
                compose.onAllNodesWithTag("library-drawer-sheet").fetchSemanticsNodes().isEmpty()
            }
        }

        // A vertical drag scrolls the editor instead of opening the drawer.
        compose.onNodeWithTag("page-region").performTouchInput {
            swipe(Offset(center.x, height * 0.75f), Offset(center.x, height * 0.25f), durationMillis = 300)
        }
        compose.onNodeWithTag("library-drawer-sheet").assertDoesNotExist()

        // Long press belongs to text selection, not to the drawer gesture.
        compose.onNodeWithTag("page-region").performTouchInput { longClick(center) }
        compose.onNodeWithTag("library-drawer-sheet").assertDoesNotExist()
        // Clear the selection/cursor state before switching modes so no floating toolbar sits
        // over the header buttons on the next step.
        compose.onNodeWithTag("page-region").performTouchInput { click(Offset(center.x, height * 0.2f)) }

        // Reading mode uses the same page work area. Start in the page margin: the selectable
        // TextView legitimately owns gestures over the text itself (selection/copy), so the
        // drawer must not fight it there.
        compose.onNodeWithContentDescription("Чтение").performClick()
        compose.onNodeWithTag("reading").assertExists()
        compose.onNodeWithTag("page-region").performTouchInput {
            swipe(Offset(8f, center.y), Offset(width * 0.95f, center.y), durationMillis = 100)
        }
        compose.onNodeWithTag("library-drawer-sheet").assertIsDisplayed()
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
