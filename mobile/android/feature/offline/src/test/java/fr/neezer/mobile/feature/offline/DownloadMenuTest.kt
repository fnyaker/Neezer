package fr.neezer.mobile.feature.offline

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.designsystem.NzTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.SetProgress

/**
 * Favoris has the menu of a downloaded playlist. One title gone from its source is
 * a failure for good, and the button then only tried it again: a long list of
 * favourites never showed « Retélécharger en » nor « Retirer ».
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class DownloadMenuTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val port = FakeOfflinePort()

    @After
    fun reset() = OfflineHost.reset()

    private fun show(kind: String, id: String, failed: UInt) {
        port.stateFlow.value = emptyState().copy(
            sets = listOf(
                SetProgress(
                    context = "$kind:$id", title = "Ma liste", kind = kind, id = id,
                    done = 85u - failed, total = 85u, failed = failed, running = false, paused = false,
                    failures = if (failed > 0u) listOf("Titre 3 — ce titre n'est plus disponible") else emptyList(),
                ),
            ),
        )
        OfflineHost.install(
            DownloadsModel(
                port = port,
                scope = CoroutineScope(Dispatchers.Unconfined),
                io = Dispatchers.Unconfined,
                freeSpace = { 0L },
                toast = { _, _, _ -> },
                causeText = { it.message ?: "erreur" },
            ),
        )
        rule.setContent { NzTheme { DownloadButton(context = "$kind:$id", compact = true) } }
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Options du téléchargement", substring = true).performClick()
        rule.waitForIdle()
    }

    private fun wholeMenu() {
        rule.onNodeWithText("Retélécharger en").assertExists()
        DownloadsModel.QUALITIES.forEach { (rung, _) -> rule.onNodeWithText(DownloadsModel.qualityLabel(rung)).assertExists() }
        rule.onNodeWithText("Retirer des téléchargements").assertExists()
    }

    @Test
    fun aPlaylistDownloadedHasItsMenu() {
        show("playlist", "42", failed = 0u)
        wholeMenu()
        rule.onNodeWithText("Réessayer", substring = true).assertDoesNotExist()
    }

    @Test
    fun theFavouritesHaveItTooWithATitleGone() {
        show("favorites", "me", failed = 1u)
        wholeMenu()
        rule.onNodeWithText("Réessayer · 1 titre").assertExists()
        rule.onNode(androidx.compose.ui.test.hasText("FLAC") and hasClickAction()).performClick()
        rule.waitForIdle()
        assertTrue("${port.calls}", port.calls.any { it.contains("favorites") && it.contains("FLAC") })
    }

    @Test
    fun aFailureIsStillTriedAgain() {
        show("favorites", "me", failed = 2u)
        rule.onNodeWithText("Réessayer · 2 titres").performClick()
        rule.waitForIdle()
        assertTrue("${port.calls}", port.calls.any { it.startsWith("retry") && it.contains("favorites:me") })
    }
}
