package fr.neezer.mobile.car

import org.junit.Assert.assertEquals
import org.junit.Test

class CarHeartTest {
    /** G9: once the request is over the card follows the core, wherever the heart changes. */
    @Test
    fun the_tap_shows_until_its_answer_then_the_core_speaks() {
        val heart = CarHeart()
        val tap = heart.tap("deezer:1", core = false)
        assertEquals("at once", true, heart.shown("deezer:1", core = false))
        heart.settled(tap)
        assertEquals(true, heart.shown("deezer:1", core = true))
        assertEquals("taken back on the phone", false, heart.shown("deezer:1", core = false))
    }

    @Test
    fun a_second_tap_waits_for_its_own_answer() {
        val heart = CarHeart()
        val first = heart.tap("deezer:1", core = false)
        val second = heart.tap("deezer:1", core = false)
        heart.settled(first)
        assertEquals(false, heart.shown("deezer:1", core = true))
        heart.settled(second)
        assertEquals(false, heart.shown("deezer:1", core = false))
        assertEquals("another title", true, heart.shown("deezer:2", core = true))
    }
}
