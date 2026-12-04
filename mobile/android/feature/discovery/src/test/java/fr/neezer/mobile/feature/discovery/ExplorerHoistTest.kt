package fr.neezer.mobile.feature.discovery

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Audit 13: Recherche's landing gives way to an answer and comes back. The
 * Explorer section is a `LazyColumn` item, DISPOSED each time; its model is held
 * above the list (`SearchEntry` → `rememberExplorerModel`), so it comes back as
 * it was and asks nothing.
 *
 * The second case is the old shape, kept as the measured contrast: a model built
 * inside the row is rebuilt with it — one `/explorer/styles` per return.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class ExplorerHoistTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun model(service: FakeDiscoveryService) = ExplorerModel(
        service = service,
        player = FakePlayPort(),
        scope = CoroutineScope(Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
        toast = {},
    )

    /** Three returns to the landing: still ONE `/explorer/styles`, the sheet's answer kept. */
    @Test
    fun theLandingComesBackWithoutAskingAgain() {
        val service = FakeDiscoveryService()
        val held = model(service)
        var landing by mutableStateOf(true)
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                if (landing) ExplorerStylesSection(model = held)
            }
        }
        rule.waitForIdle()
        assertEquals(1, service.stylesReads)

        // A discovery answered while the landing was up stays remembered.
        val tile = held.state.value.tiles.first()
        held.chooseStyle(tile)
        held.discover()
        held.poll()
        assertEquals(ExplorerModel.Phase.Ready, held.state.value.phase)
        held.close()
        rule.waitForIdle()

        repeat(3) {
            rule.runOnIdle { landing = false }
            rule.waitForIdle()
            rule.runOnIdle { landing = true }
            rule.waitForIdle()
        }
        assertEquals("three returns, no request", 1, service.stylesReads)
        assertTrue(held.state.value.screen is ScreenState.Ready)
        assertEquals(4, held.state.value.tiles.size)

        held.chooseStyle(tile)
        assertEquals(ExplorerModel.Phase.Ready, held.state.value.phase)
        assertEquals(1, service.discoverPosts)
        held.close()
    }

    /** The old shape: built in the row, the model asks again at every return (1 + 3 = 4). */
    @Test
    fun aModelBuiltInTheRowAsksAgainEachTime() {
        val service = FakeDiscoveryService()
        var landing by mutableStateOf(true)
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                if (landing) {
                    val inRow = remember { model(service) }
                    ExplorerStylesSection(model = inRow)
                }
            }
        }
        rule.waitForIdle()
        repeat(3) {
            rule.runOnIdle { landing = false }
            rule.waitForIdle()
            rule.runOnIdle { landing = true }
            rule.waitForIdle()
        }
        assertEquals(4, service.stylesReads)
    }
}
