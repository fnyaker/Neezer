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

    /** Titles for the owner's queue: right after the playing one when [next]. */
    fun send(tracks: List<TrackRow>, next: Boolean): Boolean {
        val door = sender ?: return false
        door(tracks, next)
        return true
    }
}
