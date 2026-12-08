package fr.neezer.mobile.feature.discovery

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * MOBILEKT03-R1: the poster used to throw on its first tile
 * (`Color.parseColor("#0")`), so « Partager l'image » did nothing, always.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecapPosterTest {
    @Test
    fun theYearsPosterIsDrawnWithItsMosaic() {
        val deck = DiscoveryFixtures.recapDeck(empty = false, partial = false).copy(mosaic = listOf("a", "b", "c", "d"))
        val bitmap = RecapPoster.render(deck)
        assertEquals(RecapPoster.WIDTH, bitmap.width)
        assertEquals(RecapPoster.HEIGHT, bitmap.height)
        // Inside the first tile: its colour, not the page's #0F0F0E.
        val page = android.graphics.Color.parseColor("#0F0F0E")
        assertNotEquals(page, bitmap.getPixel(200, 200))
    }
}
