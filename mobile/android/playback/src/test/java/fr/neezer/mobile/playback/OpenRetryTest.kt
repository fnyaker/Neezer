// :playback — MOBILEKT09-15: an AudioTrack refused for a moment is retried, not fatal.
package fr.neezer.mobile.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenRetryTest {
    /** The device is absent twice (`UnsupportedOperationException`), then there: opens. */
    @Test
    fun aDeviceThatComesBackOpens() {
        var calls = 0
        val pauses = mutableListOf<Long>()
        val result = OpenRetry.run(3, 250L, { pauses += it }, { true }) {
            calls++
            if (calls < 3) throw UnsupportedOperationException("pas de périphérique") else "track"
        }
        assertEquals("track", result.getOrNull())
        assertEquals(3, calls)
        assertEquals(listOf(250L, 500L), pauses)
    }

    /** Never there: the LAST refusal comes back as a value, nothing escapes the thread. */
    @Test
    fun aDeviceThatNeverComesBackIsReportedNotThrown() {
        var calls = 0
        val result = OpenRetry.run(3, 0L, {}, { true }) {
            calls++
            throw UnsupportedOperationException("refus $calls")
        }
        assertTrue(result.isFailure)
        assertEquals("refus 3", result.exceptionOrNull()?.message)
        assertEquals(3, calls)
    }

    /** A pull that was closed meanwhile does not keep trying. */
    @Test
    fun aClosedPullStopsTrying() {
        var calls = 0
        val result = OpenRetry.run(3, 0L, {}, { false }) {
            calls++
            throw IllegalStateException("x")
        }
        assertTrue(result.isFailure)
        assertEquals(1, calls)
    }
}
