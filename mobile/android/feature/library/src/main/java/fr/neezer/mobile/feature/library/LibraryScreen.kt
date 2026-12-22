package fr.neezer.mobile.feature.library

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.ListWindow
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzChip
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzItemSpecs
import fr.neezer.mobile.designsystem.NzNameKeyboard
import fr.neezer.mobile.designsystem.NzPaneEnter
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzScrollTopOnReselect
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.NzSkeletonKind
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzTabReselect
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.Skeleton
import fr.neezer.mobile.designsystem.nzKeyboardActions
import fr.neezer.mobile.designsystem.nzPaneEnter
import fr.neezer.mobile.designsystem.rememberPaneEnter
import fr.neezer.mobile.feature.offline.DownloadButton
import fr.neezer.mobile.feature.playlist.ArchiveJob
import fr.neezer.mobile.feature.playlist.ExportActions
import fr.neezer.mobile.feature.playlist.ExportSheet
import fr.neezer.mobile.feature.playlist.ExportUi
import fr.neezer.mobile.feature.trackactions.ListContext
import fr.neezer.mobile.feature.trackactions.NzPlayAllButton
import uniffi.nz_ffi.LibraryAlbum
import uniffi.nz_ffi.LibraryArtist
import uniffi.nz_ffi.TrackRow

/**
 * What the library screen may ask (lot MB8). One value per door, so the screen is
 * a pure function of [LibraryModel.State] and a render or a preview passes
 * no-ops.
 */
class LibraryActions(
    /** A card's long press: `Card.svelte#menu`, the cards' ONE menu. */
    val entityMenu: (fr.neezer.mobile.feature.trackactions.EntityTarget) -> Unit = {},
    val selectLeaf: (LibraryLeaf) -> Unit = {},
    val retry: () -> Unit = {},
    val filterFavorites: (String) -> Unit = {},
    val sortFavorites: (FavoriteSort) -> Unit = {},
    val reverseFavorites: () -> Unit = {},
    /** « Téléchargés » / « Mes fichiers »: `TrackBrowser`'s search, sort and order. */
    val filterLeaf: (LibraryLeaf, String) -> Unit = { _, _ -> },
    val sortLeaf: (LibraryLeaf, FavoriteSort) -> Unit = { _, _ -> },
    val reverseLeaf: (LibraryLeaf) -> Unit = {},
    val playLeaf: (LibraryLeaf) -> Unit = {},
    val shuffleFavorites: () -> Unit = {},
    /** « Mélanger » on the files and downloads leaves: the whole list, shuffled once. */
    val shuffleLeaf: (LibraryLeaf) -> Unit = {},
    /** « Exporter » of the favourites: the export sheet on `favorites:me` (`Library.svelte`). */
    val openExport: () -> Unit = {},
    /** « Télécharger la liste » of the favourites: the server archives it. */
    val archiveFavorites: () -> Unit = {},
    val playFrom: (TrackRow) -> Unit = {},
    val queueNext: (TrackRow) -> Unit = {},
    val more: (TrackRow) -> Unit = {},
    /** The « + » of a row: the playlist picker at once (`TrackRow.svelte`'s `.add`). */
    val add: ((TrackRow) -> Unit)? = null,
    /** The heart of a row: like / unlike in one tap (`TrackRow.svelte`'s `.fav`). */
    val like: ((TrackRow) -> Unit)? = null,
    val filterArtists: (String) -> Unit = {},
    val filterAlbums: (String) -> Unit = {},
    val sortArtists: (ArtistSort) -> Unit = {},
    val openArtist: (String) -> Unit = {},
    val openAlbum: (String) -> Unit = {},
    val filterPlaylists: (String) -> Unit = {},
    val toggleSection: (String) -> Unit = {},
    val openFolderSheet: (String?, String) -> Unit = { _, _ -> },
    val editFolderTitle: (String) -> Unit = {},
    val closeFolderSheet: () -> Unit = {},
    val submitFolderSheet: () -> Unit = {},
    val deleteFolder: (String) -> Unit = {},
    val moveFolder: (String, Int) -> Unit = { _, _ -> },
    val organize: () -> Unit = {},
    val closeOrganizer: () -> Unit = {},
    val pickContainer: (String) -> Unit = {},
    val organizeMove: (Int, Int) -> Unit = { _, _ -> },
    val openMove: (String) -> Unit = {},
    val filterMoveTargets: (String) -> Unit = {},
    val movePlaylist: (String?) -> Unit = {},
    val closeMoveSheet: () -> Unit = {},
    val openPlaylist: (String) -> Unit = {},
    val openSearch: () -> Unit = {},
    /** L'icône de lien de l'en-tête (`routes/Library.svelte:611`). */
    val openImport: () -> Unit = {},
    /** « Nouvelle playlist » de la feuille d'ajout. */
    val newPlaylist: (String) -> Unit = {},
    /** « Nouvelle playlist ici » du ⋯ d'un dossier : (dossier, nom). */
    val newPlaylistIn: (String, String) -> Unit = { _, _ -> },
    /** « Importer des fichiers audio » (the picker); `null` hides it. */
    val importFiles: (() -> Unit)? = null,
    /** « Synchroniser depuis Deezer » (an administrator's); `null` hides it. */
    val syncDeezer: (() -> Unit)? = null,
    val removeDislike: (TrackRow) -> Unit = {},
    /** « Indisponibles »: tick, delete, replace (`UnavailableList.svelte`). */
    val dead: DeadActions = DeadActions(),
    /**
     * The history leaf's rows, as items of the library's own list
     * ([rememberHistoryItems]) — never a `HistoryScreen`, whose `LazyColumn` would
     * be nested in this one and crash on an unbounded height.
     */
    val historyItems: @Composable () -> (LazyListScope.() -> Unit) = { {} },
)

/**
 * Bibliothèque — lot MB8.
 *
 * The SPA's screen in the phone's shell: a head (title, counters, search, the
 * import link and the add action), a strip of leaves, the leaf's own tools, then
 * ONE leaf. The structures follow `routes/Library.svelte`:
 *
 * - the « Titres » table is windowed over the core's handle (`ListHandle` →
 *   `ListWindow`), its search and sort go through `appcore`'s own fold, and
 *   « Tout lire » / « Mélanger » hand the whole list to the player;
 * - the grids (artists, albums, playlists) are laid out in rows of cards and
 *   composed lazily, so a 2 000-playlist library costs nothing until it is read;
 * - the « Playlists » sections are the core's (`groupPlaylists` +
 *   `buildSections`), each foldable, and « Organiser » swaps them for the ordered
 *   rows the SPA's organiser has;
 * - every list has its empty state (`webapp.md` §6), and a failure is its cause
 *   with « Réessayer », never a spinner.
 *
 * `playingKey` is MB11's: the shell feeds it so the playing row is highlighted;
 * it is null today (the parameter exists, as on MB7's pages).
 */
@Composable
fun LibraryScreen(
    state: LibraryModel.State,
    actions: LibraryActions,
    modifier: Modifier = Modifier,
    playingKey: String? = null,
    /** The world chosen above the leaves (`LibraryNav.svelte`'s segmented control). */
    world: LibraryWorld = LibraryWorld.Music,
    onWorld: (LibraryWorld) -> Unit = {},
    /** The podcasts world's page; `null` hides the selector (a build without it). */
    podcasts: (@Composable () -> Unit)? = null,
    /** The favourites' export sheet, open (`ExportFlow.kt`'s state) or `null`. */
    export: ExportUi? = null,
    exportActions: ExportActions = ExportActions(),
    /** The process's running audio export (`ArchiveExport.kt`), for the sheet's Audio tab. */
    archive: ArchiveJob? = null,
    /** The « + » menu's long actions running (`LibraryImports`), said under the head. */
    imports: LibraryImports.State = LibraryImports.State(),
) {
    val colors = Sillon.colors
    val listState = rememberLazyListState()
    // Biblio tapped again while shown: back to the top (`NzTabReselect`, the web's `lib/retap.js`).
    NzScrollTopOnReselect(NzTabReselect.LIBRARY, listState)
    var sectionMenu by remember { mutableStateOf<SectionView?>(null) }
    var addMenu by remember { mutableStateOf(false) }
    var newPlaylistSheet by remember { mutableStateOf(false) }
    // The folder « Nouvelle playlist ici » creates in; `null` is the root.
    var newPlaylistFolder by remember { mutableStateOf<String?>(null) }
    // The leaf whose sort sheet is open: the favourites', or a `TrackBrowser` leaf's.
    var sortSheet by remember { mutableStateOf<LibraryLeaf?>(null) }
    val openSectionMenu: (SectionView) -> Unit = { sectionMenu = it }

    // A leaf is a new pane: land at its top, as the SPA's panel does.
    LaunchedEffect(state.leaf) { listState.scrollToItem(0) }

    // Un nouvel ordre est un nouveau haut de liste : on ne laisse pas la personne
    // au milieu d'une liste qui vient de changer sous ses yeux (Apple/Spotify).
    LaunchedEffect(state.favoriteSort, state.favoriteDescending) {
        if (state.leaf == LibraryLeaf.Favorites) listState.scrollToItem(0)
    }
    val leafTools = state.toolsOf(state.leaf)
    LaunchedEffect(state.leaf, leafTools.sort, leafTools.descending) {
        if (state.leaf == LibraryLeaf.Local || state.leaf == LibraryLeaf.Downloaded) listState.scrollToItem(0)
    }

    val favoritesRows = state.favoriteRows
    val favoritesWindow = if (favoritesRows != null) windowFor(favoritesRows) else null
    val localRows = state.localRows
    val localWindow = if (localRows != null) windowFor(localRows) else null
    val downloadedRows = state.downloadedRows
    val downloadedWindow = if (downloadedRows != null) windowFor(downloadedRows) else null
    val unavailableRows = state.unavailableRows
    val unavailableWindow = if (unavailableRows != null) windowFor(unavailableRows) else null
    val dislikeRows = state.dislikeRows
    val dislikeWindow = if (dislikeRows != null) windowFor(dislikeRows) else null
    val listWindow: ListWindow? = when (state.leaf) {
        LibraryLeaf.Favorites -> favoritesWindow
        LibraryLeaf.Local -> localWindow
        LibraryLeaf.Downloaded -> downloadedWindow
        LibraryLeaf.Unavailable -> unavailableWindow
        LibraryLeaf.Dislikes -> dislikeWindow
        else -> null
    }
    if (listWindow != null) {
        // Items above the first row: head, leaves, tools, plus the import strip, the
        // Musique/Podcasts selector and the unavailable leaf's bar when they are drawn.
        val above = WINDOW_OFFSET +
            (if (imports.busy) 1 else 0) +
            (if (podcasts != null) 1 else 0) +
            (if (state.leaf == LibraryLeaf.Unavailable) 1 else 0)
        // A removal is a new window: its rows are there from its first frame.
        fr.neezer.mobile.designsystem.NzPrimeWindow(listWindow, listState, above)
        ReportWindow(listState, listWindow, above)
    }

    // The leaf's CONTENT is one pane: its key is the leaf AND its phase, so a leaf
    // change and a skeleton → content fade the content in, while the head, the
    // strip of leaves and the leaf's tools stay put (the decision note's D2 — an
    // `AnimatedContent` around the `LazyColumn` would fade the strip with it).
    // The History leaf is `HistoryScreen`'s own pane: it animates its phases itself,
    // and a second fade over it would multiply the two.
    val pane = rememberPaneEnter(state.leaf to libraryPhase(state))
    // Read here, in the composition: `leaf`/`trackRows` run in the LazyColumn's
    // scope, where a `CompositionLocal` cannot be read.
    val specs = Sillon.motion.itemSpecs()
    // The History leaf's items too: its pane and day grouping are composition reads.
    val historyItems = if (state.leaf == LibraryLeaf.History) actions.historyItems() else null

    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .semantics { contentDescription = LIBRARY_MARKER },
    ) {
        val columns = if (maxWidth >= 600.dp) 4 else 2
        if (world == LibraryWorld.Podcasts && podcasts != null) {
            // The podcasts world: the same head and selector, then the shows'
            // own page filling the rest — a column, not the music LazyColumn,
            // because the shows scroll themselves (a lazy list in a lazy list
            // is the crash `docs/agents/mobile.md` records).
            androidx.compose.foundation.layout.Column(Modifier.fillMaxSize().background(fr.neezer.mobile.designsystem.nzPageGround())) {
                LibraryHead(
                    state,
                    busy = imports.busy,
                    onAdd = { addMenu = true },
                    onImport = actions.openImport,
                    onSearch = actions.openSearch,
                )
                androidx.compose.foundation.layout.Spacer(Modifier.height(NzSpacing.s))
                LibraryWorldSelector(world, onWorld)
                PodcastsSubbar()
                Box(Modifier.weight(1f).fillMaxWidth()) { podcasts() }
            }
            return@BoxWithConstraints
        }
        Box(Modifier.fillMaxSize().background(fr.neezer.mobile.designsystem.nzPageGround())) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize().testTag(LIBRARY_LIST_TAG),
                contentPadding = PaddingValues(bottom = NzSpacing.pageBottom),
            ) {
                item(key = "head") {
                    LibraryHead(
                        state,
                        busy = imports.busy,
                        onAdd = { addMenu = true },
                        onImport = actions.openImport,
                        onSearch = actions.openSearch,
                    )
                }
                if (imports.busy) {
                    item(key = "imports") { ImportStrip(imports) }
                }
                if (podcasts != null) {
                    item(key = "worlds") {
                        androidx.compose.foundation.layout.Column {
                            androidx.compose.foundation.layout.Spacer(Modifier.height(NzSpacing.s))
                            LibraryWorldSelector(world, onWorld)
                        }
                    }
                }
                item(key = "leaves") { LeafBar(state, actions.selectLeaf) }
                item(key = "tools") {
                    LeafTools(state, actions, openSort = { sortSheet = state.leaf })
                }
                when (state.leaf) {
                    LibraryLeaf.History -> historyItems?.invoke(this)
                    else -> leaf(state, actions, columns, playingKey, listWindow, openSectionMenu, pane, specs) {
                        newPlaylistSheet = true
                    }
                }
            }

            // The overlays live above the page, as the SPA's sheets do.
            val sheet = state.folderSheet
            if (sheet != null) {
                FolderSheetView(sheet, actions)
            }
            val target = state.moveTarget
            if (target != null) {
                MoveSheetView(state, target, actions)
            }
            val menu = sectionMenu
            if (menu != null) {
                SectionSheet(
                    section = menu,
                    state = state,
                    onDismiss = { sectionMenu = null },
                    actions = actions,
                    onNewPlaylistHere = { folderId ->
                        newPlaylistFolder = folderId
                        newPlaylistSheet = true
                    },
                )
            }
            if (addMenu) {
                AddSheet(
                    onDismiss = { addMenu = false },
                    onNewFolder = { addMenu = false; actions.openFolderSheet(null, "") },
                    onOrganize = { addMenu = false; actions.organize() },
                    onNewPlaylist = { addMenu = false; newPlaylistFolder = null; newPlaylistSheet = true },
                    onImport = { addMenu = false; actions.openImport() },
                    canFolders = state.foldersSupported != false,
                    onImportFiles = actions.importFiles?.let { pick -> { addMenu = false; pick() } },
                    onSyncDeezer = actions.syncDeezer?.let { sync -> { addMenu = false; sync() } },
                )
            }
            if (newPlaylistSheet) {
                NewPlaylistSheet(
                    onDismiss = { newPlaylistSheet = false; newPlaylistFolder = null },
                    onCreate = { name ->
                        val folder = newPlaylistFolder
                        newPlaylistSheet = false
                        newPlaylistFolder = null
                        if (folder != null) actions.newPlaylistIn(folder, name) else actions.newPlaylist(name)
                    },
                )
            }
            when (val sorting = sortSheet) {
                null -> Unit
                LibraryLeaf.Favorites -> SortSheet(
                    sort = state.favoriteSort,
                    descending = state.favoriteDescending,
                    onPick = { sort -> actions.sortFavorites(sort); sortSheet = null },
                    onReverse = actions.reverseFavorites,
                    onDismiss = { sortSheet = null },
                )
                else -> {
                    val tools = state.toolsOf(sorting)
                    SortSheet(
                        sort = tools.sort,
                        descending = tools.descending,
                        onPick = { sort -> actions.sortLeaf(sorting, sort); sortSheet = null },
                        onReverse = { actions.reverseLeaf(sorting) },
                        onDismiss = { sortSheet = null },
                        title = "Trier ${sortSubject(sorting)}",
                    )
                }
            }
            if (export != null) {
                ExportSheet(export = export, actions = exportActions, archive = archive)
            }
        }
    }
}

/**
 * The page's own scrolling list, for the device test: the strip of leaves and the
 * sort chips scroll sideways, so `hasScrollAction()` alone names three nodes.
 * A test tag is invisible to TalkBack (unlike a content description).
 */
const val LIBRARY_LIST_TAG = "library-list"

/** The favourites' action row (« Tout lire » … « Télécharger la liste »), for D2b's geometry. */
const val FAVORITES_ACTIONS_TAG = "favorites-actions"

/** The favourites' offline set (`nz-core/src/offline/sets.rs` resolves it). */
const val FAVORITES_DOWNLOAD_CONTEXT = "favorites:me"

/** The head's column, for S2's page-margin assertion (the title sits centred in
 * a 48 dp icon row, so its own top is not the page's margin). */
const val LIBRARY_HEAD_TAG = "library-head"

/** The strip of leaves: X4 asserts a leaf change never re-lays it out (± 0 dp). */
const val LIBRARY_LEAVES_TAG = "library-leaves"

/** The three lazily-composed items above a windowed list's first row. */
private const val WINDOW_OFFSET = 3

/**
 * What a leaf is drawing: its data arrived, its read failed, it has nothing to
 * show, or nothing yet. It is the phase of the leaf's PANE (the entrance its
 * content plays when the leaf or the phase changes), computed OUTSIDE the
 * `LazyColumn` from the same fields the branches below test — a second field
 * would be a second truth.
 */
private enum class LibraryPhase { Loading, Failed, Empty, Content }

private fun libraryPhase(state: LibraryModel.State): LibraryPhase = when (state.leaf) {
    LibraryLeaf.Favorites -> libraryPhase(state.favoriteRows, state.failure, state.favoriteRows?.len() == 0)
    LibraryLeaf.Artists -> libraryPhase(
        (state.artists as? ScreenState.Ready)?.data,
        state.failure,
        state.shownArtists.isEmpty(),
    )
    LibraryLeaf.Albums -> libraryPhase(
        (state.albums as? ScreenState.Ready)?.data,
        state.failure,
        state.albumRows.isEmpty(),
    )
    LibraryLeaf.Playlists -> {
        val tree = state.treeData
        libraryPhase(tree, state.failure, tree != null && tree.playlists.isEmpty() && tree.folders.isEmpty())
    }
    LibraryLeaf.Local -> libraryPhase(state.localRows, state.failure, state.localRows?.len() == 0)
    LibraryLeaf.Downloaded -> libraryPhase(state.downloadedRows, state.failure, state.downloadedRows?.len() == 0)
    LibraryLeaf.Unavailable -> libraryPhase(state.unavailableRows, state.failure, state.unavailableRows?.len() == 0)
    LibraryLeaf.Dislikes -> libraryPhase(state.dislikeRows, state.failure, state.dislikeRows?.len() == 0)
    // `HistoryScreen` owns this leaf's phases and its own pane; the library's is
    // settled here so a leaf change into or out of it plays exactly one fade.
    LibraryLeaf.History -> LibraryPhase.Content
}

private fun libraryPhase(data: Any?, failure: ScreenState.Failed?, empty: Boolean): LibraryPhase = when {
    failure != null && data == null -> LibraryPhase.Failed
    data == null -> LibraryPhase.Loading
    empty -> LibraryPhase.Empty
    else -> LibraryPhase.Content
}

/** The head: the page's title, the counters, search and the one add action. */
@Composable
private fun LibraryHead(
    state: LibraryModel.State,
    busy: Boolean = false,
    onAdd: () -> Unit,
    onImport: () -> Unit,
    onSearch: () -> Unit,
) {
    val colors = Sillon.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = NzSpacing.pageX, end = NzSpacing.pageX, top = NzSpacing.pageY)
            .testTag(LIBRARY_HEAD_TAG),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "Bibliothèque",
                style = Sillon.type.displaySmall,
                color = colors.tx,
                modifier = Modifier.weight(1f),
            )
            NzIconButton(
                glyph = NzGlyph.Search,
                contentDescription = "Explorer",
                onClick = onSearch,
            )
            NzIconButton(
                glyph = NzGlyph.Link,
                contentDescription = "Importer une playlist partagée",
                onClick = onImport,
                outlined = true,
            )
            // `disabled={uploading || $syncing}`: the strip below says why.
            NzIconButton(
                glyph = NzGlyph.Plus,
                contentDescription = "Ajouter à la bibliothèque",
                onClick = onAdd,
                enabled = !busy,
                outlined = true,
            )
        }
        if (state.counts.isNotEmpty()) {
            Text(
                text = state.counts,
                style = Sillon.type.mono,
                color = colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * The strip of leaves, on one line (`LibraryNav.svelte`'s leaf row).
 *
 * A leaf deeper in the strip is scrolled back into view when it is chosen — the
 * SPA's `revealSelected` — so the ACTIVE leaf is never the one cut off at the
 * edge (measured at 360 dp: « Playlists » sat entirely off-screen otherwise).
 */
@Composable
private fun LeafBar(state: LibraryModel.State, onPick: (LibraryLeaf) -> Unit) {
    val leaves = LibraryLeaf.entries
    val strip = rememberLazyListState()
    LaunchedEffect(state.leaf) {
        val index = leaves.indexOf(state.leaf)
        if (index >= 0) strip.animateScrollToItem(index)
    }
    val colors = Sillon.colors
    // The web's sub-tabs (`LibraryNav.svelte`'s `.subtab`): words, not pills —
    // 46 dp, 14 sp/600, `--dim` turning `--tx` when chosen, a 2 dp `--ac-text`
    // line under the chosen one, a hairline under the whole strip.
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = NzSpacing.s)
            // The web's 12 px between the strip and the tools under it.
            .padding(bottom = 12.dp)
            .drawBehind {
                val y = size.height - 0.5.dp.toPx()
                drawLine(colors.ln, androidx.compose.ui.geometry.Offset(0f, y), androidx.compose.ui.geometry.Offset(size.width, y), 1.dp.toPx())
            },
    ) {
        androidx.compose.foundation.lazy.LazyRow(
            state = strip,
            modifier = Modifier.fillMaxWidth().testTag(LIBRARY_LEAVES_TAG),
            contentPadding = PaddingValues(horizontal = NzSpacing.pageX - 12.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items(leaves.size) { index ->
                val leaf = leaves[index]
                val on = state.leaf == leaf
                Box(
                    modifier = Modifier
                        .height(46.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(role = Role.Tab) { onPick(leaf) }
                        .semantics { selected = on }
                        .drawBehind {
                            if (on) {
                                val inset = 12.dp.toPx()
                                val y = size.height - 1.dp.toPx()
                                drawLine(
                                    colors.acText,
                                    androidx.compose.ui.geometry.Offset(inset, y),
                                    androidx.compose.ui.geometry.Offset(size.width - inset, y),
                                    2.dp.toPx(),
                                    cap = androidx.compose.ui.graphics.StrokeCap.Round,
                                )
                            }
                        }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = leaf.label,
                        style = Sillon.type.label.copy(fontSize = 14.sp),
                        color = if (on) colors.tx else colors.dim,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * `TrackBrowser.svelte`'s toolbar on a list `Library.svelte` draws through it
 * (« Téléchargés », « Mes fichiers », `downloadable={false}`): the search box,
 * then the sort door the favourites already use (one sheet for the order and
 * its direction). No « Télécharger la liste »: these titles are already there.
 */
@Composable
private fun BrowserTools(
    leaf: LibraryLeaf,
    state: LibraryModel.State,
    actions: LibraryActions,
    openSort: () -> Unit,
) {
    val tools = state.toolsOf(leaf)
    NzSearchField(
        value = tools.filter,
        onValueChange = { actions.filterLeaf(leaf, it) },
        placeholder = "Rechercher dans cette liste…",
        label = "Filtrer dans cette liste",
    )
    SortDoor(
        sort = tools.sort,
        descending = tools.descending,
        onClick = openSort,
        subject = sortSubject(leaf),
    )
}

/** What a sort door and its sheet name: « Trier les téléchargements ». */
internal fun sortSubject(leaf: LibraryLeaf): String = when (leaf) {
    LibraryLeaf.Downloaded -> "les téléchargements"
    LibraryLeaf.Local -> "mes fichiers"
    else -> "les favoris"
}

/** The toolbar of the leaf on screen: its tools, and its stale note. */
@Composable
private fun LeafTools(
    state: LibraryModel.State,
    actions: LibraryActions,
    openSort: () -> Unit,
) {
    val colors = Sillon.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = NzSpacing.pageX),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        if (state.stale) LibraryStaleNote()
        when (state.leaf) {
            LibraryLeaf.Favorites -> if (state.favoriteRows != null) {
                // `Library.svelte`'s `.bar-actions` plus its download: the web wraps
                // them, and so does this row — four labelled pills do not fit 320 dp
                // on one line, and a row that scrolled sideways cut the last one at
                // the screen's edge (the playlist's own `ActionLine` measured it).
                FlowRow(
                    modifier = Modifier.fillMaxWidth().testTag(FAVORITES_ACTIONS_TAG),
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                    verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    // « Pause » while the favourites play (`LibraryModel.playAll`
                    // queues them under `favorites`/`favorites`).
                    NzPlayAllButton(
                        context = ListContext(LibraryModel.CONTEXT_FAVORITES, LibraryModel.CONTEXT_FAVORITES),
                        onPlay = { actions.playLeaf(LibraryLeaf.Favorites) },
                        label = "Tout lire",
                    )
                    NzButton(
                        text = "Mélanger",
                        onClick = actions.shuffleFavorites,
                        glyph = NzGlyph.Shuffle,
                        kind = NzButtonKind.Ghost,
                    )
                    NzButton(
                        text = "Exporter",
                        onClick = actions.openExport,
                        glyph = NzGlyph.Upload,
                        kind = NzButtonKind.Ghost,
                    )
                    // MB15's own control on the favourites' set: queued at once
                    // (optimistic), « 12 / 200 » while it runs, « Téléchargé »,
                    // « Réessayer » with the cause — on the offline worker, never
                    // in front of what plays (rule 1).
                    DownloadButton(context = FAVORITES_DOWNLOAD_CONTEXT, label = "Télécharger")
                }
                NzSearchField(
                    value = state.favoriteFilter,
                    onValueChange = actions.filterFavorites,
                    placeholder = "Rechercher dans cette liste…",
                    label = "Filtrer dans cette liste",
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                ) {
                    Box(Modifier.weight(1f)) {
                        SortDoor(
                            sort = state.favoriteSort,
                            descending = state.favoriteDescending,
                            onClick = openSort,
                        )
                    }
                    // The playlist's own archive button (`.tb:disabled`, a fast fade).
                    val dim by androidx.compose.animation.core.animateFloatAsState(
                        targetValue = if (state.archiving) 0.5f else 1f,
                        animationSpec = Sillon.motion.tween(fr.neezer.mobile.designsystem.NzDur.Fast),
                        label = "favorites-archive-busy",
                    )
                    NzIconButton(
                        glyph = NzGlyph.Download,
                        contentDescription = "Télécharger la liste",
                        outlined = true,
                        enabled = !state.archiving,
                        onClick = actions.archiveFavorites,
                        modifier = Modifier.alpha(dim),
                    )
                }
            }
            LibraryLeaf.Artists -> {
                NzSearchField(
                    value = state.artistQuery,
                    onValueChange = actions.filterArtists,
                    placeholder = "Rechercher un artiste…",
                    label = "Rechercher un artiste",
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                ) {
                    ArtistSort.entries.forEach { sort ->
                        NzChip(
                            text = sort.label,
                            selected = state.artistSort == sort,
                            onClick = { actions.sortArtists(sort) },
                        )
                    }
                }
                // The web's `.count` (« 12 artistes »): the followed list, not the search.
                if (state.artistRows.isNotEmpty()) MonoLine(plural(state.artistRows.size, "artiste", "artistes"))
            }
            LibraryLeaf.Albums -> if (state.albumRows.isNotEmpty()) {
                // `Library.svelte`'s albums `.tools`: the search and the count.
                NzSearchField(
                    value = state.albumQuery,
                    onValueChange = actions.filterAlbums,
                    placeholder = "Rechercher un album…",
                    label = "Rechercher un album",
                )
                MonoLine(plural(state.albumRows.size, "album", "albums"))
            }
            LibraryLeaf.Playlists -> {
                if (!state.organizing) {
                    NzSearchField(
                        value = state.playlistQuery,
                        onValueChange = actions.filterPlaylists,
                        placeholder = "Rechercher dans mes playlists…",
                        label = "Rechercher une playlist",
                    )
                }
            }
            LibraryLeaf.Local -> if (state.localRows != null) {
                // `{#if !local.length}` draws the empty state alone: « Tout lire »
                // over « 0 fichier » played nothing. The count is the list's, not
                // the search's (`{local.length} fichiers`).
                val count = state.totalOf(LibraryLeaf.Local)
                if (count > 0) {
                    // « Tout lire », « Mélanger » and the count wrap, as the
                    // favourites' row does: three items do not fit 320 dp on one line.
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        NzPlayAllButton(
                            context = ListContext(LibraryModel.CONTEXT_LOCAL, LibraryModel.CONTEXT_LOCAL),
                            onPlay = { actions.playLeaf(LibraryLeaf.Local) },
                            label = "Tout lire",
                        )
                        NzButton(
                            text = "Mélanger",
                            onClick = { actions.shuffleLeaf(LibraryLeaf.Local) },
                            glyph = NzGlyph.Shuffle,
                            kind = NzButtonKind.Ghost,
                        )
                        MonoLine(plural(count, "fichier", "fichiers"))
                    }
                }
                state.usage?.let { usage -> QuotaBar(usage) }
                if (count > 0) BrowserTools(LibraryLeaf.Local, state, actions, openSort)
            }
            LibraryLeaf.Downloaded -> {
                val count = state.totalOf(LibraryLeaf.Downloaded)
                if (count > 0) {
                    // « Tout lire », « Mélanger » and the count wrap, as the
                    // favourites' row does: three items do not fit 320 dp on one line.
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        NzPlayAllButton(
                            context = ListContext(LibraryModel.CONTEXT_DOWNLOADS, LibraryModel.CONTEXT_DOWNLOADS),
                            onPlay = { actions.playLeaf(LibraryLeaf.Downloaded) },
                            label = "Tout lire",
                        )
                        NzButton(
                            text = "Mélanger",
                            onClick = { actions.shuffleLeaf(LibraryLeaf.Downloaded) },
                            glyph = NzGlyph.Shuffle,
                            kind = NzButtonKind.Ghost,
                        )
                        MonoLine("${plural(count, "titre", "titres")} · hors-ligne")
                    }
                    BrowserTools(LibraryLeaf.Downloaded, state, actions, openSort)
                }
            }
            LibraryLeaf.Unavailable, LibraryLeaf.Dislikes, LibraryLeaf.History -> Unit
        }
        Spacer(Modifier.height(NzSpacing.xxs))
    }
}

/** One leaf's content, as the `LazyColumn`'s items. */
private fun LazyListScope.leaf(
    state: LibraryModel.State,
    actions: LibraryActions,
    columns: Int,
    playingKey: String?,
    window: ListWindow?,
    onSectionMenu: (SectionView) -> Unit,
    pane: NzPaneEnter,
    specs: NzItemSpecs,
    onNewPlaylist: () -> Unit,
) {
    val side = Modifier.nzPaneEnter(pane).padding(horizontal = NzSpacing.pageX)
    when (state.leaf) {
        LibraryLeaf.Favorites -> {
            val failure = state.failure
            val rows = state.favoriteRows
            when {
                failure != null && rows == null -> item(key = "fail") {
                    LoadFailed(
                        cause = failure.cause,
                        onRetry = actions.retry,
                        title = "Tes favoris n'ont pas pu se charger",
                        modifier = side,
                    )
                }
                rows == null -> item(key = "skeleton") {
                    Skeleton(kind = NzSkeletonKind.List, count = 8, modifier = side)
                }
                rows.len() == 0 && state.favoriteFilter.isNotBlank() -> item(key = "none") {
                    Text(
                        text = "Aucun titre ne correspond à « ${state.favoriteFilter} ».",
                        style = Sillon.type.bodySmall,
                        color = Sillon.colors.dim,
                        modifier = side,
                    )
                }
                rows.len() == 0 -> item(key = "empty") {
                    EmptyState(
                        title = "Rien ici pour l'instant",
                        glyph = NzGlyph.Heart,
                        actionLabel = "Explorer",
                        onAction = actions.openSearch,
                        modifier = side,
                        framed = true,
                        actionGlyph = NzGlyph.Search,
                    )
                }
                window != null -> trackRows(
                    window = window,
                    playingKey = playingKey,
                    onPlay = actions.playFrom,
                    onMore = actions.more,
                    onQueue = actions.queueNext,
                    pane = pane,
                    specs = specs,
                    onAdd = actions.add,
                    onLike = actions.like,
                    likedOverride = state.likedOverride,
                    // `<TrackList … numbered headers />` on the web's « Titres ».
                    numbered = true,
                )
            }
        }
        LibraryLeaf.Artists -> {
            val failure = state.failure
            val loaded = state.artists is ScreenState.Ready
            val artists = state.shownArtists
            when {
                failure != null && !loaded -> item(key = "fail") {
                    LoadFailed(
                        cause = failure.cause,
                        onRetry = actions.retry,
                        title = "Tes artistes n'ont pas pu se charger",
                        modifier = side,
                    )
                }
                !loaded -> item(key = "skeleton") {
                    Skeleton(kind = NzSkeletonKind.Shelf, modifier = side)
                }
                artists.isEmpty() -> item(key = "empty") {
                    EmptyState(
                        title = if (state.artistQuery.isBlank()) {
                            "Aucun artiste suivi"
                        } else {
                            "Aucun artiste ne correspond à « ${state.artistQuery} »"
                        },
                        glyph = NzGlyph.User,
                        actionLabel = if (state.artistQuery.isBlank()) "Explorer" else null,
                        onAction = if (state.artistQuery.isBlank()) actions.openSearch else null,
                        modifier = side,
                        framed = true,
                        actionGlyph = NzGlyph.Search,
                    )
                }
                else -> gridItems(key = "artists", rows = artists, columns = columns, pane = pane) { artist ->
                    ArtistTile(
                        artist = artist,
                        onClick = { actions.openArtist(artist.id) },
                        onMenu = {
                            actions.entityMenu(
                                fr.neezer.mobile.feature.trackactions.EntityTarget(
                                    kind = "artist",
                                    id = artist.id,
                                    title = artist.name,
                                    cover = artist.picture,
                                ),
                            )
                        },
                    )
                }
            }
        }
        LibraryLeaf.Albums -> {
            val failure = state.failure
            val loaded = state.albums is ScreenState.Ready
            val albums = state.shownAlbums
            when {
                failure != null && !loaded -> item(key = "fail") {
                    LoadFailed(
                        cause = failure.cause,
                        onRetry = actions.retry,
                        title = "Tes albums n'ont pas pu se charger",
                        modifier = side,
                    )
                }
                !loaded -> item(key = "skeleton") {
                    Skeleton(kind = NzSkeletonKind.Shelf, modifier = side)
                }
                albums.isEmpty() && state.albumQuery.isNotBlank() -> item(key = "none") {
                    Text(
                        text = "Aucun album ne correspond à « ${state.albumQuery} ».",
                        style = Sillon.type.bodySmall,
                        color = Sillon.colors.dim,
                        modifier = side,
                    )
                }
                albums.isEmpty() -> item(key = "empty") {
                    EmptyState(
                        title = "Aucun album gardé",
                        glyph = NzGlyph.Disc,
                        actionLabel = "Parcourir les albums",
                        onAction = actions.openSearch,
                        modifier = side,
                        framed = true,
                        actionGlyph = NzGlyph.Search,
                    )
                }
                else -> gridItems(key = "albums", rows = albums, columns = columns, pane = pane) { album ->
                    AlbumTile(
                        card = album,
                        onClick = { actions.openAlbum(album.id) },
                        onMenu = {
                            actions.entityMenu(
                                fr.neezer.mobile.feature.trackactions.EntityTarget(
                                    kind = "album",
                                    id = album.id,
                                    title = album.title,
                                    cover = album.cover,
                                    artist = album.artist.ifEmpty { null },
                                ),
                            )
                        },
                    )
                }
            }
        }
        LibraryLeaf.Playlists -> playlists(state, actions, columns, onSectionMenu, pane, onNewPlaylist)
        LibraryLeaf.Local -> {
            val failure = state.failure
            val rows = state.localRows
            when {
                failure != null && rows == null -> item(key = "fail") {
                    LoadFailed(
                        cause = failure.cause,
                        onRetry = actions.retry,
                        title = "Tes fichiers n'ont pas pu se charger",
                        modifier = side,
                    )
                }
                rows == null -> item(key = "skeleton") {
                    Skeleton(kind = NzSkeletonKind.List, count = 6, modifier = side)
                }
                rows.len() == 0 && state.toolsOf(LibraryLeaf.Local).filter.isNotBlank() -> item(key = "none") {
                    Text(
                        text = "Aucun titre ne correspond à « ${state.toolsOf(LibraryLeaf.Local).filter} ».",
                        style = Sillon.type.bodySmall,
                        color = Sillon.colors.dim,
                        modifier = side,
                    )
                }
                rows.len() == 0 -> item(key = "empty") {
                    EmptyState(
                        title = "Aucun fichier à toi",
                        glyph = NzGlyph.Upload,
                        // The web's empty state: « Importer des fichiers » where
                        // the person may keep files, « Explorer » otherwise.
                        actionLabel = if (actions.importFiles != null) "Importer des fichiers" else "Explorer",
                        onAction = actions.importFiles ?: actions.openSearch,
                        modifier = side,
                        framed = true,
                        actionGlyph = if (actions.importFiles != null) NzGlyph.Upload else NzGlyph.Search,
                    )
                }
                window != null -> trackRows(
                    window = window,
                    playingKey = playingKey,
                    onPlay = actions.playFrom,
                    onMore = actions.more,
                    onQueue = actions.queueNext,
                    pane = pane,
                    specs = specs,
                    onAdd = actions.add,
                    onLike = actions.like,
                    likedOverride = state.likedOverride,
                )
            }
        }
        LibraryLeaf.Downloaded -> {
            val failure = state.failure
            val rows = state.downloadedRows
            when {
                failure != null && rows == null -> item(key = "fail") {
                    LoadFailed(
                        cause = failure.cause,
                        onRetry = actions.retry,
                        title = "Les téléchargements n'ont pas pu se lire",
                        modifier = side,
                    )
                }
                rows == null -> item(key = "skeleton") {
                    Skeleton(kind = NzSkeletonKind.List, count = 6, modifier = side)
                }
                rows.len() == 0 && state.toolsOf(LibraryLeaf.Downloaded).filter.isNotBlank() -> item(key = "none") {
                    Text(
                        text = "Aucun titre ne correspond à « ${state.toolsOf(LibraryLeaf.Downloaded).filter} ».",
                        style = Sillon.type.bodySmall,
                        color = Sillon.colors.dim,
                        modifier = side,
                    )
                }
                rows.len() == 0 -> item(key = "empty") {
                    EmptyState(
                        title = "Rien hors-ligne",
                        glyph = NzGlyph.Download,
                        actionLabel = "Explorer",
                        onAction = actions.openSearch,
                        modifier = side,
                        framed = true,
                        actionGlyph = NzGlyph.Search,
                    )
                }
                window != null -> trackRows(
                    window = window,
                    playingKey = playingKey,
                    onPlay = actions.playFrom,
                    onMore = actions.more,
                    onQueue = actions.queueNext,
                    pane = pane,
                    specs = specs,
                    onAdd = actions.add,
                    onLike = actions.like,
                    likedOverride = state.likedOverride,
                )
            }
        }
        LibraryLeaf.Unavailable -> {
            val failure = state.failure
            val rows = state.unavailableRows
            when {
                failure != null && rows == null -> item(key = "fail") {
                    LoadFailed(
                        cause = failure.cause,
                        onRetry = actions.retry,
                        title = "Les titres indisponibles n'ont pas pu se charger",
                        modifier = side,
                    )
                }
                rows == null -> item(key = "skeleton") {
                    Skeleton(kind = NzSkeletonKind.List, count = 6, modifier = side)
                }
                rows.len() == 0 -> item(key = "empty") {
                    EmptyState(
                        title = "Aucun titre indisponible",
                        glyph = NzGlyph.Check,
                        actionLabel = "Écouter mes favoris",
                        onAction = { actions.selectLeaf(LibraryLeaf.Favorites) },
                        modifier = side,
                        framed = true,
                        actionGlyph = NzGlyph.Play,
                    )
                }
                window != null -> deadRows(
                    window = window,
                    state = state,
                    actions = actions.dead,
                    pane = pane,
                    specs = specs,
                )
            }
        }
        LibraryLeaf.Dislikes -> {
            val failure = state.failure
            val rows = state.dislikeRows
            when {
                failure != null && rows == null -> item(key = "fail") {
                    LoadFailed(
                        cause = failure.cause,
                        onRetry = actions.retry,
                        title = "La liste n'a pas pu se charger",
                        modifier = side,
                    )
                }
                rows == null -> item(key = "skeleton") {
                    Skeleton(kind = NzSkeletonKind.List, count = 4, modifier = side)
                }
                rows.len() <= state.dislikesGone.size -> item(key = "empty") {
                    EmptyState(
                        title = "Aucun pour l'instant",
                        glyph = NzGlyph.ThumbsDown,
                        framed = true,
                        modifier = side,
                    )
                }
                window != null -> dislikedRows(
                    window = window,
                    gone = state.dislikesGone,
                    onRemove = actions.removeDislike,
                    onMore = actions.more,
                    pane = pane,
                    specs = specs,
                )
            }
        }
        LibraryLeaf.History -> Unit
    }
}

/** The « Playlists » leaf: the sections, or the organiser. */
private fun LazyListScope.playlists(
    state: LibraryModel.State,
    actions: LibraryActions,
    columns: Int,
    onSectionMenu: (SectionView) -> Unit,
    pane: NzPaneEnter,
    onNewPlaylist: () -> Unit,
) {
    val failure = state.failure
    val tree = state.treeData
    val side = Modifier.nzPaneEnter(pane).padding(horizontal = NzSpacing.pageX)
    when {
        failure != null && tree == null -> item(key = "fail") {
            LoadFailed(
                cause = failure.cause,
                onRetry = actions.retry,
                title = "Tes playlists n'ont pas pu se charger",
                modifier = side,
            )
        }
        tree == null -> item(key = "skeleton") {
            Skeleton(kind = NzSkeletonKind.Shelf, modifier = side)
        }
        state.organizing -> organizer(state, actions, pane)
        tree.playlists.isEmpty() && tree.folders.isEmpty() -> item(key = "empty") {
            // `Library.svelte`'s empty playlists: the rings, the title and the way
            // out — « Nouvelle playlist », the same sheet as the « + » menu's.
            EmptyState(
                title = "Aucune playlist",
                glyph = NzGlyph.Library,
                modifier = side,
                framed = true,
                actionLabel = "Nouvelle playlist",
                actionGlyph = NzGlyph.Plus,
                onAction = onNewPlaylist,
            )
        }
        else -> {
            if (state.playlistQuery.isNotBlank() && state.sections.isEmpty()) {
                item(key = "none") {
                    Text(
                        text = "Aucune playlist ne correspond à « ${state.playlistQuery} ».",
                        style = Sillon.type.bodySmall,
                        color = Sillon.colors.dim,
                        modifier = side,
                    )
                }
            }
            state.sections.forEach { section ->
                item(key = "h:${section.key}") {
                    SectionHeading(
                        section = section,
                        onToggle = { actions.toggleSection(section.key) },
                        onMore = if (section.folderId != null && state.foldersSupported != false) {
                            { onSectionMenu(section) }
                        } else {
                            null
                        },
                        modifier = side,
                    )
                }
                if (section.folded) return@forEach
                if (section.rows.isEmpty()) {
                    item(key = "e:${section.key}") {
                        Text(
                            text = "Aucune playlist dans ce dossier.",
                            style = Sillon.type.bodySmall,
                            color = Sillon.colors.dim,
                            modifier = Modifier
                                .nzPaneEnter(pane)
                                .fillMaxWidth()
                                .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.s),
                        )
                    }
                    return@forEach
                }
                val chunks = section.rows.chunked(columns)
                items(chunks.size, key = { index -> "r:${section.key}:$index" }) { index ->
                    Row(
                        modifier = Modifier
                            .nzPaneEnter(pane)
                            .fillMaxWidth()
                            .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.xxs),
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                    ) {
                        chunks[index].forEach { card ->
                            PlaylistCardTile(
                                card = card,
                                onClick = { actions.openPlaylist(card.id) },
                                onMore = { actions.openMove(card.id) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat(columns - chunks[index].size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

/** The organiser: container chips and the ordered rows (`Library.svelte#org`). */
private fun LazyListScope.organizer(
    state: LibraryModel.State,
    actions: LibraryActions,
    pane: NzPaneEnter,
) {
    val tree = state.treeData ?: return
    item(key = "org:head") {
        Row(
            modifier = Modifier
                .nzPaneEnter(pane)
                .fillMaxWidth()
                .padding(horizontal = NzSpacing.pageX),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Organiser les playlists",
                style = Sillon.type.titleSmall,
                color = Sillon.colors.tx,
                modifier = Modifier.weight(1f),
            )
            NzButton(
                text = "Terminer",
                onClick = { actions.closeOrganizer() },
                glyph = NzGlyph.Check,
            )
        }
    }
    item(key = "org:chips") {
        Row(
            modifier = Modifier
                .nzPaneEnter(pane)
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.s),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        ) {
            NzChip(
                text = "Dossiers",
                selected = state.container == LibraryModel.CONTAINER_FOLDERS,
                onClick = { actions.pickContainer(LibraryModel.CONTAINER_FOLDERS) },
            )
            NzChip(
                text = "Sans dossier",
                selected = state.container == LibraryModel.CONTAINER_ROOT,
                onClick = { actions.pickContainer(LibraryModel.CONTAINER_ROOT) },
            )
            tree.folders.forEach { folder ->
                NzChip(
                    text = folder.title,
                    selected = state.container == folder.id,
                    onClick = { actions.pickContainer(folder.id) },
                )
            }
        }
    }
    item(key = "org:status") {
        Text(
            text = state.organizeStatus,
            style = Sillon.type.bodySmall,
            color = Sillon.colors.dim,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = NzSpacing.pageX)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    val rows = state.organizeRows
    if (rows.isEmpty()) {
        item(key = "org:empty") {
            Text(
                text = if (state.container == LibraryModel.CONTAINER_FOLDERS) {
                    "Aucun dossier pour l'instant."
                } else {
                    "Aucune playlist dans ce conteneur."
                },
                style = Sillon.type.bodySmall,
                color = Sillon.colors.dim,
                modifier = Modifier
                    .nzPaneEnter(pane)
                    .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.s),
            )
        }
        return
    }
    items(rows.size, key = { index -> "org:${rows[index].id}" }) { index ->
        val row = rows[index]
        OrganizeRowView(
            row = row,
            first = index == 0,
            last = index == rows.lastIndex,
            busy = state.busy != null,
            onUp = { actions.organizeMove(index, -1) },
            onDown = { actions.organizeMove(index, 1) },
            onMove = if (state.container != LibraryModel.CONTAINER_FOLDERS) {
                { actions.openMove(row.id) }
            } else {
                null
            },
            modifier = Modifier.nzPaneEnter(pane).padding(horizontal = NzSpacing.pageX, vertical = 2.dp),
        )
    }
}

/** A grid leaf's cards, [columns] to a row — one lazily-composed item per row. */
private fun <T> LazyListScope.gridItems(
    key: String,
    rows: List<T>,
    columns: Int,
    pane: NzPaneEnter,
    tile: @Composable (T) -> Unit,
) {
    val chunks = rows.chunked(columns)
    items(chunks.size, key = { index -> "$key:$index" }) { index ->
        Row(
            modifier = Modifier
                .nzPaneEnter(pane)
                .fillMaxWidth()
                .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.xxs),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            chunks[index].forEach { item ->
                Box(Modifier.weight(1f)) { tile(item) }
            }
            repeat(columns - chunks[index].size) { Spacer(Modifier.weight(1f)) }
        }
    }
}

/**
 * The library's « Je n'aime pas » leaf, one lazy item per title: a person who
 * dismissed a thousand titles composes the dozen on screen, not a thousand in
 * one item (rule 4). The leaf's `ReportWindow` loads the pages the viewport
 * shows, as on the favourites; a row not loaded yet is a skeleton row.
 */
internal fun LazyListScope.dislikedRows(
    window: ListWindow,
    gone: Set<String>,
    onRemove: (TrackRow) -> Unit,
    onMore: (TrackRow) -> Unit,
    pane: NzPaneEnter,
    specs: NzItemSpecs,
) {
    val enter = Modifier.nzPaneEnter(pane)
    items(window.len, key = { index -> window.rowAt(index)?.key ?: "pending-$index" }) { index ->
        val row = window.rowAt(index)
        if (row == null) {
            SkeletonRow(modifier = enter)
        } else if (row.key !in gone) {
            DislikedRow(
                row = row,
                onRemove = onRemove,
                onMore = onMore,
                modifier = enter
                    .animateItem(specs.fadeIn, specs.placement, specs.fadeOut)
                    .padding(horizontal = NzSpacing.pageX),
            )
        }
    }
}

/** One title of « Je n'aime pas »: sleeve, title, artist, « Retirer » and « ⋯ ». */
@Composable
private fun DislikedRow(
    row: TrackRow,
    onRemove: (TrackRow) -> Unit,
    onMore: (TrackRow) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            // The Réglages copy's gesture (`SettingsSections.DislikeRow`): the list
            // plays nothing, so a tap AND a long press open the title's menu, where
            // « Retirer de « Je n'aime pas » » and « Aller à l'artiste » are; a row
            // that ignores a tap reads as dead.
            .combinedClickable(
                role = Role.Button,
                onClick = { onMore(row) },
                onLongClick = { onMore(row) },
                onLongClickLabel = "Plus d'actions pour ${row.title}",
            )
            .padding(vertical = NzSpacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        fr.neezer.mobile.designsystem.CoverImage(
            url = row.cover,
            sizeDp = 44.dp,
            seed = row.id,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = row.title,
                style = Sillon.type.body,
                color = colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // Each name opens ITS artist, as on every other title row.
            fr.neezer.mobile.designsystem.NzArtistLine(
                row = row,
                style = Sillon.type.bodySmall,
                color = colors.dim,
            )
        }
        NzButton(
            text = "Retirer",
            onClick = { onRemove(row) },
            kind = NzButtonKind.Ghost,
        )
        NzIconButton(
            glyph = NzGlyph.More,
            contentDescription = "Plus d'actions pour ${row.title}",
            onClick = { onMore(row) },
        )
    }
}

/** The create/rename sheet (`FolderSheet.svelte`). */
@Composable
private fun FolderSheetView(sheet: FolderSheet, actions: LibraryActions) {
    LibraryOverlay(
        title = if (sheet.renameOf != null) "Renommer le dossier" else "Nouveau dossier",
        onDismiss = actions.closeFolderSheet,
    ) {
        Text(text = "Nom du dossier", style = Sillon.type.mono, color = Sillon.colors.dim)
        BasicTextField(
            value = sheet.title,
            onValueChange = actions.editFolderTitle,
            singleLine = true,
            textStyle = Sillon.type.body.copy(color = Sillon.colors.tx),
            cursorBrush = SolidColor(Sillon.colors.acText),
            keyboardOptions = NzNameKeyboard,
            keyboardActions = nzKeyboardActions { if (!sheet.busy) actions.submitFolderSheet() },
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(RoundedCornerShape(NzRadius.card))
                .background(Sillon.colors.bg)
                .padding(horizontal = NzSpacing.m, vertical = NzSpacing.s)
                .semantics { contentDescription = "Nom du dossier" },
        )
        if (sheet.error.isNotEmpty()) {
            Text(text = sheet.error, style = Sillon.type.bodySmall, color = Sillon.colors.acText)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s, Alignment.End),
        ) {
            NzButton(
                text = "Annuler",
                onClick = actions.closeFolderSheet,
                kind = NzButtonKind.Ghost,
                enabled = !sheet.busy,
            )
            NzButton(
                text = if (sheet.renameOf != null) "Renommer" else "Créer",
                onClick = actions.submitFolderSheet,
                enabled = !sheet.busy,
            )
        }
    }
}

/** « Déplacer vers » (`MoveToFolderSheet.svelte`). */
@Composable
private fun MoveSheetView(
    state: LibraryModel.State,
    target: MoveTarget,
    actions: LibraryActions,
) {
    val colors = Sillon.colors
    LibraryOverlay(title = "Déplacer vers", onDismiss = actions.closeMoveSheet) {
        Text(
            text = target.title,
            style = Sillon.type.bodySmall,
            color = colors.dim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (state.moveFolders.size > 6) {
            NzSearchField(
                value = target.query,
                onValueChange = actions.filterMoveTargets,
                placeholder = "Filtrer les dossiers…",
                label = "Filtrer les dossiers",
            )
        }
        MoveChoice(
            glyph = NzGlyph.FolderMinus,
            title = "Sans dossier",
            detail = plural(state.rootCount, "playlist", "playlists"),
            current = target.currentFolder == null,
            enabled = !target.busy,
            onChoose = { actions.movePlaylist(null) },
        )
        state.moveFolders.forEach { folder ->
            MoveChoice(
                glyph = NzGlyph.Folder,
                title = folder.title,
                detail = plural(folder.count, "playlist", "playlists"),
                current = target.currentFolder == folder.id,
                enabled = !target.busy,
                onChoose = { actions.movePlaylist(folder.id) },
            )
        }
        if (state.moveFolders.isEmpty() && target.query.isNotBlank()) {
            Text(
                text = "Aucun dossier ne correspond à « ${target.query.trim()} ».",
                style = Sillon.type.bodySmall,
                color = colors.dim,
            )
        }
        state.currentFolderName?.let { name -> MonoLine("Dossier actuel · $name") }
        NzButton(
            text = "Fermer",
            onClick = actions.closeMoveSheet,
            kind = NzButtonKind.Ghost,
            enabled = !target.busy,
        )
    }
}

/** One destination of « Déplacer vers ». */
@Composable
private fun MoveChoice(
    glyph: NzGlyph,
    title: String,
    detail: String,
    current: Boolean,
    enabled: Boolean,
    onChoose: () -> Unit,
) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(vertical = NzSpacing.xxs)
            .semantics { contentDescription = "Déplacer vers $title, $detail" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Icon(glyph = glyph, size = 20.dp, tint = colors.dim)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = Sillon.type.body,
                color = colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            MonoLine(detail)
        }
        if (current) {
            Icon(glyph = NzGlyph.Check, size = 18.dp, tint = colors.acText)
        } else {
            NzButton(
                text = "Choisir",
                onClick = onChoose,
                kind = NzButtonKind.Ghost,
                enabled = enabled,
            )
        }
    }
}

/** The folder's own actions (`Library.svelte#sectionMenu`). */
@Composable
private fun SectionSheet(
    section: SectionView,
    state: LibraryModel.State,
    onDismiss: () -> Unit,
    actions: LibraryActions,
    onNewPlaylistHere: (String) -> Unit = {},
) {
    val folderId = section.folderId ?: return
    val folders = state.treeData?.folders.orEmpty()
    val index = folders.indexOfFirst { it.id == folderId }
    LibraryOverlay(title = section.title, onDismiss = onDismiss) {
        // The web's first entry (`sectionMenu`): the name sheet, then the
        // playlist made in THIS folder.
        NzButton(
            text = "Nouvelle playlist ici",
            onClick = { onDismiss(); onNewPlaylistHere(folderId) },
            glyph = NzGlyph.Plus,
            kind = NzButtonKind.Ghost,
        )
        NzButton(
            text = "Renommer le dossier",
            onClick = { onDismiss(); actions.openFolderSheet(folderId, section.title) },
            glyph = NzGlyph.Edit,
            kind = NzButtonKind.Ghost,
        )
        if (index > 0) {
            NzButton(
                text = "Déplacer le dossier vers le haut",
                onClick = { onDismiss(); actions.moveFolder(folderId, -1) },
                glyph = NzGlyph.ChevronUp,
                kind = NzButtonKind.Ghost,
            )
        }
        if (index in 0 until folders.size - 1) {
            NzButton(
                text = "Déplacer le dossier vers le bas",
                onClick = { onDismiss(); actions.moveFolder(folderId, 1) },
                glyph = NzGlyph.ChevronDown,
                kind = NzButtonKind.Ghost,
            )
        }
        NzButton(
            text = "Supprimer le dossier",
            onClick = { onDismiss(); actions.deleteFolder(folderId) },
            glyph = NzGlyph.Trash,
            kind = NzButtonKind.Ghost,
        )
        NzButton(text = "Fermer", onClick = onDismiss, kind = NzButtonKind.Ghost)
    }
}

/** The one add menu (`Library.svelte#addMenu`), in the web's order. */
@Composable
private fun AddSheet(
    onDismiss: () -> Unit,
    onNewFolder: () -> Unit,
    onOrganize: () -> Unit,
    onNewPlaylist: () -> Unit,
    onImport: () -> Unit,
    canFolders: Boolean,
    onImportFiles: (() -> Unit)? = null,
    onSyncDeezer: (() -> Unit)? = null,
) {
    LibraryOverlay(title = "Ajouter à la bibliothèque", onDismiss = onDismiss) {
        NzButton(
            text = "Nouvelle playlist",
            onClick = onNewPlaylist,
            glyph = NzGlyph.Plus,
            kind = NzButtonKind.Ghost,
        )
        if (canFolders) {
            NzButton(
                text = "Nouveau dossier",
                onClick = onNewFolder,
                glyph = NzGlyph.FolderPlus,
                kind = NzButtonKind.Ghost,
            )
            NzButton(
                text = "Organiser les playlists",
                onClick = onOrganize,
                glyph = NzGlyph.Sliders,
                kind = NzButtonKind.Ghost,
            )
        } else {
            Text(
                text = "Les dossiers de playlists demandent une version plus récente du serveur.",
                style = Sillon.type.bodySmall,
                color = Sillon.colors.dim,
            )
        }
        NzButton(
            text = "Importer une playlist partagée",
            onClick = onImport,
            glyph = NzGlyph.Link,
            kind = NzButtonKind.Ghost,
        )
        if (onImportFiles != null) {
            NzButton(
                text = "Importer des fichiers audio",
                onClick = onImportFiles,
                glyph = NzGlyph.Upload,
                kind = NzButtonKind.Ghost,
            )
        }
        if (onSyncDeezer != null) {
            NzButton(
                text = "Synchroniser depuis Deezer",
                onClick = onSyncDeezer,
                glyph = NzGlyph.Refresh,
                kind = NzButtonKind.Ghost,
            )
        }
        NzButton(text = "Fermer", onClick = onDismiss, kind = NzButtonKind.Ghost)
    }
}

/** « Nom de la playlist ? » — le `window.prompt` du SPA (`Library.svelte:531`), en feuille. */
@Composable
private fun NewPlaylistSheet(
    onDismiss: () -> Unit,
    onCreate: (String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    LibraryOverlay(title = "Nouvelle playlist", onDismiss = onDismiss) {
        NzSearchField(
            value = name,
            onValueChange = { name = it },
            placeholder = "Nom de la playlist",
            label = "Nom de la playlist",
        )
        NzButton(
            text = "Créer",
            onClick = { onCreate(name) },
            enabled = name.isNotBlank(),
            glyph = NzGlyph.Check,
        )
        NzButton(text = "Annuler", onClick = onDismiss, kind = NzButtonKind.Ghost)
    }
}

/** A sheet's shell: `NzSheet` over the page, with its title and content. */
@Composable
internal fun LibraryOverlay(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    NzSheet(visible = true, onDismiss = onDismiss) {
        Text(text = title, style = Sillon.type.titleSmall, color = Sillon.colors.tx)
        content()
    }
}

/**
 * What the « + » menu's long work is doing (rule 2: it runs in the process and
 * says so): « Import… 2 / 5 » over a bar, or « Synchronisation Deezer… ».
 */
@Composable
private fun ImportStrip(imports: LibraryImports.State) {
    val colors = Sillon.colors
    val upload = imports.upload
    Column(
        Modifier
            .fillMaxWidth()
            .padding(start = NzSpacing.pageX, end = NzSpacing.pageX, top = NzSpacing.s, bottom = NzSpacing.xs)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = when {
                upload != null -> "Import… ${upload.done} / ${upload.total}"
                else -> "Synchronisation Deezer…"
            },
            style = Sillon.type.label,
            color = colors.dim,
            maxLines = 1,
        )
        if (upload != null) {
            val fraction by androidx.compose.animation.core.animateFloatAsState(
                targetValue = if (upload.total > 0) upload.done.toFloat() / upload.total else 0f,
                animationSpec = Sillon.motion.displace(),
                label = "import-progress",
            )
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(2.dp))
                    .background(colors.s2),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .graphicsLayer {
                            scaleX = fraction
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0.5f)
                        }
                        .background(colors.ac),
                )
            }
        }
    }
}
