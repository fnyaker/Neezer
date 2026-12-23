package fr.neezer.mobile.feature.nowplaying

import fr.neezer.mobile.designsystem.NzRowSource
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
import uniffi.nz_ffi.PlayerCommand
import uniffi.nz_ffi.TrackCreditsData
import uniffi.nz_ffi.TrackRow

/**
 * What lives under the full-screen player — `NowPlayingMore.svelte`, for music.
 *
 * Two sections, each ONE request and each failing on its own (the SPA's rule:
 * a section that cannot load is simply absent, and the panel is never a failed
 * page):
 *
 * - **Crédits** — MB7's `/api/track/<id>/credits`. The panel shows the roles and
 *   their people; a name opens the artist page the library holds, else that
 *   person's own credits page (`TrackCredits.svelte#href`'s rule, which MB7
 *   already computed into `artistId`/`credited`).
 * - **Titres similaires** — `/api/radio/track/<id>`, the seed included as the
 *   server sends it. The playing row is filtered out of what is DRAWN (the SPA's
 *   own filter), and « Tout lire » starts the list as a radio.
 *
 * The artist's own card (`À propos de l'artiste`, its bio and its popular
 * titles) is NOT duplicated here: it is MB7's artist page, and the panel offers
 * the one tap that opens it. A card that repeats a page is how two screens start
 * disagreeing.
 *
 * An episode has no such panel yet: its chapters, description and transcript are
 * MB13's (`PodcastEpisodePanel`), and until that lot lands the player offers no
 * « À propos » for a podcast (a door that opens nothing is a bug).
 */
class AboutModel(
    private val service: NowPlayingService,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    data class State(
        val key: String? = null,
        val credits: TrackCreditsData? = null,
        /** The rows of the radio the server answered, minus the playing seed. */
        val similar: List<TrackRow> = emptyList(),
        /** « Titres similaires » failed: the section says so, with a retry. */
        val similarFailed: Boolean = false,
        /** Why it failed, as one French sentence (the section prints it). */
        val similarCause: String = "",
        /** « Titres similaires » is being asked for. */
        val loading: Boolean = false,
        /** « Tout lire » is in flight (a second press is the same press). */
        val playing: Boolean = false,
    ) {
        val hasCredits: Boolean get() = credits?.let { !it.empty } == true

        /** Nothing at all to show: « Rien à afficher. ». */
        val empty: Boolean get() = !hasCredits && similar.isEmpty() && !loading && !similarFailed
    }

    /**
     * What one title's panel already knows, kept while the player lives
     * (`NowPlayingMore.svelte`'s `memo`): reopening « À propos » on the same title
     * paints at once and asks NOTHING again. The radio is a fresh random draw on
     * every server call, so asking again also changed the list under the
     * person's eyes; the memo keeps the list they saw. Only an ANSWER is kept: a
     * failure is not, so the next opening of another title is not poisoned.
     */
    private class Memo {
        var credits: TrackCreditsData? = null
        var creditsFresh: Boolean = false
        var similar: List<TrackRow>? = null
        var source: NzRowSource? = null
    }

    private val memos = object : LinkedHashMap<String, Memo>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Memo>?): Boolean =
            size > MEMO_TITLES
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var creditsJob: Job? = null
    private var similarJob: Job? = null

    /** The source the panel's windowed list reads (a page of 64 at a time). */
    var source: NzRowSource? = null
        private set

    /**
     * Opens `key`'s panel. The same title again is free: what the panel holds (an
     * answer, a request in flight, or a failure waiting for « Réessayer ») stays —
     * a reopening never empties the sections and never asks twice.
     *
     * A new title: whatever the memo holds paints in the same frame, and the two
     * requests that are still needed leave TOGETHER — the credits (disk copy
     * first, then the fresh one) and the radio. They used to run one after the
     * other, so the similar titles waited for the credits' round trip.
     */
    fun load(key: String, seedKey: String) {
        if (key.isBlank()) return
        if (_state.value.key == key) return
        creditsJob?.cancel()
        similarJob?.cancel()
        val memo = synchronized(memos) { memos[key] }
        val similar = memo?.similar
        source = memo?.source
        _state.value = State(
            key = key,
            credits = memo?.credits,
            similar = similar.orEmpty(),
            loading = similar == null,
        )
        if (memo?.creditsFresh != true) loadCredits(key, haveCopy = memo?.credits != null)
        if (similar == null) loadSimilar(key, seedKey)
    }

    private fun memoOf(key: String): Memo = synchronized(memos) { memos.getOrPut(key) { Memo() } }

    private fun loadCredits(key: String, haveCopy: Boolean) {
        creditsJob = scope.launch {
            // MB7's own cache first: what the device holds paints before the network answers.
            if (!haveCopy) {
                val cached = withContext(io) { runCatching { service.cachedCredits(key) }.getOrNull() }
                if (cached != null) {
                    memoOf(key).credits = cached
                    _state.update { if (it.key == key && it.credits == null) it.copy(credits = cached) else it }
                }
            }
            // Then its one request. A failure keeps the copy (or the absence): a
            // section that cannot load is simply not there.
            val fresh = withContext(io) { runCatching { service.credits(key) }.getOrNull() } ?: return@launch
            memoOf(key).apply {
                credits = fresh
                creditsFresh = true
            }
            _state.update { if (it.key == key) it.copy(credits = fresh) else it }
        }
    }

    private fun loadSimilar(key: String, seedKey: String) {
        similarJob = scope.launch {
            _state.update {
                if (it.key == key) it.copy(loading = true, similarFailed = false, similarCause = "") else it
            }
            val answer = withContext(io) {
                runCatching {
                    // One page is the section: a radio is bounded by the server
                    // (`_RADIO_SIZE`), so it crosses once, and the seed the server put
                    // first is what the person is hearing — the SPA filters it out.
                    val source = service.similarTracks(key) ?: return@runCatching null
                    source to source.window(0, minOf(source.len(), 128)).filter { it.key != seedKey }
                }
            }
            val found = answer.getOrNull()
            if (found == null) {
                val cause = answer.exceptionOrNull()
                    ?.let { "Titres similaires indisponibles : ${NowPlayingCore.cause(it)}." }
                    ?: "Titres similaires indisponibles pour le moment."
                _state.update {
                    if (it.key == key) it.copy(loading = false, similarFailed = true, similarCause = cause) else it
                }
                return@launch
            }
            val (source, rows) = found
            if (rows.isNotEmpty()) {
                memoOf(key).apply {
                    similar = rows
                    this.source = source
                }
            }
            if (_state.value.key != key) return@launch
            this@AboutModel.source = source
            _state.update {
                if (it.key == key) it.copy(loading = false, similar = rows, similarFailed = false, similarCause = "") else it
            }
        }
    }

    /** « Réessayer » on the similar section alone: one tap, one request. */
    fun retry(key: String, seedKey: String) {
        if (_state.value.key != key) {
            load(key, seedKey)
            return
        }
        if (similarJob?.isActive == true) return
        loadSimilar(key, seedKey)
    }

    fun clear() {
        creditsJob?.cancel()
        similarJob?.cancel()
        source = null
        _state.value = State()
    }

    /** « Tout lire »: the similar titles become the queue, as a radio of their own. */
    fun playAll(player: PlayerPort, contextId: String) {
        val rows = _state.value.similar
        if (rows.isEmpty() || _state.value.playing) return
        _state.update { it.copy(playing = true) }
        player.command(
            PlayerCommand.PlayQueue(
                tracks = rows.map(::ref),
                start = 0u,
                context = uniffi.nz_ffi.PlayContext(kind = "similar", id = contextId),
            ),
        )
        scope.launch {
            kotlinx.coroutines.delay(400)
            _state.update { it.copy(playing = false) }
        }
    }

    /**
     * A tap on one similar title: the similar list FROM it (`NowPlayingMore`'s
     * `TrackList`, context `similar`). It used to be a `Jump` to the row's
     * position — but these titles are not in the queue, so the jump landed on
     * whatever queue row sat at that index.
     */
    fun playFrom(player: PlayerPort, row: TrackRow, contextId: String) {
        val rows = _state.value.similar
        val start = rows.indexOfFirst { it.key == row.key }
        if (start < 0) return
        player.command(
            PlayerCommand.PlayQueue(
                tracks = rows.map(::ref),
                start = start.toUInt(),
                context = uniffi.nz_ffi.PlayContext(kind = "similar", id = contextId),
            ),
        )
    }

    /** « Ajouter à la file »: the same rows, after what is playing. */
    fun queueNext(player: PlayerPort) {
        val rows = _state.value.similar
        if (rows.isEmpty()) return
        player.command(PlayerCommand.AddToQueue(tracks = rows.map(::ref)))
    }

    private companion object {
        /** The SPA's own bound (`memo.size > 30`). */
        const val MEMO_TITLES = 30
    }

    private fun ref(row: TrackRow) = uniffi.nz_ffi.TrackRef(
        key = row.key,
        id = row.id,
        title = row.title,
        artists = row.artists,
        album = row.album,
        albumId = row.albumId,
        artistId = null,
        cover = row.cover,
        durationS = row.durationS,
        episode = false,
        liked = row.liked,
        // The credits travel with the title: the player and the queue open
        // the artist tapped in « A, B », as this list did.
        artistRefs = row.artistRefs,
    )
}
