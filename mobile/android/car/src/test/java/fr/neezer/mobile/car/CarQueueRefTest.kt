package fr.neezer.mobile.car

import fr.neezer.mobile.designsystem.nzDemoRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A row becomes a queue entry with the loudness the list said: the player asks nothing more. */
class CarQueueRefTest {

    @Test
    fun theLoudnessOfTheListGoesWithTheTitle() {
        assertEquals(-7.5, nzDemoRow(1).copy(gain = -7.5).asQueueRef().gain!!, 0.0)
        assertNull(nzDemoRow(1).copy(gain = null).asQueueRef().gain)
    }
}
