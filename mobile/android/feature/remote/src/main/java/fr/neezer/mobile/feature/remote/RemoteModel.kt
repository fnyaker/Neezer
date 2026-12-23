package fr.neezer.mobile.feature.remote

import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzLoan
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.bridge.pollBeat
import fr.neezer.mobile.designsystem.NzRowSource
import fr.neezer.mobile.designsystem.NzToasts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.RemoteCommand
import uniffi.nz_ffi.RemoteDuration
import uniffi.nz_ffi.RemoteLevel
import uniffi.nz_ffi.RemoteListener
import uniffi.nz_ffi.RemotePhase
import uniffi.nz_ffi.RemoteStatus
import uniffi.nz_ffi.TrackRow

/** Where a claim stands (`routes/RemoteClaim.svelte`). */
enum class ClaimPhase { Idle, Claiming, Connected, Invalid, Offline, Busy }

/**
 * What a refused claim says about the LINK (`RemoteClaim.svelte#claimPhase`): only
 * the server's `404`, or a text that is no link at all, is a verdict. A server
 * out of reach, one that failed or one that asks to wait says nothing about it.
 */
internal fun claimPhase(e: Throwable): ClaimPhase = when {
    e is NzException.Invalid -> ClaimPhase.Invalid
    e is NzException.Server && e.status.toInt() == 404 -> ClaimPhase.Invalid
    e is NzException.NotReady || e is NzException.Server && e.status.toInt() == 429 -> ClaimPhase.Busy
    else -> ClaimPhase.Offline
}

/** A failure the sheet draws with « Réessayer ». */
data class RemoteFailure(val cause: String, val retry: () -> Unit)

/**
 * Télécommande (lot MB19), the SPA's `RemoteSheet.svelte`, `RemoteBanner.svelte`,
 * `RemoteHostChip.svelte` and `routes/RemoteClaim.svelte`, ported.
 *
 * One state machine for both roles, because they are one service:
 *
 * - **the owner's side** — [`RemoteModel.create`] mints a link (level, duration,
 *   name), shows its URL to share, [`RemoteModel.cut`] cuts one,
 *   [`RemoteModel.cutAll`] cuts every link onto this device (armed once, like the
 *   SPA's `confirmAll`), and the links are re-read while the sheet is open
 *   (`RemoteSheet.svelte`'s 4 s cadence — a light in-memory `GET`, only while the
 *   sheet is on screen);
 * - **the controller side** — [`RemoteModel.claim`] claims `/rc/<token>` then
 *   starts driving, [`RemoteModel.send`] sends one transport command (optimistic:
 *   the core's view changed before the request), [`RemoteModel.leave`] hands the
 *   loan back, and [`RemoteModel.refreshControl`] reads the owner's player while
 *   the control screen is visible — a cheap read, four times a second, exactly
 *   like the SPA's `tick`.
 *
 * The status arrives from Rust on CHANGE (`RemoteListener`), never on a timer: a
 * controller appearing, a tap being acked and a loan ending are the three events
 * the chip and the banner paint.
 *
 * Everything is plain Kotlin over [RemoteService], so `RemoteModelTest` proves
 * the rules on the JVM with a fake and a virtual clock.
 */
class RemoteModel(
    private val service: RemoteService,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    /**
     * The process's scope, for the one write that must finish when the screen goes:
     * « Quitter » (the screen's own scope is cancelled by the very `back()` that
     * follows the tap, and the request that gives the account back with it).
     * Not the account's own scope: giving it back is what changes the account.
     */
    private val writes: CoroutineScope = NzWrites.process,
    private val toast: (String, (() -> Unit)?) -> Unit = { text, retry ->
        NzToasts.show(text, if (retry != null) "Réessayer" else null, retry)
    },
    /** A toast with « Annuler ». */
    private val undoable: (String, () -> Unit) -> Unit = { text, undo -> NzToasts.show(text, "Annuler", undo) },
) {
    data class State(
        /** The links onto this device, as last read. */
        val links: List<RemoteLinkRow> = emptyList(),
        val linksLoaded: Boolean = false,
        /** What is drawn is the copy this device kept in memory, not a fresh read. */
        val linksStale: Boolean = false,
        /** The cause of a read that failed with nothing to draw. */
        val failure: RemoteFailure? = null,
        /** A link is being minted (the sheet's spinner). */
        val creating: Boolean = false,
        /** The link the sheet is inviting with, once made. */
        val invite: RemoteLinkRow? = null,
        /** « Tout couper » was pressed once and waits for its confirmation. */
        val armedCut: Boolean = false,
        val levels: List<RemoteLevel> = emptyList(),
        val durations: List<RemoteDuration> = emptyList(),
        /** The radio choices the sheet holds while it is open. */
        val level: String = "queue",
        val duration: String = "1d",
        val label: String = "",
        /** The chip and the banner, pushed by Rust on change. */
        val status: RemoteStatusFi? = null,
        /** The claim screen, and WHY it could not connect (rule 3: a cause). */
        val claim: ClaimPhase = ClaimPhase.Idle,
        /** The grant a claim produced, painted while the banner catches up. */
        val grant: RemoteGrantFi? = null,
        /** The loan ended; `restored` names the account the server gave back. */
        val ended: String? = null,
        /** The owner's player, while the control screen is visible. */
        val control: RemoteNowFi? = null,
        val rows: RemoteRows? = null,
        /** A command is in flight (a second tap on a refused link still answers). */
        val sending: Boolean = false,
        /** « Quitter » is on its way: the banner says so and ignores a second tap. */
        val leaving: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var refreshJob: Job? = null

    /**
     * This model's one listener in Rust, removed by [dispose]. Guarded by
     * [subscribeLock]: `subscribe()` runs on the io pool now, from more than one
     * coroutine.
     */
    private var subscription: RemoteSubscription? = null
    private val subscribeLock = Any()

    // --- the sheet ---------------------------------------------------------

    /**
     * The sheet opened: subscribe once, read the levels and durations, then the
     * links — the cached one first (it is this device's own token list, kept in
     * MEMORY only), the fresh one replacing it.
     */
    fun open() {
        scope.launch {
            // The bind first: a read before it answers `Unsupported`. The bind
            // is a blocking JNI call the first time: on [io].
            withContext(io) { runCatching { service.ready() } }
            opened()
        }
    }

    /**
     * Every read here crosses JNI and takes the core's locks, which the remote
     * thread holds while it publishes: it runs on [io], never on Main (audit
     * finding 17 — the sheet's first frame waited on them).
     */
    private suspend fun opened() {
        val needsChoices = _state.value.levels.isEmpty()
        val (levels, durations, cached) = withContext(io) {
            subscribe()
            Triple(
                if (needsChoices) runCatching { service.levels() }.getOrNull() else null,
                if (needsChoices) runCatching { service.durations() }.getOrNull() else null,
                runCatching { service.cachedLinks() }.getOrDefault(emptyList()).map { it.toRow() },
            )
        }
        levels?.let { held ->
            _state.update { it.copy(levels = held, level = held.firstOrNull()?.id ?: it.level) }
        }
        durations?.let { held -> _state.update { it.copy(durations = held) } }
        if (cached.isNotEmpty()) {
            _state.update { it.copy(links = cached, linksStale = true) }
        }
        load()
        // Who is connected changes while the sheet is open: a light re-read, the
        // SPA's own 4 s.
        refreshJob?.cancel()
        refreshJob = scope.launch {
            while (true) {
                pollBeat(REFRESH_MS)
                load(quiet = true)
            }
        }
    }

    /** The sheet closed: the 4 s read stops, and the invite with it. */
    fun close() {
        refreshJob?.cancel()
        refreshJob = null
        _state.update { it.copy(invite = null, armedCut = false) }
    }

    fun setLevel(level: String) = _state.update { it.copy(level = level) }

    fun setDuration(duration: String) = _state.update { it.copy(duration = duration) }

    fun setLabel(label: String) = _state.update { it.copy(label = label) }

    /** `GET /api/remote/links?device=` — one request, on the `User` lane. */
    fun load(quiet: Boolean = false) {
        scope.launch {
            try {
                val fresh = withContext(io) { service.links() }.map { it.toRow() }
                _state.update {
                    it.copy(
                        links = fresh,
                        linksLoaded = true,
                        linksStale = false,
                        failure = null,
                        invite = it.invite?.let { held -> fresh.firstOrNull { row -> row.id == held.id } },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!quiet) {
                    _state.update {
                        if (it.links.isNotEmpty()) {
                            it.copy(linksStale = true, linksLoaded = true, failure = null)
                        } else {
                            it.copy(
                                linksLoaded = true,
                                failure = RemoteFailure(NzErrors.text(e)) { load() },
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * « Créer le lien » — the only write of this sheet that is not optimistic, and
     * for a reason: the TOKEN comes from the server (`<id>.<mac>`), so there is
     * nothing honest to show before it answers.
     */
    fun create() {
        val state = _state.value
        if (state.creating) return
        _state.update { it.copy(creating = true) }
        scope.launch {
            try {
                val label = state.label.trim().ifEmpty { null }
                val link = withContext(io) { service.createLink(state.level, state.duration, label) }
                _state.update {
                    it.copy(
                        creating = false,
                        invite = link.toRow(),
                        links = listOf(link.toRow()) + it.links.filterNot { held -> held.id == link.id },
                        label = "",
                    )
                }
                // This device is lent from now on: its player answers at once,
                // which is what the SPA's `startHosting()` does after a create.
                withContext(io) {
                    service.startHost()
                    subscribe()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(creating = false) }
                toast(NzErrors.text(e)) { create() }
            }
        }
    }

    fun dismissInvite() = _state.update { it.copy(invite = null) }

    /** A listed link's share square: its invite card again (`invite = l` in the SPA). */
    fun showInvite(row: RemoteLinkRow) = _state.update { it.copy(invite = row) }

    /** « Couper » on one link: the session it opened ends on its next request. */
    fun cut(id: String) {
        writes.launch {
            try {
                withContext(io) { service.revokeLink(id) }
                _state.update {
                    it.copy(
                        links = it.links.filterNot { row -> row.id == id },
                        invite = it.invite?.takeIf { row -> row.id != id },
                    )
                }
                toast("Lien coupé", null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Impossible de couper ce lien : ${NzErrors.text(e)}") { cut(id) }
            }
        }
    }

    /**
     * « Tout couper » — armed once (`RemoteSheet.svelte#cutEverything`): the first
     * press asks, the second cuts. The core stops its loops BEFORE the request, so
     * nothing is sent on a link that is being cut.
     */
    fun cutAll() {
        if (!_state.value.armedCut) {
            _state.update { it.copy(armedCut = true) }
            return
        }
        cutEverything()
    }

    private fun cutEverything() {
        writes.launch {
            try {
                withContext(io) { service.revokeAll() }
                _state.update { it.copy(links = emptyList(), invite = null, armedCut = false) }
                toast("Contrôle à distance coupé", null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(armedCut = false) }
                toast("Impossible de tout couper : ${NzErrors.text(e)}") { cutEverything() }
            }
        }
    }

    /**
     * « Couper » de la barre hôte (`RemoteHostChip.svelte#cut`) : révoque TOUT de
     * suite, sans la confirmation en deux temps de la feuille — la personne voit
     * qui la pilote, et un seul geste doit suffire à reprendre son lecteur. La
     * feuille garde `cutAll()`, qui est son propre rituel.
     */
    fun cutAllNow() {
        writes.launch {
            try {
                withContext(io) { service.revokeAll() }
                _state.update { it.copy(links = emptyList(), invite = null, armedCut = false) }
                toast("Contrôle à distance coupé", null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Impossible de couper : ${NzErrors.text(e)}") { cutAllNow() }
            }
        }
    }

    /**
     * Le lancement de l'app : un appareil prêté lors d'une session précédente
     * doit répondre. `subscribe()` d'abord (le statut arrive ensuite, sur
     * changement), puis la question au serveur — au plus une, et seulement si une
     * session existe (le noyau répond `false` sinon).
     */
    fun resumeHostAtStart() {
        scope.launch {
            withContext(io) {
                // Bound first: a listener asked before the bind is refused.
                runCatching { service.ready() }
                subscribe()
                // The process already asked (`RemoteHostKeeper`, at
                // `Application.onCreate`): a second question would be a second
                // `GET /api/remote/links` for the same answer.
                if (RemoteHostKeeper.current == null) runCatching { service.resumeHost() }
            }
        }
    }

    /** Take this player back from the account's own device that drives it. */
    fun takeBack() {
        writes.launch {
            try {
                withContext(io) { (service as DevicesService).takeBack() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Impossible de reprendre la main : ${NzErrors.text(e)}") { takeBack() }
            }
        }
    }

    /** The text « Partager » and « Copier » hand out. */
    fun inviteText(row: RemoteLinkRow): String =
        "Tu peux piloter ma musique (${row.levelLabel.lowercase()}) : ${row.url}"

    // --- the controller ----------------------------------------------------

    /**
     * Claim `/rc/<token>` (`routes/RemoteClaim.svelte#claim`).
     *
     * An EMPTY token means "this session is already a loan": the control screen
     * opened from the button after a restart has no link to paste, and the grant
     * `/api/me` reports is the truth.
     */
    fun claim(token: String) {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) {
            scope.launch {
                val status = withContext(io) {
                    runCatching { service.ready() }
                    runCatching { service.status() }.getOrNull()
                }
                val grant = status?.grant?.toFi()
                if (status?.driving != null) {
                    // One of the account's own devices, driven already (« Appareils »).
                    _state.update { it.copy(claim = ClaimPhase.Connected, grant = grant, status = status.toFi()) }
                    withContext(io) { subscribe() }
                } else if (grant != null) {
                    _state.update { it.copy(claim = ClaimPhase.Connected, grant = grant) }
                    startLoan()
                } else {
                    _state.update { it.copy(claim = ClaimPhase.Invalid) }
                }
            }
            return
        }
        _state.update { it.copy(claim = ClaimPhase.Claiming) }
        scope.launch {
            try {
                val grant = withContext(io) { service.claim(trimmed) }
                _state.update { it.copy(claim = ClaimPhase.Connected, grant = grant.toFi()) }
                startLoan()
                withContext(io) { subscribe() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(claim = claimPhase(e)) }
            }
        }
    }

    private fun startLoan() {
        _state.value.grant?.let(::openLoanDoor)
        scope.launch {
            runCatching { withContext(io) { service.startLoan() } }
            refreshControl()
        }
    }

    /**
     * The rest of the app's door to the owner's queue ([NzLoan]): the track
     * menu's « Lire ensuite sur le lecteur de … » lands here. A `queue` link
     * only plays and pauses (`commands.js#OPS`), so it opens no door — the menu
     * then offers nothing the owner's server would refuse.
     */
    private fun openLoanDoor(grant: RemoteGrantFi) {
        if (grant.level == "queue" || grant.owner.isBlank()) {
            NzLoan.close()
            return
        }
        NzLoan.open(grant.owner) { tracks, next ->
            edit(if (next) RemoteCommand.PlayNext(tracks) else RemoteCommand.Add(tracks))
        }
    }

    /** « Retirer » on a row of the owner's queue (by index AND key, in the core). */
    fun removeAt(index: Int) = edit(RemoteCommand.Remove(index.toUInt()))

    /** A row dragged to another upcoming slot of the owner's queue. */
    fun moveRow(from: Int, to: Int) = edit(RemoteCommand.Move(from.toUInt(), to.toUInt()))

    /**
     * « Vider la file »: what comes after the owner's playing title, and
     * « Annuler » sends those rows back to the end of the owner's queue
     * (`controller.js`: the player being driven has to get them again).
     */
    fun clearUpcoming(shown: NzRowSource? = null, index: Int = -1) {
        writes.launch {
            val gone = withContext(io) { rowsAfter(shown, index) }
            try {
                withContext(io) { service.send(RemoteCommand.Clear) }
                if (gone.isEmpty()) {
                    toast("File vidée", null)
                } else {
                    undoable("File vidée") { giveBack(gone) }
                }
                refreshControl()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(NzErrors.text(e)) { clearUpcoming(shown, index) }
            }
        }
    }

    /** One command per [ADD_MAX] rows (the server's own limit), in order. */
    private fun giveBack(rows: List<TrackRow>) {
        writes.launch {
            var left = rows
            try {
                while (left.isNotEmpty()) {
                    withContext(io) { service.send(RemoteCommand.Add(left.take(ADD_MAX))) }
                    left = left.drop(ADD_MAX)
                }
                refreshControl()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(NzErrors.text(e)) { giveBack(left) }
            }
        }
    }

    private fun rowsAfter(source: NzRowSource?, index: Int): List<TrackRow> = buildList {
        val len = source?.len() ?: return@buildList
        var at = (index + 1).coerceAtLeast(0)
        while (at < len) {
            val page = source.window(at, minOf(ROWS_PAGE, len - at))
            if (page.isEmpty()) break
            addAll(page)
            at += page.size
        }
    }

    /**
     * One edit of the owner's queue. Unlike the transport ([send]), an edit is
     * never dropped because another command is on its way: two « Retirer » in a
     * row are two rows. Optimistic in the core; a refusal says why, with
     * « Réessayer ».
     */
    private fun edit(command: RemoteCommand) {
        writes.launch {
            try {
                withContext(io) { service.send(command) }
                refreshControl()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(NzErrors.text(e)) { edit(command) }
            }
        }
    }

    /**
     * One read of the owner's player (the "Contrôle distant" screen, four times a
     * second while it is visible). The queue's rows are rebuilt only when the
     * owner's queue version moved.
     */
    suspend fun refreshControl() {
        val now = try {
            withContext(io) { service.now() }.toFi()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The banner already names the cause (`status().error`); a screen that
            // cannot read one step keeps the picture it has.
            return
        }
        // The version this screen's rows were built for, read BEFORE the new
        // picture replaces it (compared after, it always matched itself and a
        // moved queue was never read again).
        val shownVersion = _state.value.control?.queueVersion
        // The transport is painted before the queue: a queue that cannot be read
        // (a level, a failure) must not blank the play/pause button.
        _state.update { it.copy(control = now) }
        // Re-read the owner's queue when its version moved, when this screen has
        // none yet, AND while what it has is empty: a screen opened before the
        // crate had read `/remote/queue` would otherwise keep an empty list for
        // ever (the version it captured is already the current one).
        val rows = _state.value.rows
        val stale = rows == null || withContext(io) { rows.source.len() == 0 }
        if (stale || now.queueVersion != shownVersion) {
            try {
                val queue = withContext(io) { service.queue() }
                _state.update { it.copy(rows = RemoteRows.of(queue)) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The rows keep whatever they had.
            }
        }
    }

    /**
     * One transport command. Optimistic: the core's view changes in the same
     * frame, and a refusal (a level that does not allow it, a link pressed while
     * offline) changes NOTHING and says why, with « Réessayer ».
     */
    fun send(command: RemoteCommand) {
        if (_state.value.sending) return
        _state.update { it.copy(sending = true) }
        scope.launch {
            try {
                withContext(io) { service.send(command) }
                refreshControl()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast(NzErrors.text(e)) { send(command) }
            } finally {
                _state.update { it.copy(sending = false) }
                // The last volume asked while this command was on its way.
                pendingVolume?.let { volume ->
                    pendingVolume = null
                    send(RemoteCommand.Volume(volume))
                }
            }
        }
    }

    /** The newest volume a drag asked for while a command was on its way. */
    private var pendingVolume: Double? = null

    /**
     * The volume slider (`commands.js`'s `setVolume` → `volume {v}`, 0–1). A drag
     * asks many values; one is sent at a time and the LAST one waits for it, so
     * the owner's player ends where the finger stopped and no value storms out.
     */
    fun setVolume(volume: Double) {
        val v = volume.coerceIn(0.0, 1.0)
        if (_state.value.sending) {
            pendingVolume = v
            return
        }
        send(RemoteCommand.Volume(v))
    }

    /**
     * « Quitter » — the loan ends here, and the account comes back. The request runs
     * on [writes] and [onDone] (leaving the screen) runs only once the server
     * answered; a failure keeps the screen, names its cause and offers « Réessayer »
     * instead of reporting an end that did not happen.
     */
    fun leave(onDone: () -> Unit = {}) {
        if (_state.value.leaving) return
        _state.update { it.copy(leaving = true) }
        writes.launch {
            try {
                val restored = withContext(io) { service.leave() }
                NzLoan.close()
                _state.update {
                    it.copy(
                        claim = ClaimPhase.Idle,
                        control = null,
                        rows = null,
                        ended = restored ?: "",
                        leaving = false,
                    )
                }
                if (_state.value.status?.driving == null) toast(
                    if (restored.isNullOrEmpty()) "Contrôle terminé" else "De retour sur le compte de $restored",
                    null,
                )
                onDone()
            } catch (e: CancellationException) {
                _state.update { it.copy(leaving = false) }
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(leaving = false) }
                toast("Impossible de quitter : ${NzErrors.text(e)}") { leave(onDone) }
            }
        }
    }

    // --- what Rust pushes --------------------------------------------------

    /**
     * Subscribes this model once. Blocking (one JNI call): callers run it on
     * [io]. The listener is called on Rust's thread; every write is an
     * `update`, so it never puts back a state read before a tap changed it.
     */
    private fun subscribe() {
        synchronized(subscribeLock) {
            if (subscription != null) return
            subscription = runCatching {
                service.subscribe(object : RemoteListener {
                    override fun onStatus(status: RemoteStatus) {
                        val read = status.toFi()
                        _state.update { it.copy(status = read) }
                        // The owner's player passed a title (a YouTube video the
                        // server cannot fetch): its toast is on ITS screen, so the
                        // friend driving it is told here, once (#518).
                        RemoteFaults.news(read)?.let { toast(it, null) }
                    }

                    override fun onEnded(restored: String?) {
                        NzLoan.close()
                        _state.update {
                            it.copy(
                                status = it.status?.copy(phase = RemotePhase.ENDED),
                                ended = restored ?: "",
                                control = null,
                            )
                        }
                    }
                })
            }.getOrNull()
            // Rust pushes a status only when it CHANGES, whoever heard the last one:
            // a listener added after it settled would hear nothing until the next
            // change. Read it once here (audit MOBILEKT07-13).
            if (subscription != null) {
                runCatching { service.status().toFi() }.getOrNull()?.let { read ->
                    _state.update { if (it.status == null) it.copy(status = read) else it }
                }
            }
        }
    }

    /**
     * Listens for the status without opening anything: the player bar's button
     * badge and the host chip need the count before the sheet is ever opened.
     */
    fun attachStatus() {
        scope.launch {
            withContext(io) {
                runCatching { service.ready() }
                subscribe()
            }
        }
    }

    /**
     * The screen that built this model is gone: its listener leaves Rust with it
     * and the sheet's 4 s read stops. It used to stay registered for the life of
     * the process — one per remote button ever drawn, each holding its dead
     * model (audit finding 16). A later [open] subscribes again.
     */
    fun dispose() {
        refreshJob?.cancel()
        refreshJob = null
        val held = synchronized(subscribeLock) {
            subscription.also { subscription = null }
        }
        held?.close()
    }

    companion object {
        /** `RemoteSheet.svelte`'s `setInterval(load, 4000)`, only while open. */
        const val REFRESH_MS = 4_000L

        /** The control screen's own beat (`controller.js#tick`). */
        const val CONTROL_MS = 250L

        /** Rows per `add` (`nz-player`'s `MAX_ADD`), and per read of the shown queue. */
        const val ADD_MAX = 2_000
        const val ROWS_PAGE = 500
    }
}
