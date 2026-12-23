package fr.neezer.mobile.feature.audiofx

import androidx.activity.ComponentActivity
import androidx.compose.animation.core.TweenSpec
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.NzDur
import fr.neezer.mobile.designsystem.NzMotion
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.inPlaceSpecs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Lecture & son change de phase en fondu (lot X6) : la ligne du premier `kv`
 * laisse les cinq cartes **dans la même image** en éco (M7, M13). Un écran qui ne
 * peut pas lire dit pourquoi au lieu de tourner (rule 3) — this is the same
 * `NzSwap`, so the wiring and the curve are what the test holds.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class AudioFxPhaseTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun thePanelReplacesInTheSameFrameAtEco() {
        val model = AudioFxModel(FakeAudioFx())
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    AudioFxPanel(model)
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Lecture des réglages…").assertExists()
        rule.onNodeWithText("Sortie audio").assertDoesNotExist()

        model.start()
        rule.waitForIdle()
        rule.onNodeWithText("Sortie audio").assertExists()
        // The card's title comes first; the preset in force may say it holds the
        // « Égaliseur » alone, in the same word.
        rule.onAllNodesWithText("Égaliseur").onFirst().assertExists()
        rule.onNodeWithText("Lecture des réglages…").assertDoesNotExist()
        // Une ligne d'aide sous un titre ou un réglage est du « texte inutile »
        // (C5, décision du propriétaire 2026-11-27). Cette garde nomme les
        // phrases que l'écran portait ; elle échoue sur le code d'avant.
        for (line in HELP_LINES) {
            rule.onNodeWithText(line, substring = true).assertDoesNotExist()
        }

        val full = inPlaceSpecs(NzMotion(NzMotionLevel.Full))
        assertEquals(NzDur.Fast, (full.fade as TweenSpec<*>).durationMillis)
        assertEquals(NzDur.Fast, (full.move as TweenSpec<*>).durationMillis)
        assertNull(full.exit)
        assertEquals(0, (inPlaceSpecs(NzMotion(NzMotionLevel.Off)).fade as TweenSpec<*>).durationMillis)
    }

    /**
     * `.pstate` and « Mettre à jour » (`AudioEffects.svelte`): one of mine reads
     * « Voiture », becomes « Modifié » once the curve moved, and only
     * then can be updated; with no preset matched the line says « Réglage
     * personnalisé ». Before, the line said « · à jour. » whatever the curve,
     * and the button wrote an unchanged preset.
     */
    @Test
    fun thePresetLineSaysWhenMineWasModified() {
        fun mine(modified: Boolean, active: String? = "p-car") = FxFixtures.state(activePreset = active).let { state ->
            state.copy(presets = state.presets.map { if (it.id == "p-car") it.copy(modified = modified) else it })
        }
        val backend = FakeAudioFx(state = mine(modified = false))
        val model = AudioFxModel(backend)
        model.start()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) { AudioFxPanel(model) }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Voiture").assertExists()
        rule.onNodeWithText(FxCopy.HOLDS_ALL).assertExists()
        rule.onNodeWithText(FxCopy.UPDATE).assertIsNotEnabled()

        backend.state = mine(modified = true)
        model.setBand(0, 3f)
        rule.waitForIdle()
        rule.onNodeWithText(FxCopy.MODIFIED).assertExists()
        rule.onNodeWithText(FxCopy.UPDATE).assertIsEnabled()
    }

    /**
     * « Seuil » (`AudioEffects.svelte`): the web's −70…−25 dB slider under
     * « Tronquer les silences », dimmed and inert while the trim is off. The
     * card used to print the server's −45 as a fixed line.
     */
    @Config(sdk = [34], qualifiers = "w360dp-h3000dp-xhdpi")
    @Test
    fun theSilenceThresholdIsASliderTheTrimSwitchGates() {
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        model.start()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) { AudioFxPanel(model) }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("\u221245 dB").assertExists()
        rule.onNodeWithContentDescription(FxCopy.TRIM_THRESHOLD).assertIsEnabled()

        model.setTrimDb(-60f)
        rule.waitForIdle()
        rule.onNodeWithText("\u221260 dB").assertExists()

        model.setTrim(false)
        rule.waitForIdle()
        rule.onNodeWithContentDescription(FxCopy.TRIM_THRESHOLD).assertIsNotEnabled()
    }

    @Test
    fun noPresetMatchedIsACustomSetting() {
        val model = AudioFxModel(FakeAudioFx(state = FxFixtures.state(activePreset = null)))
        model.start()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) { AudioFxPanel(model) }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText(FxCopy.CUSTOM_SETTING).assertExists()
    }

    /**
     * `AnimatedContent` (which [NzSwap] is) lays its children in a BOX: five
     * cards handed to it directly are all painted at the same bounds, which is
     * what the emulator's `06-lecture-et-son` showed (five siblings at
     * `[85,860][995,1903]`, `precheck overlap=1 targets=1`). The panel stacks
     * them in its own `Column`, and the titles' tops prove it: one card's title
     * is at least a card's own content below the one before, never beside it.
     */
    // A taller viewport than the phone's: all five cards must be PLACED for
    // their bounds to mean anything (an unplaced node reads `boundsInRoot` 0),
    // and the defect is about how they are laid out, not about what fits.
    @Config(sdk = [34], qualifiers = "w360dp-h3000dp-xhdpi")
    @Test
    fun theFiveCardsStackInsteadOfPilingUpInTheSameBox() {
        val model = AudioFxModel(FakeAudioFx())
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    AudioFxPanel(model)
                }
            }
        }
        model.start()
        rule.waitForIdle()
        val titles = listOf(
            FxCopy.OUTPUT_TITLE,
            FxCopy.PAN_TITLE,
            FxCopy.AUDIO_TITLE,
            FxCopy.EQ_TITLE,
            FxCopy.TRANSITIONS_TITLE,
        )
        val tops = titles.map { rule.onAllNodesWithText(it).onFirst().fetchSemanticsNode().boundsInRoot.top }
        println("MEASURE audiofx card tops: ${tops.joinToString(" ") { it.toInt().toString() }} px")
        val gap = with(rule.density) { 24.dp.toPx() }
        tops.zipWithNext().forEachIndexed { index, (above, below) ->
            assertTrue(
                "« ${titles[index]} » (haut ${above.toInt()} px) et « ${titles[index + 1]} » " +
                    "(haut ${below.toInt()} px) se chevauchent : les cartes ne sont pas empilées",
                below >= above + gap,
            )
        }
    }

    private companion object {
        /** Les phrases d'aide que « Lecture & son » portait, retirées le 2026-11-27. */
        val HELP_LINES = listOf(
            "Le chemin du son jusqu'à",
            "Pour écouter avec un seul écouteur",
            "Réunit les deux canaux dans chaque oreille",
            "Ces effets traitent le son",
            "Gain fixe par titre",
            "Renforce le grave",
            "Dix bandes de 31 Hz",
            "Ajustez chaque bande",
            "Comment un titre laisse la place",
            "Les deux titres se superposent",
            "Suivant et précédent s'enchaînent",
            "Démarre et termine chaque titre",
            "sans interrompre la lecture",
            "La mesure démarre avec la lecture",
            "Appliqué immédiatement",
            "Superpose la fin et le début",
            "Fondu court sur suivant et précédent",
            "Coupe les silences en début et fin",
            "±16 dB par bande",
            "non modifiable",
            "activez l'égaliseur",
            "Le serveur mesure les bords au seuil",
            "Seuil serveur",
        )
    }
}
