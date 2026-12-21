package fr.neezer.mobile.feature.nowplaying

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The collapsed card's gestures on a real Compose host (Robolectric): the same
 * chain as `MiniPlayer` — `clickable` THEN [miniCardGestures] — with every door
 * counted, so each case proves both what happened and what did not.
 *
 * The card's model is the process's one player (no port to count on a host), so
 * the doors are counted here, on the modifier `MiniPlayer` wires to
 * `model.next()` / `model.prev()` / the open callback; `MiniPlayerMotionTest`
 * holds the card itself (the name tap, the follow).
 *
 * Distances are injected as dp + the platform's slop (Compose's own rule: the
 * gesture moves only by what is past the slop), at a slow 50 ms per step unless
 * the case is a flick.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class MiniCardGestureTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    private var taps = 0
    private var opens = 0
    private var nexts = 0
    private var previous = 0

    private fun card(canSkip: Boolean = true) {
        rule.setContent(fontScale = 1f) {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    Column {
                        Box(Modifier.fillMaxWidth().height(300.dp))
                        val swipe = remember { MiniSwipe() }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(64.dp)
                                .testTag(CARD)
                                .semantics { contentDescription = "Lecteur" }
                                .clickable { taps++ }
                                .miniCardGestures(
                                    swipe = swipe,
                                    canSkip = canSkip,
                                    onOpen = { opens++ },
                                    onNext = { nexts++ },
                                    onPrevious = { previous++ },
                                ),
                        )
                    }
                }
            }
        }
    }

    private fun settle() {
        rule.composeRule.mainClock.advanceTimeBy(500)
        rule.composeRule.waitForIdle()
    }

    private fun drag(dxDp: Float, dyDp: Float, steps: Int = 8, stepMs: Long = 50) {
        rule.composeRule.onNodeWithTag(CARD).performTouchInput {
            val slop = viewConfiguration.touchSlop
            val sx = if (dxDp == 0f) 0f else Math.signum(dxDp) * slop
            val sy = if (dyDp == 0f) 0f else Math.signum(dyDp) * slop
            down(center)
            // `moveBy` itself advances the clock: `delayMillis` IS the step (an
            // `advanceEventTime` beside it made a "flick" three times slower).
            moveBy(Offset(sx, sy), delayMillis = stepMs)
            repeat(steps) {
                moveBy(Offset(dxDp.dp.toPx() / steps, dyDp.dp.toPx() / steps), delayMillis = stepMs)
            }
            up()
        }
        settle()
    }

    private fun counts() = listOf(taps, opens, nexts, previous)

    @Test
    fun aTapIsTheCardsTapAndNothingElse() {
        card()
        rule.composeRule.onNodeWithTag(CARD).performClick()
        rule.composeRule.waitForIdle()
        assertEquals("tap, open, next, previous", listOf(1, 0, 0, 0), counts())
    }

    @Test
    fun aSwipeLeftIsNextOnce() {
        card()
        drag(-80f, 0f)
        assertEquals("tap, open, next, previous", listOf(0, 0, 1, 0), counts())
    }

    @Test
    fun aSwipeRightIsPreviousOnce() {
        card()
        drag(80f, 0f)
        assertEquals("tap, open, next, previous", listOf(0, 0, 0, 1), counts())
    }

    @Test
    fun aShortSlowSidewaysDragDoesNothing() {
        card()
        // 30 dp in 400 ms ≈ 75 dp/s: under 60 dp AND under 600 dp/s.
        drag(-30f, 0f)
        assertEquals("tap, open, next, previous", listOf(0, 0, 0, 0), counts())
    }

    @Test
    fun aQuickSidewaysFlickSkips() {
        card()
        // 24 dp in 2 × 8 ms ≈ 1 500 dp/s: the speed decides, not the distance.
        drag(-24f, 0f, steps = 2, stepMs = 8)
        assertEquals("tap, open, next, previous", listOf(0, 0, 1, 0), counts())
    }

    @Test
    fun aPullUpOpensAndAPullDownDoesNothing() {
        card()
        drag(0f, 40f)
        assertEquals("down: tap, open, next, previous", listOf(0, 0, 0, 0), counts())
        drag(0f, -40f)
        assertEquals("up: tap, open, next, previous", listOf(0, 1, 0, 0), counts())
    }

    @Test
    fun aMostlyVerticalSwipeOpensAndNeverSkips() {
        card()
        // 30 dp sideways inside 90 dp up: the dominant axis is vertical.
        drag(-30f, -90f)
        assertEquals("tap, open, next, previous", listOf(0, 1, 0, 0), counts())
    }

    @Test
    fun aMostlySidewaysSwipeSkipsAndNeverOpens() {
        card()
        // 30 dp up inside 90 dp left: the dominant axis is horizontal.
        drag(-90f, -30f)
        assertEquals("tap, open, next, previous", listOf(0, 0, 1, 0), counts())
    }

    @Test
    fun anEmptyCardNeverSkipsButStillOpens() {
        card(canSkip = false)
        drag(-80f, 0f)
        assertEquals("sideways: tap, open, next, previous", listOf(0, 0, 0, 0), counts())
        drag(0f, -40f)
        assertEquals("up: tap, open, next, previous", listOf(0, 1, 0, 0), counts())
    }

    private companion object {
        const val CARD = "mini-card"
    }
}
