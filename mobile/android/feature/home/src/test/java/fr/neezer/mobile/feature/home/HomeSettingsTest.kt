package fr.neezer.mobile.feature.home

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.Sillon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The Flow's settings live IN its card: it grows around them frame by frame and
 * shrinks back, and the slider let go between two presets glides to the nearest.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class HomeSettingsTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var state by mutableStateOf(
        HomeModel.State(
            screen = ScreenState.Ready(HomeFixtures.home()),
            styles = HomeFixtures.styles(),
            chosen = listOf("Techno", "House"),
            flow = HomeFixtures.flow(),
        ),
    )
    private val levels = mutableListOf<Double>()

    private fun host(motion: NzMotionLevel) {
        rule.setContent {
            NzTheme(motion = motion) {
                Column(Modifier.fillMaxSize().background(Sillon.colors.bg).verticalScroll(rememberScrollState())) {
                    HomeScreen(
                        state = state,
                        actions = HomeActions(
                            tune = { state = state.copy(tuneOpen = it) },
                            discovery = {
                                levels += it
                                state = state.copy(flow = state.flow!!.copy(level = it))
                            },
                        ),
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun hero() = rule.onNodeWithTag(HOME_HERO_TAG).getUnclippedBoundsInRoot().let { it.bottom.value - it.top.value }

    private fun chip() = rule.onNode(hasContentDescription("Réglages du Flow : ", substring = true) and hasClickAction())

    /** Each frame of the opening or the closing: the card's height, never a jump. */
    private fun heights(until: Float?): List<Float> {
        val seen = mutableListOf(hero())
        repeat(FRAMES) {
            rule.mainClock.advanceTimeByFrame()
            seen += hero()
        }
        until?.let { assertEquals("back to what it was", it, seen.last(), 0.6f) }
        return seen
    }

    @Test
    fun theCardGrowsAroundItsSettingsAndShrinksBack() {
        host(NzMotionLevel.Full)
        val shut = hero()
        rule.onNodeWithTag(HOME_DISCOVERY_TAG).assertDoesNotExist()
        rule.mainClock.autoAdvance = false

        chip().performClick()
        val opening = heights(null)
        val grown = opening.last() - shut
        val step = opening.zipWithNext { a, b -> b - a }
        println("MEASURE hero: $shut dp -> ${opening.last()} dp, plus grand pas ${step.max()} dp")
        assertTrue("the settings are inside the card ($grown dp)", grown > 150f)
        assertTrue("it only grows", step.all { it >= -0.6f })
        assertTrue("no frame holds the whole growth (${step.max()} of $grown)", step.max() < grown * 0.4f)
        rule.onNodeWithTag(HOME_DISCOVERY_TAG).assertExists()
        rule.onNodeWithText("STYLES").assertExists()

        chip().performClick()
        val closing = heights(shut).zipWithNext { a, b -> a - b }
        assertTrue("no frame drops it whole (${closing.max()} of $grown)", closing.max() < grown * 0.4f)
        rule.onNodeWithTag(HOME_DISCOVERY_TAG).assertDoesNotExist()
    }

    /** The glide itself is the slider's (`NzSliderMotionTest`). */
    @Test
    fun letGoBetweenTwoPresetsTheNearestIsSavedOnce() {
        state = state.copy(tuneOpen = true)
        host(NzMotionLevel.Full)
        rule.onNodeWithTag(HOME_DISCOVERY_TAG).performSemanticsAction(SemanticsActions.SetProgress) { it(0.7f) }
        rule.waitForIdle()
        assertEquals("the nearest preset is saved, once", listOf(0.625), levels)
        val now = rule.onNodeWithTag(HOME_DISCOVERY_TAG).fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo].current
        assertEquals(0.625f, now, 0.002f)
    }

    /** N17: at 200 % the chip was a 12 dp sliver with half a letter. */
    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi", fontScale = 2f)
    fun theTuneChipIsAFullTargetAt200Percent() {
        host(NzMotionLevel.Off)
        chip().assertHeightIsAtLeast(48.dp)
        val px = chip().fetchSemanticsNode().boundsInRoot
        val width = px.width / rule.density.density
        println("MEASURE n17: puce des réglages $width dp à 200 %")
        assertTrue("$width dp wide", width >= 48f)
        assertTrue("inside the page", px.right <= 360 * rule.density.density)
    }

    private companion object {
        /** Past the longest of the two motions (a quarter of a second, then the spring's tail). */
        const val FRAMES = 60
    }
}
