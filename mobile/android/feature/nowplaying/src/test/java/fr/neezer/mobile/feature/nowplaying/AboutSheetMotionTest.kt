package fr.neezer.mobile.feature.nowplaying

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzRowSource
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * « À propos » keeps ONE height while its answers land (reported 2026-12-04:
 * « un petit truc qui charge juste après… qui a grandi la fenêtre d'un coup »).
 *
 * The sheet is bottom-aligned, so its top edge — the « À PROPOS » label — is
 * what moves when it grows. The old panel wrapped its list: the label sat at
 * one place while « Titres similaires » was being asked for, and ~260 dp higher
 * once the 39 rows of the radio landed. The panel now takes its room from the
 * first frame and the answers fade in inside it.
 *
 * The radio is held by a gate, released by the test: the two states are the
 * same composition before and after an EVENT, never a clock.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class AboutSheetMotionTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val navigator = object : NzNavigator {
        override fun go(link: uniffi.nz_ffi.AppLink) = Unit
        override fun back() = Unit
        override fun openPlayer() = Unit
        override fun openQueue() = Unit
    }

    /** The server's radio: the seed first, then 39 titles (`_RADIO_SIZE` = 40). */
    private val radio = listOf(FakeService.row("9001", "Le chant des sirènes")) +
        (1..39).map { FakeService.row("${9100 + it}", "Titre similaire $it") }

    private class Gated(private val base: FakeService, val gate: CompletableDeferred<Unit>) :
        NowPlayingService by base {
        var asked = 0
        override suspend fun similarTracks(key: String): NzRowSource? {
            asked += 1
            gate.await()
            return base.similarTracks(key)
        }
    }

    private fun mount(service: NowPlayingService, level: NzMotionLevel = NzMotionLevel.Full): AboutModel {
        val about = AboutModel(service, CoroutineScope(Dispatchers.Unconfined), Dispatchers.Unconfined)
        val track = FakePlayerPort.track(key = "9001")
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = level) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    AboutSheet(about = about, player = FakePlayerPort(), nav = navigator, track = track, onClose = {})
                }
            }
        }
        rule.waitForIdle()
        return about
    }

    /**
     * The window drawn into a PNG under `build/about-shots/` (NATIVE graphics): the
     * picture a person looks at, not a golden — the T3 goldens stay the
     * comparison. `captureToImage()` waits for a redraw Robolectric never makes.
     */
    private fun shot(name: String) {
        rule.waitForIdle()
        val view = rule.activity.window.decorView
        val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        val dir = java.io.File("build/about-shots").apply { mkdirs() }
        java.io.File(dir, name).outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun sheetTop(): Float = rule.onNodeWithText("À PROPOS").getUnclippedBoundsInRoot().top.value

    @Test
    fun theSheetDoesNotGrowWhenTheSimilarTitlesLand() {
        val gate = CompletableDeferred<Unit>()
        val service = Gated(FakeService(similar = radio), gate)
        mount(service)

        // Loading: the section holds its place with the web's sentence.
        rule.onNodeWithText(SIMILAR_LOADING).assertExists()
        val loadingTop = sheetTop()
        shot("apropos-chargement-360dp.png")

        rule.runOnIdle { gate.complete(Unit) }
        rule.waitForIdle()
        rule.onNodeWithText("Titre similaire 1").assertExists()
        assertEquals(0, rule.onAllNodesWithText(SIMILAR_LOADING).fetchSemanticsNodes().size)
        val loadedTop = sheetTop()
        shot("apropos-charge-360dp.png")

        assertTrue(
            "the sheet's top edge stays put: loading $loadingTop dp, loaded $loadedTop dp",
            abs(loadingTop - loadedTop) < 0.5f,
        )
        assertEquals("one radio request for the opening", 1, service.asked)
    }

    /** A failure holds the same place: the cause and « Réessayer », same height. */
    @Test
    fun aFailureSaysWhyInTheSameRoom() {
        val gate = CompletableDeferred<Unit>()
        val failing = object : NowPlayingService by FakeService(similar = radio) {
            override suspend fun similarTracks(key: String): NzRowSource? {
                gate.await()
                throw IllegalStateException("le serveur ne répond pas")
            }
        }
        mount(failing)
        val loadingTop = sheetTop()
        rule.runOnIdle { gate.complete(Unit) }
        rule.waitForIdle()
        rule.onNodeWithText("Titres similaires indisponibles : le serveur ne répond pas.").assertExists()
        rule.onNodeWithText("Réessayer").assertExists()
        assertTrue(abs(loadingTop - sheetTop()) < 0.5f)
    }
}
