package fr.neezer.mobile.designsystem

import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** One source for the row being heard, and what a title that starts costs a list. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class PlayingRowTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var list = 0
    private val composed = mutableListOf<Int>()

    @After
    fun silence() = NzPlayingRow.publish(null)

    @Composable
    private fun Row(index: Int) {
        val playing = nzIsPlaying("row:$index")
        SideEffect { composed += index }
        TrackRowView(row = nzDemoRow(index), playing = playing, onClick = {}, onMore = {}, onSwipeQueue = {})
    }

    @Test
    fun aTitleThatStartsRecomposesTwoRowsAndNotTheList() {
        NzPlayingRow.publish("row:2")
        rule.setContent {
            SideEffect { list += 1 }
            NzTheme(motion = NzMotionLevel.Off) {
                LazyColumn { items(count = 4_000, key = { it }) { Row(it) } }
            }
        }
        rule.waitForIdle()
        assertEquals("every visible row once", composed.size, composed.toSet().size)
        assertEquals(1, rule.onAllNodesWithContentDescription("En lecture").fetchSemanticsNodes().size)
        composed.clear()
        val before = list

        rule.runOnUiThread { NzPlayingRow.publish("row:3") }
        rule.waitForIdle()
        assertEquals("the row it leaves and the row it reaches", setOf(2, 3), composed.toSet())
        assertEquals("the list itself", before, list)
        assertEquals(1, rule.onAllNodesWithContentDescription("En lecture").fetchSemanticsNodes().size)

        composed.clear()
        rule.runOnUiThread { NzPlayingRow.publish("row:3") }
        rule.waitForIdle()
        assertEquals("a push of the same title costs nothing", emptyList<Int>(), composed)
    }
}
