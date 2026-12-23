package fr.neezer.mobile.bridge

import uniffi.nz_ffi.TrackRow

/**
 * The remote-control loan as the REST of the app sees it: whose player this
 * phone is driving, and the one door that puts titles in that player's queue.
 *
 * The loan is a screen (MB19: the phone keeps its own queue, never a rebound
 * player), but what a person browses on the phone — a search hit, an album — is
 * what they want to put on next at the owner's: the SPA's controller sends its
 * « Lire ensuite » to the owner (`commands.js#commandFor`). The track menu reads
 * [owner] to offer « Lire ensuite sur le lecteur de … » and calls [send]; the
 * remote lot sets both while a loan is live and clears them when it ends. It
 * lives here because the track menu and the remote lot must not depend on each
 * other.
 */
object NzLoan {
    /** The owner of the player this phone drives, or `null` outside a loan. */
    @Volatile
    var owner: String? = null
        private set

    @Volatile
    private var sender: ((List<TrackRow>, Boolean) -> Unit)? = null

    /** The loan started: its owner, and how to fill that owner's queue. */
    fun open(owner: String, send: (tracks: List<TrackRow>, next: Boolean) -> Unit) {
        this.owner = owner.trim().ifEmpty { null }
        sender = send
    }

    /** The loan ended (left, cut, expired). */
    fun close() {
        owner = null
        sender = null
    }

    /** What the account's device driven from here (« Appareils ») plays. */
    data class Driven(
        /** The current row's queue key, `null` when it has nothing. */
        val key: String? = null,
        val playing: Boolean = false,
        val contextKind: String? = null,
        val contextId: String? = null,
    )

    /**
     * The player every command of the app reaches while another device is driven,
     * `null` when that is this phone's own. A button that decides on what plays
     * (« Lire » or « Pause », seek or start) decides on THIS one: this phone's
     * queue waits, paused, and its list may well be the page's.
     */
    @Volatile
    var driven: Driven? = null
        private set

    private val watchers = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** Runs [changed] each time [driven] moves, for the life of the process. */
    fun onDriven(changed: () -> Unit) {
        watchers += changed
    }

    /** Another device is driven from now on, or no longer. */
    fun drive(on: Boolean) = move(if (on) driven ?: Driven() else null)

    /** What it plays, as last read; nothing once it is no longer driven. */
    fun hear(now: Driven) {
        if (driven != null) move(now)
    }

    private fun move(next: Driven?) {
        if (next == driven) return
        driven = next
        watchers.forEach { it() }
    }

    /** The queue key a command would act on: the driven player's, else [own]. */
    fun playingKey(own: String?): String? = driven.let { if (it == null) own else it.key }

    /** Titles for the owner's queue: right after the playing one when [next]. */
    fun send(tracks: List<TrackRow>, next: Boolean): Boolean {
        val door = sender ?: return false
        door(tracks, next)
        return true
    }
}
