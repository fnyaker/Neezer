package fr.neezer.mobile.feature.nowplaying

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The collapsed card's decision, on the JVM (no Compose, no device): which axis
 * a finger took, and what its release asks for.
 *
 * The numbers are the card's own at 1 px/dp, so a px here is a dp:
 * open past 16 dp or at 400 dp/s up, skip past 60 dp or at 600 dp/s sideways
 * (`SwipeRow`'s 60 dp / 600 dp/s, the SPA's 64 px / 0.6 px/ms), a follow capped
 * at 88 dp. The convention (left = next, right = previous, up = open) is
 * Spotify's, YouTube Music's and Apple Music's (`MiniGesture.kt`).
 */
class MiniGestureTest {
    private val limits = MiniLimits(
        openPx = MINI_OPEN_DP.toFloat(),
        openVelocityPx = MINI_FLICK_DP_PER_S.toFloat(),
        skipPx = MINI_SKIP_DP.toFloat(),
        skipVelocityPx = MINI_SKIP_DP_PER_S.toFloat(),
        maxFollowPx = MINI_FOLLOW_DP.toFloat(),
    )
    private val slop = 8f

    @Test
    fun nothingIsDecidedInsideTheSlop() {
        assertNull(miniAxis(5f, -7f, slop))
        assertNull(miniAxis(-8f, 8f, slop))
    }

    @Test
    fun theDominantAxisWinsOnceTheSlopIsCrossed() {
        assertEquals(MiniAxis.Horizontal, miniAxis(-12f, 6f, slop))
        assertEquals(MiniAxis.Vertical, miniAxis(6f, -12f, slop))
        // A perfect diagonal is vertical: a skip needs a clearly sideways finger.
        assertEquals(MiniAxis.Vertical, miniAxis(10f, -10f, slop))
    }

    @Test
    fun aSwipeLeftIsNextAndRightIsPrevious() {
        assertEquals(MiniAction.Next, miniRelease(MiniAxis.Horizontal, -70f, 0f, -100f, 0f, limits))
        assertEquals(MiniAction.Previous, miniRelease(MiniAxis.Horizontal, 70f, 0f, 100f, 0f, limits))
    }

    @Test
    fun aShortSlowSidewaysDragChangesNothing() {
        assertEquals(MiniAction.None, miniRelease(MiniAxis.Horizontal, -40f, 0f, -150f, 0f, limits))
        assertEquals(MiniAction.None, miniRelease(MiniAxis.Horizontal, 40f, 0f, 150f, 0f, limits))
    }

    @Test
    fun aQuickFlickSkipsWhateverTheDistance() {
        assertEquals(MiniAction.Next, miniRelease(MiniAxis.Horizontal, -12f, 0f, -1_200f, 0f, limits))
        assertEquals(MiniAction.Previous, miniRelease(MiniAxis.Horizontal, 12f, 0f, 1_200f, 0f, limits))
    }

    @Test
    fun aFlickBackCancelsEvenPastTheDistance() {
        // Pulled 70 dp left, then thrown back right: the finger changed its mind.
        assertEquals(MiniAction.None, miniRelease(MiniAxis.Horizontal, -70f, 0f, 900f, 0f, limits))
    }

    @Test
    fun aHorizontalGestureNeverOpensAndAVerticalOneNeverSkips() {
        for (vx in listOf(-2_000f, 0f, 2_000f)) {
            val a = miniRelease(MiniAxis.Horizontal, -80f, -200f, vx, -2_000f, limits)
            assertTrue("sideways → $a", a != MiniAction.Open)
        }
        for (vx in listOf(-2_000f, 0f, 2_000f)) {
            val a = miniRelease(MiniAxis.Vertical, -200f, -80f, vx, -2_000f, limits)
            assertEquals(MiniAction.Open, a)
        }
    }

    @Test
    fun aShortPullUpOrAQuickFlickOpensThePlayer() {
        assertEquals(MiniAction.Open, miniRelease(MiniAxis.Vertical, 0f, -16f, 0f, -50f, limits))
        assertEquals(MiniAction.Open, miniRelease(MiniAxis.Vertical, 0f, -4f, 0f, -500f, limits))
        assertEquals(MiniAction.None, miniRelease(MiniAxis.Vertical, 0f, -10f, 0f, -100f, limits))
        // Up, then a clear flick back down: nothing opens.
        assertEquals(MiniAction.None, miniRelease(MiniAxis.Vertical, 0f, -30f, 0f, 600f, limits))
    }

    @Test
    fun theFollowIsOneToOneThenARubberBandThenCapped() {
        assertEquals(-35f, miniFollow(-35f, limits), 0.001f)
        assertEquals(60f, miniFollow(60f, limits), 0.001f)
        assertEquals(60f + 20f * 0.35f, miniFollow(80f, limits), 0.001f)
        assertEquals(-88f, miniFollow(-400f, limits), 0.001f)
        assertEquals(0f, miniFollow(0f, limits), 0.001f)
    }

    /** The release reads the X speed on the same fixed-frame path as the sheet. */
    @Test
    fun theFingerPathReadsASidewaysSpeed() {
        val path = FingerPath()
        path.down(0L)
        for (n in 1..4) path.move(16L * n, Offset(-16f, 0f))
        val vx = path.velocityX()
        assertTrue("a 16 px / 16 ms flick reads ≈ -1 000 px/s, got $vx", vx < -600f)
    }
}
