package fr.neezer.mobile.feature.library

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * « Musique | Podcasts » — `LibraryNav.svelte`'s segmented control, 1:1: the
 * podcasts are a WORLD of the library, not a fifth bar item. A tap on
 * « Podcasts » shows the podcasts page under the SAME head, with its one
 * sub-tab « Abonnements »; « Musique » brings the leaves back.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class LibraryWorldsTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun theSelectorSwitchesBetweenMusicAndPodcasts() {
        var world by mutableStateOf(LibraryWorld.Music)
        rule.setContent {
            NzTheme {
                LibraryScreen(
                    state = LibraryModel.State(
                        leaf = LibraryLeaf.Playlists,
                        tree = ScreenState.Ready(LibraryFixtures.tree()),
                    ),
                    actions = LibraryActions(),
                    world = world,
                    onWorld = { world = it },
                    podcasts = { Text("page des podcasts") },
                )
            }
        }
        rule.onNodeWithTag(LIBRARY_LEAVES_TAG).assertExists()
        rule.onNode(hasText("Podcasts") and hasClickAction()).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("page des podcasts").assertExists()
        rule.onNodeWithText("Abonnements").assertIsSelected()
        rule.onNodeWithText("Bibliothèque").assertExists()
        rule.onNodeWithTag(LIBRARY_LEAVES_TAG).assertDoesNotExist()

        rule.onNode(hasText("Musique") and hasClickAction()).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(LIBRARY_LEAVES_TAG).assertExists()
        rule.onNodeWithText("page des podcasts").assertDoesNotExist()
    }
}
