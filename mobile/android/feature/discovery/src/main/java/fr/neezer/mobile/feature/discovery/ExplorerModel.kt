package fr.neezer.mobile.feature.discovery

import fr.neezer.mobile.bridge.LateStart
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzHearts
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.bridge.keptAfterFailure
import fr.neezer.mobile.bridge.screenFlow
import fr.neezer.mobile.bridge.wanted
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
import uniffi.nz_ffi.ExplorerLevelData
import uniffi.nz_ffi.ExplorerStylesData
import uniffi.nz_ffi.StationRowData
import uniffi.nz_ffi.StyleTileData

/**
 * Explorer's state machine (lot MB14), ported from `components/ExplorerStyles.svelte`.
 *
 * Three surfaces, three sets of rules:
 *
 * - **The tiles** are the ten parent styles of the person's taste, kept on the
 *   device: one `/explorer/styles` per visit, painted from the kept copy first.
 * - **The discovery sheet** is one `POST` on « Découvrir », then one `GET` every
 *   `pollMs` while the server works (the screen drives the delay; this model
 *   only answers `poll()`), at most `maxPolls` times. A `429`/`503` is a NAMED
 *   WAIT with its own retry, never a spinner (`phase = busy`).
 * - **One request at a time, and every answer is checked against the question.**
 *   The POST and the polls share ONE tracked job ([asking]): a poll is never
 *   sent while the previous request is in flight (on a slow link the screen's
 *   beat used to re-arm on `polls++` and stack GETs), the screen's beat
 *   waits on [State.asking], and an answer lands only if the sheet is still on
 *   the style, the level and the request that asked (`Ask`). A stale answer
 *   never paints, is never remembered under another (style, level), and a late
 *   one never overwrites the « prend plus de temps » error.
 * - **The stations** are one `/radio/genre/<style>` per tile disc and one
 *   `/flow/styles` for the whole list (`stylesOf`), which never fans out per
 *   tile.
 *
 * A phase kept per (style, level) — the SPA's `results` Map, bounded to eight —
 * so reopening a panel paints what was found instead of asking again.
 */
class ExplorerModel(
    private val service: DiscoveryService,
    private val player: PlayPort,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = ::discToast,
) {
    /** Where one (style, level) stands. Mirrors `ExplorerStyles.svelte#phase`. */
    enum class Phase { Idle, Pending, Ready, Empty, Busy, Error }

    data class Found(
        val phase: Phase,
        val playlists: List<PlaylistTracks> = emptyList(),
        val cause: String = "",
        val busyStatus: Int = 0,
        val retryAfter: Int = 0,
        /** « Réessayer » must POST again, or poll a job already running. */
        val retryMode: String = RETRY_POST,
    )

    data class State(
        val screen: ScreenState<ExplorerStylesData> = ScreenState.Loading,
        /** The sheet is open on this style. */
        val picked: StyleTileData? = null,
        val level: Int = 3,
        val phase: Phase = Phase.Idle,
        val playlists: List<PlaylistTracks> = emptyList(),
        val cause: String = "",
        val busyStatus: Int = 0,
        /** The server's own wait, in seconds (`Retry-After`). */
        val retryAfter: Int = 0,
        /** The same, counting down each `tick()`. */
        val retryLeft: Int = 0,
        val retryMode: String = RETRY_POST,
        /** How far the sweep is: titles listened to, out of how many. */
        val checked: Int = 0,
        val toCheck: Int = 0,
        val polls: Int = 0,
        /**
         * A POST or a poll is in flight: the screen's beat waits for its answer
         * instead of sending a second GET behind it.
         */
        val asking: Boolean = false,
        /** The style whose station is being started (one at a time). */
        val stationBusy: String? = null,
        /** « Toutes les stations » is open. */
        val allOpen: Boolean = false,
        val allRows: ScreenState<List<StationRowData>> = ScreenState.Loading,
        val allQuery: String = "",
        /** The five notches, and the poll's two numbers (from the core). */
        val levels: List<ExplorerLevelData> = emptyList(),
        val maxPolls: Int = 120,
        val pollMs: Long = 1_000L,
    ) {
        /** 0..1, never an empty bar: a sweep that just started shows it did. */
        val progress: Float get() = if (toCheck == 0) 0.04f else 0.08f + 0.92f * checked / toCheck

        val progressLabel: String
            get() = if (toCheck == 0) {
                "Recherche des playlists…"
            } else {
                "$checked titre${if (checked > 1) "s" else ""} écouté${if (checked > 1) "s" else ""} sur $toCheck"
            }

        val data: ExplorerStylesData? get() = (screen as? ScreenState.Ready)?.data

        val tiles: List<StyleTileData> get() = data?.tiles.orEmpty()

        val stale: Boolean get() = screen.keptAfterFailure

        val aim: ExplorerLevelData? get() = levels.firstOrNull { it.level == level.toUInt() }

        /** "Réessaie dans 5 s." / "Tu peux réessayer." / "Réessaie dans un moment." */
        val busyWait: String
            get() = when {
                retryLeft > 0 -> "Réessaie dans $retryLeft s."
                retryAfter > 0 -> "Tu peux réessayer."
                else -> "Réessaie dans un moment."
            }

        /** The searched station rows, folded (`filterStyles`). */
        val shownStations: List<StationRowData>
            get() = when (val rows = allRows) {
                is ScreenState.Ready -> filterStations(rows.data, allQuery)
                else -> emptyList()
            }
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var loading: Job? = null

    /** THE request of the sheet (the POST or a poll): one at a time. */
    private var asking: Job? = null

    /** Bumped by every request and every move of the sheet: an older answer is stale. */
    private var asked = 0L
    private var stations: Job? = null

    /** The question an answer belongs to. */
    private data class Ask(val serial: Long, val style: String, val level: Int)

    /** The SPA's `results` Map: eight (style, level) answers at most. */
    private val remembered = LinkedHashMap<String, Found>()

    init {
        val settings = runCatching { service.explorerSettings() }.getOrNull()
        if (settings != null) {
            _state.update {
                it.copy(
                    levels = settings.levels,
                    maxPolls = settings.maxPolls.toInt(),
                    pollMs = settings.pollMs.toLong(),
                )
            }
        }
        // An artist disliked elsewhere: the kept answers name them, ask again.
        scope.launch { NzHearts.muted.collect { remembered.clear() } }
    }

    // -- the tiles -----------------------------------------------------------

    /**
     * The section is shown (again): the first time it loads, after that it keeps
     * what it has — returning to Recherche's landing asks nothing (the model is
     * hoisted above the list, `rememberExplorerModel`). A failed read keeps its
     * own « Réessayer ».
     */
    fun show() {
        if (loading != null) return
        load()
    }

    /** The kept tiles paint, then one `/explorer/styles` refreshes them. */
    fun load() {
        if (loading?.isActive == true) return
        loading = scope.launch {
            screenFlow(
                cached = { withContext(io) { service.cachedExplorerStyles() } },
                fresh = { withContext(io) { service.explorerStyles() } },
            ).collect { screen -> _state.update { it.copy(screen = screen) } }
        }
    }

    /**
     * « Réessayer »: a failed read collects again; a kept copy whose refresh
     * failed re-reads (the flow had ended, so no `Failed` held a retry and the
     * button did nothing).
     */
    fun retry() {
        when (val screen = _state.value.screen) {
            is ScreenState.Failed -> screen.retry()
            is ScreenState.Ready -> if (screen.keptAfterFailure) load()
            else -> Unit
        }
    }

    // -- the discovery sheet -------------------------------------------------

    /** A tile's disc: one request, then the queue plays at once. */
    fun startStation(name: String, fromSheet: Boolean = false) {
        stationStart.begin(name, player, { toast("La station n'a pas pu démarrer (${NzErrors.text(it)})") }) { player ->
            val station = withContext(io) { service.genreStation(name) }
            val rows = withContext(io) { station.rows.all() }
            if (!player.stillChosen()) return@begin
            if (station.trackCount == 0) {
                toast("Cette station n'a encore rien à jouer.")
            } else {
                player.playList(rows, 0, station.kind, station.id)
                if (fromSheet) closeStations()
            }
        }
    }

    private val stationStart = LateStart<PlayPort>(scope) { name -> _state.update { it.copy(stationBusy = name) } }

    /** The tile's card: the sheet opens on its remembered answer, if any. */
    fun chooseStyle(tile: StyleTileData) {
        val kept = remembered[key(tile.name, _state.value.level)]
        drop()
        _state.update {
            it.copy(
                picked = tile,
                phase = kept?.phase ?: Phase.Idle,
                playlists = kept?.playlists.orEmpty(),
                cause = kept?.cause.orEmpty(),
                busyStatus = kept?.busyStatus ?: 0,
                retryAfter = kept?.retryAfter ?: 0,
                retryLeft = kept?.retryAfter ?: 0,
                retryMode = kept?.retryMode ?: RETRY_POST,
                polls = 0,
                asking = false,
            )
        }
    }

    fun close() {
        drop()
        _state.update {
            it.copy(picked = null, phase = Phase.Idle, playlists = emptyList(), cause = "", polls = 0, asking = false)
        }
    }

    /** The five notches: a level already discovered paints itself. */
    fun setLevel(level: Int) {
        val clamped = level.coerceIn(1, 5)
        val picked = _state.value.picked ?: return
        val kept = remembered[key(picked.name, clamped)]
        drop()
        _state.update {
            it.copy(
                level = clamped,
                phase = kept?.phase ?: Phase.Idle,
                playlists = kept?.playlists.orEmpty(),
                cause = kept?.cause.orEmpty(),
                busyStatus = kept?.busyStatus ?: 0,
                retryAfter = kept?.retryAfter ?: 0,
                retryLeft = kept?.retryAfter ?: 0,
                retryMode = kept?.retryMode ?: RETRY_POST,
                polls = 0,
                asking = false,
            )
        }
    }

    /** « Découvrir »: ONE POST. Nothing else is asked until the screen polls. */
    fun discover() {
        val picked = _state.value.picked ?: return
        if (_state.value.phase == Phase.Pending) return
        val level = _state.value.level
        drop()
        val ask = Ask(asked, picked.name, level)
        _state.update {
            it.copy(
                phase = Phase.Pending,
                playlists = emptyList(),
                cause = "",
                busyStatus = 0,
                retryAfter = 0,
                retryLeft = 0,
                retryMode = RETRY_POST,
                checked = 0,
                toCheck = 0,
                polls = 0,
                asking = true,
            )
        }
        asking = scope.launch { answer(ask, RETRY_POST) { service.explorerDiscover(ask.style, ask.level) } }
    }

    /**
     * One poll. The screen calls it `pollMs` after the last ANSWER, `maxPolls` at
     * most; a call while a request is in flight is ignored (one GET at a time).
     */
    fun poll() {
        val state = _state.value
        val picked = state.picked ?: return
        if (state.phase != Phase.Pending) return
        if (asking?.isActive == true) return
        if (state.polls >= state.maxPolls) {
            _state.update {
                it.copy(
                    phase = Phase.Error,
                    cause = "La découverte prend plus de temps que prévu. Réessaie dans un moment.",
                    retryMode = RETRY_POST,
                    asking = false,
                )
            }
            return
        }
        asked++
        val ask = Ask(asked, picked.name, state.level)
        _state.update { it.copy(polls = it.polls + 1, asking = true) }
        asking = scope.launch { answer(ask, RETRY_POLL) { service.explorerPoll(ask.style, ask.level) } }
    }

    /**
     * « Annuler »: the sheet is free at once and keeps what was found. The server
     * is told, and stops if nobody else waits; a lost message costs nothing.
     */
    fun cancel() {
        val state = _state.value
        val picked = state.picked ?: return
        if (state.phase != Phase.Pending) return
        drop()
        remembered.remove(key(picked.name, state.level))
        _state.update {
            it.copy(phase = if (it.playlists.isEmpty()) Phase.Idle else Phase.Ready, polls = 0, asking = false)
        }
        scope.launch {
            try {
                withContext(io) { service.explorerCancel(picked.name, state.level) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The sweep ends by itself.
            }
        }
    }

    /** Forgets the request in flight: whatever it answers is stale from now on. */
    private fun drop() {
        asking?.cancel()
        asking = null
        asked++
    }

    /** Still the question on screen: the same request, style and level, still waiting. */
    private fun current(ask: Ask): Boolean {
        val state = _state.value
        return ask.serial == asked &&
            state.picked?.name == ask.style &&
            state.level == ask.level &&
            state.phase == Phase.Pending
    }

    private suspend fun answer(ask: Ask, mode: String, request: suspend () -> DiscoverResult) {
        val result = try {
            withContext(io) { request() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (current(ask)) fail(ask, e, mode) else settle(ask)
            return
        }
        if (current(ask)) apply(ask, result) else settle(ask)
    }

    /** A stale answer paints nothing; if it was still THE request, the beat may go on. */
    private fun settle(ask: Ask) {
        if (ask.serial == asked) _state.update { it.copy(asking = false) }
    }

    /** The busy countdown's one second: the screen's ticker, not a core timer. */
    fun tick() {
        val state = _state.value
        if (state.phase != Phase.Busy || state.retryLeft <= 0) return
        _state.update { it.copy(retryLeft = (it.retryLeft - 1).coerceAtLeast(0)) }
    }

    /**
     * « Réessayer » honours what failed: never a second POST for a job the server
     * already accepted, never a GET when nothing was launched.
     */
    fun retryDiscover() {
        if (_state.value.retryMode == RETRY_POLL) {
            _state.update {
                it.copy(phase = Phase.Pending, cause = "", busyStatus = 0, retryAfter = 0, retryLeft = 0)
            }
            poll()
        } else {
            discover()
        }
    }

    /** « Essayer un niveau plus large »: one notch, then discover if unknown. */
    fun widen() {
        if (_state.value.level >= 5) return
        setLevel(_state.value.level + 1)
        if (_state.value.phase == Phase.Idle || _state.value.phase == Phase.Empty || _state.value.phase == Phase.Error) {
            discover()
        }
    }

    /** A playlist's « Lire »: the checked titles ARE the answer, no request. */
    fun playPlaylist(playlist: PlaylistTracks) {
        if (playlist.trackCount == 0) {
            toast("Cette playlist n'a pas de titre vérifié.")
            return
        }
        val player = player.atTap()
        scope.launch {
            val rows = withContext(io) { playlist.rows.all() }.wanted(NzHearts.muted.value)
            // `discover`: the app's own pick, so « Je n'aime pas » cleans the queue too.
            player.playList(rows, 0, CONTEXT_DISCOVER, playlist.id)
            close()
        }
    }

    private fun apply(ask: Ask, answer: DiscoverResult) {
        val phase = when (answer.phase) {
            // A finished sweep with nothing in it is the "essayez un niveau plus
            // large" answer, never a ready panel with no row (`ready` with an
            // empty list is what both the server and this side may say).
            "ready" -> if (answer.playlists.isEmpty()) Phase.Empty else Phase.Ready
            "empty" -> Phase.Empty
            "busy" -> Phase.Busy
            "pending" -> Phase.Pending
            // The core's own failure phase (provider unreachable, a sweep that
            // failed): the cause and « Réessayer », never a silent Idle.
            "error" -> Phase.Error
            else -> Phase.Idle
        }
        _state.update {
            it.copy(
                phase = phase,
                playlists = answer.playlists,
                checked = answer.checked,
                toCheck = answer.toCheck,
                busyStatus = answer.busyStatus,
                retryAfter = answer.retryAfterS,
                retryLeft = answer.retryAfterS,
                cause = if (phase == Phase.Error && answer.busyCause.isEmpty()) {
                    "La découverte n'a pas abouti."
                } else {
                    answer.busyCause
                },
                retryMode = if (phase == Phase.Busy) it.retryMode else RETRY_POST,
                asking = false,
            )
        }
        remember(ask, phase, answer)
    }

    private fun fail(ask: Ask, e: Exception, mode: String) {
        _state.update {
            it.copy(
                phase = Phase.Error,
                cause = NzErrors.text(e),
                retryMode = mode,
                busyStatus = 0,
                retryAfter = 0,
                retryLeft = 0,
                asking = false,
            )
        }
        remember(ask, Phase.Error, null)
    }

    /** Kept under the (style, level) that ASKED, never the one on screen now. */
    private fun remember(ask: Ask, phase: Phase, answer: DiscoverResult?) {
        val entry = Found(
            phase = phase,
            playlists = answer?.playlists ?: _state.value.playlists,
            cause = answer?.busyCause ?: _state.value.cause,
            busyStatus = answer?.busyStatus ?: 0,
            retryAfter = answer?.retryAfterS ?: 0,
            retryMode = _state.value.retryMode,
        )
        val key = key(ask.style, ask.level)
        remembered.remove(key)
        remembered[key] = entry
        while (remembered.size > 8) {
            remembered.remove(remembered.keys.first())
        }
    }

    // -- all the stations -----------------------------------------------------

    fun openStations() {
        _state.update { it.copy(allOpen = true, allQuery = "") }
        loadStations()
    }

    fun closeStations() = _state.update { it.copy(allOpen = false, allQuery = "") }

    fun searchStations(query: String) = _state.update { it.copy(allQuery = query) }

    /**
     * The sheet paints its kept copy first, then asks ONE `/flow/styles`:
     * every analysed genre, never a request per tile.
     */
    fun loadStations() {
        if (stations?.isActive == true) return
        stations = scope.launch {
            // The kept copy is a disk read: on `io`, never on the main thread.
            val kept = try {
                withContext(io) { service.cachedStationStyles() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (kept != null && _state.value.allRows !is ScreenState.Ready) {
                _state.update { it.copy(allRows = ScreenState.Ready(kept, stale = true, refreshing = true)) }
            }
            try {
                val rows = withContext(io) { service.stationStyles() }
                _state.update { it.copy(allRows = ScreenState.Ready(rows)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val current = _state.value.allRows
                if (current is ScreenState.Ready) {
                    _state.update { it.copy(allRows = ScreenState.Ready(current.data, stale = true)) }
                } else {
                    _state.update { it.copy(allRows = ScreenState.Failed(NzErrors.text(e)) { loadStations() }) }
                }
            }
        }
        // A failed read answers its own retry: the sheet's button calls this
        // again, and `stations` is free by then.
        stations?.invokeOnCompletion { }
    }

    private fun key(style: String, level: Int): String = "$style|$level"

    companion object {
        const val RETRY_POST = "post"
        const val RETRY_POLL = "poll"
        const val CONTEXT_DISCOVER = "discover"
    }
}

/**
 * `genrestation.js#filterStyles`, on this side of the boundary for the sheet's
 * live search: accents and punctuation set aside, the same fold `flat()` does
 * (`Électro` ⇄ `electro`, `Disco / funk` ⇄ `disco funk`).
 */
fun filterStations(rows: List<StationRowData>, query: String): List<StationRowData> {
    val needle = foldGenre(query)
    if (needle.isEmpty()) return rows
    return rows.filter { row ->
        foldGenre(row.name).contains(needle) || foldGenre(row.parent ?: "").contains(needle)
    }
}
