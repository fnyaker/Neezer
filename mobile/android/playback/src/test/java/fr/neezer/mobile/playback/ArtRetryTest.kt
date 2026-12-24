package fr.neezer.mobile.playback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.NzException

/** The lock screen's sleeve: `Player.svelte#notificationArt`'s two attempts. */
class ArtRetryTest {
    private val pauses = mutableListOf<Long>()
    private var asked = 0

    private fun run(vararg answers: Any): Result<String> = runCatching {
        runBlocking {
            ArtRetry.run({ pauses += it }) {
                when (val answer = answers[asked++]) {
                    is Exception -> throw answer
                    else -> answer as String
                }
            }
        }
    }

    @Test
    fun oneBadMomentDoesNotCostTheSleeve() {
        assertEquals("sleeve", run(NzException.Timeout(), "sleeve").getOrNull())
        assertEquals(listOf(800L), pauses)
    }

    @Test
    fun twoAttemptsAndNoMore() {
        assertTrue(run(NzException.Offline(), NzException.Offline(), "never").isFailure)
        assertEquals(2, asked)
    }

    @Test
    fun aSleeveThatDoesNotExistIsAskedOnce() {
        assertTrue(run(NzException.Server(404u.toUShort(), "aucune pochette"), "never").isFailure)
        assertEquals(1, asked)
        assertTrue(pauses.isEmpty())
    }

    /** The title changed: nothing more is asked for the old one. */
    @Test
    fun aCancelledFetchIsNotRetried() {
        assertTrue(run(CancellationException("titre changé"), "never").exceptionOrNull() is CancellationException)
        assertEquals(1, asked)
    }
}
