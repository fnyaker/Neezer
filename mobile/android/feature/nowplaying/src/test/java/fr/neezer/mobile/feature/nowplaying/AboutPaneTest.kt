package fr.neezer.mobile.feature.nowplaying

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * « À propos » on an EPISODE is its panel (`MobileNowPlaying.svelte` mounts
 * `PodcastEpisodePanel` for a podcast): the player hands the shell's door the
 * episode's key and its show. Fails on the old player, which drew the music
 * panel (credits, « Titres similaires ») for an episode too.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class AboutPaneTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val navigator = object : NzNavigator {
        override fun go(link: uniffi.nz_ffi.AppLink) = Unit
        override fun back() = Unit
        override fun openPlayer() = Unit
        override fun openQueue() = Unit
    }

    private val opened = mutableListOf<Pair<String, String?>>()

    @After
    fun forgetTheDoor() {
        NowPlayingDoors.episodePanel = null
    }

    private fun install() {
        NowPlayingDoors.episodePanel = { id, channel, _, _ ->
            opened += id to channel
            Text("panneau de l'épisode")
        }
    }

    @Test
    fun anEpisodeOpensItsPanelWithItsShow() {
        install()
        val episode = FakePlayerPort.track(key = "ep-7", episode = true, albumId = "show-3")
            .copy(channelId = "chan-9")
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                AboutPane(now = episode, about = null, player = NoPlayerPort, nav = navigator, onClose = {})
            }
        }
        rule.waitForIdle()
        assertEquals(listOf("ep-7" to "chan-9"), opened.distinct())
        assertEquals(1, rule.onAllNodesWithText("panneau de l'épisode").fetchSemanticsNodes().size)
    }

    @Test
    fun anEpisodeWithoutAChannelFallsBackToItsShowId() {
        install()
        val episode = FakePlayerPort.track(key = "ep-8", episode = true, albumId = "show-3")
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                AboutPane(now = episode, about = null, player = NoPlayerPort, nav = navigator, onClose = {})
            }
        }
        rule.waitForIdle()
        assertEquals(listOf("ep-8" to "show-3"), opened.distinct())
    }

    @Test
    fun aTitleKeepsTheMusicPanel() {
        install()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                AboutPane(now = FakePlayerPort.track(), about = null, player = NoPlayerPort, nav = navigator, onClose = {})
            }
        }
        rule.waitForIdle()
        assertEquals(emptyList<Pair<String, String?>>(), opened)
        assertEquals(0, rule.onAllNodesWithText("panneau de l'épisode").fetchSemanticsNodes().size)
    }
}
