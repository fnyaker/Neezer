package fr.neezer.mobile.feature.search

import fr.neezer.mobile.designsystem.NzArt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.designsystem.NzRowTitle
import fr.neezer.mobile.designsystem.Avatar
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.ListWindow
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzCard
import fr.neezer.mobile.designsystem.NzChip
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzRowSleeve
import fr.neezer.mobile.designsystem.NzSkeletonKind
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.NzAppearOnMount
import fr.neezer.mobile.designsystem.NzGlassTier
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzGlass
import fr.neezer.mobile.designsystem.nzIsPlaying
import fr.neezer.mobile.designsystem.nzSideScroll
import fr.neezer.mobile.designsystem.Skeleton
import fr.neezer.mobile.designsystem.nzBleed
import fr.neezer.mobile.designsystem.nzDuration
import fr.neezer.mobile.feature.discovery.ExplorerModel
import fr.neezer.mobile.feature.discovery.ExplorerStylesSection
import fr.neezer.mobile.feature.trackactions.EntityPlayButton
import fr.neezer.mobile.feature.trackactions.RowAdd
import fr.neezer.mobile.feature.trackactions.RowHeart
import uniffi.nz_ffi.EntityKind
import uniffi.nz_ffi.ImportOffer
import uniffi.nz_ffi.SearchEntity
import uniffi.nz_ffi.SearchFallback
import uniffi.nz_ffi.SearchScope
import uniffi.nz_ffi.SourceMark
import uniffi.nz_ffi.TopResult
import uniffi.nz_ffi.TrackRow
import uniffi.nz_ffi.TranscriptHit

/**
 * The search screen's root marker, for TalkBack and for the smoke
 * (`mobile/tools/ci-emulator.sh`): a LITERAL, present in every state — the empty
 * page, the skeletons, a failed load — and independent of the query and of the
 * clock, so a needle taken from it cannot drift (MB5's lesson on `HOME_MARKER`).
 */
const val SEARCH_MARKER = "Recherche Neezer"

/**
 * The chips row, for the phase test: a tab switch with the same answer must not
 * re-create it (the panel changes, not the row that drives it).
 */
internal const val SEARCH_TABS_TAG = "search-onglets"

/** The page's loading skeleton, for the phase test. */
internal const val SEARCH_LOADING_TAG = "search-chargement"

/**
 * Everything the search can do, as one value.
 *
 * The screen is a pure function of [SearchModel.State] and these callbacks, so
 * the screenshot test draws the REAL screen from a fixture with no core, no
 * player and no network.
 */
data class SearchActions(
    val query: (String) -> Unit = { _ -> },
    val submit: () -> Unit = {},
    val retry: () -> Unit = {},
    val chooseScope: (SearchScope) -> Unit = { _ -> },
    /** The YouTube chip: the fallback off for this screen (0 requests). */
    val toggleYoutube: () -> Unit = {},
    val tab: (SearchTab) -> Unit = { _ -> },
    val useRecent: (String) -> Unit = { _ -> },
    val clearRecent: () -> Unit = {},
    /** A long press on one chip of « Récents »: that term alone is forgotten. */
    val forgetRecent: (String) -> Unit = { _ -> },
    /** « Lancer la radio » (44 dp, full width under the field on a phone). */
    val launchRadio: () -> Unit = {},
    /** The fallback's own « Réessayer ». */
    val retryFallback: () -> Unit = {},
    /** « Chercher plus largement sur YouTube », and its « Réessayer ». */
    val searchWide: () -> Unit = {},
    /** A title: play it, then its radio (the SPA's `TrackList radio`). */
    val playTrack: (TrackRow) -> Unit = { _ -> },
    /** A row's ⋯ — MB10's ONE context menu. */
    val more: (TrackRow) -> Unit = { _ -> },
    /** « + »: the playlist picker (`TrackRow.svelte`'s `.add`). */
    val addTo: (TrackRow) -> Unit = { _ -> },
    /** An entity card: its page (`AppLink.Artist`/`Album`/`Playlist`/`Podcast`). */
    val openEntity: (EntityKind, String) -> Unit = { _, _ -> },
    /** A show: open it, or subscribe first when the library does not hold it. */
    val openShow: (SearchEntity) -> Unit = { _ -> },
    /** A card's long press: `Card.svelte#menu` (the cards' ONE menu). */
    val entityMenu: (SearchEntity) -> Unit = { _ -> },
    /** The best result's own control: play the artist, subscribe to the show. */
    val playTop: (TopResult) -> Unit = { _ -> },
    /** The transcript hit: the episode at that moment (MB13's panel). */
    val openPassage: (TranscriptHit) -> Unit = { _ -> },
    /** The import offer: MB9's route for a pasted playlist link. */
    val importLink: (ImportOffer) -> Unit = { _ -> },
)

/** The headings of the shelves: the four families, and the titles above them. */
enum class SearchSection { Titles, Artists, Albums, Playlists, Shows, Videos }

/** One block of the page: the list is BUILT by [searchBlocks], so its order is testable. */
sealed interface SearchBlock {
    /** The page's title, the source chips, the field and « Lancer la radio ». */
    data object Header : SearchBlock

    /** The whole page when the box holds nothing: « Récents », the lead, the styles. */
    data object Landing : SearchBlock

    /** MB14's style tiles, on the empty state. */
    data object Styles : SearchBlock

    /** Tout · Titres · Artistes · Albums · Playlists. */
    data object Tabs : SearchBlock

    /** The podcasts scope's two tabs, for an admin. */
    data object PodcastTabs : SearchBlock

    /** « Meilleur résultat ». */
    data object TopCard : SearchBlock

    /** A shelf heading, with « Tout afficher » when [more] is not zero. */
    data class Section(val section: SearchSection, val more: Int) : SearchBlock

    /** One title of the list, by index in the answer. */
    data class Track(val index: Int) : SearchBlock

    /** A sideways rail of cards ("Tout") or a two-column grid (the family's own tab). */
    data class Shelf(val section: SearchSection, val grid: Boolean) : SearchBlock

    /** What the fallback is doing, when it has nothing to add (`Search.svelte`'s line). */
    data class Fallback(val status: FallbackStatus) : SearchBlock

    /** « Chercher plus largement sur YouTube » (busy while the wide search runs). */
    data class WideButton(val busy: Boolean, val name: String) : SearchBlock

    /** One video of the wide search, by index in its answer (« Vidéos YouTube »). */
    data class WideTrack(val index: Int) : SearchBlock

    /** The wide search was refused: its cause and « Réessayer ». */
    data class WideFailed(val failure: SearchFallback, val name: String) : SearchBlock

    /** One spoken passage. */
    data class Passage(val index: Int) : SearchBlock

    /** « Hors ligne · version mémorisée ». */
    data object Stale : SearchBlock

    data object Loading : SearchBlock

    /** A quiet line: an empty answer, a count, the podcasts' scope. */
    data class Note(val text: String) : SearchBlock

    /** A read that failed with nothing to draw: the cause and « Réessayer ». */
    data class Failure(val cause: String) : SearchBlock
}

/** Where the fallback stands, as its one line says it. */
sealed interface FallbackStatus {
    data class Waiting(val name: String) : FallbackStatus
    data class NothingMore(val term: String, val name: String) : FallbackStatus
    data class Failed(val failure: SearchFallback, val name: String) : FallbackStatus
}

/**
 * The page, in order — `Search.svelte`'s structure as a list a test can read.
 *
 * The SPA's own order: the best result above the titles on a phone, ten titles
 * then « Tout afficher », then the artists, the albums with the shows mixed in,
 * the playlists; a family's tab shows it whole. The podcasts scope shows its
 * summary and the passages; its « Émissions » tab is the [SearchScope.SHOWS]
 * scope — ONE request of its own, where the SPA reuses the library's payload (the
 * phone has none to reuse: the two are separate answers on the disk).
 */
fun searchBlocks(state: SearchModel.State, topTracks: Int): List<SearchBlock> {
    val blocks = mutableListOf<SearchBlock>()
    blocks += SearchBlock.Header
    if (state.importOffer != null) return blocks
    val term = state.term
    if (term.isBlank()) {
        blocks += SearchBlock.Landing
        blocks += SearchBlock.Styles
        return blocks
    }
    val answer = state.answer
    // The tabs are a SOURCE's own row: they stay while a read fails, exactly as
    // the SPA draws them above its failure card.
    if (state.scope == SearchScope.LIBRARY) {
        blocks += SearchBlock.Tabs
    } else if (state.showsAvailable) {
        blocks += SearchBlock.PodcastTabs
    }
    if (state.failure != null && answer == null) {
        blocks += SearchBlock.Failure(state.failure)
        return blocks
    }

    if (state.scope != SearchScope.LIBRARY) {
        if (answer == null) {
            blocks += SearchBlock.Loading
            return blocks
        }
        if (state.stale) blocks += SearchBlock.Stale
        if (state.scope == SearchScope.PODCASTS) {
            if (answer.transcripts.isEmpty()) {
                blocks += SearchBlock.Note("Rien pour « $term » dans les podcasts.")
            } else {
                blocks += SearchBlock.Note(summaryOf(answer))
                if (answer.transcriptMore) {
                    blocks += SearchBlock.Note("20 passages affichés.")
                }
                for (index in answer.transcripts.indices) blocks += SearchBlock.Passage(index)
            }
        } else {
            blocks += SearchBlock.Note(showsCount(answer.podcasts.size))
            blocks += SearchBlock.Shelf(SearchSection.Shows, grid = true)
        }
        return blocks
    }

    if (answer == null) {
        blocks += SearchBlock.Loading
        return blocks
    }
    if (state.stale) blocks += SearchBlock.Stale
    if (!answer.hasResults) {
        val failed = (state.youtube as? SearchModel.YoutubeUi.Failed)?.let { fallbackLine(state, answer) }
        if (failed != null && answer.linked) {
            // Nobody answered for this one video: that is not « aucun résultat ».
            blocks += failed
        } else if (state.youtube !is SearchModel.YoutubeUi.Waiting) {
            blocks += SearchBlock.Note("Aucun résultat pour « $term ».")
            if (failed != null) blocks += failed
            // Nothing at all, YouTube included: the wide search is the one door.
            blocks += wideBlocks(state)
        } else {
            blocks += SearchBlock.Loading
        }
        return blocks
    }
    when (state.tab) {
        SearchTab.All -> {
            if (answer.top != null) blocks += SearchBlock.TopCard
            val shown = minOf(topTracks, answer.trackCount)
            if (shown > 0) {
                blocks += SearchBlock.Section(SearchSection.Titles, answer.trackCount - shown)
                for (index in 0 until shown) blocks += SearchBlock.Track(index)
            }
            fallbackLine(state, answer)?.let { blocks += it }
            blocks += wideBlocks(state)
            for ((section, rows) in families(answer)) {
                if (rows.isEmpty()) continue
                blocks += SearchBlock.Section(section, more = if (rows.size > 1) 1 else 0)
                blocks += SearchBlock.Shelf(section, grid = false)
            }
        }
        SearchTab.Tracks -> {
            for (index in 0 until answer.trackCount) blocks += SearchBlock.Track(index)
            fallbackLine(state, answer)?.let { blocks += it }
            blocks += wideBlocks(state)
        }
        SearchTab.Artists -> whole(blocks, answer, SearchSection.Artists)
        SearchTab.Albums -> whole(blocks, answer, SearchSection.Albums)
        SearchTab.Playlists -> whole(blocks, answer, SearchSection.Playlists)
    }
    return blocks
}

/** A family's own tab: its heading and its grid, whole. */
private fun whole(
    blocks: MutableList<SearchBlock>,
    answer: SearchAnswer,
    section: SearchSection,
) {
    if (entitiesOf(answer, section).isEmpty()) return
    blocks += SearchBlock.Section(section, more = 0)
    blocks += SearchBlock.Shelf(section, grid = true)
}

/** The four card families of the answer, in the SPA's order. */
fun families(answer: SearchAnswer): List<Pair<SearchSection, List<SearchEntity>>> = listOf(
    SearchSection.Artists to answer.artists,
    SearchSection.Albums to answer.albums,
    SearchSection.Playlists to answer.playlists,
)

/** The cards a shelf draws. */
fun entitiesOf(answer: SearchAnswer, section: SearchSection): List<SearchEntity> = when (section) {
    SearchSection.Titles, SearchSection.Videos -> emptyList()
    SearchSection.Artists -> answer.artists
    SearchSection.Albums -> answer.albums
    SearchSection.Playlists -> answer.playlists
    SearchSection.Shows -> answer.podcasts
}

private fun fallbackLine(state: SearchModel.State, answer: SearchAnswer): SearchBlock? =
    when (val youtube = state.youtube) {
        SearchModel.YoutubeUi.Idle -> null
        SearchModel.YoutubeUi.Waiting -> SearchBlock.Fallback(FallbackStatus.Waiting(state.sourcesName))
        is SearchModel.YoutubeUi.Failed -> SearchBlock.Fallback(FallbackStatus.Failed(youtube.failure, youtube.name))
        is SearchModel.YoutubeUi.Added ->
            if (youtube.rows == 0 && answer.trackCount > 0) {
                SearchBlock.Fallback(FallbackStatus.NothingMore(state.term, state.sourcesName))
            } else {
                null
            }
    }

/**
 * « Chercher plus largement sur YouTube », under the titles: the button while it
 * is offered or running, then « Vidéos YouTube » and its rows, or the cause of a
 * refusal with « Réessayer ». Only ever the CURRENT term's (`wideHere`).
 */
internal fun wideBlocks(state: SearchModel.State): List<SearchBlock> =
    when (val wide = state.wideHere) {
        null -> if (state.offersWide) listOf(SearchBlock.WideButton(busy = false, name = state.wideName.orEmpty())) else emptyList()
        is SearchModel.WideUi.Loading -> listOf(SearchBlock.WideButton(busy = true, name = state.wideName.orEmpty()))
        is SearchModel.WideUi.Done ->
            if (wide.rows.isEmpty()) {
                listOf(
                    SearchBlock.Section(SearchSection.Videos, more = 0),
                    SearchBlock.Note("Aucune autre vidéo sur ${state.wideName} pour « ${wide.term} »."),
                )
            } else {
                listOf(SearchBlock.Section(SearchSection.Videos, more = 0)) +
                    wide.rows.indices.map { SearchBlock.WideTrack(it) }
            }
        is SearchModel.WideUi.Failed -> listOf(
            SearchBlock.Section(SearchSection.Videos, more = 0),
            SearchBlock.WideFailed(wide.failure, state.wideName.orEmpty()),
        )
        SearchModel.WideUi.Idle -> emptyList()
    }

private fun showsCount(count: Int): String =
    if (count == 1) "1 émission" else "$count émissions"

private fun summaryOf(answer: SearchAnswer): String {
    val passages = if (answer.transcriptTotal == 1) {
        "1 passage"
    } else {
        "${answer.transcriptTotal} passages"
    }
    val episodes = answer.transcriptEpisodes
    return buildString {
        append(passages)
        append(" · ")
        append(if (episodes == 1) "1 épisode" else "$episodes épisodes")
        answer.transcriptSegments?.let { append(" · $it segments") }
        if (answer.transcriptTruncated) append(" · les plus récents")
    }
}

/**
 * Rechercher — lot MB6, `routes/Search.svelte` ported to Compose.
 *
 * One `LazyColumn` over the blocks above, so 50 titles are windowed like any
 * other list: the rows come from the answer's `ListWindow` (pages of 64, one call
 * for a search), and the viewport reports which TITLE indices it is showing.
 * Nothing waits on the network to paint: the kept answer is the first frame.
 *
 * [explorer] is the landing's Explorer section model, held by the entry ABOVE
 * this list: the section is a list item, disposed each time an answer replaces
 * the landing, and must come back as it was without asking again. `null` (the
 * screenshots) lets the section build its own.
 */
@Composable
fun SearchScreen(
    state: SearchModel.State,
    actions: SearchActions,
    modifier: Modifier = Modifier,
    topTracks: Int = 10,
    explorer: ExplorerModel? = null,
) {
    val blocks = remember(state, topTracks) { searchBlocks(state, topTracks) }
    val source = state.answer?.tracks
    val window = remember(source) { source?.let { ListWindow(it) } }
    val listState = rememberLazyListState()
    // « Explorer » tapped again: back to the top of the answers or the explorer.
    fr.neezer.mobile.designsystem.NzScrollTopOnReselect(fr.neezer.mobile.designsystem.NzTabReselect.EXPLORE, listState)

    // A new answer is a new, empty window: the titles on screen are read before
    // the first frame, or each crossfades from a skeleton into its row.
    remember(window, blocks) {
        val from = Snapshot.withoutReadObservation { listState.firstVisibleItemIndex }
        val title = blocks.drop(from).firstNotNullOfOrNull { (it as? SearchBlock.Track)?.index }
        if (title != null) window?.prime(title, title + VISIBLE_TITLES)
        window
    }

    // The viewport, reported as TITLE indices (the page's other blocks are not
    // rows): `ListWindow` then fetches the page under the finger, and one ahead
    // once the list is read.
    LaunchedEffect(listState, blocks, window) {
        val rows = window ?: return@LaunchedEffect
        snapshotFlow {
            val visible = listState.layoutInfo.visibleItemsInfo
                .mapNotNull { item -> (blocks.getOrNull(item.index) as? SearchBlock.Track)?.index }
            Triple(
                visible.minOrNull() ?: -1,
                visible.maxOrNull() ?: -1,
                listState.isScrollInProgress,
            )
        }.collect { (first, last, scrolling) ->
            if (first >= 0) rows.onVisible(first, last, scrolling)
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier
            .fillMaxSize()
            // The screen's own marker, in EVERY state (see `SEARCH_MARKER`).
            .semantics { contentDescription = SEARCH_MARKER },
        contentPadding = PaddingValues(
            start = NzSpacing.pageX,
            end = NzSpacing.pageX,
            top = NzSpacing.pageY,
            bottom = NzSpacing.pageBottom,
        ),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        items(count = blocks.size, key = { index -> blockKey(index) }) { index ->
            val block = blocks[index]
            // Every block replaces itself in place (M7): the loading skeleton
            // becomes its rows, the failure becomes the answer, a tab panel
            // becomes another. The item's key is the index, so the block is
            // REUSED across a phase change and the swap can play; the chips row
            // and the header keep the same phase key and are never recreated.
            NzSwap(targetState = blockPhaseKey(block, window), label = "recherche") {
                Block(block, state, window, actions, explorer)
            }
        }
    }
}

/** Titles a phone screen shows at once. */
private const val VISIBLE_TITLES = 12

/**
 * A block's stable slot: the answer's structure changes type at a given index
 * when the phase or the tab changes, and reusing that node is what lets its
 * [NzSwap] animate. The content always comes from the block at that index, so a
 * reused slot draws the current answer, never a stale one.
 */
private fun blockKey(index: Int): String = "bloc:$index"

/**
 * The phase a block draws, as the [NzSwap] target: a loading skeleton, a failure,
 * a loaded row or the block's own kind. A track that is not in the window yet is
 * the same "chargement" phase as the page's skeleton (the plan's `:785` swap);
 * once its row lands the target is the row's key.
 */
private fun blockPhaseKey(block: SearchBlock, window: ListWindow?): String = when (block) {
    SearchBlock.Loading -> "chargement"
    is SearchBlock.Failure -> "echec"
    is SearchBlock.Track -> window?.rowAt(block.index)?.let { "pret:${it.key}" } ?: "chargement"
    SearchBlock.Header -> "entete"
    SearchBlock.Landing -> "accueil-vide"
    SearchBlock.Styles -> "styles"
    SearchBlock.Tabs -> "onglets"
    SearchBlock.PodcastTabs -> "onglets-podcasts"
    SearchBlock.TopCard -> "meilleur"
    SearchBlock.Stale -> "hors-ligne"
    is SearchBlock.Section -> "section:${block.section}"
    is SearchBlock.Shelf -> "rayon:${block.section}:${block.grid}"
    is SearchBlock.Passage -> "passage:${block.index}"
    is SearchBlock.Note -> "note:${block.text}"
    is SearchBlock.Fallback -> "repli:${block.status}"
    // One phase for the idle and the busy button: only its label changes, the
    // button is not re-created under the finger.
    is SearchBlock.WideButton -> "large"
    is SearchBlock.WideTrack -> "video:${block.index}"
    is SearchBlock.WideFailed -> "large-echec:${block.failure}"
}

@Composable
private fun Block(
    block: SearchBlock,
    state: SearchModel.State,
    window: ListWindow?,
    actions: SearchActions,
    explorer: ExplorerModel?,
) {
    val answer = state.answer
    when (block) {
        SearchBlock.Header -> Header(state, actions)
        SearchBlock.Landing -> Landing(state, actions)
        SearchBlock.Styles -> CompositionLocalProvider(
            LocalContentColor provides Sillon.colors.tx,
        ) {
            if (explorer != null) {
                ExplorerStylesSection(Modifier.fillMaxWidth(), model = explorer)
            } else {
                ExplorerStylesSection(Modifier.fillMaxWidth())
            }
        }
        SearchBlock.Tabs -> TabsRow(state, actions)
        SearchBlock.PodcastTabs -> PodcastTabsRow(state, actions)
        SearchBlock.TopCard -> answer?.top?.let {
            TopCard(it, actions, busy = state.subscribing != null && state.subscribing == it.row.deezerId)
        }
        is SearchBlock.Section -> SectionHeading(block, answer, actions)
        is SearchBlock.Shelf -> ShelfView(block, answer, actions)
        is SearchBlock.Track -> TrackBlock(window?.rowAt(block.index), state, actions)
        is SearchBlock.Fallback -> FallbackLine(block.status, actions)
        // What the wide search adds arrives after the first paint: each piece
        // fades and rises in as it joins the list, never pops (the motion
        // settings decide how much, `NzAppearOnMount`).
        is SearchBlock.WideButton -> NzAppearOnMount { WideButton(block, actions) }
        is SearchBlock.WideTrack -> (state.wideHere as? SearchModel.WideUi.Done)
            ?.rows?.getOrNull(block.index)
            ?.let { row -> NzAppearOnMount { TrackBlock(row, state, actions) } }
        is SearchBlock.WideFailed -> NzAppearOnMount { WideFailedLine(block, actions) }
        is SearchBlock.Passage -> answer?.transcripts?.getOrNull(block.index)
            ?.let { PassageRow(it, actions) }
        SearchBlock.Stale -> StaleNote()
        SearchBlock.Loading -> Skeleton(
            modifier = Modifier.testTag(SEARCH_LOADING_TAG),
            kind = NzSkeletonKind.List,
            count = 5,
        )
        is SearchBlock.Note -> Text(
            text = block.text,
            style = Sillon.type.bodySmall,
            color = Sillon.colors.dim,
            modifier = Modifier.padding(top = NzSpacing.s),
        )
        is SearchBlock.Failure -> LoadFailed(
            cause = block.cause,
            onRetry = { actions.retry() },
            title = "La recherche n'a pas pu se charger",
        )
    }
}

// -- the head of the page ------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Header(state: SearchModel.State, actions: SearchActions) {
    val colors = Sillon.colors
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        // `.page-title`: 32 px on a phone.
        Text(
            text = "Explorer",
            style = Sillon.type.displaySmall,
            color = colors.tx,
            modifier = Modifier.semantics { heading() },
        )
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .semantics { role = Role.Tab },
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        ) {
            NzChip(
                text = "Ma bibliothèque",
                onClick = { actions.chooseScope(SearchScope.LIBRARY) },
                selected = state.scope == SearchScope.LIBRARY,
            )
            if (state.scope == SearchScope.LIBRARY && state.youtubeAvailable) {
                NzChip(
                    text = state.sourcesName,
                    onClick = { actions.toggleYoutube() },
                    selected = state.youtubeOn,
                    glyph = NzGlyph.Youtube.takeIf { state.sources.all { it.id == "youtube" } },
                )
            }
            if (state.podcastsAvailable && state.podcastMode) {
                NzChip(
                    text = "Podcasts",
                    onClick = { actions.chooseScope(SearchScope.PODCASTS) },
                    selected = state.scope != SearchScope.LIBRARY,
                )
            }
        }
        SearchField(
            value = state.query,
            placeholder = if (state.scope == SearchScope.LIBRARY) {
                "Rechercher"
            } else {
                "Rechercher dans les podcasts…"
            },
            onValue = actions.query,
            onSubmit = actions.submit,
        )
        // The import offer of a pasted link, and the radio offer of a broad
        // search: the SPA's two doors under the field.
        state.importOffer?.let { ImportCard(it, actions) }
        if (answer_offers_radio(state)) {
            NzButton(
                text = if (state.radioBusy) "Lancement…" else "Lancer la radio",
                onClick = { actions.launchRadio() },
                glyph = NzGlyph.Radio,
                enabled = !state.radioBusy,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** The button's gate: a term, results FOR it, the library scope, no pasted link. */
private fun answer_offers_radio(state: SearchModel.State): Boolean =
    state.scope == SearchScope.LIBRARY &&
        state.importOffer == null &&
        state.term.length >= 2 &&
        state.answer?.radioOffered == true &&
        state.answer.term == state.term &&
        !state.loading

/** The field's text: the body face at 15 px (`.bar input`). */
private val SEARCH_TEXT: androidx.compose.ui.text.TextStyle
    @Composable get() = Sillon.type.body.copy(fontSize = 15.sp, lineHeight = 20.sp)

@Composable
private fun SearchField(
    value: String,
    placeholder: String,
    onValue: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(NzRadius.chip)
    val keyboard = LocalSoftwareKeyboardController.current
    // Enter searches AND drops the keyboard, as `Search.svelte#onKey` blurs the
    // box (`e.currentTarget.blur()`): the results are what the person came for,
    // and the keyboard covered half of them in this lot's first capture.
    val submit = {
        onSubmit()
        keyboard?.hide()
    }
    BasicTextField(
        value = value,
        onValueChange = onValue,
        singleLine = true,
        textStyle = SEARCH_TEXT.copy(color = colors.tx),
        cursorBrush = SolidColor(colors.acText),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { submit() }),
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .semantics { contentDescription = "Rechercher" },
        decorationBox = { inner ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(shape)
                    .background(colors.s1)
                    .border(1.dp, colors.ln, shape)
                    // `.bar input`: no magnifier, 18 px inside, 15 px text.
                    .padding(start = 18.dp, end = if (value.isEmpty()) 18.dp else NzSpacing.xxs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            ) {
                Box(Modifier.weight(1f)) {
                    if (value.isEmpty()) {
                        Text(
                            text = placeholder,
                            style = SEARCH_TEXT,
                            color = colors.dim,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                }
                if (value.isNotEmpty()) {
                    NzIconButton(
                        glyph = NzGlyph.Close,
                        contentDescription = "Effacer la recherche",
                        onClick = { onValue("") },
                        size = 16.dp,
                    )
                }
            }
        },
    )
}

@Composable
private fun ImportCard(offer: ImportOffer, actions: SearchActions) {
    val colors = Sillon.colors
    NzCard(onClick = { actions.importLink(offer) }, modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(NzRadius.chip))
                    .background(colors.ac),
                contentAlignment = Alignment.Center,
            ) {
                Icon(glyph = NzGlyph.Open, size = 18.dp, tint = colors.onac)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs)) {
                Text(
                    text = "Importer cette playlist ${offer.label}",
                    style = Sillon.type.body,
                    color = colors.tx,
                )
                Text(
                    text = "Importe-la pour l'écouter ici.",
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                )
            }
        }
    }
}

/** A row of chips that WRAPS instead of running off the screen (the SPA's ≤640 rule). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SearchChipFlow(content: @Composable () -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        content()
    }
}

// -- the empty page ------------------------------------------------------------

@Composable
private fun Landing(state: SearchModel.State, actions: SearchActions) {
    val colors = Sillon.colors
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
        if (state.recent.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Récents", style = Sillon.type.titleSmall, color = colors.tx)
                Box(
                    modifier = Modifier
                        .sizeIn(minWidth = NzMinTouchTarget, minHeight = NzMinTouchTarget)
                        .clickable(role = Role.Button) { actions.clearRecent() },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Effacer", style = Sillon.type.label, color = colors.dim)
                }
            }
            SearchChipFlow {
                state.recent.forEach { term ->
                    NzChip(
                        text = term,
                        onClick = { actions.useRecent(term) },
                        glyph = NzGlyph.Search,
                        onLongClick = { actions.forgetRecent(term) },
                        onLongClickLabel = "Retirer « $term » des recherches récentes",
                    )
                }
            }
        }
        // No help sentence when there is nothing recent: the field says what it
        // does (rule 5), and the web's empty page has none either.
    }
}

// -- the tabs ------------------------------------------------------------------

@Composable
private fun TabsRow(state: SearchModel.State, actions: SearchActions) {
    val tabs = listOf(
        SearchTab.All to "Tout",
        SearchTab.Tracks to "Titres",
        SearchTab.Artists to "Artistes",
        SearchTab.Albums to "Albums",
        SearchTab.Playlists to "Playlists",
    )
    Row(
        modifier = Modifier
            .nzSideScroll(rememberScrollState())
            .semantics { role = Role.Tab }
            .testTag(SEARCH_TABS_TAG),
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        tabs.forEach { (tab, label) ->
            NzChip(
                text = label,
                onClick = { actions.tab(tab) },
                selected = state.tab == tab,
                modifier = Modifier.semantics { selected = state.tab == tab },
            )
        }
    }
}

@Composable
private fun PodcastTabsRow(state: SearchModel.State, actions: SearchActions) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { role = Role.Tab },
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        NzChip(
            text = "Passages",
            onClick = { actions.chooseScope(SearchScope.PODCASTS) },
            selected = state.scope == SearchScope.PODCASTS,
        )
        NzChip(
            text = "Émissions",
            onClick = { actions.chooseScope(SearchScope.SHOWS) },
            selected = state.scope == SearchScope.SHOWS,
        )
    }
}

// -- the results ---------------------------------------------------------------

@Composable
private fun SectionHeading(
    block: SearchBlock.Section,
    answer: SearchAnswer?,
    actions: SearchActions,
) {
    val colors = Sillon.colors
    val title = when (block.section) {
        SearchSection.Titles -> "Titres"
        SearchSection.Artists -> "Artistes"
        SearchSection.Albums -> "Albums"
        SearchSection.Playlists -> "Playlists"
        SearchSection.Shows -> "Émissions"
        SearchSection.Videos -> "Vidéos YouTube"
    }
    val total = when (block.section) {
        SearchSection.Titles -> answer?.trackCount ?: 0
        else -> answer?.let { entitiesOf(it, block.section).size } ?: 0
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = NzSpacing.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(title, style = Sillon.type.titleSmall, color = colors.tx)
        if (block.more > 0) {
            Row(
                modifier = Modifier
                    .sizeIn(minHeight = NzMinTouchTarget)
                    .clickable(role = Role.Button) {
                        actions.tab(
                            when (block.section) {
                                SearchSection.Titles -> SearchTab.Tracks
                                SearchSection.Artists -> SearchTab.Artists
                                SearchSection.Albums -> SearchTab.Albums
                                else -> SearchTab.Playlists
                            },
                        )
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            ) {
                Text("Tout afficher", style = Sillon.type.label, color = colors.dim)
                if (block.section == SearchSection.Titles && total > 0) {
                    Text(
                        text = total.toString(),
                        style = Sillon.type.mono,
                        color = colors.dim,
                    )
                }
            }
        }
    }
}

@Composable
private fun TrackBlock(row: TrackRow?, state: SearchModel.State, actions: SearchActions) {
    if (row == null) {
        Skeleton(kind = NzSkeletonKind.List, count = 1)
        return
    }
    SearchTrackRow(
        row = row,
        mark = state.marks[row.source],
        onClick = { actions.playTrack(row) },
        onMore = { actions.more(row) },
        onAdd = { actions.addTo(row) },
    )
}

/**
 * One title of the answer.
 *
 * Not `TrackRowView`: that row is a FIXED 56 dp, and at the 200 % font scale its
 * two lines overlap (seen in this lot's own screenshot). This one grows, keeps
 * the 44 dp sleeve and the 56 dp minimum, and marks a row of any source but the
 * main one: `YT`, or an icon that says « Source : … » (`Core::source_marks`).
 */
@Composable
private fun SearchTrackRow(
    row: TrackRow,
    mark: SourceMark?,
    onClick: () -> Unit,
    onMore: () -> Unit,
    onAdd: () -> Unit,
) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            // The sleeve stands under the section's title; only the press reaches past it.
            .nzBleed(NzSpacing.s)
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(NzRadius.chip))
            // The menu opens on a long press, as the web's row on a phone.
            .combinedClickable(
                role = Role.Button,
                onClick = onClick,
                onLongClick = onMore,
                onLongClickLabel = "Plus d'actions pour ${row.title}",
            )
            .padding(horizontal = NzSpacing.s, vertical = NzSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        val playing = nzIsPlaying(row.key)
        NzRowSleeve(row = row, playing = playing)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            NzRowTitle(row = row, playing = playing)
            // The source's mark rides the ARTIST line, where a narrow row hides
            // the quality cell (`webapp.md`: `.qinline`) — a trailing cell squeezed
            // the title to « Titr… » at 200 % (this lot's own screenshot).
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            ) {
                fr.neezer.mobile.designsystem.NzArtistLine(
                    row = row,
                    style = Sillon.type.rowSub,
                    color = colors.dim,
                    modifier = Modifier.weight(1f, fill = false),
                )
                when {
                    mark == null -> Unit
                    mark.label.isNotEmpty() -> Text(
                        text = mark.label,
                        style = Sillon.type.mono,
                        color = colors.dim,
                        modifier = Modifier.semantics { contentDescription = mark.words },
                    )
                    else -> Icon(
                        glyph = if (row.source == "upload" || row.source == "local") NzGlyph.CloudOff else NzGlyph.Music,
                        size = 13.dp,
                        tint = colors.dim,
                        contentDescription = mark.words,
                    )
                }
            }
        }
        // The web's row on a phone (`TrackRow.svelte`'s `.acts`, `row-reverse`
        // under 640 px): the heart, then « + »; the duration and ⋮ are hidden.
        RowHeart(row)
        RowAdd(row, onAdd)
    }
}

@Composable
private fun TopCard(top: TopResult, actions: SearchActions, busy: Boolean = false) {
    val colors = Sillon.colors
    val row = top.row
    val round = top.kind == EntityKind.ARTIST
    NzCard(
        onClick = { if (row.kind == EntityKind.SHOW) actions.openShow(row) else actions.openEntity(row.kind, row.id) },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
        ) {
            if (round) {
                Avatar(name = row.title, sizeDp = 64.dp, url = row.cover)
            } else {
                CoverImage(url = row.cover, sizeDp = 64.dp, seed = row.id, art = artOf(row.kind))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs)) {
                Text(
                    text = row.title,
                    style = Sillon.type.titleSmall,
                    color = colors.tx,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (round) "Artiste" else "Podcast",
                    style = Sillon.type.mono,
                    color = colors.dim,
                )
            }
            NzIconButton(
                // `.add.spin`: the « + » turns while the subscribe is in flight.
                glyph = if (round) NzGlyph.Play else if (busy) NzGlyph.Refresh else NzGlyph.Plus,
                contentDescription = if (round) "Lire" else "S'abonner",
                onClick = { if (!busy) actions.playTop(top) },
                selected = true,
            )
        }
    }
}

@Composable
private fun ShelfView(block: SearchBlock.Shelf, answer: SearchAnswer?, actions: SearchActions) {
    val rows = answer?.let { entitiesOf(it, block.section) }.orEmpty()
    if (rows.isEmpty()) return
    if (block.grid) {
        EntityGrid(rows, actions)
    } else {
        Row(
            modifier = Modifier.nzSideScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            rows.forEach { row -> EntityCard(row, actions, Modifier.width(132.dp), 104.dp) }
        }
    }
}

/** A two-column grid: the phone's answer to the SPA's `grid` class. */
@Composable
private fun EntityGrid(rows: List<SearchEntity>, actions: SearchActions) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val columns = if (maxWidth >= 520.dp) 3 else 2
        val gap = NzSpacing.s
        val width = (maxWidth - gap * (columns - 1)) / columns
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            rows.chunked(columns).forEach { line ->
                Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                    val image = (width - NzSpacing.s * 2).coerceAtLeast(64.dp)
                    line.forEach { row -> EntityCard(row, actions, Modifier.width(width), image) }
                    repeat(columns - line.size) { Spacer(Modifier.width(width)) }
                }
            }
        }
    }
}

@Composable
private fun EntityCard(
    row: SearchEntity,
    actions: SearchActions,
    modifier: Modifier,
    imageDp: Dp,
) {
    val colors = Sillon.colors
    val show = row.kind == EntityKind.SHOW
    Column(
        modifier = modifier
            .nzGlass(RoundedCornerShape(NzRadius.card), NzGlassTier.Card)
            .clip(RoundedCornerShape(NzRadius.card))
            .combinedClickable(
                role = Role.Button,
                // A show's long press is `buildPodcastMenu`: « S'abonner et
                // ouvrir » / « S'abonner » (kept for later, the results stay).
                onLongClick = { actions.entityMenu(row) },
                onLongClickLabel = "Actions",
            ) {
                if (show) actions.openShow(row) else actions.openEntity(row.kind, row.id)
            }
            .padding(NzSpacing.s),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        Box {
            if (row.kind == EntityKind.ARTIST) {
                Avatar(name = row.title, sizeDp = imageDp, url = row.cover)
            } else {
                CoverImage(url = row.cover, sizeDp = imageDp, seed = row.id, art = artOf(row.kind))
            }
            // `Card.svelte .play`: a finger has no hover, so it is simply there.
            if (!show) {
                EntityPlayButton(
                    kind = kindName(row.kind),
                    id = row.id,
                    title = row.title,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp),
                    sleeve = imageDp,
                )
            }
        }
        Text(
            text = row.title,
            style = Sillon.type.body,
            color = colors.tx,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = if (row.subtitle.isNotEmpty()) {
                row.subtitle
            } else if (row.kind == EntityKind.SHOW) {
                "Podcast"
            } else {
                ""
            },
            style = Sillon.type.bodySmall,
            color = colors.dim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun FallbackLine(status: FallbackStatus, actions: SearchActions) {
    val colors = Sillon.colors
    when (status) {
        is FallbackStatus.Waiting -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Icon(glyph = NzGlyph.Search, size = 14.dp, tint = colors.dim)
            Text(
                text = "Recherche sur ${status.name}…",
                style = Sillon.type.bodySmall,
                color = colors.dim,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        is FallbackStatus.NothingMore -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Icon(glyph = NzGlyph.Search, size = 14.dp, tint = colors.dim)
            Text(
                text = "Rien de plus sur ${status.name} pour « ${status.term} ».",
                style = Sillon.type.bodySmall,
                color = colors.dim,
            )
        }
        is FallbackStatus.Failed -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Text(
                text = sentenceOf(status.failure, status.name),
                style = Sillon.type.bodySmall,
                color = colors.dim,
                modifier = Modifier
                    .weight(1f)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (status.failure != SearchFallback.OFFLINE && status.failure != SearchFallback.GONE) {
                NzButton(
                    text = "Réessayer",
                    onClick = { actions.retryFallback() },
                    kind = NzButtonKind.Secondary,
                    glyph = NzGlyph.Refresh,
                )
            }
        }
    }
}

/**
 * « Chercher plus largement sur YouTube » (`Search.svelte`'s `.widebtn`: the
 * search glyph, a quiet button): full width on a phone (44 dp+, `NzButton`'s own
 * sleeve), its label saying it works while the one request runs (the web's
 * « Recherche sur YouTube… » status).
 */
@Composable
private fun WideButton(block: SearchBlock.WideButton, actions: SearchActions) {
    NzButton(
        text = if (block.busy) "Recherche sur ${block.name}…" else "Chercher plus largement sur ${block.name}",
        onClick = { actions.searchWide() },
        kind = NzButtonKind.Secondary,
        glyph = NzGlyph.Search,
        enabled = !block.busy,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = NzSpacing.xs)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/**
 * The wide search's refusal: the fallback's own sentences (`fallbackFailure`),
 * the web's « La recherche élargie sur YouTube a échoué. » for anything else,
 * and « Réessayer ».
 */
@Composable
private fun WideFailedLine(block: SearchBlock.WideFailed, actions: SearchActions) {
    val failure = block.failure
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Text(
            text = if (failure == SearchFallback.FAILED) {
                "La recherche élargie sur ${block.name} a échoué."
            } else {
                sentenceOf(failure, block.name)
            },
            style = Sillon.type.bodySmall,
            color = Sillon.colors.dim,
            modifier = Modifier
                .weight(1f)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (failure != SearchFallback.OFFLINE) {
            NzButton(
                text = "Réessayer",
                onClick = { actions.searchWide() },
                kind = NzButtonKind.Secondary,
                glyph = NzGlyph.Refresh,
            )
        }
    }
}

/** The SPA's three sentences for a refused fallback, plus the offline one. */
private fun sentenceOf(failure: SearchFallback, name: String): String = when (failure) {
    SearchFallback.DENIED -> "Tu n'as pas accès à $name sur ce serveur."
    SearchFallback.UNAVAILABLE -> "$name ne répond pas pour le moment."
    SearchFallback.OFFLINE -> "Hors ligne : $name n'a pas été interrogé."
    SearchFallback.GONE -> "Cette vidéo n'est pas disponible."
    SearchFallback.FAILED -> "La recherche sur $name a échoué."
}

@Composable
private fun PassageRow(hit: TranscriptHit, actions: SearchActions) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .clip(RoundedCornerShape(NzRadius.chip))
            .clickable(role = Role.Button) { actions.openPassage(hit) }
            .padding(horizontal = NzSpacing.s, vertical = NzSpacing.s),
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(NzRadius.chip))) {
            CoverImage(url = hit.cover, sizeDp = 36.dp, seed = hit.episodeId, art = NzArt.Podcast)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs)) {
            Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                Text(
                    text = nzDuration(hit.startS.toInt()),
                    style = Sillon.type.mono,
                    color = colors.dim,
                )
                Text(
                    text = hit.title,
                    style = Sillon.type.body,
                    color = colors.tx,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // The words that were typed are MARKED, as `TranscriptHits.svelte`
            // paints them (`<mark>`: `--ac` behind `--onac`).
            Text(
                text = buildAnnotatedString {
                    hit.text.forEach { part ->
                        if (part.mark) {
                            withStyle(SpanStyle(background = colors.ac, color = colors.onac)) {
                                append(part.text)
                            }
                        } else {
                            append(part.text)
                        }
                    }
                },
                style = Sillon.type.bodySmall,
                color = colors.dim,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (hit.channel.isNotEmpty()) {
                Text(hit.channel, style = Sillon.type.bodySmall, color = colors.dim, maxLines = 1)
            }
        }
    }
}

/** The SPA's stale sentence, under the list it applies to (rule 3). */
@Composable
private fun StaleNote() {
    Text(
        text = "Hors ligne · version mémorisée",
        style = Sillon.type.label,
        color = Sillon.colors.dim,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/** The kind's name as `playEntity` and the card menu take it. */
internal fun kindName(kind: EntityKind): String = when (kind) {
    EntityKind.ARTIST -> "artist"
    EntityKind.ALBUM -> "album"
    EntityKind.PLAYLIST -> "playlist"
    EntityKind.SHOW -> "show"
}

/** The placeholder's glyph, by what the hit is. */
private fun artOf(kind: EntityKind): NzArt = when (kind) {
    EntityKind.ARTIST -> NzArt.Artist
    EntityKind.ALBUM -> NzArt.Album
    EntityKind.PLAYLIST -> NzArt.Playlist
    EntityKind.SHOW -> NzArt.Podcast
}
