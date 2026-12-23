package fr.neezer.mobile.bridge

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch

/**
 * Where a WRITE runs: a scope that outlives the screen or sheet that asked.
 *
 * A write launched on a screen's `rememberCoroutineScope()` died with it: a
 * card menu closes before its « Télécharger » runs, a playlist page is left
 * 400 ms after a removal, a « Je n'aime pas » toast's « Annuler » runs on a
 * dead scope — the call was cancelled mid-flight, often AFTER the core had
 * changed its local copy, so the next visit painted a state the server never
 * got (audit 2026-12-03: « des soucis de mise à jour de l'UI »).
 *
 * Main.immediate, like `OfflineHost.model()`: a write's optimistic state
 * lands in the frame of the tap; the call itself still goes through
 * `withContext(io)` (UniFFI polls an async call on the calling thread).
 * A test passes its own scope where a model takes one.
 *
 * It does not outlive the ACCOUNT: once the person who asked is gone, what is
 * left of it (a long deletion, an upload, an archive) stops, and nothing of it
 * is sent, shown or said under the next one's name.
 */
object NzWrites {
    /** The scope a write that must finish runs on, for as long as its account is signed in. */
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /**
     * What belongs to nobody (a listener of the core's events) or changes the
     * account itself (a borrowed session handed back): no account ends it.
     */
    val process: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var person: String? = null

    /** The session names [next], or nobody. Signing in ends nothing: only leaving does. */
    @Synchronized
    fun accountIs(next: String?) {
        val left = person != null && person != next
        person = next
        if (left) scope.coroutineContext.cancelChildren()
    }

    /** Runs [block] on [scope]: it finishes even if the asking screen is gone. */
    fun launch(block: suspend CoroutineScope.() -> Unit): Job = scope.launch(block = block)
}
