package fr.neezer.mobile.feature.library

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.designsystem.NzBodyFont
import fr.neezer.mobile.designsystem.NzGlassTier
import fr.neezer.mobile.designsystem.nzGlass
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.Avatar
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzChip
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSkeletonKind
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.Skeleton
import fr.neezer.mobile.designsystem.nzPaneEnter
import fr.neezer.mobile.designsystem.rememberPaneEnter
import uniffi.nz_ffi.HistoryEventData
import uniffi.nz_ffi.HistorySummaryData
import uniffi.nz_ffi.TrackRow
import java.time.LocalDate
import java.time.ZoneId

/**
 * The font scale from which a row lays out VERTICALLY instead of squeezing: at
 * 200 % the three summary figures broke their labels mid-word (« écout/es ») and
 * an event's title and time were cut to « Ouv… » / « 21:0… » — measured on this
 * screen's own renders, so the scale is a layout decision, not a smaller box.
 */
private const val LARGE_TEXT_SCALE = 1.3f

/**
 * The history's own scrolling list, for S2's tail assertion: the day headings and
 * the event rows live in ONE `LazyColumn`, and a tag is invisible to TalkBack.
 */
/** `.day h2`: the body face at 13 px, 700, 0.01em — a day is a divider, not a title. */
private val DAY_STYLE = TextStyle(
    fontFamily = NzBodyFont,
    fontWeight = FontWeight.W700,
    fontSize = 13.sp,
    lineHeight = 17.sp,
    letterSpacing = 0.01.em,
)

private const val HISTORY_HEAD_KEY = "history-head"

const val HISTORY_LIST_TAG = "history-list"

/**
 * What the history is drawing: its page arrived, its read failed, it has nothing
 * to show, or nothing yet — the pane's key (D2), computed from the same fields
 * the branches below test.
 */
private enum class HistoryPhase { Loading, Failed, Empty, Content }

private fun historyPhase(state: HistoryModel.State): HistoryPhase = when {
    state.failure != null -> HistoryPhase.Failed
    state.screen is ScreenState.Loading -> HistoryPhase.Loading
    state.events.isEmpty() -> HistoryPhase.Empty
    else -> HistoryPhase.Content
}

/** What the history screen may ask. */
class HistoryActions(
    val setFilter: (HistoryFilter) -> Unit = {},
    val loadMore: () -> Unit = {},
    val retry: () -> Unit = {},
    val play: (HistoryEventData) -> Unit = {},
    val playTrack: (TrackRow) -> Unit = {},
    val more: (TrackRow) -> Unit = {},
    val openArtist: (String) -> Unit = {},
    val openRecap: () -> Unit = {},
    val openSearch: () -> Unit = {},
)

/**
 * Historique — lot MB8, ported from `routes/History.svelte`.
 *
 * - the last 30 days' card first (listens, skips, minutes, the two tops), which
 *   is hidden when there is nothing at all to tell;
 * - the three filters, then the days: each heading is « Aujourd'hui »,
 *   « Hier » or the French date, with the day's own counts, and each event states
 *   its verdict (« Écouté », « Passé », « Partiel ») and how long it played;
 * - « Charger plus » appends the next page (a keyset cursor), « Début de ton
 *   historique » ends it, and a later page's failure says so and offers its own
 *   retry;
 * - everything scrolls in ONE `LazyColumn` (day headings are 44 dp, events 72),
 *   so a year of listening costs only the rows on screen.
 *
 * [today] and [zone] are parameters so a render and a test can pin « Aujourd'hui »
 * instead of reading the clock.
 */
@Composable
fun HistoryScreen(
    state: HistoryModel.State,
    actions: HistoryActions,
    modifier: Modifier = Modifier,
    today: LocalDate = LocalDate.now(),
    zone: ZoneId = ZoneId.systemDefault(),
) {
    val colors = Sillon.colors
    val listState = rememberLazyListState()
    val content = rememberHistoryItems(state, actions, showHead = true, today = today, zone = zone)

    Box(
        modifier
            .fillMaxSize()
            .background(fr.neezer.mobile.designsystem.nzPageGround())
            .semantics { contentDescription = HISTORY_MARKER },
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().testTag(HISTORY_LIST_TAG),
            contentPadding = PaddingValues(bottom = NzSpacing.pageBottom),
        ) {
            content()
        }
    }
}

/**
 * The history's rows as `LazyColumn` items, to be spliced into a list that exists
 * already.
 *
 * `HistoryScreen` is a `LazyColumn` of its own; drawn as an `item` of the
 * library's `LazyColumn` it is measured with an unbounded height and Compose
 * throws « Vertically scrollable component was measured with an infinity maximum
 * height constraints » — the app died the moment the « Historique » leaf opened.
 * The leaf therefore adds THESE items to the library's own list (one scroll, still
 * windowed), without the page title the library's head already carries
 * ([showHead] `false`). Every key is prefixed `history-`: the library's list has
 * its own « head » and a repeated key crashes a `LazyColumn` too.
 *
 * Composition-scoped reads (the pane, the day grouping) happen HERE, in the
 * composition; the returned block only declares items.
 */
@Composable
fun rememberHistoryItems(
    state: HistoryModel.State,
    actions: HistoryActions,
    showHead: Boolean,
    today: LocalDate = LocalDate.now(),
    zone: ZoneId = ZoneId.systemDefault(),
): LazyListScope.() -> Unit {
    val colors = Sillon.colors
    val days = remember(state.events, today, zone) { groupByDay(state.events, zone, today) }
    val rows = remember(days) { flattenDays(days) }
    val failure = state.failure
    // The history's body is one pane (D2): its key is the phase, so a skeleton →
    // list and a failure → list fade the CONTENT in while the head and the filter
    // chips stay put.
    val pane = rememberPaneEnter(historyPhase(state))

    return {
        if (showHead) item(key = HISTORY_HEAD_KEY) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = NzSpacing.pageX, end = NzSpacing.pageX, top = NzSpacing.pageY, bottom = NzSpacing.m),
                verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            ) {
                Text(
                    text = "Historique",
                    style = Sillon.type.displaySmall,
                    color = colors.tx,
                )
                if (state.stale) LibraryStaleNote()
            }
        }
        item(key = "history-summary") {
            val summary = state.summary
            when {
                summary != null && !state.emptyHistory ->
                    SummaryCard(summary, actions, modifier = Modifier.nzPaneEnter(pane))
                failure == null && !state.emptyHistory && state.screen is ScreenState.Loading ->
                    Skeleton(
                        kind = NzSkeletonKind.Header,
                        modifier = Modifier.padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.s),
                    )
                else -> Unit
            }
        }
        item(key = "history-filters") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.s),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HistoryFilter.entries.forEach { filter ->
                    NzChip(
                        text = filter.label,
                        selected = state.filter == filter,
                        onClick = { actions.setFilter(filter) },
                    )
                }
            }
        }
        if (failure != null) {
            item(key = "history-fail") {
                LoadFailed(
                    cause = failure.cause,
                    onRetry = actions.retry,
                    title = "Historique indisponible",
                    modifier = Modifier.nzPaneEnter(pane).padding(horizontal = NzSpacing.pageX),
                )
            }
        } else if (state.screen is ScreenState.Loading) {
            item(key = "history-skeleton") {
                Skeleton(
                    kind = NzSkeletonKind.List,
                    count = 8,
                    modifier = Modifier.nzPaneEnter(pane).padding(horizontal = NzSpacing.pageX),
                )
            }
        } else if (rows.isEmpty()) {
            item(key = "history-empty") {
                EmptyState(
                    title = when (state.filter) {
                        HistoryFilter.Listen -> "Aucune écoute dans l'historique"
                        HistoryFilter.Skip -> "Aucun saut dans l'historique"
                        HistoryFilter.All -> "Aucune écoute pour l'instant"
                    },
                    glyph = NzGlyph.Timer,
                    actionLabel = if (state.filter == HistoryFilter.All) "Explorer" else "Voir tout l'historique",
                    onAction = if (state.filter == HistoryFilter.All) {
                        actions.openSearch
                    } else {
                        { actions.setFilter(HistoryFilter.All) }
                    },
                    modifier = Modifier.nzPaneEnter(pane),
                )
            }
        } else {
            items(rows.size, key = { index -> rows[index].key }) { index ->
                val enter = Modifier.nzPaneEnter(pane)
                when (val row = rows[index]) {
                    is HistoryRowView.Day -> DayHeading(row.day, modifier = enter)
                    is HistoryRowView.Event -> EventRow(
                        event = row.event,
                        today = today,
                        zone = zone,
                        onPlay = { actions.play(row.event) },
                        onMore = { actions.more(row.event.track) },
                        modifier = enter,
                    )
                }
            }
            item(key = "history-more") {
                MoreBlock(state, actions, modifier = Modifier.nzPaneEnter(pane))
            }
        }
    }
}

/** The 30-day card: three figures, two tops, and the door to the recap. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun SummaryCard(
    summary: HistorySummaryData,
    actions: HistoryActions,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = NzSpacing.pageX)
            // `.summary.card`: the glass card, 16 px inside on a phone.
            .nzGlass(RoundedCornerShape(NzRadius.card), NzGlassTier.Card)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // `.sum-head`: flex, wrap, space-between — on a phone the note and the
        // button go UNDER the title rather than squeezing it onto three lines.
        androidx.compose.foundation.layout.FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${summary.days} derniers jours",
                style = Sillon.type.title,
                color = colors.tx,
                modifier = Modifier.semantics { heading() },
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(text = "TON ÉCOUTE", style = Sillon.type.labelMono, color = colors.dim)
                NzButton(
                    text = "Mon récap",
                    onClick = actions.openRecap,
                    kind = NzButtonKind.Secondary,
                )
            }
        }
        val largeText = LocalDensity.current.fontScale >= LARGE_TEXT_SCALE
        if (largeText) {
            Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
                Stat("${summary.listens}", if (summary.listens > 1u) "écoutes" else "écoute", Modifier.fillMaxWidth())
                Stat("${summary.skips}", if (summary.skips > 1u) "sauts" else "saut", Modifier.fillMaxWidth())
                Stat("${summary.minutes}", if (summary.minutes > 1u) "minutes" else "minute", Modifier.fillMaxWidth())
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Stat("${summary.listens}", if (summary.listens > 1u) "écoutes" else "écoute", Modifier.weight(1f))
                Stat("${summary.skips}", if (summary.skips > 1u) "sauts" else "saut", Modifier.weight(1f))
                Stat("${summary.minutes}", if (summary.minutes > 1u) "minutes" else "minute", Modifier.weight(1f))
            }
        }
        if (summary.topArtists.isNotEmpty()) {
            TopHeading("Artistes les plus écoutés")
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val artistMenu = fr.neezer.mobile.designsystem.LocalNzTrackDoors.current?.artistMenu
                summary.topArtists.forEach { artist ->
                    // `.artist`: a 92 px cell, the whole cell opens the artist; a
                    // long press is the artist's menu (`History.svelte#artistMenu`).
                    Column(
                        modifier = Modifier
                            .width(92.dp)
                            .clip(RoundedCornerShape(NzRadius.card))
                            .combinedClickable(
                                role = Role.Button,
                                onClick = { actions.openArtist(artist.id) },
                                onLongClick = artistMenu?.let { menu ->
                                    { menu(uniffi.nz_ffi.MenuPerson(id = artist.id, name = artist.name)) }
                                },
                                onLongClickLabel = "Plus d'actions pour ${artist.name}",
                            )
                            .semantics(mergeDescendants = true) {
                                contentDescription =
                                    "Ouvrir ${artist.name}, ${plural(artist.count.toInt(), "écoute", "écoutes")}"
                            }
                            .padding(horizontal = 6.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Avatar(name = artist.name, sizeDp = 44.dp, url = artist.cover)
                        Text(
                            text = artist.name,
                            style = Sillon.type.rowTitle.copy(fontSize = 12.5.sp, lineHeight = 16.sp),
                            color = colors.tx,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = plural(artist.count.toInt(), "écoute", "écoutes"),
                            style = Sillon.type.mono.copy(fontSize = 10.5.sp, lineHeight = 12.sp),
                            color = colors.dim,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
        if (summary.topTracks.isNotEmpty()) {
            TopHeading("Titres les plus écoutés")
            summary.topTracks.forEach { item ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .combinedClickable(
                            role = Role.Button,
                            onClick = { actions.playTrack(item.track) },
                            onLongClick = { actions.more(item.track) },
                            onLongClickLabel = "Plus d'actions pour ${item.track.title}",
                        )
                        .padding(horizontal = 6.dp, vertical = 5.dp)
                        .semantics {
                            contentDescription = "Lire ${item.track.title}"
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                ) {
                    CoverImage(url = item.track.cover, sizeDp = 36.dp, seed = item.track.id)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            text = item.track.title,
                            style = Sillon.type.rowTitle.copy(fontSize = 13.5.sp, lineHeight = 18.sp),
                            color = colors.tx,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        fr.neezer.mobile.designsystem.NzArtistLine(
                            row = item.track,
                            style = Sillon.type.rowSub.copy(fontSize = 12.sp, lineHeight = 16.sp),
                            color = colors.dim,
                        )
                    }
                    // A phone hides the count and keeps the play disc (`.top-track-play`).
                    Box(
                        modifier = Modifier.size(28.dp).clip(CircleShape).background(colors.s2),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(glyph = NzGlyph.Play, size = 14.dp, tint = colors.tx)
                    }
                }
            }
        }
    }
}

/** One figure of the summary card. */
@Composable
private fun Stat(value: String, label: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(NzRadius.card))
            .background(Sillon.colors.s2)
            .padding(horizontal = 11.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        // `.stat strong` on a phone: display 25/700, -0.03em, line-height 1.
        Text(
            text = value,
            style = Sillon.type.displaySmall.copy(fontSize = 25.sp, lineHeight = 25.sp),
            color = Sillon.colors.tx,
            maxLines = 1,
        )
        Text(
            text = label,
            style = Sillon.type.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.W600),
            color = Sillon.colors.dim,
        )
    }
}

/** `.tops h3`: the small mono capitals over each top. */
@Composable
private fun TopHeading(text: String) {
    Text(
        text = text.uppercase(java.util.Locale.FRENCH),
        style = Sillon.type.labelMono,
        color = Sillon.colors.dim,
        modifier = Modifier.semantics { heading() },
    )
}

/** The web's 1 px hairline under a day heading and under each event. */
private fun Modifier.hairline(color: androidx.compose.ui.graphics.Color): Modifier = drawBehind {
    val w = 1.dp.toPx()
    drawRect(color, topLeft = Offset(0f, size.height - w), size = Size(size.width, w))
}

/** A day's heading: its name and its own counts. */
@Composable
private fun DayHeading(day: HistoryDay, modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    val largeText = LocalDensity.current.fontScale >= LARGE_TEXT_SCALE
    // `.day`: 44 px, the words on its floor (6 px), a hairline under it.
    val heading = modifier
        .fillMaxWidth()
        .padding(horizontal = NzSpacing.pageX)
        .heightIn(min = 44.dp)
        .hairline(colors.ln)
        .padding(start = 2.dp, end = 2.dp, top = NzSpacing.xxs, bottom = 6.dp)
    if (largeText) {
        Column(heading, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = day.label,
                style = DAY_STYLE,
                color = colors.tx,
            )
            if (day.meta.isNotEmpty()) {
                Text(text = day.meta, style = Sillon.type.mono, color = colors.dim)
            }
        }
        return
    }
    Row(
        modifier = heading,
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = day.label,
            style = DAY_STYLE,
            color = colors.tx,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        if (day.meta.isNotEmpty()) {
            Text(text = day.meta, style = Sillon.type.mono.copy(fontSize = 10.sp, lineHeight = 13.sp), color = colors.dim, maxLines = 1)
        }
    }
}

/** One event: its sleeve, when it played, the title and its verdict. */
@Composable
private fun EventRow(
    event: HistoryEventData,
    today: LocalDate,
    zone: ZoneId,
    onPlay: () -> Unit,
    onMore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    // `.ev` on a phone: 72 px, a 44 px sleeve, a hairline under it; the menu is
    // the long-press (the web's context menu), not a ⋯ on every row.
    Row(
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(
                role = Role.Button,
                onClick = onPlay,
                onLongClick = onMore,
                onLongClickLabel = "Plus d'actions pour ${event.track.title}",
            )
            .padding(horizontal = NzSpacing.pageX)
            .heightIn(min = 72.dp)
            .hairline(colors.ln)
            .padding(horizontal = 2.dp, vertical = NzSpacing.xxs)
            .semantics { contentDescription = "Lire ${event.track.title}" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        CoverImage(url = event.track.cover, sizeDp = 44.dp, seed = event.track.id)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = event.track.title,
                style = Sillon.type.rowTitle.copy(fontSize = 13.5.sp, lineHeight = 18.sp),
                color = colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            fr.neezer.mobile.designsystem.NzArtistLine(
                row = event.track,
                style = Sillon.type.rowSub.copy(fontSize = 12.5.sp, lineHeight = 16.sp),
                color = colors.dim,
            )
            Text(
                text = "${whenOf(event, zone)} · ${listenedLine(event)}",
                style = Sillon.type.mono.copy(fontSize = 10.5.sp, lineHeight = 14.sp),
                color = colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (LocalDensity.current.fontScale >= LARGE_TEXT_SCALE) {
                // At 200 % a pill on the right leaves the title « Ouv… »: the
                // verdict sits under the time, and the words stay whole.
                Verdict(verdictOf(event))
            }
        }
        if (LocalDensity.current.fontScale < LARGE_TEXT_SCALE) {
            Verdict(verdictOf(event))
        }
    }
}

/** The verdict pill: a glyph AND its word, never colour alone. */
@Composable
private fun Verdict(verdict: HistoryVerdict) {
    val colors = Sillon.colors
    val glyph = when (verdict) {
        HistoryVerdict.Listen -> NzGlyph.Check
        HistoryVerdict.Skip -> NzGlyph.Next
        HistoryVerdict.Partial -> NzGlyph.Minus
    }
    // `.verdict`: a 24 px pill, 11/700; « Écouté » and « Passé » in ink, « Partiel » dim.
    val ink = if (verdict == HistoryVerdict.Partial) colors.dim else colors.tx
    Row(
        modifier = Modifier
            .heightIn(min = 24.dp)
            .clip(RoundedCornerShape(NzRadius.pill))
            .background(colors.s2)
            .padding(horizontal = 9.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(glyph = glyph, size = 14.dp, tint = ink)
        Text(
            text = verdict.label,
            style = Sillon.type.labelSmall.copy(fontSize = 11.sp, lineHeight = 13.sp, fontWeight = FontWeight.W700),
            color = ink,
        )
    }
}

/** « Charger plus », the end of the log, and a later page's own failure. */
@Composable
private fun MoreBlock(
    state: HistoryModel.State,
    actions: HistoryActions,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.l),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (state.next != null) {
            NzButton(
                text = if (state.loading) "Chargement…" else "Charger plus",
                onClick = actions.loadMore,
                glyph = if (state.loading) NzGlyph.Refresh else NzGlyph.Plus,
                kind = NzButtonKind.Ghost,
                enabled = !state.loading,
            )
        } else {
            Text(
                text = "Début de ton historique.",
                style = Sillon.type.bodySmall,
                color = colors.dim,
            )
        }
        state.moreError?.let { cause ->
            Text(
                text = "Impossible de charger la suite : $cause.",
                style = Sillon.type.bodySmall,
                color = colors.acText,
            )
            NzButton(
                text = "Réessayer",
                onClick = actions.retry,
                glyph = NzGlyph.Refresh,
                kind = NzButtonKind.Ghost,
            )
        }
    }
}
