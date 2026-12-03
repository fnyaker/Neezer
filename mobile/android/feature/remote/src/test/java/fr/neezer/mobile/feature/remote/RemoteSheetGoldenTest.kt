package fr.neezer.mobile.feature.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.AtfSuppressions
import fr.neezer.mobile.testkit.ScreenGoldenRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * « Confier ce lecteur » at 360 dp, as the SPA draws it since #471: a level is
 * its glyph and its name, no blurb under it (TalkBack still reads the blurb with
 * the name). Rendered and VERIFIED.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class RemoteSheetGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule(accessibilitySuppressions = AtfSuppressions.sheetVeil)

    @Test
    fun theLevelsAreTheirNamesAt360() {
        val service = FakeRemoteService()
        val model = RemoteModel(
            service = service,
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = { _, _ -> },
        )
        model.open()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    RemoteSheet(visible = true, model = model, onDismiss = {}, onShare = {}, onCopy = {})
                }
            }
        }
        val c = rule.composeRule
        c.waitForIdle()
        assertEquals(1, c.onAllNodesWithText("Complet").fetchSemanticsNodes().size)
        assertEquals(0, c.onAllNodesWithText("Tout sauf l'administration.").fetchSemanticsNodes().size)
        c.onNodeWithContentDescription("Complet : Tout sauf l'administration.").assertExists()
        rule.capture("remote-confier-360dp-f1.0.png")
        model.close()
    }
}
