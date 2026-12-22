package fr.neezer.mobile.designsystem

import android.window.BackEvent
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.ComponentDialog
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * The system's back closes the topmost thing, and only it: the page changed under
 * an open sheet, and the whole player went instead of its queue. The page here is
 * a handler composed first, as the navigation's own is.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class SheetBackTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    /** What each back closed, in order. */
    private val closed = mutableListOf<String>()

    private var first by mutableStateOf(false)
    private var second by mutableStateOf(false)
    private var player by mutableStateOf(false)
    private var text by mutableStateOf("")

    private fun back() {
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    private fun content(body: @androidx.compose.runtime.Composable () -> Unit) {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                BackHandler { closed += "page" }
                body()
            }
        }
        rule.waitForIdle()
    }

    /** « Renommer » under its question: the typed name outlives the first back. */
    @Test
    fun aSheetOverASheetClosesFirstAndTheTypedTextIsKept() {
        content {
            NzSheet(visible = first, onDismiss = { closed += "first"; first = false }) {
                BasicTextField(text, { text = it }, Modifier.testTag("name"))
                NzSheet(visible = second, onDismiss = { closed += "second"; second = false }) {
                    Box(Modifier.fillMaxWidth().height(40.dp))
                }
            }
        }
        first = true
        rule.waitForIdle()
        rule.onNodeWithTag("name").performTextInput("Été")
        second = true
        rule.waitForIdle()

        back()
        assertEquals(listOf("second"), closed)
        rule.onNodeWithTag("name").assertTextEquals("Été")
        back()
        back()
        assertEquals(listOf("second", "first", "page"), closed)
    }

    /** A back while the sheet slides away is the page's: the sheet is already closed. */
    @Test
    fun aBackDuringTheExitGoesToThePage() {
        content {
            NzSheet(visible = first, onDismiss = { closed += "first"; first = false }) {
                Box(Modifier.fillMaxWidth().height(40.dp).testTag("pane"))
            }
        }
        first = true
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        back()
        rule.mainClock.advanceTimeBy(80)
        rule.waitForIdle()
        rule.onNodeWithTag("pane").assertExists()
        assertEquals(listOf("first"), closed)
        back()
        assertEquals(listOf("first", "page"), closed)
        rule.mainClock.autoAdvance = true
    }

    /**
     * A menu over the full player over a page in its edit mode: each is composed
     * all along, in the shell's order, and closes in the order it OPENED.
     */
    @Test
    fun aMenuOverThePlayerOverAPageCloseInTheOrderTheyOpened() {
        var editing by mutableStateOf(false)
        content {
            NzBackHandler(enabled = player) { closed += "player"; player = false }
            NzBackHandler(enabled = editing) { closed += "edit"; editing = false }
            NzSheet(visible = first, onDismiss = { closed += "menu"; first = false }) {
                Box(Modifier.fillMaxWidth().height(40.dp))
            }
        }
        editing = true
        rule.waitForIdle()
        player = true
        rule.waitForIdle()
        first = true
        rule.waitForIdle()
        repeat(4) { back() }
        assertEquals(listOf("menu", "player", "edit", "page"), closed)
    }

    /** What a hidden tab left open does not take the back of the page over it. */
    @Test
    fun aHiddenPageTakesNoBack() {
        content {
            CompositionLocalProvider(LocalNzOnScreen provides false) {
                NzBackHandler(enabled = true) { closed += "hidden" }
                NzSheet(visible = true, onDismiss = { closed += "hidden sheet" }) {}
            }
        }
        back()
        assertEquals(listOf("page"), closed)
    }

    /** A sheet in its own window: one back is one close, its exit included. */
    @Test
    fun aWindowSheetClosesOnce() {
        content {
            NzSheetWindow(visible = first, onDismiss = { closed += "window"; first = false }) {
                Box(Modifier.fillMaxWidth().height(40.dp))
            }
        }
        first = true
        rule.waitForIdle()
        val dialog = ShadowDialog.getLatestDialog() as ComponentDialog
        rule.mainClock.autoAdvance = false
        repeat(2) {
            rule.runOnUiThread { dialog.onBackPressedDispatcher.onBackPressed() }
            rule.mainClock.advanceTimeBy(48)
            rule.waitForIdle()
        }
        assertEquals(listOf("window"), closed)
        rule.mainClock.autoAdvance = true
    }

    /** The predictive gesture pulls the pane, and a gesture given up puts it back. */
    @Test
    fun aGesturePullsTheSheetAndACancelledOnePutsItBack() {
        content {
            NzSheet(visible = first, onDismiss = { closed += "first"; first = false }) {
                Box(Modifier.fillMaxWidth().height(300.dp).testTag("pane"))
            }
        }
        first = true
        rule.waitForIdle()
        val top = { rule.onNodeWithTag("pane").getUnclippedBoundsInRoot().top.value }
        val rest = top()
        fun at(progress: Float) = BackEventCompat(0f, 400f, progress, BackEvent.EDGE_LEFT)
        val dispatcher = rule.activity.onBackPressedDispatcher
        rule.runOnUiThread { dispatcher.dispatchOnBackStarted(at(0f)) }
        rule.waitForIdle()
        rule.runOnUiThread { dispatcher.dispatchOnBackProgressed(at(0.5f)) }
        rule.waitForIdle()
        val pulled = top() - rest
        println("MEASURE sheet back: pulled ${pulled}dp at half the gesture")
        assertTrue("the pane follows: $pulled", pulled in 8f..40f)
        rule.runOnUiThread { dispatcher.dispatchOnBackCancelled() }
        rule.waitForIdle()
        assertEquals(rest, top(), 0.5f)
        assertEquals(emptyList<String>(), closed)
        back()
        assertEquals(listOf("first"), closed)
    }
}
