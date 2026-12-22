package fr.neezer.mobile.feature.podcasts

import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzLibrary
import fr.neezer.mobile.bridge.NzShelf
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.bridge.screenFlow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.ShowData

/**
 * « Podcasts » — the subscriptions, the catalogue search and the subscribe
 * gesture (lot MB13).
 *
 * `routes/Podcasts.svelte` ported: the shows the server holds, a search field
 * that waits **300 ms after the last keystroke** and then asks once
 * (`onInput`/`runSearch`), a card that subscribes by the provider's id
 * (`actions.js#subscribeToPodcast` wraps it in `https://www.deezer.com/show/…`),
 * and a pasted Deezer URL that subscribes on Enter.
 *
 * The first paint is the device's copy ([PodcastService.cachedShows]), then the
 * network replaces it: a warm open costs **0 blocking requests**, and a dead
 * link keeps the copy with its « Hors ligne · version mémorisée » note
 * ([ScreenState.Ready.stale]).
 *
 * Every call into the core runs on [io]: the copy is a disk read, and UniFFI
 * polls an async call on the thread that awaits it (audit 2026-12-03,
 * finding 5).
 */
class PodcastsModel(
    private val service: PodcastService,
    private val scope: CoroutineScope,
    /** The SPA's debounce; a test passes 0 and drives the search itself. */
    private val debounceMs: Long = 300,
    /** Where every core call runs; a test passes its own dispatcher. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Where a write runs: it must end even if the screen is gone (the app passes `NzWrites.scope`). */
    private val writes: CoroutineScope = scope,
) {
    /** Everything the screen draws, in one immutable value. */
    data class State(
        val shows: List<ShowData> = emptyList(),
        /** What is shown is the device's copy. */
        val stale: Boolean = false,
        val loading: Boolean = true,
        /** The list could not be read and there is no copy: the cause. */
        val failure: String? = null,
        /** The search field's own text. */
        val query: String = "",
        val searching: Boolean = false,
        /** The term the results belong to, so a stale answer never lands. */
        val searchingFor: String = "",
        val results: List<ShowData> = emptyList(),
        val searchFailure: String? = null,
        /** The card whose subscribe is in flight (its provider id). */
        val subscribing: String? = null,
        /** A one-line message to toast, consumed by the screen. */
        val message: String? = null,
        /** A show the screen must open (a successful subscribe). */
        val openShow: String? = null,
        /** Bumps on every change, so the screen coalesces two states. */
        val version: Long = 0,
    ) {
        val trimmedQuery: String get() = query.trim()

        /** The SPA hides the grid while a search is on. */
        val searchActive: Boolean get() = trimmedQuery.isNotEmpty()
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var loadJob: Job? = null
    private var searchJob: Job? = null

    /** One core call, on [io]. */
    private suspend fun <T> core(block: suspend PodcastService.() -> T): T =
        withContext(io) { service.block() }

    /** The Podcasts shelf as it was when the shows were last read; null before. */
    @Volatile private var seen: Long? = null

    /** The first load: the copy first, then the server. */
    fun start() {
        if (loadJob?.isActive == true) return
        seen = NzLibrary.version(NzShelf.Podcasts)
        loadJob = scope.launch {
            _state.update { it.copy(loading = true, failure = null) }
            screenFlow(
                cached = { core { cachedShows() } },
                fresh = { core { shows() } },
            ).collect { value ->
                when (value) {
                    is ScreenState.Loading -> _state.update { it.copy(loading = true) }
                    is ScreenState.Ready -> _state.update {
                        it.copy(
                            shows = value.data,
                            stale = value.stale,
                            loading = false,
                            failure = null,
                        )
                    }
                    is ScreenState.Failed -> _state.update {
                        it.copy(
                            loading = false,
                            // A copy is already on screen: it stays, the screen
                            // says it is remembered (the standard's rule).
                            failure = if (it.shows.isEmpty()) value.cause else null,
                            stale = it.shows.isNotEmpty(),
                        )
                    }
                }
            }
        }
    }

    /**
     * Back on the tab: the shows are read again if a show was followed or left
     * elsewhere meanwhile (its page, the search). The grid stays on screen while
     * it reads; a failure keeps it (a step behind is better than empty).
     */
    fun refreshStale() {
        val before = seen ?: return
        if (before == NzLibrary.version(NzShelf.Podcasts) || loadJob?.isActive == true) return
        loadJob = scope.launch { reloadShows() }
    }

    /** « Réessayer »: one click, one attempt (nothing retries by itself). */
    fun retry() {
        loadJob?.cancel()
        loadJob = null
        start()
    }

    /**
     * The search field changed. `onInput`'s rule: one request 300 ms after the
     * last key for ANY non-empty term (one letter included: the SPA sends it,
     * contract `podcasts/search-one-letter`); an empty field clears everything
     * and asks nothing.
     */
    fun setQuery(query: String) {
        searchJob?.cancel()
        asked = null
        val term = query.trim()
        _state.update {
            it.copy(
                query = query,
                searchFailure = null,
                results = if (term.length < SEARCH_MIN) emptyList() else it.results,
                searching = term.length >= SEARCH_MIN,
                searchingFor = if (term.length < SEARCH_MIN) "" else it.searchingFor,
                version = it.version + 1,
            )
        }
        if (term.length < SEARCH_MIN) return
        searchJob = scope.launch {
            delay(debounceMs)
            runSearch(term)
        }
    }

    /** « Réessayer » of the search: the same term, at once. */
    fun retrySearch() {
        val term = _state.value.trimmedQuery
        if (term.length < SEARCH_MIN) return
        searchJob?.cancel()
        searchJob = scope.launch { runSearch(term) }
    }

    /** The keyboard's magnifier: the debounce skipped, and nothing for a term already asked. */
    private fun searchNow() {
        if (asked != _state.value.trimmedQuery) retrySearch()
    }

    /** The term of the last request sent, answered or on its way. */
    private var asked: String? = null

    /** Enter on a pasted Deezer URL: subscribe it and open the show. On a name: search it now. */
    fun submitLink() {
        val term = _state.value.trimmedQuery
        if (!isDeezerUrl(term)) return searchNow()
        subscribe(term, key = term)
    }

    /**
     * `PodcastCard`'s tap or « S'abonner »: the provider's id becomes the URL
     * `POST /api/podcasts` takes, and the screen opens the show that comes back.
     */
    fun subscribeCard(show: ShowData) {
        val url = show.subscribeUrl ?: return
        subscribe(url, key = show.deezerId ?: show.id)
    }

    private fun subscribe(url: String, key: String) {
        if (_state.value.subscribing != null) return
        _state.update {
            it.copy(subscribing = key, message = null, version = it.version + 1)
        }
        writes.launch {
            try {
                val card = core { subscribe(url) }
                _state.update {
                    it.copy(
                        subscribing = null,
                        message = "Podcast ajouté",
                        // The SPA clears the field and the results, then opens
                        // the show it just subscribed.
                        query = "",
                        results = emptyList(),
                        searching = false,
                        searchingFor = "",
                        openShow = card.id.takeIf { id -> id.isNotEmpty() },
                        version = it.version + 1,
                    )
                }
                // No re-read of the list here: the SPA opens the show and reads
                // nothing else (`Podcasts.svelte#onSubmit`,
                // `actions.js#subscribeToPodcast`). The shelf moved
                // (`NzLibrary.after`), so the grid re-reads ONCE when it shows
                // again (`refreshStale`), as the SPA's list does on its mount.
            } catch (error: Throwable) {
                _state.update {
                    it.copy(
                        subscribing = null,
                        message = NzErrors.text(error),
                        version = it.version + 1,
                    )
                }
            }
        }
    }

    private suspend fun reloadShows() {
        // This read covers every change made so far, this tab's own included.
        seen = NzLibrary.version(NzShelf.Podcasts)
        runCatching { core { shows() } }.onSuccess { shows ->
            _state.update { it.copy(shows = shows, stale = false) }
        }
    }

    /** The screen took the message (a toast is not a state). */
    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    /** The screen opened the show the subscribe answered. */
    fun consumeOpen() {
        _state.update { it.copy(openShow = null) }
    }

    fun stop() {
        loadJob?.cancel()
        searchJob?.cancel()
        loadJob = null
        searchJob = null
    }

    private suspend fun runSearch(term: String) {
        asked = term
        _state.update {
            it.copy(searching = true, searchFailure = null, version = it.version + 1)
        }
        try {
            val results = core { search(term) }
            // An answer for a term the person has typed past is DROPPED: the
            // SPA's own `seq` guard, and why two keystrokes never flicker.
            if (_state.value.trimmedQuery != term) return
            _state.update {
                it.copy(
                    results = results,
                    searchingFor = term,
                    searching = false,
                    searchFailure = null,
                    version = it.version + 1,
                )
            }
        } catch (error: Throwable) {
            if (_state.value.trimmedQuery != term) return
            asked = null
            _state.update {
                it.copy(
                    results = emptyList(),
                    searchingFor = term,
                    searching = false,
                    searchFailure = NzErrors.text(error),
                    version = it.version + 1,
                )
            }
        }
    }

    private inline fun MutableStateFlow<State>.update(change: (State) -> State) {
        value = change(value)
    }

    companion object {
        /**
         * The transcript searches' threshold (`Show.svelte#onSearchInput`,
         * `TranscriptPanel#onSearchInput`): a term under two characters asks
         * nothing.
         */
        const val MIN_CHARACTERS = 2

        /**
         * The catalogue search's (`Podcasts.svelte#onInput`): any non-empty
         * term is sent, one letter included.
         */
        const val SEARCH_MIN = 1

        /** The SPA's own test for "this is a Deezer show link". */
        fun isDeezerUrl(term: String): Boolean =
            Regex("""deezer\.com/.*(show|episode)/""").containsMatchIn(term)
    }
}
