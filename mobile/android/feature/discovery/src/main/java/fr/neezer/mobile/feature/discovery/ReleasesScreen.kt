package fr.neezer.mobile.feature.discovery

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.LocalContentColor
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzCard
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.NzArtistLine
import fr.neezer.mobile.designsystem.NzRowTitle
import fr.neezer.mobile.designsystem.SwipeRow
import fr.neezer.mobile.designsystem.nzCount
import fr.neezer.mobile.designsystem.nzDuration
import fr.neezer.mobile.designsystem.nzIsPlaying
import fr.neezer.mobile.feature.trackactions.EntityPlayButton
import fr.neezer.mobile.feature.trackactions.ListContext
import fr.neezer.mobile.feature.trackactions.NzPlayAllButton
import uniffi.nz_ffi.ReleaseGroupData
import uniffi.nz_ffi.ReleaseRowData
import uniffi.nz_ffi.ReleaseShelfData
import uniffi.nz_ffi.TrackRow

/** What Nouveautés' buttons do (one record, so the screen stays a function). */
data class ReleasesActions(
    val playAll: () -> Unit = {},
    val playGroup: (ReleaseGroupData) -> Unit = {},
    val playGroupAt: (ReleaseGroupData, Int) -> Unit = { _, _ -> },
    val toggleGroup: (String) -> Unit = {},
    /** A release's heart (`Releases.svelte#favoriteGroup`); `null` hides it. */
    val favoriteGroup: ((ReleaseGroupData) -> Unit)? = null,
    val toggleAll: () -> Unit = {},
    val openShelf: (String) -> Unit = {},
    val retry: () -> Unit = {},
    /** An « Autres sorties » card: the album's page (`Card.svelte#open`). */
    val openRelease: (ReleaseRowData) -> Unit = {},
    /** Its long press: the cards' ONE menu (`Card.svelte#menu`). */
    val releaseMenu: (ReleaseRowData) -> Unit = {},
    /**
     * A title's long press — a release's opened list and a shelf card's preview
     * rows (`ReleaseCard.svelte#menu`, `TrackList`): the ONE track menu.
     */
    val trackMenu: (TrackRow) -> Unit = {},
    /** A release's title swiped right: « Lire ensuite » (`TrackRow.svelte`). */
    val queueNext: (TrackRow) -> Unit = {},
)

/**
 * Nouveautés (lot MB14), `routes/Releases.svelte` ported.
 *
 * It draws the feed's own hierarchy the page's way: the lead, the bar ("Tout
 * lire · N" and the unseen pill), then either the two shelf cards or — when no
 * shelf holds a title yet — the per-release list already open, never a
 * collapsed heading over nothing. Every row is keyed, and the long part is a
 * `LazyColumn`: a 120-release feed is windowed, not composed whole.
 */
@Composable
fun ReleasesScreen(
    state: ReleasesModel.State,
    actions: ReleasesActions,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    val type = Sillon.type
    // The app's root provides a BLACK `LocalContentColor` (docs/agents/mobile.md,
    // MB14's note): every Text without an explicit colour would be invisible on
    // Encre. One provider per screen fixes the whole tree.
    CompositionLocalProvider(LocalContentColor provides colors.tx) {
    // The feed's phase replaces in place (M7): skeleton → shelves, failure →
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
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = NzSpacing.pageX,
                    end = NzSpacing.pageX,
                    top = NzSpacing.m,
                    bottom = NzSpacing.xxl,
                ),
                verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
            ) {
                item(key = "title") { ReleasesTitle() }
                if (state.stale) {
                    item(key = "stale") {
                        Text(
                            DiscoveryCopy.OFFLINE_KEPT,
                            style = type.label,
                            color = colors.dim,
                        )
                    }
                }
                item(key = "bar") {
                    // `flex-wrap` in the SPA: at 200 % the pill goes to a line of
                    // its own instead of being clipped (this lot's first capture).
                    androidx.compose.foundation.layout.FlowRow(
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
                items(state.shelves, key = { "shelf-${it.key}" }) { shelf ->
                    ShelfCard(shelf, onOpen = { actions.openShelf(shelf.key) }, onMenu = actions.trackMenu)
                }
                if (data.releaseTotal > 0u) {
                    item(key = "all-head") {
                        AllReleasesHead(
                            total = data.releaseTotal.toInt(),
                            open = state.showAll,
                            onToggle = actions.toggleAll,
                        )
                    }
                }
                if (state.showAll) {
                    if (data.pendingLabel.isNotEmpty()) {
                        item(key = "all-pending") {
                            Text(
                                data.pendingLabel,
                                style = type.bodySmall,
                                color = colors.dim,
                            )
                        }
                    }
                    items(state.groups, key = { "group-${it.release.key}" }) { group ->
                        ReleaseGroupCard(
                            group = group,
                            open = state.opened.contains(group.release.key),
                            rows = state.groupRows[group.release.key].orEmpty(),
                            onToggle = { actions.toggleGroup(group.release.key) },
                            onPlay = { actions.playGroup(group) },
                            saved = group.release.key in state.saved,
                            onFavorite = actions.favoriteGroup?.let { favorite -> { favorite(group) } },
                            onRow = { position -> actions.playGroupAt(group, position) },
                            onRowMenu = actions.trackMenu,
                            onRowQueue = actions.queueNext,
                            onOpen = { actions.openRelease(group.release) },
                            onMenu = { actions.releaseMenu(group.release) },
                        )
                    }
                    if (state.others.isNotEmpty()) {
                        item(key = "others-head") {
                            Text(
                                if (state.groups.isEmpty()) "Sorties" else "Autres sorties",
                                style = type.title,
                                modifier = Modifier.semantics { heading() },
                            )
                        }
                        // `Releases.svelte .grid`: Card tiles, two across a phone.
                        items(state.others.chunked(2), key = { "other-${it.first().key}" }) { pair ->
                            BoxWithConstraints(Modifier.fillMaxWidth()) {
                                val gap = NzSpacing.m
                                val width = (maxWidth - gap) / 2
                                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                                    pair.forEach { release ->
                                        OtherReleaseCard(release, width, actions)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
        }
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

/** One shelf card: a mosaic, its count, six preview rows and "Tout voir". */
@Composable
private fun ShelfCard(shelf: ReleaseShelfData, onOpen: () -> Unit, onMenu: (TrackRow) -> Unit = {}) {
    val colors = Sillon.colors
    val type = Sillon.type
    val count = "${discTracks(shelf.trackCount.toInt())} · ${discReleases(shelf.releaseCount.toInt())}"
    // `ReleaseCard.svelte` under 640 px: a 64 px mosaic beside a 22/700 title,
    // rows of 48 px split by hairlines, and « Tout voir » as a dim cue under a
    // hairline — the card itself is the target, the cue is not a second control.
    NzCard(onClick = onOpen, modifier = Modifier.fillMaxWidth()) {
        Column {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Mosaic(covers = shelf.mosaic, seed = shelf.key, size = 64.dp, radius = 12.dp)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        shelf.title,
                        style = type.title.copy(fontWeight = FontWeight.W700, letterSpacing = (-0.02).em),
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(count, style = type.mono, color = colors.dim)
                }
            }
            Column(Modifier.padding(top = 10.dp)) {
                shelf.preview.forEachIndexed { i, row ->
                    PreviewRow(row, first = i == 0, onOpen = onOpen, onMenu = { onMenu(row) })
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
                    .topHairline(colors.ln)
                    .heightIn(min = 36.dp)
                    .padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Tout voir", style = type.label.copy(fontSize = 12.5.sp), color = colors.dim)
                Icon(NzGlyph.ChevronRight, size = 15.dp, tint = colors.dim)
            }
        }
    }
}

/**
 * One preview row: a 40 px sleeve, the two lines, the duration. Not a tracklist:
 * a tap is the card's (it opens the shelf), a long press the title's menu
 * (`ReleaseCard.svelte`: « the same menu as any other list »).
 */
@Composable
private fun PreviewRow(row: TrackRow, first: Boolean, onOpen: () -> Unit = {}, onMenu: () -> Unit = {}) {
    val colors = Sillon.colors
    val type = Sillon.type
    // `.rc-row`: 48 px, a 40 px sleeve (radius 8), 14/600 over 12.5 dim, a hairline
    // above every row but the first.
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (first) Modifier else Modifier.topHairline(colors.ln))
            .heightIn(min = 48.dp)
            .combinedClickable(
                role = Role.Button,
                onClick = onOpen,
                onLongClick = onMenu,
                onLongClickLabel = "Plus d'actions pour ${row.title}",
            )
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CoverImage(url = row.cover, sizeDp = 40.dp, seed = row.album.ifEmpty { row.key }, shape = RoundedCornerShape(8.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                row.title,
                style = type.rowTitle.copy(fontSize = 14.sp, lineHeight = 18.sp, letterSpacing = (-0.005).em),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                row.artists,
                style = type.rowSub.copy(fontSize = 12.5.sp, lineHeight = 16.sp),
                color = colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(nzDuration(row.durationS.toInt()), style = type.mono.copy(fontSize = 12.sp, lineHeight = 14.sp), color = colors.dim)
    }
}

/** The web's `border-top: 1px solid var(--ln)`. */
private fun Modifier.topHairline(color: androidx.compose.ui.graphics.Color): Modifier =
    drawBehind { drawRect(color, size = androidx.compose.ui.geometry.Size(size.width, 1.dp.toPx())) }

/** "Toutes les sorties 120" and its Afficher / Replier. */
@Composable
private fun AllReleasesHead(total: Int, open: Boolean, onToggle: () -> Unit) {
    val type = Sillon.type
    val colors = Sillon.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Text(
            DiscoveryCopy.ALL_RELEASES,
            style = type.title,
            modifier = Modifier.semantics { heading() },
        )
        Text("$total", style = type.mono, color = colors.dim)
        Spacer(Modifier.weight(1f))
        NzButton(
            text = if (open) "Replier" else "Afficher",
            kind = NzButtonKind.Ghost,
            glyph = if (open) NzGlyph.ChevronUp else NzGlyph.ChevronDown,
            onClick = onToggle,
        )
    }
}

/** One release with its titles: the sleeve, its label, « Lire », the disclosure. */
@Composable
private fun ReleaseGroupCard(
    group: ReleaseGroupData,
    open: Boolean,
    rows: List<TrackRow>,
    onToggle: () -> Unit,
    onPlay: () -> Unit,
    onRow: (Int) -> Unit,
    saved: Boolean = false,
    onFavorite: (() -> Unit)? = null,
    onRowMenu: (TrackRow) -> Unit = {},
    onRowQueue: (TrackRow) -> Unit = {},
    onOpen: () -> Unit = {},
    onMenu: () -> Unit = {},
) {
    val colors = Sillon.colors
    val type = Sillon.type
    NzCard(modifier = Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
        // The sleeve and its words open the album, a long press is its menu: what
        // « Autres sorties » answers just below, and every card of the app.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(NzRadius.field))
                .combinedClickable(
                    role = Role.Button,
                    onClickLabel = "Ouvrir l'album",
                    onLongClick = onMenu,
                    onLongClickLabel = "Actions",
                    onClick = onOpen,
                ),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
        ) {
            CoverImage(url = group.release.cover, sizeDp = 72.dp, seed = group.release.key)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs)) {
                Text(group.label, style = type.labelMono, color = colors.dim, maxLines = 2)
                Text(
                    group.release.title,
                    style = type.title,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.semantics { heading() },
                )
                Text(group.artist, style = type.bodySmall, color = colors.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(
            modifier = Modifier.padding(top = NzSpacing.s),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NzButton(text = "Lire", glyph = NzGlyph.Play, onClick = onPlay)
            // `.fav` on a phone: the heart alone (three labelled pills do not fit
            // one row), its words kept as the accessible name.
            if (onFavorite != null) {
                NzIconButton(
                    glyph = if (saved) NzGlyph.HeartFilled else NzGlyph.Heart,
                    contentDescription = if (saved) "Retirer des favoris" else "Ajouter aux favoris",
                    onClick = onFavorite,
                    selected = saved,
                    tint = if (saved) colors.acText else null,
                )
            }
            NzButton(
                text = if (open) "Masquer" else if (group.trackCount > 1u) "Les ${nzCount(group.trackCount, "titre")}" else "Le titre",
                kind = NzButtonKind.Ghost,
                glyph = if (open) NzGlyph.ChevronUp else NzGlyph.ChevronDown,
                onClick = onToggle,
            )
        }
        if (open) {
            Column(Modifier.padding(top = NzSpacing.s)) {
                rows.forEach { row ->
                    // The web opens a release on its `TrackList`: a tap plays from
                    // the title, a long press is its menu, a swipe right queues it,
                    // and each credited name opens its artist.
                    SwipeRow(onQueue = { onRowQueue(row) }) { rowModifier ->
                        Row(
                            modifier = rowModifier
                                .heightIn(min = NzMinTouchTarget)
                                .combinedClickable(
                                    role = Role.Button,
                                    onClick = { onRow(row.position.toInt()) },
                                    onLongClick = { onRowMenu(row) },
                                    onLongClickLabel = "Plus d'actions pour ${row.title}",
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                        ) {
                            Text(
                                "${row.position + 1u}",
                                style = type.mono,
                                color = colors.dim,
                                modifier = Modifier.width(20.dp),
                            )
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
        }
    }
}

/**
 * "Autres sorties": a release the server has not read yet, as `Card.svelte`
 * draws it — the sleeve with its round « Lire », the title, the subtitle, and
 * « Nouveau » worn by the card (`.cell.new::after`). A tap opens the album, a
 * long press is the cards' menu.
 */
@Composable
private fun OtherReleaseCard(release: ReleaseRowData, width: Dp, actions: ReleasesActions) {
    val colors = Sillon.colors
    val type = Sillon.type
    val image = width - NzSpacing.xs * 2
    Column(
        modifier = Modifier
            .width(width)
            .clip(RoundedCornerShape(NzRadius.card))
            .combinedClickable(
                role = Role.Button,
                onLongClick = { actions.releaseMenu(release) },
                onLongClickLabel = "Actions",
            ) { actions.openRelease(release) }
            .padding(NzSpacing.xs),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        Box {
            CoverImage(url = release.cover, sizeDp = image, seed = release.key)
            if (release.new) {
                Text(
                    "Nouveau",
                    style = type.labelSmall,
                    color = colors.onac,
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(NzSpacing.s)
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.ac)
                        .padding(horizontal = NzSpacing.s, vertical = 2.dp),
                )
            }
            EntityPlayButton(
                kind = "album",
                id = release.key,
                title = release.title,
                modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp),
                sleeve = image,
            )
        }
        Text(release.title, style = type.body, color = colors.tx, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(release.subtitle, style = type.bodySmall, color = colors.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                            shape = androidx.compose.ui.graphics.RectangleShape,
                        )
                    }
                }
            }
        }
    }
}

/** The skeleton the page shows while its one request is in flight. */
@Composable
private fun SkeletonList(modifier: Modifier) {
    Column(
        modifier = modifier.padding(NzSpacing.pageX),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        repeat(3) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(112.dp)
                    .clip(RoundedCornerShape(NzRadius.card))
                    .background(Sillon.colors.s1),
            )
        }
    }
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
