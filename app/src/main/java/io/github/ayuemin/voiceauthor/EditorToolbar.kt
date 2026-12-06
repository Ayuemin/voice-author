package io.github.ayuemin.voiceauthor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun EditorToolbar(
    correcting: Boolean,
    suggestions: Int,
    breaksEnabled: Boolean,
    isRecording: Boolean,
    isLoading: Boolean,
    onProcess: () -> Unit,
    onFormat: () -> Unit,
    onSuggestions: () -> Unit,
    onNewline: () -> Unit,
    onParagraph: () -> Unit,
    onRecord: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 4.dp).padding(top = 4.dp, bottom = 8.dp)) {
        val editing: @Composable () -> Unit = {
            Row {
                ToolButton(if (correcting) "Отменить обработку" else "Обработать текст", if (correcting) Glyph.Cancel else Glyph.Process, onProcess)
                ToolButton("Форматирование", Glyph.Type, onFormat)
                ToolButton("Замечания", Glyph.Comment, onSuggestions, count = suggestions)
                ToolButton("Новая строка", Glyph.Newline, onNewline, enabled = breaksEnabled)
                ToolButton("Новый абзац", Glyph.Paragraph, onParagraph, enabled = breaksEnabled)
            }
        }
        val record: @Composable () -> Unit = {
            OutlinedIconButton(
                onClick = onRecord,
                modifier = Modifier.size(56.dp).testTag("record").semantics {
                    contentDescription = if (isRecording) "Пауза записи" else "Начать запись"
                },
                colors = IconButtonDefaults.outlinedIconButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
            ) {
                if (isLoading) CircularProgressIndicator(Modifier.size(22.dp), color = LocalContentColor.current, strokeWidth = 2.dp)
                else ToolGlyph(if (isRecording) Glyph.Pause else Glyph.Mic)
            }
        }
        // 5 × 48dp touch targets, 56dp for recording, and a 16dp dead zone.
        if (maxWidth >= 312.dp) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                editing()
                Spacer(Modifier.width(16.dp))
                Spacer(Modifier.weight(1f))
                record()
            }
        } else {
            Column(Modifier.fillMaxWidth()) {
                editing()
                Spacer(Modifier.height(16.dp))
                Box(Modifier.align(Alignment.End)) { record() }
            }
        }
    }
}

@Composable
private fun ToolButton(label: String, glyph: Glyph, click: () -> Unit, enabled: Boolean = true, count: Int = 0) {
    IconButton(
        onClick = click,
        enabled = enabled,
        modifier = Modifier.size(48.dp).semantics {
            contentDescription = label
            if (count > 0) stateDescription = "Количество: $count"
        },
        colors = IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            ToolGlyph(glyph)
            if (count > 0) {
                Text(
                    if (count > 9) "9+" else count.toString(),
                    modifier = Modifier.align(Alignment.TopEnd).padding(top = 2.dp),
                    fontSize = 9.sp,
                    lineHeight = 10.sp,
                )
            }
        }
    }
}

private enum class Glyph(val path: String) {
    Process("M11,3 Q11,8 16,8 Q11,8 11,13 Q11,8 6,8 Q11,8 11,3 Z M4,16 H20 M4,20 H16 M19,11 V15 M17,13 H21"),
    Cancel("M6,6 L18,18 M18,6 L6,18"),
    Type("M3,19 L8,5 L13,19 M4.8,14 H11.2 M20.5,19 V11 M20.5,13 C18,9 14.5,12 14.5,15 C14.5,18.3 17.7,20.5 20.5,17"),
    Comment("M5,5 H19 Q21,5 21,7 V15 Q21,17 19,17 H11 L6,20 V17 H5 Q3,17 3,15 V7 Q3,5 5,5 Z M8,9 H16 M8,13 H14"),
    Newline("M19,5 V14 H5 M10,9 L5,14 L10,19"),
    Paragraph("M20,5 H11 A4.5,4.5 0 0,0 11,14 H13 M13,5 V20 M17,5 V20"),
    Pause("M9,5 V19 M15,5 V19"),
    Mic("M12,3 A3,3 0 0,1 15,6 V11 A3,3 0 0,1 9,11 V6 A3,3 0 0,1 12,3 Z M5,11 A7,7 0 0,0 19,11 M12,18 V21 M8.5,21 H15.5"),
}

@Composable
private fun ToolGlyph(glyph: Glyph) {
    val path = remember(glyph) { PathParser().parsePathString(glyph.path).toPath() }
    val color = LocalContentColor.current
    Canvas(Modifier.size(24.dp)) {
        val factor = size.width / 24f
        scale(factor, factor, pivot = Offset.Zero) {
            drawPath(path, color, style = Stroke(width = 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}
