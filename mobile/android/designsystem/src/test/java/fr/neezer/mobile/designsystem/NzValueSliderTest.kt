package fr.neezer.mobile.designsystem

import org.junit.Assert.assertEquals
import org.junit.Test

/** Where a value stands among evenly spaced ones, a stored one that is none of them included. */
class NzValueSliderTest {
    private val sizes = listOf(256.0, 512.0, 1024.0, 2048.0, 4096.0)

    @Test
    fun every_value_has_its_own_stop() {
        assertEquals(listOf(0f, 0.25f, 0.5f, 0.75f, 1f), sizes.map { nzValueFraction(it, sizes) })
    }

    @Test
    fun an_old_value_stands_between_its_neighbours() {
        assertEquals(0.375f, nzValueFraction(768.0, sizes), 1e-6f)
        assertEquals(0f, nzValueFraction(1.0, sizes), 0f)
        assertEquals(1f, nzValueFraction(9000.0, sizes), 0f)
    }
}
