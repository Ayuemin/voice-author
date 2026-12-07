package io.github.ayuemin.voiceauthor

import android.animation.ValueAnimator
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * State for [LibraryDrawer].
 *
 * The offset is stored as a fraction of the sheet width: `0f` is fully open and
 * `-1f` is fully closed. A fraction survives rotation and window resizes without a
 * partially dragged sheet jumping.
 *
 * Integrating screen:
 *  - read [isOpen] for a fallback header button (`if (state.isOpen) state.close()`);
 *  - call [open], [close] or [toggle] rather than editing a flag;
 *  - [LibraryDrawer] already installs a [BackHandler] that closes the drawer, so the
 *    host does not need to map back itself.
 */
@Stable
class LibraryDrawerState(initiallyOpen: Boolean = false) {

    /** Drawer position: 0 = open, -1 = closed. Not animated while a finger drags. */
    internal var offset by mutableFloatStateOf(if (initiallyOpen) 0f else -1f)
        private set
    internal var scope: CoroutineScope? = null
    private var settleJob: Job? = null

    /** Target/open state. Set before the settle animation starts. */
    var isOpen by mutableStateOf(initiallyOpen)
        private set

    /** True while a finger actively drags the drawer. */
    var isDragging by mutableStateOf(false)
        private set

    /** True while the sheet must stay composed (open, dragging or settling). */
    var isVisible by mutableStateOf(initiallyOpen)
        private set

    /**
     * Work area (editor or reading page) in window-root coordinates, recorded by
     * [libraryDrawerPage]. A plain field on purpose: it is written from layout and read
     * only when a gesture starts, so it must not invalidate composition or restart input.
     */
    internal var pageBoundsInRoot: Rect? = null

    /** Visible fraction of the sheet: 0 closed, 1 open. Safe in draw/layout code. */
    val progress: Float
        get() = (offset + 1f).coerceIn(0f, 1f)

    fun open() = settle(open = true)

    fun close() = settle(open = false)

    fun toggle() = settle(open = !isOpen)

    /** Called once per drag, before the first delta is applied. */
    internal fun startDrag() {
        settleJob?.cancel()
        isDragging = true
        isVisible = true
    }

    /** Applies a drag delta immediately (snap, no animation). */
    internal fun dragBy(widthFraction: Float) {
        if (!isDragging) return
        offset = (offset + widthFraction).coerceIn(-1f, 0f)
    }

    internal fun settle(open: Boolean) {
        isOpen = open
        isDragging = false
        if (open) isVisible = true
        val animationScope = scope
        if (animationScope == null) {
            // Not composed yet: no animation is possible, so close immediately.
            isVisible = open
            return
        }
        settleJob?.cancel()
        settleJob = animationScope.launch {
            // Honour the system "Remove animations" accessibility setting.
            val spec: AnimationSpec<Float> = if (ValueAnimator.areAnimatorsEnabled()) {
                tween(durationMillis = 240, easing = FastOutSlowInEasing)
            } else {
                snap()
            }
            Animatable(offset, visibilityThreshold = 0.001f).animateTo(if (open) 0f else -1f, spec) {
                offset = value
            }
            if (!isOpen) isVisible = false
        }
    }

    /** Re-applies the requested open/closed position if it changed before composition. */
    internal fun settleIfNeeded() {
        if (isDragging || scope == null) return
        val settled = if (isOpen) 0f else -1f
        if (offset == settled) {
            if (isVisible != isOpen) isVisible = isOpen
        } else {
            settle(isOpen)
        }
    }

    internal fun detach() {
        settleJob?.cancel()
        settleJob = null
        scope = null
    }
}

@Composable
fun rememberLibraryDrawerState(initiallyOpen: Boolean = false): LibraryDrawerState =
    remember { LibraryDrawerState(initiallyOpen) }

/**
 * Records the page work area where a rightward swipe opens the drawer.
 *
 * Apply it to the editor or reading page container only, never to the whole screen, the
 * toolbar, the IME or the bottom action bar. The recorded bounds are used solely at the
 * start of a gesture: they gate where a swipe may begin. If this modifier is missing and
 * no `pageBounds` provider is supplied to the drawer, it keeps the old narrow left-edge
 * strip behavior.
 *
 * The host may also pass explicit bounds through the drawer's `pageBounds` argument; those
 * take precedence over the bounds recorded here.
 */
fun Modifier.libraryDrawerPage(state: LibraryDrawerState): Modifier =
    onGloballyPositioned { state.pageBoundsInRoot = it.boundsInRoot() }

/**
 * Wraps the whole screen in a modal library drawer that is opened by swiping right
 * anywhere over the page work area (see [libraryDrawerPage]) and closed by swiping left,
 * tapping the scrim or pressing back.
 *
 * Typical integration:
 * ```
 * val library = rememberLibraryDrawerState()
 * LibraryDrawer(
 *     state = library,
 *     sheetContent = { Library(vm, Modifier.fillMaxSize()) },
 * ) {
 *     // existing screen content, unchanged
 * }
 * // optional fallback if the system owns the left-edge gesture:
 * IconButton(onClick = library::open) { ... }
 * ```
 *
 * Integration notes:
 *  - The wrapper must be the outermost full-size container, inside the theme, so
 *    the sheet can cover the whole editor. The sheet is edge-to-edge; apply window
 *    insets inside [sheetContent].
 *  - The drawer installs its own [BackHandler] while open. It is composed after
 *    [content], so it wins over a host BackHandler; do not keep another sheet open
 *    at the same time.
 *  - Mark the editor/reading page container with [libraryDrawerPage]. Only that page area
 *    starts an opening swipe; the toolbar, IME, buttons and the rest of the screen are
 *    never claimed. Swipes a child already owns (long-press selection, selection handles,
 *    vertical scrolling) are left alone.
 *  - The narrow left-edge strip is still excluded from Android's Back gesture (as before);
 *    the rest of the edge belongs to the system, so Back keeps working. Without page
 *    bounds the old 24dp strip remains the only opening area. Provide the header button
 *    as a fallback.
 *  - Layout assumes LTR (sheet on the left).
 */
@Composable
fun LibraryDrawer(
    state: LibraryDrawerState,
    modifier: Modifier = Modifier,
    gesturesEnabled: Boolean = true,
    /**
     * Page work area in window-root coordinates, or `null` when the old edge strip is used.
     * Read when a gesture starts, so it may follow layout without restarting input.
     * [libraryDrawerPage] is the convenient way to supply the same bounds.
     */
    pageBounds: (() -> Rect?)? = null,
    sheetWidthFraction: Float = 0.88f,
    edgeSwipeWidth: Dp = 24.dp,
    scrimColor: Color = Color.Black.copy(alpha = 0.45f),
    onDismissRequest: () -> Unit = { state.close() },
    sheetContent: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val edgePx = with(density) { edgeSwipeWidth.toPx() }
    val gestureHeightPx = with(density) { 160.dp.toPx() }
    val scope = rememberCoroutineScope()
    val currentPageBounds = rememberUpdatedState(pageBounds)
    // Origin of this full-size box in window-root coordinates. A plain array, updated from
    // layout and read only while a gesture starts, so it never causes recomposition or a
    // pointer-input restart.
    val drawerOrigin = remember { FloatArray(2) }
    val sheetFocus = remember { FocusRequester() }

    // Move keyboard/accessibility focus into the sheet so TalkBack announces the pane and
    // the editor stops receiving input while the modal is open. Restoring focus on close
    // is the host's job (the editor keeps its own focus policy).
    LaunchedEffect(state.isOpen) {
        if (state.isOpen) {
            withFrameNanos { }
            runCatching { sheetFocus.requestFocus() }
        }
    }

    // `open()` may be called before the drawer is composed (scope is null), so re-sync here.
    LaunchedEffect(state) {
        state.scope = scope
        state.settleIfNeeded()
    }
    DisposableEffect(state) { onDispose { state.detach() } }

    BoxWithConstraints(modifier.fillMaxSize().clipToBounds()) {
        val viewportPx = constraints.maxWidth.toFloat()
        val sheetPx = (viewportPx * sheetWidthFraction).coerceAtLeast(1f)
        val sheetDp = with(density) { sheetPx.toDp() }

        fun settleFrom(velocityPxPerSecond: Float) =
            state.settle(settleOpen(state.offset, velocityPxPerSecond / sheetPx))

        Box(
            Modifier
                .fillMaxSize()
                .onGloballyPositioned { drawerOrigin[0] = it.positionInRoot().x; drawerOrigin[1] = it.positionInRoot().y }
                .then(if (gesturesEnabled) Modifier.systemGestureExclusion { coords ->
                    // Keep only the narrow strip out of the system Back gesture; the page area
                    // itself is not excluded so Back still works over the editor.
                    val height = gestureHeightPx.coerceAtMost(coords.size.height.toFloat())
                    val top = (coords.size.height - height) / 2f
                    Rect(0f, top, edgePx.coerceAtMost(coords.size.width.toFloat()), top + height)
                } else Modifier)
                // Initial pass: the page area is observed before the text field sees the
                // gesture, so a right swipe anywhere over the page can open the drawer even
                // when the text field would claim it. Nothing is consumed until the drag is
                // definitely horizontal and rightward and no child has claimed it, so taps,
                // vertical scroll, long-press selection and selection handles stay intact.
                .pointerInput(sheetPx, gesturesEnabled, edgePx) {
                    val resolvedBounds: () -> Rect? = {
                        currentPageBounds.value?.invoke() ?: state.pageBoundsInRoot
                    }
                    detectHorizontalDrag(
                        pass = PointerEventPass.Initial,
                        direction = 1f,
                        // Convert node-local positions to window-root coordinates.
                        toRoot = { it + Offset(drawerOrigin[0], drawerOrigin[1]) },
                        enabled = { gesturesEnabled && !state.isOpen && !state.isDragging },
                        canStart = { rootPosition ->
                            val bounds = resolvedBounds()
                            if (bounds == null) {
                                // No page bounds supplied: keep the old 24dp edge strip.
                                rootPosition.x <= drawerOrigin[0] + edgePx
                            } else {
                                bounds.contains(rootPosition)
                            }
                        },
                        onStart = { state.startDrag() },
                        onDrag = { dx -> state.dragBy(dx / sheetPx) },
                        onEnd = { v -> settleFrom(v) },
                    )
                }
        ) {
            // Content behind the modal is hidden from accessibility while the drawer is engaged.
            Box(if (state.isVisible) Modifier.clearAndSetSemantics {} else Modifier) { content() }

            if (state.isVisible) {
                // Scrim alpha is read in the draw phase, so dragging never recomposes content.
                // `clickable` provides both the tap handler and the accessible click action.
                val scrimInteraction = remember { MutableInteractionSource() }
                Box(
                    Modifier
                        .fillMaxSize()
                        .drawBehind {
                            drawRect(scrimColor.copy(alpha = scrimColor.alpha * state.progress))
                        }
                        .clickable(
                            interactionSource = scrimInteraction,
                            indication = null,
                            onClickLabel = "Закрыть библиотеку",
                            onClick = onDismissRequest,
                        )
                )

                Surface(
                    modifier = Modifier
                        .align(Alignment.CenterStart)
                        .width(sheetDp)
                        .fillMaxHeight()
                        .offset { IntOffset((state.offset * sheetPx).roundToInt(), 0) }
                        .semantics {
                            paneTitle = "Библиотека"
                            contentDescription = "Библиотека"
                        }
                        .focusRequester(sheetFocus)
                        .focusable()
                        .testTag("library-drawer-sheet")
                        .pointerInput(sheetPx) {
                            detectHorizontalDrag(
                                pass = PointerEventPass.Main,
                                direction = -1f,
                                // Also let a finger catch the sheet while it settles closed.
                                enabled = { state.isVisible },
                                canStart = { true },
                                onStart = { state.startDrag() },
                                onDrag = { dx -> state.dragBy(dx / sheetPx) },
                                onEnd = { v -> settleFrom(v) },
                            )
                        },
                    shape = RoundedCornerShape(topEnd = 20.dp, bottomEnd = 20.dp),
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp,
                    shadowElevation = 8.dp,
                ) {
                    Box(Modifier.fillMaxSize()) { sheetContent() }
                }
            }
        }
    }

    // Composed AFTER content() on purpose: BackHandler dispatches to the most recently
    // registered enabled callback, so the host's handlers (composed inside content)
    // do not see back while the drawer is open. `isVisible` keeps back from reaching the
    // host during the short close animation.
    BackHandler(enabled = state.isVisible) { state.close() }
}

/**
 * Boolean-friendly overload for screens that keep the flag in their own state.
 *
 * `open` is the requested position; [onOpenChange] is called when the drawer itself
 * closes (swipe, scrim, back), so the caller can mirror it. The flag must be hoisted
 * state: `var open by remember { mutableStateOf(false) }`.
 */
@Composable
fun LibraryDrawer(
    open: Boolean,
    onOpenChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    pageBounds: (() -> Rect?)? = null,
    sheetWidthFraction: Float = 0.88f,
    edgeSwipeWidth: Dp = 24.dp,
    scrimColor: Color = Color.Black.copy(alpha = 0.45f),
    sheetContent: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    val state = rememberLibraryDrawerState(open)

    // External request -> drawer.
    LaunchedEffect(open) { if (open != state.isOpen) state.settle(open) }
    // Drawer-initiated close -> caller. Converges: after onOpenChange(false) `open` is false.
    LaunchedEffect(state.isOpen) { if (state.isOpen != open) onOpenChange(state.isOpen) }

    LibraryDrawer(
        state = state,
        modifier = modifier,
        pageBounds = pageBounds,
        sheetWidthFraction = sheetWidthFraction,
        edgeSwipeWidth = edgeSwipeWidth,
        scrimColor = scrimColor,
        sheetContent = sheetContent,
        content = content,
    )
}

/** Sheet-widths per second that count as a dismiss/open fling. */
private const val FLING_FRACTION_PER_SECOND = 1.0f

/** Outcome of classifying the movement of one pointer, see [classifySwipe]. */
internal enum class SwipeVerdict {
    /** Too little movement to decide; keep observing without consuming anything. */
    Pending,

    /** Horizontal movement in the requested direction: claim the gesture. */
    Claim,

    /** Vertical intent or the wrong direction: never claim it. */
    Abandon,
}

/**
 * Decides whether a pointer has become a swipe for `direction`.
 *
 * Pure on purpose: the gesture recognizer feeds accumulated movement here, and unit tests
 * can verify the direction and vertical-intent rules without a device. A vertical move that
 * reaches the slop while clearly exceeding the horizontal one abandons the gesture first,
 * so nested vertical scrolling is never stolen. A diagonal move within the slop stays
 * [SwipeVerdict.Pending]; only movement past the slop in the requested direction is claimed.
 */
internal fun classifySwipe(totalX: Float, totalY: Float, slop: Float, direction: Float): SwipeVerdict = when {
    abs(totalY) > slop && abs(totalY) >= abs(totalX) -> SwipeVerdict.Abandon
    abs(totalX) <= slop -> SwipeVerdict.Pending
    totalX * direction <= 0f -> SwipeVerdict.Abandon
    else -> SwipeVerdict.Claim
}

private fun settleOpen(offsetFraction: Float, velocityWidthsPerSecond: Float): Boolean = when {
    velocityWidthsPerSecond > FLING_FRACTION_PER_SECOND -> true
    velocityWidthsPerSecond < -FLING_FRACTION_PER_SECOND -> false
    else -> offsetFraction > -0.5f
}

/**
 * Detects an unconsumed horizontal drag. Vertical intent abandons the gesture before
 * anything is consumed, so nested vertical scrolling keeps working. Once claimed, every
 * move is consumed and forwarded immediately (no animation).
 *
 * Two interception modes:
 *  - [PointerEventPass.Main]: the node sits under its own children (the sheet), so a move
 *    arriving here has already travelled through them and `isConsumed` is meaningful.
 *  - [PointerEventPass.Initial]: the node is an ancestor that sees the event before the
 *    page's children do, so their claim cannot be observed in that pass. The recognizer
 *    waits for the Main pass of the same event and claims only if no descendant consumed
 *    that move. Long-press selection, selection handles, IME and scrollers therefore keep
 *    their gestures; only the first claimed event waits for the Main pass, afterwards the
 *    Initial pass consumes every move, so a running drag stays glued to the finger.
 *
 * Nothing at all is consumed before a claim, so taps and vertical intent pass through
 * untouched.
 */
private suspend fun PointerInputScope.detectHorizontalDrag(
    pass: PointerEventPass,
    /** +1 claims rightward drags, -1 claims leftward drags. */
    direction: Float,
    /** Maps a node-local position to the coordinate space used by [canStart]. */
    toRoot: (Offset) -> Offset = { it },
    enabled: () -> Boolean,
    canStart: (Offset) -> Boolean,
    onStart: () -> Unit,
    onDrag: (Float) -> Unit,
    onEnd: (Float) -> Unit,
) {
    val deferClaimToMain = pass == PointerEventPass.Initial
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = pass)
        if (!enabled() || !canStart(toRoot(down.position))) return@awaitEachGesture

        val tracker = VelocityTracker()
        tracker.addPosition(down.uptimeMillis, down.position)
        val slop = viewConfiguration.touchSlop
        var totalX = 0f
        var totalY = 0f
        var started = false
        var finished = false

        try {
            while (true) {
                val event = awaitPointerEvent(pass)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break

                if (!change.pressed) {
                    tracker.addPosition(change.uptimeMillis, change.position)
                    finished = true
                    if (started) onEnd(tracker.calculateVelocity().x)
                    break
                }
                // A second finger means an app-level gesture (e.g. a pinch); do not own it.
                if (event.changes.count { it.pressed } > 1) {
                    finished = true
                    if (started) onEnd(tracker.calculateVelocity().x)
                    break
                }
                tracker.addPosition(change.uptimeMillis, change.position)

                val dx = change.positionChange().x
                val dy = change.positionChange().y

                if (started) {
                    change.consume()
                    onDrag(dx)
                    continue
                }

                // Always reach the Main pass first in this mode: the down and every move are
                // claimed there by a child that owns them (tap, long press, selection).
                val observed = if (deferClaimToMain) {
                    val main = awaitPointerEvent(PointerEventPass.Main)
                    main.changes.firstOrNull { it.id == down.id } ?: break
                } else {
                    change
                }
                // A child (text field, scroller, selection) already owns the gesture.
                if (observed.isConsumed) break
                if (!observed.pressed) {
                    finished = true
                    break
                }

                totalX += dx
                totalY += dy
                when (classifySwipe(totalX, totalY, slop, direction)) {
                    SwipeVerdict.Abandon -> break
                    SwipeVerdict.Pending -> continue
                    SwipeVerdict.Claim -> {
                        started = true
                        onStart()
                        observed.consume()
                        // Apply the movement accumulated before touch slop so the sheet
                        // stays glued to the finger instead of lagging by the slop.
                        onDrag(totalX)
                    }
                }
            }
        } finally {
            // The gesture can be cancelled outright (e.g. the system claims edge back);
            // never leave the state stuck in "dragging".
            if (started && !finished) {
                finished = true
                onEnd(tracker.calculateVelocity().x)
            }
        }
    }
}
