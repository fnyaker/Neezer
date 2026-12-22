package fr.neezer.mobile.app

import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.WindowInsets
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzSheetWindow
import fr.neezer.mobile.designsystem.NzTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * **Turning the phone moves the bars, never the page** (audit N2, N3).
 *
 * The page was composed at two places of the tree, one per shell: every turn
 * destroyed it and built another (`built=3 dropped=2` after two turns), with what
 * was typed, the scroll and the open sheet. And the wide shell drew neither the
 * mini player nor the way back, nor kept off the system bars.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w1000dp-h1000dp-mdpi", application = android.app.Application::class)
class ShellRotationTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var wide by mutableStateOf(false)
    private var built = 0
    private var dropped = 0

    private fun insets(wide: Boolean) = WindowInsetsCompat.Builder()
        .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 24, 0, 0))
        .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 24))
        .setInsets(
            WindowInsetsCompat.Type.displayCutout(),
            if (wide) Insets.of(32, 0, 32, 0) else Insets.of(0, 24, 0, 0),
        )
        .build()

    private fun shell(page: @Composable () -> Unit) {
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Off) {
                DeviceConfigurationOverride(
                    DeviceConfigurationOverride.ForcedSize(if (wide) DpSize(640.dp, 360.dp) else DpSize(360.dp, 640.dp)) then
                        DeviceConfigurationOverride.WindowInsets(insets(wide)),
                ) {
                    Box(Modifier.fillMaxSize().testTag("window")) {
                        ShellFrame(
                            wide = wide,
                            bottomBar = { Box(Modifier.fillMaxWidth().height(76.dp).testTag("bar")) },
                            rail = { Column { repeat(4) { Box(Modifier.height(56.dp).fillMaxWidth().testTag("item$it")) } } },
                            backRow = { DetailBackRow {} },
                            content = {
                                DisposableEffect(Unit) {
                                    built++
                                    onDispose { dropped++ }
                                }
                                Box(Modifier.fillMaxSize().testTag("page")) { page() }
                            },
                            overlay = {},
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun turn(to: Boolean) {
        wide = to
        rule.waitForIdle()
    }

    @Test
    fun aTurnKeepsWhatWasTypedTheScrollAndTheOpenSheet() {
        shell {
            var typed by remember { mutableStateOf("") }
            var sheet by remember { mutableStateOf(false) }
            Column {
                BasicTextField(typed, { typed = it }, Modifier.fillMaxWidth().height(48.dp).testTag("field"))
                Text("Ouvrir", Modifier.testTag("door").clickable { sheet = true })
                LazyColumn(Modifier.weight(1f).testTag("list"), rememberLazyListState()) {
                    items(200) { Text("ligne $it", Modifier.height(48.dp)) }
                }
            }
            NzSheetWindow(visible = sheet, onDismiss = { sheet = false }) { Text("La feuille") }
        }
        rule.onNodeWithTag("field").performTextInput("sirènes")
        rule.onNodeWithTag("list").performScrollToIndex(120)
        rule.onNodeWithTag("door").performClick()
        rule.waitForIdle()
        for (to in listOf(true, false, true)) {
            turn(to)
            println("MEASURE shell wide=$to: built=$built dropped=$dropped")
            rule.onNodeWithText("sirènes").assertExists()
            rule.onNodeWithText("ligne 120").assertExists()
            rule.onNodeWithText("La feuille").assertExists()
        }
        assertEquals("the page is composed once", 1 to 0, built to dropped)
    }

    /** A page's text without a colour of its own takes the theme's ink, not black. */
    @Test
    fun thePagesInkIsTheThemes() {
        var ink = androidx.compose.ui.graphics.Color.Unspecified
        var tx = androidx.compose.ui.graphics.Color.Unspecified
        shell {
            ink = androidx.compose.material3.LocalContentColor.current
            tx = fr.neezer.mobile.designsystem.Sillon.colors.tx
        }
        println("MEASURE shell ink: $ink, theme $tx")
        assertEquals(tx, ink)
    }

    private fun box(tag: String): Rect? =
        rule.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.boundsInRoot

    /** On its side: the way back, the mini player and every item, off the bars and the cutout. */
    @Test
    fun onItsSideTheMiniPlayerAndTheWayBackAreThere() {
        shell {}
        turn(true)
        rule.onNodeWithTag("bar").assertIsDisplayed()
        val back = rule.onNode(androidx.compose.ui.test.hasContentDescription("Retour"))
        back.assertIsDisplayed()
        val root = box("window")!!
        val safe = Rect(root.left + 32, root.top + 24, root.right - 32, root.bottom - 24)
        val seen = (0..3).associate { "item$it" to box("item$it")!! } +
            mapOf("bar" to box("bar")!!, "page" to box("page")!!, "back" to back.fetchSemanticsNode().boundsInRoot)
        println("MEASURE shell 640x360: safe=$safe $seen")
        for ((name, at) in seen) {
            assertTrue(
                "$name est sous une barre du système : $at hors de $safe",
                at.left >= safe.left - 0.5f && at.top >= safe.top - 0.5f &&
                    at.right <= safe.right + 0.5f && at.bottom <= safe.bottom + 0.5f,
            )
            if (name != "page") assertTrue("$name fait ${at.height} dp", at.height >= 48f)
        }
        val page = seen.getValue("page")
        assertTrue("la page passe sous le mini-lecteur", page.bottom <= seen.getValue("bar").top + 0.5f)
        assertTrue("la page garde de la hauteur (${page.height} dp)", page.height >= 200f)
    }
}
