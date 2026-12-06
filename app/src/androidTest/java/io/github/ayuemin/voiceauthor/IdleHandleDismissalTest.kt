package io.github.ayuemin.voiceauthor

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IdleHandleDismissalTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    @Test fun idleDismissalKeepsDocumentAndRefocusesOnTap() {
        compose.waitUntil(10_000) { !compose.activity.author.loading }
        compose.onNodeWithTag("new-document").performClick()
        val editor = compose.onNodeWithTag("editor")
        editor.performTextInput("До паузы")
        compose.mainClock.autoAdvance = false
        try {
            editor.performTouchInput { click() }
            compose.mainClock.advanceTimeBy(1_000)
            editor.assertIsFocused()
            compose.mainClock.advanceTimeBy(IDLE_DISMISS_MS)
            editor.assertIsNotFocused().assertTextEquals("До паузы")
        } finally {
            compose.mainClock.autoAdvance = true
        }
        editor.performTouchInput { click() }
        editor.assertIsFocused()
    }
}
