package fr.neezer.mobile.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Before there is an account there is nothing to browse and nothing to play: the
 * way in has no bar, no rail and no player (audit N6; `App.svelte` draws none).
 *
 * The whole shell, without a core: it opens on the server screen.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi", application = android.app.Application::class)
class SignInChromeTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun chromeIsAway() {
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Off) { NzApp(AppGraph(rule.activity.application)) }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Le noyau de l'application n'est pas disponible").assertIsDisplayed()
        val seen = (TAB_ITEMS.map { it.label } + "Ouvrir le lecteur plein écran")
            .associateWith {
                rule.onAllNodesWithContentDescription(it).fetchSemanticsNodes().size +
                    rule.onAllNodesWithText(it, useUnmergedTree = true).fetchSemanticsNodes().size
            }
        println("MEASURE sign-in chrome: $seen")
        assertEquals("$seen", 0, seen.values.sum())
    }

    @Test
    fun theServerScreenHasNoBar() = chromeIsAway()

    @Test
    @Config(sdk = [34], qualifiers = "w800dp-h360dp-xhdpi", application = android.app.Application::class)
    fun norOnItsSide() = chromeIsAway()
}
