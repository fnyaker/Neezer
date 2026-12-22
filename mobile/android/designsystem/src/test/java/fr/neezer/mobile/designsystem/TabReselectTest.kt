package fr.neezer.mobile.designsystem

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Re-tapping the tab shown brings THAT page back to its top, and only that
 * page: the shell's bar names the tab ([NzTabReselect.reselect]) and each page
 * listens for its own name. Before, the tap did nothing (`TabBarHost` animated
 * the pager to the page it was already on).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class TabReselectTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun lazyPage(level: NzMotionLevel): LazyListState {
        val state = LazyListState()
        rule.setContent {
            NzTheme(motion = level) {
                NzScrollTopOnReselect(NzTabReselect.LIBRARY, state)
                LazyColumn(state = state, modifier = Modifier.fillMaxSize().testTag("page")) {
                    items(400) { Box(Modifier.height(56.dp)) }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("page").performScrollToIndex(250)
        rule.waitForIdle()
        assertEquals(250, state.firstVisibleItemIndex)
        return state
    }

    @Test
    fun anotherTabsReselectLeavesThePageWhereItIs() {
        val state = lazyPage(NzMotionLevel.Full)
        NzTabReselect.reselect(NzTabReselect.HOME)
        rule.waitForIdle()
        assertEquals(250, state.firstVisibleItemIndex)
    }

    @Test
    fun itsOwnReselectGlidesBackToTheTop() {
        val state = lazyPage(NzMotionLevel.Full)
        NzTabReselect.reselect(NzTabReselect.LIBRARY)
        rule.waitForIdle()
        assertEquals(0, state.firstVisibleItemIndex)
        assertEquals(0, state.firstVisibleItemScrollOffset)
    }

    @Test
    fun ecoJumpsBackToTheTop() {
        val state = lazyPage(NzMotionLevel.Off)
        NzTabReselect.reselect(NzTabReselect.LIBRARY)
        rule.waitForIdle()
        assertEquals(0, state.firstVisibleItemIndex)
    }

    @Test
    fun aColumnPageGoesBackToTheTopToo() {
        val scroll = ScrollState(0)
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Full) {
                NzScrollTopOnReselect(NzTabReselect.HOME, scroll)
                Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
                    repeat(60) { Box(Modifier.height(56.dp)) }
                }
            }
        }
        rule.waitForIdle()
        rule.runOnIdle { runBlocking { scroll.scrollTo(2_000) } }
        rule.waitForIdle()
        assertTrue("scrolled: ${scroll.value}", scroll.value > 0)
        NzTabReselect.reselect(NzTabReselect.HOME)
        rule.waitForIdle()
        assertEquals(0, scroll.value)
    }

    /**
     * A finger on the list stops the glide, not the listening: the next re-tap
     * still goes to the top. Old: the cancellation left `collect`, for good.
     */
    @Test
    fun aGlideStoppedByAFingerLeavesTheNextReselectAlive() {
        val state = lazyPage(NzMotionLevel.Full)
        rule.mainClock.autoAdvance = false
        NzTabReselect.reselect(NzTabReselect.LIBRARY)
        repeat(3) { rule.mainClock.advanceTimeByFrame() }
        assertTrue("gliding", state.isScrollInProgress)
        rule.onNodeWithTag("page").performTouchInput {
            down(center)
            moveBy(androidx.compose.ui.geometry.Offset(0f, -200f))
        }
        repeat(3) { rule.mainClock.advanceTimeByFrame() }
        rule.onNodeWithTag("page").performTouchInput { up() }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertTrue("the finger stopped it at ${state.firstVisibleItemIndex}", state.firstVisibleItemIndex > 0)

        NzTabReselect.reselect(NzTabReselect.LIBRARY)
        rule.waitForIdle()
        assertEquals(0, state.firstVisibleItemIndex)
    }
}
