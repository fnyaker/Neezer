package fr.neezer.mobile.feature.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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

    /**
     * The links listed, one with somebody on it: the share square of a listed
     * link brings its invite card back (it used to DISMISS it — the button did
     * nothing), and the levels keep their surface when chosen (an accent border
     * and tick, not a solid accent slab).
     */
    @Test
    fun aListedLinksShareSquareShowsItsInvite() {
        val service = FakeRemoteService(
            links = mutableListOf(
                FakeRemoteService.link(id = "a", label = "Léa", controllers = 1),
                FakeRemoteService.link(id = "b", level = "read", label = "", expiry = "Expire dans 7 jours"),
            ),
        )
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
                    RemoteSheet(visible = true, model = model, onDismiss = {}, onShare = {}, onCopy = {}, selfName = "Pixel 8")
                }
            }
        }
        val c = rule.composeRule
        c.waitForIdle()
        assertEquals(2, c.onAllNodesWithContentDescription("Afficher le lien").fetchSemanticsNodes().size)
        c.onNodeWithText("Ce lecteur : Pixel 8").performScrollTo()
        c.waitForIdle()
        rule.capture("remote-liens-360dp-f1.0.png")
        c.onAllNodesWithContentDescription("Afficher le lien")[0].performScrollTo().performClick()
        c.waitForIdle()
        assertEquals("a", model.state.value.invite?.id)
        c.onNodeWithText("Terminé").assertExists()
        rule.capture("remote-invitation-360dp-f1.0.png")
        model.close()
    }
}
