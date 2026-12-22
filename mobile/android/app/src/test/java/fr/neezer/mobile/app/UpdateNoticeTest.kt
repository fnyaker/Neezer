package fr.neezer.mobile.app

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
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

    /** The phone's shell as NavGraph mounts it: a title, a list, the notice's room. */
    private fun phone(rows: Int) {
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Full) {
                val room = remember { NoticeRoom() }
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().noticeRoom(room, "page")) {
                        Text("Titre", Modifier.height(48.dp))
                        LazyColumn(Modifier.fillMaxSize().testTag("liste")) {
                            items(rows) { Text("Ligne $it", Modifier.height(48.dp)) }
                        }
                    }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        UpdateNoticeHost(onOpen = { opened++ }, room = room)
                    }
                }
                LaunchedEffect(Unit) { UpdateNotice.check { sentence } }
            }
        }
        rule.waitForIdle()
    }

    private fun top(text: String) = rule.onNodeWithText(text).getUnclippedBoundsInRoot().top.value

    private fun bottom(text: String) = rule.onNodeWithText(text).getUnclippedBoundsInRoot().bottom.value

    @Test
    fun onAPhoneItHangsAtTheFootAndTheLastRowScrollsClearOfIt() {
        phone(rows = 40)
        // The title and the first rows are free, and nothing moved.
        assertEquals(0f, top("Titre"), 0.5f)
        assertTrue("the notice covers the head: ${top(sentence)}", top(sentence) > 600f)

        repeat(12) { rule.onNodeWithTag("liste").performTouchInput { swipeUp() } }
        rule.waitForIdle()
        assertTrue("${bottom("Ligne 39")} under ${top(sentence)}", bottom("Ligne 39") <= top(sentence))

        // Closed, the page comes back to its own end.
        rule.onNodeWithContentDescription("Masquer").performClick()
        rule.waitForIdle()
        assertEquals(0f, top("Titre"), 0.5f)
        assertEquals(800f, bottom("Ligne 39"), 1f)
    }

    @Test
    fun aPageThatFitsScrollsClearTooAndComesBack() {
        phone(rows = 15)
        val covered = bottom("Ligne 14")
        assertTrue(covered > top(sentence))
        rule.onNodeWithTag("liste").performTouchInput { swipeUp() }
        rule.waitForIdle()
        assertTrue(bottom("Ligne 14") <= top(sentence))
        rule.onNodeWithTag("liste").performTouchInput { swipeDown() }
        rule.waitForIdle()
        assertEquals(covered, bottom("Ligne 14"), 0.5f)
    }
}
