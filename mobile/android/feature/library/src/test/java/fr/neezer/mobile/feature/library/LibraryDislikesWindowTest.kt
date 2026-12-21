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
 * leaf drew `DislikedSection` (a `Column` over every row) as ONE item, so all
 * 1 000 « Retirer » existed in the tree; the windowed leaf holds a screenful.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class LibraryDislikesWindowTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun host(count: Int) {
        val state = LibraryModel.State(
            leaf = LibraryLeaf.Dislikes,
            favorites = ScreenState.Ready(FakeRows(emptyList())),
            artists = ScreenState.Ready(LibraryFixtures.artists()),
            albums = ScreenState.Ready(LibraryFixtures.albums()),
            tree = ScreenState.Ready(LibraryFixtures.tree()),
            local = ScreenState.Ready(FakeRows(emptyList())),
            unavailable = ScreenState.Ready(FakeRows(emptyList())),
            dislikes = ScreenState.Ready(FakeRows(LibraryFixtures.rows(count))),
            usage = LibraryFixtures.usage(),
            foldersSupported = true,
        )
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Off) {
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
}
