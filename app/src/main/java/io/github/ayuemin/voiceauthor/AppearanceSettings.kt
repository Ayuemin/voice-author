package io.github.ayuemin.voiceauthor

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

internal fun AppPreferences.activeArtwork(): PageArtworkSettings =
    if (customPage && pageArtwork.customImagePath != null) pageArtwork else pageArtwork.copy(customImagePath = null)

private val pageNames = listOf(
    PageStyle.Theme to "Как у приложения", PageStyle.Paper to "Старая бумага",
    PageStyle.Newspaper to "Газетный лист", PageStyle.Linen to "Светлый лён",
    PageStyle.Cream to "Кремовый", PageStyle.Gray to "Мягкий серый", PageStyle.Graphite to "Графит",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun AppearanceSettings(vm: AuthorViewModel) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var p by remember { mutableStateOf(vm.preferences) }
    var fonts by remember { mutableStateOf<List<PageFonts.ImportedFont>>(emptyList()) }
    var fontBusy by remember { mutableStateOf(false) }
    var deleteFont by remember { mutableStateOf<PageFonts.ImportedFont?>(null) }
    var previewReading by remember { mutableStateOf(false) }
    val imagePath = vm.preferences.pageArtwork.customImagePath
    var seenImage by remember { mutableStateOf(imagePath) }
    LaunchedEffect(imagePath) {
        if (imagePath != seenImage) {
            seenImage = imagePath
            p = p.copy(pageArtwork = p.pageArtwork.copy(customImagePath = imagePath), customPage = imagePath != null)
        }
    }
    LaunchedEffect(Unit) { fonts = withContext(Dispatchers.IO) { PageFonts.list(context) } }
    val images = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { it?.let(vm::importPageImage) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && !fontBusy) {
            fontBusy = true
            scope.launch {
                try {
                    val (imported, rejected) = withContext(Dispatchers.IO) {
                        val results = uris.take(PageFonts.MAX_FONTS).map { PageFonts.import(context, it) }
                        results.filterIsInstance<PageFonts.FontImport.Added>() to results.filterIsInstance<PageFonts.FontImport.Rejected>()
                    }
                    fonts = withContext(Dispatchers.IO) { PageFonts.list(context) }
                    imported.lastOrNull()?.let { p = p.copy(font = PageFonts.selection(it.font.id)) }
                    rejected.firstOrNull()?.let { vm.error = it.reason }
                } finally { fontBusy = false }
            }
        }
    }
    val dark = when (p.theme) { "dark" -> true; "light" -> false; else -> isSystemInDarkTheme() }
    val art = p.copy(pageArtwork = p.pageArtwork.copy(customImagePath = imagePath)).activeArtwork()
    Text("Предпросмотр", style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(!previewReading, { previewReading = false }, label = { Text("Редактор") })
        FilterChip(previewReading, { previewReading = true }, label = { Text("Чтение") })
    }
    MaterialTheme(colorScheme = workspaceColors(dark)) {
        PageBackdrop(art, Modifier.fillMaxWidth().height(166.dp).clip(RoundedCornerShape(16.dp))) {
            val size = p.fontSize + if (previewReading) p.readingSizeAdjustment else 0f
            Text(PageFonts.PREVIEW_TEXT, Modifier.padding(horizontal = p.pageMargins.dp, vertical = 14.dp),
                color = LocalPageInk.current, fontFamily = PageFonts.pageFont(p.font), fontSize = size.sp,
                lineHeight = (size * p.lineHeight).sp)
        }
    }
    Text("Тема приложения", style = MaterialTheme.typography.titleMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("system" to "Системная", "light" to "Светлая", "dark" to "Тёмная").forEach { (id, name) ->
            FilterChip(p.theme == id, { p = p.copy(theme = id) }, label = { Text(name) })
        }
    }
    Text("Фон страницы", style = MaterialTheme.typography.titleMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        pageNames.forEach { (style, name) ->
            FilterChip(!p.customPage && p.pageArtwork.style == style,
                { p = p.copy(pageArtwork = p.pageArtwork.copy(style = style), customPage = false) }, label = { Text(name) })
        }
        if (imagePath != null) FilterChip(p.customPage, { p = p.copy(customPage = true) }, label = { Text("Своё изображение") })
    }
    OutlinedButton(onClick = { images.launch(arrayOf("image/*")) }, enabled = !vm.pageImageBusy) {
        Text(if (imagePath != null) "Заменить изображение" else "Выбрать своё изображение")
    }
    if (p.customPage && imagePath != null) {
        val isDark = art.style == PageStyle.Graphite || art.style == PageStyle.Theme && dark
        FilterChip(isDark, { p = p.copy(pageArtwork = p.pageArtwork.copy(style = if (isDark) PageStyle.Cream else PageStyle.Graphite)) }, label = { Text("Светлый текст на фото") })
        SettingSlider("Масштаб", art.zoom, 1f..3f, "${(art.zoom * 100).roundToInt()}%") { p = p.copy(pageArtwork = p.pageArtwork.copy(zoom = it)) }
        SettingSlider("Смещение по горизонтали", art.offsetX, -1f..1f, "${(art.offsetX * 100).roundToInt()}%") { p = p.copy(pageArtwork = p.pageArtwork.copy(offsetX = it)) }
        SettingSlider("Смещение по вертикали", art.offsetY, -1f..1f, "${(art.offsetY * 100).roundToInt()}%") { p = p.copy(pageArtwork = p.pageArtwork.copy(offsetY = it)) }
        val minScrim = if (isDark) PageArtwork.MIN_DARK_SCRIM else PageArtwork.MIN_LIGHT_SCRIM
        val scrim = (if (isDark) art.darkScrim else art.lightScrim).coerceIn(minScrim, PageArtwork.MAX_SCRIM)
        SettingSlider(if (isDark) "Затемнение" else "Осветление", scrim, minScrim..PageArtwork.MAX_SCRIM, "${(scrim * 100).roundToInt()}%") {
            p = p.copy(pageArtwork = if (isDark) p.pageArtwork.copy(darkScrim = it) else p.pageArtwork.copy(lightScrim = it))
        }
        TextButton(onClick = vm::removePageImage, enabled = !vm.pageImageBusy) { Text("Убрать своё изображение") }
    }
    HorizontalDivider()
    Text("Типографика", style = MaterialTheme.typography.titleMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("serif" to "Книжный", "sans" to "Без засечек", "mono" to "Моно").forEach { (id, name) ->
            FilterChip(p.font == id, { p = p.copy(font = id) }, label = { Text(name) })
        }
    }
    fonts.forEach { font ->
        val selection = PageFonts.selection(font.id)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(p.font == selection, { p = p.copy(font = selection) }, enabled = font.available,
                label = { Text(font.displayName, maxLines = 1) }, modifier = Modifier.weight(1f))
            TextButton(onClick = { deleteFont = font }, enabled = !fontBusy) { Text("Удалить") }
        }
    }
    OutlinedButton(onClick = { picker.launch(arrayOf("font/*", "application/font-sfnt", "application/octet-stream", "application/x-font-ttf", "application/vnd.ms-opentype")) }, enabled = !fontBusy) { Text("Добавить шрифты .ttf / .otf") }
    SettingSlider("Размер текста", p.fontSize, 14f..34f, "${p.fontSize.roundToInt()} sp") { p = p.copy(fontSize = it) }
    SettingSlider("Размер в режиме чтения", p.readingSizeAdjustment, 0f..12f, "+${p.readingSizeAdjustment.roundToInt()} sp") { p = p.copy(readingSizeAdjustment = it) }
    SettingSlider("Межстрочный интервал", p.lineHeight, 1.2f..2.2f, "%.2f".format(p.lineHeight)) { p = p.copy(lineHeight = it) }
    SettingSlider("Поля страницы", p.pageMargins, 12f..44f, "${p.pageMargins.roundToInt()} dp") { p = p.copy(pageMargins = it) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("Анимация каретки", Modifier.padding(top = 12.dp))
        Switch(p.animation, onCheckedChange = { p = p.copy(animation = it) })
    }
    Button(onClick = {
        vm.savePreferences(vm.preferences.copy(theme = p.theme, font = p.font, fontSize = p.fontSize,
            lineHeight = p.lineHeight, animation = p.animation, pageMargins = p.pageMargins,
            readingSizeAdjustment = p.readingSizeAdjustment, customPage = p.customPage && imagePath != null,
            pageArtwork = p.pageArtwork.copy(customImagePath = imagePath)))
        vm.panel = "settings"
    }, modifier = Modifier.fillMaxWidth(), enabled = !fontBusy && !vm.pageImageBusy) { Text("Сохранить оформление") }

    deleteFont?.let { font ->
        AlertDialog(onDismissRequest = { deleteFont = null }, title = { Text("Удалить шрифт?") },
            text = { Text("Удалится только копия шрифта в приложении. Текст документов не изменится.") },
            confirmButton = { TextButton(onClick = {
                deleteFont = null
                fontBusy = true
                scope.launch {
                    try {
                        val removed = withContext(Dispatchers.IO) { PageFonts.delete(context, font.id) }
                        if (removed) {
                            val id = PageFonts.selection(font.id)
                            if (p.font == id) p = p.copy(font = "serif")
                            if (vm.preferences.font == id) vm.savePreferences(vm.preferences.copy(font = "serif"))
                            fonts = withContext(Dispatchers.IO) { PageFonts.list(context) }
                        } else vm.error = "Не удалось удалить шрифт."
                    } finally { fontBusy = false }
                }
            }) { Text("Удалить") } }, dismissButton = { TextButton(onClick = { deleteFont = null }) { Text("Отмена") } })
    }
}

@Composable private fun SettingSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, display: String, change: (Float) -> Unit) {
    Text("$label · $display", style = MaterialTheme.typography.bodyMedium)
    Slider(value, change, valueRange = range)
}
