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
import uniffi.nz_ffi.ArtistData
import uniffi.nz_ffi.PlayerCommand
import uniffi.nz_ffi.TrackCreditsData
import uniffi.nz_ffi.TrackRow

/**
 * What lives under the full-screen player — `NowPlayingMore.svelte`, for music.
 *
 * Three sections, each ONE request and each failing on its own (the SPA's rule:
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
 * - **À propos de l'artiste** — `/api/artist/<id>`, the artist page's own answer
 *   (portrait, fans, five popular titles, similar artists): asked when the panel
 *   is opened and never before, the device's copy first, once per artist. The
 *   page tapped from here then opens from that copy.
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
        /** The artist's page, [artistFor]'s: the previous one's while the next is asked for. */
        val artist: ArtistData? = null,
        val artistFor: String? = null,
        /** The artist of the title playing. */
        val artistId: String? = null,
    ) {
        /** Another artist's card, kept in its place (no jump below) but dimmed and inert. */
        val artistStale: Boolean get() = artist != null && artistFor != artistId

        val hasCredits: Boolean get() = credits?.let { !it.empty } == true

        /** Nothing at all to show: « Rien à afficher. ». */
        val empty: Boolean get() = !hasCredits && artist == null && similar.isEmpty() && !loading && !similarFailed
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
    private var artistJob: Job? = null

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
    fun load(key: String, seedKey: String, artistId: String? = null) {
        if (key.isBlank()) return
        loadArtist(artistId?.ifBlank { null })
        if (_state.value.key == key) return
        creditsJob?.cancel()
        similarJob?.cancel()
        val memo = synchronized(memos) { memos[key] }
        val similar = memo?.similar
        source = memo?.source
        _state.update {
            State(
                key = key,
                credits = memo?.credits,
                similar = similar.orEmpty(),
                loading = similar == null,
                artist = it.artist,
                artistFor = it.artistFor,
                artistId = it.artistId,
            )
        }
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

    /** `NowPlayingMore.svelte#loadAbout`: the next title of the same artist asks nothing. */
    private fun loadArtist(id: String?) {
        if (_state.value.artistId == id) return
        artistJob?.cancel()
        _state.update {
            if (id == null) it.copy(artist = null, artistFor = null, artistId = null) else it.copy(artistId = id)
        }
        if (id == null || _state.value.artistFor == id) return
        artistJob = scope.launch {
            fun show(data: ArtistData) = _state.update {
                if (it.artistId == id) it.copy(artist = data, artistFor = id) else it
            }
            withContext(io) { runCatching { service.cachedArtist(id) }.getOrNull() }?.let(::show)
            val fresh = withContext(io) { runCatching { service.artist(id) }.getOrNull() }
            if (fresh != null) {
                show(fresh)
                return@launch
            }
            // No answer and no copy: the previous artist never stays under another title.
            _state.update {
                if (it.artistId == id && it.artistFor != id) it.copy(artist = null, artistFor = null) else it
            }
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
            load(key, seedKey, _state.value.artistId)
            return
        }
        if (similarJob?.isActive == true) return
        loadSimilar(key, seedKey)
    }

    fun clear() {
        creditsJob?.cancel()
        similarJob?.cancel()
        artistJob?.cancel()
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
    fun playFrom(player: PlayerPort, row: TrackRow, contextId: String) =
        playList(player, _state.value.similar, row, "similar", contextId)

    /** The artist's popular titles the card shows (`about.top.slice(0, 5)`). */
    fun top(): List<TrackRow> = _state.value.artist?.top.orEmpty().take(TOP_TITLES)

    /** A tap on one of them: these five from it, as the artist's. */
    fun playTop(player: PlayerPort, row: TrackRow) {
        val artist = _state.value.artist?.id ?: return
        playList(player, top(), row, "artist", artist)
    }

    private fun playList(player: PlayerPort, rows: List<TrackRow>, row: TrackRow, kind: String, contextId: String) {
        val start = rows.indexOfFirst { it.key == row.key }
        if (start < 0) return
        player.command(
            PlayerCommand.PlayQueue(
                tracks = rows.map(::ref),
                start = start.toUInt(),
                context = uniffi.nz_ffi.PlayContext(kind = kind, id = contextId),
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
        const val TOP_TITLES = 5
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
        gain = row.gain,
    )
}
