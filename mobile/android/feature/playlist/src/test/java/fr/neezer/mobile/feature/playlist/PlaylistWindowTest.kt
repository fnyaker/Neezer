package fr.neezer.mobile.feature.playlist

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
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
 * A write replaced the playlist's order (a removal, a move, a sort): the rows
 * that stay are there in the first frame, so they move instead of blinking.
 *
 * On a device the first layout comes BEFORE the effects run (here they run
 * before it, so frames alone prove nothing): the host notes which pages the new
 * list had been read for when the composition was applied. Old: none, so every
 * row was a skeleton under another key for one frame and the page blinked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class PlaylistWindowTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun aRemovalReadsThePageOnScreenBeforeTheLayout() {
        val rows = Counted(FakeRows(PlaylistFixtures.tracks(200)))
        val page = PlaylistFixtures.page(rows = rows)
        var state by mutableStateOf(PlaylistModel.State(id = "pl-1", page = page, rows = rows))
        var atApply = emptyList<Int>()
        rule.setContent {
            val current = state
            SideEffect { atApply = if (current.wake > 0) rows.starts.toList() else emptyList() }
            NzTheme(motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlaylistScreen(state = current, actions = PlaylistActions(), wide = false)
                }
            }
        }
        rule.waitForIdle()
        // The band and the column heads, then row 100.
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(PLAYLIST_HEAD_ITEMS + 100)
        rule.waitForIdle()

        rows.starts.clear()
        rule.runOnUiThread {
            rows.inner.replace(rows.inner.all.filterIndexed { at, _ -> at != 101 })
            state = state.copy(wake = 1)
        }
        rule.waitForIdle()
        assertEquals("the page of row 100, before the layout", listOf(64), atApply)
        rule.onNodeWithText(rows.inner.all[100].title).assertExists()
    }
}

/** [FakeRows], noting where each page was read from. */
private class Counted(val inner: FakeRows) : PlaylistRows by inner {
    val starts = mutableListOf<Int>()
    override val source: NzRowSource = object : NzRowSource {
        override fun len(): Int = inner.source.len()
        override fun window(start: Int, count: Int): List<TrackRow> {
            starts += start
            return inner.source.window(start, count)
        }
    }
}
