package fr.neezer.mobile.feature.party

import fr.neezer.mobile.bridge.NzErrors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import uniffi.nz_ffi.PartyPhase
import uniffi.nz_ffi.PartyRole
import uniffi.nz_ffi.PartyStateData

/** What handing the link out needs from the platform (the SPA's `share`/`copy`). */
interface PartyShare {
    /** Copies `text`; answers `false` when the platform refused. */
    fun copy(text: String): Boolean

    /**
     * The system share sheet, if there is one. Answers `false` when the app must
     * fall back to [copy] (no share sheet, or the person cancelled).
     */
    fun share(title: String, text: String, url: String): Boolean
}

/**
 * The HOST's side of the listen party (lot MB20): `components/PartySheet.svelte`
 * ported — start it, hand the link out (a QR and the share sheet), see who is
 * listening and how well they are locked, end it.
 *
 * Three rules it keeps, all the SPA's:
 *
 * - **Every click answers at once.** Starting shows « Démarrage… » in the same
 *   frame, ending flips to its armed sentence, and the state the sheet draws is
 *   whatever Rust pushed last (`PartyListener`), so a change never waits for a
 *   poll.
 * - **A failure is a sentence with its cause.** « Impossible de démarrer la
 *   soirée » plus `nz_error_text` (rule 3) — never a spinner and never a code.
 * - **The party outlives the sheet.** Closing it changes nothing; the loops are
 *   Rust's and the server keeps the link. Re-opening reads the state, which is
 *   what makes a party started on another screen show up here too.
 */
class PartyModel(
    private val service: PartyService,
    private val scope: CoroutineScope,
    private val share: PartyShare,
    /** The SPA's debounce for the *Décalage* chip; a test passes 0. */
    private val trimDebounceMs: Long = 350,
    /**
     * The French sentence for a failure: `NzErrors.text` in the app, which is
     * `nz_error_text` over JNI — a JVM test passes its own, because the native
     * library is not loaded there (MB13's rule for a testable model).
     */
    private val errorText: (Throwable) -> String = { NzErrors.text(it) },
    /** Where a write runs: it must end even if the screen is gone (the app passes `NzWrites.scope`). */
    private val writes: CoroutineScope = scope,
) {
    data class State(
        val open: Boolean = false,
        /** The party as Rust paints it; `null` before the first push. */
        val data: PartyStateData? = null,
        /** The server has no party routes (rule 7): the door is hidden. */
        val unsupported: Boolean = false,
        val busy: Boolean = false,
        /** « Terminer » asked once: the second press really ends it. */
        val confirmEnd: Boolean = false,
        /** A one-line message to toast, consumed by the screen. */
        val message: String? = null,
        /** A party exists on this device (hosted or joined). */
        val hosting: Boolean = false,
    ) {
        /** Whether the sheet shows the live side instead of its intro. */
        val live: Boolean get() = hosting
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** The last trim a run of taps asked for, applied once they stop. */
    private var trimJob: Job? = null
    @Volatile
    private var trimDraft: Int = 0

    /** This model's one listener in Rust, removed by [dispose]. */
    private var subscription: PartySubscription? = null

    /**
     * The door is drawn. Three things, none of them a storm (rule 3):
     *
     * - the door's own question (rule 7): one `OPTIONS`, answered once per
     *   process by the service, and a DOUBT never hides the door;
     * - the party as Rust holds it RIGHT NOW (an in-memory read, no request) and
     *   this model's listener, so a party started from another screen — or by
     *   the resume below — tints the door without the sheet being opened;
     * - the party this device was hosting before the app was killed, asked at
     *   most once per PROCESS (`resumeAtLaunch`, the SPA's `maybeResumeHosting`:
     *   one request, and only for somebody who hosted before).
     */
    fun probe() {
        subscribe()
        push(service.state())
        scope.launch { refreshSupport() }
        scope.launch {
            val resumed = try {
                service.resumeAtLaunch()
            } catch (_: Exception) {
                null
            }
            if (resumed != null) push(service.state())
        }
    }

    /**
     * The door left the composition: its listener leaves Rust with it (audit
     * finding 16 — it used to stay registered, holding this model, for the life
     * of the process). A later [probe] or [open] subscribes again.
     */
    fun dispose() {
        subscription?.close()
        subscription = null
        trimJob?.cancel()
    }

    /** The sheet was opened: the door's tap. */
    fun open() {
        _state.update { it.copy(open = true, message = null) }
        subscribe()
        scope.launch { refreshSupport() }
        scope.launch { refresh() }
    }

    fun close() {
        _state.update { it.copy(open = false, confirmEnd = false) }
        trimJob?.cancel()
        // A draft that never landed is not a setting: apply it now, so the chip's
        // number and the device agree when the sheet closes.
        if (trimDraft != 0) {
            service.setTrim(service.prefs().trimMs + trimDraft.toDouble())
            trimDraft = 0
        }
    }

    /** `startParty()`: one request, and the first line goes out with it. */
    fun start() {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, message = null) }
        writes.launch {
            try {
                service.host()
                val now = service.state()
                push(now)
                _state.update {
                    it.copy(
                        busy = false,
                        hosting = true,
                        data = now,
                        confirmEnd = false,
                    )
                }
            } catch (error: Exception) {
                _state.update {
                    it.copy(
                        busy = false,
                        message = PartyCopy.START_FAILED + " · " + errorText(error),
                    )
                }
            }
        }
    }

    /** `endParty()`: the first press arms, the second ends it. */
    fun end() {
        if (_state.value.busy) return
        if (!_state.value.confirmEnd) {
            _state.update { it.copy(confirmEnd = true) }
            return
        }
        _state.update { it.copy(busy = true) }
        writes.launch {
            try {
                service.leave()
                val now = service.state()
                _state.update {
                    it.copy(
                        busy = false,
                        confirmEnd = false,
                        hosting = false,
                        data = now,
                        message = PartyCopy.ENDED,
                        open = false,
                    )
                }
            } catch (error: Exception) {
                _state.update {
                    it.copy(
                        busy = false,
                        confirmEnd = false,
                        message = errorText(error),
                    )
                }
            }
        }
    }

    fun dismissConfirm() {
        if (_state.value.confirmEnd) _state.update { it.copy(confirmEnd = false) }
    }

    fun copyLink() {
        val link = _state.value.data?.link.orEmpty()
        if (link.isEmpty()) return
        val copied = share.copy(link)
        _state.update {
            it.copy(
                message = if (copied) PartyCopy.COPIED else PartyCopy.COPY_FAILED,
            )
        }
    }

    fun shareLink() {
        val link = _state.value.data?.link.orEmpty()
        if (link.isEmpty()) return
        if (!share.share(PartyCopy.INVITE_TITLE, PartyCopy.INVITE_TEXT, link)) copyLink()
    }

    fun consumeMessage() {
        if (_state.value.message != null) _state.update { it.copy(message = null) }
    }

    /**
     * The *Décalage* chip: `deltaMs` is added to the draft, which is applied
     * `trimDebounceMs` after the LAST tap — a run of taps is one re-alignment
     * (`Party.svelte#nudge`), not ten.
     */
    fun nudge(deltaMs: Int) {
        val base = service.prefs().trimMs.toInt() + trimDraft
        trimDraft = (base + deltaMs).coerceIn(-500, 1000) - service.prefs().trimMs.toInt()
        push(service.state())
        trimJob?.cancel()
        trimJob = scope.launch {
            if (trimDebounceMs > 0) delay(trimDebounceMs)
            val target = service.prefs().trimMs + trimDraft.toDouble()
            service.setTrim(target)
            trimDraft = 0
            push(service.state())
        }
    }

    /** The trim the chip prints: what the device has, plus an unlanded draft. */
    fun trimShown(): Int = service.prefs().trimMs.toInt() + trimDraft

    private suspend fun refreshSupport() {
        val supported = try {
            service.supported()
        } catch (_: Exception) {
            null
        }
        // A DOUBT never hides the door: only a server that really said "no".
        if (supported == false) {
            _state.update { it.copy(unsupported = true, open = false) }
        }
    }

    /** Re-open a party this device was hosting before the app was killed. */
    private suspend fun refresh() {
        val resumed = try {
            service.resume()
        } catch (_: Exception) {
            null
        }
        val now = service.state()
        push(now)
        if (resumed != null) {
            _state.update { it.copy(hosting = true, data = now) }
        }
    }

    private fun subscribe() {
        if (subscription != null) return
        subscription = service.subscribe { data -> push(data) }
    }

    /**
     * One state, from Rust's thread (a push) or from Main (a read). Written with
     * `update` — a compare-and-set — because the two race: a push that read the
     * state before a tap wrote `busy`/`confirmEnd` and wrote after it used to
     * put the tap's fields back (a lost update; audit finding 16).
     */
    private fun push(data: PartyStateData) {
        val hosting = data.role is PartyRole.Host
        val ended = data.phase == PartyPhase.ENDED || data.phase == PartyPhase.IDLE
        _state.update {
            it.copy(
                data = data,
                hosting = hosting && !ended,
            )
        }
    }
}
