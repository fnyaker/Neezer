package fr.neezer.mobile.feature.audiofx

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import fr.neezer.mobile.designsystem.NzToasts
import uniffi.nz_ffi.FxMeterFrame
import uniffi.nz_ffi.FxPreset
import uniffi.nz_ffi.FxState

/**
 * The effects card's state machine: one record of what to draw, the person's
 * controls, and the meter's lifetime.
 *
 * **Every control is optimistic and answered by the store.** The card does not
 * wait for anything: `fn setBand` writes the value through the player (which
 * applies it to the engine's atomics at once, so the sound changes in the next
 * buffer) and the state the call RETURNS is the state drawn. A failure is the
 * device's own (the core is gone): the value is put back and the toast says why.
 *
 * **The meter belongs to the card.** [openMeter] on the card's first composition,
 * [closeMeter] when it leaves: the Rust side starts a thread for it and stops AND
 * JOINS it on close, so a closed card takes no reading at all. The display's
 * frames ask for the readings ([meterFrame]); there is no timer on either side.
 */
internal class AudioFxModel(private val backend: AudioFxBackend) {
    /** The card's state, or `null` until the first read lands. */
    var state: FxState? by mutableStateOf(null)
        private set

    /** The bars, their peak marks and the limiter's lamp, drawn at every frame. */
    val gauge = FxGauge()

    @Volatile
    private var latest: FxMeterFrame? = null
    private var shownAt = 0L

    /**
     * The reading behind the figures: `null` while nothing has been measured. It
     * follows [latest] four times a second, what an eye can read.
     */
    var meter: FxMeterFrame? by mutableStateOf(null)
        private set

    /** The preset the person clicked, until the chain moves away from it. */
    var selected: String? by mutableStateOf(null)
        private set

    /** The naming field's text; `null` when the field is not open. */
    var draftName: String? by mutableStateOf(null)
        private set

    /** The cause of the last write the device refused, in French. */
    var failure: String? by mutableStateOf(null)
        private set

    /** A running write, for a control that must not be tapped twice. */
    var busy: Boolean by mutableStateOf(false)
        private set

    private var meterOpen = false

    private companion object {
        const val FIGURES_MS = 250L
        const val UNDO_MS = 8_000L
    }

    /**
     * The player's output volume and mute, as the card's « Volume » row shows
     * them (`AudioEffects.svelte`'s `volPct`): the same engine value the player
     * bar drives, read from its snapshot — no request.
     */
    var level: Float by mutableStateOf(1f)
        private set
    var muted: Boolean by mutableStateOf(false)
        private set

    private fun readVolume() {
        runCatching { backend.volume() to backend.isMuted() }
            .onSuccess { (read, mute) -> level = read; muted = mute }
    }

    /** The card appeared. Cheap and request-free: `kv` only. */
    fun start() {
        // Every visit: the volume may have moved on the player since the last one.
        readVolume()
        if (state != null) return
        runCatching { backend.state() }
            .onSuccess { state = it; failure = null }
            .onFailure { failure = it.message ?: it::class.java.simpleName }
    }

    /** The output changed (a headset in or out): read the card's state again. */
    fun reloadState() {
        runCatching { backend.state() }.onSuccess { state = it }
    }

    /** The card is on screen: the meter may run. */
    fun openMeter() {
        if (meterOpen) return
        meterOpen = true
        // A reading from a previous visit is not this visit's: the card waits for
        // its own first frame instead of painting a stale bar.
        meter = null
        latest = null
        gauge.clear()
        runCatching {
            backend.subscribeMeter(::onReading)
        }.onFailure { failure = it.message }
    }

    /** The card left: the meter is stopped AND joined on the Rust side. */
    fun closeMeter() {
        if (!meterOpen) return
        meterOpen = false
        runCatching { backend.unsubscribeMeter() }
        meter = null
        latest = null
        gauge.clear()
    }

    private fun onReading(frame: FxMeterFrame) {
        latest = frame
        val shown = meter
        val now = System.nanoTime() / 1_000_000
        val news = shown == null || shown.measured != frame.measured ||
            shown.available != frame.available || shown.risk != frame.risk || shown.gainDb != frame.gainDb
        if (news || now - shownAt >= FIGURES_MS) {
            shownAt = now
            meter = frame
        }
    }

    /** One frame of the display, at [now] ms: draw the last reading, ask for the next. */
    fun meterFrame(now: Long) {
        if (!meterOpen) return
        val frame = latest
        gauge.step(frame?.bands, frame?.reductionDb ?: 0.0, now)
        backend.requestMeter()
    }

    /** Whether the settings make the limiter work on this title: `none`, `possible`, `sure`. */
    val risk: String get() = meter?.risk ?: state?.risk ?: "none"

    /** What the « Gain » bar holds: the person's value, or the automatic one, which follows the title. */
    val gainDb: Float
        get() {
            val state = state ?: return 0f
            if (!state.gainAuto) return state.gainDb
            return (meter?.gainDb ?: state.gainShownDb).toFloat()
        }

    // -- the controls ---------------------------------------------------------

    /**
     * The slider: the knob moves at once, the engine follows (a local command,
     * no request). Setting a level is how a person unmutes — the engine's own
     * rule (`nz-player/src/state.rs#set_volume`) and the SPA's `setVolume`.
     */
    fun setVolume(target: Float) {
        val next = (Math.round(target.coerceIn(0f, 1f) * 100f) / 100f)
        if (next == this.level && !muted) return
        this.level = next
        muted = false
        runCatching {
            backend.setVolume(next)
            failure = null
        }.onFailure { error ->
            readVolume()
            val cause = error.message ?: error::class.java.simpleName
            // One toast per distinct cause: a drag raises dozens of refusals a
            // second, and each used to push the last one out.
            if (cause != failure) NzToasts.show(cause)
            failure = cause
        }
    }

    /** The button beside it: mute, or give the sound back at its level. */
    fun toggleMute() {
        muted = !muted
        runCatching {
            backend.toggleMute()
        }.onFailure { readVolume() }
    }

    fun setEqEnabled(on: Boolean) = write { backend.setEqEnabled(on) }

    fun setBand(index: Int, db: Float) = write { backend.setBand(index, db) }

    fun setBass(lift: Float) = write { backend.setBass(lift.coerceIn(0f, 1f)) }

    fun setGain(db: Float) = write { backend.setGain(db) }

    fun setGainAuto(on: Boolean) = write { backend.setGainAuto(on) }

    fun setNormalization(level: String) = write { backend.setNormalization(level) }

    fun setMono(mono: Boolean) = write { backend.setMono(mono) }

    fun setBalance(balance: Float) = write { backend.setBalance(balance.coerceIn(-1f, 1f)) }

    fun resetBalance() = write { backend.resetBalance() }

    fun setCrossfade(enabled: Boolean, seconds: Float) =
        write { backend.setCrossfade(enabled, seconds.coerceIn(0f, 12f)) }

    fun setSkipFade(enabled: Boolean, seconds: Float) =
        write { backend.setSkipFade(enabled, seconds.coerceIn(0f, 5f)) }

    fun setTrim(on: Boolean) = write { backend.setTrim(on) }

    /** Whole dB inside the web's −70…−25: the next title is measured at it. */
    fun setTrimDb(db: Float) = write {
        backend.setTrimDb(kotlin.math.round(db).coerceIn(FxCopy.TRIM_DB_MIN, FxCopy.TRIM_DB_MAX))
    }

    fun setOutput(mode: String) = write { backend.setOutput(mode) }

    /** The preset chip. A built-in replaces the curve; one of mine restores all. */
    fun usePreset(preset: FxPreset) {
        if (choosing) tried = true
        selected = preset.id
        write { backend.applyPreset(preset.id)?.let { it } ?: backend.state() }
    }

    /** The card's own selection, when the chain matches a preset. */
    fun selectedId(): String? = selected ?: state?.activePreset

    /** The sheet of every preset. */
    var choosing: Boolean by mutableStateOf(false)
        private set

    /** Something was tried in the sheet: « Revenir » can give the rest back. */
    var tried: Boolean by mutableStateOf(false)
        private set
    var sortByName: Boolean by mutableStateOf(false)
    private var before: Pair<FxState, String?>? = null

    fun openPresets() {
        before = state?.let { it to selected }
        tried = false
        draftName = null
        choosing = true
    }

    fun closePresets() {
        choosing = false
    }

    fun revertPreset() {
        val (was, picked) = before ?: return
        write { backend.revert(was) }
        selected = picked
        tried = false
    }

    fun renamePreset(preset: FxPreset, name: String) {
        if (name.isBlank() || name.trim() == preset.name) return
        presets { backend.renamePreset(preset.id, name) }
    }

    fun favouritePreset(preset: FxPreset) = presets { backend.favouritePreset(preset.id, !preset.fav) }

    fun copyPreset(preset: FxPreset) = presets { backend.copyPreset(preset.id) }

    /** A change of the list, which the account learns a moment later. */
    private fun presets(block: () -> FxState) {
        write(block)
        syncPresets(soon = true)
    }

    /** The account's presets: on opening the card, and after a change. */
    fun syncPresets(soon: Boolean = false) {
        runCatching {
            backend.syncPresets(soon) { synced ->
                if (synced.changed) reloadState()
                if (synced.refused > 0u) NzToasts.show(FxCopy.accountFull(synced.refused.toInt()))
            }
        }
    }

    fun openNaming() {
        draftName = ""
    }

    fun cancelNaming() {
        draftName = null
    }

    fun editName(text: String) {
        draftName = text.take(40)
    }

    /** « Enregistrer »: the whole chain, under the name in the field. */
    fun confirmSave() {
        val name = draftName?.trim().orEmpty()
        if (name.isEmpty()) return
        val saved = runCatching { backend.savePreset(name) }.getOrNull() ?: return
        draftName = null
        selected = saved.id
        state = runCatching { backend.state() }.getOrNull() ?: state
        NzToasts.show(FxCopy.saved(saved.name))
        syncPresets(soon = true)
    }

    fun updateSelected() {
        val id = selectedId() ?: return
        val updated = runCatching { backend.updatePreset(id) }.getOrNull() ?: return
        selected = updated.id
        state = runCatching { backend.state() }.getOrNull() ?: state
        NzToasts.show(FxCopy.updated(updated.name))
        syncPresets(soon = true)
    }

    fun deletePreset(preset: FxPreset) {
        val id = preset.id
        val removed = runCatching { backend.deletePreset(id) }.getOrDefault(false)
        if (!removed) return
        if (selected == id) selected = null
        state = runCatching { backend.state() }.getOrNull() ?: state
        syncPresets(soon = true)
        NzToasts.show(FxCopy.deleted(preset.name), FxCopy.CANCEL, UNDO_MS) {
            presets { backend.restorePreset() }
        }
    }

    /** « Réessayer maintenant » under a verdict. */
    fun retryNow() = write {
        backend.retryNow()
        backend.state()
    }

    fun forgetGlitch(key: String) = write {
        backend.forgetGlitch(key)
        backend.state()
    }

    /** One write, answered by the store. */
    private fun write(block: () -> FxState) {
        val before = state
        busy = true
        runCatching {
            val next = block()
            state = next
            failure = null
        }.onFailure { error ->
            state = before
            val cause = error.message ?: error::class.java.simpleName
            // One toast per distinct cause: a drag raises dozens of refusals a
            // second, and each used to push the last one out.
            if (cause != failure) NzToasts.show(cause)
            failure = cause
        }
        busy = false
    }
}
