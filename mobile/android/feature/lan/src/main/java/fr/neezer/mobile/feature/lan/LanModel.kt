package fr.neezer.mobile.feature.lan

import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.ScreenState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.LanDeviceFfi
import uniffi.nz_ffi.LanFriendFfi
import uniffi.nz_ffi.LanFriendsFfi
import uniffi.nz_ffi.LanPlaylistFfi
import uniffi.nz_ffi.LanServerFfi
import uniffi.nz_ffi.LanSettingsFfi
import uniffi.nz_ffi.LanSnapshotFfi
import uniffi.nz_ffi.LanStateFfi

/** The playlists a friend's scope may name (`/api/me/playlists`, the SPA's route). */
interface LanPlaylistSource {
    /** Disk only: what the library screen already fetched, or nothing. */
    fun cached(): List<LanPlaylistFfi>

    /** One `User` request; `GET /api/me/playlists`. */
    suspend fun fresh(): List<LanPlaylistFfi>
}

/**
 * « Appareils à proximité »'s state machine (lot LN14).
 *
 * Plain Kotlin over [LanPort] and [LanPlaylistSource], so a JVM test holds every
 * rule with a fake — no JNA, no `.so`, no device:
 *
 * - **The switches are optimistic** (rule 4: a click answers in the same frame):
 *   the state moves first, the write follows, a refusal puts it back and says
 *   why. The core persists `lan.*` in `nz-cache`'s `kv`, so what the phone
 *   stores is what every later screen reads.
 * - **The ceiling is the settings', not the UI's**: `toggleTolerated` never
 *   removes the last rung (the note: « at least one »), because an empty list
 *   means "never take anything from a peer".
 * - **The read is one clone of memory** (`snapshot()`, 2.3 µs): a change pushes a
 *   version and the model re-reads; nothing polls, nothing waits on the network
 *   to paint (rule 3).
 * - **A refusal is a cause, never a count** (rule 2): the server's own French
 *   sentence plus « Réessayer », on the row that failed.
 * - **The hotel line is an event, not a spinner** (rule 3): 10 s in `Searching`
 *   with another enrolled device and no peer shows [NO_PEER_HINT]; a peer
 *   arriving cancels it. The delay is a parameter, so the test drives it on the
 *   JVM's virtual clock and no wall clock is ever read.
 */
class LanModel(
    private val port: LanPort,
    private val scope: CoroutineScope,
    private val playlists: LanPlaylistSource,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = {},
    private val hintAfterMs: Long = NO_PEER_HINT_AFTER_MS,
) {
    data class State(
        /** The node, cloned from memory; `null` before the first read. */
        val snapshot: LanSnapshotFfi? = null,
        /** This device's settings (the stored ones answer before the node exists). */
        val settings: LanSettingsFfi? = null,
        val devices: ScreenState<List<LanDeviceFfi>> = ScreenState.Loading,
        val friends: ScreenState<LanFriendsFfi> = ScreenState.Loading,
        /** The key of the last write still on its way. */
        val busy: String? = null,
        /** A refusal's cause, with its retry, on the row that failed. */
        val notice: String? = null,
        /** The advanced port field, while the person types. */
        val portDraft: String = "",
        /** The 10 s « aucun appareil » line (rule 3). */
        val showNoPeerHint: Boolean = false,
        /** The friend whose playlist scope is open (a picker, not a route). */
        val pickerFor: String? = null,
        val playlistChoices: List<LanPlaylistFfi> = emptyList(),
        /** The administrator's « Serveur » card; `null` for everybody else. */
        val server: ScreenState<LanServerFfi>? = null,
        /** The lifetime field, while the administrator types. */
        val daysDraft: String = "",
        val daysError: String? = null,
        /** « Renouveler la clé » asked for its second tap. */
        val confirmingRenew: Boolean = false,
        val rotating: Boolean = false,
        /** A server write's cause, with the same write again. */
        val serverError: String? = null,
        val serverAgain: (() -> Unit)? = null,
    ) {
        /** My devices, as the note's screen wants them ("what a person owns"). */
        val devicesSeen: List<LanDeviceFfi>
            get() = (devices as? ScreenState.Ready)?.data.orEmpty()

        /** The other enrolled devices: the ones a `Searching` state is waiting for. */
        val hasOtherDevice: Boolean
            get() = devicesSeen.any { !it.current && it.revoked == null }

        /** Whether the node is off, so the page says so and the lists rest. */
        val off: Boolean
            get() = settings?.enabled == false || snapshot?.state == LanStateFfi.Off

        val unsupported: Boolean
            get() = snapshot?.state == LanStateFfi.Unsupported
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var subscribed = false
    private var hintJob: Job? = null

    /** Whose lists the state holds ([LanPort.account]). */
    private var account: String? = null

    /** One row's writes leave in the order they were made: the last tap is the last word. */
    private val lanes = HashMap<String, Mutex>()

    /** How many writes each row was given, to know its last one. */
    private val rowWrites = HashMap<String, Int>()

    /** How many writes were made, and how many are not answered yet. */
    private var edits = 0
    private val pending = MutableStateFlow(0)

    /** The rows as the server has them, for each row with a write on its way. */
    private val confirmed = HashMap<String, () -> Unit>()

    /** The « Serveur » card as the server last answered it. */
    private var serverSaved: LanServerFfi? = null

    /**
     * Reads what is already in memory, then starts the node in the background.
     *
     * The node's start is a server probe on the core's runtime (LN13 made it
     * async for exactly this: no blocking request on the main thread), so the
     * screen paints from the settings and the snapshot at once and the probe
     * lands later, on a change.
     */
    fun start() {
        // This model lives as long as the process: the next account starts blank.
        val who = person()
        if (who != account) {
            account = who
            hintJob?.cancel()
            hintJob = null
            confirmed.clear()
            serverSaved = null
            _state.value = State()
        }
        val settings = runCatching { port.settings() }.getOrNull()
        _state.update {
            it.copy(
                snapshot = runCatching { port.snapshot() }.getOrNull(),
                settings = settings,
                portDraft = settings?.port?.toString().orEmpty(),
            )
        }
        if (!subscribed) {
            subscribed = true
            runCatching { port.subscribe(LanFeed.listener) }
            scope.launch {
                LanFeed.version.collect { publish() }
            }
        }
        // Every visit reads the lists again: a friend may have been added on the
        // web, a device revoked. What is drawn stays until the answer.
        refresh()
        if (port.isAdmin()) loadServer() else _state.update { it.copy(server = null) }
        scope.launch {
            runCatching { port.start() }
            publish()
        }
    }

    // -- the administrator's « Serveur » card (`LanSettings.svelte`) ---------

    /** Its own card: a refusal there never blanks the lists, which are everybody's. */
    fun loadServer() {
        _state.update {
            it.copy(server = it.server as? ScreenState.Ready ?: ScreenState.Loading, serverError = null, serverAgain = null)
        }
        val who = account
        scope.launch {
            val result: ScreenState<LanServerFfi> = try {
                val got = settledRead { port.serverSettings() }
                if (who != account) return@launch
                serverSaved = got
                _state.update { it.copy(daysDraft = got.credentialDays.toString()) }
                ScreenState.Ready(got)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (who != account) return@launch
                ScreenState.Failed(NzErrors.text(e)) { loadServer() }
            }
            _state.update { it.copy(server = result) }
        }
    }

    /**
     * A server write: the card is painted already, the requests leave one after
     * the other, and only the LAST one's answer (or refusal) paints it again.
     */
    private fun writeServer(again: () -> Unit, block: suspend () -> LanServerFfi) {
        send(
            key = "server",
            block = {
                val saved = block()
                serverSaved = saved.copy(key = saved.key ?: serverSaved?.key)
            },
            landed = { last ->
                val saved = serverSaved
                if (last && saved != null) {
                    _state.update { it.copy(server = ScreenState.Ready(saved), daysDraft = saved.credentialDays.toString()) }
                }
            },
            refused = { cause, last ->
                val saved = serverSaved
                if (last && saved != null) {
                    _state.update {
                        it.copy(
                            server = ScreenState.Ready(saved),
                            daysDraft = saved.credentialDays.toString(),
                            serverError = cause,
                            serverAgain = again,
                        )
                    }
                }
            },
        )
    }

    private fun serverNow(): LanServerFfi? = (_state.value.server as? ScreenState.Ready)?.data

    /** The switch moves at once; a refusal puts it back with its cause. */
    fun toggleServer() {
        val before = serverNow() ?: return
        setServer(!before.enabled)
    }

    private fun setServer(on: Boolean) {
        val before = serverNow() ?: return
        _state.update { it.copy(server = ScreenState.Ready(before.copy(enabled = on)), serverError = null, serverAgain = null) }
        writeServer(again = { setServer(on) }) { port.setServerEnabled(on) }
    }

    fun setDaysDraft(text: String) {
        _state.update { it.copy(daysDraft = text.filter(Char::isDigit).take(3), daysError = null) }
    }

    /** `saveDays`: 7–90 or the field says so (0 request); the same value sends nothing. */
    fun saveDays() {
        val before = serverNow() ?: return
        val value = _state.value.daysDraft.toIntOrNull()
        if (value == null || value !in DAYS_MIN..DAYS_MAX) {
            _state.update { it.copy(daysError = "Entre $DAYS_MIN et $DAYS_MAX jours.") }
            return
        }
        if (value == before.credentialDays.toInt()) return
        setDays(value)
    }

    private fun setDays(value: Int) {
        val before = serverNow() ?: return
        _state.update {
            it.copy(
                server = ScreenState.Ready(before.copy(credentialDays = value.toUInt())),
                daysError = null,
                serverError = null,
                serverAgain = null,
            )
        }
        writeServer(again = { setDays(value) }) { port.setCredentialDays(value) }
    }

    fun askRenew(on: Boolean) {
        _state.update { it.copy(confirmingRenew = on) }
    }

    /** One POST, never twice at once; the new key's label stays on the card. */
    fun renewKey() {
        if (_state.value.rotating) return
        _state.update { it.copy(rotating = true, confirmingRenew = false, serverError = null, serverAgain = null) }
        writeServer(again = ::renewKey) {
            try {
                port.rotateKey()
            } finally {
                _state.update { it.copy(rotating = false) }
            }
        }
    }

    /** Reads the account's devices and friends again (the section's « Réessayer »). */
    fun refresh() {
        scope.launch { loadDevices() }
        scope.launch { loadFriends() }
    }

    private fun publish() {
        val snapshot = runCatching { port.snapshot() }.getOrNull() ?: return
        _state.update { it.copy(snapshot = snapshot) }
        choreographHint(snapshot)
    }

    private suspend fun loadDevices() = load(
        now = { it.devices },
        read = { port.devices() },
        draw = { state, devices -> state.copy(devices = devices) },
    ).also { _state.value.snapshot?.let(::choreographHint) }

    private suspend fun loadFriends() = load(
        now = { it.friends },
        read = { port.friends() },
        draw = { state, friends -> state.copy(friends = friends) },
    )

    /** One of the account's two lists; the one drawn stays until the answer. */
    private suspend fun <T> load(
        now: (State) -> ScreenState<T>,
        read: suspend () -> T,
        draw: (State, ScreenState<T>) -> State,
    ) {
        val who = account
        _state.update { draw(it, now(it) as? ScreenState.Ready ?: ScreenState.Loading) }
        val result: ScreenState<T> = try {
            ScreenState.Ready(settledRead(read))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            ScreenState.Failed(NzErrors.text(e)) { refresh() }
        }
        if (who == account) _state.update { draw(it, result) }
    }

    /**
     * A read the person's writes do not outrun: an answer made before one of them
     * would paint the old row again, so it is asked once more after the last.
     */
    private suspend fun <T> settledRead(read: suspend () -> T): T {
        while (true) {
            val seen = edits
            val busy = pending.value > 0
            val answer = withContext(io) { read() }
            if (!busy && seen == edits) return answer
            pending.first { it == 0 }
        }
    }

    // -- the two switches, and the tolerated rungs --------------------------

    /** « Échanger avec mes appareils à proximité » (`lan.enabled`). */
    fun setEnabled(on: Boolean) {
        write(current().copy(enabled = on))
        if (on) scope.launch { runCatching { port.start() }; publish() }
        else publish()
    }

    /** « Partager mes sons » (`lan.serve`). */
    fun setServe(on: Boolean) = write(current().copy(serve = on))

    /** One tolerated rung; the last one cannot be removed (`lan.tolerated`). */
    fun toggleTolerated(id: String) {
        val now = current()
        write(now.copy(tolerated = toggleTolerated(now.tolerated, id)))
    }

    /** The advanced port field: `0` = any, anything else must be a port. */
    fun setPortDraft(text: String) {
        _state.update { it.copy(portDraft = text.filter { ch -> ch.isDigit() }.take(5)) }
    }

    /** Commits the port; an empty or out-of-range field keeps the previous value. */
    fun commitPort() {
        val parsed = parsePort(_state.value.portDraft) ?: run {
            _state.update { it.copy(portDraft = current().port.toString()) }
            return
        }
        write(current().copy(port = parsed.toUShort()))
    }

    private fun current(): LanSettingsFfi = _state.value.settings ?: port.settings()

    /** Optimistic settings write: the state moves, then the core persists it. */
    private fun write(next: LanSettingsFfi) {
        _state.update { it.copy(settings = next) }
        runCatching { port.setSettings(next) }
            .onFailure { failure ->
                val previous = currentOrNull()
                val cause = NzErrors.text(failure)
                _state.update { it.copy(settings = previous, notice = cause) }
                toast(cause)
            }
    }

    private fun currentOrNull(): LanSettingsFfi? = runCatching { port.settings() }.getOrNull()

    // -- my devices ---------------------------------------------------------

    /** Renames one of my devices; the row moves first, a refusal puts it back. */
    fun renameDevice(id: String, name: String) {
        // `LanSettings.svelte#saveName`: the trimmed name, cut at `NAME_MAX`
        // (a longer one used to be dropped in silence), and nothing sent when
        // it did not change.
        val trimmed = name.trim().take(DEVICE_NAME_MAX)
        if (trimmed.isEmpty()) return
        val before = _state.value.devicesSeen
        if (before.firstOrNull { it.id == id }?.name == trimmed) return
        keepDevice(id)
        optimisticDevices(before.map { if (it.id == id) it.copy(name = trimmed) else it })
        mutate("device:$id") {
            port.rename(id, trimmed)
        }
    }

    /** « Révoquer »: the row leaves at once; every peer refuses it at its next sync. */
    fun revokeDevice(id: String) {
        keepDevice(id)
        optimisticDevices(_state.value.devicesSeen.filterNot { it.id == id })
        mutate("device:$id") {
            port.revoke(id)
        }
    }

    /** What a refusal puts back: this device's row, whatever the others became. */
    private fun keepDevice(id: String) {
        val rows = _state.value.devicesSeen
        val at = rows.indexOfFirst { it.id == id }
        val row = rows.getOrNull(at) ?: return
        confirmed.getOrPut("device:$id") {
            { optimisticDevices(_state.value.devicesSeen.withRow(row, at) { it.id == id }) }
        }
    }

    private fun optimisticDevices(rows: List<LanDeviceFfi>) {
        _state.update { it.copy(devices = ScreenState.Ready(rows)) }
    }

    // -- trusted friends ----------------------------------------------------

    fun addFriend(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        // The same name twice is one friend; nothing was painted for it.
        val key = "add:$trimmed"
        if (_state.value.busy == key) return
        mutate(key, landed = { scope.launch { loadFriends() } }) { port.addFriend(trimmed) }
    }

    fun openPicker(userId: String) {
        _state.update { it.copy(pickerFor = userId) }
        _state.update { it.copy(playlistChoices = playlists.cached()) }
        scope.launch {
            val fresh = runCatching { withContext(io) { playlists.fresh() } }.getOrNull()
            if (fresh != null) _state.update { it.copy(playlistChoices = fresh) }
        }
    }

    fun closePicker() {
        _state.update { it.copy(pickerFor = null) }
    }

    /** « Tout partager » for one friend; off keeps only the picked playlists. */
    fun setFriendAll(userId: String, all: Boolean) {
        friendOf(userId) ?: return
        keepFriend(userId)
        val rows = friendsRows()
        optimisticFriends(
            rows.map {
                if (it.userId == userId) it.copy(all = all, playlists = if (all) emptyList() else it.playlists) else it
            },
        )
        mutate("friend:$userId") {
            // `{"all": …}` alone, as the web sends it: the server drops the
            // playlists itself when « Tout partager » is on.
            port.setFriendScope(userId, all, null)
        }
    }

    /** One playlist in a friend's scope (only when « Tout partager » is off). */
    fun toggleFriendPlaylist(userId: String, playlistId: String) {
        val rows = friendsRows()
        val friend = rows.firstOrNull { it.userId == userId } ?: return
        val next = if (friend.playlists.any { it.id == playlistId }) {
            friend.playlists.filterNot { it.id == playlistId }
        } else {
            val title = _state.value.playlistChoices.firstOrNull { it.id == playlistId }?.title ?: playlistId
            friend.playlists + LanPlaylistFfi(id = playlistId, title = title)
        }
        val updated = friend.copy(all = false, playlists = next)
        keepFriend(userId)
        optimisticFriends(rows.map { if (it.userId == userId) updated else it })
        mutate("friend:$userId") {
            port.setFriendScope(userId, null, next.map(LanPlaylistFfi::id))
        }
    }

    /** « Retirer »: the friend leaves both lists at once. */
    fun removeFriend(userId: String) {
        friendOf(userId) ?: return
        keepFriend(userId)
        optimisticFriends(friendsRows().filterNot { it.userId == userId }, trustedBy = trustedByRows().filterNot { it.userId == userId })
        mutate("friend:$userId") {
            port.removeFriend(userId)
        }
    }

    /** What a refusal puts back: this friend's rows, in both lists. */
    private fun keepFriend(userId: String) {
        val shares = friendsRows()
        val trusted = trustedByRows()
        val shareAt = shares.indexOfFirst { it.userId == userId }
        val trustedAt = trusted.indexOfFirst { it.userId == userId }
        confirmed.getOrPut("friend:$userId") {
            {
                optimisticFriends(
                    friendsRows().withRow(shares.getOrNull(shareAt), shareAt) { it.userId == userId },
                    trustedByRows().withRow(trusted.getOrNull(trustedAt), trustedAt) { it.userId == userId },
                )
            }
        }
    }

    private fun friendOf(userId: String): LanFriendFfi? =
        friendsRows().firstOrNull { it.userId == userId }
            ?: trustedByRows().firstOrNull { it.userId == userId }

    private fun friendsRows(): List<LanFriendFfi> =
        (_state.value.friends as? ScreenState.Ready)?.data?.sharesTo.orEmpty()

    private fun trustedByRows(): List<LanFriendFfi> =
        (_state.value.friends as? ScreenState.Ready)?.data?.trustedBy.orEmpty()

    private fun optimisticFriends(sharesTo: List<LanFriendFfi>, trustedBy: List<LanFriendFfi> = trustedByRows()) {
        _state.update {
            it.copy(friends = ScreenState.Ready(LanFriendsFfi(sharesTo = sharesTo, trustedBy = trustedBy)))
        }
    }

    // -- the writes ---------------------------------------------------------

    /**
     * One row's write: already painted by the caller, sent behind the ones made
     * before it and never dropped (a switch drawn « off » while the server keeps
     * sharing is the worst thing this page can do). A refusal puts back the row
     * the server has, unless a later write of the same row is still to come.
     * Nothing retries by itself (`docs/agents/mobile.md`).
     */
    private fun mutate(key: String, landed: () -> Unit = {}, block: suspend () -> Unit) {
        _state.update { it.copy(busy = key, notice = null) }
        send(
            key = key,
            block = block,
            landed = { last ->
                // The server now holds this write: a later refusal cannot go back
                // past it, so the row is read again instead.
                if (last) confirmed.remove(key) else confirmed[key] = { refresh() }
                landed()
            },
            refused = { cause, last ->
                if (last) confirmed.remove(key)?.invoke()
                _state.update { it.copy(notice = cause) }
                toast(cause)
            },
        )
    }

    /** [landed] and [refused] hear whether no other write of [key] followed this one. */
    private fun send(
        key: String,
        block: suspend () -> Unit,
        landed: (Boolean) -> Unit,
        refused: (String, Boolean) -> Unit,
    ) {
        val who = account
        val mine = (rowWrites[key] ?: 0) + 1
        rowWrites[key] = mine
        edits += 1
        pending.update { it + 1 }
        scope.launch {
            try {
                lanes.getOrPut(key, ::Mutex).withLock {
                    // Queued by somebody who left: never sent as the next account.
                    if (who != person()) return@withLock
                    try {
                        withContext(io) { block() }
                        if (who == account) landed(rowWrites[key] == mine)
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        if (who == account) refused(NzErrors.text(e), rowWrites[key] == mine)
                    }
                }
            } finally {
                pending.update { it - 1 }
                if (pending.value == 0) _state.update { it.copy(busy = null) }
            }
        }
    }

    private fun person(): String? = runCatching { port.account() }.getOrNull()

    // -- the hotel line ----------------------------------------------------

    /**
     * Shows [NO_PEER_HINT] after [hintAfterMs] in `Searching` with another
     * enrolled device and no peer — and takes it back as soon as a peer answers
     * or the node stops looking. A job, not a timer: the test drives it on
     * `runTest`'s virtual clock, and the person never sees a spinner.
     */
    private fun choreographHint(snapshot: LanSnapshotFfi) {
        val waiting = snapshot.peers.isEmpty() &&
            snapshot.state == LanStateFfi.Searching &&
            _state.value.settings?.enabled != false &&
            _state.value.hasOtherDevice
        if (!waiting) {
            hintJob?.cancel()
            hintJob = null
            if (_state.value.showNoPeerHint) _state.update { it.copy(showNoPeerHint = false) }
            return
        }
        if (hintJob != null) return
        hintJob = scope.launch {
            delay(hintAfterMs)
            _state.update { it.copy(showNoPeerHint = true) }
        }
    }

    /** Clears the refusal line (the row's own dismiss). */
    fun dismissNotice() {
        _state.update { it.copy(notice = null) }
    }
}

/** The list with [row] back at [at] in place of what [same] finds; `null` takes it out. */
private fun <T> List<T>.withRow(row: T?, at: Int, same: (T) -> Boolean): List<T> {
    val here = indexOfFirst(same)
    val rest = filterNot(same)
    if (row == null) return rest
    val place = (if (here >= 0) here else at).coerceIn(0, rest.size)
    return rest.take(place) + row + rest.drop(place)
}
