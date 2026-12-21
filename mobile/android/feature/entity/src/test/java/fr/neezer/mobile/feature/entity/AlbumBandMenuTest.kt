package fr.neezer.mobile.feature.entity

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performTouchInput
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
 * A long press on the album's title (or its sleeve) opens the album's menu, so
 * the whole record goes into the queue from its own page (Apple Music's artwork
 * long press, Spotify's right click on the header). A plain tap stays a no-op:
 * the title is not a button, and a finger that only scrolls opens nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class AlbumBandMenuTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val view = EntityFixtures.albumView()
    private val state = AlbumModel.State(id = EntityFixtures.ALBUM_ID, screen = ScreenState.Ready(view))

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
    fun aLongPressOnTheTitleOpensTheAlbumsMenu() {
        var opened = 0
        show(AlbumActions(menu = { opened += 1 }))
        rule.onAllNodesWithText(view.title).onFirst()
            .assertHasNoClickAction()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))
            .performTouchInput { longClick() }
        assertEquals(1, opened)
    }

    @Test
    fun withoutAMenuTheTitleHasNoLongPress() {
        show(AlbumActions())
        rule.onAllNodesWithText(view.title).onFirst()
            .assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnLongClick))
    }
}
