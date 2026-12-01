package fr.neezer.mobile.feature.discovery

import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.designsystem.NzTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * **« Découvrir <style> » opens its panel instead of crashing the app** (the
 * device hunt, run 46704195373: `IllegalArgumentException: Type of the key 1 is
 * not supported` on « Découvrir Ambient — 9 titres »). The levels' row was a
 * lazy list keyed by the record's `UInt`, which a Bundle cannot hold. Fails on
 * that code with the same exception.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class DiscoverSheetCrashTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun a_styles_panel_opens_with_its_levels() {
        val model = ExplorerModel(
            service = FakeDiscoveryService(),
            player = FakePlayPort(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
        )
        model.load()
        val tile = model.state.value.tiles.first()
        model.chooseStyle(tile)
        rule.setContent {
            NzTheme {
                val state by model.state.collectAsState()
                DiscoverSheet(model, state)
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Niveau de découverte").assertExists()
        rule.onNodeWithText("Prudent").assertExists()
    }
}
