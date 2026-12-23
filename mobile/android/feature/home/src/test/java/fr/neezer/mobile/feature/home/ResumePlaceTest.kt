package fr.neezer.mobile.feature.home

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.ScreenState
import uniffi.nz_ffi.PositionInfo

/**
 * « Reprendre » follows the player (N13): its second stayed at the one of the load
 * (0:42 for the whole visit). One read a second, none while nothing can be seen to move.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class ResumePlaceTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var live by mutableStateOf(true)
    private var reads = 0
    private var second = 60.0
    private var playing = true

    private fun host() {
        rule.mainClock.autoAdvance = false
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Off) {
                Column(Modifier.fillMaxSize().background(Sillon.colors.bg).verticalScroll(rememberScrollState())) {
                    HomeScreen(
                        state = HomeModel.State(screen = ScreenState.Ready(HomeFixtures.home()), flow = HomeFixtures.flow()),
                        actions = HomeActions(),
                        place = ResumePlace(live = live, turn = "t", read = {
                            reads += 1
                            PositionInfo(second, 210.0, 210.0, playing)
                        }),
                    )
                }
            }
        }
        rule.mainClock.advanceTimeBy(100)
    }

    @Test
    fun theClockFollowsThePlayerOnceASecond() {
        host()
        rule.onNodeWithText("1:00 · 3:30").assertExists()
        second = 65.0
        rule.mainClock.advanceTimeBy(5_000)
        rule.onNodeWithText("1:05 · 3:30").assertExists()
        println("MEASURE n13: $reads lectures en 5 s")
        assertTrue("$reads reads in 5 s", reads in 5..7)
    }

    @Test
    fun aHiddenPageAsksNothing() {
        live = false
        host()
        rule.mainClock.advanceTimeBy(5_000)
        assertEquals(0, reads)
    }

    @Test
    fun aPausedTitleIsReadOnce() {
        playing = false
        host()
        rule.mainClock.advanceTimeBy(5_000)
        assertEquals(1, reads)
    }

    /**
     * W18: nothing to resume, no card (`HomeHero.svelte#resume`); a title started
     * from the page does not bring one under the finger, the next visit does.
     */
    @Test
    fun theCardIsThereOnlyWithSomethingToResumeAndNeverArrivesUnderTheFinger() {
        val card = HomeFixtures.home().resume
        var home by mutableStateOf(HomeFixtures.home().copy(resume = null))
        var turn by mutableStateOf<Any?>(null)
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Off) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    HomeScreen(
                        state = HomeModel.State(screen = ScreenState.Ready(home), flow = HomeFixtures.flow()),
                        actions = HomeActions(),
                        place = ResumePlace(live = live, turn = turn, read = { PositionInfo(second, 210.0, 210.0, playing) }),
                    )
                }
            }
        }
        rule.mainClock.autoAdvance = false
        fun beat() {
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(200)
            rule.waitForIdle()
        }
        beat()
        rule.onNodeWithTag(HOME_RESUME_TAG).assertDoesNotExist()
        val before = rule.onNodeWithText("Par style").getUnclippedBoundsInRoot().top

        turn = "a title"
        home = home.copy(resume = card)
        beat()
        rule.onNodeWithTag(HOME_RESUME_TAG).assertDoesNotExist()
        assertEquals(before, rule.onNodeWithText("Par style").getUnclippedBoundsInRoot().top)

        live = false
        beat()
        live = true
        beat()
        rule.onNodeWithTag(HOME_RESUME_TAG).assertExists()
        println("MEASURE w18: « Par style » à $before sans carte, ${rule.onNodeWithText("Par style").getUnclippedBoundsInRoot().top} avec")

        // Emptied while the page is open: the last words stay, the page does not jump.
        home = home.copy(resume = null)
        beat()
        rule.onNodeWithTag(HOME_RESUME_TAG).assertExists()
    }

    /** N17: at 200 % the « Découverte » chip was a 12 dp sliver with half a letter. */
    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi", fontScale = 2f)
    fun theTuneChipIsAFullTargetAt200Percent() {
        host()
        val chip = rule.onNode(hasContentDescription("Découverte : ", substring = true) and hasClickAction())
        chip.assertHeightIsAtLeast(48.dp)
        val px = chip.fetchSemanticsNode().boundsInRoot
        val width = px.width / rule.density.density
        println("MEASURE n17: puce « Découverte » $width dp à 200 %")
        assertTrue("$width dp wide", width >= 48f)
        assertTrue("inside the page", px.right <= 360 * rule.density.density)
    }
}
