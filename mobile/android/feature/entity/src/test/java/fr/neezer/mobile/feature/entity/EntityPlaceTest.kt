package fr.neezer.mobile.feature.entity

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.Sillon
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** « Retour » on an artist or an album: the rows the person was reading. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class EntityPlaceTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var away by mutableStateOf(false)
    private val rows = FakeRows((0 until 60).map { EntityFixtures.row("Titre $it", it) })

    /** `NavHost`'s own arrangement: a page left is disposed, its saveables are kept. */
    private fun host(page: @Composable () -> Unit) {
        rule.setContent {
            val holder = rememberSaveableStateHolder()
            NzTheme(motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    if (!away) holder.SaveableStateProvider("page") { page() }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun leave() {
        away = true
        rule.waitForIdle()
    }

    private fun back() {
        away = false
        rule.waitForIdle()
    }

    private fun artist(tab: ArtistTab, loaded: Boolean = true) = ArtistModel.State(
        id = EntityFixtures.ARTIST_DEEZER,
        screen = if (loaded) ScreenState.Ready(EntityFixtures.artist()) else ScreenState.Loading,
        tab = tab,
        discography = EntityFixtures.discography(),
        tracks = if (loaded) ScreenState.Ready(rows) else ScreenState.Loading,
    )

    @Test
    fun anArtistsTitlesAreWhereTheyWere() {
        host { ArtistScreen(state = artist(ArtistTab.Tracks), actions = ArtistActions()) }
        rule.onNodeWithTag(ARTIST_LIST_TAG).performScrollToIndex(36)
        rule.onNodeWithText("Titre 35").assertExists()
        leave()
        back()
        rule.onNodeWithText("Titre 35").assertExists()
        rule.onNodeWithText("Titre 0").assertDoesNotExist()
    }

    /** The model was let go (a long chain, a process that died): the page is read again. */
    @Test
    fun aPageReadAgainStillLandsOnItsRows() {
        var loaded by mutableStateOf(true)
        host { ArtistScreen(state = artist(ArtistTab.Tracks, loaded), actions = ArtistActions()) }
        rule.onNodeWithTag(ARTIST_LIST_TAG).performScrollToIndex(36)
        leave()
        loaded = false
        back()
        loaded = true
        rule.waitForIdle()
        rule.onNodeWithText("Titre 35").assertExists()
    }

    @Test
    fun anotherTabStillStartsAtItsTop() {
        var tab by mutableStateOf(ArtistTab.Tracks)
        host { ArtistScreen(state = artist(tab), actions = ArtistActions()) }
        rule.onNodeWithTag(ARTIST_LIST_TAG).performScrollToIndex(36)
        tab = ArtistTab.Overview
        rule.waitForIdle()
        rule.onNodeWithText("Dernières sorties").assertExists()
        tab = ArtistTab.Tracks
        rule.waitForIdle()
        rule.onNodeWithText("Titre 0").assertExists()
    }

    @Test
    fun anAlbumReadFromItsCopyLandsOnItsRows() {
        var loaded by mutableStateOf(true)
        host {
            AlbumScreen(
                state = AlbumModel.State(
                    id = EntityFixtures.ALBUM_ID,
                    screen = if (loaded) {
                        ScreenState.Ready(EntityFixtures.albumView().copy(tracks = rows))
                    } else {
                        ScreenState.Loading
                    },
                    onDeezerFetched = true,
                ),
                actions = AlbumActions(),
            )
        }
        rule.onNodeWithTag(ALBUM_LIST_TAG).performScrollToIndex(36)
        rule.onNodeWithText("Titre 36").assertExists()
        leave()
        loaded = false
        back()
        loaded = true
        rule.waitForIdle()
        rule.onNodeWithText("Titre 36").assertExists()
    }
}
