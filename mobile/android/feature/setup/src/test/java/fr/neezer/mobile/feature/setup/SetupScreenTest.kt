package fr.neezer.mobile.feature.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.ScreenGoldenRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.Me
import uniffi.nz_ffi.ProbeResult
import uniffi.nz_ffi.ServerInfo

/**
 * The way in, as it is drawn: a mistyped server is named at the sign-in and one
 * tap away from its field (audit N7), a refused address offers two whole buttons
 * (N8), a refused password one (N38).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi", application = android.app.Application::class)
class SetupScreenTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    /** A server nobody finds: the probe and the sign-in fail, the address is kept. */
    private class Unreachable : SetupService {
        var origin: String? = null
        override fun serverUrl(host: String, port: String) = "https://$host"
        override suspend fun probe(host: String, port: String, verifySsl: Boolean): ProbeResult =
            throw IllegalStateException("Le serveur est introuvable")
        override suspend fun setServer(host: String, port: String): ServerInfo {
            origin = "https://$host"
            return ServerInfo(origin = "https://$host", pinnedSha256 = null, version = "1")
        }
        override fun pin(origin: String, sha256: String) = Unit
        override suspend fun login(username: String, password: String): Me =
            throw IllegalStateException("Le serveur est introuvable")
        override suspend fun restore(): Me? = null
    }

    private val service = Unreachable()
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val setup = SetupModel(service, scope)
    private val login = LoginModel(service, scope)
    private var setupOpened = 0
    private val nav = object : NzNavigator {
        override fun go(link: uniffi.nz_ffi.AppLink) = Unit
        override fun back() = Unit
        override fun openPlayer() = Unit
        override fun openQueue() = Unit
        override fun openSetup() {
            setupOpened++
        }
    }

    /** The shell's ink around the page (`ShellFrame`). */
    @androidx.compose.runtime.Composable
    private fun Ink(content: @androidx.compose.runtime.Composable () -> Unit) =
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides Sillon.colors.tx,
            content = content,
        )

    private fun setupScreen(font: Float = 1f) = rule.setContent(font) {
        NzTheme(motion = NzMotionLevel.Off) {
            Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                Ink { SetupScreen(setup, login, MigrationRunner.State(), nav, { service.origin }) }
            }
        }
    }

    private fun typeAndFail() {
        rule.composeRule.onNodeWithText("Serveur").performTextInput("musik.example.org")
        rule.composeRule.onNodeWithText("Vérifier le serveur").performScrollTo().performClick()
        rule.composeRule.waitForIdle()
    }

    private fun cut(text: String): Boolean {
        val layouts = mutableListOf<TextLayoutResult>()
        rule.composeRule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        return layouts.single().isLineEllipsized(0)
    }

    private fun refused(font: Float) {
        setupScreen(font)
        typeAndFail()
        assertEquals(1, rule.composeRule.onAllNodesWithText("Vérifier le certificat").fetchSemanticsNodes().size)
        for (text in listOf("Vérifier le serveur", "Continuer quand même")) {
            assertFalse("« $text » est coupé à la police $font", cut(text))
            rule.composeRule.onNodeWithText(text).assertHeightIsAtLeast(48.dp)
        }
    }

    @Test
    fun aRefusedAddressOffersTwoWholeButtons() = refused(1f)

    @Test
    fun aRefusedAddressOffersTwoWholeButtonsAt130() {
        refused(1.3f)
        rule.capture("setup-echec-360dp-f1.3.png")
    }

    @Test
    fun aRefusedAddressOffersTwoWholeButtonsAt200() = refused(2f)

    /** « Continuer quand même » on a typo, then back to the very address, still typed. */
    @Test
    fun theSignInNamesTheServerAndGoesBackToItsAddress() {
        setupScreen()
        typeAndFail()
        rule.composeRule.onNodeWithText("Continuer quand même").performClick()
        rule.composeRule.waitForIdle()
        rule.composeRule.onNodeWithText("Ton compte").assertIsDisplayed()
        rule.composeRule.onNodeWithContentDescription("Serveur musik.example.org").performClick()
        rule.composeRule.waitForIdle()
        rule.composeRule.onNodeWithText("Adresse du serveur").assertIsDisplayed()
        rule.composeRule.onNodeWithText("musik.example.org").assertIsDisplayed()
    }

    /** The sign-in opened by itself (a session that ended) goes to the setup screen. */
    @Test
    fun aRefusedPasswordHasOneButtonAndTheServerIsOneTapAway() {
        service.origin = "https://musik.example.org"
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    Ink { LoginScreen(login, nav, { service.origin }) }
                }
            }
        }
        login.onUsername("lea")
        login.onPassword("secret")
        rule.composeRule.waitForIdle()
        rule.composeRule.onNodeWithText("Se connecter").performClick()
        rule.composeRule.waitForIdle()
        rule.composeRule.onNodeWithText("Le serveur est introuvable").assertIsDisplayed()
        assertEquals("one way to try again", 0, rule.composeRule.onAllNodesWithText("Réessayer").fetchSemanticsNodes().size)
        rule.composeRule.onNode(hasText("Se connecter") and hasClickAction()).assertIsDisplayed()
        rule.capture("setup-connexion-echec-360dp-f1.0.png")
        rule.composeRule.onNodeWithContentDescription("Serveur musik.example.org").performClick()
        assertEquals(1, setupOpened)
    }

    /** « Changer de serveur » opens on the address the app has, not on an empty field. */
    @Test
    fun theAddressTheAppHasIsInItsField() {
        service.origin = "https://musik.example.org"
        setupScreen()
        rule.composeRule.waitForIdle()
        rule.composeRule.onNodeWithText("musik.example.org").assertIsDisplayed()
    }
}
