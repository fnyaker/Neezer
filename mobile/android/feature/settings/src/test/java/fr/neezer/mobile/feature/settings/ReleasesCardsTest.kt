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
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextReplacement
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
import uniffi.nz_ffi.ReleaseSettingsChange
import uniffi.nz_ffi.ReleaseSettingsData

/**
 * « Nouveautés » and « Sources de découverte », the administrator's two cards
 * under « Titres que vous n'aimez pas » (`Settings.svelte:1231-1303`), at 360 dp.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h900dp-xhdpi")
class ReleasesCardsTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    private class Recording : ReleasesAdmin {
        val changes = mutableListOf<ReleaseSettingsChange>()
        override fun cached(): ReleaseSettingsData? = null
        override suspend fun read(): ReleaseSettingsData = releasesData()
        override suspend fun save(change: ReleaseSettingsChange): ReleaseSettingsData {
            changes += change
            return applyReleases(releasesData(), change)
        }
        override suspend fun check(): ReleaseSettingsData = releasesData(running = true)
    }

    private fun render(rel: ReleaseSettingsData, port: ReleasesAdmin? = null, theme: NzThemeKind = NzThemeKind.Encre) {
        val model = SettingsModel(
            service = FakeSettingsService(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
            playback = null,
            discovery = null,
            releasesAdmin = port,
        )
        rule.setContent {
            NzTheme(kind = theme, accent = null, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(NzSpacing.l),
                    ) {
                        ReleasesCards(model, rel, saving = false)
                    }
                }
            }
        }
        rule.composeRule.waitForIdle()
    }

    /** A typed hour count is sent once, on « OK », as its one key. */
    @Test
    fun aFieldSendsItsOneKeyOnDone() {
        val port = Recording()
        render(releasesData(), port)
        rule.composeRule.onNodeWithContentDescription("Vérifier toutes les (h)")
            .performTextReplacement("12")
        rule.composeRule.onNodeWithContentDescription("Vérifier toutes les (h)").performImeAction()
        rule.composeRule.waitForIdle()
        assertEquals(listOf(ReleaseSettingsChange(every = 12u)), port.changes)
    }

    /** The counts and the causes are the server's, word for word. */
    @Test
    fun theStatusLinesAreTheWebs() {
        render(releasesData(extError = "ListenBrainz ne répond pas"))
        rule.composeRule.onNodeWithText("120 artistes suivis (dont 4 favoris) · 64 sorties connues").assertExists()
        rule.composeRule.onNodeWithText("Dernière vérification 18/11/2026 06:00").assertExists()
        rule.composeRule.onNodeWithText("12 artistes trouvés via ListenBrainz · 5 via Last.fm").assertExists()
        rule.composeRule.onNodeWithText("ListenBrainz ne répond pas").assertExists()
    }

    @Test
    fun golden() {
        render(releasesData(lastError = "Deezer ne répond pas : repris plus tard"))
        rule.capture("settings-nouveautes-360dp-f1.0.png")
    }

    /** A stored key, on Papier: « Oublier la clé » in the light theme's red. */
    @Test
    fun goldenWithAKeyOnPapier() {
        render(releasesData(extError = "ListenBrainz ne répond pas").copy(lastfm = true), theme = NzThemeKind.Papier)
        rule.composeRule.onNodeWithText("Oublier la clé").assertExists()
        rule.capture("settings-nouveautes-papier-360dp-f1.0.png")
    }
}
