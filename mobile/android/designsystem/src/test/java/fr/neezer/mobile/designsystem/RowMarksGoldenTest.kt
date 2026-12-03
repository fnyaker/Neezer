package fr.neezer.mobile.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onAllNodesWithContentDescription
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A row's marks as `TrackRow.svelte` draws them, rendered and VERIFIED at 360 dp:
 * the dead title (the accent's alert, the title in `--dim`), the title kept on
 * the device (the accent's « hors-ligne » mark), the explicit « E », and a long
 * title that ellipsises BEFORE its « E » rather than pushing it out.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h640dp-xhdpi")
class RowMarksGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    @Test
    fun theMarksSitInTheTitleLine() {
        val rows = listOf(
            nzDemoRow(1).copy(title = "Ouverture", unavailable = true),
            nzDemoRow(2).copy(title = "Le chant des sirènes", downloaded = true),
            nzDemoRow(3).copy(title = "Vieux frères", explicit = true),
            nzDemoRow(4).copy(
                title = "Un titre bien trop long pour tenir sur une seule ligne de la liste",
                explicit = true,
                downloaded = true,
            ),
            // Kept on the device: it plays from there, so it is not dead to its owner.
            nzDemoRow(5).copy(title = "Gardé hors ligne", unavailable = true, downloaded = true),
        )
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Column(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    for (row in rows) {
                        TrackRowView(row = row, playing = false, onClick = {}, onMore = {}, onSwipeQueue = {})
                    }
                }
            }
        }
        val c = rule.composeRule
        assertEquals(1, c.onAllNodesWithContentDescription("Indisponible").fetchSemanticsNodes().size)
        assertEquals(3, c.onAllNodesWithContentDescription("Disponible hors-ligne").fetchSemanticsNodes().size)
        assertEquals(2, c.onAllNodesWithContentDescription("Explicite").fetchSemanticsNodes().size)
        assertTrue(rows[0].isDead)
        assertFalse("a downloaded title is never dead", rows[4].isDead)
        rule.capture("lignes-marques-360dp-f1.0.png")
    }
}
