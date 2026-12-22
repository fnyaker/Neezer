package fr.neezer.mobile.feature.discovery

import androidx.compose.foundation.background
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzRowSleeve
import fr.neezer.mobile.designsystem.NzRowSource
import fr.neezer.mobile.designsystem.ListWindow
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzRowTitle
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzSelect
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.NzAppear
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.SwipeRow
import fr.neezer.mobile.designsystem.nzDuration
import fr.neezer.mobile.designsystem.nzIsPlaying
import fr.neezer.mobile.feature.trackactions.ListContext
import fr.neezer.mobile.feature.trackactions.NzPlayAllButton
import uniffi.nz_ffi.TrackRow

/** What a shelf page's controls do. */
data class ShelfActions(
    val back: () -> Unit = {},
    val playAll: () -> Unit = {},
    val shuffle: () -> Unit = {},
    val search: (String) -> Unit = {},
    val sort: (String) -> Unit = {},
    val reverse: () -> Unit = {},
    val playRow: (TrackRow) -> Unit = {},
    val queueNext: (TrackRow) -> Unit = {},
    val more: (TrackRow) -> Unit = {},
    val retry: () -> Unit = {},
    val openReleases: () -> Unit = {},
)

/**
 * One release shelf (lot MB14), `routes/ReleaseShelf.svelte` ported.
 *
 * A read-only sibling of a playlist page: the banner (a mosaic, the facts, the
 * shelf's own description), « Lire » and « Mélanger », then the windowed titles
 * with their search and sort. On a phone the banner is a 96 dp sleeve beside
 * the title, and the toolbar puts the search on its own line — the page's own
 * two breakpoints.
 */
@Composable
fun ReleaseShelfScreen(
    state: ReleaseShelfModel.State,
    actions: ShelfActions,
    modifier: Modifier = Modifier,
    /** The context « Lire » plays the shelf under: `releases` and the shelf's kind. */
    playContext: ListContext? = null,
) {
    val colors = Sillon.colors
    val type = Sillon.type
    CompositionLocalProvider(LocalContentColor provides colors.tx) {
    NzSwap(
        targetState = shelfPhase(state),
        modifier = modifier,
        label = "sorties",
    ) { phase ->
    when (phase) {
        DISCOVERY_LOADING -> Column(Modifier.padding(NzSpacing.pageX)) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(colors.s1)
                    .testTag(DISCOVERY_SHELF_LOADING_TAG),
            )
        }

        DISCOVERY_FAILED -> {
            val failed = state.screen as? ScreenState.Failed
            Box(Modifier.padding(NzSpacing.l)) {
                LoadFailed(
                    cause = failed?.cause.orEmpty(),
                    onRetry = { failed?.retry?.invoke() },
                    title = DiscoveryCopy.SHELF_FAILED,
                )
            }
        }

        else -> {
            val page = (state.screen as? ScreenState.Ready)?.data ?: return@NzSwap
            val window = rememberShelfWindow(page, state)
            val listState = rememberLazyListState()
            // The model's page is the first one: this reads only for a person who
            // scrolled past it when the shelf is replaced.
            fr.neezer.mobile.designsystem.NzPrimeWindow(window, listState, SHELF_HEAD_ITEMS, SHELF_VISIBLE_ROWS)
            LaunchedEffect(window) {
                snapshotFlow { listState.firstVisibleItemIndex to listState.isScrollInProgress }
                    .collect { (first, scrolling) ->
                        // The banner, the actions and the toolbar are the first
                        // three items: row 0 is item 3.
                        val row = (first - SHELF_HEAD_ITEMS).coerceAtLeast(0)
                        window.onVisible(row, row + SHELF_VISIBLE_ROWS, scrolling)
                    }
            }
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = NzSpacing.xxl),
            ) {
                item(key = "banner") {
                    Banner(page, back = actions.back, stale = state.stale)
                }
                item(key = "actions") {
                    Row(
                        modifier = Modifier.padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.s),
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // « Pause » while THIS shelf plays (`releases`/<shelf kind>).
                        NzPlayAllButton(
                            context = playContext,
                            onPlay = actions.playAll,
                            enabled = state.rowCount > 0,
                        )
                        NzButton(
                            text = "Mélanger",
                            glyph = NzGlyph.Shuffle,
                            kind = NzButtonKind.Ghost,
                            onClick = actions.shuffle,
                            enabled = state.rowCount > 0,
                        )
                    }
                }
                item(key = "toolbar") {
                    Toolbar(state, actions)
                }
                if (state.rowCount == 0 && state.searching) {
                    item(key = "no-match") {
                        // The filtered empty appears in flow, enter only (M7).
                        NzAppear(visible = true) {
                            Text(
                                "Aucun titre ne correspond à « ${state.query} ».",
                                style = type.body,
                                color = colors.dim,
                                modifier = Modifier.padding(NzSpacing.pageX),
                            )
                        }
                    }
                }
                if (!state.searching && state.rowCount == 0) {
                    item(key = "empty") {
                        EmptyState(
                            title = "Rien par ici pour l'instant",
                            glyph = NzGlyph.Sparkles,
                            actionLabel = "Voir les nouveautés",
                            onAction = actions.openReleases,
                        )
                    }
                }
                items(
                    count = window.len,
                    key = { index -> "row-$index" },
                ) { index ->
                    val row = window.rowAt(index)
                    if (row == null) {
                        // A page that has not landed yet: a skeleton, never a blank row.
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(56.dp)
                                .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.xs)
                                .clip(RoundedCornerShape(NzRadius.field))
                                .background(colors.s1),
                        )
                    } else {
                        // The designsystem's `TrackRowView` is a FIXED 56 dp and its
                        // two lines overlap at the 200 % scale (MB6's note, whose
                        // search draws its own row for the same reason): this row is
                        // `heightIn`, and it keeps the swipe that queues the title.
                        ShelfRowView(
                            row = row,
                            onClick = { actions.playRow(row) },
                            onMore = { actions.more(row) },
                            onSwipeQueue = { actions.queueNext(row) },
                        )
                    }
                }
            }
        }
    }
    }
    }
}

/** The items above row 0: the banner, the actions, the toolbar. */
private const val SHELF_HEAD_ITEMS = 3

/** Rows a phone screen shows at once, for the window's viewport report. */
private const val SHELF_VISIBLE_ROWS = 16

/**
 * The shelf's rows, windowed over the handle (rule 4): the list used to draw
 * only the 64 rows the model read first, so a 400-title shelf ended at 64.
 * Rebuilt on [ReleaseShelfModel.State.wake] (a search or a sort re-ordered the
 * handle), and seeded with the page the model already holds, so the first frame
 * costs no `window()` call and draws no skeleton.
 */
@Composable
private fun rememberShelfWindow(page: ShelfPage, state: ReleaseShelfModel.State): ListWindow =
    remember(page, state.wake) {
        val rows = page.rows
        ListWindow(
            object : NzRowSource {
                override fun len(): Int = rows.len()
                override fun window(start: Int, count: Int): List<TrackRow> = rows.window(start, count)
            },
            ReleaseShelfModel.PAGE,
        ).also { window ->
            state.rows.take(window.len).forEachIndexed { index, row -> window.rows[index] = row }
            if (state.rows.isNotEmpty()) window.loadedPages[0] = Unit
        }
    }

/** The shelf's three phases, as the [NzSwap] target. */
internal fun shelfPhase(state: ReleaseShelfModel.State): String = when (state.screen) {
    is ScreenState.Loading -> DISCOVERY_LOADING
    is ScreenState.Failed -> DISCOVERY_FAILED
    is ScreenState.Ready -> DISCOVERY_READY
}

/** The shelf's loading placeholder, for the phase test. */
internal const val DISCOVERY_SHELF_LOADING_TAG = "sorties-chargement"

/** The banner: a mosaic, "Nouveautés · 12 titres · 3 sorties · 1:02:10", the title. */
@Composable
private fun Banner(page: ShelfPage, back: () -> Unit, stale: Boolean) {
    val colors = Sillon.colors
    val type = Sillon.type
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.s2)
            .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.pageY),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            NzIconButton(glyph = NzGlyph.ChevronLeft, contentDescription = "Retour aux nouveautés", onClick = back)
            Text(
                page.facts + if (page.totalDurationS > 0u) " · ${discDuration(page.totalDurationS.toLong())}" else "",
                style = type.label,
                color = colors.dim,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.m), verticalAlignment = Alignment.CenterVertically) {
            Mosaic(covers = page.mosaic, seed = page.key, size = 96.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
                Text(
                    page.title,
                    style = type.displaySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                if (stale) {
                    Text(DiscoveryCopy.OFFLINE_KEPT, style = type.label, color = colors.dim)
                }
            }
        }
    }
}

/** The search, the sort picker and the arrow that reverses the order. */
@Composable
private fun Toolbar(state: ReleaseShelfModel.State, actions: ShelfActions) {
    val colors = Sillon.colors
    val type = Sillon.type
    Column(
        modifier = Modifier.padding(horizontal = NzSpacing.pageX),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        SearchField(query = state.query, onQuery = actions.search)
        // `FlowRow`: the SPA's toolbar wraps, and six pills at the 200 % scale
        // are wider than a phone — a LazyRow would hide the sort behind a swipe.
        // `ReleaseShelf.svelte`'s toolbar: the sort select, then the button that
        // reverses the order (`.btn-icon.rev`).
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            NzSelect(
                options = ReleaseShelfModel.SORTS,
                selected = state.sort,
                onSelect = { actions.sort(it) },
                label = "Trier par",
                modifier = Modifier.weight(1f),
            )
            NzIconButton(
                glyph = NzGlyph.Sort,
                contentDescription = "Inverser l'ordre",
                selected = state.descending,
                outlined = true,
                onClick = actions.reverse,
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                discTracks(state.rowCount),
                style = type.label,
                color = colors.dim,
                modifier = Modifier.semantics { contentDescription = "Titres affichés" },
            )
        }
    }
}


/**
 * One title of the shelf: a sleeve, the two lines, the duration, the ⋯ — and a
 * right swipe that queues it (« Lire ensuite », the list's gesture).
 */
@Composable
private fun ShelfRowView(
    row: TrackRow,
    onClick: () -> Unit,
    onMore: () -> Unit,
    onSwipeQueue: () -> Unit,
) {
    val colors = Sillon.colors
    val type = Sillon.type
    // The design system's one swipe (`SwipeRow`): the row follows the finger,
    // the strip it uncovers says « Lire ensuite », a leftward drag stays the
    // pager's, and the row is transparent over the cover ground. The shelf's own
    // copy never moved the row (its offset was a local) and painted it on the
    // flat theme ground.
    SwipeRow(onQueue = onSwipeQueue) { rowModifier ->
        Row(
            modifier = rowModifier
                .heightIn(min = 56.dp)
                // `TrackRow.svelte`: a long press anywhere on the row is its menu,
                // the ⋯ too.
                .combinedClickable(
                    role = Role.Button,
                    onClick = onClick,
                    onLongClick = onMore,
                    onLongClickLabel = "Plus d'actions pour ${row.title}",
                )
                .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
        ) {
            val playing = nzIsPlaying(row.key)
            NzRowSleeve(row = row, playing = playing, seed = row.album.ifEmpty { row.key })
            Column(Modifier.weight(1f)) {
                NzRowTitle(row = row, playing = playing)
                fr.neezer.mobile.designsystem.NzArtistLine(row = row, style = type.rowSub, color = colors.dim)
            }
            Text(nzDuration(row.durationS.toInt()), style = type.mono, color = colors.dim)
            NzIconButton(
                glyph = NzGlyph.MoreVertical,
                contentDescription = "Actions pour ${row.title}",
                onClick = onMore,
            )
        }
    }
}
