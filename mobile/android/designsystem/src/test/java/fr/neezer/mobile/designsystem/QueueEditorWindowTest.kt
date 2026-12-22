package fr.neezer.mobile.designsystem

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.TrackRow

/**
 * The queue opens on the playing row and keeps its rows through an edit, both
 * from the first frame.
 *
 * On a device the first layout comes BEFORE the effects run (here they run
 * before it, so frames alone prove nothing): the host notes which pages the new
 * list had been read for when the composition was applied. Old: none, so every
 * row was a skeleton under another key for one frame and the page blinked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class QueueEditorWindowTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var source by mutableStateOf(rows(400))
    private var index by mutableIntStateOf(150)
    private var version = 1L
    private var atApply = emptyList<Int>()

    private fun rows(count: Int) = Rows((0 until count).map { nzDemoRow(it) })

    private fun host() {
        val actions = QueueEditorActions(pick = { _, _ -> }, remove = { _, _ -> }, move = { _, _ -> }, clear = {})
        rule.setContent {
            val shown = source
            val at = index
            SideEffect { atApply = shown.starts.toList() }
            NzTheme(motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    QueueEditorList(shown, version, at, shown.len(), actions)
                }
            }
        }
        rule.waitForIdle()
    }

    /** Old: the head of the queue as skeletons, then a jump to the playing row. */
    @Test
    fun itOpensOnThePlayingRow() {
        host()
        assertEquals("the page of row 148, and no other", listOf(128), atApply)
        rule.onNodeWithText(nzDemoRow(150).title).assertExists()
    }

    @Test
    fun aRemovalReadsThePageOnScreenBeforeTheLayout() {
        host()
        rule.runOnUiThread {
            version = 2
            source = rows(399)
        }
        rule.waitForIdle()
        assertEquals(listOf(128), atApply)
    }

    /** Another queue under the open panel: read where the list lands. */
    @Test
    fun aNewQueueIsReadWhereItLands() {
        host()
        rule.runOnUiThread {
            version = 2
            index = 10
            source = rows(400)
        }
        rule.waitForIdle()
        assertEquals("the landing page is read too", true, 0 in atApply)
        rule.onNodeWithText(nzDemoRow(10).title).assertExists()
    }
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
