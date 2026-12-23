package fr.neezer.mobile.feature.lan

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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
import uniffi.nz_ffi.LanStateFfi

/**
 * The administrator's « Serveur » card of « Appareils et amis »
 * (`LanSettings.svelte`), rendered and VERIFIED at 360 dp: the switch, the
 * lifetime field and its unit, the key in service, then the renewal's second
 * tap. And the page an administrator sees once the exchange is switched off on
 * the server: the node stays off, the switch that turns it back on stays.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class LanServerCardTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    private fun host(port: FakeLanPort) {
        val model = LanModel(
            port = port,
            scope = CoroutineScope(Dispatchers.Unconfined),
            playlists = FakePlaylists(),
            io = Dispatchers.Unconfined,
        )
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(Sillon.colors.bg)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = NzSpacing.pageX, vertical = NzSpacing.l),
                ) {
                    LanSettingsSection(model = model)
                }
            }
        }
        rule.composeRule.waitForIdle()
    }

    @Test
    fun theServerCardAt360() {
        val port = FakeLanPort().apply { admin = true }
        host(port)
        val c = rule.composeRule
        c.onNodeWithText("Renouveler la clé").performScrollTo().performClick()
        c.onNodeWithText("Confirmer le renouvellement").performScrollTo()
        c.onNodeWithText("Clé du serveur n° 56475aa7").assertExists()
        c.onNodeWithText("Ancienne clé valable 90 jours.").assertExists()
        c.waitForIdle()
        rule.capture("lan-serveur-360dp-f1.0.png")
        c.onNodeWithText("Confirmer le renouvellement").performClick()
        c.waitForIdle()
        c.onNodeWithText("Nouvelle clé du serveur n° 9f00d1e2, déjà en service.").assertExists()
        assertEquals(1, port.calls.count { it == "rotateKey" })
    }

    @Test
    fun aSwitchedOffServerKeepsTheAdministratorsSwitch() {
        val port = FakeLanPort(snapshotValue = sampleSnapshot(state = LanStateFfi.Unsupported)).apply {
            admin = true
            serverValue = serverValue.copy(enabled = false)
        }
        host(port)
        val c = rule.composeRule
        c.onNodeWithText("Échange entre appareils désactivé").assertExists()
        c.onNodeWithText("Échanger entre les appareils de ce serveur").assertExists()
        rule.capture("lan-serveur-desactive-360dp-f1.0.png")
    }

    /**
     * A key that ran out by itself comes back when its device enrols again: like
     * the web's folded list, it may still be revoked for good, behind the same
     * second tap. One already revoked offers nothing.
     */
    @Test
    fun anExpiredDeviceCanStillBeRevoked() {
        val port = FakeLanPort().apply {
            devicesValue = listOf(
                sampleDevice("self", "Téléphone", current = true),
                sampleDevice("old", "Vieux téléphone", current = false, revoked = "2026-11-01T10:00:00Z", expired = true),
                sampleDevice("lost", "Téléphone perdu", current = false, revoked = "2026-11-01T10:00:00Z"),
            )
        }
        host(port)
        val c = rule.composeRule
        c.onNodeWithText("2 appareils révoqués ou expirés").performScrollTo().performClick()
        c.onNodeWithText("· expiré", substring = true).assertExists()
        c.onNodeWithText("Révoquer").performScrollTo().performClick()
        c.onNodeWithText("Confirmer la révocation").performScrollTo().performClick()
        c.waitForIdle()
        assertEquals(listOf("revoke:old"), port.calls.filter { it.startsWith("revoke:") })
    }
}
