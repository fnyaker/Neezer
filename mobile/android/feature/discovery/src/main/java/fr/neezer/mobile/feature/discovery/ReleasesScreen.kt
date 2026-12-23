package fr.neezer.mobile.feature.discovery

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzArt
import fr.neezer.mobile.designsystem.NzArtistLine
import fr.neezer.mobile.designsystem.NzCard
import fr.neezer.mobile.designsystem.NzDur
import fr.neezer.mobile.designsystem.NzEase
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzRowTitle
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.SwipeRow
import fr.neezer.mobile.designsystem.nzDuration
import fr.neezer.mobile.designsystem.nzGlass
import fr.neezer.mobile.designsystem.nzIsPlaying
import fr.neezer.mobile.designsystem.nzItems
import fr.neezer.mobile.feature.trackactions.EntityPlayButton
import fr.neezer.mobile.feature.trackactions.ListContext
import fr.neezer.mobile.feature.trackactions.NzPlayAllButton
import java.util.Locale
import uniffi.nz_ffi.MenuPerson
import uniffi.nz_ffi.ReleaseRowData
import uniffi.nz_ffi.ReleaseShelfData
import uniffi.nz_ffi.ReleasesData
import uniffi.nz_ffi.TrackRow

/** What Nouveautés' buttons do (one record, so the screen stays a function). */
data class ReleasesActions(
    val playAll: () -> Unit = {},
    /** A card's round « Lire ». */
    val play: (ReleaseRowData) -> Unit = {},
    /** A title of the open release: its queue, from there. */
    val playAt: (ReleaseRowData, Int) -> Unit = { _, _ -> },
    /** « N titres »: opens the release's titles, or closes them. */
    val toggle: (String) -> Unit = {},
    /** A release's heart (`Releases.svelte#favoriteGroup`); `null` hides it. */
    val favorite: ((ReleaseRowData) -> Unit)? = null,
    val openShelf: (String) -> Unit = {},
    val retry: () -> Unit = {},
    /** A card's sleeve and names: the album's page. */
    val openRelease: (ReleaseRowData) -> Unit = {},
    /** Its long press: the cards' ONE menu (`Card.svelte#menu`). */
    val releaseMenu: (ReleaseRowData) -> Unit = {},
    /** A title's long press in the open release (`TrackList`): the ONE track menu. */
    val trackMenu: (TrackRow) -> Unit = {},
    /** A release's title swiped right: « Lire ensuite » (`TrackRow.svelte`). */
    val queueNext: (TrackRow) -> Unit = {},
)

/**
 * Nouveautés, `routes/Releases.svelte` ported: the bar (« Tout lire · N » and the
 * unseen pill), the two doors to the same feed as plain lists of titles, then every
 * release as a card, at once. The page is ONE lazy grid with stable keys, so a feed
 * of 120 releases composes a screenful and the next cards come as one scrolls: two
 * columns on a phone, as many as fit 180 dp on a wide window.
 */
@Composable
fun ReleasesScreen(
    state: ReleasesModel.State,
    actions: ReleasesActions,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    // The app's root provides a BLACK `LocalContentColor` (docs/agents/mobile.md,
    // MB14's note): every Text without an explicit colour would be invisible on
    // Encre. One provider per screen fixes the whole tree.
    CompositionLocalProvider(LocalContentColor provides colors.tx) {
    // The feed's phase replaces in place (M7): skeleton → releases, failure →
    // retry, the empty note. The page's bar is part of the ready
    // phase, so they enter with it.
    NzSwap(
        targetState = releasesPhase(state),
        modifier = modifier,
        label = "nouveautes",
    ) { phase ->
    when (phase) {
        DISCOVERY_LOADING -> SkeletonList(Modifier.testTag(DISCOVERY_LOADING_TAG))
        DISCOVERY_FAILED -> {
            val failed = state.screen as? ScreenState.Failed
            Column(Modifier.padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.m)) {
                ReleasesTitle()
                LoadFailed(cause = failed?.cause.orEmpty(), onRetry = { failed?.retry?.invoke() })
            }
        }

        DISCOVERY_EMPTY -> Column(Modifier.padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.m)) {
            ReleasesTitle()
            EmptyState(
                title = DiscoveryCopy.NOTHING_NEW_TITLE,
                glyph = NzGlyph.Sparkles,
                actionLabel = "Explorer",
                onAction = { actions.openShelf("discovery") },
                framed = true,
                actionGlyph = NzGlyph.Search,
            )
        }

        else -> {
            val data = (state.screen as? ScreenState.Ready)?.data ?: return@NzSwap
            ReleasesGrid(state, data, actions)
        }
    }
    }
    }
}

/** The web's phone form ends at 640 px (`Releases.svelte`, `ReleaseTile.svelte`). */
private val WidePage = 640.dp

/** How the releases share a page's width: `Releases.svelte#.releases`. */
internal data class ReleaseColumns(val count: Int, val gap: Dp, val width: Dp, val wide: Boolean)

internal fun releaseColumns(page: Dp): ReleaseColumns {
    val wide = page >= WidePage
    val room = page - NzSpacing.pageX * 2
    val gap = if (wide) 16.dp else 10.dp
    val count = if (wide) ((room + gap) / (180.dp + gap)).toInt() else 2
    return ReleaseColumns(count, gap, (room - gap * (count - 1)) / count, wide)
}

/** What the grid holds: a release, or the titles of the open one on a whole line. */
internal sealed interface ReleaseCell {
    val key: String

    data class Card(val release: ReleaseRowData) : ReleaseCell {
        override val key get() = "release-${release.key}"
    }

    data class Titles(val release: ReleaseRowData, val rows: List<TrackRow>) : ReleaseCell {
        override val key get() = "titles-${release.key}"
    }
}

/**
 * The open release's titles go under its whole row (the web's `grid-auto-flow:
 * dense`), once they are read: their line arrives at its full height.
 */
internal fun releaseCells(state: ReleasesModel.State, columns: Int): List<ReleaseCell> {
    val cells = state.cards.map<ReleaseRowData, ReleaseCell> { ReleaseCell.Card(it) }.toMutableList()
    val at = state.cards.indexOfFirst { it.key == state.opened }
    val rows = state.titles[state.opened].orEmpty()
    if (at >= 0 && rows.isNotEmpty()) {
        cells.add(minOf((at / columns + 1) * columns, cells.size), ReleaseCell.Titles(state.cards[at], rows))
    }
    return cells
}

@Composable
private fun ReleasesGrid(state: ReleasesModel.State, data: ReleasesData, actions: ReleasesActions) {
    val colors = Sillon.colors
    val motion = Sillon.motion
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns = releaseColumns(maxWidth)
        val cells = remember(state.cards, state.opened, state.titles, columns.count) {
            releaseCells(state, columns.count)
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(columns.count),
            modifier = Modifier.fillMaxSize().testTag(RELEASES_GRID_TAG),
            contentPadding = PaddingValues(
                start = NzSpacing.pageX,
                end = NzSpacing.pageX,
                top = NzSpacing.m,
                bottom = NzSpacing.xxl,
            ),
            horizontalArrangement = Arrangement.spacedBy(columns.gap),
            verticalArrangement = Arrangement.spacedBy(columns.gap),
        ) {
            val line: LazyGridItemSpanScope.() -> GridItemSpan = { GridItemSpan(maxLineSpan) }
            item(key = "title", span = line) { ReleasesTitle() }
            if (state.stale) {
                item(key = "stale", span = line) {
                    Text(DiscoveryCopy.OFFLINE_KEPT, style = Sillon.type.label, color = colors.dim)
                }
            }
            if (data.trackCount > 0u || data.unseen > 0u) {
                item(key = "bar", span = line) { ReleasesBar(data, actions) }
            }
            if (state.shelves.isNotEmpty()) {
                item(key = "shelves", span = line) { ShelfDoors(state.shelves, columns.wide, actions.openShelf) }
            }
            if (cells.isNotEmpty()) {
                item(key = "all-head", span = line) { AllReleasesHead(state.cards.size, data.pendingLabel) }
            }
            nzItems(
                cells,
                key = { it.key },
                span = { cell -> GridItemSpan(if (cell is ReleaseCell.Titles) maxLineSpan else 1) },
            ) { cell ->
                when (cell) {
                    is ReleaseCell.Card -> ReleaseTile(
                        release = cell.release,
                        columns = columns,
                        open = cell.release.key == state.opened,
                        saved = cell.release.key in state.saved,
                        actions = actions,
                        modifier = Modifier.animateItem(
                            fadeInSpec = null,
                            placementSpec = motion.itemSpecs().placement,
                            fadeOutSpec = null,
                        ),
                    )
                    // Fades in where it is opened, never when scrolled back to
                    // (`animateItem`); closed, it leaves in the frame (M7).
                    is ReleaseCell.Titles -> OpenedTitles(
                        cell,
                        actions,
                        Modifier.animateItem(
                            fadeInSpec = if (motion.level == NzMotionLevel.Off) null else motion.fast(),
                            placementSpec = motion.itemSpecs().placement,
                            fadeOutSpec = null,
                        ),
                    )
                }
            }
        }
    }
}

/** « Tout lire · N » and the unseen pill, which wraps under it on a large text. */
@Composable
private fun ReleasesBar(data: ReleasesData, actions: ReleasesActions) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (data.trackCount > 0u) {
            // « Pause · N » while the feed plays (`ReleasesModel.playAll`:
            // `releases`, no id), like `Releases.svelte`.
            NzPlayAllButton(
                context = ListContext(ReleasesModel.CONTEXT_RELEASES, ""),
                onPlay = actions.playAll,
                label = "Tout lire",
                suffix = " · ${data.trackCount}",
            )
        }
        if (data.unseen > 0u) {
            FreshPill(data.freshLabel)
        }
    }
}

/**
 * The feed's four phases, as the [NzSwap] target: loading, the cause, the empty
 * note (a payload with nothing in it) and the shelves.
 */
internal fun releasesPhase(state: ReleasesModel.State): String = when (val screen = state.screen) {
    is ScreenState.Loading -> DISCOVERY_LOADING
    is ScreenState.Failed -> DISCOVERY_FAILED
    is ScreenState.Ready -> if (screen.data.empty) DISCOVERY_EMPTY else DISCOVERY_READY
}

internal const val DISCOVERY_LOADING = "chargement"
internal const val DISCOVERY_FAILED = "echec"
internal const val DISCOVERY_EMPTY = "vide"
internal const val DISCOVERY_READY = "pret"

/** The feed's loading skeleton, for the phase test. */
internal const val DISCOVERY_LOADING_TAG = "nouveautes-chargement"

/** The page's one lazy grid. */
internal const val RELEASES_GRID_TAG = "nouveautes-grille"

/** The open release's titles. */
internal const val RELEASE_TITLES_TAG = "nouveautes-titres"

/** "2 nouvelles sorties" — the page's own pill, not a badge on a sleeve. */
@Composable
private fun FreshPill(label: String) {
    val colors = Sillon.colors
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(NzRadius.chip))
            .background(colors.ac)
            .padding(horizontal = NzSpacing.m, vertical = NzSpacing.xs)
            .semantics { contentDescription = label },
    ) {
        Text(
            label,
            style = Sillon.type.label,
            color = colors.onac,
            maxLines = 2,
        )
    }
}

/** The doors, one under the other on a phone and side by side on a wide page. */
@Composable
private fun ShelfDoors(shelves: List<ReleaseShelfData>, wide: Boolean, onOpen: (String) -> Unit) {
    if (wide) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            shelves.forEach { shelf -> ShelfDoor(shelf, Modifier.weight(1f)) { onOpen(shelf.key) } }
        }
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            shelves.forEach { shelf -> ShelfDoor(shelf) { onOpen(shelf.key) } }
        }
    }
}

/**
 * The door to one half of the feed as a plain list of titles (`ReleaseCard.svelte`):
 * its mosaic, its name, how much it holds. Nothing the cards below already show.
 */
@Composable
private fun ShelfDoor(shelf: ReleaseShelfData, modifier: Modifier = Modifier, onOpen: () -> Unit) {
    val colors = Sillon.colors
    val type = Sillon.type
    NzCard(onClick = onOpen, modifier = modifier.fillMaxWidth()) {
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Mosaic(covers = shelf.mosaic, seed = shelf.key, size = 64.dp, radius = 12.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    shelf.title,
                    style = type.titleSmall.copy(fontSize = 18.sp, fontWeight = FontWeight.W700, letterSpacing = (-0.02).em),
                    modifier = Modifier.semantics { heading() },
                )
                Text(
                    "${discTracks(shelf.trackCount.toInt())} · ${discReleases(shelf.releaseCount.toInt())}",
                    style = type.mono.copy(fontSize = 11.5.sp, lineHeight = 15.sp),
                    color = colors.dim,
                )
            }
            Icon(NzGlyph.ChevronRight, size = 18.dp, tint = colors.dim)
        }
    }
}

/** « Toutes les sorties 120 », and what the server is still reading. */
@Composable
private fun AllReleasesHead(total: Int, pending: String) {
    val type = Sillon.type
    val colors = Sillon.colors
    Column(Modifier.padding(top = NzSpacing.l), verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Text(
                DiscoveryCopy.ALL_RELEASES,
                style = type.title,
                modifier = Modifier.alignByBaseline().semantics { heading() },
            )
            Text("$total", style = type.mono.copy(fontSize = 13.sp), color = colors.dim, modifier = Modifier.alignByBaseline())
        }
        if (pending.isNotEmpty()) Text(pending, style = type.rowSub, color = colors.dim)
    }
}

/**
 * One release (`ReleaseTile.svelte`): its sleeve with the round « Lire », its
 * names, what it is and when it came out, « N titres » and the heart. The card
 * opens the album, a long press is the cards' menu.
 *
 * « Nouveau » is worn by the sleeve: at 360 dp the web's line (« NOUVEAU ALBUM ·
 * 12 NOV. ») has 137 dp for 160, and it is the kind that would be cut.
 */
@Composable
private fun ReleaseTile(
    release: ReleaseRowData,
    columns: ReleaseColumns,
    open: Boolean,
    saved: Boolean,
    actions: ReleasesActions,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    val type = Sillon.type
    val shape = RoundedCornerShape(NzRadius.card)
    val inset = if (columns.wide) 12.dp else 9.dp
    val sleeve = columns.width - inset * 2
    // Its titles are open under the row: the card says which one it is.
    val edge by animateColorAsState(
        if (open) colors.acMark else colors.acMark.copy(alpha = 0f),
        Sillon.motion.tween(NzDur.Instant, NzEase.Standard),
        label = "release-open",
    )
    Column(
        modifier = modifier
            .fillMaxWidth()
            .nzGlass(shape)
            .clip(shape)
            .border(1.dp, edge, shape)
            .combinedClickable(
                role = Role.Button,
                onClickLabel = "Ouvrir l'album",
                onLongClick = { actions.releaseMenu(release) },
                onLongClickLabel = "Actions",
            ) { actions.openRelease(release) }
            .padding(start = inset, top = inset, end = inset, bottom = 2.dp),
    ) {
        Box(Modifier.padding(bottom = 9.dp)) {
            CoverImage(url = release.cover, sizeDp = sleeve, seed = release.key, art = NzArt.Album)
            if (release.new) {
                Text(
                    "Nouveau",
                    style = type.labelSmall,
                    color = colors.onac,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(NzSpacing.s)
                        .clip(RoundedCornerShape(NzRadius.chip))
                        .background(colors.ac)
                        .padding(horizontal = NzSpacing.s, vertical = 2.dp),
                )
            }
            EntityPlayButton(
                kind = "album",
                id = release.key,
                title = release.title,
                modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp),
                sleeve = sleeve,
                onPlay = { actions.play(release) },
            )
        }
        Text(
            release.title,
            style = type.titleSmall.copy(fontSize = 15.sp, lineHeight = 19.5.sp),
            color = colors.tx,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        NzArtistLine(
            line = release.closeTo?.ifEmpty { null }?.let { "${release.artist} · proche de $it" } ?: release.artist,
            people = release.artistId?.let { listOf(MenuPerson(id = it, name = release.artist)) }.orEmpty(),
            style = type.rowSub.copy(lineHeight = 19.sp),
            color = colors.dim,
        )
        // The date is never cut: the kind gives way.
        Row(Modifier.padding(top = 5.dp)) {
            val mono = type.mono.copy(fontSize = 10.5.sp, lineHeight = 14.sp, fontWeight = FontWeight.W500)
            Text(
                release.kindLabel.uppercase(Locale.FRENCH),
                style = mono,
                color = colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (release.dateLabel.isNotEmpty()) {
                Text(" · ${release.dateLabel.uppercase(Locale.FRENCH)}", style = mono, color = colors.dim, maxLines = 1, softWrap = false)
            }
        }
        ReleaseFoot(release, open, saved, actions)
    }
}

/** « N titres » (a word, not a button, when one title or none is read) and the heart. */
@Composable
private fun ReleaseFoot(release: ReleaseRowData, open: Boolean, saved: Boolean, actions: ReleasesActions) {
    val colors = Sillon.colors
    val style = Sillon.type.label.copy(fontSize = 12.5.sp)
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = NzMinTouchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        if (release.trackCount > 1u) {
            val turn by animateFloatAsState(
                if (open) 180f else 0f,
                Sillon.motion.displace(NzDur.Base),
                label = "release-chevron",
            )
            val ink by animateColorAsState(
                if (open) colors.tx else colors.dim,
                Sillon.motion.tween(NzDur.Instant, NzEase.Standard),
                label = "release-titles",
            )
            Row(
                modifier = Modifier
                    .weight(1f, fill = false)
                    .clip(RoundedCornerShape(NzRadius.pill))
                    .clickable(role = Role.Button) { actions.toggle(release.key) }
                    .semantics { stateDescription = if (open) "Déplié" else "Replié" }
                    .heightIn(min = NzMinTouchTarget)
                    .padding(end = NzSpacing.s),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            ) {
                Text(
                    discTracks(release.trackCount.toInt()),
                    style = style,
                    color = ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Icon(NzGlyph.ChevronDown, size = 14.dp, tint = ink, modifier = Modifier.rotate(turn))
            }
        } else {
            val count = maxOf(release.trackCount, release.nbTracks, 1u)
            Text(discTracks(count.toInt()), style = style, color = colors.dim, maxLines = 1, modifier = Modifier.weight(1f, fill = false))
        }
        actions.favorite?.let { favorite ->
            NzIconButton(
                glyph = if (saved) NzGlyph.HeartFilled else NzGlyph.Heart,
                contentDescription = if (saved) "Retirer des favoris" else "Ajouter aux favoris",
                onClick = { favorite(release) },
                size = 17.dp,
                selected = saved,
                tint = if (saved) colors.hrt else colors.dim,
                modifier = Modifier.offset(x = 11.dp),
            )
        }
    }
}

/**
 * The open release's titles, the web's `TrackList`: a tap plays from the title, a
 * long press is its menu, a swipe right queues it, a credited name opens its artist.
 */
@Composable
private fun OpenedTitles(cell: ReleaseCell.Titles, actions: ReleasesActions, modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    val type = Sillon.type
    val shape = RoundedCornerShape(NzRadius.card)
    Column(
        modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.s1)
            .border(1.dp, colors.ln, shape)
            .testTag(RELEASE_TITLES_TAG)
            .padding(vertical = NzSpacing.xs),
    ) {
        cell.rows.forEach { row ->
            SwipeRow(onQueue = { actions.queueNext(row) }) { rowModifier ->
                Row(
                    modifier = rowModifier
                        .heightIn(min = NzMinTouchTarget)
                        .combinedClickable(
                            role = Role.Button,
                            onClick = { actions.playAt(cell.release, row.position.toInt()) },
                            onLongClick = { actions.trackMenu(row) },
                            onLongClickLabel = "Plus d'actions pour ${row.title}",
                        )
                        .padding(horizontal = NzSpacing.m, vertical = NzSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                ) {
                    Text("${row.position + 1u}", style = type.mono, color = colors.dim, modifier = Modifier.width(20.dp))
                    Column(Modifier.weight(1f)) {
                        NzRowTitle(row = row, playing = nzIsPlaying(row.key))
                        NzArtistLine(row = row, style = type.rowSub, color = colors.dim)
                    }
                    Text(nzDuration(row.durationS.toInt()), style = type.mono, color = colors.dim)
                }
            }
        }
    }
}

/**
 * Two sleeves side by side, one in each corner when there are three or four —
 * `ReleaseCard.svelte#rc-mosaic`, grooves alone reading as "no artwork".
 */
@Composable
internal fun Mosaic(
    covers: List<String>,
    seed: String,
    size: androidx.compose.ui.unit.Dp,
    radius: androidx.compose.ui.unit.Dp = 14.dp,
) {
    val shown = covers.take(4).ifEmpty { listOf("") }
    val perRow = if (shown.size == 1) 1 else 2
    val half = (size - 2.dp) / 2
    Column(
        modifier = Modifier.size(size).clip(RoundedCornerShape(radius)).background(Sillon.colors.s2),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        shown.chunked(perRow).forEach { row ->
            if (perRow == 2 && row.size == 1) {
                // `.three .cell:last-child { grid-column: 1 / -1 }`: the third
                // sleeve spans the bottom row, cropped to its band.
                Box(
                    Modifier.size(width = size, height = half).clipToBounds(),
                    contentAlignment = Alignment.Center,
                ) {
                    CoverImage(
                        url = row[0].ifEmpty { null },
                        sizeDp = size,
                        seed = row[0].ifEmpty { seed },
                        art = NzArt.Album,
                        shape = androidx.compose.ui.graphics.RectangleShape,
                        modifier = Modifier.wrapContentHeight(unbounded = true),
                    )
                }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    row.forEach { cover ->
                        CoverImage(
                            url = cover.ifEmpty { null },
                            sizeDp = if (perRow == 1) size else half,
                            seed = cover.ifEmpty { seed },
                            art = NzArt.Album,
                            shape = androidx.compose.ui.graphics.RectangleShape,
                        )
                    }
                }
            }
        }
    }
}

/** The page's own shape while its one request is in flight: the doors, then cards. */
@Composable
private fun SkeletonList(modifier: Modifier) {
    BoxWithConstraints(modifier) {
        val columns = releaseColumns(maxWidth)
        Column(
            modifier = Modifier.padding(NzSpacing.pageX),
            verticalArrangement = Arrangement.spacedBy(columns.gap),
        ) {
            repeat(if (columns.wide) 1 else 2) { SkeletonBlock(Modifier.fillMaxWidth().height(88.dp)) }
            Row(horizontalArrangement = Arrangement.spacedBy(columns.gap)) {
                repeat(columns.count) { SkeletonBlock(Modifier.size(columns.width, columns.width + 104.dp)) }
            }
        }
    }
}

@Composable
private fun SkeletonBlock(modifier: Modifier) {
    Box(modifier.clip(RoundedCornerShape(NzRadius.card)).background(Sillon.colors.s1))
}

/** `Releases.svelte`'s `.headline`: the page's title (`.page-title`, 32 px on a phone). */
@Composable
private fun ReleasesTitle() {
    Text(
        "Nouveautés",
        style = Sillon.type.displaySmall,
        color = Sillon.colors.tx,
        modifier = Modifier.semantics { heading() },
    )
}
