package fr.neezer.mobile.feature.remote

import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.bridge.pollBeat
import fr.neezer.mobile.designsystem.NzToasts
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
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.RemoteDevice
import uniffi.nz_ffi.RemoteDevices
import uniffi.nz_ffi.RemoteScreen

/** « Appareils » and « Diffuser »: what the sheet asks of the core. */
interface DevicesService {
    suspend fun devices(): RemoteDevices

    suspend fun rename(name: String): String

    /** Takes control; with [bring], this phone's queue starts there. */
    suspend fun drive(device: String, name: String, bring: Boolean)

    suspend fun comeBack()

    suspend fun takeBack()

    suspend fun screens(): List<RemoteScreen>

    suspend fun screenCreate(code: String?): RemoteScreen

    suspend fun screenSet(id: String, name: String?, view: String?, quality: String?): RemoteScreen

    suspend fun screenCut(id: String)
}

/**
 * The players of the account and the screens it drives: `DevicesSheet.svelte`
 * and `ScreenSheet.svelte`, ported. Everything is read while the sheet is on
 * screen, and only then.
 */
class DevicesModel(
    private val service: DevicesService,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val writes: CoroutineScope = NzWrites.scope,
    private val toast: (String) -> Unit = { NzToasts.show(it) },
) {
    data class State(
        val name: String = "",
        val rows: List<RemoteDevice> = emptyList(),
        val loaded: Boolean = false,
        val failure: String? = null,
        /** The device being taken, by its id. */
        val going: String? = null,
        /** « Diffuser » is the page on screen. */
        val casting: Boolean = false,
        val screen: RemoteScreen? = null,
        val pairing: Boolean = false,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var reading: Job? = null

    /** Moves with every write: a read that left before it answers the past. */
    private var wrote = 0

    fun open() {
        _state.value = State()
        read(LIST_MS) { list() }
    }

    fun close() {
        reading?.cancel()
        reading = null
    }

    private fun read(every: Long, once: suspend () -> Unit) {
        reading?.cancel()
        reading = scope.launch {
            while (true) {
                try {
                    once()
                    _state.update { it.copy(failure = null) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // What is on screen stays: only an empty sheet says why.
                    if (!shows()) _state.update { it.copy(failure = NzErrors.text(e)) }
                }
                pollBeat(every)
            }
        }
    }

    private fun shows(): Boolean = _state.value.let { if (it.casting) it.screen != null else it.loaded }

    private suspend fun list() {
        val answer = withContext(io) { service.devices() }
        _state.update { it.copy(name = answer.name, rows = answer.rows, loaded = true) }
    }

    fun rename(name: String) {
        writes.launch {
            attempt("Nom non enregistré") {
                val kept = withContext(io) { service.rename(name) }
                _state.update { it.copy(name = kept) }
            }
        }
    }

    /** One tap: what that player plays is on screen. */
    fun drive(row: RemoteDevice, onDriving: () -> Unit) = go(row.device, row.name, false, onDriving)

    fun driveScreen(bring: Boolean, onDriving: () -> Unit) {
        val screen = _state.value.screen ?: return
        go(screen.device, screen.name, bring, onDriving)
    }

    private fun go(device: String, name: String, bring: Boolean, onDriving: () -> Unit) {
        if (_state.value.going != null) return
        _state.update { it.copy(going = device) }
        writes.launch {
            attempt("$name ne répond pas") {
                withContext(io) { service.drive(device, name, bring) }
                onDriving()
            }
            _state.update { it.copy(going = null) }
        }
    }

    fun comeBack() {
        writes.launch { attempt("Impossible de revenir") { withContext(io) { service.comeBack() } } }
    }

    // -- « Diffuser » -----------------------------------------------------------

    /** The screen `id`, or the next one: one made and never opened serves again. */
    fun cast(id: String? = null) {
        _state.update { it.copy(casting = true, screen = null, failure = null) }
        follow(id)
    }

    /** « Diffuser » on the television whose code came with a link. */
    fun castCode(code: String) {
        if (_state.value.pairing) return
        reading?.cancel()
        _state.update { it.copy(casting = true, screen = null, failure = null) }
        // No link is made meanwhile: the television's own is the one to show.
        pair(code) { linked -> if (_state.value.casting) if (linked) follow(null) else cast() }
    }

    private fun follow(id: String?) {
        read(SCREEN_MS) {
            val held = _state.value.screen
            val before = wrote
            val all = withContext(io) { service.screens() }
            val shown = when {
                held != null -> all.firstOrNull { it.id == held.id }
                id != null -> all.firstOrNull { it.id == id }
                else -> all.firstOrNull { !it.online && !it.loaded }
            }
            when {
                before != wrote -> Unit
                shown != null -> _state.update { it.copy(screen = shown) }
                held != null -> back() // cut from another device
                else -> {
                    val made = withContext(io) { service.screenCreate(null) }
                    _state.update { it.copy(screen = made) }
                }
            }
        }
    }

    fun back() {
        _state.update { it.copy(casting = false, screen = null, failure = null) }
        read(LIST_MS) { list() }
    }

    /** The code a television shows (`/tv`). */
    fun pair(code: String, then: (Boolean) -> Unit = {}) {
        val typed = code.filter { it.isLetterOrDigit() }.uppercase()
        if (typed.length != CODE || _state.value.pairing) return
        _state.update { it.copy(pairing = true) }
        writes.launch {
            var linked = false
            try {
                val before = _state.value.screen
                val made = withContext(io) { service.screenCreate(typed) }
                wrote += 1
                linked = true
                _state.update { it.copy(screen = made) }
                // The one made for the QR code was never opened: it goes.
                if (before != null && !before.online && !before.loaded) {
                    runCatching { withContext(io) { service.screenCut(before.id) } }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val status = (e as? NzException.Server)?.status?.toInt()
                toast(if (status == 404) "Code inconnu ou expiré" else NzErrors.text(e))
            } finally {
                _state.update { it.copy(pairing = false) }
            }
            then(linked)
        }
    }

    fun set(name: String? = null, view: String? = null, quality: String? = null) {
        val held = _state.value.screen ?: return
        wrote += 1
        _state.update {
            it.copy(
                screen = held.copy(
                    name = name ?: held.name,
                    view = view ?: held.view,
                    quality = quality ?: held.quality,
                ),
            )
        }
        writes.launch {
            val kept = attempt("Réglage non enregistré") {
                val now = withContext(io) { service.screenSet(held.id, name, view, quality) }
                _state.update { if (it.screen?.id == now.id) it.copy(screen = now) else it }
            }
            if (!kept) _state.update { if (it.screen?.id == held.id) it.copy(screen = held) else it }
        }
    }

    fun cut() {
        val held = _state.value.screen ?: return
        writes.launch {
            attempt("Diffusion non arrêtée") {
                withContext(io) { service.screenCut(held.id) }
                toast("Diffusion arrêtée sur ${held.name}")
                back()
            }
        }
    }

    private suspend fun attempt(failed: String, work: suspend () -> Unit): Boolean = try {
        work()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        toast("$failed : ${NzErrors.text(e)}")
        false
    }

    companion object {
        /** `DevicesSheet.svelte#EVERY` and `ScreenSheet.svelte#EVERY`. */
        const val LIST_MS = 3_000L
        const val SCREEN_MS = 2_000L

        /** The characters of the code a television shows. */
        const val CODE = 6
    }
}
