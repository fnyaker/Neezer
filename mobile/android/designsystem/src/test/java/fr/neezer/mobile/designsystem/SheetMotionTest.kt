package fr.neezer.mobile.designsystem

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * The sheet ENTERS when it is composed and LEAVES before it goes (P4: 280 ms in,
 * 200 ms out, from the bottom edge), at the three motion levels.
 *
 * Reported 2026-12-04: every pane over the player (queue, words, « À propos »,
 * the lyric card) popped up in one frame and vanished in one. Two causes, one per
 * half: `AnimatedVisibility(visible = true)` shows its content WITHOUT animation
 * on first composition, and the host removed the pane from the tree in one frame,
 * so no exit could play.
 *
 * **How a slide is seen here.** `slideInVertically` offsets the pane's
 * placement, which `getUnclippedBoundsInRoot` DOES see (measured: the block's
 * top 816 → 660 → 628.5 → 624 dp at 66 / 166 / 366 / 766 ms), so the entrance
 * is asserted on the bounds, and the landed pane once more on PIXELS (NATIVE
 * graphics: the block is drawn where it lives). Drawing the window mid-flight
 * stalled the animation under Robolectric, so pixels are read only once it is
 * over. The exit is asserted on the tree: the pane is still composed in the
 * middle of its 200 ms, and gone once they are over. The clock is advanced
 * explicitly (`autoAdvance = false`), no sleep.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class SheetMotionTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val block = Color(0xFFFF0000)

    /** The colour drawn at the centre of the block's LAYOUT place, in the window. */
    private fun blockCentre(): Color {
        val view = rule.activity.window.decorView
        val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        // The LAYOUT place (a layer's translation is not in it): where the block
        // lives once the pane has landed. The root is the window here.
        val bounds = rule.onNodeWithTag("block").getUnclippedBoundsInRoot()
        val density = rule.activity.resources.displayMetrics.density
        val x = ((bounds.left + bounds.right).value / 2f * density).toInt()
        val y = ((bounds.top + bounds.bottom).value / 2f * density).toInt()
        val root = IntArray(2).also { rule.activity.findViewById<android.view.View>(android.R.id.content).getLocationInWindow(it) }
        return bitmap.asImageBitmap().toPixelMap()[x + root[0], y + root[1]]
    }

    private fun Color.isBlock() = abs(red - 1f) < 0.02f && green < 0.02f && blue < 0.02f

    private fun mountSheet(level: NzMotionLevel) {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = level) {
                Box(Modifier.fillMaxSize()) {
                    NzSheet(visible = true, onDismiss = {}) {
                        Box(Modifier.fillMaxWidth().height(160.dp).background(block).testTag("block"))
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    /** The block's LAYOUT top: `slideInVertically` offsets the placement, which the bound sees. */
    private fun blockTop(): Float = rule.onNodeWithTag("block").getUnclippedBoundsInRoot().top.value

    @Test
    fun aSheetComposedVisibleSlidesInFromTheBottomAtFull() {
        mountSheet(NzMotionLevel.Full)
        rule.mainClock.advanceTimeBy(16)
        val early = blockTop()
        // Measured: the slide starts on the second or third frame and lands by
        // ~370 ms (top 816 → 660 → 628.5 → 624 dp at 66 / 166 / 366 / 766 ms).
        rule.mainClock.advanceTimeBy(1_000)
        val landed = blockTop()
        assertTrue("at 16 ms the pane is still below its place ($early dp vs $landed dp)", early > landed + 100f)
        assertTrue("the landed pane is in the window (${landed} dp)", landed < 800f)
        assertTrue("and its block is drawn where it lives (got ${blockCentre()})", blockCentre().isBlock())
    }

    @Test
    fun aSheetIsInPlaceInItsFirstFrameAtEco() {
        mountSheet(NzMotionLevel.Off)
        rule.mainClock.advanceTimeBy(16)
        val first = blockCentre()
        assertTrue("eco plays nothing: the pane is in place at once (got $first)", first.isBlock())
    }

    @Test
    fun reducedMotionDoesNotSlideThePane() {
        mountSheet(NzMotionLevel.Reduced)
        rule.mainClock.advanceTimeBy(16)
        val first = blockCentre()
        assertTrue("reduced motion removes the displacement (M14), got $first", first.isBlock())
    }

    private var target by mutableStateOf<String?>(null)

    private fun mountHost(level: NzMotionLevel) {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = level) {
                Box(Modifier.fillMaxSize()) {
                    NzSheetHost(target = target) { pane ->
                        NzSheet(visible = true, onDismiss = { target = null }) {
                            Box(Modifier.fillMaxWidth().height(120.dp).testTag("pane-$pane"))
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    /** A state write from the test thread, composed and applied (not a clock). */
    private fun set(pane: String?) {
        target = pane
        rule.waitForIdle()
    }

    @Test
    fun theHostKeepsALeavingPaneUntilItsExitHasPlayed() {
        target = "queue"
        mountHost(NzMotionLevel.Full)
        rule.mainClock.advanceTimeBy(600)
        rule.onNodeWithTag("pane-queue").assertExists()

        set(null)
        rule.mainClock.advanceTimeBy(100)
        rule.onNodeWithTag("pane-queue").assertExists()
        rule.mainClock.advanceTimeBy(NzDur.SheetOut.toLong() + 200)
        rule.onAllNodesWithTag("pane-queue").fetchSemanticsNodes().let {
            assertEquals("the pane leaves the tree once its 200 ms exit is over", 0, it.size)
        }
    }

    @Test
    fun aPaneReopenedWhileLeavingStaysAndIsTheSameNode() {
        target = "about"
        mountHost(NzMotionLevel.Full)
        rule.mainClock.advanceTimeBy(600)
        set(null)
        rule.mainClock.advanceTimeBy(80)
        set("about")
        rule.mainClock.advanceTimeBy(800)
        assertEquals(1, rule.onAllNodesWithTag("pane-about").fetchSemanticsNodes().size)
    }

    @Test
    fun switchingPanesLetsTheOldOneLeaveWhileTheNewOneEnters() {
        target = "lyrics"
        mountHost(NzMotionLevel.Full)
        rule.mainClock.advanceTimeBy(600)
        set("card")
        rule.mainClock.advanceTimeBy(80)
        rule.onNodeWithTag("pane-lyrics").assertExists()
        rule.onNodeWithTag("pane-card").assertExists()
        rule.mainClock.advanceTimeBy(800)
        assertEquals(0, rule.onAllNodesWithTag("pane-lyrics").fetchSemanticsNodes().size)
        rule.onNodeWithTag("pane-card").assertExists()
    }

    @Test
    fun atEcoTheLeavingPaneIsGoneOnTheNextFrames() {
        target = "queue"
        mountHost(NzMotionLevel.Off)
        rule.mainClock.advanceTimeBy(32)
        rule.onNodeWithTag("pane-queue").assertExists()
        set(null)
        rule.mainClock.advanceTimeBy(48)
        assertEquals(0, rule.onAllNodesWithTag("pane-queue").fetchSemanticsNodes().size)
    }

    @Test
    fun aSheetOpenedInsideAHostedPaneDrivesItself() {
        var inner: NzSheetPresence? = NzSheetPresence()
        target = "about"
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                NzSheetHost(target = target) {
                    NzSheet(visible = true, onDismiss = {}) {
                        inner = LocalNzSheetPresence.current
                    }
                }
            }
        }
        rule.waitForIdle()
        assertNull("the pane's content does not see the host's presence", inner)
    }

    private var window by mutableStateOf(false)

    /**
     * A sheet in its own window (`NzSheetWindow`: the Flow's picker, « Qui
     * peut… ») closed the window on the frame `visible` turned false: no exit.
     * The window now stays until the exit has ended, and only then leaves.
     */
    @Test
    fun aSheetWindowStaysOpenWhileItsSheetLeaves() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                NzSheetWindow(visible = window, onDismiss = { window = false }) {
                    Box(Modifier.fillMaxWidth().height(120.dp).testTag("window-pane"))
                }
            }
        }
        rule.waitForIdle()
        assertEquals("closed: no window at all", 0, rule.onAllNodesWithTag("window-pane").fetchSemanticsNodes().size)
        window = true
        frames(600)
        rule.onNodeWithTag("window-pane").assertExists()

        window = false
        frames(100)
        rule.onNodeWithTag("window-pane").assertExists()
        frames(NzDur.SheetOut.toLong() + 200)
        assertEquals("the window closes once the exit is over", 0, rule.onAllNodesWithTag("window-pane").fetchSemanticsNodes().size)
    }

    /**
     * The window's content is composed once the Dialog's window is attached,
     * which needs the main looper: advancing the clock in one block let the
     * entrance start only at its end. Frame by frame, idle in between.
     */
    private fun frames(ms: Long) {
        var t = 0L
        while (t < ms) {
            rule.mainClock.advanceTimeByFrame()
            rule.waitForIdle()
            t += 16
        }
    }
}
