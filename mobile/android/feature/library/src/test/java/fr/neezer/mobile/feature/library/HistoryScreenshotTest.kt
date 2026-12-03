package fr.neezer.mobile.feature.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.AtfSuppressions
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

/**
 * « Historique » at a phone's 360 dp, as `History.svelte` draws it: the glass
 * summary card (« 30 derniers jours », « TON ÉCOUTE », « Mon récap »), its three
 * figures, the tops (an artist cell opens the artist), the day dividers and the
 * events with their verdict pill — and no ⋯ on a row: the menu is the long-press,
 * like the web's context menu.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class HistoryScreenshotTest {

    @get:Rule
    val rule = ScreenGoldenRule(accessibilitySuppressions = AtfSuppressions.sheetVeil)

    @Test
    fun theHistoryAsTheWebDrawsIt() {
        val page = LibraryFixtures.page(
            events = listOf(
                LibraryFixtures.event(104, "2026-11-18T08:12:00", 1),
                LibraryFixtures.event(103, "2026-11-18T08:05:00", 0, listened = 64u, title = "Interlude"),
                LibraryFixtures.event(102, "2026-11-17T21:04:00", 1),
                LibraryFixtures.event(101, "2026-11-17T20:58:00", -1, listened = 12u, title = "Suite"),
            ),
        )
        val state = HistoryModel.State(
            screen = ScreenState.Ready(page),
            events = page.events,
            summary = page.summary,
            next = page.next,
        )
        val opened = mutableListOf<String>()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    HistoryScreen(
                        state = state,
                        actions = HistoryActions(openArtist = { opened += it }),
                        today = LocalDate.of(2026, 11, 18),
                    )
                }
            }
        }
        val c = rule.composeRule
        c.waitForIdle()
        c.onNodeWithText("30 derniers jours").assertExists()
        c.onNodeWithText("TON ÉCOUTE").assertExists()
        c.onNodeWithText("ARTISTES LES PLUS ÉCOUTÉS").assertExists()
        assertEquals(
            "no ⋯ on a history row",
            0,
            c.onAllNodesWithContentDescription("Plus d'actions pour", substring = true).fetchSemanticsNodes().size,
        )
        rule.capture("library-historique-360dp-f1.0.png")
        c.onNodeWithContentDescription("Ouvrir Ascenseur", substring = true).performClick()
        assertEquals(listOf("42"), opened)
    }
}
