package fr.neezer.mobile.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import uniffi.nz_ffi.TrackRow

/** One queue row's height (`--q-row-h`: 56 px in the SPA, 56 dp here). */
val QUEUE_ROW_HEIGHT = 56.dp

/**
 * What a queue editor's gestures do: the phone's own player ([`QueueSheet`] in
 * `:feature:nowplaying`) and another player driven from this phone (the loan's
 * screen in `:feature:remote`) wire the SAME list to their own commands — the
 * SPA's `QueueList.svelte` is one component for both, because its player store
 * is rebound; here the list is one and the actions are handed in.
 */
class QueueEditorActions(
    /** A tap on a row: play from there. The key names the row (`resolveIndex`). */
    val pick: (index: Int, key: String) -> Unit,
    /** The ✕ of an upcoming row. */
    val remove: (index: Int, key: String) -> Unit,
    /** A drag on the grip, released on another upcoming slot. */
    val move: (from: Int, to: Int) -> Unit,
    /** « Vider la file »: everything after the playing row. */
    val clear: () -> Unit,
    /** A long press: the row's menu, where the surface has one. */
    val more: ((index: Int, row: TrackRow) -> Unit)? = null,
    /** The « + » of an upcoming row (`QueueList.svelte`'s `.qadd`): the playlist picker. */
    val add: ((index: Int, row: TrackRow) -> Unit)? = null,
    /** « Enregistrer en playlist » (`.qsave`): the whole queue as a new playlist. */
    val saveAll: (() -> Unit)? = null,
)

/**
 * The queue editor — `QueueList.svelte`, the ONE component the SPA shares by the
 * phone's sheet and the desktop's two panels.
 *
 * The rules it keeps, and why each one is here rather than in the player:
 *
 * - **Only what is AFTER the playhead can move or be removed.** A queue is for
 *   what is coming; moving the title being heard is not something a queue is for.
 *   The players refuse it as well, so a
 *   gesture and the model cannot disagree.
 * - **A drag never depends on a row being mounted.** The list is windowed
 *   (`rememberListWindow`: pages of 64 as they near the viewport), so the target
 *   comes from the finger's DISTANCE divided by the row height, never from hit
 *   testing a row that may not exist; the rows between the origin and the target
 *   slide one row out of the way, which is the SPA's `rowShift`.
 * - **The playing row is an accent, the played ones recede** (the SPA's `.now` /
 *   `.past`), and neither carries controls.
 * - **4 000 rows never cross whole.** The handle is the player's; a window is 64
 *   rows, and the memory is the window's (`docs/agents/mobile.md`, rule 4).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun QueueEditorList(
    source: NzRowSource?,
    version: Long,
    index: Int,
    len: Int,
    actions: QueueEditorActions,
    modifier: Modifier = Modifier,
    /** `false` where the rows can be played but not edited (a `queue` link). */
    editable: Boolean = true,
) {
    val colors = Sillon.colors
    // Opening on the queue shows the PLAYING row in its first quarter (the SPA's
    // `followQueue`), from the first frame.
    val landing = (index - ROWS_ABOVE_PLAYING).coerceAtLeast(0)
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = landing)
    // The source is the player's own handle, adapted by `:designsystem`'s
    // `asRowSource`; a new version means Rust replaced it, so the window starts
    // again on the fresh one (`docs/agents/mobile.md`: re-window).
    val window: ListWindow? = remember(source, version) {
        source?.let { ListWindow(it) }
    }

    // Its visible page is read before the first frame, and the one the list lands
    // on: filled by an effect, every edit blinked the whole queue.
    if (window != null) {
        NzPrimeWindow(window, listState, rows = VISIBLE_ROWS)
        remember(window, landing) {
            window.prime(landing, landing + VISIBLE_ROWS)
            landing
        }
    }

    // The window asks for the page under the viewport, and for the one ahead once
    // the finger stops — never the pages a fling only crossed (`ListWindow`).
    LaunchedEffect(listState, window) {
        val engine = window ?: return@LaunchedEffect
        snapshotFlow { listState.firstVisibleItemIndex to listState.isScrollInProgress }
            .collect { (first, scrolling) ->
                engine.onVisible(first, first + VISIBLE_ROWS, scrolling)
            }
    }
    // And it follows an advance.
    LaunchedEffect(index, version) {
        if (index >= 0) listState.scrollToItem(landing)
    }

    var dragFrom by remember { mutableStateOf<Int?>(null) }
    var dragTo by remember { mutableIntStateOf(-1) }
    val density = LocalDensity.current
    val rowPx = with(density) { QUEUE_ROW_HEIGHT.toPx() }

    Column(modifier.fillMaxWidth()) {
        val upcoming = (len - index - 1).coerceAtLeast(0)
        if (upcoming > 0) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = NzSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    // `.qcount`: mono 11 px, 500, 0.08em, UPPERCASE.
                    text = "À suivre · $upcoming titre${if (upcoming > 1) "s" else ""}".uppercase(java.util.Locale.FRENCH),
                    style = Sillon.type.labelMono,
                    color = colors.dim,
                    modifier = Modifier.weight(1f),
                )
                if (editable) {
                    NzIconButton(
                        glyph = NzGlyph.Trash,
                        contentDescription = "Vider la file",
                        onClick = actions.clear,
                    )
                }
            }
            val saveAll = actions.saveAll
            if (editable && saveAll != null) {
                // Sillon §7: what is left of the queue is a list one keeps.
                // `.qsave`: the header's accent action, the panel's whole width.
                NzButton(
                    text = "Enregistrer en playlist",
                    kind = NzButtonKind.Primary,
                    onClick = saveAll,
                    glyph = NzGlyph.Plus,
                    modifier = Modifier.fillMaxWidth().padding(bottom = NzSpacing.s),
                )
            }
        }

        if (window == null || len == 0) {
            Text(
                text = "La file est vide.",
                style = Sillon.type.body,
                color = colors.dim,
                modifier = Modifier.padding(vertical = NzSpacing.l),
            )
            return@Column
        }

        // A row's insert / remove / reorder plays the design system's own specs
        // (X0's `itemSpecs()`): no mount fade (M4), a 200 ms placement, a 140 ms
        // fade-out — and nothing at all at eco, no displacement at reduced.
        val specs = Sillon.motion.itemSpecs()
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            items(
                count = window.len,
                // The identity, never the index: the remove case the person does
                // most is the one `animateItem` can only move if the rows below it
                // keep their key (see [itemKey]).
                key = { at -> window.itemKey(at) },
            ) { at ->
                val row = window.rowAt(at)
                val shift = rowShift(at, dragFrom, dragTo)
                val motion = Modifier.animateItem(specs.fadeIn, specs.placement, specs.fadeOut)
                if (row == null) {
                    // A page still in flight: a skeleton row the height of a real
                    // one, never a blank (rule 3).
                    Box(
                        motion
                            .fillMaxWidth()
                            .height(QUEUE_ROW_HEIGHT)
                            .padding(vertical = NzSpacing.xxs)
                            .clip(RoundedCornerShape(NzRadius.field))
                            .background(colors.s1.copy(alpha = 0.4f)),
                    )
                } else {
                    QueueRow(
                        modifier = motion,
                        row = row,
                        index = at,
                        playing = at == index,
                        past = at < index,
                        editable = editable && at > index,
                        shiftRows = shift,
                        onPick = { actions.pick(at, row.key) },
                        onRemove = { actions.remove(at, row.key) },
                        onMore = actions.more?.let { more -> { more(at, row) } },
                        onAdd = actions.add?.let { add -> { add(at, row) } },
                        onDragStart = {
                            dragFrom = at
                            dragTo = at
                        },
                        onDrag = { dy ->
                            val from = dragFrom ?: return@QueueRow
                            val steps = (dy / rowPx).toInt()
                            // Nothing can land on or before the playing row.
                            dragTo = (from + steps).coerceIn(index + 1, len - 1)
                        },
                        onDragEnd = {
                            val from = dragFrom
                            val to = dragTo
                            dragFrom = null
                            dragTo = -1
                            if (from != null && to >= 0 && to != from) actions.move(from, to)
                        },
                    )
                }
            }
        }
    }
}


/** How many rows a phone shows; the window's preload looks one page past it. */
private const val VISIBLE_ROWS = 12

/** The played rows kept in sight above the playing one. */
private const val ROWS_ABOVE_PLAYING = 2

/**
 * A row's `LazyColumn` key, stable across a removal.
 *
 * The key this list used to carry was `"<index>:<track key>"`, which is a NEW
 * item after every removal: the rows below shift by one, so each of them was
 * torn down and rebuilt instead of moving, and `animateItem` had nothing to
 * animate — the 4 000-row case the owner asked for moved in 0 frames. The
 * identity is the track's own key; the rank only disambiguates a queue that
 * holds the same title twice (the SPA's `VirtualList` does the same), and it is
 * counted over the window's LOADED rows, so it costs no request and no whole
 * list: a page that is not loaded draws a skeleton, which has its own key.
 */
private fun ListWindow.itemKey(index: Int): String {
    val row = rowAt(index) ?: return "skeleton:$index"
    var rank = 0
    for ((other, value) in rows) if (other < index && value.key == row.key) rank += 1
    return if (rank == 0) row.key else "${row.key}#$rank"
}

/**
 * The SPA's `rowShift`: the rows between the dragged origin and the target slide
 * one row out of the way, so the list MAKES ROOM instead of drawing a line.
 */
private fun rowShift(index: Int, from: Int?, to: Int): Int {
    if (from == null || to < 0 || to == from) return 0
    return when {
        to > from && index > from && index <= to -> -1
        to < from && index >= to && index < from -> 1
        else -> 0
    }
}

/** One queue row: the sleeve, the names, and — for an upcoming one — its controls. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
internal fun QueueRow(
    row: TrackRow,
    index: Int,
    playing: Boolean,
    past: Boolean,
    editable: Boolean,
    shiftRows: Int,
    onPick: () -> Unit,
    onRemove: () -> Unit,
    onMore: (() -> Unit)?,
    onDragStart: () -> Unit,
    onDrag: (Float) -> Unit,
    onDragEnd: () -> Unit,
    modifier: Modifier = Modifier,
    onAdd: (() -> Unit)? = null,
) {
    val colors = Sillon.colors
    val density = LocalDensity.current
    var dragY by remember { mutableStateOf(0f) }
    // The drag coroutine below outlives recompositions: it must call the CURRENT
    // callbacks (the playing index and the queue length they close over move
    // while the sheet is open), not the ones of the row's first composition.
    val currentOnDragStart by rememberUpdatedState(onDragStart)
    val currentOnDrag by rememberUpdatedState(onDrag)
    val currentOnDragEnd by rememberUpdatedState(onDragEnd)
    Row(
        modifier
            .fillMaxWidth()
            .height(QUEUE_ROW_HEIGHT)
            .graphicsLayer {
                translationY = shiftRows * QUEUE_ROW_HEIGHT.toPx() + dragY
            }
            .clip(RoundedCornerShape(NzRadius.field))
            // `.qitem.now`: the playing row is told by its tinted ground and its
            // weight, never by the accent as text (lemon on Papier is unreadable);
            // `.qitem.past` fades to half.
            .then(if (playing) Modifier.background(colors.ac.copy(alpha = 0.10f)) else Modifier)
            .then(if (past) Modifier.alpha(0.5f) else Modifier)
            .combinedClickable(
                role = Role.Button,
                onClick = onPick,
                onLongClick = onMore,
            )
            .padding(horizontal = NzSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        CoverImage(url = row.cover, sizeDp = 40.dp, seed = row.id)
        Column(Modifier.weight(1f)) {
            Text(
                text = row.title,
                // `.qt`: 600, 700 on the playing row.
                style = Sillon.type.rowTitle.copy(
                    fontWeight = if (playing) {
                        androidx.compose.ui.text.font.FontWeight.W700
                    } else {
                        androidx.compose.ui.text.font.FontWeight.W600
                    },
                ),
                color = colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // A name opens its artist (the shell's door closes the player on the
            // way); the rest of the row still jumps to the title.
            NzArtistLine(row = row, style = Sillon.type.rowSub, color = colors.dim)
        }
        if (editable) {
            if (onAdd != null) {
                NzIconButton(
                    glyph = NzGlyph.Plus,
                    contentDescription = "Ajouter « ${row.title} » à une playlist",
                    onClick = onAdd,
                    size = 16.dp,
                )
            }
            NzIconButton(
                glyph = NzGlyph.Close,
                contentDescription = "Retirer « ${row.title} » de la file",
                onClick = onRemove,
                size = 16.dp,
            )
            Box(
                Modifier
                    .size(NzMinTouchTarget)
                    .semantics {
                        contentDescription =
                            "Déplacer « ${row.title} » : glisser, ou flèches haut et bas"
                    }
                    .pointerInput(index) {
                        detectDragGestures(
                            onDragStart = {
                                currentOnDragStart()
                                dragY = 0f
                            },
                            onDragEnd = {
                                dragY = 0f
                                currentOnDragEnd()
                            },
                            onDragCancel = {
                                dragY = 0f
                                currentOnDragEnd()
                            },
                        ) { change, amount ->
                            change.consume()
                            dragY += amount.y
                            currentOnDrag(dragY)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    glyph = NzGlyph.Grip,
                    size = 18.dp,
                    tint = if (dragY != 0f) colors.acText else colors.dim,
                    contentDescription = null,
                )
            }
        } else {
            // The playing and played rows keep the column the controls occupy, so
            // their durations line up with everyone else's.
            Box(Modifier.size(NzMinTouchTarget)) {
                Text(
                    text = "",
                    style = Sillon.type.mono,
                    color = colors.dim,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }
    }
}
