package fr.neezer.mobile.car

import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.DetectedActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The car overlay's pure rules (2026-12-13): the gesture reading shared by the
 * dot, the bar and the card; the edge margin that keeps all three out of
 * Android's back and home gesture zones; the dot's title bubble; the drive
 * detection's verdict; and the car keyboard with no letter limit.
 */
class CarGesturesTest {

    // -- gestures -------------------------------------------------------------

    @Test
    fun aSwipeStartsAtFortyDpAndMustBeMostlyHorizontal() {
        assertEquals(CarSwipe.NONE, CarGesture.classify(39f, 0f))
        assertEquals(CarSwipe.RIGHT, CarGesture.classify(40f, 0f))
        assertEquals(CarSwipe.LEFT, CarGesture.classify(-40f, 10f))
        // As far down as across: not a skip, it is the card's « réduire ».
        assertEquals(CarSwipe.DOWN, CarGesture.classify(40f, 40f))
        assertEquals(CarSwipe.UP, CarGesture.classify(20f, -40f))
        assertEquals(CarSwipe.DOWN, CarGesture.classify(-5f, 41f))
    }

    @Test
    fun aTapIsUnderFourteenDpBothWaysAndTheGapBetweenIsNothing() {
        assertEquals(CarSwipe.TAP, CarGesture.classify(13.9f, -13.9f))
        assertEquals(CarSwipe.NONE, CarGesture.classify(14f, 0f))
        assertEquals(CarSwipe.NONE, CarGesture.classify(0f, 30f))
    }

    @Test
    fun theSkipFollowsTheInversionSettingForEverySize() {
        assertEquals(true, CarGesture.skipsForward(CarSwipe.RIGHT, invert = false))
        assertEquals(false, CarGesture.skipsForward(CarSwipe.LEFT, invert = false))
        assertEquals(false, CarGesture.skipsForward(CarSwipe.RIGHT, invert = true))
        assertEquals(true, CarGesture.skipsForward(CarSwipe.LEFT, invert = true))
        assertNull(CarGesture.skipsForward(CarSwipe.UP, invert = false))
        assertNull(CarGesture.skipsForward(CarSwipe.TAP, invert = false))
    }

    @Test
    fun theContentLeansAThirdOfTheFingerAndNoMoreThan28Dp() {
        assertEquals(14f, CarGesture.follow(40f), 0.001f)
        assertEquals(-28f, CarGesture.follow(-500f), 0f)
        assertEquals(28f, CarGesture.follow(81f), 0f)
    }

    @Test
    fun theLongPressIsLongerThanTheSystemOneAndTheSwipeFiveSlops() {
        // ViewConfiguration: 400 ms long press (Android 12+), 8 dp touch slop.
        assertTrue(CarGesture.LONG_PRESS_MS > 400L)
        assertEquals(5f, CarGesture.SWIPE_DP / 8f, 0f)
    }

    // -- edge margins ---------------------------------------------------------

    @Test
    fun theGestureZonesWinOverTheBarsWithAFourDpGap() {
        // A gesture-navigation phone: 24 dp status bar, a 16 dp handle, back
        // zones of 30 dp, home zone 32 dp.
        val margins = CarEdges.margins(
            bars = CarInsets(0f, 24f, 0f, 16f),
            gestures = CarInsets(30f, 24f, 30f, 32f),
            mandatory = CarInsets(0f, 0f, 0f, 32f),
        )
        assertEquals(CarInsets(34f, 28f, 34f, 36f), margins)
    }

    @Test
    fun aThreeButtonPhoneHasNoSideMargin() {
        val margins = CarEdges.margins(
            bars = CarInsets(0f, 24f, 0f, 48f),
            gestures = CarInsets(0f, 24f, 0f, 48f),
            mandatory = CarInsets(0f, 0f, 0f, 48f),
        )
        assertEquals(0f, margins.leftDp, 0f)
        assertEquals(0f, margins.rightDp, 0f)
        assertEquals(52f, margins.bottomDp, 0f)
    }

    @Test
    fun aThinHandleWithNoReportedZoneIsGuessedAsGestureNavigation() {
        val margins = CarEdges.margins(bars = CarInsets(0f, 24f, 0f, 16f))
        assertEquals(28f, margins.leftDp, 0f)
        assertEquals(28f, margins.rightDp, 0f)
        assertEquals(20f, margins.bottomDp, 0f)
        // Nothing at all reported (Android 10, or no bars): no guess, no margin.
        assertEquals(CarInsets(), CarEdges.margins(CarInsets()))
    }

    @Test
    fun noSizeCanBeDraggedIntoTheBackZone() {
        val margins = CarInsets(34f, 28f, 34f, 36f)
        // The dot dragged far right / far left on a 411 × 891 phone.
        val right = CarPlacement.clamp(CarSlot(9_999f, 300f), 76f, 76f, 411f, 891f, margins)
        assertEquals(411f - 76f - 34f, right.xDp, 0f)
        val left = CarPlacement.clamp(CarSlot(-50f, 300f), 76f, 76f, 411f, 891f, margins)
        assertEquals(34f, left.xDp, 0f)
        // …and down onto the home handle.
        val low = CarPlacement.clamp(CarSlot(100f, 0f), 76f, 76f, 411f, 891f, margins)
        assertEquals(36f, low.bottomDp, 0f)
        // The bar too.
        val barW = CarPlacement.widthDp(CarSize.MINI, 411f, margins)
        val bar = CarPlacement.clamp(CarSlot(9_999f, 92f), barW, 56f, 411f, 891f, margins)
        assertEquals(411f - barW - 34f, bar.xDp, 0f)
    }

    @Test
    fun theCardAndTheDotStartInsideTheMargins() {
        val margins = CarInsets(34f, 28f, 34f, 36f)
        assertEquals(411f - 68f, CarPlacement.widthDp(CarSize.FULL, 411f, margins), 0f)
        assertEquals(34f, CarPlacement.defaults(CarSize.FULL, 411f, margins).xDp, 0f)
        assertEquals(411f - 34f - 76f, CarPlacement.defaults(CarSize.ULTRA, 411f, margins).xDp, 0f)
        // A small zone keeps the prototype's own numbers (8 dp, 14 dp).
        val thin = CarInsets(4f, 0f, 4f, 0f)
        assertEquals(8f, CarPlacement.defaults(CarSize.FULL, 411f, thin).xDp, 0f)
        assertEquals(411f - 14f - 76f, CarPlacement.defaults(CarSize.ULTRA, 411f, thin).xDp, 0f)
    }

    // -- the dot's bubble -----------------------------------------------------

    @Test
    fun theBubbleShowsOnlyForARealChangeOnTheDotWhenTurnedOn() {
        val a = CarBubble.key("Fire océan", "Blue fire")
        val b = CarBubble.key("Angerfist", "Raise & Revolt")
        assertTrue(CarBubble.shouldShow(true, CarSize.ULTRA, primed = true, previousKey = a, nextKey = b))
        // Off by default, and only on the dot.
        assertFalse(CarBubble.shouldShow(false, CarSize.ULTRA, true, a, b))
        assertFalse(CarBubble.shouldShow(true, CarSize.MINI, true, a, b))
        assertFalse(CarBubble.shouldShow(true, CarSize.FULL, true, a, b))
        // The card opening on what already plays is not news.
        assertFalse(CarBubble.shouldShow(true, CarSize.ULTRA, primed = false, previousKey = null, nextKey = b))
        // The 1 s tick repeating the same title, or nothing playing.
        assertFalse(CarBubble.shouldShow(true, CarSize.ULTRA, true, b, b))
        assertFalse(CarBubble.shouldShow(true, CarSize.ULTRA, true, b, CarBubble.key(" ", "x")))
        // Music starting from silence IS a change.
        assertTrue(CarBubble.shouldShow(true, CarSize.ULTRA, true, null, b))
    }

    @Test
    fun theBubbleIsGoneWithinFiveSecondsAndEntersInAShortMotion() {
        val total = CarBubble.ENTER_MS + CarBubble.HOLD_MS + CarBubble.EXIT_MS
        assertEquals(4_400L, total)
        assertTrue(CarBubble.ENTER_MS in 150L..250L)
        assertTrue(CarBubble.EXIT_MS <= CarBubble.ENTER_MS)
    }

    @Test
    fun theBubbleSitsCentredAboveTheDotAndInsideTheMargins() {
        // px: dot 228 px at (800, 1500), bubble 300 × 80, screen 1080, gap 24.
        val (x, y) = CarBubble.origin(800, 1500, 228, 300, 80, 1080, 100, 100, 80, 24)
        assertEquals(1080 - 100 - 300, x) // centred would be 764: pulled inside
        assertEquals(1500 - 24 - 80, y)
        val (cx, _) = CarBubble.origin(400, 1500, 228, 300, 80, 1080, 100, 100, 80, 24)
        assertEquals(400 + 114 - 150, cx)
        // A dot near the top: the bubble goes below it.
        val (_, below) = CarBubble.origin(400, 90, 228, 300, 80, 1080, 100, 100, 80, 24)
        assertEquals(90 + 228 + 24, below)
    }

    // -- drive detection ------------------------------------------------------

    @Test
    fun theLastVehicleTransitionDecides() {
        val enter = DetectedActivity.IN_VEHICLE to ActivityTransition.ACTIVITY_TRANSITION_ENTER
        val exit = DetectedActivity.IN_VEHICLE to ActivityTransition.ACTIVITY_TRANSITION_EXIT
        val walk = DetectedActivity.WALKING to ActivityTransition.ACTIVITY_TRANSITION_ENTER
        assertEquals(true, CarDriving.verdict(listOf(walk, enter)))
        assertEquals(false, CarDriving.verdict(listOf(enter, exit, walk)))
        assertNull(CarDriving.verdict(listOf(walk)))
        assertNull(CarDriving.verdict(emptyList()))
    }

    // -- the car keyboard -----------------------------------------------------

    @Test
    fun aDrawnLetterAlwaysExtendsTheQueryNowThatTheLimitIsGone() {
        // Before: with « 3 lettres », the 4th letter restarted the query at « R ».
        var q = ""
        for (c in "ANGERFIST") q = CarSearchView.typed(q, c)
        assertEquals("ANGERFIST", q)
        // The only bound is the field's own.
        var long = ""
        repeat(200) { long = CarSearchView.typed(long, 'A') }
        assertEquals(CarSearchView.MAX_QUERY_CHARS, long.length)
    }
}
