package io.github.ayuemin.voiceauthor

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Stateless review surface for one [RebuildAttempt]. Every action is an explicit callback: the
 * panel owns only the clarification draft, the answer drafts and the selected question. The exact
 * [RebuildAttempt.original] and [RebuildAttempt.candidate] are shown verbatim, and nothing is ever
 * applied as a side effect of recomposition, navigation or answering a question.
 *
 * Props:
 * - [attempt] — the attempt to review, including its visible questions and terminal status.
 * - [currentText] — the live editor text; used only to detect a conflict preview.
 * - [onApply] — the author pressed "Применить"; called only when there is no conflict.
 * - [onDecline] — the author pressed "Не применять".
 * - [onClarify] — the author submitted clarification text for a follow-up rebuild.
 * - [onAnswerQuestion] — an answer text for the currently selected question.
 * - [onDeferQuestion] — "Оставить как есть": the question stays open/deferred without an answer.
 * - [onVoiceAnswer] — optional dictation entry point for the current question's answer.
 *
 * Test tags pinpoint the interactive nodes: the header status label, the question counter, the
 * current question status, and the voice entry button (exactly one node per tag).
 */
@Composable
internal fun RebuildReviewPanel(
    attempt: RebuildAttempt,
    currentText: String,
    onApply: () -> Unit,
    onDecline: () -> Unit,
    onClarify: (String) -> Unit,
    onAnswerQuestion: (RebuildQuestion, String) -> Unit,
    onDeferQuestion: (RebuildQuestion) -> Unit,
    onVoiceAnswer: ((RebuildQuestion) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val pending = attempt.status == RebuildStatus.Pending
    val conflict = pending && hasConflict(attempt, currentText)
    var clarification by rememberSaveable(attempt.id) { mutableStateOf("") }

    Column(
        modifier.fillMaxWidth().imePadding(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Проверить переделку", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Исходный текст и вариант редактора показаны без изменений",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                rebuildStatusLabel(attempt.status),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.testTag("rebuild-status")
            )
        }

        if (!pending) {
            TerminalNote(attempt)
        } else if (conflict) {
            ConflictPreview(attempt, currentText)
        } else {
            TextPreview("Исходный текст", attempt.original)
            val candidate = attempt.candidate
            if (candidate == null) {
                Text(
                    "Вариант ещё не получен. Применять нечего.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                TextPreview("Вариант редактора", candidate)
            }
        }

        if (pending) {
            Button(
                onClick = onApply,
                enabled = attempt.candidate != null && !conflict,
                modifier = Modifier.fillMaxWidth().testTag("rebuild-apply")
            ) { Text("Применить") }

            OutlinedTextField(
                value = clarification,
                onValueChange = { clarification = it },
                label = { Text("Что уточнить") },
                placeholder = { Text("Например: короче и без повторов") },
                supportingText = { Text("Уточнение уйдёт редактору вместе с текущим исходником") },
                minLines = 2,
                maxLines = 5,
                modifier = Modifier.fillMaxWidth().testTag("rebuild-clarification")
            )
            Button(
                onClick = { onClarify(clarification) },
                enabled = clarification.isNotBlank() && attempt.candidate != null,
                modifier = Modifier.fillMaxWidth().testTag("rebuild-clarify")
            ) { Text("Уточнить и переделать") }
            TextButton(
                onClick = onDecline,
                modifier = Modifier.fillMaxWidth().testTag("rebuild-decline")
            ) { Text("Не применять") }

            QuestionSection(
                attemptId = attempt.id,
                questions = attempt.questions.filter {
                    it.visible && (it.status == RebuildQuestionStatus.Open || it.status == RebuildQuestionStatus.Deferred)
                },
                onAnswerQuestion = onAnswerQuestion,
                onDeferQuestion = onDeferQuestion,
                onVoiceAnswer = onVoiceAnswer
            )
        }
    }
}

/**
 * Mirrors [RebuildAttempt.applyPending] without mutating anything: a divergence before or inside
 * the baseline is a conflict, an appended suffix is not.
 */
private fun hasConflict(attempt: RebuildAttempt, currentText: String): Boolean {
    if (attempt.status != RebuildStatus.Pending) return false
    val candidate = attempt.candidate ?: return false
    return currentText != attempt.original &&
        currentText != candidate &&
        !currentText.startsWith(attempt.original)
}

@Composable
private fun TextPreview(label: String, text: String) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium)
            SelectionContainer { Text(text, style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
private fun ConflictPreview(attempt: RebuildAttempt, currentText: String) {
    Column(
        Modifier.fillMaxWidth().testTag("rebuild-conflict"),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            "Текст в редакторе изменился там, где был исходник. Автоматической замены нет.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
        TextPreview("Мой текст", currentText)
        attempt.candidate?.let { TextPreview("Вариант редактора", it) }
        Text(
            "Выбери «Не применять», чтобы сохранить свой текст, или уточни переделку заново.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun TerminalNote(attempt: RebuildAttempt) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(rebuildStatusLabel(attempt.status), style = MaterialTheme.typography.titleSmall)
            attempt.terminalReason?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall)
            }
            if (attempt.status == RebuildStatus.Applied) {
                attempt.appliedText?.let { TextPreview("Применённый текст", it) }
            }
        }
    }
}

@Composable
private fun QuestionSection(
    attemptId: String,
    questions: List<RebuildQuestion>,
    onAnswerQuestion: (RebuildQuestion, String) -> Unit,
    onDeferQuestion: (RebuildQuestion) -> Unit,
    onVoiceAnswer: ((RebuildQuestion) -> Unit)?
) {
    if (questions.isEmpty()) {
        Text(
            "Открытых вопросов нет. Можно применять вариант или уточнить переделку.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        return
    }
    var selectedId by rememberSaveable(attemptId) { mutableStateOf(questions.first().id) }
    // Draft answers survive rotation and IME-driven recreation, one entry per visible question.
    val drafts: SnapshotStateMap<String, String> = rememberSaveable(
        attemptId,
        saver = DraftAnswersSaver
    ) { mutableStateMapOf() }
    // Auto-scroll runs in a side effect: mutating even saveable state during composition would
    // throw away the draft entries remembered above.
    LaunchedEffect(attemptId, questions.size) {
        val known = questions.map { it.id }.toSet()
        drafts.keys.retainAll(known)
        if (questions.none { it.id == selectedId }) {
            selectedId = questions.first().id
        }
    }
    val index = questions.indexOfFirst { it.id == selectedId }.takeIf { it >= 0 } ?: 0
    val question = questions[index]
    val draft = drafts[question.id].orEmpty()

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().testTag("rebuild-question")
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${index + 1} из ${questions.size}",
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f).testTag("rebuild-question-counter")
                )
                Text(
                    when (question.status) {
                        RebuildQuestionStatus.Answered -> "Отвечен"
                        RebuildQuestionStatus.Deferred -> "Отложен"
                        RebuildQuestionStatus.Dismissed -> "Снят"
                        RebuildQuestionStatus.Open -> "Без ответа"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("rebuild-question-status")
                )
            }
            Text(question.text, style = MaterialTheme.typography.bodyMedium)
            question.entity?.let {
                Text(
                    "Сущность: $it",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            question.answer?.takeIf { it.isNotBlank() }?.let {
                Text("Мой ответ: $it", style = MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(
                value = draft,
                onValueChange = { drafts[question.id] = it },
                label = { Text("Ответ") },
                minLines = 1,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth().testTag("rebuild-question-answer")
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = { onAnswerQuestion(question, drafts[question.id].orEmpty()) },
                    enabled = draft.isNotBlank(),
                    modifier = Modifier.testTag("rebuild-question-submit")
                ) { Text("Ответить") }
                val voice = onVoiceAnswer
                if (voice != null) {
                    // Separate node from the IconButton so the tag resolves to exactly one node.
                    Box(
                        Modifier.semantics { contentDescription = "Голосовой ответ" }
                            .testTag("rebuild-question-voice")
                    ) {
                        IconButton(onClick = { voice(question) }) {
                            WorkspaceGlyph(WorkspaceIcon.Mic)
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
            }
            TextButton(
                onClick = { onDeferQuestion(question) },
                modifier = Modifier.testTag("rebuild-question-defer")
            ) { Text("Оставить как есть") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(
                    onClick = { selectedId = questions[index - 1].id },
                    enabled = index > 0
                ) { Text("Назад") }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = { selectedId = questions[index + 1].id },
                    enabled = index < questions.lastIndex
                ) { Text("Дальше") }
            }
        }
    }
}

/** Saves the per-question answer drafts as flat key/value strings so they survive recreation. */
private val DraftAnswersSaver = listSaver<SnapshotStateMap<String, String>, String>(
    save = { drafts -> drafts.entries.flatMap { listOf(it.key, it.value) } },
    restore = { flat -> mutableStateMapOf<String, String>().apply {
        flat.chunked(2).forEach { if (it.size == 2) put(it[0], it[1]) }
    } }
)

private fun rebuildStatusLabel(status: RebuildStatus): String = when (status) {
    RebuildStatus.Pending -> "Ждёт решения"
    RebuildStatus.Applied -> "Применено"
    RebuildStatus.Declined -> "Не применено"
    RebuildStatus.Stale -> "Устарело"
    RebuildStatus.Failed -> "Ошибка"
}
