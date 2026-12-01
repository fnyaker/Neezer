// The Media3 state an empty window may show (bughunt run 46550775358: three
// `FATAL EXCEPTION: main` in one pass, « Empty playlist only allowed in
// STATE_IDLE or STATE_ENDED », from NzPlayer.getState right after a new queue).
package fr.neezer.mobile.playback

import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import org.junit.Assert.assertEquals
import org.junit.Test
import uniffi.nz_ffi.PlayState

@OptIn(UnstableApi::class)
class SessionStateTest {

    /** A snapshot that already plays, before its rows are copied: IDLE, never a crash. */
    @Test
    fun an_empty_window_is_idle_whatever_the_engine_says() {
        for (state in PlayState.entries) {
            val shown = sessionStateOf(state, hasItems = false)
            // The very check Media3 runs: building the State must not throw.
            SimpleBasePlayer.State.Builder()
                .setPlaybackState(shown)
                .setPlaylist(emptyList())
                .build()
            if (state == PlayState.ENDED) {
                assertEquals(Player.STATE_ENDED, shown)
            } else {
                assertEquals("$state with no row", Player.STATE_IDLE, shown)
            }
        }
    }

    /** With rows, the engine's own state goes through unchanged. */
    @Test
    fun a_filled_window_shows_the_engines_state() {
        assertEquals(Player.STATE_READY, sessionStateOf(PlayState.PLAYING, hasItems = true))
        assertEquals(Player.STATE_BUFFERING, sessionStateOf(PlayState.BUFFERING, hasItems = true))
        assertEquals(Player.STATE_READY, sessionStateOf(PlayState.PAUSED, hasItems = true))
        assertEquals(Player.STATE_ENDED, sessionStateOf(PlayState.ENDED, hasItems = true))
        assertEquals(Player.STATE_IDLE, sessionStateOf(PlayState.STOPPED, hasItems = true))
    }
}
