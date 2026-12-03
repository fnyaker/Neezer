package fr.neezer.mobile.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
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
import uniffi.nz_ffi.SharedLinkData

/**
 * « Liens partagés » (`SharedLinks.svelte`) at 360 dp: the rows, « Révoquer »
 * asked twice, and the empty state.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h900dp-xhdpi")
class SharedLinksCardTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    private class Port(var rows: List<SharedLinkData>) : SharedLinks {
        val revoked = mutableListOf<String>()
        override suspend fun list(): List<SharedLinkData> = rows
        override suspend fun revoke(id: String) {
            revoked += id
            rows = rows.filterNot { it.id == id }
        }
    }

    private fun render(port: Port): SettingsModel {
        val model = SettingsModel(
            service = FakeSettingsService(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
            playback = null,
            discovery = null,
            releasesAdmin = null,
            sharedLinks = port,
        )
        model.loadSharedLinks()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, accent = null, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(NzSpacing.l),
                    ) {
                        SharedLinksCard(model, model.state)
                    }
                }
            }
        }
        rule.composeRule.waitForIdle()
        return model
    }

    private val rows = listOf(
        sharedLink("a", title = "Été indien", artist = "Les Voisins du dessus"),
        sharedLink("b", title = "Une chanson au titre bien plus long que la ligne", artist = "Ascenseur")
            .copy(expiry = "Sans expiration", listened = "Pas encore écouté"),
        sharedLink("c", title = "Hiver", artist = ""),
    )

    /** The bin asks first; « Révoquer » then sends the one DELETE. */
    @Test
    fun revokingAsksFirstThenSendsOnce() {
        val port = Port(rows)
        render(port)
        rule.composeRule.onAllNodesWithContentDescription("Révoquer le lien")[0].performClick()
        rule.composeRule.waitForIdle()
        rule.composeRule.onNodeWithText("Révoquer").performClick()
        rule.composeRule.waitForIdle()
        assertEquals(listOf("a"), port.revoked)
        rule.composeRule.onNodeWithText("Été indien").assertDoesNotExist()
    }

    @Test
    fun anEmptyListSaysSo() {
        render(Port(emptyList()))
        rule.composeRule.onNodeWithText("Aucun lien pour l'instant").assertExists()
    }

    @Test
    fun golden() {
        render(Port(rows))
        rule.composeRule.onAllNodesWithContentDescription("Révoquer le lien")[1].performClick()
        rule.composeRule.waitForIdle()
        rule.capture("settings-liens-partages-360dp-f1.0.png")
    }
}
