package fr.neezer.mobile.car

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Reported 2026-12-08: « le mode voiture ne met pas sa couleur à jour ». The car
 * read the palette once at attach, and its Pochette colour was the stored
 * `ui.coverAc`, written by a composition that is paused while the map is in
 * front. These hold the two inputs the car now follows by itself: the stored
 * appearance (re-read on every refresh event) and the sleeve it shows.
 *
 * Robolectric: the palette parses its colours with `android.graphics.Color`,
 * which the plain JVM stub throws on ("Method parseColor ... not mocked").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CarStyleFollowTest {

    private val pochette = CarStyle.Appearance(theme = "pochette", coverAccent = "#3366FF")

    @Test
    fun theSleeveTheCarSawWinsOverTheStoredOneOnPochette() {
        val stored = CarStyle.paletteOf(pochette, sleeve = null)
        val followed = CarStyle.paletteOf(pochette, sleeve = "#22CC55")
        // The accent IS the sleeve on Pochette: a new title, a new card colour.
        assertNotEquals(stored.ac, followed.ac)
        assertEquals(CarStyle.paletteOf(pochette.copy(coverAccent = "#22CC55"), null).ac, followed.ac)
    }

    @Test
    fun anotherThemeIgnoresTheSleeve() {
        val encre = CarStyle.Appearance(theme = "encre")
        assertEquals(CarStyle.paletteOf(encre, null), CarStyle.paletteOf(encre, "#22CC55"))
    }

    @Test
    fun aCustomAccentOrAThemeChangeIsANewPalette() {
        val encre = CarStyle.Appearance(theme = "encre")
        assertNotEquals(CarStyle.paletteOf(encre, null).ac, CarStyle.paletteOf(encre.copy(accent = "#FF0080"), null).ac)
        assertNotEquals(CarStyle.paletteOf(encre, null).bg, CarStyle.paletteOf(encre.copy(theme = "papier"), null).bg)
    }

    @Test
    fun aSwipeFromTheRecentsEndsTheModeOnlyWithAnEmptyPlayer() {
        // MOBILEKT01-05: the player is the process's and keeps playing.
        assertFalse(CarLifecycle.endsOnTaskRemoved(playerHasTitle = true))
        assertTrue(CarLifecycle.endsOnTaskRemoved(playerHasTitle = false))
    }
}
