package fr.neezer.mobile.feature.viz

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * MOBILEKT09-08: on a pause the bars fade with the motion token instead of staying at
 * full opacity and vanishing at once; the scope keeps its own `wash * alpha` fade.
 */
class SpriteAlphaTest {
    @Test
    fun theBarsFollowTheFade() {
        assertEquals(1f, spriteAlpha("bars", 1f), 0f)
        assertEquals(0.4f, spriteAlpha("bars", 0.4f), 0f)
        assertEquals(0f, spriteAlpha("bars", -0.1f), 0f)
    }

    @Test
    fun theScopeIsNotFadedTwice() {
        assertEquals(1f, spriteAlpha("scope", 0.4f), 0f)
        // Its strip has no phosphor to fade through.
        assertEquals(0.4f, spriteAlpha("scope", 0.4f, full = false), 0f)
    }
}
