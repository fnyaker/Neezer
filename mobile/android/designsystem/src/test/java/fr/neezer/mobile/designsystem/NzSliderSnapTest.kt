package fr.neezer.mobile.designsystem

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [NzSlider]'s stops, counted: a discrete slider lands on exactly its
 * `positions` values and nothing between them, so « Titres préchargés » can only
 * ever write 1…10 and an equaliser band only whole decibels.
 */
class NzSliderSnapTest {
    @Test
    fun aContinuousSliderOnlyClamps() {
        assertEquals(0.37f, nzSliderSnap(0.37f, 0), 1e-6f)
        assertEquals(0f, nzSliderSnap(-0.4f, 0), 1e-6f)
        assertEquals(1f, nzSliderSnap(1.7f, 0), 1e-6f)
        assertEquals(0f, nzSliderSnap(Float.NaN, 0), 1e-6f)
    }

    @Test
    fun tenPositionsGiveTenStopsAndNothingElse() {
        // 1 001 positions of a finger along the rail land on exactly 10 values.
        val landed = (0..1000).map { nzSliderSnap(it / 1000f, 10) }.toSet()
        assertEquals(10, landed.size)
        assertEquals((0..9).toSet(), landed.map { nzSliderStop(it, 10) }.toSet())
        assertEquals(0, nzSliderStop(0f, 10))
        assertEquals(9, nzSliderStop(1f, 10))
        // Halfway between stop 4 (0.444) and stop 5 (0.555) rounds to the nearer.
        assertEquals(4, nzSliderStop(0.49f, 10))
        assertEquals(5, nzSliderStop(0.51f, 10))
    }

    @Test
    fun thirtyThreePositionsAreTheWholeDecibelsOfABand() {
        val db = (0..1000).map { nzSliderSnap(it / 1000f, 33) * 32f - 16f }.toSet()
        assertEquals(33, db.size)
        db.forEach { assertEquals(Math.round(it).toFloat(), it, 1e-4f) }
    }
}
