package fr.neezer.mobile.feature.settings

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The studio's door is a row of the MENU (« Bibliothèque »), not a card at the end
 * of « Animations » where nobody looks for a genre: an administrator's tap opens
 * the studio once, a member has no such row, and « Animations » says nothing of it.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class VizGenresDoorTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    /** Drains what a click queued — an EVENT, never a duration (testing.md). */
    private fun settle() {
        rule.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        rule.waitForIdle()
    }

    private fun render(nav: RecordingNavigator, isAdmin: Boolean, section: String? = null) {
        // The fake is built OUTSIDE the composition: `SettingsEntry` remembers its
        // model by service, and a fresh fake per recomposition would rebuild the
        // model (and restart its effects) on every frame.
        val service = FakeSettingsService()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, accent = null, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize()) {
                    SettingsEntry(
                        section = section,
                        nav = nav,
                        isAdmin = isAdmin,
                        service = service,
                    )
                }
            }
        }
        settle()
    }

    @Test
    fun anAdminOpensTheStudioFromTheMenu() {
        val nav = RecordingNavigator()
        render(nav, isAdmin = true)
        rule.onNode(hasText("Genres") and hasClickAction()).performScrollTo().performClick()
        settle()
        assertEquals(1, nav.genres)
    }

    @Test
    fun aMemberHasNoSuchRow() {
        render(RecordingNavigator(), isAdmin = false)
        rule.onNodeWithText("Mode voiture").assertExists()
        rule.onNodeWithText("Genres").assertDoesNotExist()
    }

    @Test
    fun animationsNoLongerHoldsIt() {
        render(RecordingNavigator(), isAdmin = true, section = "viz")
        rule.onNodeWithText("Studio de genres").assertDoesNotExist()
    }
}
