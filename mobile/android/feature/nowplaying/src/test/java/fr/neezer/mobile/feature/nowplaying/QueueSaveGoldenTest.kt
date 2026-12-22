package fr.neezer.mobile.feature.nowplaying

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.feature.trackactions.PlaylistPickerSheet
import fr.neezer.mobile.feature.trackactions.TrackActionsModel
import fr.neezer.mobile.testkit.AtfSuppressions
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * « Enregistrer la file en playlist » (`PlaylistPicker.svelte`'s `queue` mode) at
 * 360 dp: the title, « 4 000 titres dans la file », the name field with its
 * suggestion, « Annuler » and « Créer » — no track line, no list to tick. Fails
 * on the old sheet (it had no queue mode). Rendered and VERIFIED.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class QueueSaveGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule(accessibilitySuppressions = AtfSuppressions.sheetVeil)

    @Test
    fun theQueueSaveSheetAt360() {
        val keys = FakePlayerPort.queueOf(4_000).map { it.key }
        val state = TrackActionsModel.State(
            row = FakePlayerPort.queueOf(2)[1],
            sheet = TrackActionsModel.Sheet.Picker,
            picker = TrackActionsModel.Picker(lists = emptyList(), creating = true, queue = keys),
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
        c.onNodeWithText("Enregistrer la file en playlist").assertExists()
        c.onNodeWithText("4\u202F000 titres dans la file").assertExists()
        c.onNodeWithText("Créer").assertExists()
        assertEquals("no track line in the queue mode", 0, c.onAllNodesWithText("Titre 1 · Artiste 1").fetchSemanticsNodes().size)
        rule.capture("nowplaying-file-enregistrer-360dp-f1.0.png")
    }
}
