package fr.neezer.mobile.feature.discovery

import fr.neezer.mobile.bridge.LateStart
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzLibrary
import fr.neezer.mobile.bridge.NzShelf
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.bridge.heartWrite
import fr.neezer.mobile.bridge.keptAfterFailure
import fr.neezer.mobile.bridge.said
import fr.neezer.mobile.bridge.screenFlow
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.ReleaseGroupData
import uniffi.nz_ffi.ReleaseRowData
import uniffi.nz_ffi.ReleaseShelfData
import uniffi.nz_ffi.ReleasesData
import uniffi.nz_ffi.TrackRow

/**
 * Nouveautés' state machine (lot MB14), ported from `routes/Releases.svelte`.
 *
 * Every rule the page taught is here, and the whole thing is plain Kotlin over
 * [DiscoveryService] and [PlayPort] — `ReleasesModelTest` proves each one on the
 * JVM with a fake, no JNA, no `.so`, no device:
 *
 * - **The device's feed paints first, the network replaces it** (`screenFlow`):
 *   a warm open shows what the last visit kept and refreshes behind it; a dead
 *   link keeps it with « Hors ligne · version mémorisée »; with nothing, the
 *   cause and « Réessayer » (rule 3).
 * - **A card click costs nothing**: a shelf page and a group's titles are read
 *   from the feed already in memory (`ReleaseShelf.svelte`'s module scope), so
 *   the tap is answered in the frame.
 * - **"Toutes les sorties" is a view state**, remembered across the traversal
 *   the way the SPA's `lib/nav.js` remembers it.
 * - **One request for the whole screen**: `GET /releases` (and the badge's
 *   `POST /releases/seen` only when something is unseen).
 */
class ReleasesModel(
    private val service: DiscoveryService,
    private val player: PlayPort,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = ::discToast,
    /**
     * Where « Ajouter aux favoris » runs: the process's scope, so leaving the
     * page under the request never cancels it after the core flipped its copy
     * (audit 2026-12-03, finding 3). A test hands in its own.
     */
    private val writes: CoroutineScope = NzWrites.scope,
) {
    data class State(
        /** What to draw: loading, the feed (with the cache flag), or the cause. */
        val screen: ScreenState<ReleasesData> = ScreenState.Loading,
        /** "Toutes les sorties" is open. */
        val showAll: Boolean = false,
        /** The groups whose titles are shown, by release id. */
        val opened: Set<String> = emptySet(),
        /** The group whose titles are being read from the feed. */
        val opening: String? = null,
        /** A group's rows, once asked for (the handle's first page is drawn). */
        val groupRows: Map<String, List<TrackRow>> = emptyMap(),
        /** Releases put in the favourites this visit (`Releases.svelte#saved`). */
        val saved: Set<String> = emptySet(),
    ) {
        val data: ReleasesData? get() = (screen as? ScreenState.Ready)?.data

        val stale: Boolean get() = screen.keptAfterFailure

        val shelves: List<ReleaseShelfData> get() = data?.shelves.orEmpty()

        val groups: List<ReleaseGroupData> get() = data?.groups.orEmpty()

        val others: List<ReleaseRowData> get() = data?.others.orEmpty()

    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var loading: Job? = null

    init {
        // « Je n'aime pas » accepted: the server filters the feed, read it again
        // behind what is drawn (a 304 costs nothing, a failure changes nothing).
        scope.launch { NzLibrary.changes(NzShelf.Dislikes).collect { reread() } }
    }

    private suspend fun reread() {
        if (_state.value.screen !is ScreenState.Ready) return
        val fresh = try {
            withContext(io) { service.releases() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        _state.update { it.copy(screen = ScreenState.Ready(fresh), groupRows = emptyMap(), opened = emptySet()) }
    }

    /** Reads the feed: the device's copy, then the server's own answer. */
    fun load() {
        if (loading?.isActive == true) return
        // Back on the page: it is drawn already. A copy kept after a failure asks again.
        if (_state.value.screen is ScreenState.Ready && !_state.value.stale) return
        loading = scope.launch {
            screenFlow(
                cached = { withContext(io) { service.cachedReleases() } },
                fresh = { withContext(io) { service.releases() } },
            ).collect { screen ->
                _state.update { state ->
                    val all = (screen as? ScreenState.Ready)?.data
                    state.copy(
                        screen = screen,
                        showAll = state.showAll ||
                            (all != null && all.shelves.isEmpty() && all.releaseTotal > 0u),
                    )
                }
            }
        }
    }

    /** « Réessayer », from the failure block. */
    fun retry() {
        val failed = _state.value.screen as? ScreenState.Failed ?: return
        failed.retry()
    }

    /** "Toutes les sorties": the SPA's `toggleAll`, remembered across the trip. */
    fun toggleAll() = _state.update { it.copy(showAll = !it.showAll) }

    /**
     * A per-release disclosure: the group's titles are read from the kept feed
     * when first opened — no request, and the window is only the first page.
     */
    fun toggleGroup(id: String) {
        val opened = _state.value.opened
        if (opened.contains(id)) {
            _state.update { it.copy(opened = opened - id) }
            return
        }
        if (_state.value.groupRows.containsKey(id)) {
            _state.update { it.copy(opened = opened + id) }
            return
        }
        _state.update { it.copy(opened = opened + id, opening = id) }
        scope.launch {
            val rows = withContext(io) { runCatching { service.releaseGroupTracks(id).window(0, 64) }.getOrDefault(emptyList()) }
            _state.update {
                it.copy(opening = null, groupRows = it.groupRows + (id to rows))
            }
        }
    }

    /** « Tout lire · N »: every new title, from the first. */
    fun playAll() {
        val count = _state.value.data?.trackCount?.toInt() ?: 0
        if (count == 0) return
        starts.begin(CONTEXT_RELEASES, player, ::notStarted) { player ->
            val rows = withContext(io) { service.releasesTracks() }
            // `rows.all()` pages through FFI: off the main thread, like the read.
            player.playList(withContext(io) { rows.all() }, 0, CONTEXT_RELEASES, "")
        }
    }

    /**
     * A release's heart (`favoriteGroup`): it answers at once (rule 4) and a
     * second tap takes it back, as every heart of the app.
     */
    fun favoriteGroup(group: ReleaseGroupData) {
        val key = group.release.key
        val on = key !in _state.value.saved
        fun paint(on: Boolean) = _state.update { it.copy(saved = if (on) it.saved + key else it.saved - key) }
        paint(on)
        writes.launch {
            val heart = heartWrite(io, on) { service.favoriteRelease(group.release, on) } ?: return@launch
            // Tapped again since the answer: that tap draws its own.
            if ((key in _state.value.saved) == on) paint(heart.on)
            toast(heart.said())
        }
    }

    /** One release's « Lire »: its own titles, from its first (`context:{album,id}`). */
    fun playGroup(group: ReleaseGroupData) = playGroupAt(group, 0)

    /** A row of an open group: the same queue, started at that title. */
    fun playGroupAt(group: ReleaseGroupData, start: Int) {
        starts.begin("${group.release.key}:$start", player, ::notStarted) { player ->
            val rows = withContext(io) { service.releaseGroupTracks(group.release.key) }
            if (rows.len() == 0) {
                if (player.stillChosen()) toast("Cette sortie n'a pas encore ses titres.")
                return@begin
            }
            player.playList(withContext(io) { rows.all() }, start, CONTEXT_ALBUM, group.release.key)
        }
    }

    private val starts = LateStart<PlayPort>(scope)

    private fun notStarted(cause: Exception) = toast("La lecture n'a pas pu démarrer : ${NzErrors.text(cause)}")

    companion object {
        const val CONTEXT_RELEASES = "releases"
        const val CONTEXT_ALBUM = "album"
    }
}

/**
 * One shelf's page (lot MB14), ported from `routes/ReleaseShelf.svelte`.
 *
 * It is a read-only sibling of a playlist: a banner, its facts, « Lire » and
 * « Mélanger », then the windowed titles with a search and a sort. A card click
 * reaches it with the feed already in memory, so its first paint costs no
 * request; only a deep link asks (`loadFeed`).
 */
class ReleaseShelfModel(
    private val kind: String,
    private val service: DiscoveryService,
    private val player: PlayPort,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = ::discToast,
) {
    data class State(
        val screen: ScreenState<ShelfPage> = ScreenState.Loading,
        val query: String = "",
        /** `SORTS`'s key: `default`, `title`, `artist`, `album`, `duration`, `added`. */
        val sort: String = SORT_DEFAULT,
        val descending: Boolean = false,
        /** The rows the list currently paints (one page, filtered and sorted). */
        val rows: List<TrackRow> = emptyList(),
        /** How many rows the filter left, which the handle owns. */
        val rowCount: Int = 0,
        /**
         * Moves each time the handle was re-filtered or re-sorted: the screen's
         * window is rebuilt on it (its pages belong to the previous order).
         */
        val wake: Long = 0,
    ) {
        val page: ShelfPage? get() = (screen as? ScreenState.Ready)?.data

        val stale: Boolean get() = screen.keptAfterFailure

        val searching: Boolean get() = query.isNotBlank()
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var loading: Job? = null

    /** The ONE live re-projection: a newer search, sort or arrow cancels the last. */
    private var rowsJob: Job? = null

    /**
     * The handle is one shared object: a filter, a sort, a window and a whole
     * read never interleave. Without it a slow « v » finishing after « voisin »
     * left the handle filtered on « v » under the box that says « voisin »
     * (audit 2026-12-03, finding 15).
     */
    private val handleLock = Mutex()

    init {
        scope.launch {
            NzLibrary.changes(NzShelf.Dislikes).collect {
                if (_state.value.page == null) return@collect
                val page = try {
                    withContext(io) { freshPage() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    return@collect
                }
                _state.update { it.copy(screen = ScreenState.Ready(page)) }
                refresh()
            }
        }
    }

    fun load() {
        if (loading?.isActive == true) return
        loading = scope.launch {
            screenFlow(
                cached = { withContext(io) { service.releaseShelf(kind) } },
                fresh = { withContext(io) { freshPage() } },
            ).collect { screen ->
                _state.update { it.copy(screen = screen) }
                if (screen is ScreenState.Ready) refresh()
            }
        }
    }

    fun retry() {
        val failed = _state.value.screen as? ScreenState.Failed ?: return
        failed.retry()
    }

    /**
     * A deep link: the SPA asks the feed, then builds the shelf from it
     * (`ReleaseShelf.svelte#load`). One screen open, the SPA's own requests.
     */
    private suspend fun freshPage(): ShelfPage {
        service.releases()
        return service.releaseShelf(kind)
            ?: throw IllegalStateException("Cette sélection n'a pas pu être chargée.")
    }

    /** The search box: the handle folds (`appcore::fold`), accents included. */
    fun search(query: String) {
        _state.update { it.copy(query = query) }
        refresh()
    }

    /** `SORTS`'s picker, and the arrow that reverses it. */
    fun sort(by: String) {
        _state.update { it.copy(sort = by) }
        refresh()
    }

    fun reverse() {
        _state.update { it.copy(descending = !it.descending) }
        refresh()
    }

    /**
     * « Lire »: the WHOLE shelf, in the order it is shown — every row of the
     * handle (pages of 128), not the 64 the list drew first (a 400-title shelf
     * queued 64).
     */
    fun playAll() = playShelf(from = null, shuffled = false)

    /** « Mélanger »: the same whole shelf, shuffled by the player's own shuffle. */
    fun shuffle() = playShelf(from = null, shuffled = true)

    /** One row of the list: the whole shelf, from that row; its ⋯ is MB10's menu (the entry's). */
    fun playRow(row: TrackRow) = playShelf(from = row, shuffled = false)

    fun queueNext(row: TrackRow) = player.playNext(row)

    private fun playShelf(from: TrackRow?, shuffled: Boolean) {
        val page = _state.value.page ?: return
        if (_state.value.rowCount == 0) return
        val player = player.atTap()
        scope.launch {
            // Under the lock: never a page read halfway through a re-filter.
            val rows = handleLock.withLock { withContext(io) { page.rows.all() } }
            if (rows.isEmpty()) return@launch
            if (shuffled) {
                player.shuffleList(rows, CONTEXT_RELEASES, kind)
            } else {
                val start = if (from == null) 0 else rows.indexOfFirst { it.key == from.key }.coerceAtLeast(0)
                player.playList(rows, start, CONTEXT_RELEASES, kind)
            }
        }
    }

    /** One live re-projection: the previous one is cancelled, its answer dropped. */
    private fun refresh() {
        rowsJob?.cancel()
        rowsJob = scope.launch { refreshRows() }
    }

    /**
     * The list as the toolbar leaves it: the handle folds the search
     * (`appcore::fold`, accents included), sorts, then hands one PAGE back —
     * the list's first 64 rows, never 400 records. The screen windows the rest
     * from the same handle as the list is scrolled (it drew only these 64
     * before: a 400-title shelf showed 64).
     *
     * The query, sort and direction are read once the handle is ours, and the
     * answer is painted only if they are still what the toolbar shows: a
     * result always belongs to the query that asked for it.
     */
    private suspend fun refreshRows() {
        val page = _state.value.page ?: return
        handleLock.withLock {
            val asked = _state.value
            val (count, rows) = withContext(io) {
                val filtered = page.rows.filter(asked.query)
                page.rows.sort(sortKey(asked.sort), asked.descending)
                filtered to page.rows.window(0, PAGE)
            }
            val now = _state.value
            if (now.page !== page || now.query != asked.query || now.sort != asked.sort ||
                now.descending != asked.descending
            ) {
                return@withLock
            }
            _state.update { it.copy(rows = rows, rowCount = count, wake = it.wake + 1) }
        }
    }

    companion object {
        const val CONTEXT_RELEASES = "releases"
        const val PAGE = 64
        const val SORT_DEFAULT = "default"

        /** `lib/tracklist.js#SORTS`, in its own order and with its own words. */
        val SORTS: List<Pair<String, String>> = listOf(
            SORT_DEFAULT to "Ordre par défaut",
            "title" to "Titre",
            "artist" to "Artiste",
            "album" to "Album",
            "duration" to "Durée",
            "added" to "Ajouté",
        )

        fun sortKey(key: String): uniffi.nz_ffi.SortKey = when (key) {
            "title" -> uniffi.nz_ffi.SortKey.TITLE
            "artist" -> uniffi.nz_ffi.SortKey.ARTIST
            "album" -> uniffi.nz_ffi.SortKey.ALBUM
            "duration" -> uniffi.nz_ffi.SortKey.DURATION
            "added" -> uniffi.nz_ffi.SortKey.ADDED
            else -> uniffi.nz_ffi.SortKey.POSITION
        }
    }
}

/** A shelf's title and copy, by kind (`Releases.svelte#SHELF_COPY`'s fallback). */
fun shelfKindOrFirst(kind: String): String = if (kind == "discovery") "discovery" else "artists"

/** `discToast`: one place for the failure sentences this lot raises. */
fun discToast(message: String) {
    fr.neezer.mobile.designsystem.NzToasts.show(message)
}
