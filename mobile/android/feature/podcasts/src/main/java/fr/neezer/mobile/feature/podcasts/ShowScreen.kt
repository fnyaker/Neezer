package fr.neezer.mobile.feature.podcasts

import fr.neezer.mobile.designsystem.NzArt
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.bridge.NzLoan
import fr.neezer.mobile.bridge.EpisodePanelRequests
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.bridge.pollBeat
import fr.neezer.mobile.designsystem.NzFacts
import fr.neezer.mobile.designsystem.nzHold
import fr.neezer.mobile.feature.playlist.ExportTarget
import fr.neezer.mobile.feature.playlist.rememberStandaloneExport
import fr.neezer.mobile.feature.trackactions.TrackActions
import fr.neezer.mobile.feature.trackactions.TrackActionsContext
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzActionLine
import fr.neezer.mobile.designsystem.NzAppear
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzCard
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.NzSheetActions
import fr.neezer.mobile.designsystem.NzSheetWindow
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzMoreRow
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSearchField
import fr.neezer.mobile.designsystem.NzSkeletonKind
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.Skeleton
import fr.neezer.mobile.designsystem.nzPaneEnter
import fr.neezer.mobile.designsystem.rememberListWindow
import fr.neezer.mobile.designsystem.rememberPaneEnter
import fr.neezer.mobile.feature.offline.DownloadButton
import uniffi.nz_ffi.AppLink
import uniffi.nz_ffi.EpisodeData
import uniffi.nz_ffi.PlayerSnapshot
import uniffi.nz_ffi.TranscriptHitData

/**
 * Podcast — lot MB13 (docs/agents/mobile.md, feature inventory).
 *
 * `routes/Show.svelte` ported: the header, « Lire », « Tout télécharger »
 * (MB15's `DownloadButton`, never a hand-made one), the archive switch, the
 * transcription card, the search inside the transcripts, and the episode list —
 * windowed over a `ListHandle` and paged by cursor, so a show of 2 000 episodes
 * scrolls and never loads whole.
 *
 * The sheet it hosts is [EpisodePanelSheet]: the SPA's *À propos* panel for a
 * podcast (Chapitres · Transcription, then Description and Informations).
 */
@Composable
fun ShowEntry(
    id: String,
    nav: NzNavigator,
    modifier: Modifier = Modifier,
    service: PodcastService? = androidx.compose.runtime.remember { AppPodcasts.service() },
    player: PodcastsPlayer = androidx.compose.runtime.remember { AppPodcasts.player() },
    isAdmin: Boolean = androidx.compose.runtime.remember { AppPodcasts.isAdmin() },
) {
    val scope = rememberCoroutineScope()
    val model = remember(service, player, scope, isAdmin) {
        service?.let { ShowModel(it, player, scope, admin = isAdmin) }
    }
    LaunchedEffect(model, id) { model?.load(id) }
    if (model == null) {
        CoreUnavailable(modifier = modifier)
        return
    }
    val state by model.state.collectAsState()
    // A passage tapped in Rechercher: once the show's episodes are on screen, its
    // panel opens on « Transcription » (`takePanelRequest`).
    val ready = state.loaded > 0
    LaunchedEffect(model, id, ready) {
        if (ready) EpisodePanelRequests.take(id)?.let { model.openRequested(it.episodeId) }
    }
    // Live for the whole page, not only while a sheet is open: every row's Play/Pause
    // glyph and highlight come from it (audit MOBILEKT07-07). Read when the player says
    // something, never on a clock.
    val snapshot by rememberPlayerState(player, active = true)
    // While another device is driven, the rows are ITS: a tap commands it, and
    // this phone's playhead is nobody's place.
    val feed by fr.neezer.mobile.feature.trackactions.PlayingList.now.collectAsState()
    val driven = feed?.takeIf { NzLoan.driven != null }
    val here = snapshot?.takeIf { driven == null }
    LaunchedEffect(model, snapshot?.current?.key) { model.refreshStart() }
    val export = rememberStandaloneExport()
    val transcripts = rememberTranscriptExport()
    // The playhead moves only what shows it: this show's playing episode, with its
    // panel or its chapters open.
    val heard = here?.current?.key
    val position = rememberPosition(
        player = player,
        active = heard != null && (heard == state.sheet || state.chapters.containsKey(heard)),
    )

    // The panel's own poll (`TranscriptModel.watch`, `TranscriptPanel#poll`,
    // 10 s) follows an open episode, and the page's 15 s re-read
    // (`watchShowTranscripts`) its rows' chips: a second `limit=1` loop here
    // doubled the panel's requests (docs/parity/05-podcasts.md row 33).

    ShowScreen(
        state = state,
        actions = ShowActions(
            retry = model::retry,
            onVisible = model::onVisible,
            loadMore = model::loadMore,
            play = model::play,
            playAll = model::playAll,
            playAt = model::playAt,
            toggleAuto = model::toggleAuto,
            retryTranscribe = { model.loadTranscribeSettings(force = true) },
            toggleTranscribe = model::toggleShowTranscribe,
            setLanguage = model::setLanguage,
            setBacklog = model::setBacklog,
            setBatchCount = model::setBatchCount,
            startBatch = model::startBatch,
            startOne = model::startOne,
            stopOne = model::stopTranscript,
            setSearchQuery = model::setSearchQuery,
            retrySearch = model::retrySearch,
            clearSearch = model::clearSearch,
            toggleChapters = { episode -> model.loadChapters(episode) },
            openSheet = model::openSheet,
            addMarker = { episode, seconds -> model.addMarker(episode, seconds) },
            removeMarker = model::removeMarker,
            openEpisode = { episodeId -> model.openSheet(episodeId) },
            consumeMessage = model::consumeMessage,
            askUnsubscribe = if (isAdmin) model::askUnsubscribe else null,
            openMenu = { card -> openEpisodeMenu(card, nav, player, model) },
            export = export?.let { host ->
                { state.show?.let { show -> host.open(ExportTarget.podcast(show.id, show.title)) } }
            },
            exportTranscripts = transcripts?.let { host ->
                { state.show?.let { show -> host.open(show.id, show.title) } }
            },
        ),
        isAdmin = isAdmin,
        currentKey = if (driven != null) driven.currentKey else snapshot?.current?.key,
        playing = driven?.playing ?: (
            snapshot?.state == uniffi.nz_ffi.PlayState.PLAYING ||
                snapshot?.state == uniffi.nz_ffi.PlayState.BUFFERING
            ),
        position = { position.value },
        modifier = modifier,
    )

    // The sheet: the episode the person opened, its chapters and its transcript.
    val sheet = state.sheet
    if (sheet != null) {
        val card = state.cards.values.firstOrNull { it.id == sheet } ?: state.sheetCard
        AtPosition(position) { at ->
            EpisodePanelSheet(
                episode = card,
                transcriptFirst = state.sheetTranscript,
                service = service,
                chapters = state.chapters[sheet],
                chaptersBusy = state.chapterBusy.contains(sheet),
                chaptersFailure = state.chapterFailure[sheet],
                markers = state.markers[sheet] ?: card?.markers.orEmpty(),
                isCurrent = currentKeyIs(here, sheet),
                positionS = at,
                admin = isAdmin,
                onLoadChapters = { model.loadChapters(sheet) },
                onRetryChapters = { model.loadChapters(sheet, force = true) },
                onSeek = { seconds -> model.playAt(sheet, seconds) },
                onResume = { model.playAt(sheet, 0.0) },
                onAddMarker = { seconds -> model.addMarker(sheet, seconds) },
                onRemoveMarker = model::removeMarker,
                onStartTranscript = { model.startOne(sheet) },
                onStopTranscript = { model.stopTranscript(sheet) },
                onRestartTranscript = { language -> model.restartTranscript(sheet, language) },
                onDeleteTranscript = { model.deleteTranscript(sheet) },
                onOpenShow = { showId -> nav.go(AppLink.Podcast(showId)) },
                onDismiss = model::closeSheet,
                startRetryLeft = state.startRetryLeft,
            )
        }
    }
    export?.Sheet()
    transcripts?.Sheet()
    UnsubscribeSheet(
        visible = state.confirmUnsubscribe,
        busy = state.unsubscribing,
        onConfirm = {
            model.unsubscribe {
                NzToasts.show("Désabonné")
                nav.back()
            }
        },
        onDismiss = model::cancelUnsubscribe,
    )
}

/**
 * `episodeMenu` (`trackmenu.js#episodeMenu`): the app's one title menu with the
 * episode's facts. « Marquer cette position » is offered only while THIS episode
 * plays, and marks where the playhead is at the tap, not where it was drawn.
 */
internal fun openEpisodeMenu(card: uniffi.nz_ffi.EpisodeData, nav: NzNavigator, player: PodcastsPlayer, model: ShowModel) {
    val playingThis = NzLoan.driven == null && player.snapshot()?.current?.key == card.id
    TrackActions.open(
        card.row,
        nav,
        TrackActionsContext(
            episode = true,
            episodePlaying = playingThis,
            channelId = card.channelId.ifBlank { null },
            // The row shows « Terminé » or its resume bar, so the verb that
            // changes it is offered (`buildEpisodeMenu`).
            episodeHeard = card.position?.finished == true,
            markHeard = { heard -> model.markHeard(card.id, heard) },
            markPosition = if (playingThis) {
                { model.addMarker(card.id, player.position()?.positionS ?: 0.0) }
            } else {
                null
            },
        ),
    )
}

private fun currentKeyIs(snapshot: PlayerSnapshot?, episodeId: String): Boolean =
    snapshot?.current?.key == episodeId

/** What the screen may ask of its model — one function per gesture. */
data class ShowActions(
    val retry: () -> Unit,
    val onVisible: (Int, Int, Boolean) -> Unit,
    val loadMore: () -> Unit,
    val play: (Int) -> Unit,
    val playAll: () -> Unit,
    val playAt: (String, Double) -> Unit,
    val toggleAuto: () -> Unit,
    val retryTranscribe: () -> Unit,
    val toggleTranscribe: () -> Unit,
    val setLanguage: (String) -> Unit,
    val setBacklog: (String) -> Unit,
    val setBatchCount: (Int) -> Unit,
    val startBatch: () -> Unit,
    val startOne: (String) -> Unit,
    val stopOne: (String) -> Unit,
    val setSearchQuery: (String) -> Unit,
    val retrySearch: () -> Unit,
    val clearSearch: () -> Unit,
    val toggleChapters: (String) -> Unit,
    val openSheet: (String) -> Unit,
    val addMarker: (String, Double) -> Unit,
    val removeMarker: (uniffi.nz_ffi.EpisodeMarkerData) -> Unit,
    val openEpisode: (String) -> Unit,
    val consumeMessage: () -> Unit,
    /** « Se désabonner » (`Show.svelte:729`), the admin's: opens the confirmation. */
    val askUnsubscribe: (() -> Unit)? = null,
    /** `episodeMenu`: the row's « ⋯ » (`Show.svelte:570`). */
    val openMenu: (uniffi.nz_ffi.EpisodeData) -> Unit = {},
    /** « Exporter »: the show's episodes in one ZIP (`Show.svelte`'s `openExport("podcast")`). */
    val export: (() -> Unit)? = null,
    /** « Exporter les transcriptions » (`openTranscriptExport`), at the foot of the card. */
    val exportTranscripts: (() -> Unit)? = null,
)

/** The show page itself: a pure function of the model's state. */
@Composable
fun ShowScreen(
    state: ShowModel.State,
    actions: ShowActions,
    isAdmin: Boolean,
    currentKey: String?,
    playing: Boolean,
    /** The playhead, read where it is drawn: a tick recomposes no page. */
    position: () -> Double = { 0.0 },
    modifier: Modifier = Modifier,
    toast: @Composable (String) -> Unit = { message -> ModelMessageToast(message) },
) {
    val colors = Sillon.colors
    // The page's phases are one pane (X4's decision note, D2): the body is a
    // `LazyColumn`, so an `AnimatedContent` around it would carry the show's
    // header with it. The header's item stays out and every item of the panel
    // carries `Modifier.nzPaneEnter(pane)`; a re-emit of the same phase plays
    // nothing, and a page of the window landing does not change the phase.
    var more by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    val pane = rememberPaneEnter(showPhase(state))
    val enter = Modifier.nzPaneEnter(pane)
    Box(
        modifier
            .fillMaxSize()
            .semantics { contentDescription = SHOW_MARKER }
            .background(fr.neezer.mobile.designsystem.nzPageGround()),
    ) {
        when {
            state.loading && state.show == null -> {
                Column(enter.padding(NzSpacing.pageX)) {
                    Skeleton(kind = NzSkeletonKind.Header, count = 1)
                    Skeleton(kind = NzSkeletonKind.List, count = 6)
                }
            }
            state.show == null && state.missing ->
                EmptyState(title = "Podcast introuvable", modifier = enter.padding(NzSpacing.pageX), glyph = NzGlyph.Search)
            state.show == null -> {
                LoadFailed(
                    cause = state.failure ?: "cause inconnue",
                    onRetry = actions.retry,
                    modifier = enter.padding(NzSpacing.pageX),
                )
            }
            else -> ShowBody(
                state = state,
                actions = actions,
                isAdmin = isAdmin,
                currentKey = currentKey,
                playing = playing,
                position = position,
                enter = enter,
                onMore = { more = true },
                onSettings = { settings = true },
            )
        }
        if (state.show != null) {
            ShowMoreSheet(more, actions, isAdmin, state.loaded > 0, onSettings = { settings = true }) { more = false }
            ShowSettingsSheet(settings, state, actions) { settings = false }
        }
        state.message?.let { message ->
            toast(message)
            LaunchedEffect(message) { actions.consumeMessage() }
        }
    }
}

/**
 * What the page is drawing: the show arrived and holds episodes, the show
 * arrived and holds none, the read failed, or nothing yet — the pane's key (D2),
 * from the same fields the branches above test.
 */
private enum class Phase { Loading, Failed, Empty, Content }

private fun showPhase(state: ShowModel.State): Phase = when {
    state.show == null && state.loading -> Phase.Loading
    state.show == null -> Phase.Failed
    state.loaded == 0 -> Phase.Empty
    else -> Phase.Content
}

/** The `LazyColumn` items above episode 0. */
internal fun showHeadItems(search: Boolean): Int = if (search) 2 else 1

/** The EPISODE range the model is told about: lazy indices minus the header items. */
internal fun visibleEpisodes(firstLazy: Int, shownItems: Int, headItems: Int, len: Int, minRows: Int): Pair<Int, Int> {
    val from = (firstLazy - headItems).coerceAtLeast(0)
    // Inclusive end: `max(shown, minRows)` rows starting at `from`.
    return from to minOf(len - 1, from + maxOf(shownItems, minRows, 1) - 1)
}

/** « … »: what is not for every visit. */
@Composable
private fun ShowMoreSheet(
    visible: Boolean,
    actions: ShowActions,
    isAdmin: Boolean,
    loaded: Boolean,
    onSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    NzSheetWindow(visible = visible, onDismiss = onDismiss, scrolls = true) {
        Text("Émission", style = Sillon.type.titleSmall, color = Sillon.colors.tx)
        actions.export?.let { open ->
            NzMoreRow("Exporter", NzGlyph.Archive, enabled = loaded) {
                onDismiss()
                open()
            }
        }
        if (isAdmin) {
            NzMoreRow("Réglages de l'émission", NzGlyph.Settings) {
                onDismiss()
                onSettings()
            }
        }
        actions.askUnsubscribe?.let { ask ->
            NzMoreRow("Se désabonner", NzGlyph.Trash, danger = true) {
                onDismiss()
                ask()
            }
        }
    }
}

@Composable
private fun ShowBody(
    state: ShowModel.State,
    actions: ShowActions,
    isAdmin: Boolean,
    currentKey: String?,
    playing: Boolean,
    position: () -> Double,
    enter: Modifier,
    onMore: () -> Unit,
    onSettings: () -> Unit,
) {
    val colors = Sillon.colors
    val show = state.show ?: return
    val listState = rememberLazyListState()
    val handle = state.handle
    val window = handle?.let { rememberListWindow(it) }
    val rowsOnScreen = 12
    // An episode inserted or removed moves the rows below it over 200 ms, and a
    // MARK added inside a row moves them the same way once that row grows (M6:
    // no mount fade, M4; a 140 ms fade on the row that leaves). Measured: X5's
    // `ShowScreenMotionTest`.
    val specs = Sillon.motion.itemSpecs()

    // The lazy index of episode 0: the header, then the search field when drawn
    // (audit MOBILEKT07-11).
    val headItems = showHeadItems(search = state.showSearch)
    LaunchedEffect(listState, window, headItems) {
        if (window == null) return@LaunchedEffect
        snapshotFlow {
            listOf(
                listState.firstVisibleItemIndex,
                listState.layoutInfo.visibleItemsInfo.size,
                if (listState.isScrollInProgress) 1 else 0,
                window.len,
            )
        }.collect { (first, shown, scrolling, len) ->
            val (from, to) = visibleEpisodes(first, shown, headItems, len, rowsOnScreen)
            actions.onVisible(from, to, scrolling == 1)
        }
    }

    LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
        // The header is NOT part of the panel: a phase change leaves it where it
        // is (D2, measured ± 0 dp in the change's first frame).
        item(key = "header") {
            Column(
                modifier = Modifier.padding(
                    start = NzSpacing.pageX,
                    end = NzSpacing.pageX,
                    top = NzSpacing.s,
                    bottom = NzSpacing.m,
                ),
                verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
            ) {
                val more = actions.export != null || actions.askUnsubscribe != null || isAdmin
                val held = nzHold(onMore.takeIf { more })
                // `GradientHeader` on a phone: the sleeve beside the words, as the
                // album's and the playlist's bands.
                Row(
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CoverImage(url = show.cover, sizeDp = 96.dp, seed = show.id, art = NzArt.Podcast, modifier = held)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
                        NzFacts(
                            listOfNotNull("Podcast", "Local".takeIf { show.local }, PodcastsCopy.episodeCount(state.loaded))
                                .joinToString(" · "),
                        )
                        Text(
                            text = show.title,
                            style = Sillon.type.displaySmall.copy(fontSize = 26.sp, lineHeight = 28.sp),
                            color = colors.tx,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = held.semantics { heading() },
                        )
                    }
                }
                if (show.description.isNotBlank()) {
                    ExpandableText(show.description)
                }
                if (state.stale) {
                    Text(
                        text = PodcastsCopy.STALE,
                        style = Sillon.type.bodySmall,
                        color = colors.dim,
                    )
                }
                NzActionLine(
                    modifier = Modifier.padding(top = NzSpacing.xs),
                    play = {
                        fr.neezer.mobile.feature.trackactions.NzPlayAllButton(
                            context = fr.neezer.mobile.feature.trackactions.ListContext("podcast", state.id),
                            onPlay = actions.playAll,
                            label = if (state.resumes) "Reprendre" else "Lire",
                            enabled = state.loaded > 0,
                        )
                    },
                    // MB15's button, never a hand-made one: it already knows its
                    // five states, its failures and its cause.
                    icons = {
                        DownloadButton(context = "show:${show.id}", label = "Tout télécharger", compact = true)
                    },
                    more = if (more) {
                        {
                            NzIconButton(
                                glyph = NzGlyph.More,
                                contentDescription = "Plus d'actions sur l'émission",
                                onClick = onMore,
                                outlined = true,
                            )
                        }
                    } else {
                        null
                    },
                )
                val status = if (isAdmin) showStatus(state) else ""
                var lastStatus by remember { mutableStateOf("") }
                if (status.isNotEmpty()) lastStatus = status
                NzAppear(visible = status.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .heightIn(min = NzMinTouchTarget)
                            .clip(RoundedCornerShape(NzRadius.field))
                            .clickable(role = Role.Button, onClickLabel = "Réglages de l'émission", onClick = onSettings),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                    ) {
                        Text(lastStatus, style = Sillon.type.bodySmall, color = colors.dim)
                        Icon(glyph = NzGlyph.ChevronRight, size = 14.dp, tint = colors.dim)
                    }
                }
            }
        }

        if (state.showSearch) {
            item(key = "search") {
                TranscriptSearchField(
                    state = state,
                    actions = actions,
                    modifier = enter.padding(
                        horizontal = NzSpacing.pageX,
                        vertical = NzSpacing.s,
                    ),
                )
            }
            if (state.isSearching) {
                item(key = "hits") {
                    SearchHits(state, actions, enter.padding(horizontal = NzSpacing.pageX))
                }
            }
        }

        val showRows = !state.isSearching
        if (showRows) {
            if (state.loaded == 0) {
                item(key = "empty") {
                    EmptyState(
                        title = "Aucun épisode",
                        body = PodcastsCopy.NO_EPISODE,
                        modifier = enter,
                        glyph = NzGlyph.Mic,
                    )
                }
            } else {
                // `rowKey`, never the bare id: an id held at two indices was the
                // LazyColumn's duplicate-key crash (audit 2026-12-03, finding 2).
                items(count = state.loaded, key = { index -> state.rowKey(index) }) { index ->
                    val card = state.cards[index]
                    // `enter` FIRST in the item's chain (D2), then the placement.
                    val motion = enter.animateItem(specs.fadeIn, specs.placement, specs.fadeOut)
                    if (card == null) {
                        Skeleton(
                            kind = NzSkeletonKind.List,
                            count = 1,
                            modifier = motion.padding(horizontal = NzSpacing.pageX),
                        )
                    } else {
                        EpisodeRow(
                            episode = card,
                            index = index,
                            isCurrent = currentKey == card.id,
                            playing = playing && currentKey == card.id,
                            position = if (currentKey == card.id) position else NO_POSITION,
                            chapters = state.chapters[card.id],
                            chaptersBusy = state.chapterBusy.contains(card.id),
                            chaptersFailure = state.chapterFailure[card.id],
                            onPlay = { actions.play(index) },
                            onOpen = { actions.openEpisode(card.id) },
                            onToggleChapters = { actions.toggleChapters(card.id) },
                            onSeek = { seconds -> actions.playAt(card.id, seconds) },
                            onRemoveMarker = actions.removeMarker,
                            modifier = motion.padding(horizontal = NzSpacing.pageX),
                            onMore = { actions.openMenu(card) },
                        )
                    }
                }
            }
            if (state.next != null || state.loadingMore) {
                item(key = "more") {
                    Row(
                        modifier = enter
                            .fillMaxWidth()
                            .padding(NzSpacing.pageX),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        NzButton(
                            text = if (state.loadingMore) "Chargement…" else "Charger plus d'épisodes",
                            onClick = actions.loadMore,
                            kind = NzButtonKind.Ghost,
                            enabled = !state.loadingMore,
                        )
                    }
                }
            }
            if (state.moreFailure != null) {
                item(key = "more-error") {
                    LoadFailed(
                        cause = state.moreFailure,
                        onRetry = actions.loadMore,
                        modifier = enter.padding(horizontal = NzSpacing.pageX),
                        title = "Les épisodes suivants n'ont pas pu être chargés",
                    )
                }
            }
            item(key = "footer") { Spacer(enter.height(NzSpacing.pageY)) }
        }
    }
}

/**
 * Three lines, as `Show.svelte`'s `.desc`; a tap on a longer one unfolds it, as
 * an episode's does. « Lire la suite » took a 48 dp row over the actions, under a
 * one-line description too.
 */
@Composable
private fun ExpandableText(text: String) {
    var open by remember(text) { mutableStateOf(false) }
    var longer by remember(text) { mutableStateOf(false) }
    Text(
        text = text,
        style = Sillon.type.bodySmall,
        color = Sillon.colors.dim,
        maxLines = if (open) Int.MAX_VALUE else 3,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { if (!open) longer = it.hasVisualOverflow },
        modifier = if (!longer) {
            Modifier
        } else {
            Modifier.clickable(
                role = Role.Button,
                onClickLabel = if (open) "Réduire la description" else "Lire la suite",
            ) { open = !open }
        },
    )
}

/** The search field and its states (`runShowSearch`). */
@Composable
internal fun TranscriptSearchField(
    state: ShowModel.State,
    actions: ShowActions,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    Column(modifier, verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
        NzSearchField(
            value = state.searchQuery,
            onValueChange = actions.setSearchQuery,
            placeholder = "Rechercher dans les épisodes…",
            label = "Rechercher dans les épisodes",
            modifier = Modifier.fillMaxWidth(),
            glyph = NzGlyph.SearchText,
            onSubmit = actions.retrySearch,
            onClear = actions.clearSearch,
        )
        val term = state.searchQuery.trim()
        when {
            term.length == 1 -> Text(
                text = PodcastsCopy.SEARCH_MIN,
                style = Sillon.type.bodySmall,
                color = colors.dim,
            )
            state.searchRetryLeft > 0 -> Text(
                text = PodcastsCopy.searchRateLimited(state.searchRetryLeft),
                style = Sillon.type.bodySmall,
                color = colors.dim,
            )
            state.searchFailure != null -> Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics {
                        liveRegion = LiveRegionMode.Polite
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (state.searchOffline) PodcastsCopy.SEARCH_OFFLINE else "La recherche a échoué.",
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                    modifier = Modifier.weight(1f),
                )
                NzButton(
                    text = "Réessayer",
                    onClick = actions.retrySearch,
                    kind = NzButtonKind.Ghost,
                )
            }
        }
    }
}

/** The hits of a show search, with their moment and the excerpt's marks. */
@Composable
private fun SearchHits(state: ShowModel.State, actions: ShowActions, modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    val search = state.search
    Column(modifier, verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        when {
            state.searchBusy -> Text(
                text = "Recherche dans les épisodes…",
                style = Sillon.type.bodySmall,
                color = colors.dim,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            search == null || search.hits.isEmpty() -> Text(
                text = PodcastsCopy.noHit(state.searchQuery.trim()),
                style = Sillon.type.bodySmall,
                color = colors.dim,
            )
            else -> {
                Text(
                    text = PodcastsCopy.hitCount(search.total.toInt()),
                    style = Sillon.type.labelMono,
                    color = colors.dim,
                )
                if (search.truncated) {
                    Text(
                        text = PodcastsCopy.searchScope(search.episodes.toInt()),
                        style = Sillon.type.bodySmall,
                        color = colors.dim,
                    )
                }
                search.hits.forEach { hit ->
                    TranscriptHitRow(hit, onPick = { actions.playAt(hit.episodeId, hit.start) })
                }
            }
        }
    }
}

@Composable
private fun TranscriptHitRow(hit: TranscriptHitData, onPick: () -> Unit) {
    val colors = Sillon.colors
    NzCard(modifier = Modifier.fillMaxWidth(), onClick = onPick) {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs)) {
            Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                Text(
                    text = PodcastsCopy.duration(hit.start.toInt()),
                    style = Sillon.type.labelMono,
                    color = colors.btn,
                )
                Text(
                    text = hit.episodeTitle,
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = hit.text.replace("[", "").replace("]", ""),
                style = Sillon.type.body,
                color = colors.tx,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The languages the transcription picker offers (`transcript.js#LANGUAGES`). */
internal val TRANSCRIBE_LANGUAGES = listOf("auto", "fr", "en", "es", "de", "it", "pt")

/**
 * The admin's « Se désabonner » confirmation (`confirmDialog({ danger: true })`):
 * the question and the two buttons, as the SPA — the app's sheet, not a
 * Material dialog.
 */
@Composable
internal fun UnsubscribeSheet(visible: Boolean, busy: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    NzSheet(visible = visible, onDismiss = onDismiss) {
        Text("Se désabonner de ce podcast ?", style = Sillon.type.titleSmall, color = Sillon.colors.tx)
        NzSheetActions(onCancel = onDismiss, enabled = !busy) {
            NzButton(
                text = if (busy) "Désabonnement…" else "Se désabonner",
                onClick = onConfirm,
                glyph = NzGlyph.Trash,
                kind = NzButtonKind.Danger,
                enabled = !busy,
            )
        }
    }
}

/**
 * The model's message (a cause, a confirmation) as the app's toast: raised once per
 * message, before the screen asks the model to forget it. Without it every outcome
 * the models report was consumed and never shown (audit MOBILEKT07-06).
 */
@Composable
internal fun ModelMessageToast(message: String) {
    LaunchedEffect(message) { NzToasts.show(message) }
}

/**
 * The player's state while [active]: the show page and the episode panel. The
 * process's one feed says when to read it again ([PlayingList]); a page opened
 * with nothing playing read the player twice a second. Without a feed (a JVM
 * test, no core) it falls back to a beat.
 */
@Composable
internal fun rememberPlayerState(
    player: PodcastsPlayer,
    active: Boolean,
): androidx.compose.runtime.State<PlayerSnapshot?> {
    val turn by fr.neezer.mobile.feature.trackactions.PlayingList.now.collectAsState()
    return produceState(initialValue = player.snapshot(), active, turn) {
        if (!active) return@produceState
        while (true) {
            value = player.snapshot()
            if (turn != null) return@produceState
            pollBeat(500)
        }
    }
}

/** The panel follows the playhead in a scope of its own: the page under it does not. */
@Composable
private fun AtPosition(position: androidx.compose.runtime.State<Double>, content: @Composable (Double) -> Unit) {
    content(position.value)
}

/** The playhead of a row that is not the one being heard. */
private val NO_POSITION: () -> Double = { 0.0 }

/** The hot position, read while [active] (a visible bar or chapter card). */
@Composable
internal fun rememberPosition(player: PodcastsPlayer, active: Boolean): androidx.compose.runtime.State<Double> =
    produceState(initialValue = player.position()?.positionS ?: 0.0, active) {
        if (!active) return@produceState
        while (true) {
            value = player.position()?.positionS ?: value
            pollBeat(250)
        }
    }

/**
 * Le marqueur de la page d'une émission, pour la même raison que
 * [PODCASTS_MARKER] : le stub MB0 supprimé par ce lot, aucun titre d'émission
 * n'est un littéral (il vient du serveur). Posé sur la racine, il est présent
 * dans tous les états — squelettes, page chargée, échec.
 */
const val SHOW_MARKER = "Podcast Neezer"
