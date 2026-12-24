package fr.neezer.mobile.feature.search

import fr.neezer.mobile.bridge.LateStart
import fr.neezer.mobile.bridge.NzErrors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.ImportOffer
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.SearchFallback
import uniffi.nz_ffi.SearchEntity
import uniffi.nz_ffi.SearchScope
import uniffi.nz_ffi.SearchSource
import uniffi.nz_ffi.SourceMark
import uniffi.nz_ffi.TrackRow

/** The tabs of the library scope (`Search.svelte`'s `all | tracks | artists | albums | playlists`). */
enum class SearchTab { All, Tracks, Artists, Albums, Playlists }

/**
 * The search's state machine (lot MB6), `routes/Search.svelte` ported.
 *
 * Every rule the SPA taught is here, in the order the person meets it, and the
 * whole thing is plain Kotlin over [SearchService] and [SearchPlayer] —
 * `SearchModelTest` proves each one on the JVM with a fake, on a VIRTUAL clock.
 *
 * - **One settled query, two requests.** The list is debounced
 *   ([DEBOUNCE_MS], the SPA's own 280 ms; the passages [TRANSCRIPT_DEBOUNCE_MS],
 *   its 300 ms) and
 *   the fallback has its own, longer beat ([YOUTUBE_MS], the SPA's 800): a person
 *   who pauses mid-word pays for one search, not for one search plus one YouTube
 *   query per pause. **A new key cancels the previous request** — the FFI future
 *   is dropped, so one query is in flight at a time.
 * - **One character is a search** ([SearchService.minTerm], the SPA's `run`:
 *   only an empty term asks nothing; the core keeps the passages' two), and a
 *   pasted playlist link is an IMPORT offer, never a query (0 requests).
 * - **The kept answer paints first** (`cachedSearch`, disk only): a warm visit
 *   shows what it saw, then the network replaces it; a dead link keeps it with
 *   « Hors ligne · version mémorisée »; with nothing to show, the cause and
 *   « Réessayer ».
 * - **A failed fallback never condemns the list**: its own line, with
 *   « Réessayer », under the same list (rule 3).
 * - **The radio plays from what is on screen** (`searchAsRadio`): the first title
 *   before any request, and the player's own refill tops the queue up.
 * - **The device's terms are a disk read/write** (the core's SQLite kv): never on
 *   the main thread. They run on [io], one after the other ([kv]), so a read
 *   started before a write never paints over it.
 *
 * The numbers the lot is held to: a settled query = 2 requests cold, 0 blocking
 * warm (the kept copy), « daft punk » typed fast = 2 requests (`onQuery` nine
 * times, one debounce), and « n » = 1 request (contract `search/one-letter`).
 */
class SearchModel(
    private val service: SearchService,
    private val player: SearchPlayer,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = { fr.neezer.mobile.designsystem.NzToasts.show(it) },
) {
    data class State(
        /** What the box holds, exactly as typed. */
        val query: String = "",
        /** Which source the answer comes from. */
        val scope: SearchScope = SearchScope.LIBRARY,
        val tab: SearchTab = SearchTab.All,
        /** The answer being drawn (the kept copy, then the fresh one). */
        val answer: SearchAnswer? = null,
        /** What is drawn is the copy this device kept (offline, or a refresh failed). */
        val stale: Boolean = false,
        /** A read is in flight (the skeleton, never a spinner over a painted list). */
        val loading: Boolean = false,
        /** The cause of a read that failed with nothing to draw (with « Réessayer »). */
        val failure: String? = null,
        /** Where the fallback stands for the term on screen. */
        val youtube: YoutubeUi = YoutubeUi.Idle,
        /** The screen's YouTube chip (`Search.svelte`'s `yt`): ON by default. */
        val youtubeOn: Boolean = true,
        /**
         * Whether this account can ask the fallback at all — read from the
         * session when the screen opens, so the chip never appears and then
         * vanishes when the first answer lands.
         */
        val sources: List<SearchSource> = emptyList(),
        /** The mark of a row, by its `source`; none: it needs no mark. */
        val marks: Map<String, SourceMark> = emptyMap(),
        /** The shows only exist for an admin, and only where the server has them. */
        val showsAvailable: Boolean = false,
        /** The transcripts route answered `Unsupported` (rule 7): the scope is hidden. */
        val podcastsAvailable: Boolean = true,
        /**
         * « Podcasts » is offered (`Search.svelte#canPodcastMode`): an admin, a
         * server with a ready transcript, or a device holding transcript pages.
         * `false` until the session says so: a member's chip comes with the
         * answer of `/api/transcribe/status`, never offered then withdrawn.
         */
        val podcastMode: Boolean = false,
        /** « Récents » — the terms this account searched, newest first. */
        val recent: List<String> = emptyList(),
        /** A pasted playlist link: an import offer, not a query. */
        val importOffer: ImportOffer? = null,
        /** « Lancer la radio » is in flight (the button says so, a second press is ignored). */
        val radioBusy: Boolean = false,
        /** The catalogue show being subscribed (its provider id): its « + » spins. */
        val subscribing: String? = null,
        /** The show a subscribe answered: the entry opens it once, then clears it. */
        val openShow: String? = null,
        /** « Chercher plus largement sur YouTube »: where the wide search stands. */
        val wide: WideUi = WideUi.Idle,
        /** Under this many YouTube rows in the list, the wide search is offered (3). */
        val wideOfferBelow: Int = WIDE_OFFER_BELOW,
    ) {
        /** There is a source to ask by itself: its chip is offered. */
        val youtubeAvailable: Boolean get() = sources.isNotEmpty()

        /** What the screen calls the sources it asks (« YouTube », « Maison et YouTube »). */
        val sourcesName: String get() = sources.joinToString(" et ") { it.name }

        /** The source « Chercher plus largement » asks, if one can. */
        val wideName: String? get() = sources.firstOrNull { it.wide }?.name

        /** The term the answer is about, trimmed ("" when nothing was searched). */
        val term: String get() = query.trim()

        /** What was actually searched — never half a word typed. */
        val searchedTerm: String? get() = answer?.term?.takeIf { it.isNotEmpty() }

        /** The tabs of the current scope. */
        val podcasts: Boolean get() = scope == SearchScope.PODCASTS

        /** The wide search's state FOR the term on screen (`null`: none for it). */
        val wideHere: WideUi?
            get() = wide.takeIf { it.term == term && it !is WideUi.Idle }

        /**
         * The button is offered: the library's answer for this term is on screen,
         * YouTube can be asked and is on, and its fallback kept fewer than
         * [wideOfferBelow] rows (or none) — the owner's « peu ou rien ».
         */
        val offersWide: Boolean
            get() {
                val added = youtube as? YoutubeUi.Added ?: return false
                return scope == SearchScope.LIBRARY &&
                    importOffer == null &&
                    wideName != null &&
                    youtubeOn &&
                    answer?.term == term &&
                    !answer.linked &&
                    term.isNotEmpty() &&
                    added.rows < wideOfferBelow
            }
    }

    /** Where the fallback stands (`Search.svelte`'s `ytWaiting`/`ytErrorHere`/`ytAnswerHere`). */
    sealed interface YoutubeUi {
        data object Idle : YoutubeUi
        data object Waiting : YoutubeUi
        data class Added(val rows: Int) : YoutubeUi
        data class Failed(val failure: SearchFallback, val name: String) : YoutubeUi
    }

    /**
     * « Chercher plus largement sur YouTube » (`Search.svelte`'s wide search):
     * offered, asked, answered or refused — always FOR one term, so a new query
     * never shows another's videos.
     */
    sealed interface WideUi {
        val term: String

        data object Idle : WideUi {
            override val term: String get() = ""
        }

        data class Loading(override val term: String) : WideUi

        /** The videos the list did not show, best match first (maybe none). */
        data class Done(override val term: String, val rows: List<TrackRow>) : WideUi

        data class Failed(override val term: String, val failure: SearchFallback) : WideUi
    }

    // « Récents » are read by `start()`, on `io`: building the model costs no
    // disk read on the main thread.
    private val _state = MutableStateFlow(
        State(wideOfferBelow = runCatching { service.wideOfferBelow }.getOrDefault(WIDE_OFFER_BELOW)),
    )
    val state: StateFlow<State> = _state.asStateFlow()

    /** The debounced read (the list and, after it, the fallback). */
    private var loadJob: Job? = null

    /** The fallback's own beat, armed by an answer. */
    private var youtubeJob: Job? = null

    /**
     * The fallback's beat, counted from the last KEY (`Search.svelte#onInput`
     * arms `ytTimer` beside the list's): what the list took of it is not waited
     * for again.
     */
    private var beatJob: Job? = null

    private fun startBeat() {
        beatJob?.cancel()
        beatJob = scope.launch { delay(YOUTUBE_MS) }
    }

    /** The last of the device-term reads/writes: the next one runs after it. */
    private var kvJob: Job? = null

    /** The wide YouTube search in flight (one at a time, cancelled by a new term). */
    private var wideJob: Job? = null

    /**
     * A read or write of the device's terms, on [io] and in call order (each
     * waits for the previous one), so « Effacer » after a pending read is never
     * undone by that read landing late.
     */
    private fun kv(block: suspend () -> Unit) {
        val previous = kvJob
        kvJob = scope.launch {
            previous?.join()
            block()
        }
    }

    /**
     * Reads the screen's first answer: the kept copy of the term the shell handed
     * over (a deep link, `AppLink.Search(q)`), then its network read.
     */
    fun start(term: String? = null) {
        // What the SESSION already knows, before any search: the device's terms,
        // whether the shows exist for this account, and whether the fallback can
        // be asked at all. Read once, so nothing on the screen appears and then
        // vanishes under the first answer. Disk and the core's locks: on `io`.
        kv {
            val known = withContext(io) {
                Known(
                    recent = runCatching { service.recentSearches() }.getOrDefault(emptyList()),
                    admin = runCatching { service.isAdmin() }.getOrDefault(false),
                    sources = runCatching { service.sources() }.getOrDefault(emptyList()),
                    marks = readMarks(),
                    cachedPages = runCatching { service.cachedTranscriptPages() }.getOrDefault(0),
                )
            }
            _state.update {
                it.copy(
                    recent = known.recent,
                    showsAvailable = known.admin,
                    sources = known.sources,
                    marks = known.marks,
                    podcastMode = known.admin || known.cachedPages > 0 || transcriptsReady > 0,
                )
            }
            // A member: ONE status read, the SPA's (`$transcribeStatus.state ===
            // "idle"`: a later term handed over asks nothing more), off the
            // terms' lane so a slow link never holds the recent chips.
            if (!known.admin && !statusAsked) {
                statusAsked = true
                scope.launch { readTranscriptsReady(known.cachedPages) }
            }
        }
        val initial = term?.trim().orEmpty()
        if (initial.length >= service.minTerm) {
            _state.update { it.copy(query = initial) }
            submit()
        }
    }

    /** The transcripts' status was asked for: answered or failed, once is enough. */
    private var statusAsked = false

    /** What that one read answered: a later [start] still offers « Podcasts ». */
    private var transcriptsReady = 0

    /** What the session knows before any search (read once, on `io`). */
    private data class Known(
        val recent: List<String>,
        val admin: Boolean,
        val sources: List<SearchSource>,
        val marks: Map<String, SourceMark>,
        val cachedPages: Int,
    )

    /** The core's locks: on `io`. */
    private fun readMarks(): Map<String, SourceMark> =
        runCatching { service.sourceMarks() }.getOrDefault(emptyList()).associateBy { it.source }

    /**
     * `Search.svelte`: a failed status read counts as known with nothing ready,
     * and a scope left on « Podcasts » that is not offered goes back to the
     * library.
     */
    private suspend fun readTranscriptsReady(cachedPages: Int) {
        val ready = try {
            withContext(io) { service.transcriptsReady() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            0
        }
        transcriptsReady = ready
        val offered = ready > 0 || cachedPages > 0
        _state.update { it.copy(podcastMode = it.podcastMode || offered) }
        if (!_state.value.podcastMode && _state.value.scope == SearchScope.PODCASTS) {
            chooseScope(SearchScope.LIBRARY)
        }
    }

    // -- the box ---------------------------------------------------------------

    /** A key was typed or deleted. The debounce is restarted on every key. */
    fun onQuery(text: String) {
        val offer = runCatching { service.importOffer(text) }.getOrNull()
        val term = text.trim()
        val shown = _state.value.let { it.answer?.takeIf { a -> a.term == term && !it.stale } }
        _state.update { it.copy(query = text, importOffer = offer) }
        // A key that leaves the trimmed term as it was (a trailing space) changes
        // nothing: the list on screen already answers it, and its fallback keeps
        // its own beat ("same result, cheaper"; `submit()` has the same guard).
        if (shown != null && offer == null) return
        loadJob?.cancel()
        youtubeJob?.cancel()
        beatJob?.cancel()
        // A new term: the wide search was the previous one's.
        wideJob?.cancel()
        _state.update { it.copy(wide = WideUi.Idle) }
        if (offer != null || term.length < service.minTerm) {
            // Nothing to search: a link is an import, and an empty box names
            // nothing (`Search.svelte#run`'s own two guards).
            _state.update {
                it.copy(
                    answer = null,
                    failure = null,
                    loading = false,
                    stale = false,
                    youtube = YoutubeUi.Idle,
                )
            }
            return
        }
        if (_state.value.scope == SearchScope.LIBRARY && runCatching { service.isVideoLink(text) }.getOrDefault(false)) {
            // One video's link is whole as it stands: no other key to wait for.
            loadJob = scope.launch { load(term, askFallbackNow = true) }
            return
        }
        val beat = if (_state.value.scope == SearchScope.PODCASTS) TRANSCRIPT_DEBOUNCE_MS else DEBOUNCE_MS
        startBeat()
        loadJob = scope.launch {
            delay(beat)
            load(term, askFallbackNow = false)
        }
    }

    /**
     * Enter: the search at once, the fallback at once, the term remembered.
     *
     * **A term the list on screen already answers is not asked again** — Enter
     * then only closes the keyboard and remembers the term. The SPA re-runs its
     * `run(term)` here; on a phone link that is a second identical request for a
     * list the person is already reading ("same result, cheaper", CLAUDE.md), and
     * the fallback is still asked if it never answered.
     */
    fun submit() {
        val term = _state.value.query.trim()
        if (term.length < service.minTerm || _state.value.importOffer != null) return
        val current = _state.value
        val already = current.answer?.takeIf { it.term == term && !current.stale }
        remember(term)
        if (already != null) {
            if (current.youtube !is YoutubeUi.Waiting && !already.youtubeAnswered) {
                armFallback(term, already)
            }
            return
        }
        loadJob?.cancel()
        youtubeJob?.cancel()
        loadJob = scope.launch { load(term, askFallbackNow = true) }
    }

    /** A chip of « Récents »: the term is a search this person chose. */
    fun useRecent(term: String) {
        _state.update { it.copy(query = term, importOffer = null) }
        submit()
    }

    /**
     * The screen is going away: a term that was really SEARCHED is remembered, a
     * half-typed word is not (`Search.svelte#onDestroy`: `searchedFor === q`).
     */
    fun leave() {
        val state = _state.value
        val searched = state.searchedTerm
        if (searched != null && searched == state.term) {
            remember(searched)
        }
    }

    /**
     * « Explorer » tapped again while shown: the tab's first screen, its styles,
     * whatever was asked (the web's `Search.svelte#goHome`). From another tab it
     * is found as it was left: the page stays composed.
     */
    fun home() {
        leave()
        onQuery("")
        chooseTab(SearchTab.All)
        chooseScope(SearchScope.LIBRARY)
    }

    /** [term] goes on top of « Récents », on the device and on the screen, which outlives its visits. */
    private fun remember(term: String) = kv {
        val recent = withContext(io) {
            runCatching { service.noteSearch(term) }
            runCatching { service.recentSearches() }.getOrNull()
        }
        if (recent != null) _state.update { it.copy(recent = recent) }
    }

    /**
     * A long press on ONE chip of « Récents »: that term goes at once, the
     * others stay in their order (one write, no request), and
     * [undoForgetRecent] puts the row back as it was — Google's and YouTube
     * Music's history, without a dialog.
     */
    fun forgetRecent(term: String) {
        val before = _state.value.recent
        if (before.none { it.equals(term, ignoreCase = true) }) return
        forgotten = before
        _state.update { state -> state.copy(recent = state.recent.filterNot { it.equals(term, ignoreCase = true) }) }
        kv { withContext(io) { runCatching { service.forgetSearch(term) } } }
    }

    /** « Annuler » after [forgetRecent]: the chips and the device's list as they were. */
    fun undoForgetRecent() {
        val previous = forgotten ?: return
        forgotten = null
        _state.update { it.copy(recent = previous) }
        kv { withContext(io) { runCatching { service.keepRecentSearches(previous) } } }
    }

    /** The row of « Récents » before the last [forgetRecent], for its « Annuler ». */
    private var forgotten: List<String>? = null

    /** « Effacer » — the device forgets them (one write, no request). */
    fun clearRecent() {
        // The chips go at once; the write follows on `io`, and a read still in
        // flight cannot bring them back (it ran before, `kv` keeps the order).
        _state.update { it.copy(recent = emptyList()) }
        kv {
            withContext(io) { runCatching { service.clearRecentSearches() } }
            _state.update { it.copy(recent = emptyList()) }
        }
    }

    /**
     * A source chip: the library, the transcripts, or the shows.
     *
     * The parameter is [next] and not `scope`: the model's own
     * `scope: CoroutineScope` would be shadowed, and `scope.launch` would stop
     * compiling (measured).
     */
    fun chooseScope(next: SearchScope) {
        if (next == _state.value.scope) return
        // The fallback of the library read still in flight must not land on this
        // scope (its rows are library rows), and its line is not this scope's.
        youtubeJob?.cancel()
        wideJob?.cancel()
        _state.update {
            it.copy(
                scope = next,
                wide = WideUi.Idle,
                answer = null,
                failure = null,
                stale = false,
                loading = false,
                youtube = YoutubeUi.Idle,
            )
        }
        val term = _state.value.term
        if (term.length >= service.minTerm) {
            loadJob?.cancel()
            startBeat()
            loadJob = scope.launch { load(term, askFallbackNow = false) }
        }
    }

    /** A tab: switching costs NOTHING (the answer already holds every family). */
    fun chooseTab(tab: SearchTab) = _state.update { it.copy(tab = tab) }

    /** « Réessayer » on a failed read. */
    fun retry() {
        val term = _state.value.term
        if (term.length < service.minTerm) return
        loadJob?.cancel()
        startBeat()
        loadJob = scope.launch { load(term, askFallbackNow = false) }
    }

    /**
     * « Réessayer » on the fallback's own line: ONE more request, for the term on
     * screen (`Search.svelte#runYoutube(true)`).
     */
    fun retryFallback() {
        val term = _state.value.term
        if (term.length < service.minTerm) return
        youtubeJob?.cancel()
        youtubeJob = scope.launch { askFallback(term, wait = false) }
    }

    /**
     * The YouTube chip: it turns the fallback off for this screen, or back on.
     *
     * Off, the video rows leave the list at once — a re-read of the answer this
     * device kept, **0 requests** (`Search.svelte` re-ranks with `yt ?` its hits
     * `: []`). On, a term the fallback already answered is not asked again; a
     * term that failed is.
     */
    fun toggleYoutube() {
        val on = !_state.value.youtubeOn
        if (!on) wideJob?.cancel()
        // Off: YouTube is off for this screen, its wide videos go with it.
        _state.update { it.copy(youtubeOn = on, wide = if (on) it.wide else WideUi.Idle) }
        youtubeJob?.cancel()
        val term = _state.value.term
        youtubeJob = scope.launch {
            if (term.length < service.minTerm) {
                _state.update { it.copy(youtube = YoutubeUi.Idle) }
                return@launch
            }
            val kept = runCatching {
                withContext(io) { service.cachedSearch(term, _state.value.scope, on) }
            }.getOrNull()
            if (kept != null && term == _state.value.term) paint(kept, stale = _state.value.stale)
            if (_state.value.answer?.linked == true) {
                // A link's video is kept by this screen, not by the device.
                showLinked(term, on)
                return@launch
            }
            if (!on) {
                _state.update { it.copy(youtube = YoutubeUi.Idle) }
                return@launch
            }
            val answer = _state.value.answer ?: return@launch
            if (answer.youtubeAnswered) {
                _state.update { it.copy(youtube = YoutubeUi.Added(answer.youtube)) }
            } else {
                askFallback(term, wait = false)
            }
        }
    }

    // -- the wide YouTube search -------------------------------------------------

    /**
     * « Chercher plus largement sur YouTube » (and its « Réessayer »): ONE
     * request, `wide=1`, for the term on screen. The button says it is working
     * at once; a second press while it is in flight is ignored. The answer is
     * the videos the list does not show, best match first; a refusal is the
     * section's own sentence with « Réessayer », the list above untouched.
     */
    fun searchWide() {
        val current = _state.value
        val term = current.term
        if (term.length < service.minTerm || current.scope != SearchScope.LIBRARY) return
        if (current.wideHere is WideUi.Loading) return
        wideJob?.cancel()
        _state.update { it.copy(wide = WideUi.Loading(term)) }
        wideJob = scope.launch {
            try {
                val fallback = _state.value.youtubeOn
                val answer = withContext(io) { service.youtubeWide(term, fallback) }
                if (term != _state.value.term || _state.value.scope != SearchScope.LIBRARY) return@launch
                val failure = answer.failure
                _state.update {
                    it.copy(
                        wide = if (failure != null) {
                            WideUi.Failed(term, failure)
                        } else {
                            WideUi.Done(term, answer.tracks)
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (term != _state.value.term) return@launch
                _state.update { it.copy(wide = WideUi.Failed(term, SearchFallback.FAILED)) }
            }
        }
    }

    // -- the radio -------------------------------------------------------------

    /**
     * « Lancer la radio »: the titles already on screen open the queue, the first
     * one before any request, and the player's own refill asks for the rest one
     * at a time. Two presses in one burst are one launch.
     */
    fun launchRadio() {
        val term = _state.value.term
        if (term.length < service.minTerm) return
        radio.begin(term, player, { toast("La radio n'a pas pu démarrer : ${NzErrors.text(it)}. Réessayer.") }) { player ->
            val plan = withContext(io) { service.searchAsRadio(term) }
            if (plan.tracks.isNotEmpty() && plan.contextId.isNotEmpty()) {
                player.play(plan.tracks, plan.contextKind, plan.contextId)
            } else if (player.stillChosen()) {
                toast("La radio n'a rien à jouer pour cette recherche.")
            }
        }
    }

    private val radio = LateStart<SearchPlayer>(scope) { term -> _state.update { it.copy(radioBusy = term != null) } }

    /**
     * A show card or the best result's « + » (`PodcastCard.svelte#add`): a show
     * the library holds opens; a catalogue one is subscribed first
     * (`actions.js#subscribeToPodcast`), then the show the server answered
     * opens. Its page did not exist before, so opening the provider's id ended
     * on « Podcast introuvable ».
     */
    fun openShow(show: SearchEntity) {
        val held = show.id.isNotBlank() && show.id != show.deezerId
        if (held || show.deezerId.isBlank()) {
            _state.update { it.copy(openShow = show.id) }
            return
        }
        if (_state.value.subscribing != null) return
        _state.update { it.copy(subscribing = show.deezerId) }
        scope.launch {
            try {
                val id = withContext(io) { service.subscribePodcast(show.deezerId) }
                toast("Podcast ajouté")
                _state.update { it.copy(subscribing = null, openShow = id.ifBlank { null }) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(subscribing = null) }
                toast("Échec de l'ajout du podcast : ${NzErrors.text(e)}")
            }
        }
    }

    /** The entry opened [State.openShow]. */
    fun consumeOpenShow() {
        _state.update { it.copy(openShow = null) }
    }

    // -- internals -------------------------------------------------------------

    /** The kept copy, the fresh answer, then the fallback's beat. */
    private suspend fun load(term: String, askFallbackNow: Boolean) {
        // A newer key already started: this read is not the one on screen.
        if (term != _state.value.term) return
        _state.update {
            it.copy(
                loading = it.answer?.term != term,
                failure = null,
                youtube = if (it.answer?.term == term) it.youtube else YoutubeUi.Idle,
            )
        }
        // 1. What this device kept paints at once (0 requests).
        val kept = runCatching {
            withContext(io) { service.cachedSearch(term, _state.value.scope, _state.value.youtubeOn) }
        }.getOrNull()
        if (kept != null && term == _state.value.term) {
            paint(kept, stale = true)
        }
        // 2. The network replaces it.
        try {
            val fresh = withContext(io) {
                service.search(term, _state.value.scope, _state.value.youtubeOn)
            }
            if (term != _state.value.term || fresh.scope != _state.value.scope) return
            // Its empty list is a question, not an answer: « nothing found » is
            // never on screen before YouTube said so.
            if (fresh.linked) _state.update { it.copy(youtube = YoutubeUi.Waiting) }
            paint(fresh, stale = false)
            if (fresh.linked) {
                noVideo = fresh
                youtubeJob?.cancel()
                youtubeJob = scope.launch { showLinked(term, _state.value.youtubeOn) }
                return
            }
            // The library is on screen; the source that leads is slow today and
            // its page follows (one read, `pending`), never holding the others.
            _state.update { it.copy(loading = fresh.pending && !fresh.hasResults, failure = null) }
            if (askFallbackNow) {
                youtubeJob?.cancel()
                youtubeJob = scope.launch { askFallback(term, wait = false) }
            } else {
                armFallback(term, fresh)
            }
            if (fresh.pending) {
                val whole = withContext(io) { service.searchWhole(term, _state.value.youtubeOn) }
                if (term != _state.value.term || whole.scope != _state.value.scope) return
                paint(whole, stale = false)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (term != _state.value.term) return
            // `NzError::Unsupported` (rule 7): the server predates the route.
            val unsupported = e is NzException.Unsupported
            if (unsupported && _state.value.scope == SearchScope.PODCASTS) {
                // Rule 7: an older server hides the entry instead of failing every
                // visit. The chip goes away and the library comes back.
                _state.update {
                    it.copy(
                        podcastsAvailable = false,
                        scope = SearchScope.LIBRARY,
                        loading = false,
                        failure = null,
                    )
                }
                toast("La recherche dans les transcriptions n'est pas disponible sur ce serveur.")
                // The library comes back for real: `chooseScope` had cleared its list.
                val back = _state.value.term
                if (back.length >= service.minTerm) {
                    loadJob = scope.launch { load(back, askFallbackNow = false) }
                }
                return
            }
            if (_state.value.answer?.term == term) {
                // The copy stays, and says it is one ("Hors ligne · version mémorisée").
                _state.update { it.copy(stale = true, loading = false) }
            } else {
                _state.update { it.copy(failure = NzErrors.text(e), loading = false) }
            }
        }
    }

    /**
     * A pasted video's link (`Search.svelte#run`): YouTube alone is asked, at
     * once, and what it has is the whole list. Off or not offered, there is
     * nothing to ask. The video found stays for the chip pressed again.
     */
    private suspend fun showLinked(term: String, on: Boolean) {
        val found = video?.takeIf { it.term == term }
        val empty = noVideo?.takeIf { it.term == term }
        when {
            !on -> _state.update { it.copy(answer = empty ?: it.answer, youtube = YoutubeUi.Idle) }
            found != null -> paint(found, stale = false)
            _state.value.sources.none { it.id == YOUTUBE } -> _state.update { it.copy(youtube = YoutubeUi.Idle) }
            else -> askFallback(term, wait = false)
        }
    }

    /** The video of the last pasted link, and that link's list without it. */
    private var video: SearchAnswer? = null
    private var noVideo: SearchAnswer? = null

    /** Arms the fallback's own beat once an answer is on screen. */
    private fun armFallback(term: String, answer: SearchAnswer) {
        if (_state.value.scope != SearchScope.LIBRARY) return
        if (!_state.value.youtubeOn) return
        if (!answer.youtubeAvailable) return
        // A term the fallback already answered is never re-asked on its own
        // (`Search.svelte`'s `ytAnswerHere`).
        if (answer.youtubeAnswered) {
            _state.update { it.copy(youtube = YoutubeUi.Added(answer.youtube)) }
            return
        }
        youtubeJob?.cancel()
        youtubeJob = scope.launch { askFallback(term, wait = true) }
    }

    /**
     * Asks the fallback, once, and weaves its rows into the SAME list.
     *
     * A failure is a line under the list, never an empty screen: the catalogue's
     * rows stay, and « Réessayer » asks once more.
     */
    private suspend fun askFallback(term: String, wait: Boolean) {
        if (term != _state.value.term || _state.value.scope != SearchScope.LIBRARY) return
        if (wait) {
            _state.update { it.copy(youtube = YoutubeUi.Waiting) }
            beatJob?.join()
            if (term != _state.value.term || _state.value.scope != SearchScope.LIBRARY) return
        } else {
            _state.update { it.copy(youtube = YoutubeUi.Waiting) }
        }
        // Each source on its own: what one found is drawn while another is slow.
        // Those that answered are not asked again (a « Réessayer » is for the rest).
        // A link is YouTube's: another source knows nothing of it.
        val linked = _state.value.answer?.takeIf { it.term == term }?.linked == true
        val left = _state.value.sources.filterNot { it.id in answeredFor(term) || (linked && it.id != YOUTUBE) }
        val failures = arrayOfNulls<YoutubeUi.Failed>(left.size)
        coroutineScope {
            left.forEachIndexed { index, source ->
                launch {
                    failures[index] = askSource(term, source)
                }
            }
        }
        if (term != _state.value.term || _state.value.scope != SearchScope.LIBRARY) return
        val failed = failures.firstOrNull { it != null }
        _state.update { it.copy(youtube = failed ?: YoutubeUi.Added(it.answer?.youtube ?: 0)) }
    }

    /** One source's hits, drawn as they come; `null`, or why it added nothing. */
    private suspend fun askSource(term: String, source: SearchSource): YoutubeUi.Failed? =
        try {
            val woven = withContext(io) { service.sourceHits(term, source.id) }
            val failure = woven.youtubeFailure
            if (term == _state.value.term && _state.value.scope == SearchScope.LIBRARY) {
                if (failure == null) answered = term to (answeredFor(term) + source.id)
                if (failure == null && woven.linked) video = woven
                paint(woven, stale = _state.value.stale)
            }
            failure?.let { YoutubeUi.Failed(it, source.name) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            YoutubeUi.Failed(SearchFallback.FAILED, source.name)
        }

    /** The sources that answered for the term on screen, in this visit. */
    private var answered: Pair<String, Set<String>> = "" to emptySet()

    private fun answeredFor(term: String): Set<String> = answered.takeIf { it.first == term }?.second.orEmpty()

    /** One answer on screen; the fallback's standing comes with it. */
    private suspend fun paint(answer: SearchAnswer, stale: Boolean) {
        // Read OUTSIDE the update (its lambda may run twice, and an FFI call is
        // not something to repeat for a state change), on `io`, and only while
        // the session has not already said the shows exist.
        val admin = _state.value.showsAvailable ||
            withContext(io) { runCatching { service.isAdmin() }.getOrDefault(false) }
        val sources = if (answer.youtubeAvailable && !_state.value.youtubeAvailable) {
            withContext(io) { runCatching { service.sources() }.getOrDefault(emptyList()) }
        } else {
            emptyList()
        }
        val marks = _state.value.marks.ifEmpty { withContext(io) { readMarks() } }
        _state.update {
            it.copy(
                answer = answer,
                marks = marks,
                stale = stale,
                loading = false,
                failure = null,
                showsAvailable = it.showsAvailable || admin,
                podcastMode = it.podcastMode || admin,
                sources = it.sources.ifEmpty { sources },
                youtube = when {
                    answer.youtubeFailure == null && answer.youtubeAnswered -> YoutubeUi.Added(answer.youtube)
                    else -> it.youtube
                },
            )
        }
    }

    companion object {
        /** `Search.svelte#onInput`'s debounce: 280 ms after the last key (was 250). */
        const val DEBOUNCE_MS = 280L

        /** `Search.svelte`'s passages beat (`trTimer`): 300 ms after the last key. */
        const val TRANSCRIPT_DEBOUNCE_MS = 300L

        /** The SPA's fallback beat: 800 ms after the last keystroke. */
        const val YOUTUBE_MS = 800L

        /** The source a pasted video's link belongs to. */
        const val YOUTUBE = "youtube"

        /** The SPA's `RECENT_MAX`. */
        const val RECENT_MAX = 5

        /** `nz_search_wide_offer_below()`: under 3 YouTube rows, the wide search is offered. */
        const val WIDE_OFFER_BELOW = 3
    }
}
