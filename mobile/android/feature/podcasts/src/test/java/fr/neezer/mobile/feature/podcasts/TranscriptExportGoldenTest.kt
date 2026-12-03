package fr.neezer.mobile.feature.podcasts

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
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
import uniffi.nz_ffi.TranscriptSeasonData
import uniffi.nz_ffi.TranscriptSeasonsData

/**
 * The transcript export sheet at 360 dp: the whole show and two seasons (one
 * with nothing ready, drawn dim and still), the four formats, « Annuler » and
 * « Télécharger le ZIP » on one line. The veil is the sheet's one suppression.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h900dp-xhdpi")
class TranscriptExportGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule(accessibilitySuppressions = AtfSuppressions.sheetVeil)

    @Test
    fun theSeasonsAndFormatsAt360() {
        val ui = TranscriptExportUi(
            showId = "7",
            title = "Les Histoires",
            loading = false,
            seasons = TranscriptSeasonsData(
                episodes = 18u,
                transcribed = 5u,
                seasons = listOf(
                    TranscriptSeasonData("s1", "Saison 1", 10u, 4u),
                    TranscriptSeasonData("s2", "Saison 2", 6u, 0u),
                ),
            ),
        )
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    TranscriptExportSheet(ui, TranscriptExportActions())
                }
            }
        }
        rule.capture("podcasts-transcriptions-export-360dp-f1.0.png")
    }
}
