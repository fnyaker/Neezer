package fr.neezer.mobile.feature.library

import fr.neezer.mobile.bridge.NzLibrary
import fr.neezer.mobile.bridge.NzShelf
import fr.neezer.mobile.bridge.NzWrites

import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.bridge.screenFlow
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.designsystem.nzCount
import fr.neezer.mobile.designsystem.nzNumber
import fr.neezer.mobile.feature.trackactions.JobEnd
import fr.neezer.mobile.feature.trackactions.followJobToEnd
import fr.neezer.mobile.feature.trackactions.sentence
import fr.neezer.mobile.feature.trackactions.touched
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.FolderDeleted
import uniffi.nz_ffi.LibraryAlbum
import uniffi.nz_ffi.LibraryArtist
import uniffi.nz_ffi.LibraryTree
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.PlaylistRow
import uniffi.nz_ffi.SortKey
import uniffi.nz_ffi.TrackRow
import uniffi.nz_ffi.UploadUsageData

/**
 * One leaf of the library, with the SPA's own URL id (`#/library/artists`) so a
 * deep link lands on the same leaf.
 */
enum class LibraryLeaf(val id: String, val label: String) {
    Favorites("favorites", "Titres"),
    History("history", "Historique"),
    Artists("artists", "Artistes"),
    Albums("albums", "Albums"),
    Playlists("playlists", "Playlists"),

    /** The titles on this device (`Library.svelte`'s `downloaded` leaf). */
    Downloaded("downloaded", "Téléchargés"),
    Local("local", "Mes fichiers"),
    Unavailable("gone", "Indisponibles"),

    /**
     * The titles the person said they do not like (`DislikedTracks.svelte`).
     *
     * The SPA draws this card in Réglages → Découverte; the phone keeps it beside
     * « Indisponibles », because both are the library's rare "manage these" lists
     * and a person manages their collection from the library.
     */
    Dislikes("dislikes", "Je n'aime pas"),
    ;

    /** The [NzShelf] another screen can change under this leaf, if any. */
    val shelf: NzShelf?
        get() = when (this) {
            Favorites -> NzShelf.Favorites
            Artists -> NzShelf.Artists
            Albums -> NzShelf.Albums
            Playlists -> NzShelf.Playlists
            Dislikes -> NzShelf.Dislikes
            else -> null
        }

    companion object {
        /** The leaf a route asked for, or the SPA's default (`favorites`). */
        fun of(id: String?): LibraryLeaf = entries.firstOrNull { it.id == id } ?: Favorites
    }
}

/** The three orders of the « Artistes » grid (`Library.svelte#AR_SORTS`). */
enum class ArtistSort(val label: String) {
    Plays("Les plus écoutés"),
    Name("A-Z"),
    Recent("Ajoutés récemment"),
}

/** The favourites table's orders (`lib/tracklist.js#SORTS`): the list's own is already the latest first. */
enum class FavoriteSort(val label: String, val key: SortKey) {
    Position("Ordre d'origine", SortKey.POSITION),
    Title("Titre", SortKey.TITLE),
    Artist("Artiste", SortKey.ARTIST),
    Album("Album", SortKey.ALBUM),
    Duration("Durée", SortKey.DURATION),
}

/**
 * The search and the order of a list `Library.svelte` draws through
 * `TrackBrowser` (« Téléchargés », « Mes fichiers »): its own per list, the
 * order kept on the device and the search never, and [total] the list's length
 * before the search, which the count line says (`{offline.length} titres`).
 */
data class TrackTools(
    val filter: String = "",
    val sort: FavoriteSort = FavoriteSort.Position,
    val descending: Boolean = false,
    val total: Int = 0,
) {
    /** Nothing to apply: the handle is left as the core built it. */
    val plain: Boolean get() = filter.isBlank() && sort == FavoriteSort.Position && !descending
}

/** Which folder sheet is open (`FolderSheet.svelte`). */
data class FolderSheet(
    /** The folder being renamed, `null` for a creation. */
    val renameOf: String? = null,
    val title: String = "",
    val error: String = "",
    val busy: Boolean = false,
)

/** « Déplacer vers » (`MoveToFolderSheet.svelte`). */
data class MoveTarget(
    val playlistId: String,
    val title: String,
    val currentFolder: String?,
    val query: String = "",
    val busy: Boolean = false,
)

/** One playlist card, as the section's grid draws it. */
data class PlaylistCardView(
    val id: String,
    val title: String,
    val cover: String?,
    val subtitle: String,
)

/** One section of the « Playlists » leaf. */
data class SectionView(
    val key: String,
    val title: String,
    val count: Int,
    val folderId: String?,
    val folded: Boolean,
    val rows: List<PlaylistCardView>,
)

/** One row of the organiser. */
data class OrganizeRowView(val id: String, val title: String, val detail: String)

/** One destination of « Déplacer vers ». */
data class FolderOptionView(val id: String, val title: String, val count: Int)

/**
 * The library's state machine (lot MB8).
 *
 * Every rule `routes/Library.svelte` and the components it draws taught is here,
 * in the order a person meets it, and the whole thing is plain Kotlin over
 * [LibraryService] and [LibraryPlayer] — `LibraryModelTest` proves each one on the
 * JVM with a fake: no JNA, no `.so`, no device.
 *
 * - **One leaf is ONE request.** The SPA used to load the favourites, the
 *   playlists and the upload usage together on mount, whatever leaf was open;
 *   both apps now read what the opened leaf shows and nothing else (lot 4,
 *   contracts `library/open-*`, `nz-core/tests/wire_library.rs`): 8 000
 *   favourites cost 1 request cold, 0 before a warm open paints, then one
 *   background refresh — the SPA's own `loadMyFavorites`.
 * - **The copy paints, the request replaces it** (`screenFlow`): a dead link keeps
 *   the copy and the screen says « Hors ligne · version mémorisée »; with nothing,
 *   the cause and « Réessayer ».
 * - **A folder write answers before its request and rolls back when it is
 *   refused** (`actions.js#createFolder`…): the tree moves first, the ONE request
 *   carries the complete order, and a failure keeps what was drawn and raises
 *   « Réessayer ». Two reorders in a row are coalesced into one request — the
 *   SPA's 400 ms debounce, restated as one write in flight.
 * - **Nothing is asked twice**: every leaf remembers its job, so the two `Ready`
 *   emissions of a warm open (`screenFlow`'s copy, then its answer) never ask the
 *   route again (MB5's and MB7's trap).
 * - **L'ordre des favoris est un choix, pas un filtre** : il est retenu sur
 *   l'appareil ([LibraryPrefs], deux clés de `SharedPreferences`), et le premier
 *   écran s'affiche déjà dans l'ordre du dernier choix.
 */
class LibraryModel(
    private val service: LibraryService,
    private val player: LibraryPlayer,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = { NzToasts.show(it) },
    private val prefs: LibraryPrefs = NoLibraryPrefs,
    /** How often a deletion's job is asked about (`pollJob`'s `every: 700`). */
    private val deletePollMs: Long = 700,
    /** How often an inline replacement's job is asked about (`watchJob`: 1 s). */
    private val replacePollMs: Long = 1000,
    /** A failure's French sentence (`NzErrors.text`; a JVM test passes its own). */
    private val causeText: (Throwable) -> String = { NzErrors.text(it) },
    /**
     * A toast with an action and its own linger (`toasts.push(text, kind, ms,
     * {label, run})`): the folder deletion's « Annuler » stays 8 s, the SPA's.
     */
    private val toastAction: (String, String, Long, () -> Unit) -> Unit = { text, label, ms, run ->
        NzToasts.show(text, label, ms, run)
    },
    /**
     * Where a write that must outlive the screen runs (`NzWrites.scope`, the
     * process's): « Annuler » is pressed on a toast that can outlast the
     * library, and leaving it must not cancel the folder's return half-way
     * (the POST sent, the order never put back). `null` = the process's,
     * read only when a restore runs (a JVM test has no main dispatcher).
     */
    private val writeScope: CoroutineScope? = null,
    /** Milliseconds that only go forward, for the age of a list. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val writes: CoroutineScope = writeScope ?: scope

    data class State(
        val leaf: LibraryLeaf = LibraryLeaf.Favorites,
        /** The favourites: a windowed handle, and what the table's tools did. */
        val favorites: ScreenState<LibraryRows> = ScreenState.Loading,
        /** A heart tapped on a row, before the list is read again: key → liked. */
        val likedOverride: Map<String, Boolean> = emptyMap(),
        val favoriteFilter: String = "",
        val favoriteSort: FavoriteSort = FavoriteSort.Position,
        val favoriteDescending: Boolean = false,
        val artists: ScreenState<List<LibraryArtist>> = ScreenState.Loading,
        val artistQuery: String = "",
        val artistSort: ArtistSort = ArtistSort.Plays,
        val albums: ScreenState<List<LibraryAlbum>> = ScreenState.Loading,
        /** « Rechercher un album » : by title or artist, on the list in hand. */
        val albumQuery: String = "",
        /** The playlist tree, with the sections the core grouped. */
        val tree: ScreenState<LibraryTree> = ScreenState.Loading,
        val playlistQuery: String = "",
        /** The sections the person folded shut, by key. */
        val closed: Set<String> = emptySet(),
        val organizing: Boolean = false,
        /** `folders`, `root`, or a folder's id (`Library.svelte#organizeContainer`). */
        val container: String = CONTAINER_FOLDERS,
        val organizeStatus: String = "",
        val local: ScreenState<LibraryRows> = ScreenState.Loading,
        val downloaded: ScreenState<LibraryRows> = ScreenState.Loading,
        /** `TrackBrowser`'s search and sort of « Mes fichiers » and « Téléchargés ». */
        val tools: Map<LibraryLeaf, TrackTools> = emptyMap(),
        /** The upload quota, loaded with « Mes fichiers » (its own request). */
        val usage: UploadUsageData? = null,
        val unavailable: ScreenState<LibraryRows> = ScreenState.Loading,
        /** « dans {playlists} » of each dead row, by its index in [unavailable]. */
        val unavailablePlaces: List<String> = emptyList(),
        /** The dead rows ticked for « Supprimer » (`UnavailableList.svelte#selected`). */
        val deadSelected: Set<String> = emptySet(),
        /** « Supprimer » asked once: the button now reads « Confirmer : … ». */
        val deadConfirming: Boolean = false,
        /** A deletion running: (done, total), else `null`. */
        val deadProgress: Pair<Int, Int>? = null,
        /** Its last read did not come back: it is being asked again. */
        val deadStalled: Boolean = false,
        /**
         * Each dead row's safest stand-ins, by key (`UnavailableList.svelte`'s
         * `sugg`), for the rows a wide screen showed. Kept for the model's life:
         * the answer does not change when the leaf is left and re-entered.
         */
        val deadSuggestions: Map<String, DeadSuggestions> = emptyMap(),
        /** The rows whose inline « Remplacer » is in flight (`pending` = "replace"). */
        val deadReplacing: Set<String> = emptySet(),
        /** The rows an inline replacement took out of the list (`drop`). */
        val deadDropped: Set<String> = emptySet(),
        val dislikes: ScreenState<LibraryRows> = ScreenState.Loading,
        /** The rows « Retirer » took out of the list, by key: not drawn. */
        val dislikesGone: Set<String> = emptySet(),
        /** « Télécharger la liste » of the favourites is being sent (`dlBusy`). */
        val archiving: Boolean = false,
        /** `Some(false)` hides the folder affordances (an older server, rule 7). */
        val foldersSupported: Boolean? = null,
        val folderSheet: FolderSheet? = null,
        val moveTarget: MoveTarget? = null,
        /** The one mutation in flight, by key, so a second press is ignored. */
        val busy: String? = null,
        /** La playlist qu'une création vient d'ouvrir : la coquille la suit, puis l'efface. */
        val openPlaylist: String? = null,
    ) {
        /** The favourites' rows, when there is a list to draw. */
        val favoriteRows: LibraryRows? get() = (favorites as? ScreenState.Ready)?.data

        val artistRows: List<LibraryArtist>
            get() = (artists as? ScreenState.Ready)?.data.orEmpty()

        val albumRows: List<LibraryAlbum> get() = (albums as? ScreenState.Ready)?.data.orEmpty()

        val treeData: LibraryTree? get() = (tree as? ScreenState.Ready)?.data

        val localRows: LibraryRows? get() = (local as? ScreenState.Ready)?.data

        val downloadedRows: LibraryRows? get() = (downloaded as? ScreenState.Ready)?.data

        val unavailableRows: LibraryRows? get() = (unavailable as? ScreenState.Ready)?.data

        val dislikeRows: LibraryRows? get() = (dislikes as? ScreenState.Ready)?.data

        /** A `TrackBrowser` leaf's search and sort (defaults before its first load). */
        fun toolsOf(leaf: LibraryLeaf): TrackTools = tools[leaf] ?: TrackTools()

        /**
         * The leaf's length before its search — what the count line says. A state
         * built without a load (a render, a test) has no tools yet: the handle's
         * own length then, which IS the plain list.
         */
        fun totalOf(leaf: LibraryLeaf): Int {
            val rows = when (leaf) {
                LibraryLeaf.Local -> localRows
                LibraryLeaf.Downloaded -> downloadedRows
                else -> null
            } ?: return 0
            return tools[leaf]?.total ?: rows.len()
        }

        /** What is drawn came from the device and the refresh failed. */
        val stale: Boolean get() = (current() as? ScreenState.Ready<*>)?.stale == true

        private fun current(): ScreenState<*>? = when (leaf) {
            LibraryLeaf.Favorites -> favorites
            LibraryLeaf.Artists -> artists
            LibraryLeaf.Albums -> albums
            LibraryLeaf.Playlists -> tree
            LibraryLeaf.Local -> local
            LibraryLeaf.Downloaded -> downloaded
            LibraryLeaf.Unavailable -> unavailable
            LibraryLeaf.Dislikes -> dislikes
            // The history leaf owns its own flow (`HistoryModel`).
            LibraryLeaf.History -> null
        }

        /** The failure to print for the leaf on screen, when it has one. */
        val failure: ScreenState.Failed? get() = current() as? ScreenState.Failed

        /** The counters the header states — only what has been loaded. */
        val counts: String
            get() {
                val parts = mutableListOf<String>()
                favoriteRows?.let { parts += plural(it.len(), "titre", "titres") }
                (artists as? ScreenState.Ready)?.let {
                    parts += plural(it.data.size, "artiste", "artistes")
                }
                treeData?.let { parts += plural(it.playlists.size, "playlist", "playlists") }
                return parts.joinToString(" · ")
            }

        /** What a back closes on this leaf before it leaves the page. */
        val opened: Opened?
            get() = when {
                leaf == LibraryLeaf.Playlists && organizing -> Opened.Organizer
                leaf == LibraryLeaf.Unavailable && deadProgress == null && deadConfirming -> Opened.Confirming
                leaf == LibraryLeaf.Unavailable && deadProgress == null && deadSelected.isNotEmpty() -> Opened.Selection
                filterOnScreen.isNotEmpty() -> Opened.Filter
                else -> null
            }

        private val filterOnScreen: String
            get() = when (leaf) {
                LibraryLeaf.Favorites -> favoriteFilter
                LibraryLeaf.Artists -> artistQuery
                LibraryLeaf.Albums -> albumQuery
                LibraryLeaf.Playlists -> playlistQuery
                else -> toolsOf(leaf).filter
            }

        /** The albums the grid draws: the query applied (title or artist, folded). */
        val shownAlbums: List<LibraryAlbum>
            get() {
                val term = fold(albumQuery.trim())
                if (term.isEmpty()) return albumRows
                return albumRows.filter { fold(it.title).contains(term) || fold(it.artist).contains(term) }
            }

        /** The artists the grid draws: the query and the sort applied. */
        val shownArtists: List<LibraryArtist>
            get() {
                val term = fold(artistQuery.trim())
                val rows = if (term.isEmpty()) {
                    artistRows
                } else {
                    artistRows.filter { fold(it.name).contains(term) }
                }
                return when (artistSort) {
                    ArtistSort.Plays -> rows
                    ArtistSort.Name -> rows.sortedBy { fold(it.name) }
                    ArtistSort.Recent -> rows.sortedByDescending { it.starred }
                }
            }

        /** The « Playlists » sections, filtered by the search box. */
        val sections: List<SectionView>
            get() {
                val tree = treeData ?: return emptyList()
                val term = playlistQuery.trim().lowercase()
                val raw = if (term.isEmpty()) {
                    tree.sections
                } else {
                    tree.sections.mapNotNull { section ->
                        when {
                            section.title.lowercase().contains(term) -> section
                            section.rows.any { it.title.lowercase().contains(term) } -> section.copy(
                                rows = section.rows.filter { it.title.lowercase().contains(term) },
                            )
                            else -> null
                        }
                    }
                }
                return raw.map { section ->
                    SectionView(
                        key = section.key,
                        title = section.title,
                        count = section.count.toInt(),
                        folderId = section.key.removePrefix("folder:").takeIf {
                            section.key.startsWith("folder:")
                        },
                        folded = closed.contains(section.key),
                        rows = section.rows.map { row ->
                            PlaylistCardView(
                                id = row.id,
                                title = row.title,
                                cover = row.cover,
                                subtitle = cardSubtitle(row),
                            )
                        },
                    )
                }
            }

        /** The rows of the container being organised (`organizeRows`). */
        val organizeRows: List<OrganizeRowView>
            get() {
                val tree = treeData ?: return emptyList()
                return when (container) {
                    CONTAINER_FOLDERS -> tree.folders.map { folder ->
                        OrganizeRowView(
                            id = folder.id,
                            title = folder.title,
                            detail = plural(folder.count.toInt(), "playlist", "playlists"),
                        )
                    }
                    else -> {
                        val id = if (container == CONTAINER_ROOT) null else container
                        containerPlaylists(tree, id).map { playlist ->
                            OrganizeRowView(
                                id = playlist.id,
                                title = playlist.title,
                                detail = plural(playlist.tracks.toInt(), "titre", "titres"),
                            )
                        }
                    }
                }
            }

        /** The folders « Déplacer vers » offers, filtered by its box. */
        val moveFolders: List<FolderOptionView>
            get() {
                val tree = treeData ?: return emptyList()
                val term = moveTarget?.query?.trim()?.lowercase().orEmpty()
                return tree.folders
                    .filter { term.isEmpty() || it.title.lowercase().contains(term) }
                    .map { folder ->
                        FolderOptionView(
                            id = folder.id,
                            title = folder.title,
                            count = folder.count.toInt(),
                        )
                    }
            }

        /** « Sans dossier »'s own count, for the move sheet (`rootCount`). */
        val rootCount: Int get() = treeData?.let { rootPlaylists(it).size } ?: 0

        /** The folder whose name the move sheet states as the current one. */
        val currentFolderName: String?
            get() {
                val target = moveTarget ?: return null
                val tree = treeData ?: return null
                val id = target.currentFolder ?: return null
                return tree.folders.firstOrNull { it.id == id }?.title
            }
    }

    private val _state = MutableStateFlow(
        State(
            favoriteSort = prefs.favoriteSort,
            favoriteDescending = prefs.favoriteDescending,
            artistSort = prefs.artistSort,
            tools = listOf(LibraryLeaf.Local, LibraryLeaf.Downloaded).associateWith { leaf ->
                val (sort, descending) = prefs.leafSort(leaf)
                TrackTools(sort = sort, descending = descending)
            },
        ),
    )
    val state: StateFlow<State> = _state.asStateFlow()

    private var favoritesJob: Job? = null
    private var artistsJob: Job? = null
    private var albumsJob: Job? = null
    private var treeJob: Job? = null
    private var localJob: Job? = null
    private var downloadedJob: Job? = null
    private var unavailableJob: Job? = null
    private var dislikesJob: Job? = null
    private var foldersProbe: Job? = null

    /**
     * Opens the library on [leaf] (a route's tab, or the SPA's default) and reads
     * that one leaf: one request, and nothing else.
     */
    fun load(leaf: LibraryLeaf = LibraryLeaf.Favorites) {
        if (_state.value.leaf == leaf && favoritesJob?.isActive == true) return
        opened = true
        _state.update { it.copy(leaf = leaf) }
        probeFolders()
        selectLeaf(leaf)
    }

    /**
     * A leaf of the strip: its data is read the first time it opens, and again
     * when another screen changed its shelf since ([NzLibrary]) — a playlist
     * renamed on its page, an album hearted, a title « je n'aime pas » from the
     * player. The rows on screen stay until the new list lands.
     */
    fun selectLeaf(leaf: LibraryLeaf) = selectLeaf(leaf, old = false)

    private fun selectLeaf(leaf: LibraryLeaf, old: Boolean) {
        _state.update { it.copy(leaf = leaf) }
        val stale = old || leaf.shelf?.let { shelf -> seen[shelf] != null && seen[shelf] != NzLibrary.version(shelf) } == true
        when (leaf) {
            LibraryLeaf.Favorites -> loadFavorites(force = stale)
            LibraryLeaf.History -> Unit // `HistoryModel` owns this leaf's flow.
            LibraryLeaf.Artists -> loadArtists(force = stale)
            LibraryLeaf.Albums -> loadAlbums(force = stale)
            LibraryLeaf.Playlists -> loadTree(force = stale)
            LibraryLeaf.Local -> loadLocal(force = stale)
            LibraryLeaf.Downloaded -> refreshDownloaded()
            LibraryLeaf.Unavailable -> loadUnavailable(force = stale)
            LibraryLeaf.Dislikes -> loadDislikes(force = stale)
        }
    }

    /**
     * The library is on screen again: the leaf it shows is re-read if its
     * shelf changed while the person was elsewhere. Nothing before the first
     * [load] (a tab never opened reads nothing, rule 1).
     */
    fun refreshStale() {
        if (!opened) return
        val leaf = _state.value.leaf
        // `actions.js#FAVORITES_FRESH_AGE`: what another device changed shows
        // here too, and a visit a moment later asks nothing.
        selectLeaf(leaf, old = askedAt[leaf]?.let { clock() - it >= FRESH_MS } == true)
    }

    /** What [NzLibrary] said of each shelf when its list was last asked for. */
    private val seen = java.util.concurrent.ConcurrentHashMap<NzShelf, Long>()
    private var opened = false

    /** When each leaf's list was last asked for ([clock]). */
    private val askedAt = java.util.concurrent.ConcurrentHashMap<LibraryLeaf, Long>()

    private fun mark(shelf: NzShelf) {
        seen[shelf] = NzLibrary.version(shelf)
    }

    /** « Réessayer », from the failure block of the leaf on screen. */
    fun retry() {
        val failed = _state.value.failure ?: return
        failed.retry()
    }

    // -- favourites ------------------------------------------------------------

    private fun loadFavorites(force: Boolean = false) {
        if (!force && (favoritesJob?.isActive == true || _state.value.favoriteRows != null)) return
        mark(NzShelf.Favorites)
        askedAt[LibraryLeaf.Favorites] = clock()
        favoritesJob?.cancel()
        favoritesJob = scope.launch {
            screenFlow(
                cached = { if (force) null else withContext(io) { service.cachedFavorites() } },
                fresh = { withContext(io) { service.favorites() } },
            ).collect { screen ->
                // A re-read keeps the rows on screen until the new list lands.
                if (force && screen !is ScreenState.Ready) return@collect
                _state.update { it.copy(favorites = screen) }
                if (screen is ScreenState.Ready) {
                    applyFavoriteTools()
                }
            }
        }
    }

    /** The table's search box (`fQuery`): `appcore`'s fold, one pass. */
    fun filterFavorites(query: String) {
        _state.update { it.copy(favoriteFilter = query) }
        applyFavoriteTools()
    }

    /** The table's sort (`fSort`), retenu sur l'appareil. */
    fun sortFavorites(sort: FavoriteSort) {
        _state.update { it.copy(favoriteSort = sort) }
        applyFavoriteTools()
        prefs.saveFavoriteSort(sort, _state.value.favoriteDescending)
    }

    /** « Inverser l'ordre » (`fDir`), retenu sur l'appareil. */
    fun reverseFavorites() {
        val next = !_state.value.favoriteDescending
        _state.update { it.copy(favoriteDescending = next) }
        applyFavoriteTools()
        prefs.saveFavoriteSort(_state.value.favoriteSort, next)
    }

    /** Applies the query and the order to the handle the screen windows. */
    private fun applyFavoriteTools() {
        val rows = _state.value.favoriteRows ?: return
        val current = _state.value
        rows.filter(current.favoriteFilter)
        rows.sort(current.favoriteSort.key, current.favoriteDescending)
    }

    // -- « Téléchargés », « Mes fichiers »: `TrackBrowser`'s search and sort ------

    /** The search box (`TrackBrowser`'s `query`): `appcore`'s fold, one pass. */
    fun filterLeaf(leaf: LibraryLeaf, query: String) {
        if (leaf != LibraryLeaf.Local && leaf != LibraryLeaf.Downloaded) return
        _state.update { it.copy(tools = it.tools + (leaf to it.toolsOf(leaf).copy(filter = query))) }
        applyLeafTools(leaf, force = true)
    }

    /** The sort (`TrackBrowser`'s `sort`). */
    fun sortLeaf(leaf: LibraryLeaf, sort: FavoriteSort) {
        if (leaf != LibraryLeaf.Local && leaf != LibraryLeaf.Downloaded) return
        _state.update { it.copy(tools = it.tools + (leaf to it.toolsOf(leaf).copy(sort = sort))) }
        applyLeafTools(leaf, force = true)
        rememberLeaf(leaf)
    }

    /** « Inverser l'ordre » (`TrackBrowser`'s `dir`). */
    fun reverseLeaf(leaf: LibraryLeaf) {
        if (leaf != LibraryLeaf.Local && leaf != LibraryLeaf.Downloaded) return
        _state.update {
            val tools = it.toolsOf(leaf)
            it.copy(tools = it.tools + (leaf to tools.copy(descending = !tools.descending)))
        }
        applyLeafTools(leaf, force = true)
        rememberLeaf(leaf)
    }

    private fun rememberLeaf(leaf: LibraryLeaf) {
        val tools = _state.value.toolsOf(leaf)
        prefs.saveLeafSort(leaf, tools.sort, tools.descending)
    }

    /**
     * A fresh handle for [leaf] landed: its length before any search is the count
     * line's, then the search and the order the person chose are applied again
     * (a download that lands re-reads the list; the search must survive it).
     */
    private fun adoptLeafRows(leaf: LibraryLeaf, rows: LibraryRows) {
        val total = rows.len()
        _state.update { it.copy(tools = it.tools + (leaf to it.toolsOf(leaf).copy(total = total))) }
        applyLeafTools(leaf, force = false)
    }

    private fun applyLeafTools(leaf: LibraryLeaf, force: Boolean) {
        val current = _state.value
        val rows = when (leaf) {
            LibraryLeaf.Local -> current.localRows
            LibraryLeaf.Downloaded -> current.downloadedRows
            else -> null
        } ?: return
        val tools = current.toolsOf(leaf)
        // A fresh handle is already the plain list: nothing to redo, no new version.
        if (!force && tools.plain) return
        rows.filter(tools.filter)
        rows.sort(tools.sort.key, tools.descending)
    }

    /** « Tout lire »: every favourite, from the first (`playFavorites`). */
    fun playFavorites() = playAll(LibraryLeaf.Favorites)

    /** « Mélanger »: every favourite, shuffled (`shuffleFavorites`). */
    fun shuffleFavorites() = shuffleLeaf(LibraryLeaf.Favorites)

    /**
     * « Mélanger » on a leaf of titles (favourites, files, downloads): the whole
     * list, shuffled once, under the leaf's context — what « Tout lire » plays,
     * in another order. No request: the rows the leaf already holds.
     */
    fun shuffleLeaf(leaf: LibraryLeaf = _state.value.leaf) {
        val (rows, context) = rowsOf(leaf) ?: return
        val player = player.atTap()
        scope.launch {
            val all = withContext(io) { rows.sourceRows() }
            if (all.isNotEmpty()) player.playShuffled(all, context, context)
        }
    }

    /** « Lancer en Flow »: the favourites first, by the Flow's settings (`flow.js#flowFrom`). */
    fun startFlow() = player.atTap().flowFromFavorites()

    /** Swipe right on a row: « Lire ensuite » (the queue is the player's). */
    fun queueNext(row: TrackRow) = player.playNext(row)

    /** A tap on a row: that leaf's list, from there (`TrackList`'s own rule). */
    fun playFrom(row: TrackRow, leaf: LibraryLeaf = _state.value.leaf) {
        val (rows, context) = rowsOf(leaf) ?: return
        val player = player.atTap()
        scope.launch {
            val all = withContext(io) { rows.allRows() }
            if (all.isEmpty()) return@launch
            val start = all.indexOfFirst { it.key == row.key }.coerceAtLeast(0)
            player.play(all, start, context, context)
        }
    }

    /**
     * « Tout lire » of a leaf: its whole list as it was opened, from the first.
     * A search or a sort never shortens or reorders it, as on the web.
     */
    fun playAll(leaf: LibraryLeaf = _state.value.leaf) {
        val (rows, context) = rowsOf(leaf) ?: return
        val player = player.atTap()
        scope.launch {
            val all = withContext(io) { rows.sourceRows() }
            if (all.isNotEmpty()) player.play(all, 0, context, context)
        }
    }

    private fun rowsOf(leaf: LibraryLeaf): Pair<LibraryRows, String>? = when (leaf) {
        LibraryLeaf.Favorites -> _state.value.favoriteRows?.let { it to CONTEXT_FAVORITES }
        LibraryLeaf.Local -> _state.value.localRows?.let { it to CONTEXT_LOCAL }
        LibraryLeaf.Downloaded -> _state.value.downloadedRows?.let { it to CONTEXT_DOWNLOADS }
        LibraryLeaf.Unavailable -> _state.value.unavailableRows?.let { it to CONTEXT_UNAVAILABLE }
        LibraryLeaf.Dislikes -> _state.value.dislikeRows?.let { it to CONTEXT_DISLIKES }
        else -> null
    }

    // -- artists and albums ----------------------------------------------------

    private fun loadArtists(force: Boolean = false) {
        if (!force && (artistsJob?.isActive == true || _state.value.artistRows.isNotEmpty())) return
        mark(NzShelf.Artists)
        askedAt[LibraryLeaf.Artists] = clock()
        artistsJob?.cancel()
        artistsJob = scope.launch {
            screenFlow(
                cached = { if (force) null else withContext(io) { service.cachedArtists() } },
                fresh = { withContext(io) { service.artists() } },
            ).collect { screen ->
                if (force && screen !is ScreenState.Ready) return@collect
                _state.update { it.copy(artists = screen) }
            }
        }
    }

    fun filterArtists(query: String) = _state.update { it.copy(artistQuery = query) }

    /** « Rechercher un album » : zero requests, the grid narrows as one types. */
    fun filterAlbums(query: String) = _state.update { it.copy(albumQuery = query) }

    fun sortArtists(sort: ArtistSort) {
        _state.update { it.copy(artistSort = sort) }
        prefs.saveArtistSort(sort)
    }

    private fun loadAlbums(force: Boolean = false) {
        if (!force && (albumsJob?.isActive == true || _state.value.albumRows.isNotEmpty())) return
        mark(NzShelf.Albums)
        askedAt[LibraryLeaf.Albums] = clock()
        albumsJob?.cancel()
        albumsJob = scope.launch {
            screenFlow(
                cached = { if (force) null else withContext(io) { service.cachedAlbums() } },
                fresh = { withContext(io) { service.albums() } },
            ).collect { screen ->
                if (force && screen !is ScreenState.Ready) return@collect
                _state.update { it.copy(albums = screen) }
            }
        }
    }

    // -- playlists and folders -------------------------------------------------

    private fun loadTree(force: Boolean = false) {
        if (!force && (treeJob?.isActive == true || _state.value.treeData != null)) return
        mark(NzShelf.Playlists)
        treeJob?.cancel()
        treeJob = scope.launch {
            screenFlow(
                cached = { if (force) null else withContext(io) { service.cachedTree() } },
                fresh = { withContext(io) { service.tree() } },
            ).collect { screen ->
                if (force && screen !is ScreenState.Ready) return@collect
                _state.update { it.copy(tree = screen) }
            }
        }
    }

    /**
     * An upload ended (`LibraryImports`): « Mes fichiers » and the quota are read
     * again — the rows stay on screen until the new list lands — and the leaf
     * opens, as the SPA's `choose("local")` does.
     */
    fun afterUpload() {
        loadLocal(force = true)
        selectLeaf(LibraryLeaf.Local)
    }

    /**
     * A Deezer sync ended: what it can change — the favourites and the playlists
     * — is read again, only where it was already loaded (a leaf nobody opened
     * costs nothing; it reads fresh when it opens).
     */
    fun afterSync() {
        fr.neezer.mobile.bridge.NzLikes.reread()
        if (_state.value.favoriteRows != null) loadFavorites(force = true)
        if (_state.value.treeData != null) loadTree(force = true)
    }

    /**
     * The folder probe (`Feature::Folders`, one `OPTIONS`): it decides whether
     * « Nouveau dossier » and « Organiser » exist on this server at all (rule 7).
     * A doubt (`null`) hides nothing.
     */
    private fun probeFolders() {
        if (foldersProbe?.isActive == true || _state.value.foldersSupported != null) return
        foldersProbe = scope.launch {
            val supported = withContext(io) {
                runCatching { service.foldersSupported() }.getOrNull()
            }
            _state.update { it.copy(foldersSupported = supported) }
        }
    }

    fun filterPlaylists(query: String) = _state.update { it.copy(playlistQuery = query) }

    /**
     * « Nouvelle playlist » (`routes/Library.svelte:536`). Le SPA demande le nom
     * dans un `window.prompt` ; le téléphone n'en a pas, donc la feuille de
     * l'écran le demande et appelle ceci. Rien d'optimiste : un nom sans playlist
     * serait un mensonge, et c'est la réponse qui porte l'identifiant à ouvrir.
     * La relecture de l'arbre est celle du SPA après une création
     * (`userPlaylists(true)`) : une requête, pas une liste devinée.
     */
    fun newPlaylist(title: String) {
        val name = title.trim()
        if (name.isEmpty()) return
        writes.launch {
            try {
                val (id, tree) = withContext(io) {
                    val created = service.createPlaylist(name)
                    created to service.tree()
                }
                _state.update { it.copy(tree = ScreenState.Ready(tree), openPlaylist = id) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Impossible de créer la playlist : ${NzErrors.text(e)}")
            }
        }
    }

    /**
     * « Nouvelle playlist ici » sur le ⋯ d'un dossier (`Library.svelte#newPlaylistIn`) :
     * UNE requête (`POST /api/playlists {title, tracks: [], folder}`), la carte
     * posée en tête du dossier par le cœur (`upsertPlaylistLocal`) et la page
     * ouverte ; la relecture différée de la liste est celle du cœur
     * (`invalidatePlaylists()`), jamais une lecture ici.
     */
    fun newPlaylistIn(folderId: String, title: String) {
        val name = title.trim()
        if (name.isEmpty()) return
        writes.launch {
            try {
                val created = withContext(io) { service.createPlaylistIn(name, folderId) }
                _state.update {
                    it.copy(
                        tree = ScreenState.Ready(created.tree),
                        // The folder opens on its new card (`openFolderLocally`'s spirit).
                        closed = it.closed - "folder:$folderId",
                        openPlaylist = created.id,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Impossible de créer la playlist : ${causeText(e)}")
            }
        }
    }

    /** La coquille a suivi la playlist ouverte. */
    fun consumeOpenPlaylist() = _state.update { it.copy(openPlaylist = null) }

    /** A section's heading: the chevron folds it (`toggleSection`). */
    fun toggleSection(key: String) {
        _state.update { state ->
            state.copy(
                closed = if (state.closed.contains(key)) state.closed - key else state.closed + key,
            )
        }
    }

    /** The create/rename sheet (`openFolderSheet`): `null` creates, an id renames. */
    fun openFolderSheet(renameId: String?, renameTitle: String = "") {
        _state.update {
            it.copy(folderSheet = FolderSheet(renameOf = renameId, title = renameTitle))
        }
    }

    fun editFolderTitle(title: String) {
        _state.update { state ->
            state.copy(folderSheet = state.folderSheet?.copy(title = title, error = ""))
        }
    }

    fun closeFolderSheet() {
        if (_state.value.folderSheet?.busy == true) return
        _state.update { it.copy(folderSheet = null) }
    }

    /** « Créer » / « Renommer »: the tree answers now, the request follows. */
    fun submitFolderSheet() {
        val sheet = _state.value.folderSheet ?: return
        val title = sheet.title.trim()
        if (title.isEmpty()) {
            _state.update {
                it.copy(folderSheet = sheet.copy(error = "Le nom du dossier ne peut pas être vide."))
            }
            return
        }
        if (sheet.busy) return
        _state.update { it.copy(folderSheet = sheet.copy(busy = true, error = "")) }
        writes.launch {
            try {
                val next = withContext(io) {
                    if (sheet.renameOf != null) {
                        service.renameFolder(sheet.renameOf, title)
                    } else {
                        service.createFolder(title)
                    }
                }
                _state.update { it.copy(tree = ScreenState.Ready(next), folderSheet = null) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(
                        folderSheet = sheet.copy(
                            busy = false,
                            error = "${NzErrors.text(e)}. Réessayer.",
                        ),
                    )
                }
            }
        }
    }

    /**
     * « Supprimer le dossier »: the tree loses it and its playlists fall back to
     * « Sans dossier » — then ONE `DELETE`. A refusal puts both back.
     *
     * The toast says how many playlists moved and offers « Annuler » for 8 s
     * (`actions.js#deleteFolder`): [restoreFolder] with what the deletion
     * answered — the folder's id, its title, the order the server says it held.
     */
    fun deleteFolder(folderId: String) {
        if (_state.value.treeData == null || _state.value.busy != null) return
        _state.update { it.copy(busy = "folder:$folderId") }
        writes.launch {
            try {
                val deleted = withContext(io) { service.deleteFolder(folderId) }
                _state.update { it.copy(tree = ScreenState.Ready(deleted.tree), busy = null) }
                val released = deleted.playlists.size
                toastAction(
                    if (released > 0) {
                        "Dossier supprimé · ${plural(released, "playlist déplacée", "playlists déplacées")} dans « Sans dossier »"
                    } else {
                        "Dossier supprimé"
                    },
                    "Annuler",
                    UNDO_LINGER_MS,
                ) { restoreFolder(deleted) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Nothing was drawn before the answer: what the person did meanwhile stays.
                _state.update { it.copy(busy = null) }
                toast(
                    if (e is NzException.Offline) {
                        OFFLINE_FOLDERS
                    } else {
                        "Impossible de supprimer le dossier : ${causeText(e)}. Réessayer."
                    },
                )
            }
        }
    }

    /**
     * The deletion toast's « Annuler » (`actions.js#restoreFolder`): the folder
     * comes back with its own id, open, its playlists in it in the order the
     * deletion answered — `POST /api/playlist-folders {id, title}`, then ONE
     * `PUT …/<id>/order` when it held some; « Dossier restauré ». Nothing is
     * re-read: the core patched the tree as the SPA's store is.
     *
     * Offline it is refused with the SPA's words and sends nothing. When the
     * folder came back but its order was refused, the tree the device keeps
     * (0 requests) shows the folder, as the SPA's store does.
     */
    fun restoreFolder(deleted: FolderDeleted) {
        (writeScope ?: NzWrites.scope).launch {
            try {
                val tree = withContext(io) {
                    service.restoreFolder(deleted.id, deleted.title, deleted.playlists)
                }
                _state.update {
                    it.copy(tree = ScreenState.Ready(tree), closed = it.closed - "folder:${deleted.id}")
                }
                toast("Dossier restauré")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is NzException.Offline) {
                    toast(OFFLINE_FOLDERS)
                    return@launch
                }
                val kept = try {
                    withContext(io) { service.cachedTree() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                if (kept != null) _state.update { it.copy(tree = ScreenState.Ready(kept)) }
                toast("Impossible de restaurer le dossier : ${causeText(e)}")
            }
        }
    }

    /** « Déplacer le dossier vers le haut / le bas » (`sectionMenu`). */
    fun moveFolder(folderId: String, delta: Int) {
        val tree = _state.value.treeData ?: return
        val ids = tree.folders.map { it.id }.toMutableList()
        val from = ids.indexOf(folderId)
        val to = from + delta
        if (from < 0 || to < 0 || to >= ids.size) return
        ids.add(to, ids.removeAt(from))
        _state.update { it.copy(tree = ScreenState.Ready(orderFoldersLocally(tree, ids))) }
        writeFolderOrder()
    }

    /** « Organiser les playlists » (`openOrganizer`). */
    fun openOrganizer() {
        _state.update {
            it.copy(organizing = true, container = CONTAINER_FOLDERS, organizeStatus = "")
        }
    }

    /** « Terminer »: the orders still armed leave now (`closeOrganizer` → `flushPlaylistFolderOrders`). */
    fun closeOrganizer() {
        _state.update { it.copy(organizing = false) }
        service.flushFolderOrders()
    }

    /** The library leaves the screen: the SPA's `onDestroy` → `flushPlaylistFolderOrders()`. */
    fun leave() = service.flushFolderOrders()

    /** A container chip of the organiser (`pickContainer`). */
    fun pickContainer(container: String) {
        _state.update { it.copy(container = container, organizeStatus = "") }
    }

    /** A row of the organiser moved one place up or down (`organizeMove`). */
    fun organizeMove(index: Int, delta: Int) {
        val tree = _state.value.treeData ?: return
        val rows = _state.value.organizeRows
        val to = index + delta
        if (to < 0 || to >= rows.size) return
        val ids = rows.map { it.id }.toMutableList()
        ids.add(to, ids.removeAt(index))
        val container = _state.value.container
        val next = if (container == CONTAINER_FOLDERS) {
            orderFoldersLocally(tree, ids)
        } else {
            orderContainerLocally(tree, if (container == CONTAINER_ROOT) null else container, ids)
        }
        _state.update {
            it.copy(tree = ScreenState.Ready(next), organizeStatus = "Déplacé en position ${to + 1} sur ${rows.size}")
        }
        if (container == CONTAINER_FOLDERS) writeFolderOrder() else writeContainerOrder(container)
    }

    /** The destination of « Déplacer… » (`openMoveToFolder`). */
    fun openMoveSheet(playlistId: String) {
        val tree = _state.value.treeData ?: return
        val playlist = tree.playlists.firstOrNull { it.id == playlistId } ?: return
        _state.update {
            it.copy(
                moveTarget = MoveTarget(
                    playlistId = playlistId,
                    title = playlist.title,
                    currentFolder = playlist.folderId,
                ),
            )
        }
    }

    fun filterMoveTargets(query: String) {
        _state.update { state -> state.copy(moveTarget = state.moveTarget?.copy(query = query)) }
    }

    fun closeMoveSheet() {
        if (_state.value.moveTarget?.busy == true) return
        _state.update { it.copy(moveTarget = null) }
    }

    /**
     * `actions.js#movePlaylistTo`: the playlist goes to the END of the folder,
     * locally first, and the ONE request is the destination's order. A refusal —
     * offline included — puts the row back and says « Réessayer ».
     */
    fun movePlaylist(folderId: String?) {
        val target = _state.value.moveTarget ?: return
        val before = _state.value.treeData ?: return
        if (target.busy) return
        if (target.currentFolder == folderId) {
            _state.update { it.copy(moveTarget = null) }
            return
        }
        val ids = containerPlaylists(before, folderId).map { it.id }.filter { it != target.playlistId } +
            target.playlistId
        val drawn = moveLocally(before, target.playlistId, folderId, ids)
        _state.update {
            it.copy(
                tree = ScreenState.Ready(drawn),
                moveTarget = target.copy(busy = true),
            )
        }
        writes.launch {
            try {
                val next = withContext(io) { service.movePlaylistTo(target.playlistId, folderId) }
                _state.update {
                    // Something else was drawn since (the move is in it too): it stays.
                    it.copy(tree = if (it.treeData === drawn) ScreenState.Ready(next) else it.tree, moveTarget = null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    val now = it.treeData
                    val back = when {
                        now == null || now === drawn -> before
                        else -> moveBack(now, before, target.playlistId, folderId)
                    }
                    it.copy(tree = ScreenState.Ready(back), moveTarget = target.copy(busy = false))
                }
                toast("Impossible de déplacer la playlist : ${NzErrors.text(e)}. Réessayer.")
            }
        }
    }

    /**
     * The folders' order as the tree now stands. Every gesture hands it to the
     * core, which debounces per container (`library/order.rs`, the SPA's
     * `scheduleOrder`: ONE `PUT` 400 ms after the last gesture). The answer's
     * tree is not applied: the screen already drew this order, and a call the
     * next gesture replaced answers with an older one.
     */
    private fun writeFolderOrder() {
        val ids = _state.value.treeData?.folders?.map { it.id }.orEmpty()
        if (ids.isEmpty()) return
        sendOrder { service.reorderFolders(ids) }
    }

    /** The same, for one container's playlists. */
    private fun writeContainerOrder(container: String) {
        val tree = _state.value.treeData ?: return
        val folder = if (container == CONTAINER_ROOT) null else container
        val ids = containerPlaylists(tree, folder).map { it.id }
        if (ids.isEmpty()) return
        sendOrder { service.reorderContainer(folder, ids) }
    }

    /** `putOrder`: a refusal keeps the order drawn and says so, with « Réessayer » (the next gesture sends it all again). */
    private fun sendOrder(write: suspend () -> LibraryTree) {
        writes.launch {
            try {
                withContext(io) { write() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Ordre non enregistré : ${NzErrors.text(e)}. Réessayer.")
            }
        }
    }

    // -- mes fichiers, indisponibles, je n'aime pas ----------------------------

    private fun loadLocal(force: Boolean = false) {
        if (!force && (localJob?.isActive == true || _state.value.localRows != null)) return
        askedAt[LibraryLeaf.Local] = clock()
        localJob?.cancel()
        localJob = scope.launch {
            screenFlow(
                cached = { if (force) null else withContext(io) { service.cachedLocal() } },
                fresh = { withContext(io) { service.local() } },
            ).collect { screen ->
                if (force && screen !is ScreenState.Ready && _state.value.localRows != null) return@collect
                _state.update { it.copy(local = screen) }
                if (screen is ScreenState.Ready) adoptLeafRows(LibraryLeaf.Local, screen.data)
            }
            // The quota bar is THIS leaf's own request, never the library's.
            if (!force) {
                runCatching { withContext(io) { service.cachedUsage() } }
                    .getOrNull()
                    ?.let { usage -> _state.update { it.copy(usage = usage) } }
            }
            runCatching { withContext(io) { service.usage() } }
                .onSuccess { usage -> _state.update { it.copy(usage = usage) } }
        }
    }

    /**
     * « Téléchargés »: one read of the device's store. It runs on every open of
     * the leaf and whenever the downloads change (`Library.svelte` re-reads on
     * `$downloads`), and keeps what it showed while it reads, so a download that
     * lands never blinks the list back to a skeleton. Nothing asks the network.
     */
    fun refreshDownloaded() {
        if (downloadedJob?.isActive == true) return
        downloadedJob = scope.launch {
            val screen: ScreenState<LibraryRows> = try {
                ScreenState.Ready(withContext(io) { service.downloads() })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (_state.value.downloadedRows != null) return@launch
                ScreenState.Failed(failure.message ?: "Les téléchargements n'ont pas pu se lire") { refreshDownloaded() }
            }
            _state.update { it.copy(downloaded = screen) }
            if (screen is ScreenState.Ready) adoptLeafRows(LibraryLeaf.Downloaded, screen.data)
        }
    }

    private fun loadUnavailable(force: Boolean = false) {
        if (!force && (unavailableJob?.isActive == true || _state.value.unavailableRows != null)) return
        askedAt[LibraryLeaf.Unavailable] = clock()
        unavailableJob?.cancel()
        unavailableJob = scope.launch {
            screenFlow(
                cached = { if (force) null else withContext(io) { service.cachedUnavailable() } },
                fresh = { withContext(io) { service.unavailable() } },
            ).collect { screen ->
                // A reload after a deletion keeps the rows on screen until the
                // new list lands: no skeleton flash over a list that was there.
                if (force && screen !is ScreenState.Ready) return@collect
                // The places come from the SAME copy the rows were read from.
                val places = if (screen is ScreenState.Ready) {
                    withContext(io) { runCatching { service.unavailablePlaces() }.getOrDefault(emptyList()) }
                } else {
                    _state.value.unavailablePlaces
                }
                _state.update { state ->
                    val keys = (screen as? ScreenState.Ready)?.data?.let { rows ->
                        rows.window(0, rows.len()).mapTo(HashSet()) { it.key }
                    }
                    state.copy(
                        unavailable = screen,
                        unavailablePlaces = places,
                        // The server's word: a replacement it refused is back.
                        deadDropped = if (screen is ScreenState.Ready && !screen.stale) emptySet() else state.deadDropped,
                        // A row gone from the list leaves the selection too.
                        deadSelected = if (keys == null) state.deadSelected else state.deadSelected.filterTo(HashSet()) { it in keys },
                    )
                }
            }
        }
    }

    // -- « Indisponibles »: select, then delete (`UnavailableList.svelte`) ------

    /** One row's box. */
    fun toggleDead(key: String) {
        if (_state.value.deadProgress != null) return
        _state.update { state ->
            val next = if (key in state.deadSelected) state.deadSelected - key else state.deadSelected + key
            state.copy(deadSelected = next, deadConfirming = false)
        }
    }

    /**
     * `stores.js#resolvedUnavailable`: a title replaced or deleted from its sheet
     * leaves « Indisponibles » at once (the core took its mark off the row).
     */
    fun dropSettledDead() {
        val rows = _state.value.unavailableRows ?: return
        val gone = rows.allRows().filter { !it.unavailable }.map { it.key }
        if (gone.isEmpty() || _state.value.deadDropped.containsAll(gone)) return
        _state.update { it.copy(deadDropped = it.deadDropped + gone, deadSelected = it.deadSelected - gone.toSet()) }
    }

    /** The bar's box: every row, or none. */
    fun toggleAllDead() {
        val rows = _state.value.unavailableRows ?: return
        if (_state.value.deadProgress != null) return
        val all = rows.window(0, rows.len()).mapTo(HashSet()) { it.key } - _state.value.deadDropped
        _state.update { state ->
            state.copy(
                deadSelected = if (all.isNotEmpty() && state.deadSelected.containsAll(all)) emptySet() else all,
                deadConfirming = false,
            )
        }
    }

    /** The system's back, on what [State.opened] says is open. */
    fun closeOpened() {
        val state = _state.value
        when (state.opened) {
            Opened.Organizer -> closeOrganizer()
            Opened.Confirming -> cancelDeadDelete()
            Opened.Selection -> _state.update { it.copy(deadSelected = emptySet()) }
            Opened.Filter -> when (state.leaf) {
                LibraryLeaf.Favorites -> filterFavorites("")
                LibraryLeaf.Artists -> filterArtists("")
                LibraryLeaf.Albums -> filterAlbums("")
                LibraryLeaf.Playlists -> filterPlaylists("")
                else -> filterLeaf(state.leaf, "")
            }
            null -> Unit
        }
    }

    fun cancelDeadDelete() = _state.update { it.copy(deadConfirming = false) }

    /**
     * « Supprimer », then « Confirmer » (`deleteSelected`): batches of
     * [DELETE_CHUNK] keys (the server's cap), each a job polled every 700 ms
     * until it ends. The server re-checks each title against both sources: what
     * it keeps (archived, playable again) and what it cannot confirm get their
     * own sentence, never a bare count. The list is read again once, at the end.
     */
    fun deleteDead() {
        val start = _state.value
        if (start.deadSelected.isEmpty() || start.deadProgress != null) return
        if (!start.deadConfirming) {
            _state.update { it.copy(deadConfirming = true) }
            return
        }
        val ids = start.deadSelected.toList()
        _state.update { it.copy(deadConfirming = false, deadProgress = 0 to ids.size) }
        scope.launch {
            val end = deleteInChunks(ids)
            _state.update { it.copy(deadProgress = null, deadStalled = false, deadSelected = emptySet()) }
            deletionToasts(end.deleted.size, end.kept, end.failed).forEach(toast)
            // The truth, now that the server is done: an end that could not be
            // read may have deleted, and a verdict it cleared leaves the list.
            loadUnavailable(force = true)
            if (end.deleted.isNotEmpty()) {
                // The favourites may have held them (`loadFavorites(true)`).
                favoritesJob?.cancel()
                _state.update { it.copy(favorites = ScreenState.Loading) }
                if (_state.value.leaf == LibraryLeaf.Favorites) loadFavorites()
            }
        }
    }

    // -- « Indisponibles » on a wide screen: the safest stand-ins inline -------

    private val suggestionsWaiting = ArrayDeque<String>()
    private var suggestionsInFlight = 0
    private val suggestionsSeen = HashSet<String>()

    /**
     * A row came near the screen for the FIRST time (the web's
     * IntersectionObserver unobserves a row once it fired): its stand-ins are
     * asked. Scrolling it away and back asks nothing; a failure is retried by
     * its « Réessayer » ([wantSuggestions]), never by a scroll.
     */
    fun showSuggestions(key: String) {
        if (!suggestionsSeen.add(key)) return
        wantSuggestions(key)
    }

    /**
     * `UnavailableList.svelte#want`: a row's safest
     * stand-ins are asked ONCE — the rows on screen only, [SUGGESTIONS_IN_FLIGHT]
     * at a time, so a 300-row list is not 300 searches on open (rule 3). A
     * failure is not an answer about the title (Deezer unreachable, offline): it
     * stays retryable.
     */
    fun wantSuggestions(key: String) {
        val have = _state.value.deadSuggestions[key]
        if (have != null && !have.failed) return
        _state.update { it.copy(deadSuggestions = it.deadSuggestions + (key to DeadSuggestions())) }
        suggestionsWaiting.addLast(key)
        pumpSuggestions()
    }

    private fun pumpSuggestions() {
        while (suggestionsInFlight < SUGGESTIONS_IN_FLIGHT && suggestionsWaiting.isNotEmpty()) {
            val key = suggestionsWaiting.removeFirst()
            suggestionsInFlight++
            scope.launch {
                try {
                    val answer = try {
                        DeadSuggestions(candidates = withContext(io) { service.bestReplacements(key, SUGGESTIONS_BEST) })
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        DeadSuggestions(failed = true)
                    }
                    _state.update { it.copy(deadSuggestions = it.deadSuggestions + (key to answer)) }
                } finally {
                    suggestionsInFlight--
                    pumpSuggestions()
                }
            }
        }
    }

    /**
     * An inline « Remplacer » (`UnavailableList.svelte#pick` →
     * `lib/replace.js#applyReplacement`): ONE `POST /api/replace`, the web's
     * sentence, the row leaves the list at once, and the job is followed to its
     * end (« Mis à jour dans … », then the list is read again).
     */
    fun pickSuggestion(row: TrackRow, candidate: uniffi.nz_ffi.ReplaceCandidate) {
        val key = row.key
        if (key in _state.value.deadReplacing || key in _state.value.deadDropped) return
        _state.update { it.copy(deadReplacing = it.deadReplacing + key) }
        writes.launch {
            try {
                val report = withContext(io) { service.replace(key, candidate.id) }
                toast(
                    if (candidate.title == row.title && candidate.album.isNotBlank()) {
                        "« ${row.title} » remplacé par la version de « ${candidate.album} »"
                    } else {
                        "« ${candidate.title} » remplace « ${row.title} »"
                    },
                )
                _state.update {
                    it.copy(
                        deadReplacing = it.deadReplacing - key,
                        deadDropped = it.deadDropped + key,
                        deadSelected = it.deadSelected - key,
                    )
                }
                report.job?.let { job -> watchReplacement(job) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(deadReplacing = it.deadReplacing - key) }
                toast(causeText(e).ifBlank { "Le remplacement a échoué" })
            }
        }
    }

    /**
     * `lib/replace.js#watchJob`: the track menu's own watch ([followJobToEnd]), then
     * the end said, or why it could not be read.
     */
    private suspend fun watchReplacement(job: String) {
        when (val end = followJobToEnd(replacePollMs) { withContext(io) { service.replaceStatus(job) } }) {
            is JobEnd.Unread -> toast(end.sentence(causeText))
            is JobEnd.Ended -> if (end.report.ok) {
                end.report.touched()?.let { toast(it) }
                // Only NOW is the server in its new state: the list is read again.
                loadUnavailable(force = true)
            } else {
                toast("Le remplacement a échoué côté serveur")
            }
        }
    }

    /** What became of every title asked: each is in one of the three. */
    private class Deletion {
        val deleted = mutableListOf<String>()
        val kept = mutableListOf<uniffi.nz_ffi.KeptTitle>()

        /** One cause per title still here. */
        val failed = mutableListOf<String>()
    }

    /**
     * `lib/replace.js#deleteInChunks`: one job at a time, followed to its real
     * end — a lost status read is asked again, never taken for its end, and a
     * server busy with other deletions is waited for once. The person's own
     * deletion already running (another device, a tab, or this very chunk whose
     * answer was lost) is followed to its end, what it settled is not sent again,
     * then the rest of this chunk goes.
     */
    private suspend fun deleteInChunks(ids: List<String>): Deletion {
        val out = Deletion()
        for (base in ids.indices step DELETE_CHUNK) {
            val part = ids.subList(base, minOf(base + DELETE_CHUNK, ids.size))
            val want = part.toMutableSet()
            fun giveUp(cause: String) {
                repeat(want.size) { out.failed += cause }
                want.clear()
            }
            // Another deletion ended without saying what it took: what the server
            // no longer has, it took.
            var untold = false
            fun settle(report: uniffi.nz_ffi.MutationReport) {
                report.deleted.forEach { if (want.remove(it)) out.deleted += it }
                report.kept.forEach { if (want.remove(it.id)) out.kept += it }
                report.missing.forEach {
                    if (want.remove(it)) if (untold) out.deleted += it else out.failed += "introuvable sur le serveur"
                }
            }
            fun end(report: uniffi.nz_ffi.MutationReport) {
                settle(report)
                if (!report.ok) giveUp("erreur du serveur" + (report.error?.let { " : $it" } ?: ""))
            }
            try {
                val started = startDeletion(want) { other ->
                    when (val last = other?.let { followDeletion(it, base, ids.size) }) {
                        is JobEnd.Ended -> settle(last.report)
                        else -> untold = true
                    }
                }
                val job = started?.job
                if (job == null) {
                    started?.let(::end)
                    giveUp("erreur du serveur")
                } else {
                    when (val last = followDeletion(job, base, ids.size)) {
                        is JobEnd.Ended -> {
                            end(last.report)
                            giveUp(deletionCause(null, causeText))
                        }
                        is JobEnd.Unread -> giveUp(deletionCause(last.cause, causeText))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (untold && (e as? NzException.Server)?.status?.toInt() == 404) {
                    // Not one of them is left: the other deletion took them all.
                    out.deleted += want
                    want.clear()
                }
                giveUp(deletionCause(e, causeText))
            }
            _state.update { it.copy(deadProgress = minOf(ids.size, base + part.size) to ids.size, deadStalled = false) }
        }
        return out
    }

    /**
     * The job that deletes [want], or `null` when the one before it left nothing
     * to delete. [behind] is told of a deletion of the same person's already
     * running: its job, followed ONCE as the web does, or `null` when the server
     * does not name it, and the chunk is then asked again ever less often.
     */
    private suspend fun startDeletion(
        want: Set<String>,
        behind: suspend (String?) -> Unit,
    ): uniffi.nz_ffi.MutationReport? {
        var busyOnce = false
        var followed = false
        var unnamed = 0
        while (want.isNotEmpty()) {
            try {
                return withContext(io) { service.deleteTracks(want.toList()) }
            } catch (e: NzException.Conflict) {
                val other = e.job
                if (other != null) {
                    if (followed) throw e
                    followed = true
                    behind(other)
                } else {
                    if (unnamed >= UNNAMED_DELETION_TRIES) throw e
                    behind(null)
                    kotlinx.coroutines.delay(minOf(deletePollMs shl minOf(unnamed, 10), UNNAMED_DELETION_MAX_MS))
                    unnamed++
                }
            } catch (e: NzException) {
                val busy = e as? NzException.NotReady
                if (busyOnce || (busy == null && (e as? NzException.Server)?.status?.toInt() != 429)) throw e
                busyOnce = true
                kotlinx.coroutines.delay((busy?.retryAfterS?.toLong()?.takeIf { it > 0 } ?: 10L) * 1000L)
            }
        }
        return null
    }

    /** The job's last word, the done count folded into the bar as it goes. */
    private suspend fun followDeletion(job: String, base: Int, total: Int): JobEnd =
        followJobToEnd(deletePollMs, maxReads = Int.MAX_VALUE, maxMisses = Int.MAX_VALUE) {
            val report = try {
                withContext(io) { service.deleteStatus(job) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(deadStalled = true) }
                throw e
            }
            _state.update {
                it.copy(deadProgress = minOf(total, base + report.done.toInt()) to total, deadStalled = false)
            }
            report
        }

    private fun loadDislikes(force: Boolean = false) {
        if (!force && (dislikesJob?.isActive == true || _state.value.dislikeRows != null)) return
        mark(NzShelf.Dislikes)
        askedAt[LibraryLeaf.Dislikes] = clock()
        dislikesJob?.cancel()
        dislikesJob = scope.launch {
            screenFlow(
                cached = { if (force) null else withContext(io) { service.cachedDislikes() } },
                fresh = { withContext(io) { service.dislikes() } },
            ).collect { screen ->
                if (force && screen !is ScreenState.Ready) return@collect
                _state.update {
                    // A list read again is the server's word, but for a removal
                    // it has not heard of yet.
                    val gone = if (screen is ScreenState.Ready) it.dislikesGone intersect dislikesLeaving else it.dislikesGone
                    it.copy(dislikes = screen, dislikesGone = gone)
                }
            }
        }
    }

    /** Whether [row] shows a filled heart: the person's last tap, else the row. */
    fun liked(row: TrackRow): Boolean =
        fr.neezer.mobile.bridge.NzLikes.liked(row.key, _state.value.likedOverride[row.key] ?: row.liked)

    /**
     * A row's heart (`TrackRow.svelte`'s `.fav`): the glyph flips in the same
     * frame, then one write. A refusal flips it back and says why, with
     * « Réessayer » doing the SAME write.
     */
    fun toggleLike(row: TrackRow) {
        val next = !liked(row)
        _state.update { it.copy(likedOverride = it.likedOverride + (row.key to next)) }
        // Every heart of this title (the player, the other lists) follows now.
        fr.neezer.mobile.bridge.NzLikes.touch(row.key, next)
        writes.launch {
            try {
                withContext(io) { service.setLiked(row.key, next) }
                // `toggleFavorite`: said for the last tap only; the row just left the list.
                if (liked(row) == next) toast(if (next) "Ajouté aux favoris" else "Retiré des favoris")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A newer tap on this heart owns it: only the latest refusal
                // puts it back (the core's write lane sends that tap last).
                if (liked(row) != next) return@launch
                _state.update { it.copy(likedOverride = it.likedOverride + (row.key to !next)) }
                fr.neezer.mobile.bridge.NzLikes.touch(row.key, !next)
                NzToasts.show(
                    text = if (next) "Impossible d'ajouter aux favoris : ${NzErrors.text(e)}" else "Impossible de retirer des favoris : ${NzErrors.text(e)}",
                    actionLabel = "Réessayer",
                    onAction = { toggleLike(row) },
                )
            }
        }
    }

    /** The removals on their way to the server. */
    private val dislikesLeaving = HashSet<String>()

    /**
     * « Retirer » on « Je n'aime pas » (`DislikedTracks.svelte#remove`): the row
     * leaves at once, ONE `POST /api/dislike {on:false}`, no read after it. A
     * refusal puts the row back where it was and says why. One removal never
     * waits for another.
     */
    fun removeDislike(row: TrackRow) {
        if (!dislikesLeaving.add(row.key)) return
        _state.update { it.copy(dislikesGone = it.dislikesGone + row.key) }
        writes.launch {
            try {
                withContext(io) { service.removeDislike(row.key) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(dislikesGone = it.dislikesGone - row.key) }
                toast("Impossible de retirer ce titre : ${NzErrors.text(e)}")
            } finally {
                dislikesLeaving.remove(row.key)
            }
        }
    }

    /**
     * « Télécharger la liste » of the favourites (`Library.svelte#archiveFavorites`):
     * the SERVER archives the whole list, whatever the search shows.
     */
    fun archiveFavorites() {
        if (_state.value.archiving) return
        _state.update { it.copy(archiving = true) }
        writes.launch {
            try {
                val outcome = withContext(io) {
                    fr.neezer.mobile.feature.playlist.archiveInLots(
                        ids = service.favoritesArchiveRefs(),
                        send = service::archiveTracks,
                        cause = { NzErrors.text(it) },
                    )
                }
                toast(outcome.text)
            } finally {
                _state.update { it.copy(archiving = false) }
            }
        }
    }

    companion object {
        /** `Library.svelte#organizeContainer`: the folders themselves. */
        const val CONTAINER_FOLDERS = "folders"

        /** `Library.svelte#organizeContainer`: « Sans dossier ». */
        const val CONTAINER_ROOT = "root"

        /** `actions.js#OFFLINE_FOLDERS`: a folder write refused before it leaves. */
        const val OFFLINE_FOLDERS = "Hors ligne : impossible de modifier les dossiers"

        /** `actions.js#FAVORITES_FRESH_AGE`: a list younger than this is not asked again. */
        const val FRESH_MS = 60_000L

        /** How long the deletion's « Annuler » stays (`toasts.push(…, 8000, …)`). */
        const val UNDO_LINGER_MS = 8_000L

        /** `Player.svelte`'s context kinds: what the queue's refill reads. */
        const val CONTEXT_FAVORITES = "favorites"
        const val CONTEXT_LOCAL = "local"

        /** `{ kind: "downloads" }`, the SPA's context for this leaf's queue. */
        const val CONTEXT_DOWNLOADS = "downloads"
        const val CONTEXT_UNAVAILABLE = "unavailable"

        /** The server's cap per `POST /api/tracks/delete`. */
        const val DELETE_CHUNK = 200

        /** `lib/jobpoll.js`'s longest gap; this many of them is about a quarter of an hour. */
        const val UNNAMED_DELETION_MAX_MS = 15_000L
        const val UNNAMED_DELETION_TRIES = 60

        /** `UnavailableList.svelte#MAX_IN_FLIGHT`: two rows asked at a time. */
        const val SUGGESTIONS_IN_FLIGHT = 2

        /** `api.bestReplacements(id, n = 2)`: the `?best=` the web sends. */
        const val SUGGESTIONS_BEST = 2

        const val CONTEXT_DISLIKES = "dislikes"
    }
}

/**
 * One dead row's inline stand-ins (`UnavailableList.svelte`'s `sugg` entry):
 * `candidates == null && !failed` while it is asked; an empty list is « Pas de
 * correspondance sûre »; [failed] is « Suggestions indisponibles » + « Réessayer ».
 */
data class DeadSuggestions(
    val candidates: List<uniffi.nz_ffi.ReplaceCandidate>? = null,
    val failed: Boolean = false,
)

/** The library's counters: « 1 titre », « 12 titres », « 8 000 titres ». */
internal fun plural(count: Int, one: String, many: String): String =
    fr.neezer.mobile.designsystem.nzCount(count, one, many)

/** `Library.svelte#cardSubtitle`: an owner and a count for a shared list. */
internal fun cardSubtitle(row: PlaylistRow): String {
    val tracks = plural(row.tracks.toInt(), "titre", "titres")
    return if (row.role != "owner" && row.role.isNotEmpty() && row.owner.isNotEmpty()) {
        "${row.owner} · $tracks"
    } else {
        tracks
    }
}

/** `fold` in `Library.svelte`: accents and case, the way the SPA filters names. */
internal fun fold(text: String): String =
    java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")
        .lowercase()

/** The playlists one container holds, in the tree's order. */
internal fun containerPlaylists(tree: LibraryTree, folder: String?): List<PlaylistRow> =
    tree.playlists.filter { it.folderId == folder }

internal fun rootPlaylists(tree: LibraryTree): List<PlaylistRow> = containerPlaylists(tree, null)

/** `orderFolders`, locally: the ids' order, then anything they did not name. */
internal fun orderFoldersLocally(tree: LibraryTree, ids: List<String>): LibraryTree {
    val byId = tree.folders.associateBy { it.id }
    val folders = ids.mapNotNull { byId[it] } + tree.folders.filter { it.id !in ids }
    return tree.copy(folders = folders)
}

/** `orderContainer`, locally: the named rows in that order, then the rest. */
internal fun orderContainerLocally(
    tree: LibraryTree,
    folder: String?,
    ids: List<String>,
): LibraryTree {
    val inside = containerPlaylists(tree, folder)
    val ordered = ids.mapNotNull { id -> inside.firstOrNull { it.id == id } } +
        inside.filter { it.id !in ids }
    val outside = tree.playlists.filter { it.folderId != folder }
    return tree.copy(playlists = outside + ordered)
}

/** `movePlaylistTo`, locally: the row joins the END of the destination. */
internal fun moveLocally(
    tree: LibraryTree,
    playlistId: String,
    folder: String?,
    ids: List<String>,
): LibraryTree {
    val moved = tree.playlists.firstOrNull { it.id == playlistId } ?: return tree
    val destination = ids.mapNotNull { id ->
        if (id == playlistId) {
            moved.copy(folderId = folder)
        } else {
            tree.playlists.firstOrNull { it.id == id }?.copy(folderId = folder)
        }
    }
    val outside = tree.playlists.filter { row -> destination.none { it.id == row.id } }
    return tree.copy(playlists = outside + destination)
}

/**
 * A refused move to [folder], taken back from the tree as it is [now]: only that
 * playlist goes back where [before] had it, whatever else was done since. Moved
 * again meanwhile, it stays: that move is the person's last word.
 */
internal fun moveBack(now: LibraryTree, before: LibraryTree, playlistId: String, folder: String?): LibraryTree {
    val row = now.playlists.firstOrNull { it.id == playlistId } ?: return now
    if (row.folderId != folder) return now
    val home = before.playlists.firstOrNull { it.id == playlistId }?.folderId
        ?.takeIf { id -> now.folders.any { it.id == id } }
    val at = containerPlaylists(before, home).indexOfFirst { it.id == playlistId }
    val ids = containerPlaylists(now, home).map { it.id }.toMutableList()
    ids.add(if (at < 0) ids.size else at.coerceAtMost(ids.size), playlistId)
    return moveLocally(now, playlistId, home, ids)
}

/**
 * The whole list in the order it was opened, search and sort ignored: what
 * « Tout lire » and « Mélanger » play, at 0 requests (the web's `playOffline`,
 * `playLocal`, `playFavorites`).
 */
internal fun LibraryRows.sourceRows(): List<TrackRow> {
    val total = sourceLen()
    if (total <= 0) return emptyList()
    val rows = ArrayList<TrackRow>(total)
    var start = 0
    while (start < total) {
        val page = sourceWindow(start, minOf(128, total - start))
        if (page.isEmpty()) break
        rows += page
        start += page.size
    }
    return rows
}

/** What the screen shows, for a tap on a row: that list, from there. */
internal fun LibraryRows.allRows(): List<TrackRow> {
    val total = len()
    if (total <= 0) return emptyList()
    val rows = ArrayList<TrackRow>(total)
    var start = 0
    while (start < total) {
        val page = window(start, minOf(128, total - start))
        if (page.isEmpty()) break
        rows += page
        start += page.size
    }
    return rows
}

/** What is open over a leaf of the library, topmost first. */
enum class Opened { Organizer, Confirming, Selection, Filter }

/** « Sans dossier »'s destination row in « Déplacer vers » (`FolderOptionView`). */
internal fun rootFolderOption(state: LibraryModel.State): FolderOptionView =
    FolderOptionView(id = "", title = "Sans dossier", count = state.rootCount)

/**
 * What a deletion says (`UnavailableList.svelte#deleteSelected`'s three
 * toasts): what went, what the server kept and why, and every other title that
 * is still here, grouped by its own cause.
 */
internal fun deletionToasts(deleted: Int, kept: List<uniffi.nz_ffi.KeptTitle>, failed: List<String>): List<String> {
    val out = mutableListOf<String>()
    if (deleted > 0) {
        out += nzCount(deleted, "titre retiré", "titres retirés") + " de la bibliothèque"
    }
    val why = mapOf("archived" to "archivé sur le serveur", "playable" to "de nouveau lisible à la source")
    val playable = kept.filter { it.reason in why }
    if (playable.isNotEmpty()) {
        out += if (playable.size == 1) {
            "1 titre conservé : ${why.getValue(playable[0].reason)}"
        } else {
            "${nzNumber(playable.size)} titres conservés : ils sont en fait lisibles"
        }
    }
    val causes = kept.filter { it.reason !in why }.map { keptCause(it.reason) } + failed
    for ((cause, n) in causes.groupingBy { it }.eachCount()) {
        out += nzCount(n, "titre non supprimé", "titres non supprimés") + " : $cause"
    }
    return out
}

/** `UnavailableList.svelte#KEPT_CAUSE`. */
private fun keptCause(reason: String): String = when (reason) {
    "no provider" -> "la source est désactivée, impossible de vérifier qu'ils ont disparu"
    "unknown track" -> "titre introuvable sur le serveur"
    "error" -> "erreur du serveur pendant la suppression"
    else -> "la source n'a pas pu confirmer qu'ils ont disparu, réessaie plus tard"
}

/** `lib/replace.js#deletionCause`: why a request of the deletion failed. */
internal fun deletionCause(cause: Throwable?, causeText: (Throwable) -> String): String {
    val status = (cause as? NzException.Server)?.status?.toInt()
    return when {
        cause == null || cause is NzException.Offline || cause is NzException.Timeout ->
            "le serveur ne répond pas (réseau)"
        cause is NzException.Session || status == 401 -> "session expirée : reconnecte-toi"
        status == 403 -> "accès refusé"
        status == 404 -> "le serveur a perdu la suppression en cours (redémarrage ?)"
        cause is NzException.Conflict || status == 409 -> "une autre suppression est déjà en cours"
        cause is NzException.NotReady || status == 429 -> "le serveur est occupé par d'autres suppressions"
        status != null && status >= 500 -> "erreur du serveur (HTTP $status)"
        else -> causeText(cause)
    }
}
