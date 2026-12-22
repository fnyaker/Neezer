package fr.neezer.mobile.feature.library

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performScrollToIndex
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.Sillon
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * « Je n'aime pas » is a windowed leaf (rule 4): a thousand dismissed titles
 * compose the rows on screen, not a thousand rows in one lazy item. The old
 * leaf drew one `Column` over every row as ONE item, so all
 * 1 000 « Retirer » existed in the tree; the windowed leaf holds a screenful.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class LibraryDislikesWindowTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val dislikes = androidx.compose.runtime.mutableStateOf(emptyList<uniffi.nz_ffi.TrackRow>())

    /** Pages the newest rows had been read for when the composition was applied. */
    private var windowsAtApply = -1

    private fun host(count: Int, level: NzMotionLevel = NzMotionLevel.Off) {
        dislikes.value = LibraryFixtures.rows(count)
        val base = LibraryModel.State(
            leaf = LibraryLeaf.Dislikes,
            favorites = ScreenState.Ready(FakeRows(emptyList())),
            artists = ScreenState.Ready(LibraryFixtures.artists()),
            albums = ScreenState.Ready(LibraryFixtures.albums()),
            tree = ScreenState.Ready(LibraryFixtures.tree()),
            local = ScreenState.Ready(FakeRows(emptyList())),
            unavailable = ScreenState.Ready(FakeRows(emptyList())),
            usage = LibraryFixtures.usage(),
            foldersSupported = true,
        )
        rule.setContent {
            val rows = androidx.compose.runtime.remember(dislikes.value) { FakeRows(dislikes.value) }
            val state = base.copy(dislikes = ScreenState.Ready(rows))
            // What a layout straight after the apply finds: on a device the effects
            // run only after it (here they run before, so frames alone prove nothing).
            androidx.compose.runtime.SideEffect { windowsAtApply = rows.windows }
            NzTheme(motion = level) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    LibraryScreen(state = state, actions = LibraryActions())
                }
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun aThousandDislikesComposeAScreenfulOfRows() {
        host(1_000)
        val composed = rule.onAllNodesWithText("Retirer").fetchSemanticsNodes().size
        // 800 dp of screen over 56 dp rows, under the head and the strip: about a dozen.
        assertTrue("rows composed: $composed", composed in 1..24)
    }

    @Test
    fun theLastDislikeIsReachedByScrolling() {
        host(1_000)
        // head, leaves, tools, then the rows: the last row is item 3 + 999.
        rule.onNodeWithTag(LIBRARY_LIST_TAG).performScrollToIndex(3 + 999)
        rule.waitForIdle()
        rule.onNodeWithText("Sinnerman 999").assertIsDisplayed()
        val composed = rule.onAllNodesWithText("Retirer").fetchSemanticsNodes().size
        assertTrue("rows composed at the end: $composed", composed in 1..24)
    }

    /**
     * « Retirer »: the rows that stay are there in every frame, so they move up.
     * Old: the new list's window was empty for one frame and the page blinked.
     */
    @Test
    fun aRemovalKeepsEveryOtherRowInEveryFrame() {
        host(30, NzMotionLevel.Full)
        rule.onNodeWithText("Sinnerman 3").assertExists()
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { dislikes.value = dislikes.value.filter { it.key != "k-1" } }
        val blank = (1..6).filter {
            rule.mainClock.advanceTimeByFrame()
            rule.onAllNodesWithText("Sinnerman 3").fetchSemanticsNodes().isEmpty()
        }
        assertTrue("frames without the rows that stay: $blank", blank.isEmpty())
        assertTrue("the page is read before the first layout: $windowsAtApply", windowsAtApply >= 1)
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        rule.onNodeWithText("Sinnerman 1").assertDoesNotExist()
    }
}
