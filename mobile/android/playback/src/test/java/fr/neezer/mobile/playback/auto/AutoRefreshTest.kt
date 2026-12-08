package fr.neezer.mobile.playback.auto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * MOBILEKT09-14: a node painted from the device was never read again for the life of
 * the process. A node never read is due at once; one read under a minute ago is not (a
 * browse costs nothing); one older is, so a copy that aged in the car refreshes.
 */
class AutoRefreshTest {
    @Test
    fun aNodeNeverReadIsDue() = assertTrue(AutoRefresh.due(null, 1_000L))

    @Test
    fun aFreshReadIsNotAskedAgain() = assertFalse(AutoRefresh.due(10_000L, 10_000L + AutoRefresh.EVERY_MS - 1))

    @Test
    fun anAgedReadIsDueAgain() = assertTrue(AutoRefresh.due(10_000L, 10_000L + AutoRefresh.EVERY_MS))
}
