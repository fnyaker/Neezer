package fr.neezer.mobile.designsystem

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.TrackRow

/**
 * Reordering the queue with a finger: 4 000 rows, a long way in ONE gesture, and
 * a drop that neither jumps nor loses the reader's place.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class RowDragTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var rows by mutableStateOf((0 until 4_000).map { nzDemoRow(it) })
    private var version by mutableLongStateOf(1L)
    private val moves = mutableListOf<Pair<Int, Int>>()
    private var windows = 0

    /** The player, as it is: the order moves in Rust, then a new version is pushed. */
    private var refuse = false

    private fun host(playing: Int, level: NzMotionLevel = NzMotionLevel.Off) {
        val actions = QueueEditorActions(
            pick = { _, _ -> },
            remove = { _, _ -> },
            move = { from, to ->
                moves += from to to
                if (!refuse) {
                    rows = rows.toMutableList().also { it.add(to, it.removeAt(from)) }
                    version += 1
                }
            },
            clear = {},
        )
        rule.setContent {
            val shown = rows
            NzTheme(motion = level) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    QueueEditorList(Source(shown), version, playing, shown.size, actions)
                }
            }
        }
        rule.waitForIdle()
    }

    private fun grip(title: String) = rule.onNode(
        SemanticsMatcher("the grip of $title") { node ->
            node.config.getOrElse(SemanticsProperties.ContentDescription) { emptyList() }
                .any { it.startsWith("Déplacer") && it.contains("$title ") }
        },
    )

    private fun top(title: String) = rule.onNodeWithText(title).getUnclippedBoundsInRoot().top.value

    @Test
    fun aRowLandsWhereTheFingerLeavesIt() {
        host(playing = 0)
        val third = top("Titre 3")
        val sixth = top("Titre 6")
        grip("Titre 3").performTouchInput {
            down(center)
            moveBy(androidx.compose.ui.geometry.Offset(0f, 30f))
            repeat(6) { moveBy(androidx.compose.ui.geometry.Offset(0f, (sixth - third) * density / 6)) }
        }
        rule.waitForIdle()
        assertEquals("nothing is asked while the finger is down", emptyList<Pair<Int, Int>>(), moves)
        assertEquals("the rows between make room", third, top("Titre 4"), 1f)
        grip("Titre 3").performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(listOf(3 to 6), moves)
        assertEquals(sixth, top("Titre 3"), 1f)
        assertEquals(third, top("Titre 4"), 1f)
    }

    /** From the 2 000th row to the head of what is coming, without letting go. */
    @Test
    fun theListScrollsUnderARowHeldAtItsEdge() {
        host(playing = 1_960)
        // The playing row is 2 rows under the top: what follows is on screen.
        val far = "Titre 1970"
        // Frame by frame: left to itself, the clock runs the list to its very end
        // before each gesture comes back (a minute of drawing on a busy machine).
        rule.mainClock.autoAdvance = false
        grip(far).performTouchInput {
            down(center)
            repeat(10) { moveBy(androidx.compose.ui.geometry.Offset(0f, 60f * density)) }
        }
        // Held there: 6 s at most for a few hundred rows.
        rule.mainClock.advanceTimeBy(6_000)
        assertTrue("the list ran", rule.onAllNodesWithTitle(1_964).isEmpty())
        grip(far).performTouchInput { up() }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        val (from, to) = moves.single()
        assertEquals(1_970, from)
        assertTrue("a long way in one gesture: $to", to > 2_100)
        assertEquals("the row is on screen where it was dropped", far, rows[to].title)
        rule.onNodeWithText(far).assertExists()
        assertTrue("read by pages, not whole: $windows", windows < 40)
    }

    private fun androidx.compose.ui.test.junit4.ComposeTestRule.onAllNodesWithTitle(index: Int) =
        onAllNodes(androidx.compose.ui.test.hasText("Titre $index")).fetchSemanticsNodes()

    /** A move the player refuses (or never answers) gives the rows back. */
    @Test
    fun aRefusedMoveGivesTheRowsBack() {
        refuse = true
        host(playing = 0)
        val before = top("Titre 3")
        grip("Titre 3").performTouchInput {
            down(center)
            moveBy(androidx.compose.ui.geometry.Offset(0f, 30f))
            moveBy(androidx.compose.ui.geometry.Offset(0f, 120f * density))
            up()
        }
        rule.waitForIdle()
        assertEquals(1, moves.size)
        assertEquals(before, top("Titre 3"), 1f)
    }

    /** The new order takes the rows where the finger left them: no walk back. */
    @Test
    fun theDropDoesNotJump() {
        host(playing = 0, level = NzMotionLevel.Full)
        val third = top("Titre 3")
        val sixth = top("Titre 6")
        rule.mainClock.autoAdvance = false
        grip("Titre 3").performTouchInput {
            down(center)
            moveBy(androidx.compose.ui.geometry.Offset(0f, 30f))
            moveBy(androidx.compose.ui.geometry.Offset(0f, (sixth - third) * density))
        }
        rule.mainClock.advanceTimeBy(400)
        assertEquals(third, top("Titre 4"), 1f)
        grip("Titre 3").performTouchInput { up() }
        repeat(30) { frame ->
            rule.mainClock.advanceTimeByFrame()
            assertEquals("frame $frame", third, top("Titre 4"), 1f)
        }
        assertEquals(sixth, top("Titre 3"), 1f)
    }

    /** « Monter » / « Descendre » for who cannot drag. */
    @Test
    fun theGripMovesByOneStepWithoutADrag() {
        host(playing = 0)
        val actions = grip("Titre 2").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Monter", "Descendre"), actions.map { it.label })
        rule.runOnUiThread { actions[1].action() }
        rule.waitForIdle()
        assertEquals(listOf(2 to 3), moves)
        // The first row after the playing one cannot go above it.
        val first = grip("Titre 1").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertEquals(listOf("Descendre"), first.map { it.label })
    }

    /** N15: at 200 % both lines of a row are whole. */
    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi", fontScale = 2f)
    fun aRowGrowsWithTheFont() {
        host(playing = 0)
        val step = top("Titre 2") - top("Titre 1")
        val title = rule.onNodeWithText("Titre 1", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val artist = rule.onAllNodesWithText("Artiste 1", useUnmergedTree = true).let { all ->
            all.fetchSemanticsNodes().indices.map { all[it].getUnclippedBoundsInRoot() }.first { it.top > title.top }
        }
        val both = (artist.bottom - title.top).value
        assertTrue("two lines of $both dp in a row of $step dp", both <= step)
    }

    private inner class Source(private val all: List<TrackRow>) : NzRowSource {
        override fun len(): Int = all.size
        override fun window(start: Int, count: Int): List<TrackRow> {
            windows += 1
            return all.drop(start).take(count)
        }

        override fun equals(other: Any?): Boolean = other is Source && other.all === all
        override fun hashCode(): Int = System.identityHashCode(all)
    }
}
