package io.github.ayuemin.voiceauthor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal fun workspaceColors(dark: Boolean): ColorScheme = if (dark) darkColorScheme(
    primary = Color(0xFFBDCABA), onPrimary = Color(0xFF26362D),
    primaryContainer = Color(0xFF34473B), onPrimaryContainer = Color(0xFFE0EFDC),
    secondary = Color(0xFFC7C6A7), secondaryContainer = Color(0xFF424330), onSecondaryContainer = Color(0xFFE6E4CA),
    background = Color(0xFF151816), onBackground = Color(0xFFE7EAE5),
    surface = Color(0xFF1E2220), onSurface = Color(0xFFE7EAE5),
    surfaceVariant = Color(0xFF303831), onSurfaceVariant = Color(0xFFC2CBC1),
    surfaceContainerLow = Color(0xFF1B201C), surfaceContainer = Color(0xFF222824),
    surfaceContainerHigh = Color(0xFF2C322D), surfaceTint = Color(0xFFBDCABA),
    outline = Color(0xFF859387), outlineVariant = Color(0xFF38433B),
    inverseSurface = Color(0xFFE7EAE5), inverseOnSurface = Color(0xFF252C26), inversePrimary = Color(0xFF425F4B),
) else lightColorScheme(
    primary = Color(0xFF3F5E4B), onPrimary = Color.White,
    primaryContainer = Color(0xFFDCEBDD), onPrimaryContainer = Color(0xFF263B2E),
    secondary = Color(0xFF5F6042), secondaryContainer = Color(0xFFE9E9CC), onSecondaryContainer = Color(0xFF34351F),
    background = Color(0xFFF6F6F1), onBackground = Color(0xFF242924),
    surface = Color(0xFFFDFDF8), onSurface = Color(0xFF242924),
    surfaceVariant = Color(0xFFE5EAE1), onSurfaceVariant = Color(0xFF48554B),
    surfaceContainerLow = Color(0xFFF0F3EC), surfaceContainer = Color(0xFFECEFE8),
    surfaceContainerHigh = Color(0xFFE4EAE0), surfaceTint = Color(0xFF3F5E4B),
    outline = Color(0xFF69786C), outlineVariant = Color(0xFFD5DED4),
    inverseSurface = Color(0xFF2D352F), inverseOnSurface = Color(0xFFF1F6ED), inversePrimary = Color(0xFFBDCABA),
)

internal enum class WorkspaceIcon(val path: String) {
    Back("M19,12 H5 M11,6 L5,12 L11,18"),
    Next("M9,6 L15,12 L9,18"),
    Library("M4,5 H20 V19 H4 Z M9,5 V19 M12,9 H17 M12,13 H17"),
    Plus("M12,5 V19 M5,12 H19"),
    Search("M15,10.5 A4.5,4.5 0 1,1 6,10.5 A4.5,4.5 0 1,1 15,10.5 M14,14 L19,19"),
    Settings("M5,7 H19 M5,12 H19 M5,17 H19 M9,4 V10 M15,9 V15 M10,14 V20"),
    Page("M5,5 H19 V19 H5 Z M5,15 L10,10 L13,13 L15,11 L19,15"),
    Mic("M9,7 A3,3 0 0,1 15,7 V12 A3,3 0 0,1 9,12 Z M6,11 V12 A6,6 0 0,0 18,12 V11 M12,18 V21 M9,21 H15"),
    Note("M4,5 H20 V16 H10 L5,20 V16 H4 Z M8,9 H16 M8,12 H14"),
    Export("M5,13 V19 H19 V13 M12,4 V15 M8,8 L12,4 L16,8"),
    Pulse("M3,12 H7 L10,6 L14,18 L17,12 H21"),
    Book("M12,6 C9,4 6,4 3,5 V18 C6,17 9,17 12,19 C15,17 18,17 21,18 V5 C18,4 15,4 12,6 Z M12,6 V19"),
    Edit("M5,16 L15,6 L18,9 L8,19 H5 Z M13,8 L16,11"),
}

@Composable internal fun WorkspaceGlyph(icon: WorkspaceIcon, tint: Color = LocalContentColor.current) {
    val path = remember(icon) { PathParser().parsePathString(icon.path).toPath() }
    Canvas(Modifier.size(24.dp)) {
        scale(size.width / 24f, size.height / 24f, pivot = androidx.compose.ui.geometry.Offset.Zero) {
            drawPath(path, tint, style = Stroke(width = 1.65f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

private data class SettingLink(val title: String, val hint: String, val icon: WorkspaceIcon, val route: String)
private val workspaceLinks = listOf(
    SettingLink("Оформление", "Тема, фон страницы и шрифты", WorkspaceIcon.Page, "appearance"),
    SettingLink("Диктовка и модели", "Распознавание и исходный звук", WorkspaceIcon.Mic, "models"),
    SettingLink("Корректор и промпты", "Модель, инструкции и словари", WorkspaceIcon.Note, "correction"),
    SettingLink("Пишущий ассистент", "Промпт, база знаний и папка публикаций", WorkspaceIcon.Edit, "assistant"),
    SettingLink("Экспорт", "Форматы и авторские пометки", WorkspaceIcon.Export, "export"),
    SettingLink("Диагностика", "Локальный журнал", WorkspaceIcon.Pulse, "diagnostics"),
    SettingLink("Компоненты и лицензии", "Сторонние библиотеки и модели", WorkspaceIcon.Book, "licenses"),
)

@Composable internal fun WorkspaceSettingsHome(navigate: (String) -> Unit) {
    listOf("Рабочее место" to workspaceLinks.take(4), "Данные и справка" to workspaceLinks.drop(4)).forEach { (heading, links) ->
        Text(heading, Modifier.padding(start = 16.dp, top = 14.dp, bottom = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
        Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column {
                links.forEachIndexed { index, link ->
                    Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { navigate(link.route) }.padding(horizontal = 16.dp, vertical = 13.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        WorkspaceGlyph(link.icon, MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            Text(link.title, style = MaterialTheme.typography.titleMedium)
                            Text(link.hint, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        }
                        WorkspaceGlyph(WorkspaceIcon.Next, MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (index != links.lastIndex) HorizontalDivider(Modifier.padding(start = 54.dp), color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }
}
