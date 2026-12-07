package io.github.ayuemin.voiceauthor

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

/** Independent UI check for the stateless rebuild review surface; no ViewModel involved. */
@RunWith(AndroidJUnit4::class)
class RebuildReviewPanelTest {
    @get:Rule val compose = createComposeRule()

    private val original = "Первый абзац.\n\nВторой абзац."
    private val variant = "Первый абзац.\n\nВторой абзац без повторов."

    private fun attempt(vararg questions: RebuildQuestion): RebuildAttempt =
        RebuildAttempt.create("attempt-1", "book-1", 3, original)
            .withCandidate(variant)
            .withQuestions(questions.toList())

    private fun question(id: String, status: RebuildQuestionStatus = RebuildQuestionStatus.Open) =
        RebuildQuestion(id = id, attemptId = "attempt-1", text = "О чём $id?", entity = "абзац $id", status = status)

    @Test fun showsExactCandidateAndAppliesOnlyOnExplicitTap() {
        var applied = 0
        compose.setContent {
            MaterialTheme {
                RebuildReviewPanel(
                    attempt = attempt(),
                    currentText = original,
                    onApply = { applied++ },
                    onDecline = {},
                    onClarify = {},
                    onAnswerQuestion = { _, _ -> },
                    onDeferQuestion = {},
                )
            }
        }
        compose.onNodeWithText(original).assertExists()
        compose.onNodeWithText(variant).assertExists()
        compose.onNodeWithTag("rebuild-apply").assertIsEnabled()
        assertEquals(0, applied)
        compose.onNodeWithTag("rebuild-apply").performClick()
        assertEquals(1, applied)
    }

    @Test fun conflictKeepsAuthorTextAndDisablesDefaultOverwrite() {
        var declined = 0
        compose.setContent {
            MaterialTheme {
                RebuildReviewPanel(
                    attempt = attempt(),
                    currentText = "Первый абзац.\n\nМой переписанный абзац.",
                    onApply = {},
                    onDecline = { declined++ },
                    onClarify = {},
                    onAnswerQuestion = { _, _ -> },
                    onDeferQuestion = {},
                )
            }
        }
        compose.onNodeWithTag("rebuild-conflict").assertExists()
        compose.onNodeWithText("Мой текст").assertExists()
        compose.onNodeWithText("Первый абзац.\n\nМой переписанный абзац.").assertExists()
        compose.onNodeWithTag("rebuild-apply").assertIsNotEnabled()
        compose.onNodeWithTag("rebuild-decline").performClick()
        assertEquals(1, declined)
    }

    @Test fun clarificationRequiresTextThenBuildsFollowUp() {
        var clarification: String? = null
        compose.setContent {
            MaterialTheme {
                RebuildReviewPanel(
                    attempt = attempt(),
                    currentText = original,
                    onApply = {},
                    onDecline = {},
                    onClarify = { clarification = it },
                    onAnswerQuestion = { _, _ -> },
                    onDeferQuestion = {},
                )
            }
        }
        compose.onNodeWithTag("rebuild-clarify").assertIsNotEnabled()
        compose.onNodeWithTag("rebuild-clarification").performTextInput("короче")
        compose.onNodeWithTag("rebuild-clarify").performClick()
        assertEquals("короче", clarification)
    }

    @Test fun questionNavigationShowsCounterAndAnswersByTextOrVoice() {
        var answered: Pair<String, String>? = null
        var voiced: String? = null
        var deferred: String? = null
        compose.setContent {
            MaterialTheme {
                RebuildReviewPanel(
                    attempt = attempt(question("a"), question("b", RebuildQuestionStatus.Deferred)),
                    currentText = original,
                    onApply = {},
                    onDecline = {},
                    onClarify = {},
                    onAnswerQuestion = { q, text -> answered = q.id to text },
                    onDeferQuestion = { deferred = it.id },
                    onVoiceAnswer = { voiced = it.id },
                )
            }
        }
        compose.onNodeWithTag("rebuild-question-counter").assertTextEquals("1 из 2")
        compose.onNodeWithText("О чём a?").assertExists()
        // Deferred questions stay visible in the open/deferred navigation.
        compose.onNodeWithText("Дальше").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag("rebuild-question-counter").assertTextEquals("2 из 2")
        compose.onNodeWithText("О чём b?").assertExists()
        compose.onNodeWithTag("rebuild-question-status").assertTextEquals("Отложен")
        compose.onNodeWithTag("rebuild-question-voice").performClick()
        assertEquals("b", voiced)
        // Replace text through semantics and fire the click as a semantics action: the soft keyboard
        // resizes the panel, so a coordinate-based tap can land on shifted content.
        compose.onNodeWithTag("rebuild-question-answer").performTextReplacement("второй")
        compose.waitForIdle()
        compose.onNodeWithTag("rebuild-question-submit").assertIsEnabled()
        compose.onNodeWithTag("rebuild-question-submit")
            .performSemanticsAction(SemanticsActions.OnClick)
        assertEquals("b" to "второй", answered)
        compose.onNodeWithTag("rebuild-question-defer").performClick()
        assertEquals("b", deferred)
        // Semantics actions, not coordinate taps: dismissing the IME relayouts the panel.
        compose.onNodeWithText("Назад").performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithTag("rebuild-question-counter").assertTextEquals("1 из 2")
    }

    @Test fun terminalAttemptHidesDecisionControls() {
        val declined = attempt().decline("передумал")
        compose.setContent {
            MaterialTheme {
                RebuildReviewPanel(
                    attempt = declined,
                    currentText = original,
                    onApply = {},
                    onDecline = {},
                    onClarify = {},
                    onAnswerQuestion = { _, _ -> },
                    onDeferQuestion = {},
                )
            }
        }
        // The status appears in the header and in the terminal note; pin the header node.
        compose.onNodeWithTag("rebuild-status").assertTextEquals("Не применено")
        compose.onNodeWithText("передумал").assertExists()
        compose.onNodeWithTag("rebuild-apply").assertDoesNotExist()
        compose.onNodeWithTag("rebuild-decline").assertDoesNotExist()
    }
}
