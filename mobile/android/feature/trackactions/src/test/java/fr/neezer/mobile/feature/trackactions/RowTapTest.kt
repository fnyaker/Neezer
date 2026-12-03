package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.nzDemoRow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A row's tap (`TrackActions.tap`): a dead title opens « Remplacer le titre » and
 * never asks the player; a live one — or a dead one kept on the device — plays.
 */
class RowTapTest {

    private val nav = object : NzNavigator {
        override fun go(link: uniffi.nz_ffi.AppLink) = Unit
        override fun back() = Unit
        override fun openPlayer() = Unit
        override fun openQueue() = Unit
    }

    @After
    fun close() = TrackActions.close()

    @Test
    fun aDeadRowOpensTheReplacementInsteadOfPlaying() {
        var played = 0
        TrackActions.tap(nzDemoRow(1).copy(unavailable = true), nav) { played += 1 }
        assertEquals(0, played)
        val request = TrackActions.currentRequest()
        assertTrue("the replacement sheet, straight away", request?.replace == true)
        assertEquals("1", request?.row?.id)
    }

    @Test
    fun aLiveRowOrOneKeptOnTheDevicePlays() {
        var played = 0
        TrackActions.tap(nzDemoRow(2), nav) { played += 1 }
        TrackActions.tap(nzDemoRow(3).copy(unavailable = true, downloaded = true), nav) { played += 1 }
        assertEquals(2, played)
        assertNull(TrackActions.currentRequest())
    }
}
