package fr.neezer.mobile.feature.nowplaying

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A tap on a synced line plays from it (`Lyrics.svelte#jump`): the line's own
 * time, in seconds, goes to the player's seek. Without a seek (a surface that
 * only shows the words) the lines are not buttons at all.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class LyricLineSeekTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val words = LyricsModel.State(
        key = "deezer:1",
        screen = ScreenState.Ready(FakeService.lyrics()),
        activeLine = 0,
    )

    private fun render(onSeek: ((Double) -> Unit)?) {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                LyricsView(words, onSeek = onSeek)
            }
        }
        rule.waitForIdle()
    }

    private val seeks = SemanticsMatcher("a tap plays from this line") {
        it.config.getOrNull(SemanticsActions.OnClick)?.label == LYRIC_LINE_SEEK_LABEL
    }

    @Test
    fun aTapOnALinePlaysFromIt() {
        val asked = mutableListOf<Double>()
        render { asked += it }
        rule.onNode(hasText("Paris s'éveille") and seeks).performClick()
        rule.waitForIdle()
        assertEquals(listOf(24.0), asked)
    }

    @Test
    fun noSeekMeansNoButton() {
        render(null)
        val tappable = rule.onAllNodes(seeks).fetchSemanticsNodes()
        assertTrue("the words alone, nothing to tap: $tappable", tappable.isEmpty())
    }

    /** Reading ahead by hand holds the words for five seconds; a tap ends it. */
    @Test
    fun aHandOnTheWordsIsNotFought() {
        val follow = LyricFollow()
        assertTrue(follow.follows(1_000))
        follow.moved(1_000)
        assertFalse(follow.follows(5_999))
        assertTrue("then the next line brings them back", follow.follows(6_000))
        follow.moved(7_000)
        follow.release()
        assertTrue("a tapped line is followed at once", follow.follows(7_001))
    }

    /** No words, no « Créer une carte », and the wait is said once. */
    @Test
    fun theCardButtonComesWithTheWords() {
        val model = LyricsModel(
            service = FakeService(cachedLyrics = null),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
        )
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                LyricsSheet(model, NowPlayingModel.State(), onClose = {}, onCard = {})
            }
        }
        rule.onAllNodesWithText("Chargement des paroles…").assertCountEquals(1)
        rule.onNodeWithText("Créer une carte").assertDoesNotExist()
        model.open("9001", "Fauve", "Le chant des sirènes")
        rule.waitForIdle()
        rule.onNodeWithText("Créer une carte").assertExists()
    }
}
