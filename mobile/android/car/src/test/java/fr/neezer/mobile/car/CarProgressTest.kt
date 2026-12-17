package fr.neezer.mobile.car

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The big card says where the title stands (clocks and a line), and the card
 * comes back in the size it was left in, per navigation app (2026-12-17).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h866dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CarProgressTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clear() {
        context.getSharedPreferences("car", Context.MODE_PRIVATE).edit().clear().commit()
    }

    // -- the numbers ---------------------------------------------------------

    @Test
    fun aClockIsMinutesAndSecondsThenHours() {
        assertEquals("0:00", CarProgress.clock(0.0))
        assertEquals("0:09", CarProgress.clock(9.99))
        assertEquals("1:23", CarProgress.clock(83.4))
        assertEquals("59:59", CarProgress.clock(3599.0))
        assertEquals("1:00:00", CarProgress.clock(3600.0))
        assertEquals("2:03:04", CarProgress.clock(7384.0))
    }

    @Test
    fun anUnknownTimeReadsZeroNeverNegativeNorNaN() {
        assertEquals("0:00", CarProgress.clock(-5.0))
        assertEquals("0:00", CarProgress.clock(Double.NaN))
        assertEquals("0:00", CarProgress.clock(Double.POSITIVE_INFINITY))
    }

    @Test
    fun theLineIsEmptyWhileTheLengthIsUnknownAndNeverOverflows() {
        assertEquals(0f, CarProgress.fraction(30.0, 0.0), 0f)
        assertEquals(0f, CarProgress.fraction(30.0, Double.NaN), 0f)
        assertEquals(0.5f, CarProgress.fraction(100.0, 200.0), 0.0001f)
        assertEquals(1f, CarProgress.fraction(250.0, 200.0), 0f)
        assertEquals(0f, CarProgress.fraction(-3.0, 200.0), 0f)
    }

    // -- the card ------------------------------------------------------------

    @Test
    fun theBigCardPrintsTheClocksAndFillsTheLine() {
        val (card, _) = laidOut()
        card.render(CarNow(title = "Titre", artist = "Artiste", position = 83.4, duration = 225.0))
        assertNotNull("l'horloge écoulée manque", findText(card, "1:23"))
        assertNotNull("la durée manque", findText(card, "3:45"))
        val line = find(card) { it is CarProgressView } as CarProgressView
        assertEquals(83.4f / 225f, line.fraction(), 0.001f)
    }

    @Test
    fun theClocksFollowTheTickAndStartOverOnTheNextTitle() {
        val (card, _) = laidOut()
        card.render(CarNow(title = "A", position = 10.0, duration = 200.0))
        assertNotNull(findText(card, "0:10"))
        card.render(CarNow(title = "A", position = 11.0, duration = 200.0))
        assertNull("l'ancienne seconde est restée", findText(card, "0:10"))
        assertNotNull(findText(card, "0:11"))
        card.render(CarNow(title = "B", position = 0.0, duration = 90.0))
        assertNotNull(findText(card, "0:00"))
        assertNotNull(findText(card, "1:30"))
    }

    @Test
    fun theBarAndTheDotDrawNoClockAndTheCardCatchesUpWhenItReturns() {
        val (card, _) = laidOut(CarSize.MINI)
        card.render(CarNow(title = "A", position = 42.0, duration = 180.0))
        card.setSize(CarSize.FULL)
        assertNotNull("la carte rouverte n'a pas rattrapé la position", findText(card, "0:42"))
        assertNotNull(findText(card, "3:00"))
    }

    // -- the remembered size ---------------------------------------------------

    @Test
    fun theSizeIsRememberedPerNavigationApp() {
        val prefs = CarPrefs(context)
        assertNull(prefs.size("com.waze"))
        prefs.setSize("com.waze", CarSize.MINI)
        prefs.setSize("com.google.android.apps.maps", CarSize.ULTRA)
        prefs.setSize(null, CarSize.FULL)
        // A new CarPrefs on the same file: it survives a service restart.
        val again = CarPrefs(context)
        assertEquals(CarSize.MINI, again.size("com.waze"))
        assertEquals(CarSize.ULTRA, again.size("com.google.android.apps.maps"))
        assertEquals(CarSize.FULL, again.size(null))
        assertNull(again.size("org.other"))
    }

    @Test
    fun aSizeIsNeverReadAsAPositionAndAnUnknownNameIsNothing() {
        assertTrue(!CarPositions.isPositionKey(CarSizes.key("com.waze")))
        context.getSharedPreferences("car", Context.MODE_PRIVATE).edit()
            .putString(CarSizes.key("com.waze"), "HUGE").commit()
        assertNull(CarPrefs(context).size("com.waze"))
        // Forgetting the places keeps the size: they are two choices.
        val prefs = CarPrefs(context)
        prefs.setSize("com.waze", CarSize.MINI)
        prefs.setPosition("com.waze", CarSize.MINI, CarSlot(10f, 20f))
        prefs.clearPositions()
        assertEquals(CarSize.MINI, prefs.size("com.waze"))
        assertNull(prefs.position("com.waze", CarSize.MINI))
    }

    // -- helpers -----------------------------------------------------------------

    private fun laidOut(size: CarSize = CarSize.FULL): Pair<CarPlayerView, Host> {
        val host = Host()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val view = CarPlayerView(activity, host)
        if (size != CarSize.FULL) view.setSize(size)
        activity.setContentView(
            view,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        return view to host
    }

    private fun find(root: View, predicate: (View) -> Boolean): View? {
        if (predicate(root)) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) find(root.getChildAt(i), predicate)?.let { return it }
        }
        return null
    }

    private fun findText(root: View, text: String): View? =
        find(root) { it is TextView && it.text.toString() == text && it.isShown }

    private class Host : CarHost {
        override val prefs: CarPrefs = CarPrefs(RuntimeEnvironment.getApplication())
        override fun now(): CarNow? = null
        override fun isDriving(): Boolean = false
        override fun speedKmh(): Double = 0.0
        override fun isPassenger(): Boolean = false
        override fun setPassenger(value: Boolean) = Unit
        override fun togglePlay() = Unit
        override fun next() = Unit
        override fun previous() = Unit
        override fun seekTo(seconds: Double) = Unit
        override fun toggleFavorite() = Unit
        override fun toggleShuffle() = Unit
        override fun setSize(size: CarSize) = Unit
        override fun setScreen(screen: CarScreen) = Unit
        override fun closeOverlay() = Unit
        override fun moveOverlayBy(dxPx: Int, dyPx: Int) = Unit
        override fun endOverlayMove() = Unit
        override fun launch(kind: String, id: String, title: String, track: uniffi.nz_ffi.TrackRow?) = Unit
        override fun openSettings() = Unit
        override fun toast(message: String) = Unit
    }
}
