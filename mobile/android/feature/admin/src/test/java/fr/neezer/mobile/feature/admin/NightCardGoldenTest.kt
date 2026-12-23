package fr.neezer.mobile.feature.admin

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.ScreenGoldenRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * « Travaux de nuit » opens the server page: the window, then where each of the
 * three jobs stands. The jobs start by themselves, so nothing here starts them.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class NightCardGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    @Test
    fun theThreeJobsAreStatesNotButtons() {
        // Idle: a running job is polled, and the picture fell before or after the answer.
        val service = FakeAdminService().apply { analysis = AdminFixtures.analysis(running = false) }
        val model = AdminModel(
            service = service,
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
            clock = { 0L },
        )
        model.open(AdminModel.SECTION_SERVER)
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(
                    Modifier.fillMaxSize().background(Sillon.colors.bg)
                        .verticalScroll(rememberScrollState()).padding(NzSpacing.m),
                ) {
                    AdminPage(section = AdminModel.SECTION_SERVER, model = model)
                }
            }
        }
        val c = rule.composeRule
        c.waitForIdle()
        for (title in listOf("Travaux de nuit", "Mise à niveau des fichiers", "Compléter avec MusicBrainz")) {
            c.onNodeWithText(title).assertExists()
        }
        // The night's row, and the card further down that starts it by hand.
        c.onAllNodesWithText("Analyse de la bibliothèque").assertCountEquals(2)
        c.onNodeWithText("9 titres complétés (9 par ISRC) · 3 à demander").assertExists()
        c.onAllNodesWithText("Analyse automatique").assertCountEquals(0)
        assertFalse(service.calls.any { it.startsWith("startMigrate") || it.startsWith("startEnrich") })
        rule.capture("admin-travaux-de-nuit-360dp-f1.0.png")
    }
}
