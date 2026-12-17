package fr.neezer.mobile.feature.audiofx

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.FxWarning

/**
 * « L'avertissement de saturation ne doit surtout pas faire bouger les sliders »
 * (reported 2026-12-17): the warning was inserted ABOVE the ten bands, so every
 * time it came, went or changed, the band under the finger jumped by the
 * banner's height (and the Transitions card's sliders with it).
 *
 * The test reads the tops of the first and last band, of the silence threshold
 * (the card below) and of the Transitions title, with no warning, with the
 * card's clip warning, with the LONGEST warning (« Risque de saturation », « de
 * plus depuis votre réglage », a two-digit cut) and back to no reading: every
 * top must be the same pixel in the four. Counted, not timed: eco motion, so the
 * fade has no frames to wait for. On the code before this change the first
 * band's top moved by the banner's full height (the banner sat above it).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h2000dp-xhdpi")
class AudioFxStabilityTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val probes = listOf("31 Hz", "16k Hz", FxCopy.TRIM_THRESHOLD)

    private fun tops(): List<Float> =
        probes.map { rule.onNodeWithContentDescription(it).fetchSemanticsNode().boundsInRoot.top } +
            rule.onNodeWithText(FxCopy.TRANSITIONS_TITLE).fetchSemanticsNode().boundsInRoot.top

    private fun longest() = FxFixtures.measured().copy(
        warning = FxWarning(tone = "warn", reductionDb = 12.3, cutDb = 12.5, fromChange = true),
    )

    private fun walk(fontScale: Float) {
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        model.start()
        model.openMeter()
        rule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                    // The page scrolls, as Réglages does: at 2× font the panel is
                    // taller than any viewport, and a bounded column would squash
                    // the last card instead of placing it.
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(Sillon.colors.bg)
                            .verticalScroll(rememberScrollState()),
                    ) { AudioFxPanel(model) }
                }
            }
        }
        backend.pushFrame(FxFixtures.measured(warning = false))
        rule.waitForIdle()
        val calm = tops()

        backend.pushFrame(FxFixtures.measured(warning = true))
        rule.waitForIdle()
        rule.onNodeWithText(FxCopy.clip()).assertExists()
        val clip = tops()

        backend.pushFrame(longest())
        rule.waitForIdle()
        rule.onNodeWithText(FxCopy.warn()).assertExists()
        rule.onNodeWithText(FxCopy.moreSinceChange(), substring = true).assertExists()
        val long = tops()

        backend.pushFrame(FxFixtures.idle())
        rule.waitForIdle()
        rule.onNodeWithText(FxCopy.warn()).assertDoesNotExist()
        val gone = tops()

        println(
            "MEASURE audiofx tops @${fontScale}x (31 Hz, 16k Hz, seuil, Transitions) " +
                "calm=${calm.map { it.toInt() }} clip=${clip.map { it.toInt() }} " +
                "long=${long.map { it.toInt() }} gone=${gone.map { it.toInt() }} px",
        )
        for ((name, after) in listOf("clip" to clip, "le plus long" to long, "disparu" to gone)) {
            probes.plus(FxCopy.TRANSITIONS_TITLE).forEachIndexed { i, probe ->
                assertEquals(
                    "« $probe » a bougé quand l'avertissement est passé à « $name » @${fontScale}x",
                    calm[i],
                    after[i],
                    0.5f,
                )
            }
        }
    }

    @Test
    fun theWarningNeverMovesTheBands() = walk(1f)

    @Test
    fun theWarningNeverMovesTheBandsAtTwiceTheFont() = walk(2f)

    /**
     * The bands are HORIZONTAL rails (reported 2026-12-17), one under the other,
     * each a full 48 dp finger target wider than it is tall, and a screen
     * reader's « set progress » writes a whole decibel (the SPA's `step="1"`).
     */
    @Test
    fun theBandsAreHorizontalRowsThatWriteWholeDecibels() {
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        model.start()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Sillon.colors.bg)
                        .verticalScroll(rememberScrollState()),
                ) { AudioFxPanel(model) }
            }
        }
        rule.waitForIdle()
        val labels = listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k").map { "$it Hz" }
        val bounds = labels.map { rule.onNodeWithContentDescription(it).fetchSemanticsNode().boundsInRoot }
        val target = with(rule.density) { 48.dp.toPx() }
        bounds.forEachIndexed { i, b ->
            assertTrue("« ${labels[i]} » : ${b.width} × ${b.height} px n'est pas horizontal", b.width > 3 * b.height)
            assertTrue("« ${labels[i]} » : ${b.height} px < 48 dp", b.height >= target - 0.5f)
        }
        bounds.zipWithNext().forEachIndexed { i, (above, below) ->
            assertTrue("« ${labels[i + 1]} » n'est pas sous « ${labels[i]} »", below.top >= above.bottom - 0.5f)
            assertEquals("les rails ont la même longueur", above.width, below.width, 0.5f)
        }

        rule.onNodeWithContentDescription("31 Hz").performSemanticsAction(SemanticsActions.SetProgress) { it(0.74f) }
        rule.waitForIdle()
        // 0.74 of −16…+16 is +7,68 dB: the band writes +8, a whole decibel.
        assertEquals("band:0=8.0", backend.writes.first { it.startsWith("band:0=") })
    }
}
