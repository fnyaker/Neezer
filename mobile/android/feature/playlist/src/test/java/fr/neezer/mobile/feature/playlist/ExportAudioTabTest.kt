package fr.neezer.mobile.feature.playlist

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.designsystem.NzTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.PlaylistExportFormat

/**
 * The export sheet's Audio tab has something to PRESS (the web's « Télécharger le
 * ZIP »), follows the running export of its list with « Annuler », waits while
 * one runs for another list, and carries no help paragraph (rule 5).
 *
 * The sheet is the real [ExportSheet]; the presses are counted. Failed on the old
 * tab (no button, the « Un fichier ZIP… » paragraph).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class ExportAudioTabTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val export = ExportUi(
        target = ExportTarget(kind = "playlist", id = "42", title = "Route du soir", link = true),
        tab = ExportTab.Audio,
        formats = listOf(
            PlaylistExportFormat("opus320", "Opus 320", "opus"),
            PlaylistExportFormat("flac", "FLAC", "flac"),
        ),
        defaultFormat = "opus320",
        fmt = "opus320",
        formatsLoading = false,
        services = emptyList(),
    )

    private var archive by mutableStateOf<ArchiveJob?>(null)
    private var downloads = 0
    private var cancels = 0
    private var tab by mutableStateOf(ExportTab.Audio)

    private fun show() {
        rule.setContent {
            NzTheme {
                ExportSheet(
                    export = export.copy(tab = tab),
                    actions = ExportActions(
                        downloadArchive = { downloads += 1 },
                        cancelArchive = { cancels += 1 },
                        chooseTab = { tab = it },
                    ),
                    archive = archive,
                )
            }
        }
        rule.waitForIdle()
    }

    @Test
    fun theButtonAsksForTheZip() {
        show()
        val button = rule.onNode(hasText("Télécharger le ZIP") and hasClickAction())
        button.assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals(1, downloads)
        rule.onNodeWithText("Un fichier ZIP", substring = true).assertDoesNotExist()
    }

    @Test
    fun aRunningExportOfThisListSaysWhereItIsAndCancels() {
        archive = ArchiveJob(
            target = ExportTarget(kind = "playlist", id = "42", title = "Route du soir"),
            fmt = "flac",
            fileName = "Route du soir.zip",
            bytes = 13L * 1024 * 1024,
        )
        show()
        rule.onNodeWithText("13 Mo reçus").assertIsDisplayed()
        rule.onNode(hasText("Télécharger le ZIP")).assertDoesNotExist()
        rule.onNode(hasText("Annuler") and hasClickAction()).performClick()
        assertEquals(1, cancels)
        assertEquals(0, downloads)
    }

    @Test
    fun anExportOfAnotherListDisablesTheButton() {
        archive = ArchiveJob(target = ExportTarget.Favorites, fmt = "opus320", fileName = "Favoris.zip")
        show()
        rule.onNode(hasText("Télécharger le ZIP") and hasClickAction()).assertIsNotEnabled()
        rule.onNode(hasText("Annuler")).assertDoesNotExist()
    }

    @Test
    fun theListTabHasNoHelpParagraph() {
        show()
        rule.onNodeWithText("Liste").performClick()
        rule.waitForIdle()
        rule.onNode(hasText("Partager la liste") and hasClickAction()).assertIsDisplayed()
        rule.onNodeWithText("Le nom des titres", substring = true).assertDoesNotExist()
    }
}
