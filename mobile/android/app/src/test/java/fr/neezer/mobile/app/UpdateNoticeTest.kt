package fr.neezer.mobile.app

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** X2: the startup notice, over a real shell frame, with the core's answer injected. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi", application = android.app.Application::class)
class UpdateNoticeTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val sentence =
        "Une nouvelle version de l'application Android (2.1.0) est disponible — vous utilisez la 2.0.0."
    private var asked = 0
    private var opened = 0

    @Before
    @After
    fun fresh() = UpdateNotice.reset()

    private fun shell(ask: suspend () -> String?) {
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Full) {
                ShellFrame(
                    wide = false,
                    bottomBar = {},
                    rail = {},
                    backRow = {},
                    content = {
                        Box(Modifier.fillMaxSize()) { Text("La page") }
                        UpdateNoticeHost(onOpen = { opened++ })
                    },
                    overlay = {},
                )
                // Two effects, as two tabs reached in the same launch.
                repeat(2) {
                    LaunchedEffect(it) {
                        UpdateNotice.check {
                            asked++
                            ask()
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun aNewVersionIsAskedOnceAndItsDoorOpensTheUpdateScreen() {
        shell { sentence }
        assertEquals(1, asked)
        rule.onNodeWithText(sentence).assertIsDisplayed()
        // It floats: the page under it has not moved.
        assertEquals(0f, rule.onNodeWithText("La page").getUnclippedBoundsInRoot().top.value, 0.5f)

        rule.onNodeWithText("Installer").performClick()
        rule.waitForIdle()
        assertEquals(1, opened)
        rule.onNodeWithText(sentence).assertDoesNotExist()
    }

    @Test
    fun itsCrossClosesIt() {
        shell { sentence }
        rule.onNodeWithContentDescription("Masquer").performClick()
        rule.waitForIdle()
        rule.onNodeWithText(sentence).assertDoesNotExist()
        assertEquals(0, opened)
    }

    @Test
    fun aFailedCheckSaysNothing() {
        shell { throw RuntimeException("hors ligne") }
        assertEquals(1, asked)
        assertTrue(UpdateNotice.message == null)
        rule.onNodeWithText("Installer").assertDoesNotExist()
    }
}
