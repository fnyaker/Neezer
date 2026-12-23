package fr.neezer.mobile.feature.entity

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * An album whose tracklist names a title twice. An album the library does not hold is the
 * provider's own list, passed on as it is; two rows with one key closed the app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class RepeatedTitleTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun anAlbumThatHoldsATitleTwiceShowsItTwice() {
        val once = (0 until 12).map { EntityFixtures.row("Titre $it", it) }
        val rows = FakeRows(once.take(2) + once[1] + once.drop(2))
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Off) {
                AlbumScreen(
                    state = AlbumModel.State(
                        id = EntityFixtures.ALBUM_ID,
                        screen = ScreenState.Ready(EntityFixtures.albumView().copy(tracks = rows)),
                        onDeezerFetched = true,
                    ),
                    actions = AlbumActions(),
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag(ALBUM_LIST_TAG).performScrollToIndex(1)
        rule.waitForIdle()
        rule.onAllNodesWithText("Titre 1").assertCountEquals(2)
        rule.onNodeWithTag(ALBUM_LIST_TAG).performScrollToIndex(12)
        rule.onNodeWithText("Titre 11").assertExists()
    }
}
