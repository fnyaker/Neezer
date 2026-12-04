package fr.neezer.mobile.bridge

import coil3.decode.DataSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which sleeves fade in (`Cover.svelte`: only a real ARRIVAL; art already decoded
 * is painted at once, or every scroll back would flash the groove).
 *
 * The decision is the whole rule, so it is held here on its own: Coil reports
 * where a result came from, and `CoilCovers.Image` applies this to it in the
 * state callback, before the frame that would paint the bitmap.
 */
class CoverFadeTest {
    private val fade = NzCoverFade(durationMs = 200)

    @Test
    fun aSleeveDecodedFromTheDiskFadesIn() {
        assertTrue(nzCoverFades(DataSource.DISK, fade))
        assertTrue(nzCoverFades(DataSource.NETWORK, fade))
    }

    @Test
    fun aSleeveCoilAlreadyHoldsIsPaintedAtOnce() {
        assertFalse("a memory-cache hit never fades (scrolling back)", nzCoverFades(DataSource.MEMORY_CACHE, fade))
        assertFalse(nzCoverFades(DataSource.MEMORY, fade))
    }

    @Test
    fun ecoFadesNothing() {
        assertFalse("0 ms is eco: the sleeve is painted at once", nzCoverFades(DataSource.DISK, NzCoverFade(0)))
    }
}
