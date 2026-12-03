package fr.neezer.mobile.feature.playlist

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.AtfSuppressions
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The export sheet on targets other than a playlist, rendered and VERIFIED.
 * The sheet's veil is a full-screen tap target with no label of its own (it is
 * dismissed by « Fermer » for TalkBack): the one suppression `sheetVeil` names.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h900dp-xhdpi")
class ExportSheetGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule(accessibilitySuppressions = AtfSuppressions.sheetVeil)

    /**
     * A show's « Exporter » (`Show.svelte`): « Ce podcast — « … » », the formats
     * and « Télécharger le ZIP », no tab strip (the server exports a podcast as
     * a ZIP only). The sheet sits on the page as it does in the app.
     */
    @Test
    fun aPodcastExportIsTheZipAloneAt360() {
        val model = ExportModel(
            service = FakePlaylistService(),
            sharer = FakeSharer(),
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
            io = kotlinx.coroutines.Dispatchers.Unconfined,
            toast = { _, _ -> },
        )
        model.open(ExportTarget.podcast("7", "Le Code a changé"))
        val export = model.state.value!!
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    ExportSheet(export = export, actions = model.flow.actions())
                }
            }
        }
        rule.composeRule.onNodeWithText("Service").assertDoesNotExist()
        rule.capture("playlist-export-podcast-360dp-f1.0.png")
    }

}
