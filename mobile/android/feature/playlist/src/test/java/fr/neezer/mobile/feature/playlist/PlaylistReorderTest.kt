package fr.neezer.mobile.feature.playlist

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.feature.trackactions.PlayingList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.NowPlaying
import uniffi.nz_ffi.PlayState
import uniffi.nz_ffi.PlayerSnapshot
import uniffi.nz_ffi.Repeat

/** « Modifier » on a 4 000-title playlist, and the row being heard. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class PlaylistReorderTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val rows = FakeRows(PlaylistFixtures.tracks(4_000))
    private var state by mutableStateOf(PlaylistModel.State())
    private val moves = mutableListOf<Pair<Int, Int>>()

    @After
    fun silence() = PlayingList.publish(null)

    private fun host(editing: Boolean) {
        val page = PlaylistFixtures.page(rows = rows)
        state = PlaylistModel.State(id = "pl-1", page = page, rows = page.rows, editing = editing)
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlaylistScreen(
                        state = state,
                        actions = PlaylistActions(
                            move = { from, to ->
                                moves += from to to
                                rows.replace(rows.all.toMutableList().also { it.add(to, it.removeAt(from)) })
                                state = state.copy(wake = state.wake + 1)
                            },
                        ),
                        wide = false,
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    private fun grip(title: String) = rule.onNode(
        SemanticsMatcher("the grip of $title") { node ->
            node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }
                .any { it.startsWith("Déplacer") && Regex("$title\\b").containsMatchIn(it) }
        },
    )

    /** N11: the 40th title to the head of the list, in one gesture. */
    @Test
    fun aFarTitleReachesTheTopInOneGesture() {
        host(editing = true)
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(38)
        rule.waitForIdle()
        grip("Titre 40").performTouchInput {
            down(center)
            // The old handle asked for a long press first.
            advanceEventTime(700)
            repeat(12) { moveBy(Offset(0f, -60f * density)) }
        }
        rule.mainClock.advanceTimeBy(10_000)
        rule.waitForIdle()
        grip("Titre 40").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(listOf(40 to 0), moves)
        assertEquals("Titre 40", rows.all.first().title)
        rule.onNodeWithText("Titre 40").assertExists()
    }

    /**
     * The web phone's row: « Monter » and « Descendre » beside the grip, one place
     * a tap, dim at either end; 96 dp tall, each arrow a whole 48 dp half of it.
     */
    @Test
    fun anArrowMovesATitleOnePlace() {
        host(editing = true)
        val up = rule.onAllNodesWithContentDescription("Monter le titre")
        val down = rule.onAllNodesWithContentDescription("Descendre le titre")
        up[0].assertIsNotEnabled()
        down[0].assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(listOf(0 to 1), moves)
        assertEquals(listOf("Titre 1", "Titre 0"), rows.all.take(2).map { it.title })
        up[1].performClick()
        rule.waitForIdle()
        assertEquals(listOf(0 to 1, 1 to 0), moves)
        val half = down[0].getUnclippedBoundsInRoot()
        assertEquals(48f, (half.bottom - half.top).value, 0.5f)

        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(4_000)
        rule.waitForIdle()
        val last = rule.onAllNodesWithContentDescription("Descendre le titre")
        last[last.fetchSemanticsNodes().lastIndex].assertIsNotEnabled()
    }

    /** N10: the title that plays is marked, and the mark follows it. */
    @Test
    fun theTitleBeingHeardIsMarked() {
        host(editing = false)
        assertEquals(0, marks())
        rule.runOnUiThread { PlayingList.publish(heard(rows.all[2].key)) }
        rule.waitForIdle()
        assertEquals(1, marks())
        rule.runOnUiThread { PlayingList.publish(null) }
        rule.waitForIdle()
        assertEquals(0, marks())
    }

    private fun marks() = rule.onAllNodesWithContentDescription("En lecture").fetchSemanticsNodes().size

    private fun heard(key: String) = PlayerSnapshot(
        state = PlayState.PLAYING,
        current = NowPlaying(
            key = key,
            id = key,
            title = "Titre",
            artists = "Artiste",
            album = "Album",
            albumId = null,
            artistId = null,
            cover = null,
            durationS = 200.0,
            isEpisode = false,
            quality = "320",
            source = "local",
            liked = false,
        ),
        index = 0u,
        len = 1u,
        shuffle = false,
        repeat = Repeat.OFF,
        volume = 1f,
        muted = false,
        streaming = false,
        sleep = null,
        error = null,
        fault = null,
        version = 1uL,
    )
}
