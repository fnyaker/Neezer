package fr.neezer.mobile.feature.entity

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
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

/**
 * `Album.svelte`'s « Exporter », behind « … » like every rare act of a list; no
 * « … » when the page has nothing to put there (no core).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class AlbumExportButtonTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val state = AlbumModel.State(
        id = EntityFixtures.ALBUM_ID,
        screen = ScreenState.Ready(EntityFixtures.albumView()),
    )

    private fun show(actions: AlbumActions) {
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    AlbumScreen(state = state, actions = actions)
                }
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun exportIsBehindMore() {
        var opened = 0
        show(AlbumActions(export = { opened += 1 }))
        rule.onNodeWithContentDescription("Plus d'actions sur l'album").performClick()
        rule.onNode(hasText("Exporter") and hasClickAction()).assertIsDisplayed().performClick()
        assertEquals(1, opened)
    }

    @Test
    fun noWayToOpenItNoButton() {
        show(AlbumActions())
        rule.onNodeWithContentDescription("Plus d'actions sur l'album").assertDoesNotExist()
    }
}
