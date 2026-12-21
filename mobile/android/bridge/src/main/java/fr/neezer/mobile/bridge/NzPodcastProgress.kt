package fr.neezer.mobile.bridge

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import uniffi.nz_ffi.NzCore

/**
 * The session's pull of the server's podcast positions — the SPA's
 * `initPodcastProgress()` (`App.svelte:490`, once a person is signed in):
 * ONE `GET /api/podcast/progress`, its newer positions folded into the map the
 * player resumes from, so an episode started on another device resumes where it
 * stopped when it is tapped here (docs/parity/05-podcasts.md row 21).
 *
 * The once-per-session rule is the core's (`Core::sync_progress_once`): a second
 * sign-in event of the same account sends nothing, a failed pull is retried by
 * the next one. Bulk-like work that must never stand in front of a tap: it is
 * launched, never awaited, on a scope of its own.
 */
object NzPodcastProgress {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** A person is signed in: pull their positions (once per session). */
    internal fun pull(core: NzCore) {
        scope.launch {
            runCatching { core.screens().podcastSyncProgressOnce() }
        }
    }
}
