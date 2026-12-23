package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.bridge.NzResumed
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.designsystem.NzToasts
import kotlinx.coroutines.launch
import uniffi.nz_ffi.PlayerCommand

/** Says where a playlist went on, with the way back to its top (`actions.js#playEntity`). */
object ResumedToast {
    private const val SHOWN_MS = 6_000L

    /** Once per process. */
    fun install() {
        NzWrites.process.launch { NzResumed.started.collect(::say) }
    }

    private fun say(start: NzResumed.Resumed) =
        NzToasts.show("Reprise à « ${start.title} »", "Depuis le début", SHOWN_MS) {
            TrackActionsPlayerHolder.api()?.command(
                PlayerCommand.PlayEntity(kind = "playlist-top", id = start.id, shuffle = false),
                0uL,
            )
        }
}
