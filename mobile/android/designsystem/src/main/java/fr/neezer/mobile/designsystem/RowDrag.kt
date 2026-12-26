package fr.neezer.mobile.designsystem

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The height of a row that is dragged: its two lines at the person's font scale,
 * [min] at the least. Computed ONCE for a list, because a drag turns a distance
 * into a number of rows: every row has to have this height, to the pixel. Fixed
 * at 56 dp, the artist was cut on every row at 200 %.
 */
@Composable
fun nzDragRowHeight(min: Dp = 56.dp, padding: Dp = 12.dp): Dp {
    val type = Sillon.type
    return with(LocalDensity.current) {
        val lines = type.rowTitle.lineHeight.toDp() + type.rowSub.lineHeight.toDp()
        // Whole pixels, as the layout rounds each row.
        maxOf(min, lines + padding).roundToPx().toDp()
    }
}

/**
 * Reordering a windowed list with a finger — the queue's and the playlist's ONE
 * drag. The lifted row is drawn OVER the list and follows the finger; the others
 * make room; held near an edge, the list scrolls under it.
 *
 * - **The target never depends on a mounted row**: it is the lifted row's place
 *   over rows of one height ([nzDragRowHeight]), so 4 000 rows cost the ones on
 *   screen.
 * - **The gesture outlives its row.** The list scrolls the origin away, and a lazy
 *   item that goes takes its pointer handler with it: the row is pinned meanwhile.
 * - **The drop waits for the data.** Between the release and the new order the
 *   rows stay where the finger left them, then the new order takes their place in
 *   one frame ([version] moves): nothing jumps back.
 */
@Stable
class NzRowDrag internal constructor(
    private val list: LazyListState,
    private val scope: CoroutineScope,
) {
    internal var rowPx = 1f
    internal var head = 0
    internal var range: IntRange = IntRange.EMPTY
    internal var onMove: (Int, Int) -> Unit = { _, _ -> }
    internal var motion: NzMotion? = null

    internal var keyAt: (Int) -> String? = { null }
    internal var window: PageWindow<*>? = null

    /** The list's version as composed, and the one the drag started on. */
    internal var version: Any? by mutableStateOf(null)
        private set
    private var key: String? = null
    private var liftedOn: Any? by mutableStateOf(null)

    /** The version that carried a drop: its rows are drawn where they are. */
    private var placedOn: Any? by mutableStateOf(null)

    /** The lifted row's index, -1 when nothing is lifted. */
    var from: Int by mutableIntStateOf(-1)
        private set

    /** Where it would land. */
    var to: Int by mutableIntStateOf(-1)
        private set

    /** The lifted row's top, in the list's viewport (px). */
    internal var top: Float by mutableFloatStateOf(0f)
        private set
    private var finger = 0f
    private var startTop = 0f
    private var released = false
    private var waiting = false
    private var edge: Job? = null
    private var settle: Job? = null

    /** A row is in the hand, or waits for the order it made. */
    val lifted: Boolean get() = from >= 0

    /** The rows are still the ones the drag started on. */
    private val live: Boolean get() = lifted && liftedOn == version

    /** The order moved: nobody stands aside any more, and nobody walks back. */
    internal val inPlace: Boolean get() = if (lifted) !live else placedOn != null && placedOn == version

    /** How many rows the one at [index] stands aside: -1, 0 or 1. */
    internal fun shift(index: Int): Int = when {
        !live || to == from -> 0
        to > from && index > from && index <= to -> -1
        to < from && index >= to && index < from -> 1
        else -> 0
    }

    /** The row under the lifted copy: its own slot, then the one it landed on. */
    internal fun hides(index: Int): Boolean = lifted && index == (if (live) from else to)

    internal fun start(index: Int) {
        if (index !in range) return
        val slot = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == head + index } ?: return
        settle?.cancel()
        finger = slot.offset.toFloat()
        startTop = finger
        top = finger
        released = false
        waiting = false
        placedOn = null
        key = keyAt(index)
        window?.held = index
        liftedOn = version
        from = index
        to = index
    }

    internal fun drag(dy: Float) {
        if (!live || released) return
        finger += dy
        place()
        if (edgePull() != 0f && edge?.isActive != true) edge = scope.launch { scrollAtEdge() }
    }

    /** The finger is up: the row slides into its slot and the move is asked. */
    internal fun drop() {
        if (!lifted || released) return
        released = true
        edge?.cancel()
        val moved = live && to != from
        if (moved) onMove(from, to)
        settle = scope.launch {
            val target = if (moved) slotTop(to) else slotTop(from)
            val spec = motion?.displace(NzDur.Fast)
            if (target != null && spec != null) animate(top, target, animationSpec = spec) { at, _ -> top = at }
            // The order comes from Rust. One that never does (a refused move)
            // gives the rows back.
            waiting = true
            if (moved && live) delay(SETTLE_MS)
            clear()
        }
    }

    /** The gesture was taken away (another finger, a system one): nothing moves. */
    internal fun cancel() {
        if (released) return
        edge?.cancel()
        settle?.cancel()
        clear()
    }

    /**
     * The rows were read again. Under a finger the drag goes on if the row in the
     * hand is still at its place (the server's answer to the drag before).
     */
    internal fun adopt(next: Any?, rows: PageWindow<*>?, keys: (Int) -> String?) {
        keyAt = keys
        if (window !== rows) {
            window?.held = -1
            window = rows
            if (lifted) rows?.held = from
        }
        if (version == next) return
        if (live && !released && key != null && keys(from) == key) liftedOn = next
        version = next
    }

    /** The data moved: with ours in place the copy can go; under a finger, the drag is off. */
    internal fun onVersion() {
        if (!lifted || live) return
        // Still sliding into its slot: the slide clears it.
        if (!released) cancel() else if (waiting) {
            settle?.cancel()
            clear()
        }
    }

    private fun clear() {
        window?.held = -1
        placedOn = if (live) null else version
        from = -1
        to = -1
        liftedOn = null
        released = false
    }

    /** A visible row to measure from: rows have one height, so one is enough. */
    private fun slotTop(index: Int): Float? {
        val info = list.layoutInfo
        val any = info.visibleItemsInfo.firstOrNull {
            it.index - head in 0..range.last && it.offset < info.viewportEndOffset && it.offset + it.size > info.viewportStartOffset
        } ?: return null
        return any.offset + (index - (any.index - head)) * rowPx
    }

    private fun place() {
        val info = list.layoutInfo
        // Half a row past either end, never out of sight.
        top = finger.coerceIn(info.viewportStartOffset - rowPx / 2, maxOf(info.viewportEndOffset - rowPx / 2, info.viewportStartOffset.toFloat()))
        val zero = slotTop(0) ?: return
        to = ((top - zero) / rowPx).roundToInt().coerceIn(range)
    }

    /**
     * How hard the edge pulls, -1..1: nothing outside its zone, nor when the row
     * was lifted there and has not moved towards it.
     */
    private fun edgePull(): Float {
        val info = list.layoutInfo
        val zone = rowPx * EDGE_ROWS
        val up = (info.viewportStartOffset + zone - top) / zone
        val down = (top + rowPx - (info.viewportEndOffset - zone)) / zone
        return when {
            up > 0f && top < startTop && list.canScrollBackward -> -up.coerceAtMost(1f)
            down > 0f && top > startTop && list.canScrollForward -> down.coerceAtMost(1f)
            else -> 0f
        }
    }

    /**
     * Runs only while the edge pulls. The speed grows with the depth and, over
     * [RAMP_S], with the time held: precise for a few rows, 40 rows a second for a
     * long way (`ItemTouchHelper` ramps over 2 s for the same reason).
     */
    private suspend fun scrollAtEdge() = list.scroll(MutatePriority.PreventUserInput) {
        var last = withFrameNanos { it }
        var held = 0f
        while (true) {
            val now = withFrameNanos { it }
            val dt = ((now - last) / 1e9f).coerceAtMost(0.05f)
            last = now
            val pull = edgePull()
            if (pull == 0f || !live || released) break
            held += dt
            val ramp = 0.15f + 0.85f * (held / RAMP_S).coerceAtMost(1f)
            if (scrollBy(pull * abs(pull) * ramp * ramp * ROWS_PER_S * rowPx * dt) == 0f) break
            place()
        }
    }

    private companion object {
        const val EDGE_ROWS = 1.25f
        const val RAMP_S = 1.6f
        const val ROWS_PER_S = 40f

        /** Longer than any reorder the core answers, short enough to read as a refusal. */
        const val SETTLE_MS = 900L
    }
}

/**
 * @param version what changes when the rows do (a snapshot's version, a wake).
 * @param head the lazy items before row 0.
 * @param range the rows that may be lifted and landed on.
 */
@Composable
fun rememberNzRowDrag(
    list: LazyListState,
    rowHeight: Dp,
    version: Any?,
    range: IntRange,
    /** The rows' own window: it keeps the page of the one in the hand. */
    window: PageWindow<*>?,
    head: Int = 0,
    /** The identity of the row at an index, as the list has it now. */
    keyAt: (Int) -> String?,
    onMove: (from: Int, to: Int) -> Unit,
): NzRowDrag {
    val scope = rememberCoroutineScope()
    val drag = remember(list) { NzRowDrag(list, scope) }
    val rowPx = with(LocalDensity.current) { rowHeight.toPx() }
    val motion = Sillon.motion
    // The rows of a new order are composed with it in the SAME frame: read here,
    // not in an effect, or they would stand aside for one frame too many.
    Snapshot.withoutReadObservation { drag.adopt(version, window, keyAt) }
    SideEffect {
        drag.rowPx = rowPx
        drag.head = head
        drag.range = range
        drag.onMove = onMove
        drag.motion = motion
    }
    val seen = remember { arrayOf(version) }
    SideEffect {
        if (seen[0] == version) return@SideEffect
        seen[0] = version
        // A lazy list follows its first row's KEY: dropped on the first slot, the
        // row would land just above the screen. The place is kept instead.
        if (drag.lifted) list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
    }
    LaunchedEffect(version) {
        withFrameNanos { }
        drag.onVersion()
    }
    return drag
}

/** A row of a list that can be reordered: it stands aside for the lifted one. */
@Composable
fun Modifier.nzDragSlot(drag: NzRowDrag, index: Int): Modifier {
    val shift by remember(drag, index) { derivedStateOf { drag.shift(index) } }
    val aside = animateFloatAsState(
        targetValue = shift.toFloat(),
        animationSpec = Sillon.motion.displace(NzDur.Fast),
        label = "nz-drag-aside",
    )
    return graphicsLayer {
        translationY = if (drag.inPlace) 0f else aside.value * drag.rowPx
        alpha = if (drag.hides(index)) 0f else 1f
    }
}

/**
 * The copy in the hand, over the list: call it in the list's own `Box`. The row
 * is read once, as it is lifted: its page leaves the window on a long way, and
 * its index names another row the moment the order moved.
 */
@Composable
fun <T : Any> NzDragLift(drag: NzRowDrag, rowAt: (Int) -> T?, content: @Composable (row: T, index: Int) -> Unit) {
    val at = drag.from
    if (at < 0) return
    val row = remember(at) { rowAt(at) } ?: return
    Box(
        Modifier
            .offset { IntOffset(0, drag.top.roundToInt()) }
            .fillMaxWidth()
            .shadow(12.dp, RoundedCornerShape(NzRadius.field))
            .background(Sillon.colors.s2, RoundedCornerShape(NzRadius.field))
            .clearAndSetSemantics { },
    ) { content(row, at) }
}

/**
 * The grip. A finger drags it; TalkBack gets « Monter » and « Descendre », for a
 * row that draws no chevron ([steps]).
 */
@Composable
fun NzDragGrip(
    drag: NzRowDrag,
    index: Int,
    title: String,
    modifier: Modifier = Modifier,
    glyphSize: Dp = 18.dp,
    steps: Boolean = true,
) {
    val at by rememberUpdatedState(index)
    val haptics = LocalHapticFeedback.current
    val pins = LocalPinnableContainer.current
    val mine by remember(drag, index) { derivedStateOf { drag.from == index } }
    DisposableEffect(mine, pins) {
        val pin = if (mine) pins?.pin() else null
        onDispose { pin?.release() }
    }
    Box(
        modifier
            .size(NzMinTouchTarget)
            // A node of its own: merged in the row, its name replaced the title's.
            .semantics(mergeDescendants = true) {
                contentDescription = "Déplacer « $title »"
                if (steps) customActions = listOfNotNull(
                    if (at - 1 in drag.range) step("Monter") { drag.onMove(at, at - 1) } else null,
                    if (at + 1 in drag.range) step("Descendre") { drag.onMove(at, at + 1) } else null,
                )
            }
            .pointerInput(drag) {
                detectDragGestures(
                    onDragStart = {
                        haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                        drag.start(at)
                    },
                    onDragEnd = drag::drop,
                    onDragCancel = drag::cancel,
                ) { change, amount ->
                    change.consume()
                    drag.drag(amount.y)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(glyph = NzGlyph.Grip, size = glyphSize, tint = Sillon.colors.dim, contentDescription = null)
    }
}

private fun step(label: String, act: () -> Unit) = CustomAccessibilityAction(label) {
    act()
    true
}
