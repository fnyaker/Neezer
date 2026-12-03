package fr.neezer.mobile.feature.nowplaying

import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.feature.trackactions.TrackActions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.AppLink

/**
 * The full player's doors as `MobileNowPlaying.svelte` has them:
 *
 *  * the artist line opens the artist (`ArtistLine`); it used to be plain text;
 *  * « + » opens the playlist picker at once (`openPlaylistPicker`), not the
 *    whole menu with « Ajouter à une playlist » somewhere in it;
 *  * the ⋯ of an episode carries « Marquer cette position » and « Ouvrir le
 *    podcast » (`trackmenu.js#episodeMenu`): the player knows it is playing.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class PlayerDoorsTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val links = mutableListOf<AppLink>()
    private val navigator = object : NzNavigator {
        override fun go(link: AppLink) {
            links += link
        }
        override fun back() = Unit
        override fun openPlayer() = Unit
        override fun openQueue() = Unit
    }

    @After
    fun closeMenu() = TrackActions.close()

    private fun render(port: FakePlayerPort) {
        val model = NowPlayingModel(
            player = port,
            service = FakeService(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
        )
        model.refresh()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                val state by model.state.collectAsState()
                PlayerSurface(
                    state = state,
                    model = model,
                    nav = navigator,
                    lyrics = null,
                    about = null,
                    onClose = {},
                    liveReads = false,
                )
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun theArtistOpensItsPageAndPlusOpensThePicker() {
        render(FakePlayerPort())
        rule.onNodeWithText("Fauve").performClick()
        assertEquals(listOf<AppLink>(AppLink.Artist("42")), links)

        rule.onNodeWithContentDescription("Ajouter à une playlist").performClick()
        val request = TrackActions.currentRequest()
        assertTrue("« + » is the picker, not the menu", request?.picker == true)
    }

    @Test
    fun anEpisodeMenuOffersTheMarkerAndItsShow() {
        val episode = FakePlayerPort.track(key = "ep-1", episode = true).copy(channelId = "show-7")
        render(FakePlayerPort(snapshot = FakePlayerPort.snapshot(current = episode)))
        rule.onNodeWithContentDescription("Plus d'options").performClick()
        val context = TrackActions.currentRequest()?.context
        assertEquals("show-7", context?.channelId)
        assertTrue(context?.episodePlaying == true)
        assertTrue("« Marquer cette position » is offered", context?.markPosition != null)
        // The episode's names are not an artist's page.
        TrackActions.close()
        rule.onNodeWithText("Fauve").performClick()
        assertNull(links.firstOrNull())
    }
}
