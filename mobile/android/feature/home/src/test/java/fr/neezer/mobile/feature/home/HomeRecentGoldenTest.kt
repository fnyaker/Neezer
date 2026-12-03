package fr.neezer.mobile.feature.home

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.RecentAlbumData

/**
 * « Écoutés récemment » as `Home.svelte` lays it out: one column of shortcuts
 * up to 380 dp of screen, two on a 412 dp phone. A tap opens the album, a long
 * press its menu. Rendered and VERIFIED; the page holds only the hero and this
 * row, so the shot is the section itself.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h1400dp-xhdpi")
class HomeRecentGoldenTest {
    init {
        HomeGreeting.fixedHour = 9
        HomeGreeting.fixedWeekday = "lundi"
    }

    @get:Rule
    val rule = ScreenGoldenRule()

    private val opened = mutableListOf<String>()
    private val menus = mutableListOf<RecentAlbumData>()

    private fun render() {
        val home = HomeFixtures.home().copy(
            resume = null,
            releases = null,
            artists = emptyList(),
            reco = emptyList(),
            recap = null,
            moods = emptyList(),
            recent = HomeFixtures.recent(),
        )
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                        HomeScreen(
                            state = HomeModel.State(screen = ScreenState.Ready(home), flow = HomeFixtures.flow()),
                            actions = HomeActions(
                                openAlbum = { opened += it },
                                albumMenu = { menus += it },
                            ),
                        )
                    }
                }
            }
        }
        rule.composeRule.waitForIdle()
    }

    @Test
    fun oneColumnAt360() {
        render()
        val c = rule.composeRule
        val first = c.onNodeWithText("Le matin").fetchSemanticsNode().boundsInRoot
        val second = c.onNodeWithText("Un titre").fetchSemanticsNode().boundsInRoot
        assertTrue("one column: the second sleeve is under the first", second.top > first.bottom)
        c.onNodeWithText("Le matin").performScrollTo().performClick()
        assertEquals(listOf("al-1"), opened)
        c.onNodeWithText("Rivages").performScrollTo().performTouchInput { longClick() }
        assertEquals(listOf("al-4"), menus.map { it.id })
        rule.capture("home-ecoutes-recemment-360dp-f1.0.png")
    }

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h1400dp-xhdpi")
    fun twoColumnsAt412() {
        render()
        val c = rule.composeRule
        val first = c.onNodeWithText("Le matin").fetchSemanticsNode().boundsInRoot
        val second = c.onNodeWithText("Un titre").fetchSemanticsNode().boundsInRoot
        assertEquals("two columns: side by side", first.top, second.top, 0.5f)
        assertTrue(second.left > first.right)
        rule.capture("home-ecoutes-recemment-412dp-f1.0.png")
    }
}
