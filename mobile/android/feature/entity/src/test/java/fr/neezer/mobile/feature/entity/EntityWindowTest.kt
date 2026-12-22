package fr.neezer.mobile.feature.entity

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzRowSource
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.Sillon
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.TrackRow

/**
 * A list of an entity page is replaced (the fresh answer over the device's copy,
 * a role chip, a tab opened) and its rows are there in the first frame.
 *
 * On a device the first layout comes BEFORE the effects run (here they run
 * before it, so frames alone prove nothing): the host notes which pages the new
 * list had been read for when the composition was applied. Old: none, so every
 * row was a skeleton under another key for one frame and the page blinked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class EntityWindowTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var atApply = emptyList<Int>()

    private fun rows(count: Int): Rows = Rows((0 until count).map { EntityFixtures.row("Titre $it", it) })

    private fun host(shown: () -> Rows?, screen: @Composable () -> Unit) {
        rule.setContent {
            val rows = shown()
            SideEffect { atApply = rows?.starts?.toList().orEmpty() }
            NzTheme(motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) { screen() }
            }
        }
        rule.waitForIdle()
    }

    /** The copy, then the server's answer under a person who scrolled. */
    @Test
    fun theFreshAlbumIsReadWhereThePersonIs() {
        var shown by mutableStateOf(rows(200))
        fun state(rows: Rows) = AlbumModel.State(
            id = EntityFixtures.ALBUM_ID,
            screen = ScreenState.Ready(EntityFixtures.albumView().copy(tracks = rows)),
            onDeezerFetched = true,
        )
        host({ shown }) { AlbumScreen(state = state(shown), actions = AlbumActions()) }
        assertEquals("the album opens on its rows", listOf(0), atApply)
        rule.onNodeWithTag(ALBUM_LIST_TAG).performScrollToIndex(101)
        rule.waitForIdle()

        shown = rows(200)
        rule.waitForIdle()
        assertEquals("the page of row 100, before the layout", listOf(64), atApply)
        rule.onNodeWithText("Titre 100").assertExists()
    }

    /** « Titres » opened: its rows, and nothing of the tab that is not shown. */
    @Test
    fun anArtistTabOpensOnItsRowsAndReadsOnlyItsOwn() {
        val tracks = rows(40)
        val credits = rows(3)
        var tab by mutableStateOf(ArtistTab.Overview)
        host({ if (tab == ArtistTab.Tracks) tracks else null }) {
            ArtistScreen(state = artist(tab, tracks, credits), actions = ArtistActions())
        }
        assertEquals("a tab nobody opened is not read", emptyList<Int>(), tracks.starts)
        tab = ArtistTab.Tracks
        rule.waitForIdle()
        assertEquals(listOf(0), atApply)
        assertEquals(emptyList<Int>(), credits.starts)
    }

    /** A role chip of « Crédits » narrows the list: a new source, read at once. */
    @Test
    fun anArtistRoleChipKeepsItsRowsInTheFirstFrame() {
        val tracks = rows(40)
        var shown by mutableStateOf(rows(30))
        host({ shown }) {
            ArtistScreen(state = artist(ArtistTab.Credits, tracks, shown), actions = ArtistActions())
        }
        shown = rows(12)
        rule.waitForIdle()
        assertEquals(listOf(0), atApply)
        rule.onNodeWithText("Titre 0").assertExists()
    }

    /** The same chip on the person's own page. */
    @Test
    fun aPersonRoleChipKeepsItsRowsInTheFirstFrame() {
        val person = EntityFixtures.person()
        var shown by mutableStateOf(rows(30))
        host({ shown }) {
            CreditsScreen(
                state = PersonModel.State(name = person.name, screen = ScreenState.Ready(person), shown = shown),
                actions = CreditsActions(),
            )
        }
        shown = rows(12)
        rule.waitForIdle()
        assertEquals(listOf(0), atApply)
        rule.onNodeWithText("Titre 0").assertExists()
    }

    private fun artist(tab: ArtistTab, tracks: Rows, credits: Rows) = ArtistModel.State(
        id = EntityFixtures.ARTIST_DEEZER,
        screen = ScreenState.Ready(EntityFixtures.artist()),
        tab = tab,
        discography = EntityFixtures.discography(),
        tracks = ScreenState.Ready(tracks),
        credits = ScreenState.Ready(EntityFixtures.person()),
        creditsTracks = credits,
    )
}

/** Rows that note where each page was read from. */
private class Rows(private val rows: List<TrackRow>) : NzRowSource {
    val starts = mutableListOf<Int>()
    override fun len(): Int = rows.size
    override fun window(start: Int, count: Int): List<TrackRow> {
        starts += start
        return rows.drop(start).take(count)
    }
}
