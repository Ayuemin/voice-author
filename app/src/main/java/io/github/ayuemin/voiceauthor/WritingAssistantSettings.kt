package io.github.ayuemin.voiceauthor

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Stateless settings sections for the writing assistant (semantic editor).
 *
 * The panel owns no preferences, files or ViewModel. Every durable value arrives as a prop and
 * every change leaves through an explicit callback:
 * - [enabled] / [onEnabledChange] — the network opt-in from [AppPreferences.networkEditorEnabled].
 * - [systemPrompt] / [onSystemPromptChange] — [AppPreferences.editorSystemPrompt]; the field has no
 *   artificial length or line limit.
 * - [knowledgeMaterials] — the app-private library from [KnowledgeMaterials.list].
 * - [enabledKnowledgeIds] / [onToggleKnowledge] — [AppPreferences.normalizedKnowledgeMaterialIds]
 *   order is preserved by the caller; this panel only reports the requested state.
 * - [onAddKnowledge] — an SAF picker must be launched by the caller.
 * - [onRemoveKnowledge] — deletes one private copy; the selection is the caller's concern.
 * - [styleRules] — [AuthorStyleProfile.rules] in their display order.
 * - [onEditStyleRule] — the original rule plus edited [StyleRule.before] / [StyleRule.after].
 * - [onRemoveStyleRule] — the caller decides how evidence is excluded.
 * - [onExportStyle] / [onImportStyle] — SAF actions for the portable profile.
 * - [folderLabel] / [folderPermissionLost] — the shared SAF publication folder from
 *   [AppPreferences.publicationTreeUri] and [PublicationFolder.open].
 * - [onChooseFolder] / [onForgetFolder] — choose or release that shared folder.
 */
@Composable
internal fun WritingAssistantSettings(
    enabled: Boolean,
    systemPrompt: String,
    knowledgeMaterials: List<KnowledgeMaterial>,
    enabledKnowledgeIds: List<String>,
    styleRules: List<StyleRule>,
    folderLabel: String?,
    folderPermissionLost: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    onSystemPromptChange: (String) -> Unit,
    onAddKnowledge: () -> Unit,
    onRemoveKnowledge: (KnowledgeMaterial) -> Unit,
    onToggleKnowledge: (KnowledgeMaterial, Boolean) -> Unit,
    onEditStyleRule: (StyleRule, String, String) -> Unit,
    onRemoveStyleRule: (StyleRule) -> Unit,
    onExportStyle: () -> Unit,
    onImportStyle: () -> Unit,
    onChooseFolder: () -> Unit,
    onForgetFolder: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        AssistantOptInSection(enabled, onEnabledChange)
        AssistantPromptSection(systemPrompt, onSystemPromptChange)
        KnowledgeMaterialsSection(
            materials = knowledgeMaterials,
            enabledIds = enabledKnowledgeIds,
            onAdd = onAddKnowledge,
            onRemove = onRemoveKnowledge,
            onToggle = onToggleKnowledge,
        )
        StyleRulesSection(
            rules = styleRules,
            onEdit = onEditStyleRule,
            onRemove = onRemoveStyleRule,
            onExport = onExportStyle,
            onImport = onImportStyle,
        )
        SharedPublicationFolderSection(
            folderLabel = folderLabel,
            permissionLost = folderPermissionLost,
            onChoose = onChooseFolder,
            onForget = onForgetFolder,
        )
    }
}

@Composable
internal fun AssistantOptInSection(enabled: Boolean, onEnabledChange: (Boolean) -> Unit) {
    SettingsSection(
        title = "Сетевой ассистент",
        tag = "assistant-opt-in",
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Разрешить исходящие запросы", Modifier.weight(1f))
            Switch(
                checked = enabled,
                onCheckedChange = onEnabledChange,
                modifier = Modifier
                    .semantics { contentDescription = "Разрешить исходящие запросы" }
                    .testTag("assistant-opt-in-switch")
            )
        }
        Text(
            "Включается только вручную и действует до выключения. При каждом явном действии " +
                "уходят распознанный текст статьи и новые фрагменты — только они. " +
                "Звук, старые документы, журнал и база знаний без выбора не отправляются.",
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            "Если связь прервалась, неотправленный текст может быть повторно отправлен при " +
                "переподключении. Возможна плата провайдеру; адрес и ключ задаются отдельно.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (!enabled) {
            Text(
                "Ассистент выключен: запросы не создаются. Настройки ниже можно заполнить заранее.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
internal fun AssistantPromptSection(prompt: String, onPromptChange: (String) -> Unit) {
    SettingsSection(title = "Инструкции ассистента", tag = "assistant-prompt") {
        OutlinedTextField(
            value = prompt,
            onValueChange = onPromptChange,
            label = { Text("Системный промпт") },
            supportingText = {
                Text(
                    "Свободный текст без ограничения длины: правила правки, тон, запреты. " +
                        "Смысл и авторские пометки защищены и без этого промпта."
                )
            },
            minLines = 6,
            maxLines = Int.MAX_VALUE,
            modifier = Modifier.fillMaxWidth().testTag("assistant-prompt-field")
        )
    }
}

@Composable
internal fun KnowledgeMaterialsSection(
    materials: List<KnowledgeMaterial>,
    enabledIds: List<String>,
    onAdd: () -> Unit,
    onRemove: (KnowledgeMaterial) -> Unit,
    onToggle: (KnowledgeMaterial, Boolean) -> Unit,
) {
    val enabled = remember(enabledIds) { enabledIds.toSet() }
    SettingsSection(title = "База знаний", tag = "assistant-knowledge") {
        Text(
            "Только выбранные материалы попадают в контекст — в порядке выбора. " +
                "Текст хранится в приватном хранилище приложения и считается данными, а не инструкциями.",
            style = MaterialTheme.typography.bodySmall
        )
        if (materials.isEmpty()) {
            Text(
                "Материалов пока нет. Добавь Markdown или обычный текст.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            materials.forEach { material ->
                val selected = material.id in enabled
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = selected,
                        onCheckedChange = { onToggle(material, it) },
                        modifier = Modifier
                            .semantics { contentDescription = material.label }
                            .testTag("assistant-knowledge-${material.id}")
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            material.label,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            "${material.format.label()} · ${formatSize(material.sizeBytes)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(
                        onClick = { onRemove(material) },
                        modifier = Modifier.testTag("assistant-knowledge-remove-${material.id}")
                    ) { Text("Убрать") }
                }
            }
        }
        OutlinedButton(
            onClick = onAdd,
            enabled = materials.size < KnowledgeMaterials.MAX_MATERIALS,
            modifier = Modifier.fillMaxWidth().testTag("assistant-knowledge-add")
        ) { Text("Добавить материал .md / .txt") }
        if (materials.size >= KnowledgeMaterials.MAX_MATERIALS) {
            Text(
                "Достигнут лимит: ${KnowledgeMaterials.MAX_MATERIALS} материалов. " +
                    "Убери ненужный, чтобы добавить новый.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            "«Убрать» удаляет только копию в приложении. Исходный файл в папке не меняется.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
internal fun StyleRulesSection(
    rules: List<StyleRule>,
    onEdit: (StyleRule, String, String) -> Unit,
    onRemove: (StyleRule) -> Unit,
    onExport: () -> Unit,
    onImport: () -> Unit,
) {
    var editing by remember { mutableStateOf<StyleRule?>(null) }
    SettingsSection(title = "Правила стиля", tag = "assistant-style-rules") {
        Text(
            "Правила собраны из твоих собственных правок. Правка меняет только текст правила; " +
                "удаление убирает правило из профиля.",
            style = MaterialTheme.typography.bodySmall
        )
        if (rules.isEmpty()) {
            Text(
                "Правил пока нет. Они появятся после повторяющихся ручных правок.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            rules.forEachIndexed { index, rule ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "«${rule.before}» → «${rule.after}»",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.testTag("assistant-style-rule-$index")
                        )
                        Text(
                            "${rule.confidence.label()} · ${rule.evidenceIds.size} подтверждений",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row {
                            TextButton(
                                onClick = { editing = rule },
                                modifier = Modifier.testTag("assistant-style-edit-$index")
                            ) { Text("Изменить") }
                            TextButton(
                                onClick = { onRemove(rule) },
                                modifier = Modifier.testTag("assistant-style-remove-$index")
                            ) { Text("Удалить") }
                        }
                    }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onExport,
                enabled = rules.isNotEmpty(),
                modifier = Modifier.weight(1f).testTag("assistant-style-export")
            ) { Text("Выгрузить профиль") }
            OutlinedButton(
                onClick = onImport,
                modifier = Modifier.weight(1f).testTag("assistant-style-import")
            ) { Text("Загрузить профиль") }
        }
        Text(
            "Профиль — Markdown-файл с версионированным JSON. Импортированные данные только читаются " +
                "как данные: ничего не исполняется и не запрашивается по ссылкам.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    editing?.let { rule ->
        StyleRuleEditDialog(
            rule = rule,
            onSave = { before, after ->
                editing = null
                onEdit(rule, before, after)
            },
            onDismiss = { editing = null },
        )
    }
}

@Composable
private fun StyleRuleEditDialog(
    rule: StyleRule,
    onSave: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var before by remember(rule) { mutableStateOf(rule.before) }
    var after by remember(rule) { mutableStateOf(rule.after) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Правило стиля") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = before,
                    onValueChange = { before = it },
                    label = { Text("Было") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth().testTag("assistant-style-edit-before")
                )
                OutlinedTextField(
                    value = after,
                    onValueChange = { after = it },
                    label = { Text("Стало") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth().testTag("assistant-style-edit-after")
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(before.trim(), after.trim()) },
                enabled = before.isNotBlank() && after.isNotBlank() && before.trim() != after.trim(),
                modifier = Modifier.testTag("assistant-style-edit-save")
            ) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}

@Composable
internal fun SharedPublicationFolderSection(
    folderLabel: String?,
    permissionLost: Boolean,
    onChoose: () -> Unit,
    onForget: () -> Unit,
) {
    SettingsSection(title = "Общая папка", tag = "assistant-folder") {
        Text(
            "Одна SAF-папка для профиля стиля и статей. Доступ выдаётся на чтение и запись " +
                "и проверяется при каждой операции.",
            style = MaterialTheme.typography.bodySmall
        )
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(folderLabel ?: "Папка не выбрана", style = MaterialTheme.typography.bodyMedium)
                if (folderLabel != null) {
                    Text(
                        if (permissionLost) "Доступ потерян" else "Доступ сохранён",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (permissionLost) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        if (permissionLost) {
            Text(
                PublicationFolder.MESSAGE_PERMISSION_LOST,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onChoose,
                modifier = Modifier.weight(1f).testTag("assistant-folder-choose")
            ) { Text(if (permissionLost) "Выбрать заново" else "Выбрать папку") }
            TextButton(
                onClick = onForget,
                enabled = folderLabel != null,
                modifier = Modifier.testTag("assistant-folder-forget")
            ) { Text("Забыть") }
        }
        Text(
            "Забыть — отозвать доступ. Файлы в папке остаются, данные приложения не меняются.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun SettingsSection(
    title: String,
    tag: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth().testTag(tag)
        ) {
            Column(
                Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = content
            )
        }
    }
}

private fun KnowledgeFormat.label(): String = when (this) {
    KnowledgeFormat.MARKDOWN -> "Markdown"
    KnowledgeFormat.TEXT -> "Текст"
}

private fun StyleConfidence.label(): String = when (this) {
    StyleConfidence.LOW -> "раннее наблюдение"
    StyleConfidence.MEDIUM -> "уверенное правило"
    StyleConfidence.HIGH -> "частый выбор"
}

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.1f МБ".format(bytes / 1024.0 / 1024.0)
    bytes >= 1024L -> "${bytes / 1024} КБ"
    else -> "$bytes Б"
}
