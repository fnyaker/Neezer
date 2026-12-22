package fr.neezer.mobile.bridge

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import uniffi.nz_ffi.NzCore

/**
 * `ProcessLifecycleOwner` → `NzCore.set_foreground`, and on the way back
 * `NzCore.refresh_playlists_if_stale` (the SPA's focus refresh of the list).
 *
 * Rule 1 puts "what comes right after the action just taken" (the next track,
 * the next screen) above everything else, but only while it can be SEEN: a
 * backgrounded app must not prefetch, and `nz-api`'s `Prefetch` lane is what the
 * core gates on this flag. `ProcessLifecycleOwner`'s callbacks fire on the main
 * thread and the FFI call is a plain atomic store there — nothing waits.
 */
internal object ForegroundWatcher {
    private var observer: DefaultLifecycleObserver? = null

    fun start(app: Application, core: NzCore) {
        if (observer != null) return
        val watcher = object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                NzForeground.report(true)
                core.setForeground(true)
                // The SPA's `refreshPlaylistsIfStale` on focus: a list shared
                // while the app was away appears (one GET at most a minute).
                core.refreshPlaylistsIfStale()
            }

            override fun onStop(owner: LifecycleOwner) {
                NzForeground.report(false)
                core.setForeground(false)
            }
        }
        observer = watcher
        // A process born for a service or a receiver is not on screen yet.
        NzForeground.report(ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        ProcessLifecycleOwner.get().lifecycle.addObserver(watcher)
    }

    fun stop() {
        val watcher = observer ?: return
        runCatching { ProcessLifecycleOwner.get().lifecycle.removeObserver(watcher) }
        observer = null
        NzForeground.report(true)
    }

    val started: Boolean
        get() = observer != null
}
