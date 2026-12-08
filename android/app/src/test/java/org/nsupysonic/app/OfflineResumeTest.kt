package org.nsupysonic.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.UnknownHostException

class OfflineResumeTest {
    @Test
    fun aNetworkSwitchOrAFiveXxIsRetriedWithTheFileKept() {
        assertEquals(OfflineResume.Action.RETRY, OfflineResume.afterReconnectFailure(UnknownHostException("x"), 35, 40))
        assertEquals(OfflineResume.Action.RETRY, OfflineResume.afterReconnectFailure(HttpStatusException(503), 35, 40))
    }

    @Test
    fun aFourXxIsAVerdictExceptARangeAtTheEndOfTheFile() {
        assertEquals(OfflineResume.Action.FAIL, OfflineResume.afterReconnectFailure(HttpStatusException(404), 35, 40))
        assertEquals(OfflineResume.Action.FAIL, OfflineResume.afterReconnectFailure(HttpStatusException(401), 35, 40))
        assertEquals(OfflineResume.Action.COMPLETE, OfflineResume.afterReconnectFailure(HttpStatusException(416), 40, 40))
        assertEquals(OfflineResume.Action.FAIL, OfflineResume.afterReconnectFailure(HttpStatusException(416), 30, 40))
    }

    @Test
    fun theBackoffStopsAsSoonAsTheDownloadIsCancelled() {
        assertFalse(OfflineResume.sleepUnless(1) { true })
        assertTrue(OfflineResume.sleepUnless(0) { false })
    }
}
