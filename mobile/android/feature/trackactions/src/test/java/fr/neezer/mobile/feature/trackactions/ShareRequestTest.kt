package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.nzDemoRow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The player's « À propos » share button (`MobileNowPlaying.svelte`'s `.share`):
 * the share sheet straight away, with no menu behind it — and nothing at all
 * when nothing plays.
 */
class ShareRequestTest {

    private val nav = object : NzNavigator {
        override fun go(link: uniffi.nz_ffi.AppLink) = Unit
        override fun back() = Unit
        override fun openPlayer() = Unit
        override fun openQueue() = Unit
    }

    @After
    fun close() = TrackActions.close()

    @Test
    fun theShareButtonOpensTheShareSheetAtOnce() {
        TrackActions.openShare(nzDemoRow(4), nav, TrackActionsContext(surface = "player"))
        val request = TrackActions.currentRequest()
        assertTrue("the share sheet, straight away", request?.share == true)
        assertFalse("no picker", request?.picker == true)
        assertFalse("no replacement", request?.replace == true)
        assertEquals("4", request?.row?.id)
        assertEquals("player", request?.context?.surface)
    }

    @Test
    fun nothingPlayingNothingOpens() {
        TrackActions.openShare(null, nav)
        assertNull(TrackActions.currentRequest())
    }
}
