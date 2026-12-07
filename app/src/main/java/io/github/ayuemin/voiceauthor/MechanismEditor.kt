package io.github.ayuemin.voiceauthor

import android.icu.text.BreakIterator
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.focus.onFocusChanged
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import kotlin.math.ceil
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.*
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale

internal const val IDLE_DISMISS_MS = 10_000L

/**
 * One explicit caret/selection destination chosen by the user via a tap, a drag selection or a
 * keyboard movement. It carries the document revision it was observed in so a target taken from a
 * stale presentation buffer is never applied to a different document.
 */
data class UserCaretTarget(val documentId: String, val revision: Long, val start: Int, val end: Int) {
    val collapsed: Boolean get() = start == end
    val range: TextRange get() = TextRange(start, end)

    /** Inclusive bounds must be valid for a document text of [length] code units. */
    fun isWithin(length: Int): Boolean = start in 0..length && end in start..length

    /** True when this target was observed in the current document revision. */
    fun belongsTo(documentId: String, revision: Long): Boolean =
        this.documentId == documentId && this.revision == revision
}

class EditorActions {
    var selection = TextRange.Zero
    var wrap: (String, String) -> Unit = { _, _ -> }
    var prefix: (String) -> Unit = {}

    /** The text currently presented by the editor, used to validate captures lazily. */
    var currentText: () -> String = { "" }
    var currentDocumentId: () -> String = { "" }
    var currentRevision: () -> Long = { 0L }
    /**
     * Restores the explicit default append intent: dictation goes to the end of the document.
     * Unlike a caret target this intent is persistent until the user picks another destination.
     */
    var appendIntent: () -> Unit = {}
    /** Programmatic reveal of the latest line; it must not create or clear a capture target. */
    var scrollToLatest: () -> Unit = {}

    private var pending: UserCaretTarget? = null
    /** Read in composition: an explicit destination may sit while the view still follows the end. */
    var hasUserTarget: Boolean by mutableStateOf(false)
        private set

    /**
     * Records an explicit user destination (tap, drag selection, arrow-key or IME caret move).
     * App sync, reveal animation and reset call [clear] instead. The range is validated lazily by
     * [takeCaptureTarget], because the canonical text may still be growing when it is recorded.
     */
    fun recordUserTarget(target: UserCaretTarget) {
        pending = target
        hasUserTarget = true
    }

    /** Returns and clears the pending target (one-shot). */
    fun consumeUserTarget(): UserCaretTarget? = pending.also { clear() }

    /** Returns the pending target without clearing it. */
    fun peekUserTarget(): UserCaretTarget? = pending

    fun clear() { pending = null; hasUserTarget = false }

    /**
     * Resolves a target for capture start. Returns `null` when the user never chose an explicit
     * destination or when the recorded target no longer belongs to the current document; callers
     * then dictate at the document end. The target is consumed on every call, so a stale one can
     * never be reused by a later capture.
     *
     * [requireSameRevision] rejects a target recorded before the canonical text advanced, which is
     * what a stale buffer looked like when the reveal animation or a deferred sync was still in
     * flight. A range is always re-checked against the live canonical length, because the editor
     * buffer may lag behind canonical text. Pass `false` only if a caller deliberately wants to
     * carry a caret across later appends; the safe default is a fall back to the document end.
     */
    fun takeCaptureTarget(requireSameRevision: Boolean = true): UserCaretTarget? {
        val target = pending ?: return null
        clear()
        val sameDocument = target.documentId == currentDocumentId()
        val sameRevision = !requireSameRevision || target.revision == currentRevision()
        return if (sameDocument && sameRevision && target.isWithin(currentText().length)) target else null
    }
}

data class StrikeSample(val offset: Int, val end: Int, val reveal: Int, val targetX: Float, val targetY: Float, val headX: Float, val headY: Float, val frame: Long, val visibleAtContact: Boolean, val railInRoot: Float?)
/** In-memory numeric debug evidence; no text, keys, disk or telemetry. */
object MechanismAudit {
    private val samples = ArrayDeque<StrikeSample>()
    private var lastFrame = -1L
    @Synchronized fun record(sample: StrikeSample) { if (sample.frame != lastFrame) { lastFrame = sample.frame; samples.addLast(sample); if (samples.size > 4000) samples.removeFirst() } }
    @Synchronized fun snapshot(): List<StrikeSample> = samples.toList()
    @Synchronized fun clear() { samples.clear(); lastFrame = -1L }
}

@Composable
fun MechanismEditor(vm: AuthorViewModel, actions: EditorActions, modifier: Modifier = Modifier) {
    val canonical = vm.text
    val p = vm.preferences
    val animationEnabled = p.animation && android.animation.ValueAnimator.areAnimatorsEnabled()
    var field by remember(vm.current?.id) { mutableStateOf(TextFieldValue(canonical, TextRange(canonical.length))) }
    var textLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var revealed by remember { mutableIntStateOf(canonical.length) }
    var targetStart by remember { mutableIntStateOf(-1) }
    var targetEnd by remember { mutableIntStateOf(-1) }
    var contact by remember { mutableStateOf(false) }
    var contactFrame by remember { mutableLongStateOf(0) }
    var animating by remember { mutableStateOf(false) }
    var observed by remember { mutableStateOf(canonical) }
    var follow by remember { mutableStateOf(true) }
    val scroll = rememberScrollState()
    val scope = rememberCoroutineScope()
    var editorCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val ink = LocalPageInk.current
    val accent = MaterialTheme.colorScheme.primary
    val draft = ink.copy(alpha = 0.85f)
    val focusManager = LocalFocusManager.current
    var editorFocused by remember { mutableStateOf(false) }
    var pointerDown by remember { mutableStateOf(false) }
    var inputGeneration by remember { mutableIntStateOf(0) }
    val composing = field.composition != null
    LaunchedEffect(editorFocused, pointerDown, composing, inputGeneration) {
        if (editorFocused && !pointerDown && !composing) {
            delay(IDLE_DISMISS_MS)
            // Focus loss hides Compose's cursor handle without touching text or capture.
            focusManager.clearFocus()
        }
    }
    val carriage = MaterialTheme.colorScheme.surfaceVariant
    val rail = MaterialTheme.colorScheme.outline
    val textStyle = TextStyle(color = ink, fontSize = p.fontSize.sp, lineHeight = (p.fontSize * p.lineHeight).sp,
        fontFamily = PageFonts.pageFont(p.font))

    // Presentation-only changes (reveal animation, follow reset, canonical sync) must not create
    // an explicit capture target; only update() paths that originate from user input do.
    fun update(next: TextFieldValue, fast: Boolean = false, userTarget: Boolean = false) {
        val old = field
        if (next.text != old.text) {
            if (fast || !next.text.startsWith(old.text) || next.text.length - old.text.length > 80 || next.composition != null) {
                revealed = next.text.length; targetStart = -1; animating = false
            }
            vm.manualEdit(old.text, next.text)
        }
        field = next
        actions.selection = next.selection
        if (userTarget && next.composition == null) {
            actions.recordUserTarget(UserCaretTarget(actions.currentDocumentId(), actions.currentRevision(), next.selection.start, next.selection.end))
        } else if (next.text != old.text) {
            // A programmatic edit (formatting wrap/prefix) invalidates the offsets of a stale target.
            actions.clear()
        }
        // Dictation updates `field` directly, so they do not postpone idle dismissal.
        if (next != old) inputGeneration++
    }
    actions.selection = field.selection
    // Validate against the canonical document, not the possibly lagging presentation buffer.
    actions.currentText = { canonical }
    actions.currentDocumentId = { vm.current?.id.orEmpty() }
    actions.currentRevision = { vm.current?.revision ?: 0L }
    actions.appendIntent = {
        actions.clear()
        follow = true
        scope.launch { scroll.scrollTo(0) }
        field = field.copy(selection = TextRange(field.text.length))
        actions.selection = field.selection
    }
    // Host helper: reveal the latest line without changing capture intent or the caret.
    actions.scrollToLatest = { scope.launch { scroll.scrollTo(0) } }
    actions.wrap = { before, after ->
        val a = field.selection.min; val b = field.selection.max
        val value = field.text.replaceRange(a, b, before + field.text.substring(a, b) + after)
        update(TextFieldValue(value, TextRange(a + before.length, b + before.length)), true)
    }
    actions.prefix = { prefix ->
        val line = field.text.lastIndexOf('\n', (field.selection.min - 1).coerceAtLeast(-1)) + 1
        val value = field.text.substring(0, line) + prefix + field.text.substring(line)
        update(TextFieldValue(value, TextRange(field.selection.end + prefix.length)), true)
    }
    LaunchedEffect(vm.editorReset) {
        // Canonical text changed under a stale editor buffer: drop it instead of overwriting the document.
        // This is app sync, so no explicit user target is recorded.
        field = TextFieldValue(canonical, TextRange(canonical.length))
        actions.selection = field.selection
        actions.clear()
        revealed = canonical.length; targetStart = -1; animating = false; contact = false
    }
    LaunchedEffect(canonical) {
        if (field.text != canonical && field.composition == null) {
            val atEnd = field.selection.collapsed && field.selection.end == field.text.length
            // Syncing the canonical document repositions the caret programmatically; this must not
            // masquerade as an explicit user destination. A pending user target is kept: it is
            // re-validated against the live canonical length at capture start.
            field = TextFieldValue(canonical, if (atEnd && follow) TextRange(canonical.length) else TextRange(field.selection.start.coerceIn(0, canonical.length), field.selection.end.coerceIn(0, canonical.length)))
            actions.selection = field.selection
        }
    }
    LaunchedEffect(canonical, animationEnabled, field.composition != null, follow) {
        val appended = canonical.startsWith(observed) && canonical.length >= observed.length
        observed = canonical
        if (!animationEnabled || !appended || field.composition != null || !follow) {
            revealed = canonical.length; targetStart = -1; animating = false; contact = false
            return@LaunchedEffect
        }
        if (revealed >= canonical.length) return@LaunchedEffect
        animating = true
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(canonical) }
        var start = revealed.coerceIn(0, canonical.length)
        while (start < canonical.length) {
            val end = iterator.following(start).takeIf { it != BreakIterator.DONE } ?: canonical.length
            val whitespace = canonical.substring(start, end).all { it.isWhitespace() }
            targetStart = start; targetEnd = end; contact = false
            val remaining = canonical.length - start
            // At most ~2 seconds of ordinary phrase backlog, bounded by actual frames.
            kotlinx.coroutines.delay((2000L / remaining.coerceAtLeast(1)).coerceIn(16L, 70L))
            withFrameNanos { frame -> contact = !whitespace; contactFrame = frame; revealed = end }
            withFrameNanos { }
            contact = false
            start = end
        }
        animating = false
    }
    LaunchedEffect(scroll) {
        var previous = scroll.value
        snapshotFlow { scroll.value }.collect { value ->
            if (scroll.isScrollInProgress && value > previous) follow = false
            previous = value
        }
    }
    LaunchedEffect(follow) {
        if (follow) scroll.scrollTo(0)
    }
    // Capture immutable presentation values: BasicTextField caches transformations by identity.
    // Reading state holders only inside filter() does not invalidate the cached layout.
    val revealBoundary = revealed
    val maskQueued = animationEnabled && animating && field.composition == null
    val styledSegments = vm.current?.document?.segments.orEmpty().map { Triple(it.text.length, it.origin, it.processed) }
    val transformation = remember(revealBoundary, maskQueued, styledSegments, draft) {
        VisualTransformation { original ->
            val annotated = AnnotatedString.Builder(original.text)
            var offset = 0
            styledSegments.forEach { (length, origin, processed) ->
                val end = minOf(original.length, offset + length)
                if (origin == "speech" && !processed && offset < end) annotated.addStyle(SpanStyle(color = draft, textDecoration = TextDecoration.Underline), offset, end)
                offset += length
            }
            if (maskQueued && revealBoundary < original.length) annotated.addStyle(SpanStyle(color = Color.Transparent, textDecoration = TextDecoration.None), revealBoundary.coerceAtLeast(0), original.length)
            TransformedText(annotated.toAnnotatedString(), OffsetMapping.Identity)
        }
    }
    Column(modifier) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            val viewport = maxHeight
            val striking = animationEnabled && follow && targetStart in field.text.indices && (animating || vm.isRecording)
            val anchor = if (striking) targetStart else field.text.length
            Box(Modifier.fillMaxSize().verticalScroll(scroll, reverseScrolling = true).padding(horizontal = p.pageMargins.dp)
                .pointerInput(Unit) {
                    // Observe without consuming: cursor placement and scrolling keep their own gestures.
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        pointerDown = true
                        inputGeneration++
                        try {
                            while (awaitPointerEvent(PointerEventPass.Initial).changes.any { it.pressed }) { /* wait for release */ }
                        } finally {
                            pointerDown = false
                        }
                    }
                }
            ) {
            BasicTextField(
                value = field, onValueChange = { update(it, userTarget = true) }, textStyle = textStyle,
                cursorBrush = SolidColor(if (animating) Color.Transparent else accent),
                visualTransformation = transformation,
                onTextLayout = { textLayout = it },
                modifier = Modifier.fillMaxWidth().layout { measurable, constraints ->
                    val reserve = 44.dp.roundToPx()
                    val top = 12.dp.roundToPx()
                    val child = measurable.measure(constraints.copy(minHeight = 0))
                    val result = textLayout
                    // Size the scroll content to the current print line, not to the hidden
                    // suffix. Reverse scrolling keeps this edge pinned as a new line arrives.
                    val lineBottom = if (follow && result != null && result.layoutInput.text.length == field.text.length) {
                        ceil(result.getLineBottom(result.getLineForOffset(anchor))).toInt()
                    } else child.height
                    val height = maxOf(viewport.roundToPx(), top + lineBottom + reserve)
                    layout(child.width, height) { child.placeRelative(0, height - reserve - lineBottom) }
                }.testTag("editor").onFocusChanged { editorFocused = it.isFocused }.semantics { contentDescription = "Markdown-редактор" }
                    .onGloballyPositioned { editorCoordinates = it }.drawWithContent {
                    drawContent()
                    val result = textLayout
                    if (animationEnabled && follow && targetStart >= 0 && result != null && targetStart < result.layoutInput.text.length && (animating || vm.isRecording)) {
                        val box = result.getBoundingBox(targetStart)
                        var left = box.left; var right = box.right
                        for (index in targetStart + 1 until minOf(targetEnd, result.layoutInput.text.length)) {
                            val extra = result.getBoundingBox(index); left = minOf(left, extra.left); right = maxOf(right, extra.right)
                        }
                        val x = (left + right) / 2f
                        val y = box.center.y
                        val line = result.getLineForOffset(targetStart)
                        val bottom = result.getLineBottom(line)
                        val railY = bottom + 20.dp.toPx()
                        val carY = bottom + 14.dp.toPx()
                        drawLine(rail, Offset(0f, railY), Offset(size.width, railY), 0.65.dp.toPx())
                        drawRoundRect(carriage, Offset(x - 16.dp.toPx(), carY), Size(32.dp.toPx(), 11.dp.toPx()), CornerRadius(3.dp.toPx()))
                        // Original matte botanical ornament: three restrained leaves.
                        for (leaf in -1..1) {
                            val cx = x + leaf * 7.dp.toPx()
                            drawOval(rail.copy(alpha = .65f), Offset(cx - 1.4.dp.toPx(), carY + 5.dp.toPx()), Size(3.dp.toPx(), 1.7.dp.toPx()), style = Stroke(.5.dp.toPx()))
                        }
                        val headY = if (contact) y else bottom + 4.dp.toPx()
                        drawLine(rail, Offset(x, carY + 2.dp.toPx()), Offset(x, headY), .7.dp.toPx(), StrokeCap.Round)
                        drawRoundRect(rail, Offset(x - 2.dp.toPx(), headY - 1.dp.toPx()), Size(4.dp.toPx(), 2.dp.toPx()), CornerRadius(.7.dp.toPx()))
                        if (contact) {
                            val covering = result.layoutInput.text.spanStyles.filter { it.start <= targetStart && it.end >= targetEnd }
                            val actualAlpha = covering.lastOrNull { it.item.color != Color.Unspecified }?.item?.color?.alpha ?: 1f
                            val railInRoot = editorCoordinates?.takeIf { it.isAttached }?.localToRoot(Offset(0f, railY))?.y
                            MechanismAudit.record(StrikeSample(targetStart, targetEnd, revealed, x, y, x, headY, contactFrame, actualAlpha > 0f, railInRoot))
                        }
                    }
                },
                decorationBox = { inner ->
                    if (field.text.isEmpty()) Text("Начни диктовать или писать…", style = textStyle.copy(color = draft.copy(alpha = .65f)))
                    inner()
                }
            )
            }
            // Status overlays the viewport so it cannot move the writing line.
            if (animating && canonical.length - revealed > 60) {
                Text("Очередь печати: ${canonical.length - revealed}. Текст уже сохранён.",
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.align(Alignment.TopCenter).background(MaterialTheme.colorScheme.background).padding(6.dp))
            }
        }
        if (!follow || actions.hasUserTarget) TextButton(onClick = { actions.appendIntent() }, modifier = Modifier.fillMaxWidth().semantics { contentDescription = "↓ В конец: диктовать в конец документа" }) { Text("↓ В конец") }
    }
}
