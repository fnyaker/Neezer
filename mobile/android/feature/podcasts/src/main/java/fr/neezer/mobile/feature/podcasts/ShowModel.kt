package fr.neezer.mobile.feature.podcasts

import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzLoan
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.bridge.pollBeat
import fr.neezer.mobile.bridge.screenFlow
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.ChaptersData
import uniffi.nz_ffi.EpisodeData
import uniffi.nz_ffi.EpisodeMarkerData
import uniffi.nz_ffi.ListHandle
import uniffi.nz_ffi.ShowData
import uniffi.nz_ffi.TranscribeSettingsData
import uniffi.nz_ffi.TranscriptSearchData

/**
 * One show: its header, its episodes paged by cursor, the archive switch, the
 * transcription card, the search inside the transcripts, and the chapters and
 * markers of the rows (`routes/Show.svelte` ported, lot MB13).
 *
 * Three things this model owns that the SPA's screen does in its own script, and
 * that are the acceptance's rows:
 *
 * - **the 2 000-episode list** — the page opens with 50 rows and one request,
 *   and each further page is one request of 50 when the viewport reaches the
 *   end ([onVisible]); the rows live in Rust behind a `ListHandle`, so a screen
 *   never holds 2 000 of them;
 * - **the resume position** — read from the device's own map, so an episode
 *   resumes where it stopped with the link down (0 requests);
 * - **the transcription job** — started optimistically, then followed by the page's
 *   own re-read ([watchShowTranscripts]), and the archive switch polled while its count
 *   moves (`watchArchive`, the SPA's 6 s and its five-stall stop).
 *
 * Every call into the core runs on [io], never on the caller's thread: a sync
 * FFI call reads the disk, and UniFFI polls an async one on the thread that
 * awaits it (JSON parsed and the store written on Main while the list scrolls,
 * audit 2026-12-03, finding 5). Every WRITE runs on [writes], which outlives
 * the screen: leaving the page right after « Archiver » no longer cancels the
 * request half-way (finding 3).
 */
class ShowModel(
    private val service: PodcastService,
    private val player: PodcastsPlayer,
    private val scope: CoroutineScope,
    /** The SPA's debounce for the show search (`SEARCH_DELAY`). */
    private val debounceMs: Long = 300,
    /** The archive poll's period (`POLL_MS`). Tests drive `pollArchive` directly. */
    private val archivePollMs: Long = 6_000,
    /** Where every core call runs; a test passes its own dispatcher. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /** Where a write runs, so it finishes after the page is left. */
    private val writes: CoroutineScope = NzWrites.scope,
    /**
     * `$isAdmin && CAN_ADMIN`: the transcription settings are an
     * administrator's read (`Show.svelte#onMount`); the app passes the
     * identity's flag (`ShowEntry`), a non-admin asks nothing (the route is
     * admin-only: every show open was a 403).
     */
    private val admin: Boolean = true,
    /** The show page's re-read while an episode is transcribed (`TRANSCRIPT_POLL_MS`). */
    private val showPollMs: Long = SHOW_POLL_MS,
    /**
     * Whether this model is a SHOW PAGE (`Show.svelte`, which re-reads itself
     * while a transcription runs) — not the player's episode panel, which
     * holds a show model for one episode's card and follows it through the
     * transcript panel's own poll.
     */
    private val watchShow: Boolean = true,
    /** The session's settings, read once across shows (`lib/transcript.js`'s store). */
    private val settingsMemo: TranscribeSettingsMemo = TranscribeSettingsMemo.Session,
    /** A failure's sentence; a JVM test has no core to ask for a typed one. */
    private val causeText: (Throwable) -> String = { NzErrors.text(it) },
    /**
     * How a `429`'s `Retry-After` is waited out before the ONE retry
     * (`withRateLimitRetry`); a test passes its own clock.
     */
    private val waitRetry: suspend (Int) -> Unit = { seconds -> delay(seconds * 1_000L) },
) {
    /** Everything the show page draws. */
    data class State(
        val id: String = "",
        val show: ShowData? = null,
        val stale: Boolean = false,
        val loading: Boolean = true,
        val failure: String? = null,
        /** [failure] is a `404`: nothing to try again. */
        val missing: Boolean = false,
        /** The windowed handle over the loaded episodes, `null` before the load. */
        val handle: ListHandle? = null,
        /** How many episodes the device holds for this show. */
        val loaded: Int = 0,
        /** « Lire » picks an episode up where the person left it: « Reprendre ». */
        val resumes: Boolean = false,
        /** The cursor of the next page, `null` on the last one. */
        val next: String? = null,
        /**
         * The drawn rows of the visible window, by absolute index — rows of the
         * list [epoch] names, never of a list it replaced.
         */
        val cards: Map<Int, EpisodeData> = emptyMap(),
        /**
         * Bumps when a page REPLACES the list (the copy, then the fresh read):
         * an index means another episode afterwards, so the cards of the old
         * list are dropped and a fetch started on it lands nowhere.
         */
        val epoch: Long = 0,
        val loadingMore: Boolean = false,
        val moreFailure: String? = null,
        /** The archive switch is in flight. */
        val archiveBusy: Boolean = false,
        /** The server is still archiving: the line says « Archivage en cours ». */
        val archiving: Boolean = false,
        val transcribeBusy: Boolean = false,
        val transcribeSettings: TranscribeSettingsData? = null,
        val transcribeFailure: String? = null,
        /** `false` when the server has no transcription routes at all (rule 7). */
        val transcribeSupported: Boolean = true,
        /** `all`, `recent` or `none` — the catch-up the switch will ask for. */
        val backlog: String = "all",
        /** How many episodes « Transcrire » will queue. */
        val batchCount: Int = 5,
        val searchQuery: String = "",
        val search: TranscriptSearchData? = null,
        val searchBusy: Boolean = false,
        val searchFailure: String? = null,
        /** [searchFailure] is a server nobody reached (`searchError.offline`), not its refusal. */
        val searchOffline: Boolean = false,
        /** Seconds before the server takes a search again (`searchRetryLeft`), 0 when it does. */
        val searchRetryLeft: Int = 0,
        /** Seconds the full transcription queue asked for (`retryLeft`): the panel's button counts them down. */
        val startRetryLeft: Int = 0,
        val searchFor: String = "",
        val chapters: Map<String, ChaptersData> = emptyMap(),
        val chapterBusy: Set<String> = emptySet(),
        val chapterFailure: Map<String, String> = emptyMap(),
        val markers: Map<String, List<EpisodeMarkerData>> = emptyMap(),
        /** The sheet's episode id, when the chapter sheet is open. */
        val sheet: String? = null,
        /**
         * The sheet's episode when it is outside the drawn window (a passage
         * opened from Rechercher), so the panel never says « pas chargé ».
         */
        val sheetCard: EpisodeData? = null,
        /** The sheet opens on « Transcription » (a passage), not on its chapters. */
        val sheetTranscript: Boolean = false,
        val message: String? = null,
        /** « Se désabonner » asked: the confirmation is open. */
        val confirmUnsubscribe: Boolean = false,
        /** The `DELETE` is in flight: the confirmation's button says so. */
        val unsubscribing: Boolean = false,
        val version: Long = 0,
    ) {
        /** The SPA's `readyCount`: transcripts of the loaded page that are ready. */
        val readyCount: Int
            get() = cards.values.count { it.transcript?.ready == true }

        /** The SPA's `archivedEpisodes`: the loaded rows that are on the server. */
        val archivedCount: Int
            get() = cards.values.count { it.archived }

        /**
         * The SPA's `eligible`: archived episodes with no usable transcript —
         * what « Transcrire » queues.
         */
        val eligible: List<EpisodeData>
            get() = cards.toSortedMap().values
                .filter { episode ->
                    episode.archived &&
                        (episode.transcript == null ||
                            episode.transcript?.status in setOf("none", "error", "stopped"))
                }
                .sortedByDescending { it.published }

        /** The transcription running or leased right now, if any. */
        val activeTranscript: EpisodeData?
            get() = cards.toSortedMap().values.firstOrNull {
                val status = it.transcript?.status
                status == "running" || status == "leased"
            }

        val queuedCount: Int
            get() = cards.values.count { it.transcript?.status == "queued" }

        /** « Transcrire » offers 5, 10 or 20 (`batchOptions`). */
        val batchChoices: List<Int>
            get() = PodcastsCopy.batchChoices(eligible.size)

        /** « 1,2 h d'audio » — the estimate above the batch button. */
        val audioSeconds: Long
            get() = eligible.sumOf { it.durationS.toLong() }

        /** The search panel exists once one transcript is ready (the SPA's rule). */
        val showSearch: Boolean
            get() = searchBusy || searchQuery.isNotEmpty() || cards.values.any { it.transcript?.ready == true }

        /** The hits take the list's place; a failed search gives it back (`searching = false`). */
        val isSearching: Boolean get() = searchQuery.trim().isNotEmpty() && searchFailure == null

        /**
         * The list's key for row [index], unique whatever [cards] holds: the
         * episode id for the first row that holds it, the index otherwise. A
         * LazyColumn crashes on a duplicate key, and an id held at two indices
         * (a list that shifted under its cards) used to be exactly that.
         */
        fun rowKey(index: Int): String {
            val card = cards[index] ?: return "s:$index"
            return if (firstIndex[card.id] == index) "e:${card.id}" else "d:$index"
        }

        private val firstIndex: Map<String, Int> by lazy {
            val out = HashMap<String, Int>(cards.size)
            cards.keys.sorted().forEach { at -> out.putIfAbsent(cards.getValue(at).id, at) }
            out
        }
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var loadJob: Job? = null
    private var moreJob: Job? = null
    private var searchJob: Job? = null
    private var archiveJob: Job? = null
    private var searchRetryJob: Job? = null
    private var startRetryJob: Job? = null
    private var showWatchJob: Job? = null
    private var settingsJob: Job? = null
    private var stalled = 0

    /** The rows the viewport last reported, re-read when a page replaces the list. */
    private var lastWindow: IntRange? = null

    /** One core call, on [io]. */
    private suspend fun <T> core(block: suspend PodcastService.() -> T): T =
        withContext(io) { service.block() }

    /** Opens the show: the copy first, then the first page (2 requests). */
    fun load(id: String) {
        if (_state.value.id == id && loadJob?.isActive == true) return
        loadJob?.cancel()
        archiveJob?.cancel()
        searchRetryJob?.cancel()
        showWatchJob?.cancel()
        lastWindow = null
        _state.value = State(id = id, epoch = _state.value.epoch + 1)
        // `onMount`: the settings beside the page, whatever the page answers
        // (contract `podcasts/open-show-failed`), once per session.
        loadTranscribeSettings()
        loadJob = scope.launch {
            screenFlow(
                cached = { core { cachedShow(id) } },
                fresh = { core { show(id) } },
            ).collect { value ->
                when (value) {
                    is ScreenState.Loading -> _state.update { it.copy(loading = true) }
                    is ScreenState.Ready -> replace(value.data, stale = value.stale)
                    is ScreenState.Failed -> _state.update {
                        it.copy(
                            loading = false,
                            failure = if (it.show == null) value.cause else null,
                            missing = it.show == null && value.missing,
                            stale = it.show != null,
                            version = it.version + 1,
                        )
                    }
                }
            }
        }
    }

    fun retry() {
        val id = _state.value.id
        if (id.isNotEmpty()) load(id)
    }

    /**
     * A page that REPLACES the list landed (the device's copy, then the fresh
     * read). Its index 0 may be another episode than the old list's (one
     * published since): the old cards are dropped, not kept beside a shifted
     * list. The rows the viewport shows are read from the NEW list first (one
     * in-memory call) and land in the same state as the page, so the screen
     * never paints a skeleton frame nor a stale row.
     *
     * Measured (`a fresh page with a new episode on top shifts every row`):
     * before, 12 of 21 drawn rows were the copy's episode one index off and
     * one id was held at two indices (the LazyColumn's duplicate-key crash);
     * now 0 and 0.
     *
     * [grown]: a poll put that many episodes into the list this page holds. The
     * rows in view are that much further down it, so they are read too: the
     * LazyColumn finds each by its key and nothing moves under the finger.
     */
    private suspend fun replace(page: uniffi.nz_ffi.ShowPageData, stale: Boolean, grown: Int = 0) {
        val id = _state.value.id
        val loaded = page.loaded.toInt()
        val window = lastWindow?.let { range ->
            val first = range.first.coerceIn(0, (loaded - 1).coerceAtLeast(0))
            first..(range.last + grown).coerceIn(first, (loaded - 1).coerceAtLeast(first))
        }
        val fetched = if (window != null && loaded > 0) {
            runCatching { core { episodeCards(id, window.first, window.last - window.first + 1) } }
                .getOrNull()
                .orEmpty()
        } else {
            emptyList()
        }
        val markers = markersOf(fetched)
        val resumes = resumesNow(id)
        val cards = HashMap<Int, EpisodeData>(fetched.size)
        if (window != null) {
            fetched.forEachIndexed { offset, card ->
                cards[window.first + offset] = card.copy(markers = markers[card.id] ?: card.markers)
            }
        }
        if (_state.value.id != id) return
        _state.update { current ->
            current.copy(
                show = page.show,
                handle = page.episodes,
                loaded = loaded,
                resumes = resumes,
                next = page.next,
                cards = cards,
                epoch = current.epoch + 1,
                markers = current.markers + markers,
                loading = false,
                failure = null,
                stale = stale,
                loadingMore = false,
                moreFailure = null,
                version = current.version + 1,
            )
        }
        // A grown list is a poll's own: it is being watched already.
        if (!stale && grown == 0) startWatching()
    }

    /**
     * `showmerge.js#mergeShowPoll`: episodes published while the page is open
     * join it at the top. The core merged them into the page it holds; the
     * screen reads that page again (disk, no request), after a further page
     * still landing on the old order.
     */
    private suspend fun takeNew(id: String, added: Int) {
        if (added <= 0) return
        moreJob?.join()
        val page = core { cachedShow(id) } ?: return
        if (_state.value.id == id) replace(page, stale = false, grown = added)
    }

    /**
     * A further page landed: it APPENDS to the list, so every index held so
     * far still names the same episode and the cards stay.
     */
    private fun append(page: uniffi.nz_ffi.ShowPageData) {
        _state.update { current ->
            current.copy(
                show = page.show,
                handle = page.episodes,
                loaded = page.loaded.toInt(),
                next = page.next,
                loading = false,
                failure = null,
                stale = false,
                loadingMore = false,
                moreFailure = null,
                version = current.version + 1,
            )
        }
        startWatching()
    }

    /** The SPA's `pollArchive`/`watchTranscript` start: a job still running. */
    private fun startWatching() {
        val state = _state.value
        if (archiveJob?.isActive != true && state.archiving) {
            archiveJob = scope.launch { pollArchiveLoop() }
        }
        watchShowTranscripts()
    }

    /**
     * `watchTranscript` (`Show.svelte:515`): while an episode of the page is
     * being transcribed (`queued`, `leased`, `running` — on the device's page or
     * on a chip the model just set), ONE `GET /api/podcast/<id>?limit=50` every
     * 15 s (`showStatus`, merged into the held rows), and the chips follow. It
     * ends when none is active, and with the page. Measured: the phone had no
     * such re-read, a chip stayed « En attente » until the show was reopened
     * (contract `podcasts/show-transcript-watch`).
     */
    private fun watchShowTranscripts() {
        if (!watchShow || showWatchJob?.isActive == true) return
        val id = _state.value.id
        if (id.isEmpty()) return
        showWatchJob = scope.launch {
            while (isActive && _state.value.id == id) {
                if (!anyActiveTranscript(id)) break
                pollBeat(showPollMs)
                if (_state.value.id != id) break
                // The archive poll re-reads the same page every 6 s meanwhile
                // (`pollDelay`: one chain, never two).
                if (archiveJob?.isActive == true) continue
                val fresh = try {
                    core { showStatus(id) }
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (_: Throwable) {
                    null
                }
                if (fresh != null && _state.value.id == id) {
                    _state.update { it.copy(show = fresh.show, version = it.version + 1) }
                    takeNew(id, fresh.added.toInt())
                    refreshRows()
                }
            }
        }
    }

    /** `hasActiveTranscript(data)`: the held page, or a chip set optimistically. */
    private suspend fun anyActiveTranscript(id: String): Boolean {
        val local = _state.value.cards.values.any { it.transcript?.status in ACTIVE }
        if (local) return true
        return runCatching { core { activeTranscripts(id) } }.getOrDefault(0) > 0
    }

    // -- the windowed list ---------------------------------------------------

    /**
     * The viewport reported rows `first..last` (and whether it is still
     * scrolling).
     *
     * Two jobs: fetch the CARDS of the rows about to be drawn (one FFI call, no
     * request, only for rows not held yet), and ask the NEXT cursor once the
     * viewport is within a page of the end (`loadMoreEpisodes`'s job, one
     * request of 50 rows).
     */
    fun onVisible(first: Int, last: Int, scrolling: Boolean) {
        val state = _state.value
        if (state.loaded == 0) return
        val start = first.coerceIn(0, state.loaded - 1)
        val end = last.coerceIn(start, state.loaded - 1)
        lastWindow = start..end
        val missing = (start..end).any { state.cards[it] == null }
        if (missing) {
            val epoch = state.epoch
            scope.launch {
                val cards = core { episodeCards(state.id, start, end - start + 1) }
                if (cards.isEmpty()) return@launch
                val markers = markersOf(cards)
                _state.update { current ->
                    // Read on a list that was replaced meanwhile: these indices
                    // name other episodes now.
                    if (current.epoch != epoch || current.id != state.id) return@update current
                    val next = HashMap(current.cards)
                    cards.forEachIndexed { offset, card ->
                        val at = start + offset
                        next[at] = card.copy(
                            markers = markers[card.id] ?: card.markers,
                        )
                    }
                    current.copy(cards = next, markers = current.markers + markers, version = current.version + 1)
                }
            }
        }
        // The next page: one request per 50 rows, and only when the finger is
        // really reading the end of the list (never during a fling).
        if (!scrolling && end >= state.loaded - LIST_AHEAD && state.next != null) {
            loadMore()
        }
    }

    /** `loadMoreEpisodes`: append the next cursor's page (one request). */
    fun loadMore() {
        val state = _state.value
        if (state.next == null || moreJob?.isActive == true) return
        _state.update { it.copy(loadingMore = true, moreFailure = null) }
        moreJob = scope.launch {
            try {
                val page = core { showMore(state.id) }
                append(page)
            } catch (error: Throwable) {
                _state.update {
                    it.copy(
                        loadingMore = false,
                        moreFailure = NzErrors.text(error),
                        version = it.version + 1,
                    )
                }
            }
        }
    }

    // -- the archive switch --------------------------------------------------

    /**
     * `toggleAuto`: the switch moves FIRST, then the request; a refusal puts it
     * back and says why. What it queued is toasted (rule 2: a job says what it
     * did), and the count is polled while it moves.
     */
    fun toggleAuto() {
        val state = _state.value
        val show = state.show ?: return
        if (state.archiveBusy) return
        val on = !show.autoArchive
        _state.update {
            it.copy(
                show = show.copy(autoArchive = on),
                archiveBusy = true,
                message = null,
                version = it.version + 1,
            )
        }
        writes.launch {
            try {
                val answer = core { autoArchive(state.id, on) }
                _state.update {
                    it.copy(
                        show = it.show?.copy(
                            autoArchive = answer.show.autoArchive,
                            archivedCount = answer.show.archivedCount,
                        ) ?: answer.show,
                        archiveBusy = false,
                        message = if (on && answer.queued > 0u) {
                            PodcastsCopy.archiveQueued(answer.queued.toInt())
                        } else {
                            null
                        },
                        version = it.version + 1,
                    )
                }
                if (on && answer.queued > 0u) {
                    stalled = 0
                    _state.update { it.copy(archiving = true) }
                    archiveJob?.cancel()
                    archiveJob = scope.launch { pollArchiveLoop() }
                }
            } catch (error: Throwable) {
                _state.update {
                    it.copy(
                        show = it.show?.copy(autoArchive = show.autoArchive),
                        archiveBusy = false,
                        message = NzErrors.text(error),
                        version = it.version + 1,
                    )
                }
            }
        }
    }

    /**
     * One archive poll: the show's status (ONE request, `showStatus`), and stop
     * as soon as it is complete, the switch is off, or five polls moved nothing
     * (`STALL_POLLS`).
     *
     * It used to re-read the show with `show()`, which made the core store the
     * first page ALONE: past 50 rows the list drew skeletons forever and
     * « Charger plus » read page 2 again (finding 6). The status keeps the
     * device's rows and cursor; when the count moved, the rows held are re-read
     * so an episode just archived says so.
     */
    suspend fun pollArchiveOnce() {
        val state = _state.value
        val show = state.show ?: return
        if (!state.archiving || !show.autoArchive) {
            _state.update { it.copy(archiving = false) }
            return
        }
        val before = show.archivedCount
        val status = try {
            core { showStatus(state.id) }
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (_: Throwable) {
            null
        }
        val fresh = status?.show
        if (fresh != null) {
            val reachable = reachable(fresh, state.cards)
            val moved = fresh.archivedCount > before
            stalled = if (moved) 0 else stalled + 1
            _state.update {
                it.copy(
                    show = fresh,
                    archiving = fresh.archivedCount.toInt() < reachable && stalled < STALL_POLLS,
                    version = it.version + 1,
                )
            }
            takeNew(state.id, status.added.toInt())
            if (moved) refreshRows()
        } else {
            stalled += 1
            if (stalled >= STALL_POLLS) _state.update { it.copy(archiving = false) }
        }
    }

    private suspend fun pollArchiveLoop() {
        while (scope.isActive && _state.value.archiving) {
            pollBeat(archivePollMs)
            pollArchiveOnce()
        }
    }

    /** Episodes the provider still serves: what « complete » is measured against. */
    private fun reachable(show: ShowData, cards: Map<Int, EpisodeData>): Int {
        val gone = cards.values.count { it.unavailable && !it.archived }
        return (show.episodeCount.toInt() - gone).coerceAtLeast(0)
    }

    // -- the transcription card ---------------------------------------------

    /**
     * `loadTranscribeSettings` (`lib/transcript.js:330`): an administrator's
     * read, ONCE per session across shows (a ready answer is kept in
     * [settingsMemo]; one in flight is not asked twice); « Réessayer » forces
     * `?probe=1`. A refusal says « unsupported » only on 404/403, as the SPA
     * decides — the old model asked `OPTIONS /api/transcribe/status` on top
     * (docs/parity/05-podcasts.md rows 12, 45).
     */
    fun loadTranscribeSettings(force: Boolean = false) {
        if (!admin) return
        val state = _state.value
        if (!force) {
            if (state.transcribeSettings != null) return
            settingsMemo.ready()?.let { kept ->
                _state.update {
                    it.copy(
                        transcribeSettings = kept,
                        transcribeSupported = true,
                        transcribeFailure = null,
                        version = it.version + 1,
                    )
                }
                return
            }
            if (settingsJob?.isActive == true) return
        }
        _state.update { it.copy(transcribeFailure = null) }
        settingsJob = scope.launch {
            try {
                val settings = core { transcribeSettings(probe = force) }
                settingsMemo.keep(settings)
                _state.update {
                    it.copy(
                        transcribeSettings = settings,
                        transcribeSupported = true,
                        transcribeFailure = null,
                        version = it.version + 1,
                    )
                }
            } catch (error: kotlinx.coroutines.CancellationException) {
                throw error
            } catch (error: Throwable) {
                // A 404/403 is not a failure to show: the server has no such
                // route for this person, and the card goes away (rule 7).
                val refused = refusesTranscription(error)
                _state.update {
                    it.copy(
                        transcribeFailure = if (refused) null else NzErrors.text(error),
                        transcribeSupported = !refused,
                        version = it.version + 1,
                    )
                }
            }
        }
    }

    /** The SPA's `supported = !(status === 404 || status === 403)`. */
    private fun refusesTranscription(error: Throwable): Boolean = when (error) {
        is uniffi.nz_ffi.NzException.Unsupported -> true
        is uniffi.nz_ffi.NzException.Server -> error.status.toInt() == 404 || error.status.toInt() == 403
        else -> false
    }

    /**
     * `withRateLimitRetry` (`lib/transcript.js:129`): a `429` that says when
     * (`Retry-After`, the core's [uniffi.nz_ffi.NzException.NotReady]) is waited
     * out ONCE, the person told, and the call made again; a second refusal is
     * the answer. Never a loop.
     */
    private suspend fun <T> withRateLimitRetry(onWait: (Int) -> Unit = {}, call: suspend () -> T): T =
        try {
            call()
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Throwable) {
            val seconds = (error as? uniffi.nz_ffi.NzException.NotReady)?.retryAfterS?.toInt()
            if (seconds == null || seconds <= 0) throw error
            onWait(seconds)
            waitRetry(seconds)
            call()
        }

    /** The server's code of a refused start, all its `detail` holds (`wire.rs#start_refusal`). */
    private fun startCode(error: Throwable): String? = when (error) {
        is uniffi.nz_ffi.NzException.QueueFull -> "queue_full"
        is uniffi.nz_ffi.NzException.Server -> error.detail
        is uniffi.nz_ffi.NzException.Conflict -> error.detail
        else -> null
    }

    /** `transcribeError`: the web's sentence for a refused start. */
    private fun startCause(error: Throwable): String =
        PodcastsCopy.transcribeCause(startCode(error)) ?: causeText(error)

    /** `startRetryCountdown`: a full queue is final, its seconds only hold the panel's button. */
    private fun countDownStart(error: Throwable) {
        val seconds = (error as? uniffi.nz_ffi.NzException.QueueFull)?.retryAfterS?.toInt() ?: 0
        if (seconds <= 0) return
        startRetryJob?.cancel()
        _state.update { it.copy(startRetryLeft = seconds, version = it.version + 1) }
        startRetryJob = scope.launch {
            while (_state.value.startRetryLeft > 0) {
                delay(1_000)
                _state.update {
                    it.copy(startRetryLeft = (it.startRetryLeft - 1).coerceAtLeast(0), version = it.version + 1)
                }
            }
        }
    }

    private fun tooMany(seconds: Int) {
        _state.update {
            it.copy(message = PodcastsCopy.rateLimited(seconds), version = it.version + 1)
        }
    }

    fun setBacklog(mode: String) {
        _state.update { it.copy(backlog = mode, version = it.version + 1) }
    }

    fun setBatchCount(count: Int) {
        _state.update { it.copy(batchCount = count, version = it.version + 1) }
    }

    /** `toggleShowTranscribe`: the switch first, the whole backlog it queued. */
    fun toggleShowTranscribe() {
        val state = _state.value
        val show = state.show ?: return
        if (state.transcribeBusy || state.transcribeSettings == null) return
        val on = !show.autoTranscribe
        _state.update {
            it.copy(
                show = show.copy(autoTranscribe = on),
                transcribeBusy = true,
                message = null,
                version = it.version + 1,
            )
        }
        writes.launch {
            try {
                // The SPA's body: on → `{auto, backlog, language}` (the show's
                // language, else « auto »); off → `{auto: false}`.
                val language = if (on) show.transcribeLanguage.ifEmpty { "auto" } else null
                val answer = withRateLimitRetry(onWait = { seconds ->
                    _state.update { it.copy(show = show) }
                    tooMany(seconds)
                }) {
                    core {
                        setShowTranscribe(
                            state.id,
                            auto = on,
                            backlog = if (on) state.backlog else null,
                            language = language,
                        )
                    }
                }
                val queued = answer.queued.toInt()
                val skipped = answer.skipped.toInt()
                _state.update {
                    it.copy(
                        show = answer.show ?: it.show,
                        transcribeBusy = false,
                        message = when {
                            on && queued > 0 -> PodcastsCopy.transcribeQueued(queued)
                            on && skipped > 0 -> PodcastsCopy.transcribeSkipped(skipped, null)
                            on -> "Aucun épisode à transcrire pour le moment."
                            else -> null
                        },
                        version = it.version + 1,
                    )
                }
                // The rows' chips reflect the queue: re-read the page so a
                // « En attente » appears where the server accepted one, and
                // follow it (`watchTranscript()` after an `on`).
                if (on && queued > 0) refreshRows()
                if (on) watchShowTranscripts()
            } catch (error: Throwable) {
                _state.update {
                    it.copy(
                        show = it.show?.copy(autoTranscribe = show.autoTranscribe),
                        transcribeBusy = false,
                        message = NzErrors.text(error),
                        version = it.version + 1,
                    )
                }
            }
        }
    }

    /** The show's language (`setShowLanguage`): optimistic, rolled back. */
    fun setLanguage(code: String) {
        val state = _state.value
        val show = state.show ?: return
        val previous = show.transcribeLanguage
        _state.update {
            it.copy(show = show.copy(transcribeLanguage = code), version = it.version + 1)
        }
        writes.launch {
            try {
                val answer = core {
                    setShowTranscribe(
                        state.id,
                        auto = null,
                        backlog = null,
                        language = code,
                    )
                }
                _state.update {
                    it.copy(show = answer.show ?: it.show, version = it.version + 1)
                }
            } catch (error: Throwable) {
                _state.update {
                    it.copy(
                        show = it.show?.copy(transcribeLanguage = previous),
                        message = NzErrors.text(error),
                        version = it.version + 1,
                    )
                }
            }
        }
    }

    /** `startOne`: one episode queued, the chip optimistic. */
    fun startOne(episodeId: String) {
        val before = _state.value.cards.values.firstOrNull { it.id == episodeId }?.transcript
        _state.update { setTranscript(it, episodeId, QUEUED) }
        writes.launch {
            try {
                withRateLimitRetry(onWait = { seconds ->
                    _state.update { setTranscript(it, episodeId, before) }
                    tooMany(seconds)
                }) {
                    core { startTranscript(episodeId, language = null, force = false) }
                }
                // The chip stays « En attente » (the SPA's `setEpisodeTranscript`):
                // the device's page still says what it said before the start, so
                // re-reading it here put the old chip back. The 15 s re-read
                // brings the server's word.
                _state.update {
                    setTranscript(it, episodeId, QUEUED).let { next ->
                        next.copy(message = PodcastsCopy.ONE_QUEUED, version = next.version + 1)
                    }
                }
                watchShowTranscripts()
            } catch (error: Throwable) {
                _state.update { setTranscript(it, episodeId, before) }
                countDownStart(error)
                _state.update {
                    it.copy(message = startCause(error), version = it.version + 1)
                }
            }
        }
    }

    /**
     * `startBatch`: the newest eligible episodes, ONE request each, in order.
     * A full queue stops the batch at once and a second 429 does too (the SPA's
     * rule); the count that was accepted is what the toast says.
     */
    fun startBatch() {
        val state = _state.value
        if (state.transcribeBusy || state.transcribeSettings == null) return
        val wanted = state.eligible.take(state.batchCount)
        if (wanted.isEmpty()) return
        val previous = wanted.associate { it.id to it.transcript }
        _state.update { current ->
            var next = current.copy(transcribeBusy = true, message = null)
            wanted.forEach { next = setTranscript(next, it.id, QUEUED) }
            next.copy(version = next.version + 1)
        }
        writes.launch {
            var accepted = 0
            var skipped = 0
            var cause: String? = null
            for ((index, episode) in wanted.withIndex()) {
                try {
                    withRateLimitRetry(onWait = ::tooMany) {
                        core { startTranscript(episode.id, language = null, force = false) }
                    }
                    accepted += 1
                } catch (error: Throwable) {
                    val code = startCode(error)
                    if (code == "already_running") {
                        accepted += 1
                        _state.update { setTranscript(it, episode.id, QUEUED) }
                        continue
                    }
                    skipped += 1
                    cause = cause ?: startCause(error)
                    _state.update { setTranscript(it, episode.id, previous[episode.id]) }
                    val full = code == "queue_full" || error is uniffi.nz_ffi.NzException.NotReady ||
                        (error is uniffi.nz_ffi.NzException.Server && error.status.toInt() == 429)
                    if (full) {
                        // Never sent: these are not « En attente » (`Show.svelte:284`).
                        _state.update { current ->
                            wanted.drop(index + 1).fold(current) { next, rest ->
                                setTranscript(next, rest.id, previous[rest.id])
                            }
                        }
                        break
                    }
                }
            }
            _state.update {
                it.copy(
                    transcribeBusy = false,
                    message = when {
                        accepted > 0 && skipped > 0 ->
                            "${PodcastsCopy.transcribeQueued(accepted)} · " +
                                PodcastsCopy.transcribeSkipped(skipped, cause)
                        accepted > 0 -> PodcastsCopy.transcribeQueued(accepted)
                        skipped > 0 -> PodcastsCopy.transcribeSkipped(skipped, cause)
                        else -> "Aucun épisode à transcrire."
                    },
                    version = it.version + 1,
                )
            }
            if (accepted > 0) watchShowTranscripts()
        }
    }

    /** `stopTranscript`: the server keeps what it wrote (`done_ms`). */
    fun stopTranscript(episodeId: String) {
        writes.launch {
            try {
                core { stopTranscript(episodeId) }
                // The SPA's local `stopped`: the device's page still says
                // `running`, so re-reading it here put the old chip back.
                _state.update { setTranscript(it, episodeId, STOPPED) }
            } catch (error: Throwable) {
                _state.update {
                    it.copy(message = NzErrors.text(error), version = it.version + 1)
                }
            }
        }
    }

    /** A forced restart, for the panel's menu (`force: true`, a language). */
    fun restartTranscript(episodeId: String, language: String) {
        writes.launch {
            try {
                withRateLimitRetry(onWait = ::tooMany) {
                    core { startTranscript(episodeId, language, force = true) }
                }
                _state.update { setTranscript(it, episodeId, QUEUED) }
                watchShowTranscripts()
            } catch (error: Throwable) {
                countDownStart(error)
                _state.update {
                    it.copy(message = startCause(error), version = it.version + 1)
                }
            }
        }
    }

    /** `removeTranscript`: the server's text and this device's pages. */
    fun deleteTranscript(episodeId: String) {
        writes.launch {
            try {
                core { deleteTranscript(episodeId) }
                _state.update { setTranscript(it, episodeId, null) }
            } catch (error: Throwable) {
                _state.update {
                    it.copy(message = NzErrors.text(error), version = it.version + 1)
                }
            }
        }
    }

    // -- the search inside the transcripts -----------------------------------

    fun setSearchQuery(query: String) {
        searchJob?.cancel()
        val term = query.trim()
        if (term.length < PodcastsModel.MIN_CHARACTERS) searchRetryJob?.cancel()
        _state.update {
            val short = term.length < PodcastsModel.MIN_CHARACTERS
            // The server refused and said until when: the countdown stays, nothing is « en cours ».
            val waiting = !short && it.searchRetryLeft > 0
            it.copy(
                searchQuery = query,
                searchFailure = if (waiting) it.searchFailure else null,
                searchRetryLeft = if (short) 0 else it.searchRetryLeft,
                search = if (short) null else it.search,
                searchBusy = !short && !waiting,
                version = it.version + 1,
            )
        }
        if (term.length < PodcastsModel.MIN_CHARACTERS) return
        searchJob = scope.launch {
            delay(debounceMs)
            runSearch(term)
        }
    }

    fun retrySearch() {
        val term = _state.value.searchQuery.trim()
        if (term.length < PodcastsModel.MIN_CHARACTERS) return
        searchJob?.cancel()
        searchJob = scope.launch { runSearch(term) }
    }

    fun clearSearch() {
        searchJob?.cancel()
        searchRetryJob?.cancel()
        _state.update {
            it.copy(
                searchQuery = "",
                search = null,
                searchBusy = false,
                searchFailure = null,
                searchRetryLeft = 0,
                searchFor = "",
                version = it.version + 1,
            )
        }
    }

    /** `startSearchRetry`: a `429` counts down on screen, and [runSearch] sends nothing meanwhile. */
    private fun startSearchRetry(seconds: Int) {
        searchRetryJob?.cancel()
        _state.update { it.copy(searchRetryLeft = seconds, version = it.version + 1) }
        searchRetryJob = scope.launch {
            while (_state.value.searchRetryLeft > 0) {
                delay(1_000)
                _state.update {
                    it.copy(searchRetryLeft = (it.searchRetryLeft - 1).coerceAtLeast(0), version = it.version + 1)
                }
            }
        }
    }

    private suspend fun runSearch(term: String) {
        if (_state.value.searchRetryLeft > 0) return
        _state.update { it.copy(searchBusy = true, searchFailure = null, version = it.version + 1) }
        try {
            val answer = core { showSearch(_state.value.id, term, SHOW_SEARCH_LIMIT) }
            if (_state.value.searchQuery.trim() != term) return
            _state.update {
                it.copy(
                    search = answer,
                    searchBusy = false,
                    searchFor = term,
                    searchFailure = null,
                    version = it.version + 1,
                )
            }
        } catch (error: kotlinx.coroutines.CancellationException) {
            throw error
        } catch (error: Throwable) {
            if (_state.value.searchQuery.trim() != term) return
            val wait = (error as? uniffi.nz_ffi.NzException.NotReady)?.retryAfterS?.toInt() ?: 0
            if (wait > 0) startSearchRetry(wait)
            _state.update {
                it.copy(
                    search = null,
                    searchBusy = false,
                    searchFor = term,
                    searchFailure = causeText(error),
                    // The web's status 0: no network, or no answer in time.
                    searchOffline = error is uniffi.nz_ffi.NzException.Offline ||
                        error is uniffi.nz_ffi.NzException.Timeout,
                    version = it.version + 1,
                )
            }
        }
    }

    // -- chapters ------------------------------------------------------------

    /**
     * `toggleChapters`/`loadChapters`: the copy first (0 requests), then one
     * request; a failure keeps the copy with « Hors ligne — dernière copie ».
     */
    fun loadChapters(episodeId: String, force: Boolean = false) {
        val state = _state.value
        if (!force && state.cachedChapter(episodeId) != null) return
        if (state.chapterBusy.contains(episodeId)) return
        _state.update {
            it.copy(
                chapterBusy = it.chapterBusy + episodeId,
                chapterFailure = it.chapterFailure - episodeId,
                version = it.version + 1,
            )
        }
        scope.launch {
            val cached = runCatching { core { cachedChapters(episodeId) } }.getOrNull()
            if (cached != null) {
                _state.update {
                    it.copy(chapters = it.chapters + (episodeId to cached), version = it.version + 1)
                }
            }
            try {
                val fresh = core { chapters(episodeId) }
                _state.update {
                    it.copy(
                        chapters = it.chapters + (episodeId to fresh),
                        chapterBusy = it.chapterBusy - episodeId,
                        version = it.version + 1,
                    )
                }
            } catch (error: Throwable) {
                _state.update {
                    it.copy(
                        chapterBusy = it.chapterBusy - episodeId,
                        chapterFailure = it.chapterFailure + (episodeId to NzErrors.text(error)),
                        version = it.version + 1,
                    )
                }
            }
        }
    }

    fun openSheet(episodeId: String) {
        loadChapters(episodeId)
        _state.update { it.copy(sheet = episodeId, version = it.version + 1) }
    }

    fun closeSheet() {
        _state.update { it.copy(sheet = null, sheetCard = null, sheetTranscript = false, version = it.version + 1) }
    }

    /**
     * `requestEpisodePanel(id, "transcript")` from Rechercher: the episode's
     * panel, on its transcript. Its card is read from the episodes the device
     * holds for this show (a disk read, no request); one it does not hold says
     * so instead of opening an empty panel.
     */
    fun openRequested(episodeId: String, transcript: Boolean = true) {
        scope.launch {
            val state = _state.value
            val card = state.cards.values.firstOrNull { it.id == episodeId }
                ?: runCatching { core { episodeCards(state.id, 0, state.loaded) } }
                    .getOrNull()
                    ?.firstOrNull { it.id == episodeId }
            if (card == null) {
                _state.update {
                    it.copy(message = "Épisode absent des épisodes chargés", version = it.version + 1)
                }
                return@launch
            }
            loadChapters(episodeId)
            _state.update {
                it.copy(
                    sheet = episodeId,
                    sheetCard = card,
                    sheetTranscript = transcript,
                    version = it.version + 1,
                )
            }
        }
    }

    // -- markers -------------------------------------------------------------

    /** `addMarkerAt`: the chip appears first; a refusal removes it and says why. */
    fun addMarker(episodeId: String, seconds: Double, label: String? = null) {
        val positionMs = (seconds.coerceAtLeast(0.0) * 1000).toInt()
        writes.launch {
            try {
                val marker = core { addMarker(episodeId, positionMs, label) }
                _state.update { current ->
                    val list = (current.markers[episodeId] ?: current.cards.values
                        .firstOrNull { it.id == episodeId }?.markers ?: emptyList()) + marker
                    current.copy(
                        markers = current.markers + (episodeId to list.sortedBy { it.positionMs }),
                        cards = current.cards.mapValues { (_, card) ->
                            if (card.id == episodeId) {
                                card.copy(markers = list.sortedBy { it.positionMs })
                            } else {
                                card
                            }
                        },
                        message = "Marqueur ajouté à ${PodcastsCopy.duration(marker.seconds.toInt())}",
                        version = current.version + 1,
                    )
                }
            } catch (error: Throwable) {
                _state.update {
                    it.copy(message = NzErrors.text(error), version = it.version + 1)
                }
            }
        }
    }

    /**
     * `removeMarker`: the chip goes first and comes back on a refusal — on the
     * episode's list AND on its card, which is what the row draws. The list it
     * starts from is the one the screen shows (the map, else the card's own), so
     * removing one chip never empties a card the map holds nothing for.
     */
    fun removeMarker(marker: EpisodeMarkerData) {
        val episodeId = marker.episodeId
        val before = _state.value
        val previousList = before.markers[episodeId]
            ?: before.cards.values.firstOrNull { it.id == episodeId }?.markers.orEmpty()
        val remaining = previousList.filterNot { it.id == marker.id }
        _state.update { current ->
            current.copy(
                markers = current.markers + (episodeId to remaining),
                cards = current.cards.withMarkers(episodeId, remaining),
                version = current.version + 1,
            )
        }
        writes.launch {
            try {
                core { removeMarker(marker.id) }
                _state.update {
                    it.copy(message = "Marqueur supprimé", version = it.version + 1)
                }
            } catch (error: Throwable) {
                _state.update { current ->
                    current.copy(
                        markers = current.markers + (episodeId to previousList),
                        cards = current.cards.withMarkers(episodeId, previousList),
                        message = NzErrors.text(error),
                        version = current.version + 1,
                    )
                }
            }
        }
    }

    private fun Map<Int, EpisodeData>.withMarkers(
        episodeId: String,
        markers: List<EpisodeMarkerData>,
    ): Map<Int, EpisodeData> = mapValues { (_, card) ->
        if (card.id == episodeId) card.copy(markers = markers) else card
    }

    // -- playing -------------------------------------------------------------

    /**
     * A tap on an episode's play button (`Show.svelte#toggle`/`#playFrom`): the
     * loaded page becomes the queue, starting at [index]; the same episode
     * toggles instead of restarting.
     */
    fun play(index: Int) {
        val state = _state.value
        val card = state.cards[index] ?: return
        val chosen = player.atTap()
        scope.launch {
            withContext(io) {
                if (NzLoan.playingKey(player.snapshot()?.current?.key) == card.id) {
                    player.toggle()
                    return@withContext
                }
                val episodes = service.episodeCards(state.id, 0, state.loaded.coerceAtLeast(index + 1))
                if (episodes.isEmpty()) return@withContext
                chosen.play(episodes.map { it.row }, index, state.id)
            }
        }
    }

    /**
     * « Lire » / « Reprendre » (`Show.svelte#playAll`): the loaded page becomes the
     * queue, begun at the episode the person was in the middle of, else at the
     * newest not heard. The rule is the core's (`Core::show_start`), read at the
     * tap: what was heard since the page opened counts.
     */
    fun playAll() {
        val state = _state.value
        if (state.loaded == 0) return
        val player = player.atTap()
        scope.launch {
            withContext(io) {
                val start = service.showStart(state.id).index.toInt()
                val episodes = service.episodeCards(state.id, 0, state.loaded.coerceAtLeast(start + 1))
                if (episodes.isEmpty()) return@withContext
                player.play(episodes.map { it.row }, start.coerceIn(episodes.indices), state.id)
            }
        }
    }

    /** What plays moved, or an episode was settled: « Lire » or « Reprendre » again. */
    fun refreshStart() {
        val id = _state.value.id
        if (id.isEmpty() || _state.value.loaded == 0) return
        scope.launch {
            val resumes = resumesNow(id)
            _state.update { if (it.id == id && it.resumes != resumes) it.copy(resumes = resumes) else it }
        }
    }

    private suspend fun resumesNow(id: String): Boolean =
        runCatching { core { showStart(id) }.resumes }.getOrDefault(false)

    /** A marker tap or a resume: seek (or start there and seek). */
    fun playAt(episodeId: String, seconds: Double) {
        val state = _state.value
        val index = indexOf(state, episodeId)
        if (index < 0) return
        val card = state.cards[index] ?: return
        val player = player.atTap()
        scope.launch {
            withContext(io) {
                if (NzLoan.playingKey(player.snapshot()?.current?.key) == card.id) {
                    player.seek(seconds)
                    return@withContext
                }
                val episodes = service.episodeCards(state.id, 0, state.loaded.coerceAtLeast(index + 1))
                if (episodes.isEmpty()) return@withContext
                player.play(episodes.map { it.row }, index, state.id)
                if (seconds > 0) player.seek(seconds)
            }
        }
    }

    // -- « Se désabonner » (`Show.svelte#unsubscribe`, admin) ---------------

    fun askUnsubscribe() {
        _state.update { it.copy(confirmUnsubscribe = true, version = it.version + 1) }
    }

    fun cancelUnsubscribe() {
        if (_state.value.unsubscribing) return
        _state.update { it.copy(confirmUnsubscribe = false, version = it.version + 1) }
    }

    /**
     * ONE `DELETE /api/podcast/<id>`; the archive stays on the server. Done: the
     * page is left ([onDone], the SPA's `push("/library/podcasts")`) — the core
     * already re-read the list the Podcasts page paints. Failed: the
     * confirmation closes and the cause is toasted.
     */
    fun unsubscribe(onDone: () -> Unit) {
        val state = _state.value
        if (state.unsubscribing || state.id.isEmpty()) return
        _state.update { it.copy(unsubscribing = true, message = null, version = it.version + 1) }
        writes.launch {
            try {
                core { unsubscribe(state.id) }
                _state.update {
                    it.copy(unsubscribing = false, confirmUnsubscribe = false, version = it.version + 1)
                }
                // It leads out of the page: not once the person has left it by themselves.
                if (scope.isActive) onDone()
            } catch (error: Throwable) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                _state.update {
                    it.copy(
                        unsubscribing = false,
                        confirmUnsubscribe = false,
                        message = NzErrors.text(error),
                        version = it.version + 1,
                    )
                }
            }
        }
    }

    // -- the messages --------------------------------------------------------

    fun consumeMessage() {
        _state.update { it.copy(message = null) }
    }

    fun stop() {
        loadJob?.cancel()
        moreJob?.cancel()
        searchJob?.cancel()
        archiveJob?.cancel()
        searchRetryJob?.cancel()
        showWatchJob?.cancel()
    }

    // -- helpers -------------------------------------------------------------

    private fun State.cachedChapter(episodeId: String): ChaptersData? = chapters[episodeId]

    /**
     * « Marquer comme écouté » ([heard]) or « non écouté » from an episode's
     * menu (`podcastProgress.js#markEpisodeFinished` / `markEpisodeUnplayed`):
     * the row says « Terminé » (or loses its resume bar) in this frame, and the
     * player writes its mirror and the server — the position's ONE writer.
     */
    fun markHeard(episodeId: String, heard: Boolean) {
        val card = _state.value.cards.values.firstOrNull { it.id == episodeId } ?: return
        val duration = card.position?.durationS?.takeIf { it > 0u } ?: card.durationS
        val position = if (heard) {
            uniffi.nz_ffi.EpisodePositionData(
                seconds = duration,
                durationS = duration,
                finished = true,
                fraction = 1.0,
                remainingS = 0u,
                pending = false,
            )
        } else {
            null
        }
        _state.update { current ->
            val at = indexOf(current, episodeId)
            if (at < 0) {
                current
            } else {
                current.copy(
                    cards = current.cards + (at to card.copy(position = position)),
                    version = current.version + 1,
                )
            }
        }
        player.markEpisode(episodeId, heard, duration.toDouble())
        refreshStart()
    }

    private fun indexOf(state: State, episodeId: String): Int =
        state.cards.entries.firstOrNull { it.value.id == episodeId }?.key ?: -1

    private suspend fun refreshRows() {
        val state = _state.value
        if (state.loaded == 0) return
        val cards = runCatching {
            core { episodeCards(state.id, 0, minOf(state.loaded, ROWS_TO_REFRESH)) }
        }.getOrNull() ?: return
        _state.update { current ->
            if (current.epoch != state.epoch || current.id != state.id) return@update current
            val next = HashMap(current.cards)
            cards.forEachIndexed { at, card -> next[at] = card }
            current.copy(cards = next, version = current.version + 1)
        }
    }

    /** The markers the store holds for these rows (disk only, no request). */
    private suspend fun markersOf(cards: List<EpisodeData>): Map<String, List<EpisodeMarkerData>> {
        val out = HashMap<String, List<EpisodeMarkerData>>()
        for (card in cards) {
            val markers = runCatching { core { episodeMarkers(card.id) } }.getOrNull()
            if (!markers.isNullOrEmpty()) out[card.id] = markers
        }
        return out
    }

    private fun setTranscript(
        state: State,
        episodeId: String,
        transcript: uniffi.nz_ffi.TranscriptInfoData?,
    ): State {
        val index = indexOf(state, episodeId)
        if (index < 0) return state
        val card = state.cards[index] ?: return state
        return state.copy(
            cards = state.cards + (index to card.copy(transcript = transcript)),
            version = state.version + 1,
        )
    }

    companion object {
        /** `Show.svelte#TRANSCRIPT_POLL_MS`: the page's re-read while a transcription runs. */
        const val SHOW_POLL_MS = 15_000L

        /** `isActiveStatus`: a transcription the server is still working on. */
        val ACTIVE = setOf("queued", "leased", "running")

        /** The SPA's `runShowSearch` limit. */
        const val SHOW_SEARCH_LIMIT = 50

        /** « Charger plus » starts this close to the end of the loaded pages. */
        const val LIST_AHEAD = 10

        /** The archive poll stops after this many polls moved nothing. */
        const val STALL_POLLS = 5

        /** How many rows a refresh re-reads (the first page is 50). */
        const val ROWS_TO_REFRESH = 50

        /** The chip the model writes while a start is in flight. */
        val QUEUED = uniffi.nz_ffi.TranscriptInfoData(
            status = "queued",
            progress = 0.0,
            percent = 0u,
            language = null,
            source = null,
            segmentCount = 0u,
            errorCode = null,
            active = true,
            ready = false,
        )

        private val STOPPED = QUEUED.copy(status = "stopped", active = false)
    }
}
