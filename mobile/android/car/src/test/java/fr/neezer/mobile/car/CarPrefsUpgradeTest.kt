package fr.neezer.mobile.car

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The car's preferences across the 2026-12-13 change (CLAUDE.md rule 7): a
 * file written by an older version — with the « N lettres max » limit and a
 * full-width bar's saved slot — opens without a crash, the limit no longer
 * limits, the new title bubble starts OFF, and a slot dragged for the bar is
 * kept per navigation app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CarPrefsUpgradeTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Before
    fun clear() {
        context.getSharedPreferences("car", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun anOldFileWithALetterLimitOpensAndLimitsNothing() {
        context.getSharedPreferences("car", Context.MODE_PRIVATE).edit()
            .putInt("maxLetters", 2)
            .putBoolean("invertSwipe", true)
            .commit()
        val prefs = CarPrefs(context)
        // Still readable (an old value is not a crash)…
        assertEquals(2, prefs.maxLetters)
        // It meant « left is the next title », which is the default now: natural stays.
        assertFalse(prefs.invertSwipe)
        assertEquals(true, CarGesture.skipsForward(CarSwipe.LEFT, prefs.invertSwipe))
        // …and the keyboard no longer reads it: the 3rd letter extends.
        assertEquals("ABC", CarSearchView.typed("AB", 'C'))
    }

    @Test
    fun theTitleBubbleStartsOffAndIsRemembered() {
        val prefs = CarPrefs(context)
        assertFalse(prefs.titleBubble)
        prefs.titleBubble = true
        assertTrue(CarPrefs(context).titleBubble)
    }

    @Test
    fun aDraggedBarKeepsItsOwnSlotPerNavigationApp() {
        val prefs = CarPrefs(context)
        val maps = "com.google.android.apps.maps"
        prefs.setPosition(maps, CarSize.MINI, CarSlot(120f, 240f))
        prefs.setPosition(maps, CarSize.FULL, CarSlot(34f, 92f))
        prefs.setPosition("com.waze", CarSize.MINI, CarSlot(40f, 300f))
        val again = CarPrefs(context)
        assertEquals(CarSlot(120f, 240f), again.position(maps, CarSize.MINI))
        assertEquals(CarSlot(34f, 92f), again.position(maps, CarSize.FULL))
        assertEquals(CarSlot(40f, 300f), again.position("com.waze", CarSize.MINI))
        again.clearPosition(maps)
        assertEquals(null, again.position(maps, CarSize.MINI))
        assertEquals(CarSlot(40f, 300f), again.position("com.waze", CarSize.MINI))
    }
}
