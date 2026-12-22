package fr.neezer.mobile.feature.discovery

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
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzMotionLevel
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
 * The fresh shelf replaces the device's copy under a person who scrolled: the
 * page they are on is there in the first frame, and the first page, which the
 * model already holds, still costs no read.
 *
 * On a device the first layout comes BEFORE the effects run (here they run
 * before it, so frames alone prove nothing): the host notes which pages the new
 * list had been read for when the composition was applied. Old: none, so every
 * row was a skeleton under another key for one frame and the page blinked.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ShelfWindowTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun aFreshShelfIsReadWhereThePersonIs() {
        val titles = (0 until 200).map { DiscoveryFixtures.rows().first().copy(key = "k$it", id = "k$it", title = "Titre $it") }
        fun shelf() = Counted(PlainRows(titles))
        var shown by mutableStateOf(shelf())
        var atApply = emptyList<Int>()
        rule.setContent {
            val rows = shown
            SideEffect { atApply = rows.starts.toList() }
            NzTheme(motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    ReleaseShelfScreen(
                        state = ReleaseShelfModel.State(
                            screen = ScreenState.Ready(DiscoveryFixtures.shelfPage().copy(rows = rows)),
                            rows = titles.take(ReleaseShelfModel.PAGE),
                            rowCount = 200,
                        ),
                        actions = ShelfActions(),
                    )
                }
            }
        }
        rule.waitForIdle()
        assertEquals("the model's page is the first frame", emptyList<Int>(), atApply)
        // The banner, the actions and the toolbar, then row 100.
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(103)
        rule.waitForIdle()

        shown = shelf()
        rule.waitForIdle()
        assertEquals("the page of row 100, before the layout", listOf(64), atApply)
        rule.onNodeWithText("Titre 100").assertExists()
    }
}

/** [PlainRows], noting where each page was read from. */
private class Counted(private val inner: DiscoveryRows) : DiscoveryRows by inner {
    val starts = mutableListOf<Int>()
    override fun window(start: Int, count: Int): List<TrackRow> {
        starts += start
        return inner.window(start, count)
    }
}
