package io.github.ayuemin.voiceauthor

import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings route `settings/assistant`: the durable assistant preferences that already exist in
 * [AppPreferences] — the network opt-in, the free-form [AppPreferences.editorSystemPrompt], the
 * [AppPreferences.knowledgeMaterialIds] selection over the private [KnowledgeMaterials] library and
 * the shared SAF publication folder from [AppPreferences.publicationTreeUri].
 *
 * Every write goes through [AuthorViewModel.savePreferences], so the panel holds no preference of
 * its own: only the draft prompt, the loaded material list and the folder-access message are local.
 * The SAF pickers live here because they need an activity result launcher; the domain objects
 * ([KnowledgeMaterials], [PublicationFolder]) stay the only owners of files and URI permissions.
 */
@Composable
internal fun AssistantSettingsScreen(vm: AuthorViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var note by remember { mutableStateOf("") }
    var materials by remember { mutableStateOf<List<KnowledgeMaterial>>(emptyList()) }
    var materialsVersion by remember { mutableIntStateOf(0) }
    var folderVersion by remember { mutableIntStateOf(0) }
    var folderPermissionLost by remember { mutableStateOf(false) }

    // The prompt is a draft while typing: a debounce-free write per keystroke would re-encode the
    // whole settings JSON on the main thread. Committing on a short idle keeps the last word durable.
    var prompt by remember { mutableStateOf(vm.preferences.editorSystemPrompt) }
    LaunchedEffect(prompt) {
        if (prompt == vm.preferences.editorSystemPrompt) return@LaunchedEffect
        delay(400)
        if (prompt != vm.preferences.editorSystemPrompt) {
            vm.savePreferences(vm.preferences.copy(editorSystemPrompt = prompt))
        }
    }
    // Leaving the page before the debounce fires must not lose the last word.
    val latestPrompt by rememberUpdatedState(prompt)
    DisposableEffect(Unit) {
        onDispose {
            if (latestPrompt != vm.preferences.editorSystemPrompt) {
                vm.savePreferences(vm.preferences.copy(editorSystemPrompt = latestPrompt))
            }
        }
    }

    LaunchedEffect(materialsVersion) {
        materials = withContext(Dispatchers.IO) { KnowledgeMaterials.list(context.applicationContext) }
    }

    val treeUri = vm.preferences.publicationTreeUri
    LaunchedEffect(treeUri, folderVersion) {
        folderPermissionLost = treeUri.isNotBlank() && withContext(Dispatchers.IO) {
            !PublicationFolder.hasPersistedAccess(context.applicationContext, Uri.parse(treeUri))
        }
    }

    val addMaterials = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val results = withContext(Dispatchers.IO) {
                KnowledgeMaterials.importDocuments(context.applicationContext, uris)
            }
            val added = results.filterIsInstance<KnowledgeMaterials.ImportResult.Added>().size
            val rejected = results.filterIsInstance<KnowledgeMaterials.ImportResult.Rejected>()
            note = when {
                added == 0 && rejected.isEmpty() -> "Материалы не добавлены"
                added == 0 -> rejected.first().reason
                rejected.isEmpty() -> "Добавлено материалов: $added"
                else -> "Добавлено: $added, отклонено: ${rejected.size}. ${rejected.first().reason}"
            }
            materialsVersion++
        }
    }

    val chooseFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        when (val result = PublicationFolder.persist(context.applicationContext, uri)) {
            PublicationFolder.PersistResult.Persisted -> {
                vm.savePreferences(vm.preferences.copy(publicationTreeUri = uri.toString()))
                note = "Папка публикаций выбрана"
                folderVersion++
            }
            is PublicationFolder.PersistResult.Failed -> note = result.message
        }
    }

    fun forgetFolder() {
        if (treeUri.isBlank()) return
        PublicationFolder.release(context.applicationContext, Uri.parse(treeUri))
        vm.savePreferences(vm.preferences.copy(publicationTreeUri = ""))
        note = "Доступ к папке отозван. Файлы в папке не изменялись."
        folderVersion++
    }

    fun toggleMaterial(material: KnowledgeMaterial, enabled: Boolean) {
        val ids = vm.preferences.normalizedKnowledgeMaterialIds()
        val updated = if (enabled) ids + material.id else ids - material.id
        if (updated == ids) return
        vm.savePreferences(vm.preferences.copy(knowledgeMaterialIds = updated))
    }

    fun removeMaterial(material: KnowledgeMaterial) {
        scope.launch {
            val removed = withContext(Dispatchers.IO) {
                KnowledgeMaterials.delete(context.applicationContext, material.id)
            }
            if (!removed) {
                note = "Не удалось убрать материал: файл мог исчезнуть. Список обновлён."
            } else {
                val ids = vm.preferences.normalizedKnowledgeMaterialIds()
                if (material.id in ids) {
                    vm.savePreferences(vm.preferences.copy(knowledgeMaterialIds = ids - material.id))
                }
                note = "Материал убран из приложения, исходный файл не изменён"
            }
            materialsVersion++
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        AssistantOptInSection(
            enabled = vm.preferences.networkEditorEnabled,
            onEnabledChange = { enabled ->
                vm.savePreferences(vm.preferences.copy(networkEditorEnabled = enabled))
                note = if (enabled) "Сетевой ассистент разрешён" else "Сетевой ассистент выключен"
            },
        )
        AssistantPromptSection(prompt, onPromptChange = { prompt = it })
        KnowledgeMaterialsSection(
            materials = materials,
            enabledIds = vm.preferences.normalizedKnowledgeMaterialIds(),
            onAdd = { addMaterials.launch(arrayOf("text/markdown", "text/plain", "text/*")) },
            onRemove = { material -> removeMaterial(material) },
            onToggle = { material, enabled -> toggleMaterial(material, enabled) },
        )
        SharedPublicationFolderSection(
            folderLabel = publicationFolderLabel(treeUri),
            permissionLost = folderPermissionLost,
            onChoose = { chooseFolder.launch(null) },
            onForget = { forgetFolder() },
        )
        if (note.isNotBlank()) {
            Text(
                note,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Readable label for a persisted SAF folder: the last segment of the tree document id, e.g.
 * `primary:Documents/Статьи` becomes `Статьи`. Never throws; a malformed URI yields null.
 */
internal fun publicationFolderLabel(treeUri: String?): String? {
    if (treeUri.isNullOrBlank()) return null
    val id = runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(treeUri)) }.getOrNull()
        ?: return null
    val path = id.substringAfter(':', id)
    return path.substringAfterLast('/').ifBlank { path }.ifBlank { id }
}
