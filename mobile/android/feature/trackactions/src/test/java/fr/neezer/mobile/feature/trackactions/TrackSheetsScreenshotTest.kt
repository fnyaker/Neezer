package fr.neezer.mobile.feature.trackactions

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.AtfSuppressions
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The track menu and the « Ajouter à une playlist » picker at a phone's 360 dp,
 * as the web draws them (`ContextMenu.svelte` under 640 px, `PlaylistPicker.svelte`):
 * the menu opens straight on its entries (no title row), each row is the web's
 * 14 px-padded phone item; the picker has its 24/700 heading, the dashed 52 dp
 * « Nouvelle playlist », 15/600 names and outlined boxes.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class TrackSheetsScreenshotTest {

    @get:Rule
    val rule = ScreenGoldenRule(accessibilitySuppressions = AtfSuppressions.sheetVeil)

    @Test
    fun theMenuOpensOnItsEntries() {
        val state = TrackActionsModel.State(
            row = TrackActionsFixtures.row(title = "Sinnerman"),
            entries = TrackActionsFixtures.entries(),
            expanded = "Aller à l'artiste",
        )
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    TrackMenuSheet(state = state, onRun = {}, onToggleSub = {}, onDismiss = {})
                }
            }
        }
        val c = rule.composeRule
        c.waitForIdle()
        assertEquals("the menu names its title", 1, c.onAllNodesWithText("Sinnerman").fetchSemanticsNodes().size)
        val row = c.onNodeWithText("Lire ensuite").getUnclippedBoundsInRoot()
        // 14 dp above and below a 16 sp line: the web's phone `.item`, ≥ 48 dp.
        val next = c.onNodeWithText("Ajouter à la file").getUnclippedBoundsInRoot()
        assertTrue("rows at least 48 dp apart (${next.top - row.top})", (next.top - row.top).value >= 48f)
        c.onNodeWithText("June").assertExists()
        rule.capture("trackactions-menu-360dp-f1.0.png")
    }

    @Test
    fun thePickerAsTheWebDrawsIt() {
        val lists = listOf(
            TrackActionsFixtures.choice(title = "Route du soir", recent = true, nbTracks = 24),
            TrackActionsFixtures.choice(id = TrackActionsFixtures.OTHER_PLAYLIST_ID, title = "Cuisine", nbTracks = 1),
            TrackActionsFixtures.choice(
                id = "33333333-3333-4333-8333-333333333333",
                title = "Soirée chez Inès",
                nbTracks = 58,
                role = "editor",
                owner = "ines",
            ),
        )
        val state = TrackActionsModel.State(
            row = TrackActionsFixtures.row(title = "Sinnerman"),
            sheet = TrackActionsModel.Sheet.Picker,
            // The three boxes: plain, ticked in this opening, already holding the title.
            picker = TrackActionsModel.Picker(
                lists = lists,
                added = setOf(TrackActionsFixtures.OTHER_PLAYLIST_ID),
                holding = setOf("33333333-3333-4333-8333-333333333333"),
            ),
        )
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlaylistPickerSheet(
                        state = state,
                        onFilter = {},
                        onPick = {},
                        onCreate = {},
                        onStartCreating = {},
                        onCancelCreating = {},
                        onName = {},
                        onRetry = {},
                        onDismiss = {},
                    )
                }
            }
        }
        val c = rule.composeRule
        c.waitForIdle()
        c.onNodeWithText(PICKER_MARKER).assertExists()
        c.onNodeWithText("Sinnerman · Ascenseur").assertExists()
        val add = c.onNodeWithText("Nouvelle playlist").getUnclippedBoundsInRoot()
        // The merged node is the button itself: the web's `.newbtn` is 52 px.
        assertEquals("the dashed button is 52 dp", 52f, (add.bottom - add.top).value, 0.5f)
        c.onNodeWithText("58 titres · ines").assertExists()
        c.onNodeWithText("RÉCENTE").assertExists()
        rule.capture("trackactions-picker-360dp-f1.0.png")
    }
}
