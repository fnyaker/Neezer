package fr.neezer.mobile.feature.nowplaying

import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.unit.dp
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

    private fun render(port: FakePlayerPort): NowPlayingModel {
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
        return model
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

    /**
     * « Alpha feat. Beta »: the name tapped is the artist opened
     * (`ArtistLine.svelte`, one button per credit), and the ⋯ menu's row carries
     * both credits, so « Aller à l'artiste » offers each.
     */
    @Test
    fun eachCreditedNameOpensItsOwnArtist() {
        val duo = FakePlayerPort.track().copy(
            artists = "Alpha feat. Beta",
            artistId = "27",
            artistRefs = listOf(
                uniffi.nz_ffi.MenuPerson(id = "27", name = "Alpha"),
                uniffi.nz_ffi.MenuPerson(id = "75", name = "Beta"),
            ),
        )
        render(FakePlayerPort(snapshot = FakePlayerPort.snapshot(current = duo)))
        rule.onNodeWithText("Alpha feat. Beta").performTouchInput { click(Offset(right - 3f, centerY)) }
        rule.waitForIdle()
        assertEquals(listOf<AppLink>(AppLink.Artist("75")), links)
        rule.onNodeWithText("Alpha feat. Beta").performTouchInput { click(Offset(3f, centerY)) }
        rule.waitForIdle()
        assertEquals(listOf<AppLink>(AppLink.Artist("75"), AppLink.Artist("27")), links)

        rule.onNodeWithContentDescription("Plus d'options").performClick()
        val row = TrackActions.currentRequest()?.row
        assertEquals(listOf("27", "75"), row?.artistRefs?.map { it.id })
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

    /**
     * The title opens its album, so it is a door: 48 dp tall whatever its glyphs.
     * The judge measured it on the release APK at 67x42 dp for « Soleil » and
     * 48 dp for « Étoile demain » (run 47306626875, `09-lecteur-suivant`): the
     * line's height followed the accent on the capital, so the artist line moved
     * by 6 dp from one title to the next and a short title fell under the floor.
     */
    @Test
    fun theTitleIsAFullTargetWhateverItsGlyphs() {
        val port = FakePlayerPort(snapshot = FakePlayerPort.snapshot(current = FakePlayerPort.track(title = "Soleil")))
        val model = render(port)
        fun height(title: String) = rule.onNodeWithText(title).getUnclippedBoundsInRoot().let { it.bottom - it.top }
        val short = height("Soleil")
        port.snapshot = FakePlayerPort.snapshot(current = FakePlayerPort.track(key = "9002", title = "Étoile demain"))
        model.refresh()
        rule.waitForIdle()
        val heights = listOf(short, height("Étoile demain"))
        heights.forEach { assertTrue("title is $it tall, under 48 dp", it >= 48.dp) }
        assertEquals("the title line keeps one height", heights[0], heights[1])
    }
}
