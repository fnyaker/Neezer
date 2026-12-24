package fr.neezer.mobile.feature.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.AtfSuppressions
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

/** « Appareils », « Diffuser » and the driven card at 360 dp, rendered and VERIFIED. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class DevicesSheetGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule(accessibilitySuppressions = AtfSuppressions.sheetVeil)

    private fun model(service: FakeRemoteService) = DevicesModel(
        service = service,
        scope = CoroutineScope(Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
        writes = CoroutineScope(Dispatchers.Unconfined),
        toast = {},
    )

    private fun show(model: DevicesModel, driving: String? = null, onDriving: () -> Unit = {}) {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    NzSheet(visible = true, onDismiss = {}) {
                        DevicesPages(
                            model = model,
                            driving = driving,
                            hasQueue = true,
                            onDismiss = {},
                            onDriving = onDriving,
                            onLend = {},
                            onShare = {},
                            onCopy = {},
                        )
                    }
                }
            }
        }
        rule.composeRule.waitForIdle()
    }

    @Test
    fun theDevicesOfTheAccountAt360() {
        val service = FakeRemoteService()
        service.devices = service.devices.copy(
            rows = listOf(
                FakeRemoteService.device("PC du salon", playing = true, title = "Blizzard", artists = "Fauve"),
                FakeRemoteService.device("Galaxy de Léa, Android", driver = "PC du salon"),
                FakeRemoteService.device("Télé", kind = "cast", title = "Un titre très long qui ne tient pas sur la ligne"),
            ),
        )
        val model = model(service)
        model.open()
        var driving = 0
        show(model) { driving += 1 }
        rule.capture("remote-appareils-360dp-f1.0.png")
        rule.composeRule.onNodeWithContentDescription("PC du salon, Blizzard · Fauve").performClick()
        rule.composeRule.waitForIdle()
        assertEquals(1, driving)
        model.close()
    }

    @Test
    fun theScreenAndItsLinkAt360() {
        val service = FakeRemoteService(); val model = model(service)
        service.screens += FakeRemoteService.screen(online = true)
        model.open()
        model.cast("screen-1")
        show(model)
        rule.composeRule.onNodeWithText("Y lancer ma file").assertExists()
        rule.capture("remote-ecran-360dp-f1.0.png")
        model.close()
    }

    @Test
    fun theScreenAwaitedAndItsScannerAt360() {
        val service = FakeRemoteService(); val model = model(service)
        service.screens += FakeRemoteService.screen(online = false)
        model.open()
        model.cast("screen-1")
        show(model)
        rule.composeRule.onNodeWithText("Scanner le code").assertExists()
        rule.capture("remote-ecran-attendu-360dp-f1.0.png")
        model.close()
    }

    private fun scan(phase: ScanPhase, note: String = "", onAct: () -> Unit = {}) {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                ScanView("Scanner le code de l'écran", phase, note, onClose = {}, onAct = onAct) {
                    Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFF4A4A46)))
                }
            }
        }
        rule.composeRule.waitForIdle()
    }

    @Test
    fun theScannerNamesAnotherCodeAt360() {
        scan(ScanPhase.Looking, note = "Ce n'est pas le code d'un écran")
        rule.capture("remote-scanner-360dp-f1.0.png")
    }

    @Test
    fun aRefusedCameraHasItsWayBackAt360() {
        var acted = 0
        scan(ScanPhase.Blocked) { acted += 1 }
        rule.capture("remote-scanner-refuse-360dp-f1.0.png")
        rule.composeRule.onNodeWithText("Ouvrir les réglages").performClick()
        assertEquals(1, acted)
    }

    @Test
    fun theCardOfThePlayerDrivenAt360() {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.background(Sillon.colors.bg)) {
                    DrivingBarContent(
                        name = "PC du salon",
                        now = FakeRemoteService.nowOf(playing = true, title = "Blizzard").toFi(),
                        onClick = {},
                        onSend = {},
                    )
                }
            }
        }
        rule.composeRule.waitForIdle()
        rule.composeRule.onNodeWithContentDescription("Titre suivant sur PC du salon").assertExists()
        rule.capture("remote-pilote-360dp-f1.0.png")
    }
}
