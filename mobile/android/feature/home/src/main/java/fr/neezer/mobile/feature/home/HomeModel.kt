package fr.neezer.mobile.feature.home

import fr.neezer.mobile.bridge.LateStart
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzHearts
import fr.neezer.mobile.bridge.ScreenState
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
import uniffi.nz_ffi.FlowPress
import uniffi.nz_ffi.FlowStateData
import uniffi.nz_ffi.FlowStyleData
import uniffi.nz_ffi.HomeData
import uniffi.nz_ffi.TrackRow

/**
 * The home's state machine (lot MB5).
 *
 * Every rule the SPA taught is here, in the order the person meets it, and the
 * whole thing is plain Kotlin over [HomeService] and [PlayerPort] — `HomeModelTest`
 * proves each one on the JVM with a fake, no JNA, no `.so`, no device.
 *
 * - **The cache paints first, the network replaces it** (`screenFlow`): a warm
 *   open shows the device's copy in the first frame and refreshes behind it; a
 *   dead link keeps the copy and the screen says « Hors ligne · version
 *   mémorisée »; with nothing to show, the cause and « Réessayer ».
 * - **A click answers in the same frame.** The notch, the styles and the
 *   discovery level move in [state] BEFORE their request; a refused write rolls
 *   back and raises a toast, never a silent change.
 * - **One request per action**, never a storm: « Lancer le Flow » is one
 *   `POST /flow/next`, a mood card is one `/api/moods/<id>`, « Autres
 *   suggestions » is one `/recommend`, a pressed notch is one `PUT`.
 * - **Play is a command to the player**, through [PlayerPort]: the queue rules
 *   are MB3b's and are not repeated here.
 *
 * The two numbers the lot is held to (empty `home` rows are never asked):
 * a cold open costs the SPA's seven requests, a warm one zero.
 */
class HomeModel(
    private val service: HomeService,
    private val player: PlayerPort,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = { fr.neezer.mobile.designsystem.NzToasts.show(it) },
) {
    data class State(
        /** What to draw: loading, the answer (with the cache flag), or the cause. */
        val screen: ScreenState<HomeData> = ScreenState.Loading,
        /** The style chips' genres, kept for the session. */
        val styles: List<FlowStyleData> = emptyList(),
        /** The genres the Flow rests on (`[]`: the whole taste). */
        val chosen: List<String> = emptyList(),
        /** The Flow's steering, refreshed after every change. */
        val flow: FlowStateData? = null,
        /** The Flow's settings are unfolded, inside the hero. */
        val tuneOpen: Boolean = false,
        /** The Flow's picker panel is open. */
        val flowPanel: Boolean = false,
        /** « Lancer le Flow » is in flight (the glyph spins, a second press is ignored). */
        val starting: Boolean = false,
        /** « Lancer le Flow » from the picker is in flight. */
        val launching: Boolean = false,
        /** The mood whose mix is being fetched. */
        val moodBusy: String? = null,
        /** « Autres suggestions » is in flight. */
        val recoBusy: Boolean = false,
        /** The artists disliked while the page is up: their titles leave it at the tap. */
        val muted: Set<String> = emptySet(),
    ) {
        /** The answer, when there is one to draw. */
        val data: HomeData? = (screen as? ScreenState.Ready)?.data?.without(muted)

        /** What is drawn came from the device and the refresh failed. */
        val stale: Boolean get() = (screen as? ScreenState.Ready)?.stale == true

        /** The notch the hero draws as chosen: the device's, before any answer. */
        val notch: Double? get() = flow?.energy ?: data?.hero?.energy

        /** The discovery level the chip and the panel draw. */
        val level: Double get() = flow?.level ?: data?.discovery?.level ?: 0.35

        /** The four names the hero's tuning panel offers. */
        val discoverySteps get() = data?.discovery?.steps.orEmpty()

        /** The ONE step [level] sits on (`discovery_step`: the last one at or under it): chip AND sentence. */
        val litDiscoveryStep get() = discoverySteps.lastOrNull { level >= it.value - 1e-6 }

        /** The six names the Flow's picker offers. */
        /**
         * The panel's six « Diversité » stops: the device's Flow state carries
         * them, so the player's panel (which never reads the home) has them too.
         */
        val flowSteps get() = flow?.diversitySteps?.takeIf { it.isNotEmpty() }
            ?: data?.discovery?.flowSteps.orEmpty()

        /**
         * The ONE stop [level] lights (`flow.js#diversityIndex`: the nearest,
         * ties upward), computed here so a tap lights its chip before the write
         * answers. A distance test lit two chips at 0.3.
         */
        val diversityIndex: Int get() {
            val steps = flowSteps
            if (steps.isEmpty()) return -1
            val value = level.coerceIn(0.0, 1.0)
            var best = 0
            for (i in 1 until steps.size) {
                if (kotlin.math.abs(steps[i].value - value) <= kotlin.math.abs(steps[best].value - value)) best = i
            }
            return best
        }
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var loading: Job? = null
    private var stylesJob: Job? = null

    init {
        scope.launch { NzHearts.muted.collect { muted -> _state.update { it.copy(muted = muted) } } }
    }

    /** Reads the home: the device's copy first, then the SPA's seven requests. */
    fun load() {
        if (loading?.isActive == true) return
        // The chips' own read, BESIDE the sections (the SPA's `StylePicker`
        // mounts first and asks even when the rest fails); once per session in
        // the core (`flow_styles`), so a second home asks nothing.
        loadStyles()
        loading = scope.launch {
            // The device's own Flow state, before anything: the hero's notches
            // and the chip are the person's on the first frame. Off the main
            // thread: it reads the kv store and the saved queue.
            withContext(io) { publishFlow() }
            screenFlow(
                cached = { withContext(io) { service.cachedHome() } },
                fresh = { withContext(io) { service.home() } },
            ).collect { screen ->
                _state.update { it.copy(screen = screen) }
                if (screen is ScreenState.Ready) publishFlow()
            }
        }
    }

    /**
     * The page is shown AGAIN (a tab, a back navigation): the web's home mounts
     * again and `loadAll()` re-reads its four sections — `/releases`,
     * `/me/artists`, `/moods`, `/recommend` (contract `search/home-reopen`;
     * `If-None-Match` makes each a `304` when nothing changed). The prefs, the
     * Récap years and the chips are the session's (the core's memos). What is
     * on screen stays while the read runs — no skeleton — and stays, flagged,
     * if it fails. Nothing painted yet: the first [load].
     */
    fun revisit() {
        val shown = _state.value.screen as? ScreenState.Ready<HomeData> ?: return load()
        if (loading?.isActive == true) return
        loadStyles()
        loading = scope.launch {
            try {
                val fresh = withContext(io) { service.home() }
                _state.update { it.copy(screen = ScreenState.Ready(fresh, stale = false)) }
                publishFlow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(screen = shown.copy(stale = true, refreshing = false)) }
            }
        }
    }

    /**
     * « Écoutés récemment » again, from the device (no request): the home is
     * read once, but a title heard since — from this page, the player or a
     * notification — belongs in the row the next time it is seen
     * (`Home.svelte` derives it from the `recent` store, live).
     */
    fun refreshRecent() {
        scope.launch {
            val recent = try {
                withContext(io) { service.recentAlbums() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch
            }
            _state.update { state ->
                val ready = state.screen as? ScreenState.Ready ?: return@update state
                val next = ready.data.copy(recent = recent)
                if (next == ready.data) state else state.copy(screen = ready.copy(data = next))
            }
        }
    }

    /**
     * Réglages moved the discovery level: the chips, the line under them and
     * the Flow's picker read the device's state again (no request).
     */
    fun refreshDiscovery() {
        scope.launch { withContext(io) { publishFlow() } }
    }

    /** « Réessayer », from the failure block. */
    fun retry() {
        val failed = _state.value.screen as? ScreenState.Failed
        if (failed != null) {
            failed.retry()
            return
        }
        // A partial answer (« L'accueil n'a pas pu se charger »): read it all again.
        if (_state.value.data == null) return
        loading?.cancel()
        loading = null
        load()
    }

    // -- the Flow's steering ---------------------------------------------------

    /** Unfolds or folds the Flow's settings inside the hero (its genres are asked for on opening). */
    fun tune(open: Boolean) {
        _state.update { it.copy(tuneOpen = open) }
        if (open) loadStyles()
    }

    /** Opens or closes the Flow's picker (its genres are asked for on opening). */
    fun flowPanel(open: Boolean) {
        _state.update { it.copy(flowPanel = open) }
        if (open) loadStyles()
    }

    /**
     * The player's steering ([FlowSteer]): the device's Flow state only — no
     * home request. The genres wait for the picker to open.
     */
    fun loadFlow() {
        scope.launch { withContext(io) { publishFlow() } }
    }

    /** A style chip: the Flow rests on it, or stops doing so (`StylePicker`). */
    fun pickStyle(name: String) {
        val current = _state.value.chosen
        val next = if (current.contains(name)) current - name else (current + name).takeLast(STYLES_MAX)
        // Optimistic: the chip repaints now, the device writes at once (no request).
        _state.update { it.copy(chosen = next) }
        service.setFlowStyles(next)
        publishFlow(styles = next)
    }

    /** « Tout » : the whole taste, no style at all. */
    fun clearStyles() {
        _state.update { it.copy(chosen = emptyList()) }
        service.setFlowStyles(emptyList())
        publishFlow(styles = emptyList())
    }

    /** An energy notch of the hero, or one of the player's controls (+/-). */
    fun chooseNotch(notch: Double?) {
        val before = _state.value.notch
        _state.update { it.copy(flow = it.flow?.copy(energy = notch, energyName = energyName(it, notch))) }
        scope.launch {
            try {
                withContext(io) { service.setEnergy(notch) }
                publishFlow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(flow = it.flow?.copy(energy = before, energyName = energyName(it, before))) }
                toast("Impossible d'enregistrer l'énergie : ${NzErrors.text(e)}. Réessayer.")
            }
        }
    }

    /** One notch up ([direction] > 0) or down, from the player's controls. */
    fun nudge(direction: Int) {
        val next = service.nudgeEnergy(direction) ?: return
        // This Flow's notch, not the hero's (`flow.js#nudgeEnergy`): the next
        // Flow still starts where the home says.
        _state.update { it.copy(flow = it.flow?.copy(sessionEnergy = next)) }
        // The device's own name for the notch: the player's steering has no
        // hero ladder to name it from, and its label went blank on every tap.
        publishFlow()
        reaimIfLive()
    }

    /**
     * A stop of the discovery ladder: the Flow's picker, the hero's slider. The
     * hero stays unfolded: what closes it is the chip that opened it.
     */
    fun chooseDiscovery(level: Double) {
        val before = _state.value.level
        _state.update { it.copy(flow = it.flow?.copy(level = level)) }
        // « Pour toi » follows the level, in the same tick as the save
        // (`discovery.js#settle`: the PUT is fire-and-forget, then every
        // listener — the home's `loadReco(lv)`); the web's contract
        // `search/discovery-level`. A failure keeps the rows on screen.
        if (_state.value.data != null) refreshRecoAt(level)
        scope.launch {
            try {
                withContext(io) { service.setDiscoveryLevel(level) }
                publishFlow()
                reaimIfLive()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(flow = it.flow?.copy(level = before)) }
                toast("Impossible d'enregistrer la découverte : ${NzErrors.text(e)}. Réessayer.")
            }
        }
    }

    /** « Réinitialiser »: no style, the default breadth — the picker's own rule. */
    fun resetFlow() {
        clearStyles()
        chooseDiscovery(DEFAULT_LEVEL)
    }

    /**
     * « Lancer le Flow » — the hero's button and the picker's.
     *
     * One request carrying the notch, the level and the styles; the queue then
     * holds the playing title and AT MOST the next (the player's own refill asks
     * for one more at the end of each row). [again]: relaunched from the player,
     * a session started from a playlist or the favourites keeps its list.
     */
    fun launchFlow(again: Boolean = false) {
        flowStart.begin("flow", player, { toast("Le Flow ne répond pas, réessaie : ${NzErrors.text(it)}") }) { player ->
            val start = withContext(io) { service.startFlow(again) }
            if (!player.stillChosen()) return@begin
            if (start.tracks.isEmpty()) {
                toast("Rien à proposer pour l'instant")
            } else {
                player.play(start.tracks, 0, CONTEXT_FLOW, start.sid)
                _state.update { it.copy(flowPanel = false) }
            }
            publishFlow()
        }
    }

    private val flowStart = LateStart<PlayerPort>(scope) { key ->
        _state.update { it.copy(starting = key != null && !it.flowPanel, launching = key != null && it.flowPanel) }
    }

    /** « Plus comme ça » / « Moins comme ça » (the Flow's controls). */
    fun pressFlow(press: FlowPress) {
        // « Moins » is a skip, a choice; the two others only follow what plays.
        val player = if (press == FlowPress.LESS) player.atTap() else player.following()
        scope.launch {
            try {
                val next = withContext(io) { service.flowFeedback(press) }
                when (press) {
                    FlowPress.MORE -> {
                        next?.let { player.replaceUpcoming(it) }
                        toast("Plus de titres comme celui-ci")
                    }
                    FlowPress.LESS -> {
                        next?.let { player.replaceUpcoming(it) }
                        player.skipToNext()
                        toast("Moins de titres comme celui-ci")
                    }
                    FlowPress.REAIM -> next?.let { player.replaceUpcoming(it) }
                }
                publishFlow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Le Flow ne répond pas, réessaie : ${NzErrors.text(e)}")
            }
        }
    }

    /** The notch or the breadth moved while a Flow plays: the next is chosen again. */
    private fun reaimIfLive() {
        if (_state.value.flow?.live == true) pressFlow(FlowPress.REAIM)
    }

    // -- what the person taps --------------------------------------------------

    /** A sleeve of « Nouveautés »: that release, from its first title. */
    fun playRelease(index: Int) {
        val tracks = _state.value.data?.releases?.tracks.orEmpty()
        if (tracks.isEmpty()) return
        val start = index.coerceIn(0, tracks.lastIndex)
        player.play(tracks, start, CONTEXT_RELEASES, "")
    }

    /** « Tout lire »: every new title, from the first. */
    fun playAllNew() {
        val tracks = _state.value.data?.releases?.tracks.orEmpty()
        if (tracks.isNotEmpty()) player.play(tracks, 0, CONTEXT_RELEASES, "")
    }

    /** A « Pour toi » row: the title alone, then its radio (`playThenRadio`). */
    fun playReco(row: TrackRow) {
        player.play(listOf(row), 0, CONTEXT_RADIO, row.id)
    }

    /** Swipe right on a row: « Lire ensuite » (the queue is the player's). */
    fun queueNext(row: TrackRow) = player.playNext(row)

    /** « Autres suggestions »: one request, the rows dim while it runs. */
    fun refreshReco() {
        if (_state.value.recoBusy) return
        _state.update { it.copy(recoBusy = true) }
        scope.launch {
            try {
                val rows = withContext(io) { service.moreSuggestions() }
                _state.update { state ->
                    val data = (state.screen as? ScreenState.Ready)?.data
                    if (data == null || rows.isEmpty()) state else state.copy(screen = ScreenState.Ready(data.copy(reco = rows), state.stale))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Pas d'autres suggestions : ${NzErrors.text(e)}. Réessayer.")
            } finally {
                _state.update { it.copy(recoBusy = false) }
            }
        }
    }

    /** The rows of « Pour toi » at [level] (no seed): replaced when they come, kept when not. */
    private fun refreshRecoAt(level: Double) {
        recoAt?.cancel()
        recoAt = scope.launch {
            val rows = try {
                withContext(io) { service.suggestionsAt(level) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@launch
            }
            _state.update { state ->
                val data = (state.screen as? ScreenState.Ready)?.data
                if (data == null || rows.isEmpty()) state else state.copy(screen = ScreenState.Ready(data.copy(reco = rows), state.stale))
            }
        }
    }

    /** The newest level's « Pour toi » read (a newer stop supersedes it). */
    private var recoAt: Job? = null

    /**
     * A « Mix d'ambiance »: ONE request for its titles, then a FINITE queue —
     * nothing is appended when the last title ends (`playMood`'s `autoplay:
     * false`, which the player already does for a context it does not top up).
     */
    fun playMood(id: String) {
        moodStart.begin(id, player, { toast("Impossible de lancer ce mix : ${NzErrors.text(it)}. Réessaie.") }) { player ->
            val tracks = withContext(io) { service.moodTracks(id) }
            if (tracks.isNotEmpty()) {
                player.play(tracks, 0, CONTEXT_MOOD, id)
            } else if (player.stillChosen()) {
                toast("Ce mix est vide pour l'instant.")
            }
        }
    }

    private val moodStart = LateStart<PlayerPort>(scope) { id -> _state.update { it.copy(moodBusy = id) } }

    // -- internals -------------------------------------------------------------

    /** Re-reads the Flow's steering (no request: the device and the saved queue). */
    private fun publishFlow(styles: List<String>? = null) {
        readFlow(styles)
        // The home card and the player's steering are two models of one Flow:
        // the other one re-reads (« le label d'énergie ne se met pas à jour »).
        flowChanges.value = FlowChange(flowChanges.value.version + 1, this)
    }

    /** Another model changed the Flow: re-read the device's state, without telling anyone. */
    fun syncFlow(change: FlowChange) {
        if (change.origin === this || change.version == 0L) return
        readFlow(null)
    }

    private val flowReads = java.util.concurrent.atomic.AtomicInteger()

    /**
     * Off the main thread: `flowState()` reads the kv store and DECODES the saved queue
     * (up to 4 000 entries), and every gesture asked for it two or three times. Only the
     * newest read is applied (a slower, older one must not put an old notch back).
     */
    private fun readFlow(styles: List<String>?) {
        val ticket = flowReads.incrementAndGet()
        scope.launch {
            val read = withContext(io) { runCatching { service.flowState() }.getOrNull() }
            if (ticket != flowReads.get()) return@launch
            val flow = read ?: _state.value.flow
            _state.update { state ->
                state.copy(
                    flow = flow?.let { if (styles == null) it else it.copy(styles = styles) },
                    chosen = styles ?: flow?.styles ?: state.chosen,
                )
            }
        }
    }

    /**
     * The genre chips: the device's copy paints, then the session's ONE request.
     *
     * Guarded on a job, not only on the list: [load] and the picker can both
     * ask, and two launches would each ask `/flow/styles` — the eighth request
     * of a cold home, for nothing. The core keeps the session's answer, so a
     * later model reads it for 0 requests.
     */
    private fun loadStyles() {
        if (_state.value.styles.isNotEmpty() || stylesJob?.isActive == true) return
        stylesJob = scope.launch {
            val kept = runCatching { withContext(io) { service.cachedFlowStyles() } }.getOrDefault(emptyList())
            if (kept.isNotEmpty()) _state.update { it.copy(styles = kept) }
            runCatching { withContext(io) { service.flowStyles() } }
                .onSuccess { rows -> if (rows.isNotEmpty()) _state.update { it.copy(styles = rows) } }
        }
    }

    /** The notch's French name, from the hero's own ladder (never a number). */
    private fun energyName(state: State, notch: Double?): String {
        val steps = state.data?.hero?.energySteps.orEmpty()
        // No ladder (the player's steering reads no home): keep the name drawn
        // until the device's state names the new notch, never a blank label.
        if (steps.isEmpty()) return if (notch == null) "Libre" else state.flow?.energyName.orEmpty()
        return steps.minByOrNull { step ->
            val value = step.value ?: return@minByOrNull if (notch == null) 0.0 else Double.MAX_VALUE
            if (notch == null) Double.MAX_VALUE else kotlin.math.abs(value - notch)
        }?.name ?: "Libre"
    }

    /** One change of the Flow's state, and the model that made it. */
    class FlowChange(val version: Long, val origin: HomeModel?)

    companion object {
        /**
         * The process's Flow changes: every screen holding a [HomeModel] (the
         * home card, the player's steering) re-reads on it ([syncFlow]).
         */
        val flowChanges = MutableStateFlow(FlowChange(0, null))

        /** `flow.js#STYLES_MAX`: six genres is what two short rows hold. */
        const val STYLES_MAX = 6

        /** `discovery.js#DEFAULT_LEVEL`. */
        const val DEFAULT_LEVEL = 0.35

        /**
         * The level a stop of the hero's discovery panel saves — the web's
         * `DiscoverySlider.svelte` button: `0` for the first, the MIDDLE of its
         * band (`from + 0.125`) for the others. The phone sent the band's
         * start (0.25 for « Voisin », web 0.375), so its « Pour toi » was asked
         * at another `d` (contract `search/discovery-level`: `d=0.63`).
         */
        fun tuneLevel(index: Int, from: Double): Double = if (index == 0) 0.0 else from + 0.125

        /** The preset nearest to where the slider was let go (a tie goes up). */
        fun nearestStep(steps: List<uniffi.nz_ffi.DiscoveryStepData>, at: Float): Int {
            var best = 0
            for (i in steps.indices) {
                val here = kotlin.math.abs(tuneLevel(i, steps[i].value) - at)
                if (here <= kotlin.math.abs(tuneLevel(best, steps[best].value) - at)) best = i
            }
            return best
        }

        const val CONTEXT_FLOW = "flow"
        const val CONTEXT_RELEASES = "releases"
        const val CONTEXT_RADIO = "radio"
        const val CONTEXT_MOOD = "mood"
    }
}

/** The suggestions without the artists disliked since they were read; a sleeve goes with its first title. */
private fun HomeData.without(muted: Set<String>): HomeData {
    if (muted.isEmpty()) return this
    val shelf = releases
    val kept = shelf?.tracks?.wanted(muted)
    if (shelf == null || kept == null || kept.size == shelf.tracks.size) return copy(reco = reco.wanted(muted))
    val at = kept.withIndex().associate { (index, row) -> row.key to index }
    val sleeves = shelf.releases.mapNotNull { card ->
        val first = shelf.tracks.getOrNull(card.trackIndex.toInt()) ?: return@mapNotNull null
        at[first.key]?.let { card.copy(trackIndex = it.toUInt()) }
    }
    return copy(
        reco = reco.wanted(muted),
        releases = shelf.copy(count = kept.size.toUInt(), tracks = kept, releases = sleeves),
    )
}
