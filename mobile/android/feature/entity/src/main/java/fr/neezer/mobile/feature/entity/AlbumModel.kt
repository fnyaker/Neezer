package fr.neezer.mobile.feature.entity

import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.bridge.heartWrite
import fr.neezer.mobile.bridge.keptAfterFailure
import fr.neezer.mobile.bridge.screenFlow
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.designsystem.nzCount
import fr.neezer.mobile.designsystem.nzSpan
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
import uniffi.nz_ffi.TrackRow

/**
 * The album page's state machine (lot MB7), `routes/Album.svelte` ported.
 *
 * - **The copy paints, the request replaces it** (`screenFlow`): the sleeve and
 *   the tracklist are there in the first frame on a revisit, and a dead link
 *   keeps them with « Hors ligne · version mémorisée ».
 * - **The provider's remainder is asked after the page**, once, and only for a
 *   library album (`#load`): its refusal is the page's own sentence
 *   (« … est injoignable : la suite de l'album n'est pas affichée. »), never
 *   a failed album.
 * - **« Lire » plays the rows the page already has** — no request, exactly what
 *   `playQueue(data.tracks, 0, …)` does — and « Mélanger » is the same queue
 *   shuffled once (`shufflePlay`).
 * - **The heart answers before its request** and rolls back with a toast.
 */
class AlbumModel(
    private val service: AlbumService,
    private val player: EntityPlayer,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = { NzToasts.show(it) },
    /**
     * Where the heart's write runs: the process's scope, so « retour » right
     * after the tap never cancels it mid-flight (the core had already flipped
     * its copy; audit 2026-12-03, finding 3). A test hands in its own.
     */
    private val writes: CoroutineScope = NzWrites.scope,
) {
    data class State(
        /** The id the page was opened with (the key of its copy). */
        val id: String = "",
        val screen: ScreenState<AlbumView> = ScreenState.Loading,
        /** What the provider has and the library does not (« Disponible sur … »). */
        val onDeezer: List<TrackRow> = emptyList(),
        val onDeezerBusy: Boolean = false,
        val onDeezerFetched: Boolean = false,
        val deezerDown: Boolean = false,
        /** The source that has the rest (`Album.svelte#elsewhere`). */
        val elsewhere: String = FIRST_SOURCE,
        /** The heart, flipped before its request. */
        val favorite: Boolean? = null,
    ) {
        val data: AlbumView? get() = (screen as? ScreenState.Ready)?.data

        val stale: Boolean get() = screen.keptAfterFailure

        val isFavorite: Boolean get() = favorite ?: data?.favorite ?: false

        /** The band's facts, as `Album.svelte#facts` builds them. */
        val facts: String
            get() {
                val page = data ?: return ""
                val parts = mutableListOf("Album")
                page.year?.takeIf { it.isNotBlank() }?.let(parts::add)
                parts += nzCount(page.nbTracks, "titre")
                parts += nzSpan(page.totalS)
                return parts.joinToString(" · ")
            }
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var loading: Job? = null
    private var deezerJob: Job? = null

    fun load(id: String) {
        if (id.isBlank()) return
        if (loading?.isActive == true && _state.value.id == id) return
        loading?.cancel()
        deezerJob?.cancel()
        _state.value = State(id = id)
        loading = scope.launch {
            screenFlow(
                cached = { withContext(io) { service.cachedAlbum(id) } },
                fresh = { withContext(io) { service.album(id) } },
            ).collect { screen ->
                _state.update { it.copy(screen = screen) }
                if (screen is ScreenState.Ready && screen.data.library) loadOnDeezer(id)
            }
        }
    }

    /** The page is on screen: read once, and again only if what is shown is a copy no answer confirmed. */
    fun open(id: String) {
        val shown = _state.value
        if (shown.id != id || shown.data == null || shown.stale) load(id)
    }

    fun retry() {
        val failed = _state.value.screen as? ScreenState.Failed ?: return
        failed.retry()
    }

    private fun loadOnDeezer(id: String) {
        if (_state.value.onDeezerFetched || deezerJob?.isActive == true) return
        deezerJob = scope.launch {
            try {
                val elsewhere = withContext(io) { service.mainSource() } ?: FIRST_SOURCE
                _state.update { it.copy(onDeezerBusy = true, elsewhere = elsewhere) }
                val rows = withContext(io) { service.albumOnDeezer(id) }
                _state.update {
                    it.copy(onDeezer = rows, onDeezerBusy = false, onDeezerFetched = true)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _state.update {
                    it.copy(onDeezerBusy = false, onDeezerFetched = true, deezerDown = true)
                }
            }
        }
    }

    /** The heart: the icon answers now, the core writes and says what to draw. */
    fun toggleFavorite() {
        val page = _state.value.data ?: return
        val next = !_state.value.isFavorite
        _state.update { it.copy(favorite = next) }
        val id = _state.value.id
        val artist = page.artistName.ifBlank { null }
        val artistId = page.artistId.ifBlank { null }
        writes.launch {
            val heart = heartWrite(io, next) {
                service.setFavorite("album", id, next, page.title, artist, artistId)
            } ?: return@launch
            // Tapped again since the answer: that tap draws its own.
            _state.update { if (it.favorite == next) it.copy(favorite = heart.on) else it }
            heart.cause?.let { toast("Impossible de mettre à jour le favori : $it. Réessayer.") }
        }
    }

    /** « Lire »: the album, from its first title. No request. */
    fun playAll() {
        val tap = System.nanoTime()
        val page = _state.value.data ?: return
        val id = _state.value.id
        val player = player.atTap()
        scope.launch {
            val rows = withContext(io) { page.tracks.allRows() }
            if (rows.isNotEmpty()) player.play(rows, 0, CONTEXT_ALBUM, id, tap)
        }
    }

    /** « Mélanger »: the same queue, shuffled once (`stores.js#shufflePlay`). */
    fun playShuffled() {
        val tap = System.nanoTime()
        val page = _state.value.data ?: return
        val id = _state.value.id
        val player = player.atTap()
        scope.launch {
            val rows = withContext(io) { page.tracks.allRows() }
            if (rows.isNotEmpty()) player.playShuffled(rows, CONTEXT_ALBUM, id, tap)
        }
    }

    /** A row: the album, from there (`TrackList`'s context rule). */
    fun playFrom(row: TrackRow) {
        val tap = System.nanoTime()
        val page = _state.value.data ?: return
        val id = _state.value.id
        val player = player.atTap()
        scope.launch {
            val rows = withContext(io) { page.tracks.allRows() }
            if (rows.isEmpty()) return@launch
            val start = rows.indexOfFirst { it.key == row.key }.coerceAtLeast(0)
            player.play(rows, start, CONTEXT_ALBUM, id, tap)
        }
    }

    /** A row of the provider's remainder: the title alone, then its radio. */
    fun playMissing(row: TrackRow) {
        player.play(listOf(row), 0, CONTEXT_RADIO, row.id, System.nanoTime())
    }

    /** Swipe right on a row: « Lire ensuite ». */
    fun queueNext(row: TrackRow) {
        player.playNext(row)
    }

    companion object {
        const val CONTEXT_ALBUM = "album"
        const val CONTEXT_RADIO = "radio"
    }
}
