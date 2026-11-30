package fr.neezer.mobile.feature.nowplaying

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.util.VelocityTracker
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **The sheet's fling speed is read on the finger's path, not on a position
 * local to the sheet that follows it.**
 *
 * The field report: closing the player needed "un énorme swipe". On a device a
 * frame runs between two moves, so the sheet (which follows the finger 1:1) has
 * moved under the finger before the next event: its LOCAL position is the same
 * every time. Fed with it, the tracker read ≈ 0 px/s and only the distance could
 * close the player. A Robolectric injection cannot hold that case honestly (each
 * `performTouchInput` block restarts its event clock — P2's own note), so the
 * frame-of-reference rule is held here, on the JVM, with the numbers of a flick:
 * 24 dp every 16 ms at 2.625 px/dp ≈ 3 937 px/s, i.e. ≈ 1 500 dp/s.
 */
class FingerPathTest {
    private val stepPx = 63f // 24 dp at 2.625 px/dp
    private val flingPx = 125f * 2.625f // DISMISS_VELOCITY in px/s

    @Test
    fun aFlickReadOnTheFingersPathIsAFling() {
        val path = FingerPath()
        path.down(0L)
        for (n in 1..4) path.move(16L * n, Offset(0f, stepPx))
        val velocity = path.velocityY()
        println("MEASURE finger path: flick velocity = ${"%.0f".format(velocity)} px/s (fling at $flingPx)")
        assertTrue("a 1 500 dp/s flick must read above the fling speed, got $velocity", velocity > flingPx)
    }

    /** What the old code measured: the local position of a node that follows the finger. */
    @Test
    fun theLocalPositionOfASheetThatFollowsTheFingerCarriesNoSpeed() {
        val old = VelocityTracker()
        old.addPosition(0L, Offset(180f, 100f))
        for (n in 1..4) old.addPosition(16L * n, Offset(180f, 100f)) // the sheet moved WITH the finger
        val velocity = old.calculateVelocity().y.let { if (it.isNaN()) 0f else it }
        println("MEASURE finger path: old local reading = ${"%.0f".format(velocity)} px/s")
        assertTrue("the old reading is ≈ 0 ($velocity): the reason a flick did not close", velocity < flingPx)
    }

    @Test
    fun aSecondGestureStartsFromNothing() {
        val path = FingerPath()
        path.down(0L)
        for (n in 1..4) path.move(16L * n, Offset(0f, stepPx))
        path.down(1_000L)
        path.move(1_300L, Offset(0f, 2f))
        val velocity = path.velocityY()
        assertTrue("a slow second gesture is slow ($velocity)", velocity < flingPx)
    }
}
