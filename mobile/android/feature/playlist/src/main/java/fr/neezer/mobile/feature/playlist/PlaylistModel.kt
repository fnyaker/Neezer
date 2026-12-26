package fr.neezer.mobile.feature.playlist

import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzLibrary
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.bridge.heartWrite
import fr.neezer.mobile.bridge.said
import fr.neezer.mobile.bridge.screenFlow
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.designsystem.nzNumber
import fr.neezer.mobile.feature.trackactions.LastChoices
import fr.neezer.mobile.feature.trackactions.NoLastChoices
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.PlaylistConflict
import uniffi.nz_ffi.PlaylistLeft
import uniffi.nz_ffi.PlaylistMember
import uniffi.nz_ffi.PlaylistMembersWrite
import uniffi.nz_ffi.PlaylistRole
import uniffi.nz_ffi.TrackRow

/** Where the recommendations stand on screen. */
sealed interface RecsUi {
    data object Idle : RecsUi
    data object Loading : RecsUi
    data class Ready(val tracks: List<TrackRow>) : RecsUi
    data object Failed : RecsUi
}

/**
 * The playlist screen's state machine (lot MB9), `routes/Playlist.svelte` ported.
 *
 * Every rule the SPA taught is here, in the order the person meets it, and the
 * whole thing is plain Kotlin over [PlaylistService], [PlaylistPlayer] and
 * [PlaylistSharer] — `PlaylistModelTest` proves each one on the JVM with fakes, on
 * a VIRTUAL clock (no `sleep`, worker rule 6).
 *
 * - **The kept page paints first, the fresh one replaces it** (`screenFlow`): a
 *   4 000-row playlist opened before is on screen before a socket opens; a dead
 *   link keeps it and says « Hors ligne · version mémorisée »; with nothing kept,
 *   the cause and « Réessayer » (rule 3).
 * - **ONE request for the page**, then the recommendations as their own beat, so
 *   the list never waits for them.
 * - **Every write is optimistic and serialized**: a reorder moves in the frame
 *   (`move`, no request) and its `PUT` is coalesced into ONE after 400 ms; a
 *   removal and an append touch the list at once and send one request; a failure
 *   puts the list back (the core's own undo) and offers « Réessayer ».
 * - **A `409` is never replayed**: the answer carries the server's page and which
 *   half moved, the screen says so, and the person drags again from the truth.
 * - **The sort and the search project the list in Rust** (`appcore`'s fold), and
 *   the drag is only offered in the natural order — the SPA's rule.
 * - **A write outlives the page** ([writeScope], the process's): a removal, a
 *   drag still in its 400 ms, a heart or a rename tapped just before « retour »
 *   still reaches the server. They ran on the page's own scope, cancelled in
 *   the same disposal that flushed them (audit 2026-12-03, finding 3).
 * - **A change made elsewhere is read before the next edit**: the track menu's
 *   « Ajouter à une playlist » bumps [NzLibrary.playlistVersion]; the page
 *   re-reads its rows and version on resume, when the stamp moves, and before
 *   its next write — never a `409` and an undone edit for a stale version
 *   (finding 11).
 */
class PlaylistModel(
    private val service: PlaylistService,
    private val player: PlaylistPlayer,
    private val sharer: PlaylistSharer,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String, (() -> Unit)?) -> Unit = { text, retry ->
        NzToasts.show(text, if (retry != null) "Réessayer" else null, retry)
    },
    /** What was done, and « Annuler ». */
    private val undoable: (String, () -> Unit) -> Unit = { text, undo -> NzToasts.show(text, "Annuler", undo) },
    /** The probe's clock; a test hands in its virtual one. */
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Where the writes run: the process's scope, so leaving the page never
     * cancels one mid-flight. A test hands in its own (no `Dispatchers.Main`
     * on a plain JVM).
     */
    private val writeScope: CoroutineScope = NzWrites.scope,
    /** The order each playlist was last read in, on this device. */
    private val orders: PlaylistOrders = NoPlaylistOrders,
    private val choices: LastChoices = NoLastChoices,
    /** How many times another surface changed playlist `id` ([NzLibrary.playlistVersion]). */
    private val changedElsewhere: (String) -> Long = NzLibrary::playlistVersion,
) {
    data class State(
        val id: String = "",
        /** A heart tapped on a row, before the page is read again: key → liked. */
        val likedOverride: Map<String, Boolean> = emptyMap(),
        /** The page as the server (or the device's copy) last answered it. */
        val page: PlaylistPage? = null,
        /** The rows the list draws — replaced by every write, never mutated. */
        val rows: PlaylistRows? = null,
        /** Bumped whenever [rows] changed: the window re-reads its pages. */
        val wake: Long = 0,
        /** What is drawn is the copy this device kept (offline, or a refresh failed). */
        val stale: Boolean = false,
        val loading: Boolean = false,
        /** The cause of a read that failed with nothing to draw (« Réessayer »). */
        val failure: String? = null,
        /** [failure] is a `404`: nothing to try again. */
        val missing: Boolean = false,
        /** The access went away under the page: the screen leaves the playlist. */
        val gone: Boolean = false,
        /** An optimistic rename, shown before the request lands. */
        val title: String? = null,
        val description: String? = null,
        /** Edit mode: drag handles, up/down, remove (natural order only). */
        val editing: Boolean = false,
        val editingMeta: Boolean = false,
        val draftTitle: String = "",
        val draftDescription: String = "",
        val query: String = "",
        val sort: PlaylistSort = PlaylistSort.Position,
        val descending: Boolean = false,
        val recs: RecsUi = RecsUi.Idle,
        /** Recommendation keys whose own add is in flight. */
        val pendingRecs: Set<String> = emptySet(),
        val recsBusy: Boolean = false,
        val members: MembersUi? = null,
        val export: ExportUi? = null,
        /** « Ajouter des titres »: the search box and its hits (`AddTracksSheet`). */
        val add: AddState? = null,
        /** The ⋯ sheet: exporter, collaborateurs, renommer, supprimer, quitter. */
        val more: Boolean = false,
        /** The one destructive act waiting for its confirmation. */
        val confirm: Confirm? = null,
        /**
         * The live probe saw a change this page has not loaded, while it was
         * being edited (`Playlist.svelte`'s `stale`): « Modifiée par … —
         * actualiser ». `""` when the server named nobody.
         */
        val changedBy: String? = null,
        /** « Télécharger la liste » is sending its lots (`TrackBrowser`'s `dlBusy`). */
        val archiving: Boolean = false,
        /** Where the person left the list: what « Reprendre » goes on with. */
        val left: PlaylistLeft? = null,
        /** The player's queue is this playlist: its own button pauses and resumes. */
        val here: Boolean = false,
        /**
         * « Reprendre » was offered on this visit: its line stays, so « Depuis le
         * début » is one tap away after a resume too and the list never jumps.
         */
        val offered: Boolean = false,
        /** The server is drawing a new order. */
        val shuffling: Boolean = false,
    ) {
        val editable: Boolean get() = page?.editable == true
        /** « Reprendre » is what the play button does here. */
        val resuming: Boolean get() = if (here) offered else left != null
        val canManage: Boolean get() = page?.canManage == true
        val role: PlaylistRole get() = page?.role ?: PlaylistRole.VIEWER
        val collaborative: Boolean get() = page?.collaborative == true
        /** The sort/search that coexist with the drag-reorder edit mode. */
        val manualView: Boolean get() = sort == PlaylistSort.Position && !descending && query.isBlank()
        /** The number of rows the list draws NOW (after a filter). */
        val trackCount: Int get() = rows?.len() ?: 0
        /** The list's own titles and seconds, whatever the search shows. */
        val totalCount: Int get() = rows?.total() ?: 0
        val totalSeconds: Int get() = rows?.seconds() ?: 0
        val displayTitle: String get() = title ?: page?.meta?.title.orEmpty()
        val displayDescription: String get() = description ?: page?.meta?.description.orEmpty()
        val ownerName: String get() = page?.meta?.owner.orEmpty()
        /** « Modifié par … · aujourd'hui à 14:02 » — the screen formats the moment. */
        val lastEditedBy: String? get() = page?.meta?.lastEditedBy
        val lastEditedAt: String? get() = page?.meta?.lastEditedAt
        /** The public page's own fact: a viewer can read and play, nothing else. */
        val readOnlyNote: Boolean get() = page?.readOnly == true
    }

    /** One destructive act the screen confirms first. */
    enum class Confirm { Delete, Leave, RevokeLink }

    /** What the collaborators sheet holds (`PlaylistMembersSheet.svelte`). */
    data class MembersUi(
        val members: List<PlaylistMember>,
        val membersVersion: Int,
        val role: PlaylistRole,
        val canManage: Boolean,
        val admin: Boolean,
        val username: String = "",
        val newRole: PlaylistRole = PlaylistRole.EDITOR,
        /** `""`, `"invite"`, `"leave"`, or `"member:<id>"`. */
        val busy: String = "",
        val error: String? = null,
        /** The caller's right went away: the sheet says so and closes. */
        val denied: Boolean = false,
    )

    /**
     * « Ajouter des titres » (`AddTracksSheet.svelte`): the library searched through
     * MB6's own `search`, and the rows the person picked. A playlist's page does
     * not carry the library, so the sheet asks for it — once per settled term.
     */
    data class AddState(
        val term: String = "",
        val rows: List<TrackRow> = emptyList(),
        val loading: Boolean = false,
        val failure: String? = null,
        /** The keys already in the playlist: a yellow box, still tickable. */
        val existing: Set<String> = emptySet(),
        /** The keys this opening added (ticked at the tap, `AddTracksSheet`'s `added`). */
        val added: Set<String> = emptySet(),
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /**
     * One writer, in the person's own order: two index-based writes never race.
     * A fair lock taken on [writeScope] — not a consumer loop on the page's
     * scope, which died with the page and took the queued writes with it, and
     * not a loop on the process's scope, which would outlive every page.
     */
    private val lane = Mutex()

    private var loadJob: Job? = null
    private var orderJob: Job? = null
    private var recsJob: Job? = null
    private var addJob: Job? = null

    /**
     * A drag moved the rows and its `PUT` is not sent yet. Leaving the page or
     * « Terminé » sends the order only then: without it every exit sent the
     * whole order (4 000 ids, a `403` toast on a read-only list) — which only
     * went unnoticed because the page's dying scope cancelled it.
     */
    private var orderPending = false

    /** [changedElsewhere] when the rows on screen were last read from the server. */
    private var seenElsewhere = 0L

    /** The screen opened on [id]. */
    fun start(id: String) {
        if (id.isEmpty()) return
        if (id == _state.value.id && _state.value.page != null) return
        val (sort, descending) = orders.read(id)
        beforeEdit = null
        _state.value = State(id = id, sort = sort, descending = descending, here = _state.value.here && _state.value.id == id)
        seenElsewhere = changedElsewhere(id)
        load()
    }

    /** « Réessayer » on a read that failed with nothing to draw. */
    fun retry() = load()

    /** A refresh (the stale pill, a pull): the kept copy stays until the answer. */
    fun refresh() = load()

    private fun load() {
        val id = _state.value.id
        if (id.isEmpty()) return
        loadJob?.cancel()
        // Taken BEFORE the read: a change made while it flies is seen next time.
        val stamp = changedElsewhere(id)
        val drawn = _state.value.page != null
        loadJob = scope.launch {
            screenFlow(
                // A page already on screen is refreshed, not re-opened: its memory copy
                // would flash « Hors ligne · version mémorisée » for the whole request.
                cached = { if (drawn) null else withContext(io) { service.cachedPlaylist(id) } },
                fresh = { withContext(io) { service.playlist(id) } },
            ).collect { answer ->
                when (answer) {
                    is ScreenState.Loading -> _state.update {
                        it.copy(loading = it.page == null, failure = null)
                    }

                    is ScreenState.Ready -> {
                        paint(answer.data, stale = answer.stale)
                        if (!answer.stale) {
                            seenElsewhere = stamp
                            loadRecommendations()
                        }
                    }

                    is ScreenState.Failed -> _state.update {
                        // The page kept on screen is the memorised one; none: the cause.
                        if (it.page != null) it.copy(loading = false, stale = true)
                        else it.copy(loading = false, failure = answer.cause, missing = answer.missing, stale = false)
                    }
                }
            }
        }
    }

    /** One page on screen; the rows the list draws come with it. */
    private fun paint(page: PlaylistPage, stale: Boolean) {
        _state.update {
            it.copy(
                page = page,
                rows = page.rows,
                wake = it.wake + 1,
                stale = stale,
                loading = false,
                failure = null,
                title = null,
                description = null,
                editing = it.editing && page.editable,
                changedBy = null,
            )
        }
        applyProjection()
        readLeft()
    }

    // -- where it was left ----------------------------------------------------------

    private var leftJob: Job? = null

    /** The bookmark against the rows as they are now: 0 requests. */
    private fun readLeft(after: Long = 0) {
        val id = _state.value.id
        leftJob?.cancel()
        leftJob = scope.launch {
            delay(after)
            val left = withContext(io) { service.left(id) }
            _state.update {
                if (it.id != id) it else it.copy(left = left, offered = it.offered || (left != null && !it.here))
            }
        }
    }

    /** What the player holds now: this playlist ([here]), or something else. */
    fun playerHolds(here: Boolean) {
        val was = _state.value.here
        if (here == was) return
        _state.update { it.copy(here = here) }
        // The core writes the place down as another queue takes the player: once
        // for the button, once for the second it stopped at.
        if (!here) readLeft(LEFT_SETTLES_MS)
    }

    // -- the live probe (`Playlist.svelte#probe`) ---------------------------------

    private var probeJob: Job? = null
    private var probing = false
    private var lastProbeAt = 0L
    private var inflight = 0

    /**
     * The page is on screen: a list somebody else is on too is probed every
     * [PROBE_EVERY_MS] (one `GET …/version` on the background lane), and at
     * once on coming back if the last probe is [PROBE_FOCUS_AGE_MS] old. A solo
     * list cannot move under the person: nothing is sent for it.
     */
    fun startProbing() {
        if (probeJob?.isActive == true) return
        probeJob = scope.launch {
            if (lastProbeAt != 0L && now() - lastProbeAt >= PROBE_FOCUS_AGE_MS) probe()
            if (lastProbeAt == 0L) lastProbeAt = now()
            while (true) {
                delay(PROBE_EVERY_MS)
                probe()
            }
        }
    }

    /** The page left the screen (the app went to the background): no probe. */
    fun stopProbing() {
        probeJob?.cancel()
        probeJob = null
    }

    private fun now(): Long = clock()

    private suspend fun probe() {
        val state = _state.value
        val page = state.page ?: return
        if (!state.collaborative || state.gone || probing || state.id.isEmpty()) return
        // Never under a save in flight or a drag about to be sent.
        if (inflight > 0 || orderJob?.isActive == true) return
        probing = true
        try {
            val answer = withContext(io) { service.version(state.id) } ?: return
            lastProbeAt = now()
            val membersMoved = answer.membersVersion != page.meta.membersVersion
            val contentMoved = answer.version != page.meta.version
            val busy = inflight > 0 || orderJob?.isActive == true
            if (membersMoved && !busy) enqueue { members { service.members(state.id) } }
            if (contentMoved) {
                if (_state.value.editing || busy) {
                    _state.update { it.copy(changedBy = answer.lastEditedBy.orEmpty()) }
                } else {
                    load()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastProbeAt = now()
            if (e is NzException.Server && e.status.toInt() == 404) lost(state.id)
        } finally {
            probing = false
        }
    }

    /** « … — actualiser »: the truth now, unless a write is still on its way. */
    fun refreshChanged() {
        if (_state.value.changedBy == null || inflight > 0) return
        load()
    }

    // -- a change made elsewhere (NzLibrary.playlistVersion) ---------------------

    /**
     * The page is visible again (resume), or the library moved while it was
     * (the track menu's « Ajouter à une playlist » under a sheet): when another
     * surface changed THIS playlist, its rows and version are read again (one
     * request) — never under a drag about to be sent or a save in flight, whose
     * answers own the rows; the next edit catches up first then ([freshen]).
     */
    fun checkElsewhere() {
        val state = _state.value
        if (state.id.isEmpty() || state.page == null || state.gone) return
        if (changedElsewhere(state.id) == seenElsewhere) return
        if (loadJob?.isActive == true || busy()) return
        load()
    }

    private fun busy(): Boolean = inflight > 0 || orderPending || orderJob?.isActive == true

    /**
     * Before an edit: if another surface changed this playlist since its rows
     * were read, read them again first, so the write carries the server's
     * version instead of earning a `409` that undoes it. `true` when the rows
     * on screen were replaced (an index the person tapped must be found again).
     * A failed read changes nothing: the write goes as before, and the core's
     * own `409` path still answers the truth.
     */
    private suspend fun freshen(id: String): Boolean {
        // Two taps in a row share ONE read, and both find their rows after it.
        freshening?.takeIf { it.isActive }?.let { return it.await() }
        val stamp = changedElsewhere(id)
        if (stamp == seenElsewhere || busy()) return false
        loadJob?.cancel()
        val read = writeScope.async {
            val page = try {
                withContext(io) { service.playlist(id) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@async false
            }
            seenElsewhere = stamp
            paint(page, stale = false)
            true
        }
        freshening = read
        return read.await()
    }

    private var freshening: Deferred<Boolean>? = null

    /** The key of the row the person sees at [index], to find it again after [freshen]. */
    private fun keyAt(index: Int): String? =
        _state.value.rows?.source?.window(index, 1)?.firstOrNull()?.key

    /** Where the row [key] is now, or -1. */
    private fun indexOf(key: String?): Int =
        if (key == null) -1 else _state.value.rows?.indexOfKey(key) ?: -1

    // -- the band ---------------------------------------------------------------

    fun openMeta() {
        val state = _state.value
        if (!state.canManage) return
        _state.update {
            it.copy(
                editingMeta = true,
                draftTitle = it.displayTitle,
                draftDescription = it.displayDescription,
            )
        }
    }

    fun cancelMeta() = _state.update { it.copy(editingMeta = false) }

    fun onTitle(text: String) = _state.update { it.copy(draftTitle = text.take(META_MAX)) }

    fun onDescription(text: String) = _state.update { it.copy(draftDescription = text.take(META_MAX)) }

    /** « Enregistrer »: the band changes at once, one `PATCH` follows. */
    fun saveMeta() {
        val state = _state.value
        if (!state.canManage) return
        val title = state.draftTitle.trim()
        if (title.isEmpty()) return
        val description = state.draftDescription.trim()
        val previousTitle = state.displayTitle
        val previousDescription = state.displayDescription
        _state.update {
            it.copy(editingMeta = false, title = title, description = description)
        }
        writeMeta(state.id, title, description, previousTitle, previousDescription)
    }

    private fun writeMeta(
        id: String,
        title: String,
        description: String,
        previousTitle: String,
        previousDescription: String,
    ) {
        writeScope.launch {
            // The PATCH carries the version too: read a change made elsewhere
            // first, then show the new name again (the read repainted the band).
            if (freshen(id)) _state.update { it.copy(title = title, description = description) }
            enqueueMeta(id, title, description, previousTitle, previousDescription)
        }
    }

    private fun enqueueMeta(
        id: String,
        title: String,
        description: String,
        previousTitle: String,
        previousDescription: String,
    ) {
        enqueue {
            try {
                val write = withContext(io) { service.edit(id, title, description) }
                adopt(write.page)
                if (write.conflict != null) conflicted(id, write.conflict)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update {
                    it.copy(title = previousTitle, description = previousDescription)
                }
                if (e is NzException.Server && e.status.toInt() == 400) {
                    toast("Nom ou description invalide ($META_MAX caractères au plus).", null)
                } else {
                    failed(e, id, "Le nom n'a pas été enregistré") {
                        if (_state.value.id == id) _state.update { it.copy(title = title, description = description) }
                        writeMeta(id, title, description, previousTitle, previousDescription)
                    }
                }
            }
        }
    }

    // -- the list ---------------------------------------------------------------

    fun onQuery(text: String) {
        _state.update {
            // A search leaves the drag mode: its rows are a projection, and an
            // index in a projection is not an index the server knows.
            it.copy(query = text, editing = it.editing && text.isBlank() && it.sort == PlaylistSort.Position)
        }
        applyProjection()
    }

    fun chooseSort(sort: PlaylistSort) {
        _state.update {
            it.copy(
                sort = sort,
                editing = it.editing && sort == PlaylistSort.Position && it.query.isBlank(),
            )
        }
        orderChosen()
        applyProjection()
    }

    /** The person's own choice: kept, and « Terminé » has no older one to go back to. */
    private fun orderChosen() {
        beforeEdit = null
        val state = _state.value
        orders.save(state.id, state.sort, state.descending)
    }

    fun toggleDirection() {
        val wasEditing = _state.value.editing
        // The drag mode works on the natural order (indexes go to the core as they are):
        // reversing the view leaves it, and the pending order is sent first.
        _state.update { it.copy(descending = !it.descending, editing = false) }
        if (wasEditing) flushOrder()
        orderChosen()
        applyProjection()
    }

    /**
     * « Télécharger la liste » on a list the person reads (`TrackBrowser.svelte
     * #downloadAll`): the server archives every Deezer title of the WHOLE list,
     * whatever the search shows, in lots of [ARCHIVE_LOT] — the web's requests,
     * the web's toasts. A second press while it runs does nothing (the button
     * is disabled too). On the process's write scope: leaving the page does not
     * cut the lots in half. The archive itself is the server's background work
     * (`why: "bulk"`, rule 1), never this device's.
     */
    fun archiveAll() {
        val state = _state.value
        if (state.archiving || state.page == null) return
        val id = state.id
        _state.update { it.copy(archiving = true) }
        writeScope.launch {
            try {
                val ids = withContext(io) { service.archiveRefs(id) }
                val outcome = archiveInLots(
                    ids = ids,
                    send = { lot -> withContext(io) { service.archiveTracks(lot) } },
                    cause = { NzErrors.text(it) },
                )
                toast(outcome.text, if (outcome.failed && ids.isNotEmpty()) ({ archiveAll() }) else null)
            } finally {
                _state.update { if (it.id == id) it.copy(archiving = false) else it }
            }
        }
    }

    /** The view « Modifier » was pressed on, given back by « Terminé ». */
    private var beforeEdit: Pair<PlaylistSort, Boolean>? = null

    /**
     * « Modifier » / « Terminé » — the drag mode, only in the natural order: from
     * a sorted or a searched view it goes back to that order by itself, and the
     * handles come once the rows ARE in it (a drag's index names the row the
     * server has there). « Terminé » gives the sorted view back.
     */
    fun toggleEdit() {
        val state = _state.value
        if (!state.editable) return
        if (state.editing) {
            val back = beforeEdit
            beforeEdit = null
            _state.update {
                it.copy(
                    editing = false,
                    sort = back?.first ?: it.sort,
                    descending = back?.second ?: it.descending,
                )
            }
            flushOrder()
            if (back != null) applyProjection()
            return
        }
        if (state.manualView) {
            beforeEdit = null
            _state.update { it.copy(editing = true) }
            return
        }
        beforeEdit = state.sort to state.descending
        _state.update { it.copy(sort = PlaylistSort.Position, descending = false, query = "") }
        applyProjection {
            // Another choice made meanwhile (a sort, a search, another page) wins.
            _state.update { it.copy(editing = it.id == state.id && it.manualView && it.editable) }
        }
    }

    /** A drag (or an up/down tap): the rows move NOW, the `PUT` waits 400 ms. */
    fun move(from: Int, to: Int) {
        val state = _state.value
        if (!state.manualView || !state.editable || from == to) return
        val fromKey = keyAt(from)
        val toKey = keyAt(to)
        writeScope.launch {
            var source = from
            var target = to
            if (freshen(state.id)) {
                // The rows were read again: the same two rows, where they are now.
                source = indexOf(fromKey)
                target = indexOf(toKey)
                if (source < 0 || target < 0 || source == target) return@launch
            }
            val order = runCatching { withContext(io) { service.move(state.id, source, target) } }
                .getOrNull() ?: return@launch
            _state.update { it.copy(rows = order.rows, wake = it.wake + 1) }
            orderPending = true
            armOrderSave()
        }
    }

    /** Sends the pending order now (leaving edit mode, closing the screen) — if a drag left one. */
    fun flushOrder() {
        orderJob?.cancel()
        orderJob = null
        if (orderPending) enqueue { saveOrder() }
    }

    private fun armOrderSave() {
        orderJob?.cancel()
        // The process's scope: a drag let go 100 ms before « retour » is still sent.
        orderJob = writeScope.launch {
            delay(ORDER_DEBOUNCE_MS)
            enqueue { saveOrder() }
        }
    }

    private suspend fun saveOrder() {
        val state = _state.value
        if (!orderPending || state.id.isEmpty() || state.rows == null) return
        orderPending = false
        try {
            val answer = withContext(io) { service.saveOrder(state.id) }
            _state.update {
                it.copy(
                    rows = answer.rows,
                    wake = it.wake + 1,
                    page = it.page?.let { page ->
                        page.copy(meta = page.meta.copy(version = answer.version.toUInt()))
                    },
                )
            }
            // « Terminé » may have given a sorted view back before the answer.
            if (!_state.value.manualView) applyProjection()
            if (answer.conflict != null) conflicted(state.id, answer.conflict)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The core never replays a reorder: it answers the order it holds, and
            // the person drags again from the truth.
            refreshRows()
            failed(e, state.id, "L'ordre n'a pas été enregistré") {
                orderPending = true
                flushOrder()
            }
        }
    }

    /**
     * One row, by what it is and never by its index: the [nth] row of [key] when
     * the list held [count] of them (a playlist may hold a title twice).
     */
    private data class RowName(val key: String, val nth: Int, val count: Int)

    /** Two « Retirer » in a row: the second finds its row in the list the first left. */
    private val cutting = Mutex()

    /** The rows' keys in the list's own order, as the core holds them now (0 requests). */
    private suspend fun naturalKeys(id: String): List<String> = withContext(io) {
        val rows = service.rows(id) ?: return@withContext emptyList()
        rows.handle?.keys() ?: buildList {
            while (size < rows.len()) {
                val page = rows.source.window(size, LIST_PAGE)
                if (page.isEmpty()) break
                page.forEach { add(it.key) }
            }
        }
    }

    /** « Retirer »: the row leaves at once, one `DELETE` follows. */
    fun removeAt(index: Int) {
        val state = _state.value
        if (!state.editable || index < 0) return
        val key = keyAt(index) ?: return
        writeScope.launch {
            freshen(state.id)
            cutting.withLock {
                // The row the person tapped, where it is now (the rows may have
                // been read again, or an earlier « Retirer » moved them up).
                val places = naturalKeys(state.id).places(key)
                val at = places.minByOrNull { abs(it - index) } ?: return@launch
                cut(state.id, at, RowName(key, places.indexOf(at), places.size))
            }
        }
    }

    /**
     * « Retirer de la playlist », from a title's own menu: [row] as the list on
     * screen shows it, sorted or searched, and « Annuler » to put it back.
     */
    fun removeRow(row: TrackRow) {
        val state = _state.value
        if (!state.editable) return
        writeScope.launch {
            freshen(state.id)
            cutting.withLock {
                val keys = naturalKeys(state.id)
                val places = keys.places(row.key)
                val at = places.minByOrNull { abs(it - row.position.toInt()) } ?: return@launch
                val gone = Gone(state.id, row, at, places.size, keys.getOrNull(at + 1))
                cut(state.id, at, RowName(row.key, places.indexOf(at), places.size))
                undoable("« ${row.title} » retiré de la playlist") { putBack(gone) }
            }
        }
    }

    /** A title taken out: where it was, among [count] copies, and what stood after it. */
    private data class Gone(val id: String, val row: TrackRow, val at: Int, val count: Int, val next: String?)

    /** « Annuler »: back before the title it stood before, wherever that one is now. */
    private fun putBack(gone: Gone) {
        val id = gone.id
        writeScope.launch {
            if (_state.value.id == id) {
                freshen(id)
                flushOrder()
            }
            val put = cutting.withLock {
                val keys = naturalKeys(id)
                // The removal had been refused: it never left.
                if (keys.count { it == gone.row.key } >= gone.count) return@launch
                val before = gone.next?.let { next -> keys.places(next).minByOrNull { abs(it - gone.at) } }
                val at = before ?: if (gone.next == null) keys.size else gone.at.coerceAtMost(keys.size)
                runCatching { withContext(io) { service.putBack(id, gone.row, at) } }
            }
            val failed = "Impossible de remettre « ${gone.row.title} »"
            val order = put.getOrElse { cause ->
                toast("$failed : ${NzErrors.text(cause)}") { putBack(gone) }
                return@launch
            }
            if (_state.value.id == id) showRows(order.rows)
            enqueue {
                try {
                    val write = withContext(io) { service.saveAppend(id) }
                    adopt(id, write.page)
                    if (write.conflict != null) conflicted(id, write.conflict)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    refreshRows(id)
                    failed(e, id, failed) { putBack(gone) }
                }
            }
        }
    }

    /**
     * « Mélanger l'ordre des titres »: the stored order, for good and for
     * everybody on the playlist, drawn by the server in one request. What plays
     * keeps its own queue. The list is shown in that order: a sorted one would
     * hide what was just done.
     */
    fun shuffleOrder() {
        val state = _state.value
        if (!state.editable || state.shuffling) return
        shuffleOrder(state.id, undo = null)
    }

    private fun shuffleOrder(id: String, undo: ULong?) {
        if (_state.value.id == id) {
            if (!_state.value.manualView) {
                _state.update { it.copy(sort = PlaylistSort.Position, descending = false, query = "") }
                orderChosen()
                applyProjection()
            }
            _state.update { it.copy(shuffling = true) }
        }
        writeScope.launch {
            if (_state.value.id == id) {
                freshen(id)
                flushOrder()
            }
            enqueue {
                try {
                    val answer = withContext(io) { service.shuffleOrder(id, undo) }
                    if (_state.value.id == id) {
                        showRows(answer.order.rows)
                        readLeft()
                    }
                    val back = answer.undo
                    if (answer.order.conflict != null) {
                        conflicted(id, answer.order.conflict)
                    } else if (undo == null && back != null) {
                        undoable("Ordre des titres mélangé") { shuffleOrder(id, back) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    refreshRows(id)
                    failed(e, id, "Échec du mélange") { shuffleOrder(id, undo) }
                } finally {
                    if (_state.value.id == id) _state.update { it.copy(shuffling = false) }
                }
            }
        }
    }

    /**
     * « Réessayer » a removal. The list was read again since, so an index would
     * name another title; and a request that timed out may have landed: with one
     * row of it less than before, the title is already gone.
     */
    private fun removeAgain(id: String, row: RowName) {
        writeScope.launch {
            if (_state.value.id == id) freshen(id)
            cutting.withLock {
                val places = naturalKeys(id).places(row.key)
                if (places.size < row.count) return@launch
                cut(id, places.getOrNull(row.nth) ?: return@launch, row.copy(count = places.size))
            }
        }
    }

    private suspend fun cut(id: String, at: Int, row: RowName) {
        val order = runCatching { withContext(io) { service.cut(id, listOf(at)) } }
            .getOrNull() ?: return
        if (_state.value.id == id) {
            _state.update { it.copy(rows = order.rows, wake = it.wake + 1) }
            // `Playlist.svelte#removeAt` → `queueOrder()`: the core's cut took the
            // order a drag left unsent, and `saveCut` sends it BEFORE the `DELETE`
            // (the server reads the index on its own order). The armed save has
            // nothing left to send.
            orderJob?.cancel()
            orderJob = null
            orderPending = false
        }
        enqueue { saveCut(id, at, row) }
    }

    private suspend fun saveCut(id: String, index: Int, row: RowName) {
        try {
            val write = withContext(io) { service.saveCut(id, listOf(index)) }
            adopt(id, write.page)
            if (write.conflict != null) conflicted(id, write.conflict)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            refreshRows(id)
            failed(e, id, "Le titre n'a pas pu être retiré") { removeAgain(id, row) }
        }
    }

    /**
     * Rows on their way into playlist [id]. [held] is set on a « Réessayer »:
     * how many rows of each title the list held before the attempt that failed.
     */
    private data class Adding(
        val id: String,
        val tracks: List<TrackRow>,
        val added: String,
        val failed: String,
        val held: Map<String, Int>? = null,
        /** From the suggestions' section: these rows leave it, and a refusal reads it again. */
        val suggested: Boolean = false,
        val done: (Boolean) -> Unit = {},
    )

    /**
     * The one way rows are added: in the list at once, one request behind it. A
     * failed request may have landed (the answer was lost), so « Réessayer » only
     * sends the titles the list does not hold already.
     */
    private fun append(adding: Adding, taken: (Boolean) -> Unit = {}) {
        writeScope.launch {
            val id = adding.id
            if (_state.value.id == id) freshen(id)
            val now = naturalKeys(id).groupingBy { it }.eachCount()
            val tracks = adding.missing(now)
            if (tracks.isEmpty()) {
                taken(true)
                adding.done(true)
                toast(adding.added, null)
                return@launch
            }
            val again = adding.copy(tracks = tracks, held = now)
            val order = runCatching { withContext(io) { service.append(id, tracks) } }.getOrNull()
            taken(order != null)
            if (order == null) {
                adding.done(false)
                toast("${adding.failed}.") { append(again) }
                return@launch
            }
            if (_state.value.id == id) {
                if (adding.suggested) leaveSection(adding.tracks) else dropRecommendations()
                showRows(order.rows)
            }
            enqueue {
                try {
                    val write = withContext(io) { service.saveAppend(id) }
                    adopt(id, write.page)
                    adding.done(write.conflict == null)
                    if (write.conflict != null) {
                        // A `409`: nothing was applied, the page was read again.
                        conflicted(id, write.conflict)
                        if (adding.suggested && _state.value.id == id) retryRecommendations()
                    } else {
                        toast(adding.added, null)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    adding.done(false)
                    refreshRows(id)
                    if (adding.suggested && _state.value.id == id) retryRecommendations()
                    failed(e, id, adding.failed) { append(again) }
                }
            }
        }
    }

    private fun Adding.missing(now: Map<String, Int>): List<TrackRow> {
        if (held == null) return tracks
        val landed = now.mapValuesTo(HashMap()) { (key, count) -> count - (held[key] ?: 0) }
        return tracks.filter { track ->
            val there = landed[track.key] ?: 0
            if (there > 0) landed[track.key] = there - 1
            there <= 0
        }
    }

    /**
     * Appends the rows a suggestion (or a tap in « Ajouter des titres ») handed
     * over; one request. [done] hears whether the server took them (a refusal or
     * a conflict: `false`).
     */
    fun addTracks(tracks: List<TrackRow>, done: (Boolean) -> Unit = {}) {
        val state = _state.value
        if (!state.editable || tracks.isEmpty()) {
            done(false)
            return
        }
        val said = if (tracks.size > 1) addedText(tracks.size) else "Ajouté à la playlist"
        append(Adding(state.id, tracks, said, "L'ajout a échoué", done = done))
    }

    /** `AddTracksSheet.svelte#add` says « Ajouté à la playlist » for its one title. */
    private fun addedText(count: Int): String =
        if (count > 1) "${nzNumber(count)} titres ajoutés à la playlist" else "Titre ajouté à la playlist"

    // -- the recommendations ----------------------------------------------------

    private fun loadRecommendations() {
        val state = _state.value
        if (!state.editable) return
        if (state.recs is RecsUi.Ready || state.recs is RecsUi.Loading) return
        recsJob?.cancel()
        _state.update { it.copy(recs = RecsUi.Loading) }
        recsJob = scope.launch {
            try {
                val answer = withContext(io) { service.recommendations(state.id, RECOMMENDATIONS) }
                // The suggestions must never repeat a row the playlist holds
                // (`Playlist.svelte` filters on `existingIds`).
                val rows = _state.value.rows
                val fresh = if (rows == null) {
                    answer.tracks
                } else {
                    withContext(io) { answer.tracks.filter { rows.indexOfKey(it.key) < 0 } }
                }
                _state.update { it.copy(recs = RecsUi.Ready(fresh)) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Its own line with « Réessayer »: the list above stays (rule 3).
                _state.update { it.copy(recs = RecsUi.Failed) }
            }
        }
    }

    fun retryRecommendations() {
        _state.update { it.copy(recs = RecsUi.Idle) }
        loadRecommendations()
    }

    /** A suggestion's own `+`: the row leaves the section at once. */
    fun addRecommendation(track: TrackRow) {
        val state = _state.value
        if (state.recsBusy || track.key in state.pendingRecs) return
        val recs = state.recs
        _state.update { it.copy(pendingRecs = it.pendingRecs + track.key) }
        leaveSection(listOf(track))
        val adding = Adding(
            id = state.id,
            tracks = listOf(track),
            added = "« ${track.title} » ajouté à la playlist",
            failed = "L'ajout a échoué",
            suggested = true,
        )
        append(adding) { taken ->
            _state.update {
                // Refused at once: the row comes back where it was, and a toast says why.
                it.copy(pendingRecs = it.pendingRecs - track.key, recs = if (taken) it.recs else recs)
            }
        }
    }

    /** « Tout ajouter »: the visible suggestions, in their order, ONE request. */
    fun addAllRecommendations() {
        val state = _state.value
        val recs = state.recs
        if (state.recsBusy || recs !is RecsUi.Ready || recs.tracks.isEmpty()) return
        val batch = recs.tracks
        _state.update { it.copy(recsBusy = true) }
        val adding = Adding(
            id = state.id,
            tracks = batch,
            added = addedText(batch.size),
            failed = "L'ajout des suggestions a échoué",
            suggested = true,
        )
        append(adding) { _state.update { it.copy(recsBusy = false) } }
    }

    /** These rows leave the suggestions' section (it holds what is not in the list). */
    private fun leaveSection(tracks: List<TrackRow>) {
        val gone = tracks.mapTo(HashSet()) { it.key }
        _state.update {
            when (val recs = it.recs) {
                is RecsUi.Ready -> it.copy(recs = RecsUi.Ready(recs.tracks.filterNot { row -> row.key in gone }))
                else -> it
            }
        }
    }

    private fun dropRecommendations() = _state.update { it.copy(recs = RecsUi.Idle) }

    // -- the collaborators ------------------------------------------------------

    fun openMore() = _state.update { it.copy(more = true) }

    /** Whichever of the page's own sheets is open leaves: « … », the people, the export. */
    fun closeSheet() {
        val state = _state.value
        when {
            state.more -> _state.update { it.copy(more = false) }
            state.members != null -> closeMembers()
            state.export != null -> closeExport()
        }
    }

    fun openMembers() {
        val state = _state.value
        val page = state.page ?: return
        _state.update {
            it.copy(
                members = MembersUi(
                    members = page.members,
                    membersVersion = page.meta.membersVersion.toInt(),
                    role = page.role,
                    canManage = page.canManage,
                    admin = page.admin,
                ),
            )
        }
    }

    fun closeMembers() = _state.update { it.copy(members = null) }

    fun onInviteName(text: String) = _state.update {
        it.copy(members = it.members?.copy(username = text.take(NAME_MAX), error = null))
    }

    fun onInviteRole(role: PlaylistRole) = _state.update {
        it.copy(members = it.members?.copy(newRole = role))
    }

    fun invite() {
        val state = _state.value
        val sheet = state.members ?: return
        val name = sheet.username.trim()
        if (name.isEmpty()) {
            _state.update { it.copy(members = sheet.copy(error = "Indique un nom d'utilisateur.")) }
            return
        }
        if (sheet.busy.isNotEmpty() || !sheet.canManage) return
        _state.update { it.copy(members = sheet.copy(busy = "invite", error = null)) }
        writeScope.launch {
            val answer = members(name) { service.invite(state.id, name, sheet.newRole) }
            if (answer != null && !answer.denied && answer.conflict == null) {
                _state.update {
                    it.copy(
                        members = it.members?.copy(
                            username = "",
                            newRole = PlaylistRole.EDITOR,
                        ),
                    )
                }
            }
        }
    }

    fun setMemberRole(member: PlaylistMember, role: PlaylistRole) {
        val state = _state.value
        val sheet = state.members ?: return
        if (sheet.busy.isNotEmpty() || !sheet.canManage) return
        _state.update { it.copy(members = sheet.copy(busy = "member:${member.id}", error = null)) }
        writeScope.launch { members { service.setRole(state.id, member.id, role) } }
    }

    fun removeMember(member: PlaylistMember) {
        val state = _state.value
        val sheet = state.members ?: return
        if (sheet.busy.isNotEmpty() || !sheet.canManage) return
        _state.update { it.copy(members = sheet.copy(busy = "member:${member.id}", error = null)) }
        writeScope.launch { members { service.removeMember(state.id, member.id) } }
    }

    /** « Quitter la playlist » — the owner cannot (the server answers `409`). */
    fun leave(confirmed: Boolean = false) {
        if (!confirmed) {
            _state.update { it.copy(confirm = Confirm.Leave) }
            return
        }
        val state = _state.value
        _state.update { it.copy(confirm = null, members = it.members?.copy(busy = "leave", error = null)) }
        writeScope.launch {
            try {
                withContext(io) { service.leave(state.id) }
                toast("Tu as quitté la playlist", null)
                leaveScreenOf(state.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(members = it.members?.copy(busy = "")) }
                if (e is NzException.Server && e.status.toInt() == 404) {
                    leaveScreenOf(state.id)
                } else if (e is NzException.Conflict) {
                    toast("Le propriétaire ne peut pas quitter sa playlist.", null)
                } else {
                    failed(e, state.id, "Impossible de quitter la playlist") { leave(true) }
                }
            }
        }
    }

    /** « Supprimer la playlist » — confirmed first, then terminal. */
    fun delete(confirmed: Boolean = false) {
        if (!confirmed) {
            _state.update { it.copy(confirm = Confirm.Delete) }
            return
        }
        val state = _state.value
        _state.update { it.copy(confirm = null) }
        writeScope.launch {
            try {
                withContext(io) { service.delete(state.id) }
                toast("Playlist supprimée", null)
                leaveScreenOf(state.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is NzException.Server && e.status.toInt() == 404) {
                    // Already gone: the screen leaves as if it had worked.
                    leaveScreenOf(state.id)
                } else {
                    failed(e, state.id, "La playlist n'a pas été supprimée") { delete(true) }
                }
            }
        }
    }

    fun cancelConfirm() = _state.update { it.copy(confirm = null) }

    /** The confirmation's own word, for the dialog's title. */
    fun confirmTitle(): String = when (_state.value.confirm) {
        Confirm.Delete -> "Supprimer la playlist « ${_state.value.displayTitle} » ?"
        Confirm.Leave -> "Quitter la playlist « ${_state.value.displayTitle} » ?"
        Confirm.RevokeLink -> "Révoquer le lien public ?"
        null -> ""
    }

    // -- the export sheet -------------------------------------------------------
    //
    // `ExportFlow.kt`'s one flow, the target being this playlist: the Library's
    // favourites drive the same code with `favorites:me` and no « Lien » tab.

    private val exporter = ExportController(
        service = service,
        sharer = sharer,
        scope = scope,
        io = io,
        toast = { text, retry -> toast(text, retry) },
        read = { _state.value.export },
        write = { change -> _state.update { it.copy(export = change(it.export)) } },
        choices = choices,
    )

    fun openExport() {
        val state = _state.value
        val page = state.page ?: return
        exporter.open(
            ExportTarget(kind = "playlist", id = state.id, title = state.displayTitle, link = state.canManage),
            name = page.meta.title,
        )
    }

    fun closeExport() = exporter.close()

    fun chooseTab(tab: ExportTab) = exporter.chooseTab(tab)

    fun chooseFormat(fmt: String) = exporter.chooseFormat(fmt)

    fun chooseListFormat(fmt: String) = exporter.chooseListFormat(fmt)

    fun chooseService(id: String) = exporter.chooseService(id)

    fun onExportName(text: String) = exporter.onName(text)

    fun toggleExportPublic() = exporter.togglePublic()

    /** « Exporter vers … » — one `POST`, then the job is followed every 800 ms. */
    fun sendExport() = exporter.send()

    fun resetExportJob() = exporter.resetJob()

    fun toggleMissing() = exporter.toggleMissing()

    /** « Télécharger la liste »: the CSV/XSPF text goes to the share sheet. */
    fun downloadList() = exporter.downloadList()

    fun copyMissing() = exporter.copyMissing()

    fun createLink() = exporter.createLink()

    /** The share sheet takes the whole URL, origin included. */
    fun shareLink() = exporter.shareLink()

    fun revokeLink(confirmed: Boolean = false) {
        if (!confirmed) {
            _state.update { it.copy(confirm = Confirm.RevokeLink) }
            return
        }
        _state.update { it.copy(confirm = null) }
        exporter.revokeLink()
    }

    // -- the add-tracks sheet ---------------------------------------------------

    fun openAddTracks() {
        val id = _state.value.id
        _state.update { it.copy(add = AddState(existing = emptySet())) }
        searchTracks("")
        // The keys of the WHOLE page — a fresh, unfiltered handle — read off the main
        // thread: the shown rows are the filtered view and miss titles the filter hides.
        scope.launch {
            val existing = withContext(io) {
                val rows = service.rows(id) ?: _state.value.rows
                if (rows == null) emptySet() else buildSet {
                    var start = 0
                    while (start < rows.len()) {
                        val page = rows.source.window(start, 64)
                        if (page.isEmpty()) break
                        page.forEach { add(it.key) }
                        start += page.size
                    }
                }
            }
            _state.update { current ->
                val sheet = current.add ?: return@update current
                current.copy(add = sheet.copy(existing = sheet.existing + existing))
            }
        }
    }

    fun closeAddTracks() {
        addJob?.cancel()
        _state.update { it.copy(add = null) }
    }

    /** A key in the sheet's own box: one settled term, one request (MB6's search). */
    fun onAddTerm(text: String) {
        val add = _state.value.add ?: return
        _state.update { it.copy(add = add.copy(term = text, loading = text.isNotBlank(), failure = null)) }
        addAsked = null
        addJob?.cancel()
        addJob = scope.launch {
            delay(ADD_DEBOUNCE_MS)
            searchTracks(text)
        }
    }

    /** The keyboard's magnifier: the term typed is asked now, without the box's beat. */
    fun submitAddTerm() {
        val term = _state.value.add?.term ?: return
        if (addAsked == term.trim()) return
        addJob?.cancel()
        searchTracks(term)
    }

    /** The term of the box's last request, answered or on its way: not asked twice. */
    private var addAsked: String? = null

    private fun searchTracks(term: String) {
        val add = _state.value.add ?: return
        if (term.isBlank()) {
            _state.update { it.copy(add = add.copy(rows = emptyList(), loading = false, failure = null)) }
            return
        }
        addAsked = term.trim()
        addJob?.cancel()
        addJob = scope.launch {
            _state.update { current ->
                val sheet = current.add ?: return@update current
                current.copy(add = sheet.copy(loading = true, failure = null))
            }
            try {
                val rows = withContext(io) { service.searchTracks(term.trim()) }
                _state.update { current ->
                    val sheet = current.add ?: return@update current
                    if (sheet.term.trim() != term.trim()) return@update current
                    current.copy(add = sheet.copy(rows = rows, loading = false))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                addAsked = null
                _state.update { current ->
                    val sheet = current.add ?: return@update current
                    current.copy(add = sheet.copy(loading = false, failure = NzErrors.text(e)))
                }
            }
        }
    }

    /**
     * A tap on a row of « Ajouter des titres »: THAT title is added now, one
     * `POST …/tracks {tracks:[ref], version}` per tap, and the sheet stays open
     * (`AddTracksSheet.svelte#add` → `Playlist.svelte#onAdded`). The row ticks at
     * once; a refusal un-ticks it. A tap on a row this opening added does nothing;
     * one the playlist already held is added again.
     */
    fun addFromSheet(row: TrackRow) {
        val sheet = _state.value.add ?: return
        if (row.key in sheet.added) return
        tick(row.key, on = true)
        addTracks(listOf(row)) { ok -> tick(row.key, on = ok) }
    }

    private fun tick(key: String, on: Boolean) = _state.update { current ->
        val sheet = current.add ?: return@update current
        current.copy(add = sheet.copy(added = if (on) sheet.added + key else sheet.added - key))
    }

    // -- play -------------------------------------------------------------------

    /** A row's tap: the queue from THAT title, its index the start (rule 1a). */
    fun playFrom(index: Int) {
        val state = _state.value
        val rows = state.rows ?: return
        if (index < 0 || index >= rows.len()) return
        val page = pageRows(rows)
        if (index >= page.size) return
        player.play(page, "playlist", state.id, start = index)
    }

    /** A suggestion under the list: that title, then its radio (`playThenRadio`). */
    /** Whether [row] shows a filled heart: the person's last tap, else the row. */
    fun liked(row: TrackRow): Boolean =
        fr.neezer.mobile.bridge.NzLikes.liked(row.key, _state.value.likedOverride[row.key] ?: row.liked)

    /** A row's heart: flips at once, one write, a refusal flips it back. */
    fun toggleLike(row: TrackRow) {
        val next = !liked(row)
        _state.update { it.copy(likedOverride = it.likedOverride + (row.key to next)) }
        // Every heart of this title (the player, the other lists) follows now.
        fr.neezer.mobile.bridge.NzLikes.touch(row.key, next)
        writeScope.launch {
            try {
                withContext(io) { service.setLiked(row.key, next) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A newer tap on this heart owns it: only the latest refusal
                // puts it back (the core's write lane sends that tap last).
                if (liked(row) != next) return@launch
                _state.update { it.copy(likedOverride = it.likedOverride + (row.key to !next)) }
                fr.neezer.mobile.bridge.NzLikes.touch(row.key, !next)
                toast(
                    if (next) "Impossible d'ajouter aux favoris : ${NzErrors.text(e)}" else "Impossible de retirer des favoris : ${NzErrors.text(e)}",
                ) { toggleLike(row) }
            }
        }
    }

    /**
     * The page's heart (`Playlist.svelte#toggleFav`, shown when the person
     * cannot edit the list): flips at once, ONE write, the SPA's words
     * (« Ajouté à tes favoris » / « Retiré de tes favoris »); a refusal flips
     * it back and says why, with « Réessayer ». Runs on [writeScope]: a tap
     * just before « retour » still reaches the server.
     */
    fun toggleFavorite() {
        val state = _state.value
        val page = state.page ?: return
        if (state.editable) return
        val next = !page.meta.isFavorite
        val title = state.title ?: page.meta.title
        setFavoriteLocally(next)
        writeScope.launch {
            val heart = heartWrite(io, next) { service.setFavorite(state.id, next, title) } ?: return@launch
            // Tapped again since the answer: that tap draws its own.
            if (_state.value.page?.meta?.isFavorite == next) setFavoriteLocally(heart.on)
            toast(heart.said(), if (heart.on != next) ({ toggleFavorite() }) else null)
        }
    }

    /** The import this page's heart waited for ended, or is asked again. */
    fun heartDrawn(id: String, on: Boolean) {
        if (id == _state.value.id) setFavoriteLocally(on)
    }

    private fun setFavoriteLocally(on: Boolean) = _state.update { current ->
        val page = current.page ?: return@update current
        current.copy(page = page.copy(meta = page.meta.copy(isFavorite = on)))
    }

    fun playRecommendation(row: TrackRow) {
        player.play(listOf(row), "radio", "track:${row.id}")
    }

    /**
     * « Lire »: the WHOLE list in its natural order, whatever the search or the
     * sort shows (`Playlist.svelte` plays `data.tracks`) — a fresh handle on the
     * core's rows, not the filtered projection on screen. « Reprendre » when the
     * person left it on the way: from that title, at that second.
     */
    fun playAll() = playWhole { player, page, id ->
        val left = service.left(id)
        if (left == null) {
            player.play(page, "playlist", id)
        } else {
            player.playAt(page, "playlist", id, left.index.toInt(), left.atS.toInt())
        }
    }

    /** « Depuis le début »: the first title, whatever was kept. */
    fun playFromTop() = playWhole { player, page, id -> player.playAt(page, "playlist", id, 0, 0) }

    /** « Mélanger »: the whole list too, shuffled by the player (`shufflePlay(data.tracks)`). */
    fun shufflePlay() = playWhole { player, page, id -> player.shuffle(page, "playlist", id) }

    private fun playWhole(start: suspend (PlaylistPlayer, List<TrackRow>, String) -> Unit) {
        val state = _state.value
        val shown = state.rows ?: return
        val player = player.atTap()
        scope.launch {
            val page = withContext(io) { pageRows(service.rows(state.id) ?: shown) }
            if (page.isEmpty()) return@launch
            start(player, page, state.id)
        }
    }

    /**
     * « Lire ensuite » / « Ajouter à la file » of the whole list from its ⋯
     * (Spotify's and Apple Music's playlist menu): the same fresh rows as
     * « Lire », ONE queue command, 0 request; what plays keeps playing.
     */
    fun queueAll(next: Boolean) {
        val state = _state.value
        val shown = state.rows ?: return
        val title = state.displayTitle
        scope.launch {
            val page = withContext(io) { pageRows(service.rows(state.id) ?: shown) }
            if (page.isEmpty()) {
                toast("Rien à lire ici", null)
                return@launch
            }
            player.queue(page, next)
            toast(if (next) "Lira ensuite « $title »" else "« $title » ajouté à la file", null)
        }
    }

    /** « Lancer en Flow »: this list first, by the Flow's settings (`flow.js#flowFrom`). */
    fun startFlow() = player.atTap().flowFrom(_state.value.id)

    /** The rows of the whole list, in pages: 4 000 rows cross 64 at a time. */
    private fun pageRows(rows: PlaylistRows): List<TrackRow> {
        val out = ArrayList<TrackRow>(rows.len())
        var start = 0
        while (start < rows.len()) {
            val page = rows.source.window(start, LIST_PAGE)
            if (page.isEmpty()) break
            out += page
            start += page.size
        }
        return out
    }

    // -- internals --------------------------------------------------------------

    /** A fresh page from a write: its rows replace the ones on screen. */
    private fun adopt(page: PlaylistPage) {
        _state.update {
            it.copy(
                page = page,
                rows = page.rows,
                wake = it.wake + 1,
                title = null,
                description = null,
                editing = it.editing && page.editable,
            )
        }
        applyProjection()
        readLeft()
    }

    /** A `409`: the state above is the server's, and the person is told (`conflictNotice`). */
    private suspend fun conflicted(id: String, scope: PlaylistConflict) {
        toast(conflictNotice(id, scope), null)
    }

    private suspend fun conflictNotice(id: String, scope: PlaylistConflict): String {
        if (scope == PlaylistConflict.MEMBERS) return "La liste des collaborateurs a changé — rechargée."
        // The core holds the page it has just read again: who moved it, 0 requests.
        val by = withContext(io) { runCatching { service.cachedPlaylist(id) }.getOrNull() }?.meta?.lastEditedBy
        return if (by.isNullOrBlank()) "La playlist a changé entre-temps — rechargée." else "Modifiée par $by — rechargée."
    }

    /**
     * A write that failed, in the web's words (`Playlist.svelte#failed`): offline,
     * and a right that went away — the page is read again, there is nothing to
     * try — or [what] with its cause and « Réessayer ».
     */
    private fun failed(e: Exception, id: String, what: String, retry: () -> Unit) = when {
        e is NzException.Offline -> toast(OFFLINE_EDIT, retry)
        e is NzException.Server && e.status.toInt() == 403 -> {
            toast("Tu n'as plus le droit de modifier cette playlist.", null)
            if (_state.value.id == id) load()
            Unit
        }
        else -> toast("$what : ${NzErrors.text(e)}", retry)
    }

    /** The access went away under the page (`Playlist.svelte#markGone`). */
    private fun lost(id: String) {
        if (_state.value.id != id || _state.value.gone) return
        toast("Cette playlist ne t'est plus accessible.", null)
        leaveScreenOf(id)
    }

    /** The page goes back to the library, unless another playlist is open by now. */
    private fun leaveScreenOf(id: String) = _state.update { if (it.id == id) it.copy(gone = true) else it }

    /** A write's fresh page, unless the person opened another playlist meanwhile. */
    private fun adopt(id: String, page: PlaylistPage) {
        if (_state.value.id == id) adopt(page)
    }

    /** Re-reads the rows the core holds now (`0 requests`), after a failed write. */
    private fun refreshRows(id: String = _state.value.id) {
        scope.launch {
            val rows = withContext(io) { service.rows(id) } ?: return@launch
            if (_state.value.id != id) return@launch
            showRows(rows)
        }
    }

    /** The rows a write answered, drawn through the filter and the sort the person has set. */
    private fun showRows(rows: PlaylistRows) {
        _state.update { it.copy(rows = rows, wake = it.wake + 1) }
        applyProjection()
    }

    private fun applyProjection(then: () -> Unit = {}) {
        val state = _state.value
        val rows = state.rows ?: return
        val query = state.query.trim()
        val sort = state.sort
        val descending = state.descending
        scope.launch {
            withContext(io) {
                rows.filter(query)
                // Always said, the natural order too: the core keeps the last sort
                // it was given, so skipping it left the rows sorted by title under
                // « Ordre d'origine » — and the edit mode cut and moved the wrong
                // ones. It costs nothing (`lists::reorder` sorts nothing for it).
                rows.sort(sort, descending)
            }
            _state.update { it.copy(wake = it.wake + 1) }
            then()
        }
    }

    /** Queues [write] behind the ones already asked, on [writeScope]: it finishes even if the page is gone. */
    private fun enqueue(write: suspend () -> Unit) {
        inflight++
        writeScope.launch {
            try {
                lane.withLock { write() }
            } finally {
                inflight--
            }
        }
    }

    /** The membership calls' common tail: adopt the answer, or say why. */
    private suspend fun members(
        username: String = "",
        call: suspend () -> PlaylistMembersWrite,
    ): PlaylistMembersWrite? {
        val id = _state.value.id
        return try {
            val answer = withContext(io) { call() }
            _state.update { current ->
                val sheet = current.members
                current.copy(
                    page = current.page?.let { page ->
                        page.copy(
                            role = answer.role,
                            editable = answer.canEdit,
                            canManage = answer.canManage,
                            admin = answer.admin,
                            members = answer.members,
                            meta = page.meta.copy(membersVersion = answer.membersVersion),
                        )
                    },
                    members = sheet?.copy(
                        members = answer.members,
                        membersVersion = answer.membersVersion.toInt(),
                        role = answer.role,
                        canManage = answer.canManage,
                        admin = answer.admin,
                        busy = "",
                        error = null,
                    ),
                    editing = current.editing && answer.canEdit,
                )
            }
            val race = answer.conflict
            if (race != null) {
                val notice = conflictNotice(id, race)
                if (_state.value.members == null) toast(notice, null)
                else _state.update { it.copy(members = it.members?.copy(error = notice)) }
            }
            if (answer.denied) {
                _state.update {
                    it.copy(
                        members = it.members?.copy(
                            denied = true,
                            busy = "",
                            error = "Tu n'as plus le droit de gérer les collaborateurs.",
                        ),
                    )
                }
            }
            answer
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val gone = e is NzException.Server && e.status.toInt() == 404 && !e.detail.contains("unknown user")
            if (gone) lost(id)
            _state.update { it.copy(members = it.members?.copy(busy = "", error = memberError(e, username))) }
            null
        }
    }

    /**
     * The screen is going away: the order in the drag is sent (on [writeScope],
     * so it outlives the page), the polls stop.
     */
    fun leaveScreen() {
        stopProbing()
        flushOrder()
        exporter.stop()
        loadJob?.cancel()
        recsJob?.cancel()
        addJob?.cancel()
    }

    companion object {
        /** `Playlist.svelte`'s coalescing window for a burst of drags. */
        const val ORDER_DEBOUNCE_MS = 400L

        /** The server's own limits: a name or a description, and an account's name. */
        const val META_MAX = 256
        const val NAME_MAX = 64

        /** What another queue leaves the core to write a playlist's place down. */
        const val LEFT_SETTLES_MS = 500L

        /** `Playlist.svelte`'s `PROBE_EVERY` and `PROBE_FOCUS_AGE`. */
        const val PROBE_EVERY_MS = 30_000L
        const val PROBE_FOCUS_AGE_MS = 10_000L

        /** The export job's poll period (`ExportSheet.svelte`: 800 ms). */
        const val POLL_MS = ExportController.POLL_MS

        /** `Playlist.svelte#loadRecommendations`'s limit. */
        const val RECOMMENDATIONS = 12

        /** One page of rows when a whole list has to cross (the queue's window). */
        private const val LIST_PAGE = 64

        /** The add-tracks box's own beat (`AddTracksSheet.svelte`'s 280 ms). */
        const val ADD_DEBOUNCE_MS = 280L
    }
}

/** Every index [key] is at. */
private fun List<String>.places(key: String): List<Int> = indices.filter { this[it] == key }

/** `ListHandle::index_of` is not on the port; a page sweep is enough here. */
internal fun PlaylistRows.indexOfKey(key: String): Int {
    var start = 0
    while (start < len()) {
        val page = source.window(start, 64)
        if (page.isEmpty()) return -1
        val at = page.indexOfFirst { it.key == key }
        if (at >= 0) return start + at
        start += page.size
    }
    return -1
}

/** What an edit that found no network says, wherever it was made. */
internal const val OFFLINE_EDIT = "Hors ligne : la modification n'a pas été enregistrée."

/** Why a membership call failed, in words a person can act on (`actions.js#memberError`). */
internal fun memberError(e: Exception, username: String = ""): String = when (e) {
    is NzException.Offline -> OFFLINE_EDIT
    is NzException.NotReady -> "Trop d'invitations d'un coup — réessaie dans ${maxOf(1, e.retryAfterS.toInt())} s."
    is NzException.Conflict -> when {
        "owner" in e.detail -> "Cette personne est déjà propriétaire de la playlist."
        "member limit" in e.detail -> "Cette playlist a atteint sa limite de 100 collaborateurs."
        "playlist limit" in e.detail -> "Ce compte a atteint sa limite de playlists."
        else -> "La playlist a changé entre-temps — réessaie."
    }
    is NzException.Server -> when (e.status.toInt()) {
        400 -> when {
            "self" in e.detail -> "C'est ton propre compte."
            "invalid role" in e.detail -> "Rôle invalide."
            "invalid username" in e.detail -> "Indique un nom d'utilisateur."
            else -> "Demande invalide."
        }
        403 -> "Tu n'as plus le droit de gérer les collaborateurs."
        404 -> if ("unknown user" in e.detail) {
            "Aucun compte ne s'appelle « $username » sur ce serveur."
        } else {
            "Cette playlist ne t'est plus accessible."
        }
        429 -> "Trop d'invitations d'un coup — réessaie dans un instant."
        else -> "Impossible de modifier les collaborateurs."
    }
    else -> "Impossible de modifier les collaborateurs."
}
