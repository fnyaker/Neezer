package fr.neezer.mobile.designsystem

import com.dropbox.differ.Color
import com.dropbox.differ.Image
import fr.neezer.mobile.testkit.GoldenComparator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a golden forgives and what it does not, on a 720 × 1 600 screen. */
class GoldenComparatorTest {
    private class Grey(val level: (x: Int, y: Int) -> Int) : Image {
        override val width = 720
        override val height = 1600
        override fun getPixel(x: Int, y: Int): Color {
            val v = level(x, y) / 255f
            return Color(v, v, v, 1f)
        }
    }

    private fun passes(changed: (x: Int, y: Int) -> Int): Boolean =
        GoldenComparator.compare(Grey { _, _ -> 24 }, Grey(changed), null)
            .pixelDifferences <= GoldenComparator.MAX_CHANGED_PIXELS

    @Test
    fun a_word_that_changes_fails() {
        // « 1 » is 82 px of ink; one pixel in two, so a 2 px shift would hide it.
        assertFalse(passes { x, y -> if (x in 100 until 118 && y in 200 until 210 && (x + y) % 2 == 0) 160 else 24 })
    }

    /** The edges of a card on another machine: ±3 levels on its two sides (800 px). */
    @Test
    fun the_tint_of_another_renderer_passes() {
        assertTrue(passes { x, y -> if ((x == 40 || x == 680) && y in 200 until 600) 27 else 24 })
    }

    @Test
    fun a_surface_that_changes_its_colour_fails() {
        assertFalse(passes { x, y -> if (x in 40 until 680 && y in 200 until 400) 28 else 24 })
    }
}
